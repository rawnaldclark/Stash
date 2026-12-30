package com.stash.core.media.equalizer.dsp

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.media.equalizer.EqPlan
import com.stash.core.media.equalizer.LoudnessState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Test

/**
 * The volume boost as the listener meets it: exactly as much louder as it says where the song leaves room, held under
 * the ceiling and free of clipping where it doesn't, without a click on the way up or down, and gone from the path
 * when it is off.
 */
class FloatDspChainBoostTest {
    private companion object {
        const val RATE = 48_000
        const val BUFFER = 480 // 10 ms: what the output stage hands over at a time

        /** As in [FloatDspChainEqTest]: what a move of the equalizer may leave above 4 kHz under a 0.25 tone. */
        const val CLICK_FREE = 3e-5
    }

    private var loudness = LoudnessState(enabled = false)

    private fun chain() = FloatDspChain({ EqPlan.OFF }, { loudness }).apply { configure(RATE, 2) }

    /** As the output stage runs it: through the chain while it is active, past it (noted) while not. */
    private fun FloatDspChain.run(x: FloatArray, before: (Int) -> Unit = {}): FloatArray {
        val y = x.copyOf()
        var frame = 0
        while (frame < x.size / 2) {
            before(frame)
            val n = minOf(BUFFER, x.size / 2 - frame)
            val block = y.copyOfRange(frame * 2, (frame + n) * 2)
            if (isActive()) process(block, n) else bypassed()
            block.copyInto(y, frame * 2)
            frame += n
        }
        return y
    }

    private fun sine(hz: Double, seconds: Double, amplitude: Float) = FloatArray((RATE * seconds).toInt() * 2) {
        (amplitude * sin(2 * PI * hz * (it / 2) / RATE)).toFloat()
    }

    /** A kick on every beat over a bass line and a chord, its peak at [peak]. */
    private fun song(seconds: Double, peak: Float): FloatArray {
        val x = DoubleArray((RATE * seconds).toInt()) { n ->
            val t = n.toDouble() / RATE
            val k = (n % (RATE / 2)).toDouble() / RATE
            exp(-k / 0.12) * sin(2 * PI * (48.0 * k + 1.6 * (1 - exp(-k / 0.02)))) + 0.45 * sin(2 * PI * 55.0 * t) +
                0.12 * (sin(2 * PI * 220.0 * t) + sin(2 * PI * 277.18 * t) + sin(2 * PI * 329.63 * t))
        }
        val most = x.maxOf { abs(it) }
        return FloatArray(x.size * 2) { (x[it / 2] * peak / most).toFloat() }
    }

    private fun rms(x: FloatArray, from: Int = 0): Double {
        var sum = 0.0
        for (i in from until x.size) sum += x[i].toDouble() * x[i]
        return sqrt(sum / (x.size - from))
    }

    private fun db(ratio: Double) = 20 * log10(ratio)

    @Test fun `where the song leaves room it is exactly that much louder, and nothing else`() {
        for (boost in listOf(1f, 6f, LoudnessState.BOOST_MAX_DB)) {
            loudness = LoudnessState(enabled = false, boostDb = boost)
            val c = chain()
            val x = song(seconds = 2.0, peak = 0.25f)
            val y = c.run(x)
            val lag = c.latencyFrames * 2
            val gain = FloatDspChain.dbToLinear(boost)
            for (i in 0 until x.size - lag) assertWithMessage("+$boost dB, sample $i").that(y[i + lag]).isEqualTo(x[i] * gain)
            assertThat(c.limitedFrames).isEqualTo(0L)
        }
    }

    @Test fun `it plays on top of a song's own loudness gain, and with normalization off`() {
        val x = sine(440.0, seconds = 1.0, amplitude = 0.2f)
        for ((state, want) in listOf(
            LoudnessState(enabled = true, currentTrackGainDb = -6f, boostDb = 6f) to 0.0,
            LoudnessState(enabled = true, currentTrackGainDb = 3f, boostDb = 6f) to 9.0,
            LoudnessState(enabled = false, currentTrackGainDb = -6f, boostDb = 6f) to 6.0,
        )) {
            loudness = state
            val y = chain().run(x)
            assertWithMessage("$state").that(db(rms(y, from = RATE) / rms(x, from = RATE))).isWithin(0.05).of(want)
        }
    }

    @Test fun `a song with no room left - louder, never over the ceiling, whatever the boost`() {
        val x = song(seconds = 4.0, peak = 1f)
        var last = rms(x)
        for (boost in 3..LoudnessState.BOOST_MAX_DB.toInt()) {
            loudness = LoudnessState(enabled = false, boostDb = boost.toFloat())
            val c = chain()
            val y = c.run(x)
            assertWithMessage("+$boost dB").that(y.maxOf { abs(it) }).isAtMost(LookAheadLimiter.CEILING)
            assertThat(c.limitedFrames).isGreaterThan(0L)
            val now = rms(y)
            assertWithMessage("+$boost dB is louder than one less").that(now).isGreaterThan(last)
            last = now
        }
    }

    /** The harmonics of [hz] in the last second of [y] against the tone, as a share. */
    private fun distortion(y: FloatArray, hz: Int): Double {
        val start = y.size / 2 - RATE
        fun level(f: Int): Double {
            var re = 0.0
            var im = 0.0
            for (n in 0 until RATE) {
                val w = 2 * PI * f * n / RATE
                re += y[(start + n) * 2] * cos(w)
                im += y[(start + n) * 2] * sin(w)
            }
            return hypot(re, im)
        }
        return sqrt((2..12).sumOf { level(hz * it).let { v -> v * v } }) / level(hz)
    }

    @Test fun `the hardest thing for a limiter, a deep bass note at full scale, stays clean at the most boost`() {
        loudness = LoudnessState(enabled = false, boostDb = LoudnessState.BOOST_MAX_DB)
        for ((hz, most) in listOf(40 to 0.02, 60 to 0.01, 100 to 0.001, 440 to 0.001)) {
            val y = chain().run(sine(hz.toDouble(), seconds = 3.0, amplitude = 0.99f))
            assertWithMessage("$hz Hz").that(distortion(y, hz)).isLessThan(most)
        }
    }

    /** What a 4 kHz high-pass leaves of the left channel: of a low tone nothing, of a click plenty ([FloatDspChainEqTest]). */
    private fun clickResidual(y: FloatArray): Double {
        fun highPass(x: DoubleArray, q: Double): DoubleArray {
            val w0 = 2 * PI * 4_000.0 / RATE
            val c = cos(w0)
            val al = sin(w0) / (2 * q)
            val a0 = 1 + al
            val b0 = (1 + c) / 2 / a0
            val b1 = -(1 + c) / a0
            val a1 = -2 * c / a0
            val a2 = (1 - al) / a0
            var s1 = 0.0
            var s2 = 0.0
            return DoubleArray(x.size) { n ->
                val v = b0 * x[n] + s1
                s1 = b1 * x[n] - a1 * v + s2
                s2 = b0 * x[n] - a2 * v
                v
            }
        }
        val r = highPass(highPass(DoubleArray(y.size / 2) { y[it * 2].toDouble() }, 0.5412), 1.3066)
        return (200 until r.size).maxOf { abs(r[it]) }
    }

    @Test fun `set to the most and back to off under a playing song - no click either way, and off, it leaves the path`() {
        val c = chain()
        val on = RATE
        val off = 3 * RATE
        val y = c.run(sine(100.0, seconds = 6.0, amplitude = 0.25f)) { frame ->
            loudness = LoudnessState(enabled = false, boostDb = if (frame in on until off) LoudnessState.BOOST_MAX_DB else 0f)
        }
        val residual = clickResidual(y)
        assertWithMessage("high-passed residual $residual").that(residual).isLessThan(CLICK_FREE)
        // Off for a while: not in the path, and what goes through is the input, bit for bit.
        assertThat(c.isActive()).isFalse()
        assertThat(c.latencyFrames).isEqualTo(0)
        val after = sine(440.0, seconds = 0.5, amplitude = 0.7f)
        assertThat(c.run(after)).isEqualTo(after)
    }

    @Test fun `turned up under a loud song, it waits for the limiter - never over the ceiling on the way`() {
        val x = song(seconds = 3.0, peak = 0.89f)
        // Every place in the beat the move can land on.
        for (at in 0 until 8) {
            val from = RATE + at * RATE / 16
            loudness = LoudnessState(enabled = false)
            val y = chain().run(x) { frame ->
                loudness = LoudnessState(enabled = false, boostDb = if (frame >= from) LoudnessState.BOOST_MAX_DB else 0f)
            }
            assertWithMessage("from frame $from").that(y.maxOf { abs(it) }).isAtMost(LookAheadLimiter.CEILING)
        }
    }

    @Test fun `it rises over a tenth of a second, not at once`() {
        val c = chain()
        val x = FloatArray(RATE * 2) { 0.1f }
        val y = c.run(x) { frame -> loudness = LoudnessState(enabled = false, boostDb = if (frame >= RATE / 2) 6f else 0f) }
        fun gainAt(ms: Int) = y[(RATE / 2 + RATE * ms / 1000) * 2] / 0.1f
        assertThat(gainAt(40)).isLessThan(1.5f)
        assertThat(gainAt(200)).isWithin(1e-3f).of(FloatDspChain.dbToLinear(6f))
        for (f in 1 until y.size / 2) assertThat(abs(y[f * 2] - y[(f - 1) * 2])).isLessThan(2e-4f)
    }

    @Test fun `after a seek it is there from the first frame`() {
        loudness = LoudnessState(enabled = true, boostDb = 6f)
        val c = chain()
        c.run(sine(440.0, seconds = 0.5, amplitude = 0.2f))
        c.reset()
        val x = sine(440.0, seconds = 0.5, amplitude = 0.2f)
        val y = c.run(x)
        val lag = c.latencyFrames * 2
        for (i in 0 until x.size - lag) assertThat(y[i + lag]).isEqualTo(x[i] * FloatDspChain.dbToLinear(6f))
    }
}
