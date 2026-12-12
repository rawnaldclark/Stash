package com.stash.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Records the app's Baseline Profile (what ART compiles ahead of time) and its startup profile (what R8 puts first in
 * the dex), from the journeys users take most: a cold start to Home, Home scrolled, Now Playing, a playlist from
 * Library, every tab.
 *
 * Recorded by hand on a phone with Android 13 or newer (no root needed), never by a build. Use the non-minified
 * benchmark app with a real library in it (app/src/benchmark/.../BenchmarkDataLoader):
 *
 * ```
 * ./gradlew :app:assembleNonMinifiedBenchmark :baselineprofile:assembleNonMinifiedBenchmark -Pstash.benchmark=true
 * adb install -r app/build/outputs/apk/nonMinifiedBenchmark/app-nonMinifiedBenchmark.apk
 * adb install -r baselineprofile/build/outputs/apk/nonMinifiedBenchmark/baselineprofile-nonMinifiedBenchmark.apk
 * adb shell am instrument -w -e class com.stash.baselineprofile.BaselineProfileGenerator \
 *     com.stash.baselineprofile/androidx.test.runner.AndroidJUnitRunner
 * adb pull /sdcard/Android/media/com.stash.baselineprofile/additional_test_output/ .
 * ```
 *
 * Then `BaselineProfileGenerator_journeys-baseline-prof.txt` becomes app/src/main/baselineProfiles/baseline-prof.txt
 * and `BaselineProfileGenerator_startup-startup-prof.txt` becomes app/src/main/baselineProfiles/startup-prof.txt (AGP
 * takes that file name as the startup profile, and only that one). Not with `connectedAndroidTest` or any Gradle
 * install task: those install on every phone plugged in.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    /** Only the cold start to Home: what the startup profile holds, so R8 puts exactly that first. */
    @Test
    fun startup() = rule.collect(packageName = targetPackage, includeInStartupProfile = true) {
        startToHome()
    }

    /** Every journey: the Baseline Profile. */
    @Test
    fun journeys() = rule.collect(packageName = targetPackage, includeInStartupProfile = false) {
        startToHome()
        scrollHome()
        openNowPlaying()
        openLibraryPlaylist()
        openArtistPage()
        switchTabs()
    }
}
