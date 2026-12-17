package com.stash.core.media.equalizer.dsp

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Expect
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.log10
import kotlin.math.sqrt
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tuning's real engine (Signalsmith Stretch, through JNI) on a phone: retuning to A = 432 Hz moves
 * every partial by exactly 432/440 at the same speed, at 44.1 and 96 kHz.
 *
 * A synthesized chord (an A at 440 Hz with harmonics at 880 and 1320, over a low A at 55 and a low
 * E at 82.41: two bass notes a fourth apart, the hardest case for a phase vocoder's resolution)
 * goes through the stage in the output stage's own chunks of 2048 frames, followed by the stage's
 * latency of silence (how the output stage drains it at end of stream). Then:
 *  - an FFT finds every peak at hz x 432/440 within 0.5 Hz, for the chord and for each bass note
 *    alone (every partial is checked before the test fails; the readings, and the strongest
 *    peaks between 75 and 90 Hz, go to the instrumentation output as `stash_tuning`);
 *  - a one-second tone burst comes out one second long, delayed by the latency the stage reports
 *    (within 1 ms: the app's position and its end-of-stream tail trust that number);
 *  - a minute of beats keeps its tempo: no beat drifts more than 5 ms and the fitted tempo ratio is
 *    1 within 1e-5 (a shift done as a slowdown would be 432/440, the last beat 1.1 s late).
 *
 * The host test (src/test/cpp, run in CI) checks the same engine code without a phone.
 *
 * Run: ./gradlew :core:media:connectedDebugAndroidTest (on a phone).
 */
@RunWith(AndroidJUnit4::class)
class SignalsmithPitchStageTest {

    @get:Rule val expect: Expect = Expect.create()

    private val factor = 432f / 440f
    private val chord = doubleArrayOf(55.0, 82.41, 440.0, 880.0, 1320.0)

    @Test fun engineLoadsOnThisPhone() {
        assertWithMessage("libstash_tuning.so did not load").that(SignalsmithPitchStage.isAvailable).isTrue()
    }

    @Test fun retunesEveryPartialTo432At44k() = checkPeaks(44_100, chord)

    @Test fun retunesEveryPartialTo432At96k() = checkPeaks(96_000, chord)

    @Test fun retunesLoneBassNotesTo432At44k() {
        checkPeaks(44_100, doubleArrayOf(55.0))
        checkPeaks(44_100, doubleArrayOf(82.41))
    }

    @Test fun retunesLoneBassNotesTo432At96k() {
        checkPeaks(96_000, doubleArrayOf(55.0))
        checkPeaks(96_000, doubleArrayOf(82.41))
    }

    @Test fun keepsLengthAndReportsItsLatencyAt44k() = checkTiming(44_100)

    @Test fun keepsLengthAndReportsItsLatencyAt96k() = checkTiming(96_000)

    @Test fun keepsTheTempoOverAMinuteAt44k() = checkTempo(44_100)

    @Test fun keepsTheTempoOverAMinuteAt48k() = checkTempo(48_000)

    private fun checkPeaks(rate: Int, partials: DoubleArray) {
        val seconds = 4.0
        val n = (rate * seconds).toInt()
        val input = FloatArray(n * CH)
        for (f in 0 until n) {
            var v = 0.0
            for (p in partials) v += 0.15 * sin(2 * PI * p * f / rate)
            input[f * CH] = v.toFloat()
            input[f * CH + 1] = v.toFloat()
        }
        val (out, latency) = run(rate, input, n)

        // A clean stretch from 0.5 s after the stage filled up, a power of two long.
        val segment = if (rate > 48_000) 1 shl 18 else 1 shl 17
        val start = latency + rate / 2
        check(start + segment <= n + latency) { "test signal too short" }
        val spectrum = magnitudeSpectrum(out, start, segment, padTo = segment * 4)
        val binHz = rate.toDouble() / (segment * 4)
        val readings = partials.map { p -> p to peakNear(spectrum, p * factor, binHz, searchHz = 3.0) }
        val line = "$rate Hz, latency $latency: " +
            readings.joinToString("; ") { (p, got) -> "${fmt(p)} -> ${fmt(got)} (want ${fmt(p * factor)})" } +
            " | peaks 75-90 Hz: " + localPeaks(spectrum, binHz, 75.0, 90.0)
        report(line)
        for ((p, got) in readings) {
            expect.withMessage("$p Hz at $rate Hz should come out at ${fmt(p * factor)} Hz [$line]")
                .that(got).isWithin(0.5).of(p * factor)
        }
    }

    private fun fmt(v: Double) = "%.2f".format(java.util.Locale.ROOT, v)

    /** Adds [line] to the instrumentation output (`am instrument -r` prints it as `stash_tuning`). */
    private fun report(line: String) {
        val status = Bundle().apply { putString("stash_tuning", line) }
        // 2 is an in-progress status, as androidx.benchmark sends its results.
        InstrumentationRegistry.getInstrumentation().sendStatus(2, status)
    }

    /** The local maxima between [lo] and [hi] Hz within 40 dB of the strongest, as "hz (dB)". */
    private fun localPeaks(mag: DoubleArray, binHz: Double, lo: Double, hi: Double): String {
        val a = (lo / binHz).toInt().coerceAtLeast(1)
        val b = (hi / binHz).toInt().coerceAtMost(mag.size - 2)
        var top = 1e-30
        for (i in a..b) top = maxOf(top, mag[i])
        val found = (a..b).filter { mag[it] >= mag[it - 1] && mag[it] >= mag[it + 1] && mag[it] > top * 0.01 }
        return if (found.isEmpty()) "none" else found.joinToString(", ") {
            "${fmt(it * binHz)} (${"%.0f".format(java.util.Locale.ROOT, 20 * log10(mag[it] / top))} dB)"
        }
    }

    private fun checkTiming(rate: Int) {
        val n = rate * 3
        val input = FloatArray(n * CH)
        val on = rate // burst from 1.0 s ...
        val off = 2 * rate // ... to 2.0 s
        val edge = rate / 100 // 10 ms raised-cosine edges, no clicks
        for (f in on until off) {
            val ramp = when {
                f - on < edge -> 0.5 - 0.5 * cos(PI * (f - on) / edge)
                off - f < edge -> 0.5 - 0.5 * cos(PI * (off - f) / edge)
                else -> 1.0
            }
            val v = (0.3 * ramp * sin(2 * PI * 440.0 * f / rate)).toFloat()
            input[f * CH] = v
            input[f * CH + 1] = v
        }
        val (out, latency) = run(rate, input, n)
        // The output with the stage's fill-up cut off lines up with the input.
        val aligned = out.copyOfRange(latency * CH, out.size)
        // The position the app reports and the end-of-stream tail both trust the reported latency,
        // so the real delay must match it closely: 1 ms (an ending clipped by more would show).
        val ms = rate / 1000.0

        val delay = centroid(out) - centroid(input)
        val inSpan = span(input, rate)
        val outSpan = span(aligned, rate)
        val (inStart, _) = edges(input, rate)
        val (outStart, _) = edges(aligned, rate)
        report(
            "$rate Hz burst: delay ${fmt(delay / ms)} ms vs latency ${fmt(latency / ms)} ms; " +
                "onset ${fmt((outStart - inStart) / ms)} ms, length ${fmt((outSpan - inSpan) / ms)} ms",
        )
        assertWithMessage("burst delay (frames) vs reported latency $latency").that(delay)
            .isWithin(1.0 * ms).of(latency.toDouble())
        assertWithMessage("burst length out (frames) vs in ($inSpan)").that(outSpan.toDouble())
            .isWithin(5.0 * ms).of(inSpan.toDouble())
        assertWithMessage("burst onset after removing the reported latency").that(outStart.toDouble())
            .isWithin(5.0 * ms).of(inStart.toDouble())
    }

    /**
     * Tuning must lower the pitch and leave the tempo alone. A slowed-down shift (432/440 as a speed)
     * would make a minute last 61.1 s: the last beat 1.1 s late. A minute of beats at 120 a minute
     * (30 ms raised-cosine bursts of 1 kHz) goes through the stage. Each beat's energy centroid in
     * the output, minus the reported latency, is compared with the input's. The engine may smear a
     * short burst by the same few ms every time (no tempo change), so the check is on drift: every
     * beat within 5 ms of the average offset (a slowed shift drifts 1,100 ms by the last), and the
     * fitted tempo ratio (output beat times against input beat times) within 1e-5 of 1 (a slowed
     * shift is 0.018 away).
     */
    private fun checkTempo(rate: Int) {
        val seconds = 60
        val n = rate * seconds
        val input = FloatArray(n * CH)
        val beat = rate / 2 // 120 beats a minute
        val len = rate * 30 / 1000
        val beats = (0 until n / beat).map { it * beat + rate / 4 } // first beat at 0.25 s
        for (b in beats) {
            for (i in 0 until len) {
                val env = 0.5 - 0.5 * cos(2 * PI * i / len)
                val v = (0.4 * env * sin(2 * PI * 1000.0 * i / rate)).toFloat()
                input[(b + i) * CH] = v
                input[(b + i) * CH + 1] = v
            }
        }
        val (out, latency) = run(rate, input, n)
        val ms = rate / 1000.0
        val half = beat / 2
        val inTimes = beats.map { centroidIn(input, it - half / 2, it + half) }
        val outTimes = beats.map { centroidIn(out, it + latency - half / 2, it + latency + half) - latency }
        val offsets = inTimes.zip(outTimes) { a, b -> (b - a) / ms }
        // Least-squares slope of output beat times against input beat times: the tempo ratio.
        val mx = inTimes.average()
        val my = outTimes.average()
        var sxy = 0.0
        var sxx = 0.0
        for (i in inTimes.indices) {
            sxy += (inTimes[i] - mx) * (outTimes[i] - my)
            sxx += (inTimes[i] - mx) * (inTimes[i] - mx)
        }
        val ratio = sxy / sxx
        val mean = offsets.average()
        val drift = offsets.maxOf { abs(it - mean) }
        report(
            "$rate Hz tempo: ${beats.size} beats over $seconds s, offset ${fmt(mean)} ms (first ${fmt(offsets.first())}, " +
                "last ${fmt(offsets.last())}), worst drift ${fmt(drift)} ms, ratio ${"%.7f".format(java.util.Locale.ROOT, ratio)}",
        )
        assertWithMessage("worst beat drift (ms) over a minute at $rate Hz").that(drift).isLessThan(5.0)
        assertWithMessage("tempo ratio at $rate Hz").that(ratio).isWithin(1e-5).of(1.0)
    }

    /** Energy-weighted mean frame index of channel 0 between frames [from] and [to]. */
    private fun centroidIn(s: FloatArray, from: Int, to: Int): Double {
        var e = 0.0
        var m = 0.0
        for (f in maxOf(0, from) until minOf(to, s.size / CH)) {
            val v = s[f * CH].toDouble()
            e += v * v
            m += v * v * f
        }
        return m / e
    }

    /** Runs [input] ([n] stereo frames) through a fresh stage at 432, then drains it with silence. */
    private fun run(rate: Int, input: FloatArray, n: Int): Pair<FloatArray, Int> {
        val stage = SignalsmithPitchStage.create(rate, CH)
        assertWithMessage("stage for $rate Hz").that(stage).isNotNull()
        stage!!
        try {
            stage.setFactor(factor)
            val latency = stage.latencyFrames
            assertThat(latency).isGreaterThan(0)
            val total = n + latency
            val out = FloatArray(total * CH)
            System.arraycopy(input, 0, out, 0, input.size) // the tail region stays silent
            val chunk = FloatArray(CHUNK * CH)
            var f = 0
            while (f < total) {
                val frames = minOf(CHUNK, total - f)
                System.arraycopy(out, f * CH, chunk, 0, frames * CH)
                stage.process(chunk, frames)
                System.arraycopy(chunk, 0, out, f * CH, frames * CH)
                f += frames
            }
            return out to latency
        } finally {
            stage.release()
        }
    }

    /** Energy-weighted mean frame index of channel 0. */
    private fun centroid(s: FloatArray): Double {
        var e = 0.0
        var m = 0.0
        for (f in 0 until s.size / CH) {
            val v = s[f * CH].toDouble()
            e += v * v
            m += v * v * f
        }
        return m / e
    }

    /** First and last frame where the 10 ms RMS envelope of channel 0 is over half its peak. */
    private fun edges(s: FloatArray, rate: Int): Pair<Int, Int> {
        val win = rate / 100
        val frames = s.size / CH
        val env = DoubleArray(frames)
        var acc = 0.0
        for (f in 0 until frames) {
            val v = s[f * CH].toDouble()
            acc += v * v
            if (f >= win) {
                val o = s[(f - win) * CH].toDouble()
                acc -= o * o
            }
            env[f] = sqrt(maxOf(acc, 0.0) / win)
        }
        val half = env.max() / 2
        val first = env.indexOfFirst { it > half }
        val last = env.indexOfLast { it > half }
        return first to last
    }

    private fun span(s: FloatArray, rate: Int): Int = edges(s, rate).let { (a, b) -> b - a }

    /** |FFT| of a Hann-windowed stretch of channel 0, zero-padded to [padTo] (a power of two). */
    private fun magnitudeSpectrum(s: FloatArray, start: Int, length: Int, padTo: Int): DoubleArray {
        val re = DoubleArray(padTo)
        val im = DoubleArray(padTo)
        for (i in 0 until length) {
            val w = 0.5 - 0.5 * cos(2 * PI * i / (length - 1))
            re[i] = s[(start + i) * CH] * w
        }
        fft(re, im)
        return DoubleArray(padTo / 2) { sqrt(re[it] * re[it] + im[it] * im[it]) }
    }

    /** The strongest peak within [searchHz] of [hz], refined by a parabola through log magnitudes. */
    private fun peakNear(mag: DoubleArray, hz: Double, binHz: Double, searchHz: Double): Double {
        val lo = ((hz - searchHz) / binHz).toInt().coerceAtLeast(1)
        val hi = ((hz + searchHz) / binHz).toInt().coerceAtMost(mag.size - 2)
        var k = lo
        for (i in lo..hi) if (mag[i] > mag[k]) k = i
        val a = ln(mag[k - 1] + 1e-30)
        val b = ln(mag[k] + 1e-30)
        val c = ln(mag[k + 1] + 1e-30)
        val denom = a - 2 * b + c
        val offset = if (abs(denom) < 1e-12) 0.0 else 0.5 * (a - c) / denom
        return (k + offset) * binHz
    }

    /** In-place iterative radix-2 FFT; [re].size must be a power of two. */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang)
            val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0
                var ci = 0.0
                for (k in 0 until len / 2) {
                    val ar = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val ai = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k + len / 2] = re[i + k] - ar
                    im[i + k + len / 2] = im[i + k] - ai
                    re[i + k] += ar
                    im[i + k] += ai
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
    }

    private companion object {
        const val CH = 2
        /** The output stage's chunk size (ConvertingWriter.DEFAULT_CHUNK_FRAMES). */
        const val CHUNK = 2048
    }
}
