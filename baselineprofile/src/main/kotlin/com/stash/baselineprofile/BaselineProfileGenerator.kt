package com.stash.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Records the app's Baseline Profile (what ART compiles ahead of time) from the journeys users take most: a cold start
 * to Home, Home scrolled, Now Playing, a playlist and an artist from Library, every tab.
 *
 * Recorded by hand on a phone with Android 13 or newer (no root needed), never by a build. Use the non-minified
 * benchmark app with a real library in it (app/src/benchmark/.../BenchmarkDataLoader):
 *
 * ```
 * ./gradlew :app:assembleNonMinifiedBenchmark :baselineprofile:assembleNonMinifiedBenchmark -Pstash.benchmark=true
 * adb install -r app/build/outputs/apk/nonMinifiedBenchmark/app-nonMinifiedBenchmark.apk
 * adb install -r baselineprofile/build/outputs/apk/nonMinifiedBenchmark/baselineprofile-nonMinifiedBenchmark.apk
 * adb shell am instrument -w -e class com.stash.baselineprofile.BaselineProfileGenerator \
 *     -e androidx.benchmark.enabledRules BaselineProfile \
 *     com.stash.baselineprofile/androidx.test.runner.AndroidJUnitRunner
 * adb pull /sdcard/Android/media/com.stash.baselineprofile/ .
 * ```
 *
 * Then both recordings make the one file:
 *
 * ```
 * LC_ALL=C sort -u -o app/src/main/baselineProfiles/baseline-prof.txt \
 *     BaselineProfileGenerator_journeys-baseline-prof.txt BaselineProfileGenerator_startup-startup-prof.txt
 * ```
 *
 * (`sort` with both files named, not `cat` into it: a recording's last line has no line end, and `cat` would join it
 * to the next file's first rule.)
 *
 * Not with `connectedAndroidTest` or any Gradle install task: those install on every phone plugged in.
 *
 * The startup recording is not used as a startup profile (`startup-prof.txt`, R8's dex layout): with one, two builds of
 * the same source gave different dex files (R8 placed some merged classes' code in another order each time; AGP
 * 8.9.1, 2026-12-12), and without one they are byte for byte the same. A build anyone can repeat is worth more than
 * the layout.
 *
 * The app does a little more or less from one start to the next (a refresh due, a network answer), so its profile never
 * comes out the same twice and the rule runs every iteration it is allowed: [MAX_ITERATIONS] keeps a recording to a
 * few minutes of a phone's battery. The iterations add up: the app keeps one profile until the rule resets it.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    /** Only the cold start to Home, recorded on its own so the start's rules are complete. */
    @Test
    fun startup() = rule.collect(
        packageName = targetPackage,
        maxIterations = MAX_ITERATIONS,
        includeInStartupProfile = true,
        filterPredicate = { notBenchmarkOnly(it) },
    ) {
        startToHome()
    }

    /** Every journey: the Baseline Profile. */
    @Test
    fun journeys() = rule.collect(
        packageName = targetPackage,
        maxIterations = MAX_ITERATIONS,
        includeInStartupProfile = false,
        filterPredicate = { notBenchmarkOnly(it) },
    ) {
        startToHome()
        journey("Home scrolled") { scrollHome() }
        journey("Now Playing") { openNowPlaying() }
        journey("a playlist") { openLibraryPlaylist() }
        journey("an artist") { openArtistPage() }
        journey("every tab") { switchTabs() }
    }

    private companion object {
        /** The rule's default is 15: a quarter of an hour of journeys at full load, for a profile that never settles. */
        const val MAX_ITERATIONS = 5

        /** Leaves out the loader only the benchmark app has (app/src/benchmark): the release app has no such class. */
        fun notBenchmarkOnly(rule: String): Boolean = "com/stash/app/benchmark/" !in rule
    }
}
