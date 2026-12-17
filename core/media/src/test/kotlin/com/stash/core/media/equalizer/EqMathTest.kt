package com.stash.core.media.equalizer

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.media.equalizer.EqMath.Band
import com.stash.core.media.equalizer.EqMath.Kind
import com.stash.core.media.equalizer.EqMath.Width
import org.junit.Test

/**
 * [EqMath] as rules. The numbers it must give to the last digits are in `eq-vectors.json` ([EqMathVectorsTest]); the
 * values here are rules and bounds, worked out by hand and by a reference script.
 */
class EqMathTest {

    private fun eq(
        bands: List<Double> = EqState.FLAT,
        bass: Double = 0.0,
        treble: Double = 0.0,
        on: Boolean = true,
    ) = EqState(on = on, bands = bands, bass = bass, treble = treble)

    private fun heardAtCentres(state: EqState): List<Double> {
        val filters = EqMath.filtersOf(state)
        return EqMath.BAND_HZ.map { EqMath.responseDb(filters, it, EqMath.SOLVE_RATE) }
    }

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
        assertThat(EqMath.holds(32_000.0, 16_000.0)).isFalse() // the 16 kHz band on a 32 kHz file
        assertThat(EqMath.holds(44_100.0, 16_000.0)).isTrue()
    }

    @Test fun `the twelve filters - ten peaks of Q root 2 an octave apart, a 105 Hz low shelf, a 6 kHz high shelf`() {
        assertThat(EqMath.BAND_HZ.toList())
            .containsExactly(31.25, 62.5, 125.0, 250.0, 500.0, 1_000.0, 2_000.0, 4_000.0, 8_000.0, 16_000.0).inOrder()
        for (i in 0 until 10) {
            assertThat(EqMath.filterKind(i)).isEqualTo(Kind.PEAK)
            assertThat(EqMath.filterQ(i)).isEqualTo(Math.sqrt(2.0))
            if (i > 0) assertThat(EqMath.filterHz(i)).isEqualTo(2.0 * EqMath.filterHz(i - 1))
        }
        assertThat(EqMath.filterKind(EqMath.BASS_FILTER)).isEqualTo(Kind.LOW_SHELF)
        assertThat(EqMath.filterHz(EqMath.BASS_FILTER)).isEqualTo(105.0)
        assertThat(EqMath.filterKind(EqMath.TREBLE_FILTER)).isEqualTo(Kind.HIGH_SHELF)
        assertThat(EqMath.filterHz(EqMath.TREBLE_FILTER)).isEqualTo(6_000.0)
        assertThat(EqMath.filterQ(EqMath.BASS_FILTER)).isEqualTo(0.71)
        assertThat(EqMath.filterQ(EqMath.TREBLE_FILTER)).isEqualTo(0.71)
    }

    @Test fun `sliders all at 0 solve to gains all exactly 0`() {
        assertThat(EqMath.solve(DoubleArray(10)).toList()).containsExactlyElementsIn(List(10) { 0.0 })
        for (g in EqMath.solve(DoubleArray(10))) assertThat(1.0 / g).isPositiveInfinity() // not −0
    }

    @Test fun `what each slider says is what you hear at its centre - one band, all ten, a look`() {
        val cases = listOf(
            "one band" to listOf(6.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
            "all ten at +6" to List(10) { 6.0 },
            "all ten at +12" to List(10) { 12.0 },
            "all ten at -12" to List(10) { -12.0 },
            "Bass" to EqLooks.builtIn("bass")!!.bands,
            "Vocal" to EqLooks.builtIn("vocal")!!.bands,
        )
        for ((name, bands) in cases) {
            val heard = heardAtCentres(eq(bands))
            for (j in 0 until 10) assertWithMessage("$name, band $j").that(heard[j]).isWithin(0.05).of(bands[j])
        }
    }

    @Test fun `ten peaks at the same gain need less each - the overlap is solved away, not heard`() {
        val g = EqMath.solve(DoubleArray(10) { 6.0 })
        for (j in 1 until 9) assertThat(g[j]).isLessThan(5.0)
        // Unsolved, ten +6 dB peaks sound near +9 dB at the middle centres: that is what the solve takes out.
        val raw = List(10) { Band(Kind.PEAK, EqMath.BAND_HZ[it], Width.Q(EqMath.BAND_Q), 6.0) }
        assertThat(EqMath.responseDb(raw, 1_000.0, 48_000.0)).isGreaterThan(8.0)
    }

    @Test fun `a solved gain never goes past 18 dB - neighbours pulling apart are held`() {
        val g = EqMath.solve(doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 12.0, -12.0, 12.0, -12.0, 12.0))
        assertThat(g.max()).isEqualTo(18.0)
        assertThat(g.min()).isEqualTo(-18.0)
    }

    @Test fun `Bass and Treble are whole shelves - their gain at 0 Hz and at half the rate`() {
        val bass = EqMath.filtersOf(eq(bass = 6.0))
        assertThat(EqMath.responseDb(bass, 0.0, 48_000.0)).isWithin(1e-9).of(6.0)
        assertThat(EqMath.responseDb(bass, 105.0, 48_000.0)).isWithin(0.01).of(3.0)
        val treble = EqMath.filtersOf(eq(treble = -6.0))
        assertThat(EqMath.responseDb(treble, 24_000.0, 48_000.0)).isWithin(1e-9).of(-6.0)
        assertThat(EqMath.responseDb(treble, 6_000.0, 48_000.0)).isWithin(0.01).of(-3.0)
    }

    @Test fun `the compare grid is 120 points a twelfth of an octave apart from 20 Hz`() {
        assertThat(EqMath.GRID_HZ.size).isEqualTo(120)
        assertThat(EqMath.GRID_HZ.first()).isEqualTo(20.0)
        assertThat(EqMath.GRID_HZ.last()).isWithin(1e-3).of(19_330.5459)
        assertThat(EqMath.GRID_HZ[12]).isWithin(1e-12).of(40.0)
    }

    @Test fun `the compare level is the curve's mean power - above 0 for boosts, held to 12 either way, 0 when flat`() {
        assertThat(EqMath.compareLevelDb(eq())).isEqualTo(0.0)
        assertThat(EqMath.compareLevelDb(eq(List(10) { 6.0 }, on = false))).isEqualTo(0.0)
        // Nothing is made quieter for the boosts (12-17): all ten at +6 play about 5 dB louder (less the band edges).
        assertThat(EqMath.compareLevelDb(eq(List(10) { 6.0 }))).isWithin(1e-9).of(5.228281908117465)
        assertThat(EqMath.compareLevelDb(eq(List(10) { 12.0 }))).isWithin(1e-9).of(10.546466760431962)
        assertThat(EqMath.compareLevelDb(eq(List(10) { -12.0 }))).isWithin(1e-9).of(-9.877832676190673)
        // Held to ±12: gains past what a slider can ask, and a preamp of a set's own (applied only below 0).
        assertThat(EqMath.compareLevelDb(EqMath.filtersOf(DoubleArray(10) { 18.0 }, 6.0, 6.0))).isEqualTo(12.0)
        val flat = EqMath.filtersOf(DoubleArray(10), 0.0, 0.0)
        assertThat(EqMath.compareLevelDb(flat, -20.0)).isEqualTo(-12.0)
        assertThat(EqMath.compareLevelDb(flat, -4.0)).isWithin(1e-12).of(-4.0)
        assertThat(1.0 / EqMath.compareLevelDb(flat, 2.0)).isPositiveInfinity() // a positive preamp is never applied
    }

    @Test fun `steps round to the nearest half, halves away from 0, never -0`() {
        assertThat(EqMath.toStep(0.25)).isEqualTo(0.5)
        assertThat(EqMath.toStep(-0.25)).isEqualTo(-0.5)
        assertThat(EqMath.toStep(0.24)).isEqualTo(0.0)
        assertThat(1.0 / EqMath.toStep(-0.24)).isPositiveInfinity()
        assertThat(EqMath.toStep(2.74)).isEqualTo(2.5)
        assertThat(EqMath.toStep(-2.75)).isEqualTo(-3.0)
    }
}
