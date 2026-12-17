package com.stash.core.media.equalizer.dsp

import com.stash.core.media.equalizer.EqLooks
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.plansOf
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

/**
 * How smooth the equalizer switched on and off, and its first band, are under a playing 100 Hz tone with loudness off
 * (so the limiter's delay fades in and out with the curve), measured as [FloatDspChainEqTest]'s click residual (the
 * 4 kHz high-passed output: of a 100 Hz tone, nothing; of a click, a zipper or a clipped peak, plenty), the worst of
 * four phases the change can land on. Printed (`SMOOTH|...`) and held to what phase 1 measured with its room in front
 * of the curve (12-16, the same harness): a quiet tone 7.6e-6 on, 7.8e-6 off (first band 8.2e-6 and 8.3e-6); a tone
 * over the ceiling (0.9, −0.9 dBFS, the ceiling being −1 dBFS true peak) 4.5e-3 on, the limiter's fill clamping the
 * tone's own peaks, and 2.8e-5 to 4.9e-5 off. A loud tone just under the ceiling (0.85) is held to the click-free bound.
 */
class EqSmoothnessTest {
    private companion object {
        const val RATE = 48_000
        const val BUFFER = 480
    }

    private var eq = EqState()

    private fun FloatDspChain.run(x: FloatArray, before: (Int) -> Unit): FloatArray {
        val y = x.copyOf()
        var frame = 0
        val total = x.size / 2
        while (frame < total) {
            before(frame)
            val n = minOf(BUFFER, total - frame)
            val block = y.copyOfRange(frame * 2, (frame + n) * 2)
            process(block, n)
            block.copyInto(y, frame * 2)
            frame += n
        }
        return y
    }

    private fun sine(hz: Double, seconds: Double, amplitude: Float, phase: Double): FloatArray {
        val frames = (RATE * seconds).toInt()
        return FloatArray(frames * 2) { (amplitude * sin(2 * PI * hz * (it / 2) / RATE + phase)).toFloat() }
    }

    private fun hp(y: FloatArray): DoubleArray {
        fun pass(x: DoubleArray, q: Double): DoubleArray {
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
        return pass(pass(DoubleArray(y.size) { y[it].toDouble() }, 0.5412), 1.3066)
    }

    private fun worst(r: DoubleArray, from: Int, until: Int): Double {
        var w = 0.0
        for (i in from until minOf(until, r.size)) w = maxOf(w, abs(r[i]))
        return w
    }

    /** The loudest 5 ms window from [from] to [until], in dB of full scale. */
    private fun loudest(l: FloatArray, from: Int, until: Int): Double {
        var most = 0f
        for (i in from until minOf(until, l.size)) most = maxOf(most, abs(l[i]))
        return 20 * log10(most.toDouble())
    }

    private class Smoothness(val on: Double, val off: Double, val louder: Double, val louderOff: Double)

    private fun measure(name: String, amplitude: Float, from: EqState, to: EqState): Smoothness {
        var on = 0.0; var off = 0.0; var steady = 0.0; var over = -99.0; var bump = -99.0; var peak = 0f
        for (phase in doubleArrayOf(0.0, PI / 4, PI / 2, 3 * PI / 4)) {
            eq = from
            val c = FloatDspChain(plansOf { eq }, { LoudnessState(enabled = false) }).apply { configure(RATE, 2) }
            val x = sine(100.0, seconds = 4.0, amplitude = amplitude, phase = phase)
            val switchOn = RATE
            val switchBack = 2 * RATE
            val y = c.run(x) { frame -> eq = if (frame in switchOn until switchBack) to else from }
            val l = FloatArray(y.size / 2) { y[it * 2] }
            val r = hp(l)
            val ms = RATE / 1000
            on = maxOf(on, worst(r, switchOn - 50 * ms, switchOn + 400 * ms))
            steady = maxOf(steady, worst(r, switchOn + 500 * ms, switchBack - 50 * ms))
            off = maxOf(off, worst(r, switchBack - 50 * ms, l.size))
            peak = maxOf(peak, l.maxOf { abs(it) })
            // No moment of a change louder than the louder of its two ends (settled before and after).
            val before = loudest(l, switchOn - 300 * ms, switchOn - 50 * ms)
            val after = loudest(l, switchOn + 600 * ms, switchBack - 50 * ms)
            over = maxOf(over, loudest(l, switchOn - 50 * ms, switchOn + 600 * ms) - maxOf(before, after))
            val back = loudest(l, 3 * RATE + 300 * ms, l.size)
            bump = maxOf(bump, loudest(l, switchBack - 50 * ms, 3 * RATE + 300 * ms) - maxOf(after, back))
        }
        println(
            "SMOOTH|%s|on %.2e|off %.2e|steady %.2e|on louder than its ends by %.2f dB|off by %.2f dB|peak %.4f"
                .format(name, on, off, steady, over, bump, peak),
        )
        // Under the ceiling, nothing goes over it; a tone over it is over it, untouched, while the EQ is off.
        if (amplitude < LookAheadLimiter.CEILING) assertWithMessage("$name: peak").that(peak).isAtMost(LookAheadLimiter.CEILING)
        return Smoothness(on, off, over, bump)
    }

    @Test fun `the EQ switched on and off and its first band - as smooth as phase 1 or smoother, loud or quiet`() {
        val bass = EqLooks.builtIn("bass")!!.bands
        val first = listOf(0.0, 0.0, 6.0) + List(7) { 0.0 }
        for ((name, quiet) in listOf(
            "EQ on/off, Bass look, tone 0.25" to measure("EQ on/off, Bass look, tone 0.25", 0.25f, EqState(), EqState(on = true, bands = bass)),
            "first band 125 Hz +6, tone 0.25" to measure("first band 125 Hz +6, tone 0.25", 0.25f, EqState(on = true), EqState(on = true, bands = first)),
        )) {
            assertWithMessage("$name on").that(quiet.on).isLessThan(7.6e-6)
            assertWithMessage("$name off").that(quiet.off).isLessThan(7.8e-6)
            // The level rises to the boost's with no more than the filters' own glide puts over it for a moment.
            assertWithMessage("$name louder than its ends").that(quiet.louder).isAtMost(0.25)
            assertWithMessage("$name louder than its ends, off").that(quiet.louderOff).isAtMost(0.0)
        }
        for ((name, loud) in listOf(
            "EQ on/off, Bass look, tone 0.85" to measure("EQ on/off, Bass look, tone 0.85", 0.85f, EqState(), EqState(on = true, bands = bass)),
            "first band 125 Hz +6, tone 0.85" to measure("first band 125 Hz +6, tone 0.85", 0.85f, EqState(on = true), EqState(on = true, bands = first)),
            "EQ on/off, Bass look + Bass +6, tone 0.85" to
                measure("EQ on/off, Bass look + Bass +6, tone 0.85", 0.85f, EqState(), EqState(on = true, bands = bass, bass = 6.0)),
        )) {
            // The click-free bound of FloatDspChainEqTest: the boost waits for the limiter, and it takes the rest.
            assertWithMessage("$name on").that(loud.on).isLessThan(3e-5)
            assertWithMessage("$name off").that(loud.off).isLessThan(3e-5)
        }
        // Over the ceiling: what phase 1 measured, or better (on: the fill's clamp on the tone's own peaks).
        for ((name, phase1Off) in listOf(
            Triple("EQ on/off, Bass look, tone 0.9", EqState(), EqState(on = true, bands = bass)) to 2.82e-5,
            Triple("first band 125 Hz +6, tone 0.9", EqState(on = true), EqState(on = true, bands = first)) to 2.97e-5,
            Triple("EQ on/off, Bass look + Bass +6, tone 0.9", EqState(), EqState(on = true, bands = bass, bass = 6.0)) to 4.85e-5,
        )) {
            val over = measure(name.first, 0.9f, name.second, name.third)
            assertWithMessage("${name.first} on").that(over.on).isAtMost(4.5e-3 * 1.01)
            assertWithMessage("${name.first} off").that(over.off).isAtMost(phase1Off * 1.01)
        }
    }
}
