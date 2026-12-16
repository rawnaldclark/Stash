package com.stash.core.media.equalizer.dsp

import com.google.common.truth.Truth.assertThat
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.plansOf
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Test

class FloatDspChainTest {

    private var eq = EqState()

    /** Loudness off: these look at the equalizer (with loudness on, the limiter's delay is in the path too). */
    private var loudness = LoudnessState(enabled = false)
    private val chain = FloatDspChain(plansOf { eq }, { loudness })

    private fun sine(freq: Double, sr: Int, frames: Int, ch: Int, amp: Float = 0.25f): FloatArray {
        val out = FloatArray(frames * ch)
        for (f in 0 until frames) {
            val v = (amp * sin(2 * PI * freq * f / sr)).toFloat()
            for (c in 0 until ch) out[f * ch + c] = v
        }
        return out
    }

    private fun rms(s: FloatArray, from: Int = 0): Double {
        var acc = 0.0
        for (i in from until s.size) acc += s[i].toDouble() * s[i]
        return sqrt(acc / (s.size - from))
    }

    private fun db(ratio: Double) = 20 * log10(ratio)

    @Test fun `defaults - loudness on but unmeasured changes no sample, and keeps only the limiter's delay in the path`() {
        loudness = LoudnessState(enabled = true, currentTrackGainDb = 0f)
        chain.configure(44_100, 2)
        assertThat(dspActivation(eq, loudness).any).isFalse()
        assertThat(dspActivation(eq, loudness).guard).isTrue()
        assertThat(chain.isActive()).isTrue()
        loudness = LoudnessState(enabled = false)
        assertThat(chain.isActive()).isFalse()
    }

    @Test fun `eq enabled but flat stays inactive`() {
        eq = EqState(enabled = true)
        chain.configure(48_000, 2)
        assertThat(chain.isActive()).isFalse()
    }

    @Test fun `the limiter follows the settings - loudness on wants it for every song whatever its gain, a cut alone never`() {
        for (gain in floatArrayOf(-6f, 0f, 3f)) {
            assertThat(dspActivation(eq, LoudnessState(enabled = true, currentTrackGainDb = gain)).guard).isTrue()
            assertThat(dspActivation(eq, LoudnessState(enabled = false, currentTrackGainDb = gain)).guard).isFalse()
        }
        assertThat(dspActivation(EqState(enabled = true, preampDb = -6f), loudness).guard).isFalse()
        assertThat(dspActivation(EqState(enabled = true, bassBoostDb = 3f), loudness).guard).isTrue()
        assertThat(dspActivation(EqState(enabled = false, bassBoostDb = 3f), loudness).guard).isFalse()
    }

    @Test fun `plus 6 dB band at its centre frequency lifts a sine 6 dB over the rest - all of it played 7 dB down`() {
        eq = EqState(enabled = true, gainsDb = floatArrayOf(6f, 0f, 0f, 0f, 0f))
        val sr = 96_000
        chain.configure(sr, 2)
        // The room: the curve's highest point (the band's 6 dB) plus 1.
        assertThat(chain.preGainDb).isWithin(1e-3).of(-7.0)
        val input = sine(60.0, sr, sr, 2, amp = 0.1f)
        val out = input.copyOf()
        chain.process(out, sr)
        // Measure the second half (sample indices sr..2sr), after the filter has settled.
        val settled = db(rms(out, from = sr) / rms(input, from = sr))
        assertThat(settled - chain.preGainDb).isWithin(0.15).of(6.0)
    }

    @Test fun `double precision filters stay accurate at 60 Hz on 192 kHz`() {
        // Poles hug the unit circle here; a float biquad loses ~0.5 dB and adds noise.
        eq = EqState(enabled = true, gainsDb = floatArrayOf(-9f, 0f, 0f, 0f, 0f))
        val sr = 192_000
        chain.configure(sr, 1)
        val frames = sr * 2
        val input = sine(60.0, sr, frames, 1, amp = 0.5f)
        val out = input.copyOf()
        chain.process(out, frames)
        val half = frames / 2
        val settled = db(rms(out.copyOfRange(half, frames)) / rms(input.copyOfRange(half, frames)))
        assertThat(settled).isWithin(0.1).of(-9.0)
    }

    @Test fun `bands at or above 0_49 of the rate are skipped instead of going unstable`() {
        eq = EqState(enabled = true, gainsDb = floatArrayOf(0f, 0f, 0f, 0f, 12f))
        val sr = 22_050 // 14 kHz is above 0.49 × 22 050
        chain.configure(sr, 1)
        val input = sine(1000.0, sr, sr, 1)
        val out = input.copyOf()
        chain.process(out, sr)
        assertThat(out.all { it.isFinite() }).isTrue()
        // No filter plays: what is left is the room, the same as every other song gets (13 dB for a 12 dB boost).
        assertThat(chain.preGainDb).isWithin(1e-3).of(-13.0)
        val half = sr / 2
        assertThat(db(rms(out, from = half) / rms(input, from = half))).isWithin(0.01).of(chain.preGainDb)
    }

    @Test fun `bass shelf boosts lows and leaves highs`() {
        eq = EqState(enabled = true, bassBoostDb = 9f)
        val sr = 48_000
        chain.configure(sr, 2)
        assertThat(chain.preGainDb).isWithin(1e-3).of(-10.0) // a shelf's highest point is its gain, at 0 Hz
        val low = sine(30.0, sr, sr * 2, 2, amp = 0.05f)
        val lowOut = low.copyOf().also { chain.process(it, sr * 2) }
        chain.reset()
        val high = sine(8000.0, sr, sr, 2, amp = 0.05f)
        val highOut = high.copyOf().also { chain.process(it, sr) }
        val lowGain = db(rms(lowOut.copyOfRange(sr, lowOut.size)) / rms(low.copyOfRange(sr, low.size)))
        assertThat(lowGain - chain.preGainDb).isWithin(0.5).of(9.0)
        val half = sr / 2
        assertThat(db(rms(highOut, from = half) / rms(high, from = half)) - chain.preGainDb).isWithin(0.2).of(0.0)
    }

    @Test fun `preamp ramps instead of stepping, then holds exactly`() {
        eq = EqState(enabled = true, preampDb = -6.0206f) // x0.5
        val sr = 48_000
        chain.configure(sr, 2)
        chain.reset() // snaps to the target
        val dc = FloatArray(2 * 100) { 0.8f }
        chain.process(dc, 100)
        assertThat(dc[0]).isWithin(1e-4f).of(0.4f)
        // Now move it: the change must glide over ~30 ms, not jump.
        eq = eq.copy(preampDb = 0f)
        val frames = sr / 20
        val ramp = FloatArray(2 * frames) { 0.4f }
        chain.process(ramp, frames)
        var maxStep = 0f
        for (f in 1 until frames) maxStep = max(maxStep, abs(ramp[f * 2] - ramp[(f - 1) * 2]))
        assertThat(maxStep).isLessThan(0.01f)
        // Ramp finished: preamp is back to unity, so 0.4 in → 0.4 out.
        assertThat(ramp[2 * (frames - 1)]).isWithin(1e-4f).of(0.4f)
        assertThat(ramp[0]).isWithin(1e-3f).of(0.2f) // started from x0.5
        // left and right always share a frame's gain
        for (f in 0 until frames) assertThat(ramp[f * 2]).isEqualTo(ramp[f * 2 + 1])
    }

    @Test fun `limiter never lets output reach full scale, even at plus 15 dB`() {
        eq = EqState(enabled = true, bassBoostDb = 15f, gainsDb = floatArrayOf(12f, 12f, 0f, 0f, 0f))
        val sr = 44_100
        chain.configure(sr, 2)
        val input = sine(60.0, sr, sr, 2, amp = 0.9f)
        chain.process(input, sr)
        val peak = input.maxOf { abs(it) }
        assertThat(peak).isLessThan(1f)
        assertThat(input.all { it.isFinite() }).isTrue()
    }

    @Test fun `a preamp cut adds no latency - an impulse comes out on the same frame`() {
        eq = EqState(enabled = true, preampDb = -3f)
        chain.configure(48_000, 1)
        val s = FloatArray(64).also { it[10] = 0.5f }
        chain.process(s, 64)
        val peakAt = s.indices.maxByOrNull { abs(s[it]) }
        assertThat(peakAt).isEqualTo(10)
        assertThat(chain.latencyFrames).isEqualTo(0)
    }

    @Test fun `non-finite input is silenced, not propagated`() {
        eq = EqState(enabled = true, preampDb = -3f) // a gain alone: no filter or limiter to catch it
        chain.configure(48_000, 2)
        val s = floatArrayOf(Float.NaN, 0.1f, Float.POSITIVE_INFINITY, 0.1f)
        chain.process(s, 2)
        assertThat(s.all { it.isFinite() }).isTrue()
    }

    @Test fun `a filter at 0 dB passes the signal bit for bit`() {
        val bank = Biquads(1, 1)
        val c = DoubleArray(5)
        com.stash.core.media.equalizer.EqMath.coefficients(com.stash.core.media.equalizer.EqMath.Kind.PEAK, 1000.0, 1.0, 0.0, 48_000.0, c)
        bank.set(0, c)
        val s = sine(440.0, 48_000, 256, 1)
        val copy = s.copyOf()
        bank.process(s, 0, 256)
        assertThat(s).isEqualTo(copy)
    }
}
