package com.stash.core.media.equalizer.dsp

import com.google.common.truth.Truth.assertThat
import com.stash.core.media.equalizer.EqMath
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
        eq = EqState(on = true)
        chain.configure(48_000, 2)
        assertThat(chain.isActive()).isFalse()
    }

    @Test fun `the limiter follows the settings - loudness on wants it for every song whatever its gain, a flat curve never`() {
        for (gain in floatArrayOf(-6f, 0f, 3f)) {
            assertThat(dspActivation(eq, LoudnessState(enabled = true, currentTrackGainDb = gain)).guard).isTrue()
            assertThat(dspActivation(eq, LoudnessState(enabled = false, currentTrackGainDb = gain)).guard).isFalse()
        }
        assertThat(dspActivation(EqState(on = true), loudness).guard).isFalse()
        assertThat(dspActivation(EqState(on = true, bass = 3.0), loudness).guard).isTrue()
        assertThat(dspActivation(EqState(on = true, treble = -3.0), loudness).guard).isTrue()
        assertThat(dspActivation(EqState(on = true, bands = listOf(0.0, 0.0, 0.0, 0.0, 2.5, 0.0, 0.0, 0.0, 0.0, 0.0)), loudness).guard).isTrue()
        assertThat(dspActivation(EqState(on = false, bass = 3.0), loudness).guard).isFalse()
    }

    @Test fun `plus 6 dB band at its centre frequency lifts a sine 6 dB over the rest - all of it played 7 dB down`() {
        eq = EqState(on = true, bands = listOf(0.0, 6.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0))
        val sr = 96_000
        chain.configure(sr, 2)
        // The room: the curve's highest point (the band's 6 dB) plus 1.
        assertThat(chain.preGainDb).isWithin(0.02).of(-7.0)
        val input = sine(62.5, sr, sr, 2, amp = 0.1f)
        val out = input.copyOf()
        chain.process(out, sr)
        // Measure the second half (sample indices sr..2sr), after the filter has settled.
        val settled = db(rms(out, from = sr) / rms(input, from = sr))
        assertThat(settled - chain.preGainDb).isWithin(0.15).of(6.0)
    }

    @Test fun `double precision filters stay accurate at 60 Hz on 192 kHz`() {
        // Poles hug the unit circle here; a float biquad loses ~0.5 dB and adds noise.
        eq = EqState(on = true, bands = listOf(0.0, -9.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0))
        val sr = 192_000
        chain.configure(sr, 1)
        val frames = sr * 2
        val input = sine(62.5, sr, frames, 1, amp = 0.5f)
        val out = input.copyOf()
        chain.process(out, frames)
        val half = frames / 2
        val settled = db(rms(out.copyOfRange(half, frames)) / rms(input.copyOfRange(half, frames)))
        // The cut's neighbours lift a hair (the solve), so the curve takes a little room too: the band is what is left.
        assertThat(settled - chain.preGainDb).isWithin(0.1).of(-9.0)
    }

    @Test fun `bands at or above 0_49 of the rate are skipped instead of going unstable`() {
        eq = EqState(on = true, bands = listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 12.0))
        val sr = 32_000 // 16 kHz is above 0.49 × 32 000
        chain.configure(sr, 1)
        val input = sine(1000.0, sr, sr, 1)
        val out = input.copyOf()
        chain.process(out, sr)
        assertThat(out.all { it.isFinite() }).isTrue()
        // No filter plays: what is left is the room, the same as every other song gets (about 13 dB for a 12 dB boost).
        assertThat(chain.preGainDb).isWithin(1e-9).of(-EqMath.autoRoomDb(eq))
        assertThat(chain.preGainDb).isLessThan(-12.5)
        val half = sr / 2
        assertThat(db(rms(out, from = half) / rms(input, from = half))).isWithin(0.01).of(chain.preGainDb)
    }

    @Test fun `bass shelf boosts lows and leaves highs`() {
        eq = EqState(on = true, bass = 6.0)
        val sr = 48_000
        chain.configure(sr, 2)
        assertThat(chain.preGainDb).isWithin(1e-3).of(-7.0) // a shelf's highest point is its gain, at 0 Hz
        val low = sine(30.0, sr, sr * 2, 2, amp = 0.05f)
        val lowOut = low.copyOf().also { chain.process(it, sr * 2) }
        chain.reset()
        val high = sine(8000.0, sr, sr, 2, amp = 0.05f)
        val highOut = high.copyOf().also { chain.process(it, sr) }
        val lowGain = db(rms(lowOut.copyOfRange(sr, lowOut.size)) / rms(low.copyOfRange(sr, low.size)))
        assertThat(lowGain - chain.preGainDb).isWithin(0.5).of(6.0)
        val half = sr / 2
        assertThat(db(rms(highOut, from = half) / rms(high, from = half)) - chain.preGainDb).isWithin(0.2).of(0.0)
    }

    @Test fun `the room glides instead of stepping, then holds exactly`() {
        // A treble shelf lifts nothing at 0 Hz: there (DC) only the room is heard, 1.5 dB down, then 7.
        eq = EqState(on = true, treble = 0.5)
        val sr = 48_000
        chain.configure(sr, 2)
        val roomCut = chain.preGainDb
        chain.reset() // snaps to the target
        val dc = FloatArray(2 * sr / 10) { 0.8f }
        chain.process(dc, sr / 10)
        val lag = chain.latencyFrames
        val before = 0.8f * FloatDspChain.dbToLinear(roomCut.toFloat())
        assertThat(dc[2 * (sr / 10 - 1)]).isWithin(1e-4f).of(before)
        // Now move it: the change must glide over ~30 ms, not jump.
        eq = EqState(on = true, treble = 6.0)
        val frames = sr / 5
        val ramp = FloatArray(2 * frames) { 0.8f }
        chain.process(ramp, frames)
        var maxStep = 0f
        for (f in 1 until frames) maxStep = max(maxStep, abs(ramp[f * 2] - ramp[(f - 1) * 2]))
        assertThat(maxStep).isLessThan(0.01f)
        assertThat(chain.preGainDb).isWithin(1e-3).of(-7.0)
        // Glide finished: DC hears the room alone, −7 dB.
        assertThat(ramp[2 * (frames - 1)]).isWithin(1e-4f).of(0.8f * FloatDspChain.dbToLinear(-7f))
        assertThat(ramp[0]).isWithin(1e-3f).of(before) // started from the old room
        assertThat(lag).isGreaterThan(0)
        // left and right always share a frame's gain
        for (f in 0 until frames) assertThat(ramp[f * 2]).isEqualTo(ramp[f * 2 + 1])
    }

    @Test fun `limiter never lets output reach full scale, even at plus 15 dB`() {
        eq = EqState(on = true, bass = 6.0, bands = listOf(12.0, 12.0, 12.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0))
        val sr = 44_100
        chain.configure(sr, 2)
        val input = sine(60.0, sr, sr, 2, amp = 0.9f)
        chain.process(input, sr)
        val peak = input.maxOf { abs(it) }
        assertThat(peak).isLessThan(1f)
        assertThat(input.all { it.isFinite() }).isTrue()
    }

    @Test fun `a curve of cuts only takes no room`() {
        eq = EqState(on = true, bands = List(10) { -3.0 }, treble = -2.0)
        chain.configure(48_000, 1)
        assertThat(chain.preGainDb).isEqualTo(0.0)
        assertThat(chain.isActive()).isTrue()
    }

    @Test fun `non-finite input is silenced, not propagated`() {
        eq = EqState(on = true, bands = listOf(0.0, 0.0, 0.0, 0.0, 0.0, -3.0, 0.0, 0.0, 0.0, 0.0))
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
