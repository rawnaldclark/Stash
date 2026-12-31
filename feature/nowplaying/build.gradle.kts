plugins {
    id("stash.android.feature")
}

android {
    namespace = "com.stash.feature.nowplaying"

    buildFeatures {
        // BuildConfig carries the blend variant flag below; nothing else in this module reads it.
        buildConfig = true
    }

    defaultConfig {
        // The v4 blend variants (rama «Transiciones de carátulas 2»): the fullscreen blend's
        // transition-only contrast scrim is a BUILD flag, so the same branch ships two APKs —
        //   -Pstash.blendSweepScrim=false  → APK A, the smooth interpolation with NO extra scrim;
        //   -Pstash.blendSweepScrim=true   → APK B, the interpolation + the contrast scrim for
        //                                     the controls' legibility (the default: what the
        //                                     branch shipped before the variants existed).
        // FullArt.kt reads it as BuildConfig.BLEND_SWEEP_SCRIM; anything but an explicit false
        // keeps the scrim, so a plain local build is never left guessing.
        val blendScrim = providers.gradleProperty("stash.blendSweepScrim").getOrElse("true")
        buildConfigField(
            "Boolean",
            "BLEND_SWEEP_SCRIM",
            if (blendScrim.equals("false", ignoreCase = true)) "false" else "true",
        )
    }

    testOptions {
        unitTests {
            // Return Kotlin defaults from stubbed Android SDK methods so
            // android.util.Log calls in production code don't throw in JVM tests.
            isReturnDefaultValues = true
            // Robolectric (the player sheet's back-order test) boots on the merged resources.
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    implementation(project(":core:media"))
    implementation(project(":core:data"))
    implementation(project(":core:auth"))
    // Track-artist display collapses collaboration credits to their lead act
    // via String.primaryArtist.
    implementation(project(":core:common"))
    // v0.9.36 — Now Playing lyrics sheet observes LyricsRepository and
    // enqueues the priority on-open LyricsFetchWorker. work-runtime gives
    // us WorkManager + OneTimeWorkRequestBuilder for the priority enqueue.
    implementation(project(":data:lyrics"))
    // Tap-to-artist: resolveArtist(name) → YT browseId for the Now Playing
    // track → artist-profile navigation.
    implementation(project(":data:ytmusic"))
    // ⋮ › Streaming quality: the same Lossless / Save Data / Prefer Tidal AAC preferences
    // Settings › Audio & Quality writes (#716).
    implementation(project(":data:download"))
    implementation(libs.work.runtime.ktx)
    implementation(libs.coil.compose)
    implementation(libs.compose.material.icons.extended)
    // A session's invite as a QR code (Settings reads the pairing code with the same library). Drawing only, no camera.
    implementation(libs.zxing.core)
    // AppForeground: the lyrics prefetch runs only while Stash is in the foreground.
    implementation(libs.lifecycle.process)
    // The Now Playing spacing tuner (debug builds only, see NpSpacingOverrides): its overrides'
    // small DataStore, and the tuner's JSON.
    implementation(libs.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)

    // v0.9.18 — first tests in this module. Stand up the same JUnit +
    // mockk + coroutines-test + Robolectric harness that :feature:home
    // and :core:media use, so future ViewModel tests in this module
    // have a uniform foundation.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
    // Turbine: ergonomic SharedFlow assertions. NowPlayingViewModel's
    // userMessages is a DROP_OLDEST buffer; without an active collector
    // sitting on the channel between emits, the first message in a
    // back-to-back pair is lost — Turbine's awaitItem() is the canonical
    // fix.
    testImplementation("app.cash.turbine:turbine:1.1.0")
    testImplementation(libs.mockk)
    // GoLiveViewModelTest, and the session tests after it, read as the other Sessions tests do.
    testImplementation(libs.truth)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.robolectric)
    // The player sheet's back-order test composes on Robolectric.
    testImplementation(platform(libs.compose.bom))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.compose.ui:ui-test-manifest")
}
