package com.stash.core.media.equalizer

import com.google.common.truth.Truth.assertThat
import com.stash.core.media.equalizer.EqMath.Band
import com.stash.core.media.equalizer.EqMath.Kind
import com.stash.core.media.equalizer.EqMath.Width
import org.junit.Test

/**
 * [EqMath] as rules. The numbers it must give to the last digits are in `eq-vectors.json` ([EqMathVectorsTest]); the
 * values here are those vectors' own, rounded.
 */
class EqMathTest {

    private fun eq(gains: FloatArray = FloatArray(5), bass: Float = 0f, preamp: Float = 0f, on: Boolean = true) =
        EqState(enabled = on, gainsDb = gains, bassBoostDb = bass, preampDb = preamp)

    private val bassPreset = floatArrayOf(5f, 3f, 0f, 0f, 0f)

    @Test fun `a filter at 0 dB is an exact identity - b equals a`() {
        for (kind in Kind.values()) {
            val c = EqMath.biquad(Band(kind, 1_000.0, Width.Q(0.7), 0.0), 48_000.0).normalized()
            assertThat(c[0]).isEqualTo(1.0)
            assertThat(c[1]).isEqualTo(c[3])
            assertThat(c[2]).isEqualTo(c[4])
        }
    }

    @Test fun `the allocation-free coefficients are the cookbook's, normalized`() {
        val out = DoubleArray(5)
        for (kind in Kind.values()) for (db in doubleArrayOf(-12.0, 0.0, 4.5, 15.0)) {
            EqMath.coefficients(kind, 230.0, 1.0, db, 44_100.0, out)
            val want = EqMath.biquad(Band(kind, 230.0, Width.Q(1.0), db), 44_100.0).normalized()
            for (k in 0 until 5) assertThat(out[k]).isEqualTo(want[k])
        }
    }

    @Test fun `a filter plays only below 0_49 of the rate - strictly`() {
        assertThat(EqMath.holds(44_100.0, 21_609.0)).isFalse()
        assertThat(EqMath.holds(44_100.0, 21_608.999)).isTrue()
        assertThat(EqMath.holds(22_050.0, 14_000.0)).isFalse() // Android's top band on a 22 kHz file
        assertThat(EqMath.holds(28_572.0, 14_000.0)).isTrue() // 0.45 of the rate (the old limit) left it out to 31.1 kHz
        assertThat(EqMath.holds(28_571.0, 14_000.0)).isFalse()
    }

    @Test fun `the curve at a band's centre is its gain, and a flat curve is 0 everywhere`() {
        val bands = EqMath.bandsOf(floatArrayOf(6f, 0f, 0f, 0f, 0f), 0f)
        assertThat(EqMath.responseDb(bands, 60.0, 48_000.0)).isWithin(0.05).of(6.0)
        val flat = EqMath.bandsOf(FloatArray(5), 0f)
        for (hz in doubleArrayOf(0.0, 20.0, 1_000.0, 20_000.0)) assertThat(EqMath.responseDb(flat, hz, 48_000.0)).isEqualTo(0.0)
    }

    @Test fun `the room is the curve's highest point plus 1 dB - the Bass Boost preset and the bass slider at its top`() {
        assertThat(EqMath.autoRoomDb(eq(bassPreset))).isWithin(1e-6).of(6.224089230775205)
        assertThat(EqMath.autoRoomDb(eq(bass = 15f))).isWithin(1e-6).of(16.0)
        assertThat(EqMath.autoRoomDb(eq(bassPreset, bass = 15f))).isWithin(1e-3).of(19.2714)
    }

    @Test fun `nothing raised takes no room - cuts only, off, or flat`() {
        assertThat(EqMath.autoRoomDb(eq(floatArrayOf(-12f, -12f, -12f, -12f, -12f)))).isEqualTo(0.0)
        assertThat(EqMath.autoRoomDb(eq(bassPreset, on = false))).isEqualTo(0.0)
        assertThat(EqMath.autoRoomDb(eq())).isEqualTo(0.0)
    }

    @Test fun `the pre-gain is the larger cut of the room and the preamp - never less than the room, never above 0`() {
        val room = EqMath.autoRoomDb(eq(bassPreset))
        // A preamp cut inside the room adds nothing: the room is what plays.
        assertThat(EqMath.preGainDb(eq(bassPreset, preamp = -3f))).isWithin(1e-9).of(-room)
        // A deeper cut than the room is the listener's, and it applies.
        assertThat(EqMath.preGainDb(eq(bassPreset, preamp = -8f))).isWithin(1e-9).of(-8.0)
        // A positive preamp is never applied: it would only bring the clipping back.
        assertThat(EqMath.preGainDb(eq(bassPreset, preamp = 12f))).isWithin(1e-9).of(-room)
        assertThat(EqMath.preGainDb(eq(floatArrayOf(-12f, -12f, -12f, -12f, -12f), preamp = 12f))).isEqualTo(0.0)
        // A flat curve keeps the listener's cut, and nothing else.
        assertThat(EqMath.preGainDb(eq(preamp = -6f))).isWithin(1e-9).of(-6.0)
        assertThat(EqMath.preGainDb(eq(preamp = 6f))).isEqualTo(0.0)
        // Off is off.
        assertThat(EqMath.preGainDb(eq(bassPreset, preamp = -6f, on = false))).isEqualTo(0.0)
    }

    @Test fun `every song of the usual rates gets the same room - a rate that drops a cut gets more`() {
        val e = eq(floatArrayOf(0f, 0f, 0f, 6f, -12f))
        val usual = EqMath.preGainDb(e)
        for (rate in intArrayOf(44_100, 48_000, 96_000, 192_000)) assertThat(EqMath.preGainDb(e, rate)).isEqualTo(usual)
        // At 22.05 kHz the 14 kHz cut is left out, so the 3.6 kHz boost stands alone: no less room than at 44.1.
        assertThat(EqMath.preGainDb(e, 22_050)).isAtMost(usual)
    }
}
