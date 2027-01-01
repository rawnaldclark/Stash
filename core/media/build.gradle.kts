plugins {
    id("stash.android.library")
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    // Compose compiler plugin: added for ColorExtractor, which is gone. No source here uses
    // Compose now; drop this, buildFeatures.compose and the Compose deps below together.
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.stash.core.media"

    // Tuning's pitch engine (src/main/cpp): the repo's first in-tree native code. The NDK and
    // CMake versions are pinned here and installed by the same numbers in .github/workflows.
    ndkVersion = "27.0.12077973"

    defaultConfig {
        // Every ABI the app ships: release keeps the two ARM ones (app/build.gradle.kts),
        // debug is universal so x86/x86_64 emulators can run it.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64") }
        externalNativeBuild {
            cmake {
                // Static C++ runtime: the app already packages youtubedl-android's
                // libc++_shared.so, and a second copy from the NDK would clash with it.
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests {
            // Return Kotlin defaults (Unit) from stubbed Android SDK methods —
            // needed so android.util.Log / android.os.SystemClock calls inside
            // production code don't throw "not mocked" during JVM unit tests
            // (e.g. TrackActionsDelegateTest).
            isReturnDefaultValues = true
            // Required for Robolectric to resolve preferencesDataStoreFile (ApplicationProvider).
            isIncludeAndroidResources = true
            // This module's tests keep about 495 MB in use near the end, of Gradle's default 512 MB.
            all { it.maxHeapSize = "1g" }
        }
    }

    // The device-test APK (connectedDebugAndroidTest): the same OSGi manifest clash as the app's (Bouncy Castle and
    // jspecify both carry it; nothing on Android reads it).
    packaging {
        resources {
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:common"))
    // TrackActionsDelegate dependencies — shared preview+download surface.
    implementation(project(":core:data"))
    implementation(project(":data:lyrics"))
    implementation(project(":core:auth"))
    implementation(project(":data:soundcloud"))
    implementation(project(":data:download"))
    // Stash Add-ons v1: the add-on stream rungs (AddonStreamRungs).
    implementation(project(":core:addons"))
    // Mornye extensions: the data source that reads their songs.
    implementation(project(":core:mornye"))
    // Stash's own USB audio driver (Hi-Res output > Stash USB driver): output/usb.
    implementation(project(":core:usbaudio"))
    // Cloud storage (Dropbox / OneDrive): stash-cloud:// items resolve through data:cloud.
    implementation(project(":data:cloud"))
    // YT Music client for the streaming-fallback search-by-metadata path
    // (YouTubeStreamResolver.searchYouTubeForVideoId).
    implementation(project(":data:ytmusic"))

    // Media3
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.session)
    implementation(libs.media3.datasource)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.okhttp)
    implementation(libs.media3.database)
    implementation(libs.media3.ffmpeg.decoder)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.android.compiler)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.guava)

    // DataStore
    implementation(libs.datastore.preferences)

    // Compose BOM + ui-graphics + runtime — added for ColorExtractor (removed; see the plugin note).
    // The runtime artifact satisfies the Compose compiler's classpath requirement.
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.runtime)
    implementation(libs.compose.ui.graphics)

    // DocumentFile — PlayerRepositoryImpl sizes SAF (content://) downloads. Declared
    // directly: it used to arrive transitively through palette-ktx, now removed.
    implementation("androidx.documentfile:documentfile:1.0.1")

    // Serialization — EqState + future JSON-persisted state.
    implementation(libs.kotlinx.serialization.json)

    // Bluetooth codec restore (com.stash.core.media.bluetooth): the hidden-API exemption for the
    // BluetoothCodecConfig constructor on Android 11-12.
    implementation(libs.hiddenapibypass)

    // Unit tests — TrackActionsDelegateTest.
    testImplementation("junit:junit:4.13.2")
    testImplementation(libs.truth)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
    testImplementation("org.mockito:mockito-core:5.14.2")
    testImplementation("org.mockito.kotlin:mockito-kotlin:5.4.0")
    // Robolectric — Android environment for EqStoreTest (DataStore + ApplicationProvider).
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    // MockK — pure JVM mocking for EqMigrationTest.
    testImplementation(libs.mockk)
    // Media3's own fakes (a real ExoPlayer on a fake clock): ResolveFirstMediaSourcePlayerTest.
    testImplementation("androidx.media3:media3-test-utils:${libs.versions.media3.get()}")
    testImplementation("androidx.media3:media3-test-utils-robolectric:${libs.versions.media3.get()}")

    // Instrumented: the real pitch engine on a phone (SignalsmithPitchStageTest).
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation(libs.truth)
}
