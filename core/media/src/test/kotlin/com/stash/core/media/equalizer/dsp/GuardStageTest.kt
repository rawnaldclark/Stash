package com.stash.core.media.equalizer.dsp

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * The limiter's look-ahead delay brought in and taken out under a playing song ([GuardStage]): no click, no jump in
 * time, a position that moves smoothly, and exactly the limiter's output (or exactly the input) once it has arrived.
 */
class GuardStageTest {

    private companion object {
        const val RATE = 48_000
        const val BUFFER = 480
        const val HOLD = (RATE * GuardStage.HOLD_MS / 1000).toInt()

        /** Frames a whole glide takes: the limiter's delay at [GuardStage.GLIDE_STEP] a frame. */
        fun glideFrames(delay: Int) = (delay / GuardStage.GLIDE_STEP).toInt() + 1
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
            process(y, at, n, wanted(at))
            latencies?.add(latencyFrames)
            at += n
        }
        return y
    }

    private fun sine(frames: Int, hz: Double, amplitude: Float) =
        FloatArray(frames) { amplitude * sin(2 * PI * hz * it / RATE).toFloat() }

    /**
     * What a 4th-order high-pass at 4 kHz leaves of [y]: of a 100 Hz tone, next to nothing (under 1e-7 of it); a
     * step, a click or a zipper is broadband and stands out. (FloatDspChainEqTest lists what moves of each kind leave.)
     */
    private fun clickResidual(y: FloatArray, from: Int = 200): Double {
        fun hp(x: DoubleArray, q: Double): DoubleArray {
            val w0 = 2 * PI * 4_000.0 / RATE
            val c = kotlin.math.cos(w0)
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

    @Test fun `wanted under a playing stream, the delay glides in - never back, never a skip, then the limiter's exact output`() {
        val g = guard()
        val delay = g.limiter.delayFrames
        val slope = 5e-6f
        val n = 10 * BUFFER + glideFrames(delay) + RATE / 2
        val x = FloatArray(n) { it * slope } // a ramp: where in time each frame is read from, read off its value
        g.bypassed() // the stream has already played: the delay can only glide in
        val latencies = ArrayList<Int>()
        val start = 10 * BUFFER
        val y = g.run(x, latencies) { it >= start }
        // Each frame is read from a little further back than the last, never from before it and never skipping ahead:
        // the time the listener hears runs on, 0.2 % slower, for as long as the glide lasts.
        for (i in 1 until n) {
            val step = y[i] - y[i - 1]
            assertWithMessage("frame $i").that(step).isGreaterThan(0f)
            assertWithMessage("frame $i").that(step).isAtMost(slope * 1.01f + 2e-7f)
        }
        // The reported delay rises one frame at a time, no faster than the glide.
        for (i in 1 until latencies.size) assertThat(latencies[i] - latencies[i - 1]).isIn(0..2)
        assertThat(latencies.last()).isEqualTo(delay)
        // Arrived: the limiter's own output, which under the ceiling is the input exactly, its delay behind.
        val arrived = start + glideFrames(delay) + 2 * BUFFER
        for (i in arrived until n) assertThat(y[i]).isEqualTo(x[i - delay])
    }

    @Test fun `not wanted any more, it holds a second, glides out, and then touches nothing`() {
        val g = guard()
        val delay = g.limiter.delayFrames
        val slope = 5e-6f
        val inFor = RATE / 2
        val n = inFor + HOLD + glideFrames(delay) + RATE / 2
        val x = FloatArray(n) { it * slope }
        val latencies = ArrayList<Int>()
        val y = g.run(x, latencies) { it < inFor }
        for (i in delay + 1 until n) {
            val step = y[i] - y[i - 1]
            assertWithMessage("frame $i").that(step).isAtLeast(slope * 0.99f - 2e-7f) // never back, never held
            assertWithMessage("frame $i").that(step).isAtMost(slope * 1.01f + 2e-7f) // ahead by 0.2 % at most
        }
        // Still in through the hold (a slider dragged through flat doesn't send it out and back).
        assertThat(latencies[(inFor + HOLD) / BUFFER - 2]).isEqualTo(delay)
        for (i in 1 until latencies.size) assertThat(latencies[i - 1] - latencies[i]).isIn(0..2)
        assertThat(g.latencyFrames).isEqualTo(0)
        assertThat(g.inPath).isFalse()
        val out = inFor + HOLD + glideFrames(delay) + BUFFER
        for (i in out until n) assertThat(y[i]).isEqualTo(x[i])
    }

    @Test fun `in and out under a tone - no click either way`() {
        val g = guard(channels = 1)
        val delay = g.limiter.delayFrames
        val x = sine(RATE * 8, 97.0, 0.25f) // 97 Hz: the glide's ends land off the tone's zeros
        g.bypassed()
        val on = RATE / 2
        val off = on + glideFrames(delay) + RATE / 2
        val y = g.run(x) { it in on until off }
        // An ideal glide (the tone read at exactly the delay, eq-calc) leaves 3.2e-6, whatever the phase: where the pitch
        // starts and stops moving. The bound is three times that; the delay put in at once leaves 1.6e-3.
        val residual = clickResidual(y)
        assertWithMessage("high-passed residual $residual").that(residual).isLessThan(1e-5)
        assertThat(g.inPath).isFalse() // all the way out again by the end
        val jumped = x.copyOf()
        for (i in jumped.indices.reversed()) if (i >= on + delay) jumped[i] = x[i - delay] else if (i >= on) jumped[i] = 0f
        assertThat(clickResidual(jumped)).isGreaterThan(5e-4)
    }

    @Test fun `while it glides in, a hot signal is already held under the ceiling`() {
        val g = guard(channels = 2)
        val x = FloatArray(RATE * 2 * 2) { 1.6f * sin(2 * PI * 110.0 * (it / 2) / RATE).toFloat() }
        g.bypassed()
        val y = g.run(x, channels = 2) { true }
        for (v in y) assertThat(abs(v)).isAtMost(LookAheadLimiter.CEILING)
    }

    @Test fun `the tail of a stream freezes the glide - the delay the output stage sized it by holds`() {
        val g = guard()
        g.bypassed()
        val x = FloatArray(RATE / 2) { 0.1f }
        g.run(x) { true }
        val mid = g.latencyFrames
        assertThat(mid).isGreaterThan(0)
        assertThat(mid).isLessThan(g.limiter.delayFrames)
        val tail = FloatArray(mid)
        g.process(tail, 0, mid, wanted = true, frozen = true)
        assertThat(g.latencyFrames).isEqualTo(mid)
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
