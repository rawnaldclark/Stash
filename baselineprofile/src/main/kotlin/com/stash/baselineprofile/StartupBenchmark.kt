package com.stash.baselineprofile

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Cold start to Home on the benchmark app, the way a sideloaded install meets it:
 *
 * - [startupNoCompilation]: nothing compiled ahead of time (`cmd package compile --reset`), as on the first days after
 *   an install or update from GitHub or Obtainium, before Android's idle maintenance compiles the app.
 * - [startupBaselineProfile]: the shipped Baseline Profile installed (by profileinstaller) and compiled
 *   (`speed-profile`), as once Android has compiled the app with it.
 *
 * Run like the generator (see [BaselineProfileGenerator]) against the minified `benchmark` build:
 * `adb shell am instrument -w -e class com.stash.baselineprofile.StartupBenchmark com.stash.baselineprofile/androidx.test.runner.AndroidJUnitRunner`.
 * Results (and a Perfetto trace per start) land in /sdcard/Android/media/com.stash.baselineprofile/additional_test_output/.
 */
@RunWith(AndroidJUnit4::class)
class StartupBenchmark {

    @get:Rule
    val rule = MacrobenchmarkRule()

    @Test
    fun startupNoCompilation() = startup(CompilationMode.None())

    @Test
    fun startupBaselineProfile() = startup(CompilationMode.Partial(BaselineProfileMode.Require))

    private fun startup(mode: CompilationMode) = rule.measureRepeated(
        packageName = targetPackage,
        metrics = listOf(StartupTimingMetric(), FrameTimingMetric()),
        compilationMode = mode,
        startupMode = StartupMode.COLD,
        iterations = 10,
    ) {
        startToHome()
    }
}
