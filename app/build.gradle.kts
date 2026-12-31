import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
}

// ── Release signing configuration ───────────────────────────────────────────
//
// Reads signing credentials from one of two sources, in order of precedence:
//
//  1. `keystore.properties` in the repo root (local development). The file is
//     gitignored and never leaves the developer's machine.
//
//  2. Environment variables (CI / GitHub Actions). The release workflow
//     base64-decodes a secret into a temporary .jks file and exports the
//     passwords as env vars before running `assembleRelease`.
//
// If neither source is available, the release build falls back to the debug
// keystore so the project still builds out-of-the-box for contributors. The
// fallback APK is unusable for distribution but keeps `assembleRelease` working
// during local testing.
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

fun signingProp(key: String, envKey: String): String? =
    keystoreProperties.getProperty(key) ?: System.getenv(envKey)

val releaseStoreFilePath = signingProp("storeFile", "STASH_KEYSTORE_FILE")
val releaseStorePassword = signingProp("storePassword", "STASH_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingProp("keyAlias", "STASH_KEY_ALIAS")
val releaseKeyPassword = signingProp("keyPassword", "STASH_KEY_PASSWORD")

val hasReleaseSigning = releaseStoreFilePath != null &&
    releaseStorePassword != null &&
    releaseKeyAlias != null &&
    releaseKeyPassword != null

// `-Pstash.minifyDebug=true` builds the debug app the way release is built (R8 + resource
// shrinking). Normal debug builds remain unrestricted and debuggable.
// Opt in to ARM TV builds with -Pstash.tvArm=true (and optionally stash.tvAbi).
val tvArmBuild = providers.gradleProperty("stash.tvArm").orNull?.toBoolean() ?: false
val minifyDebug: Boolean = providers.gradleProperty("stash.minifyDebug").orNull?.toBoolean() ?: tvArmBuild

// `-Pstash.benchmark=true` adds the two build types speed is measured and the Baseline Profile is made with (see the
// benchmark build types below and the :baselineprofile module). Off by default, so no CI job builds them: CodeQL's
// `assemble` builds every variant, and a second R8 run of the app would double its longest step.
val benchmarkBuild: Boolean = providers.gradleProperty("stash.benchmark").orNull.toBoolean()

// ── Last.fm API credentials ────────────────────────────────────────────────
//
// Read from `local.properties` (gitignored) or env vars (CI). Users who want
// Last.fm scrobbling need to register a Last.fm API account at
// https://www.last.fm/api/account/create and drop the key/secret into
// local.properties as:
//   lastfm.apiKey=...
//   lastfm.apiSecret=...
// Missing credentials are NOT an error — the app builds + runs normally, the
// Last.fm UI just shows "Not configured" and the scrobbler no-ops.
val localPropertiesFile = rootProject.file("local.properties")
val localProperties = Properties().apply {
    if (localPropertiesFile.exists()) {
        localPropertiesFile.inputStream().use { load(it) }
    }
}
val lastFmApiKey: String =
    localProperties.getProperty("lastfm.apiKey") ?: System.getenv("LASTFM_API_KEY").orEmpty()
val lastFmApiSecret: String =
    localProperties.getProperty("lastfm.apiSecret") ?: System.getenv("LASTFM_API_SECRET").orEmpty()
// Optional comma-separated pool of EXTRA api keys used only for unsigned read
// endpoints (tag/similar/etc.) to spread load and raise the shared-key rate
// ceiling. No secret needed — reads are unsigned. Auth/scrobble always use the
// primary key above. Empty by default.
val lastFmExtraApiKeys: String =
    localProperties.getProperty("lastfm.extraApiKeys") ?: System.getenv("LASTFM_EXTRA_API_KEYS").orEmpty()
// Optional Stash Last.fm proxy Worker base URL. When set, generic read lookups
// route through it (the Worker holds the server key + shared cache), decoupling
// Last.fm load from user count. Empty = app talks to Last.fm directly.
val lastFmProxyUrl: String =
    localProperties.getProperty("lastfm.proxyUrl") ?: System.getenv("LASTFM_PROXY_URL").orEmpty()

// ── The app's own locales (androidResources.localeFilters below) ──────────────
//
// Read from the values-<lang>[-r<REGION>] folders of every module, so a translation added later is
// never filtered out by accident: values-de-rDE gives "de" and "de-rDE".
val appOwnLocales: List<String> = rootProject.subprojects
    .flatMap { (it.projectDir.resolve("src/main/res").listFiles() ?: emptyArray()).toList() }
    .mapNotNull { Regex("values-([a-z]{2,3})(-r[A-Z]{2})?").matchEntire(it.name) }
    .flatMap { m -> listOf(m.groupValues[1], m.groupValues[1] + m.groupValues[2]) }
    .distinct()
    .sorted()

// ── Cloud storage libraries (spec 2026-10-19-cloud-storage-design.md) ─────
//
// Public-client ids (PKCE, no secret) from `local.properties` or env vars (CI):
//   DROPBOX_APP_KEY=...      Dropbox app key ("Full Dropbox", files.metadata.read + files.content.read)
//   ONEDRIVE_CLIENT_ID=...   Microsoft app registration (Files.Read offline_access User.Read)
// Empty = that provider is hidden everywhere (a plain checkout and CI build without either).
val dropboxAppKey: String =
    (localProperties.getProperty("DROPBOX_APP_KEY") ?: System.getenv("DROPBOX_APP_KEY")).orEmpty().trim()
val oneDriveClientId: String =
    (localProperties.getProperty("ONEDRIVE_CLIENT_ID") ?: System.getenv("ONEDRIVE_CLIENT_ID")).orEmpty().trim()
// Google Drive (drive.file + the Android Picker) has no id in the app: Google matches the Android
// OAuth client by package name + signing-certificate SHA-1 in Cloud project stash-drive-512203.
//   GOOGLE_DRIVE_ENABLED=true   once those clients exist for this build's package and key
val googleDriveEnabled: Boolean =
    (localProperties.getProperty("GOOGLE_DRIVE_ENABLED") ?: System.getenv("GOOGLE_DRIVE_ENABLED")).orEmpty().trim()
        .equals("true", ignoreCase = true)

// ── Link Stash on the web (sync-v1) ────────────────────────────────────────
//
// Release builds talk to https://sync.stashfm.app with the feature on (it shipped; the flag stays as the off switch).
// Debug builds show it too, and can point at a local Worker with
// `sync.baseUrl=http://192.168.137.1:8795` in local.properties; only that host gets cleartext, through a
// debug-only network security config generated below.
val syncReleaseBaseUrl = "https://sync.stashfm.app"
val syncDebugBaseUrl: String =
    (localProperties.getProperty("sync.baseUrl") ?: System.getenv("STASH_SYNC_BASE_URL")).orEmpty().trim().trimEnd('/')
        .ifEmpty { syncReleaseBaseUrl }
val syncDebugCleartextHost: String? =
    syncDebugBaseUrl.takeIf { it.startsWith("http://") }?.removePrefix("http://")?.substringBefore('/')?.substringBefore(':')

// Debug builds can send every share API call (mixes, song links, Community, Listen Together, Sessions) to a share
// Worker under `wrangler dev` on this PC instead: `share.baseUrl=http://127.0.0.1:8811` in local.properties, reached
// from the phone over `adb reverse tcp:8811 tcp:8811`. Read from local.properties only, never the environment, so CI
// can't set it; release builds always get "". The debug network security config below already allows cleartext to
// 127.0.0.1 and localhost. StashApplication applies it (ShareConfig.apiOverride).
val shareDebugBaseUrl: String = localProperties.getProperty("share.baseUrl").orEmpty().trim().trimEnd('/')

// "Made for you" (supporter playlists): the playlists Worker (infra/ai-playlists). Debug builds can point at one under
// `wrangler dev` on this PC: `playlists.baseUrl=http://127.0.0.1:8813` in local.properties (or the environment variable
// STASH_PLAYLISTS_BASE_URL), reached over `adb reverse tcp:8813 tcp:8813`.
val playlistsReleaseBaseUrl = "https://playlists.stashfm.app"
val playlistsDebugBaseUrl: String =
    (localProperties.getProperty("playlists.baseUrl") ?: System.getenv("STASH_PLAYLISTS_BASE_URL")).orEmpty().trim().trimEnd('/')
        .ifEmpty { playlistsReleaseBaseUrl }

// Back covers from Discogs: the Worker in infra/discogs-proxy, which signs the app's lookups with the key Discogs asks for
// since December 1, 2026. With "" the app leaves Discogs alone and shows what the Cover Art Archive has.
// `discogs.serverUrl` in local.properties (or DISCOGS_SERVER_URL in the environment) points a build at another one.
val discogsServerDefault = "https://covers.stashfm.app/discogs"
val discogsServerUrl: String =
    (localProperties.getProperty("discogs.serverUrl") ?: System.getenv("DISCOGS_SERVER_URL")).orEmpty().trim()
        .ifEmpty { discogsServerDefault }

/**
 * The debug build's network security config: the main one (no cleartext anywhere), plus cleartext for exactly the
 * host of `sync.baseUrl` when that is an http:// address (a Worker under `wrangler dev` on this PC).
 */
abstract class SyncDebugNetworkConfigTask : DefaultTask() {
    @get:Input abstract val cleartextHost: Property<String>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun write() {
        val host = cleartextHost.get()
        // Plus SPEC.md 1.1's development hosts for add-ons: an add-on under `wrangler dev` on the
        // PC, reached over `adb reverse` (add-ons phase 2 phone runs). Debug builds only.
        val hosts = (listOf(host).filter { it.isNotEmpty() } + listOf("127.0.0.1", "localhost")).distinct()
        val domain = """
    <domain-config cleartextTrafficPermitted="true">""" +
            hosts.joinToString("") { """
        <domain includeSubdomains="false">$it</domain>""" } + """
    </domain-config>"""
        val dir = outputDir.get().asFile.resolve("xml").apply { mkdirs() }
        dir.resolve("network_security_config_debug.xml").writeText(
            """<?xml version="1.0" encoding="utf-8"?>
<!-- Generated by app/build.gradle.kts (SyncDebugNetworkConfigTask) for debug builds only. -->
<network-security-config>
    <base-config cleartextTrafficPermitted="false" />$domain
</network-security-config>
""",
        )
    }
}

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        val task = tasks.register<SyncDebugNetworkConfigTask>("${variant.name}SyncNetworkConfig") {
            cleartextHost.set(syncDebugCleartextHost.orEmpty())
        }
        variant.sources.res?.addGeneratedSourceDirectory(task, SyncDebugNetworkConfigTask::outputDir)
    }
}

android {
    namespace = "com.stash.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.stash.app"
        minSdk = 26
        targetSdk = 35
        // 169 = one above the v0.9.130 build of the blend-integration round (rama
        // «Transiciones de carátulas 2»), so updating installs cleanly over the published v3.
        // The v4 round ships TWO APKs off this one code (A without the blend scrim,
        // B with it — the stash.blendSweepScrim build flag); both carry this same versionCode,
        // alternatives rather than successive updates. versionName stays 0.9.130 — the
        // version whose one-time migration turns Cover animations off by default.
        versionCode = 169
        versionName = "0.9.130"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Cloud storage sign-in. OneDrive redirects to `${applicationId}://oauth/onedrive` (the
        // data:cloud manifest declares it, so debug and release each get their own); Dropbox to
        // `db-<app key>://1/connect`. A dummy key keeps the Dropbox filter valid when none is set.
        buildConfigField("String", "DROPBOX_APP_KEY", "\"$dropboxAppKey\"")
        buildConfigField("String", "ONEDRIVE_CLIENT_ID", "\"$oneDriveClientId\"")
        buildConfigField("boolean", "GOOGLE_DRIVE_ENABLED", "$googleDriveEnabled")
        manifestPlaceholders["dropboxAppKey"] = dropboxAppKey.lowercase().ifEmpty { "unconfigured" }
        // Last.fm API credentials exposed via BuildConfig for the app-level
        // Hilt module to inject into LastFmApiClient. Empty strings are
        // valid — the Settings UI just disables the connect button.
        buildConfigField("String", "LASTFM_API_KEY", "\"$lastFmApiKey\"")
        buildConfigField("String", "LASTFM_API_SECRET", "\"$lastFmApiSecret\"")
        buildConfigField("String", "LASTFM_EXTRA_API_KEYS", "\"$lastFmExtraApiKeys\"")
        buildConfigField("String", "LASTFM_PROXY_URL", "\"$lastFmProxyUrl\"")
        buildConfigField("String", "DISCOGS_SERVER_URL", "\"$discogsServerUrl\"")
        // v0.9.13: TipJarRepository fetches the public supporters JSON from
        // this URL on Home foreground (cache-aware, ~15 min refresh). Edit
        // the JSON and push to update the supporter list without an APK
        // release. Forks repoint by overriding this single line.
        buildConfigField(
            "String",
            "SUPPORTERS_JSON_URL",
            "\"https://stash-tipjar.rawnaldclark.workers.dev\"",
        )
        // Online-Streaming Engine master kill-switch. Flipped to `true` once
        // the engine has been validated end-to-end (see Task 23 of the
        // online-streaming-engine plan). Until then the Home toggle stays
        // hidden and the Hilt wiring in StashApplication stays inert. The
        // feature-module-facing mirror lives at
        // `com.stash.core.common.constants.StashConstants.STREAMING_ENGINE_ENABLED`
        // — keep both in sync (Task 23 flips both at once).
        buildConfigField("Boolean", "STREAMING_ENGINE_ENABLED", "true")
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFilePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
        getByName("debug") {
            storeFile = rootProject.file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            buildConfigField("String", "SYNC_BASE_URL", "\"$syncReleaseBaseUrl\"")
            buildConfigField("String", "PLAYLISTS_BASE_URL", "\"$playlistsReleaseBaseUrl\"")
            buildConfigField("String", "SHARE_BASE_URL", "\"\"")
            buildConfigField("Boolean", "WEB_LINK_ENABLED", "true")
            // Stash accounts: on in release (the owner approved the release that ships them).
            buildConfigField("Boolean", "ACCOUNTS_ENABLED", "true")
            // Mornye extensions (plan 2026-12-01): on in release since PR 7. This is the kill switch: "false" here and the
            // release starts no Mornye engine and shows no extension screen (release.yml may then go back to
            // -Pstash.mornye=skip to leave the library out).
            buildConfigField("Boolean", "MORNYE_ENABLED", "true")
            manifestPlaceholders["webLinkEnabled"] = "true"
            // ARM only in the release APK. x86/x86_64 were ~71 MB of the universal APK (each ABI
            // carries its own ffmpeg + python zips) for CPUs no phone at minSdk 26 has. This filters
            // the AAR libs as well as app/src/main/jniLibs. Still one Stash.apk, so the in-app updater
            // (first .apk asset) and releases/latest/download/Stash.apk keep working. Non-TV debug stays
            // universal so x86_64 emulators can run it.
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
            // R8 shrinks the release build: it drops the code and resources nothing uses (most of
            // material-icons-extended, unused library code) and optimizes the rest, but renames
            // nothing (-dontobfuscate). app/proguard-rules.pro says why each keep rule is there; a
            // module's own lookups by name sit in its consumer-rules.pro. youtubedl-android needs
            // little: it runs Python and ffmpeg as child processes, not over JNI. CI builds this on
            // every PR (tests.yml), so a shrinking break fails there, not when a release is tagged.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Only wire the release signing config if credentials were found.
            // Otherwise release builds fall back to the debug key for local testing.
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            buildConfigField("String", "SYNC_BASE_URL", "\"$syncDebugBaseUrl\"")
            buildConfigField("String", "PLAYLISTS_BASE_URL", "\"$playlistsDebugBaseUrl\"")
            buildConfigField("String", "SHARE_BASE_URL", "\"$shareDebugBaseUrl\"")
            buildConfigField("Boolean", "WEB_LINK_ENABLED", "true")
            buildConfigField("Boolean", "ACCOUNTS_ENABLED", "true")
            buildConfigField("Boolean", "MORNYE_ENABLED", "true")
            manifestPlaceholders["webLinkEnabled"] = "true"
            applicationIdSuffix = ".debug"
            isDebuggable = true
            signingConfig = signingConfigs.getByName("debug")
            if (tvArmBuild) {
                // TV test APKs can be built separately for each ARM ABI.
                val tvAbi = providers.gradleProperty("stash.tvAbi").orNull
                require(tvAbi == null || tvAbi in listOf("arm64-v8a", "armeabi-v7a"))
                ndk { abiFilters += if (tvAbi == null) listOf("arm64-v8a", "armeabi-v7a") else listOf(tvAbi) }
            }
            if (minifyDebug) {
                // The R8 check build (-Pstash.minifyDebug=true, opt-in for ARM TV): the everyday
                // debug app (same id, key and data) shrunk and optimized with the release rules, to
                // try a keep-rule change on a phone with real data. Not debuggable, because R8 skips
                // its optimizations for a debuggable build, and those are where a missing rule shows.
                // Close to release, not identical: `adb shell run-as` stops working while it is
                // installed (so do rig backups before), and only :app's BuildConfig.DEBUG turns false;
                // the library modules keep DEBUG = true. The last check before a tag is still the
                // release APK itself, signed with the debug key and installed fresh.
                isDebuggable = false
                isMinifyEnabled = true
                isShrinkResources = true
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            }
        }
        if (benchmarkBuild) {
            // The release app as users get it (R8, release flags, the ARM ABIs), installed beside the other Stash
            // apps as com.stash.app.benchmark with its own data. Not debuggable: a debuggable app runs without its
            // compiled code and measures several times slower than release. Profileable, so `am start -W`, Perfetto
            // and simpleperf can read it. Signed with the debug key, so a re-install keeps its data.
            create("benchmark") {
                initWith(getByName("release"))
                applicationIdSuffix = ".benchmark"
                signingConfig = signingConfigs.getByName("debug")
                isDebuggable = false
                isProfileable = true
                // The library modules have only debug and release.
                matchingFallbacks += listOf("release")
            }
            // The same app without R8, which the Baseline Profile is recorded on (:baselineprofile): its rules then
            // name the classes and methods as R8 receives them, and AGP has R8 rewrite them for the shrunk release.
            // Same id, key and data as `benchmark`, so one replaces the other with `adb install -r`.
            create("nonMinifiedBenchmark") {
                initWith(getByName("benchmark"))
                isDebuggable = false
                isProfileable = true
                isMinifyEnabled = false
                isShrinkResources = false
                matchingFallbacks += listOf("release")
            }
        }
    }
    if (benchmarkBuild) {
        // The benchmark-only library loader (src/benchmark) in both benchmark build types.
        sourceSets.getByName("nonMinifiedBenchmark") {
            java.srcDir("src/benchmark/kotlin")
            manifest.srcFile("src/benchmark/AndroidManifest.xml")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }
    androidResources {
        generateLocaleConfig = true
        // Library strings only in the app's own languages. Libraries (appcompat, Cast, mediarouter,
        // play-services, ...) ship ~80 locales; unfiltered they fill half of resources.arsc.
        // aapt2 matches these exactly ("de" does NOT keep "de-rDE"), so appOwnLocales names both
        // the plain code and the region of every values-* folder in our modules: drop one and the
        // app loses that translation and the language picker loses the language. The default
        // (unqualified) strings always stay.
        localeFilters += appOwnLocales
        // The libraries' other regions of those languages that v0.9.123 shipped, and tl, the
        // older code for Filipino that AndroidX still uses (ours is fil-rPH).
        localeFilters += listOf(
            "en", "en-rAU", "en-rCA", "en-rGB", "en-rIN",
            "es-rUS", "fr-rCA", "pt-rPT", "tl", "zh-rHK", "zh-rTW",
        )
    }
    packaging {
        jniLibs {
            // Must extract native libs to disk so ffmpeg/ffprobe executables and
            // libc++_shared.so are in the same directory and can be linked at runtime.
            useLegacyPackaging = true
        }
        resources {
            // An OSGi manifest that both Bouncy Castle (Stash accounts: Argon2id) and jspecify carry: build metadata
            // nothing in an Android app reads.
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core:ui"))
    implementation(project(":core:model"))
    implementation(project(":core:common"))
    implementation(project(":core:data"))
    implementation(project(":core:media"))
    implementation(project(":core:network"))
    // Stash Add-ons v1 host (registry + client); Hilt needs it on the app's classpath.
    implementation(project(":core:addons"))
    // Mornye extensions: the Rust engine behind a JNI library (core/mornye/rust); PR 1 is the build and a debug self test.
    implementation(project(":core:mornye"))
    // Stash's own USB audio driver (core/usbaudio: Rust behind a JNI library), used by core:media's output stage and
    // by the debug build's hardware probe (app/src/debug, UsbProbeActivity).
    implementation(project(":core:usbaudio"))
    implementation(project(":feature:home"))
    implementation(project(":feature:library"))
    implementation(project(":feature:nowplaying"))
    implementation(project(":feature:sync"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:search"))
    implementation(project(":feature:community"))
    implementation(project(":feature:listening"))
    implementation(project(":feature:record"))
    implementation(project(":data:download"))
    // Cloud storage libraries: CloudConfigModule hands BuildConfig's keys to data:cloud.
    implementation(project(":data:cloud"))
    // data:ytmusic provides AlbumSummary, used by SearchScreen/ArtistProfileScreen
    // callback signatures that StashNavHost wires up for Album Discovery.
    implementation(project(":data:ytmusic"))
    // The YouTube Music extension (radio). Drop this line, and its include in
    // settings.gradle.kts, to build Stash without it.
    implementation(project(":ext:ytmusic"))
    // data:lyrics exposes LyricsBackfillScheduler for the v0.9.36 once-per-version
    // auto-enqueue path wired in StashApplication.onCreate.
    implementation(project(":data:lyrics"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.animation)
    debugImplementation(libs.compose.ui.tooling)
    // Debug only: DebugListeningSeeder (app/src/debug) writes synthetic listens through Room.
    // Release builds don't touch the database from :app.
    debugImplementation(libs.room.runtime)
    debugImplementation(libs.room.ktx)
    implementation(libs.core.ktx)
    implementation(libs.appcompat)
    implementation(libs.activity.compose)
    // Writes the app's Baseline Profile (src/main/baselineProfiles, recorded with :baselineprofile) for ART at the
    // first launch of an install that no store compiled (an APK from GitHub, a sideload). Named here, not only through
    // Compose, so the profile never depends on what a library happens to pull in.
    implementation(libs.androidx.profileinstaller)
    implementation(libs.lifecycle.runtime.compose)
    // ProcessLifecycleOwner — used by StashApplication for its work on app
    // foreground/background transitions.
    implementation(libs.lifecycle.process)
    implementation(libs.navigation.compose)
    implementation(libs.hilt.android)
    ksp(libs.hilt.android.compiler)
    implementation(libs.hilt.navigation.compose)
    // Hilt WorkManager integration: provides HiltWorkerFactory for @HiltWorker classes.
    implementation(libs.hilt.work)
    ksp(libs.hilt.work.compiler)
    implementation(libs.work.runtime.ktx)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.haze)
    implementation(libs.okhttp)
    // Google Cast: casting to Chromecast / Cast speakers (spec 2026-10-06).
    implementation(libs.play.services.cast.framework)
    implementation(libs.androidx.mediarouter)
    // The home screen widget: Glance for the RemoteViews, its Material 3 bridge for the app's colour schemes.
    implementation(libs.glance.appwidget)
    implementation(libs.glance.material3)

    // Plain JVM tests of the app's own pieces (navigation routes); no Android in them.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
}
