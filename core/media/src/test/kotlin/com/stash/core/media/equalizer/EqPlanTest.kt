package com.stash.core.media.equalizer

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test

/** The equalizer worked out ahead for the playback thread ([EqPlan]): the same numbers [EqMath] gives, as lookups. */
class EqPlanTest {

    private val bass = PresetCatalog.byId("bass")!!.gainsDb
    private val treble = PresetCatalog.byId("treble")!!.gainsDb
    private val settings = listOf(
        "off" to EqState(enabled = false, gainsDb = bass, bassBoostDb = 9f),
        "flat" to EqState(enabled = true),
        "flat, preamp cut" to EqState(enabled = true, preampDb = -5f),
        "flat, a positive preamp saved" to EqState(enabled = true, preampDb = 6f),
        "Bass Boost" to EqState(enabled = true, gainsDb = bass),
        "Treble Boost, preamp cut deeper than its room" to EqState(enabled = true, gainsDb = treble, preampDb = -9f),
        "everything at the top" to EqState(enabled = true, gainsDb = floatArrayOf(12f, 12f, 12f, 12f, 12f), bassBoostDb = 15f),
        "a boost held down by a cut above it" to EqState(enabled = true, gainsDb = floatArrayOf(0f, 0f, 0f, 9f, -12f)),
        "cuts only" to EqState(enabled = true, gainsDb = floatArrayOf(-3f, 0f, -6f, 0f, -2f)),
    )

    @Test fun `at every rate worked out ahead, the pre-gain is EqMath's for that rate`() {
        val rates = intArrayOf(
            44_100, 48_000, 96_000, 192_000,
            8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 64_000, 88_200, 176_400, 352_800, 384_000,
        )
        for ((name, state) in settings) {
            val plan = EqPlan.of(state)
            for (rate in rates) {
                assertWithMessage("$name at $rate Hz").that(plan.preGainDbAt(rate)).isEqualTo(EqMath.preGainDb(state, rate))
            }
        }
        // A rate that drops a cut gets more room than the others (the 14 kHz cut no longer holds the 3.6 kHz boost).
        val held = EqPlan.of(settings.first { it.first.startsWith("a boost held") }.second)
        assertThat(held.preGainDbAt(22_050)).isLessThan(held.preGainDbAt(44_100))
    }

    @Test fun `at a rate not worked out ahead, the cut is never less than the room there - quieter, never louder`() {
        for ((name, state) in settings) {
            val plan = EqPlan.of(state)
            for (rate in intArrayOf(7_350, 37_800, 50_000, 47_250, 705_600)) {
                // (Within rounding: a curve's peak found by search can come out 1e-14 dB over the gains added up.)
                assertWithMessage("$name at $rate Hz").that(plan.preGainDbAt(rate)).isAtMost(EqMath.preGainDb(state, rate) + 1e-9)
            }
        }
    }

    @Test fun `the filters are the settings, 0 when off - and the curve shapes only when on and away from flat`() {
        val on = EqPlan.of(EqState(enabled = true, gainsDb = floatArrayOf(1f, -2f, 3f, -4f, 5f), bassBoostDb = 6f))
        assertThat((0 until EqMath.FILTERS).map { on.filterDb(it) }).containsExactly(1.0, -2.0, 3.0, -4.0, 5.0, 6.0).inOrder()
        assertThat(on.shapes).isTrue()
        val off = EqPlan.of(EqState(enabled = false, gainsDb = floatArrayOf(1f, -2f, 3f, -4f, 5f), bassBoostDb = 6f))
        assertThat((0 until EqMath.FILTERS).map { off.filterDb(it) }).containsExactly(0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        assertThat(off.shapes).isFalse()
        assertThat(off.preGainDbAt(48_000)).isEqualTo(0.0)
        assertThat(EqPlan.of(EqState(enabled = true, preampDb = -5f)).shapes).isFalse()
        assertThat(EqPlan.of(EqState(enabled = true, preampDb = -5f)).cuts).isTrue()
        assertThat(EqPlan.of(EqState(enabled = true, preampDb = 6f)).cuts).isFalse()
        assertThat(EqPlan.OFF.shapes).isFalse()
    }
}
