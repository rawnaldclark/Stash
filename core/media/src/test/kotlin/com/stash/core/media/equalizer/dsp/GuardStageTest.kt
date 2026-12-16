package com.stash.core.media.equalizer.dsp

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * The limiter's look-ahead delay put in and taken out under a playing song ([GuardStage]): by a crossfade, never a
 * glide, so no frame is ever read from anywhere but now or exactly the delay back (no pitch moves); no click; the
 * reported delay changes once; and exactly the limiter's output (or exactly the input) once the fade is done.
 */
class GuardStageTest {

    private companion object {
        const val RATE = 48_000
        const val BUFFER = 480
        const val HOLD = (RATE * GuardStage.HOLD_MS / 1000).toInt()
        const val FADE = (RATE * GuardStage.FADE_MS / 1000).toInt()

        /** The most high-passed residual a move may leave under a 0.25 tone (FloatDspChainEqTest's CLICK_FREE). */
        const val CLICK_FREE = 3e-5
    }

    private fun guard(channels: Int = 1) = GuardStage().apply { configure(RATE, channels) }

    /** Runs [x] through in buffers, [wanted] asked per buffer by its first frame's index; the latency after each. */
    private fun GuardStage.run(
        x: FloatArray,
        latencies: MutableList<Int>? = null,
        channels: Int = 1,
        wanted: (Int) -> Boolean,
    ): FloatArray {
        val y = x.copyOf()
        val total = y.size / channels
        var at = 0
        while (at < total) {
            val n = minOf(BUFFER, total - at)
            val w = wanted(at)
            process(y, at, n, wanted = w, limit = w)
            latencies?.add(latencyFrames)
            at += n
        }
        return y
    }

    private fun sine(frames: Int, hz: Double, amplitude: Float, phase: Double = 0.0) =
        FloatArray(frames) { amplitude * sin(2 * PI * hz * it / RATE + phase).toFloat() }

    /**
     * What a 4th-order high-pass at 4 kHz leaves of [y]: of a 100 Hz tone, next to nothing (under 1e-7 of it); a
     * step, a click or a zipper is broadband and stands out. (FloatDspChainEqTest lists what moves of each kind leave.)
     */
    private fun clickResidual(y: FloatArray, from: Int = 200): Double {
        fun hp(x: DoubleArray, q: Double): DoubleArray {
            val w0 = 2 * PI * 4_000.0 / RATE
            val c = cos(w0)
            val al = sin(w0) / (2 * q)
            val a0 = 1 + al
            val b0 = (1 + c) / 2 / a0; val b1 = -(1 + c) / a0; val b2 = (1 + c) / 2 / a0
            val a1 = -2 * c / a0; val a2 = (1 - al) / a0
            var s1 = 0.0; var s2 = 0.0
            return DoubleArray(x.size) { n ->
                val v = b0 * x[n] + s1
                s1 = b1 * x[n] - a1 * v + s2
                s2 = b2 * x[n] - a2 * v
                v
            }
        }
        val r = hp(hp(DoubleArray(y.size) { y[it].toDouble() }, 0.5412), 1.3066)
        var worst = 0.0
        for (i in from until r.size) worst = maxOf(worst, abs(r[i]))
        return worst
    }

    /** How many times the reported delay changed from one buffer to the next. */
    private fun changes(latencies: List<Int>) = (1 until latencies.size).count { latencies[it] != latencies[it - 1] }

    @Test fun `not wanted, it is not in the path - no delay, not a sample touched`() {
        val g = guard()
        val x = sine(RATE, 440.0, 1.5f) // over the ceiling, and still untouched
        val y = g.run(x) { false }
        assertThat(y).isEqualTo(x)
        assertThat(g.latencyFrames).isEqualTo(0)
        assertThat(g.inPath).isFalse()
    }

    @Test fun `wanted at a stream's first frame it is in at once - its delay of silence, then the input bit for bit`() {
        val g = guard()
        val delay = g.limiter.delayFrames
        val x = sine(RATE / 2, 440.0, 0.5f)
        val y = g.run(x) { true }
        assertThat(g.latencyFrames).isEqualTo(delay)
        for (i in 0 until delay) assertThat(y[i]).isEqualTo(0f)
        for (i in delay until y.size) assertThat(y[i]).isEqualTo(x[i - delay])
    }

    @Test fun `wanted under a playing stream - the audio as it comes, a fade, then the limiter's exact output - the delay reported once`() {
        val g = guard()
        val delay = g.limiter.delayFrames
        val x = sine(RATE, 97.0, 0.5f)
        g.bypassed() // the stream has already played: the delay can only fade in
        val latencies = ArrayList<Int>()
        val start = 10 * BUFFER
        val y = g.run(x, latencies) { it >= start }
        // Untouched up to the change and while the limiter fills.
        for (i in 0 until start + delay) assertWithMessage("frame $i").that(y[i]).isEqualTo(x[i])
        // Faded: from the fade's end, the limiter's output, which under the ceiling is the input exactly, its delay behind.
        for (i in start + delay + FADE until y.size) assertWithMessage("frame $i").that(y[i]).isEqualTo(x[i - delay])
        // The reported delay went from none to the limiter's, once, at the change.
        assertThat(latencies[start / BUFFER - 1]).isEqualTo(0)
        assertThat(latencies.last()).isEqualTo(delay)
        assertThat(changes(latencies)).isEqualTo(1)
    }

    @Test fun `while it fades, every frame is the frame now and the frame exactly the delay back, their powers adding to one - no pitch moves`() {
        // Two signals through the same change: per frame, the two weights solved from both. A glide would read between
        // the samples (another delay each frame); a fade only mixes the two copies.
        val delay = guard().limiter.delayFrames
        val start = 10 * BUFFER
        val x1 = sine(RATE / 2, 97.0, 0.3f)
        val x2 = FloatArray(RATE / 2) { 0.3f * cos(2 * PI * 131.0 * it / RATE).toFloat() }
        val y1 = guard().apply { bypassed() }.run(x1) { it >= start }
        val y2 = guard().apply { bypassed() }.run(x2) { it >= start }
        var last = 0.0
        var solved = 0
        for (i in start + delay until start + delay + FADE) {
            val det = x1[i] * x2[i - delay] - x1[i - delay] * x2[i]
            if (abs(det) < 0.01) continue
            val now = (y1[i] * x2[i - delay] - x1[i - delay] * y2[i]) / det
            val back = (x1[i] * y2[i] - y1[i] * x2[i]) / det
            assertWithMessage("frame $i: powers").that(now * now + back * back).isWithin(1e-3f).of(1f)
            assertWithMessage("frame $i: the delayed copy only rises").that(back.toDouble()).isAtLeast(last - 1e-3)
            last = back.toDouble()
            solved++
        }
        assertThat(solved).isGreaterThan(FADE / 2)
        assertThat(last).isGreaterThan(0.99)
    }

    @Test fun `not wanted any more, it holds a second, fades out, and then touches nothing`() {
        val g = guard()
        val delay = g.limiter.delayFrames
        val inFor = RATE / 2
        val x = sine(inFor + HOLD + RATE / 2, 97.0, 0.5f)
        val latencies = ArrayList<Int>()
        val y = g.run(x, latencies) { it < inFor }
        // Still in through the hold (a slider dragged through flat doesn't send it out and back): the delayed input.
        for (i in delay until inFor + HOLD - BUFFER) assertWithMessage("frame $i").that(y[i]).isEqualTo(x[i - delay])
        assertThat(latencies[(inFor + HOLD) / BUFFER - 2]).isEqualTo(delay)
        assertThat(g.latencyFrames).isEqualTo(0)
        assertThat(g.inPath).isFalse()
        assertThat(changes(latencies)).isEqualTo(1) // in from the stream's start, out once
        val out = inFor + HOLD + BUFFER + FADE
        for (i in out until y.size) assertWithMessage("frame $i").that(y[i]).isEqualTo(x[i])
    }

    @Test fun `in and out under a tone - no click either way`() {
        for (hz in doubleArrayOf(97.0, 220.0)) for (phase in doubleArrayOf(0.0, PI / 3, 2 * PI / 3)) {
            val g = guard(channels = 1)
            val delay = g.limiter.delayFrames
            val x = sine(RATE * 3, hz, 0.25f, phase)
            g.bypassed()
            val on = RATE / 2
            val off = on + RATE / 2
            val y = g.run(x) { it in on until off }
            // eq-calc (eqcal/xfade2.py), the eased equal-power fade of 15 ms: at most 5.1e-6 over 97 to 220 Hz and their
            // phases. A plain (uneased) one leaves 2.3e-4; the delay put in at once, 0.19.
            val residual = clickResidual(y)
            assertWithMessage("$hz Hz, phase $phase: high-passed residual $residual").that(residual).isLessThan(CLICK_FREE)
            assertThat(g.inPath).isFalse() // all the way out again by the end
            val jumped = x.copyOf()
            for (i in jumped.indices.reversed()) if (i >= on + delay) jumped[i] = x[i - delay] else if (i >= on) jumped[i] = 0f
            assertThat(clickResidual(jumped)).isGreaterThan(5e-4)
        }
    }

    @Test fun `while it fills and fades in, a hot signal is already held under the ceiling`() {
        val g = guard(channels = 2)
        val x = FloatArray(RATE * 2 * 2) { 1.6f * sin(2 * PI * 110.0 * (it / 2) / RATE).toFloat() }
        g.bypassed()
        val y = g.run(x, channels = 2) { true }
        for (v in y) assertThat(abs(v)).isAtMost(LookAheadLimiter.CEILING)
    }

    @Test fun `in the tail of a stream nothing starts - the delay the output stage sized it by holds`() {
        // Out: wanted in the tail, it stays out (the tail was sized at no delay).
        val out = guard().apply { bypassed() }
        out.process(FloatArray(BUFFER), 0, BUFFER, wanted = true, limit = true, frozen = true)
        assertThat(out.latencyFrames).isEqualTo(0)
        assertThat(out.inPath).isFalse()
        // In: no longer wanted, for longer than the hold, it stays in and carries its last frames out.
        val g = guard()
        val delay = g.limiter.delayFrames
        val x = sine(RATE / 10, 440.0, 0.5f)
        g.run(x) { true }
        val tail = FloatArray(HOLD + BUFFER)
        g.process(tail, 0, tail.size, wanted = false, limit = false, frozen = true)
        assertThat(g.latencyFrames).isEqualTo(delay)
        for (i in 0 until delay) assertThat(tail[i]).isEqualTo(x[x.size - delay + i])
    }

    @Test fun `wanted again half way out - out first, then back in - no click`() {
        val g = guard()
        g.bypassed() // in by a fade, not at once: the tone's start is not a delay of silence then a step
        val x = sine(2 * RATE + HOLD, 97.0, 0.25f, phase = 0.4)
        val inFor = RATE / 2
        val back = inFor + HOLD + BUFFER // the fade out began a buffer before: two thirds of it done
        val y = g.run(x) { it < inFor || it >= back }
        assertThat(clickResidual(y)).isLessThan(CLICK_FREE)
        assertThat(g.latencyFrames).isEqualTo(g.limiter.delayFrames)
    }

    @Test fun `a stream boundary takes it back to its start - in at once if wanted, out if not`() {
        val g = guard()
        g.bypassed()
        g.run(FloatArray(RATE)) { true }
        g.reset()
        g.run(FloatArray(BUFFER)) { true }
        assertThat(g.latencyFrames).isEqualTo(g.limiter.delayFrames)
        g.reset()
        g.run(FloatArray(BUFFER)) { false }
        assertThat(g.latencyFrames).isEqualTo(0)
    }
}
