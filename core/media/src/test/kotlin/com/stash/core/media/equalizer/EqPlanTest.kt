package com.stash.core.media.equalizer

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test

/** The equalizer worked out ahead for the playback thread ([EqPlan]): the same numbers [EqMath] gives, as lookups. */
class EqPlanTest {

    private val bass = EqLooks.builtIn("bass")!!.bands
    private val bright = EqLooks.builtIn("bright")!!.bands
    private val settings = listOf(
        "off" to EqState(on = false, bands = bass, bass = 6.0),
        "flat" to EqState(on = true),
        "the Bass look" to EqState(on = true, bands = bass),
        "Bright, Treble up" to EqState(on = true, bands = bright, treble = 4.5),
        "everything at the top" to EqState(on = true, bands = List(10) { 12.0 }, bass = 6.0, treble = 6.0),
        "a boost held down by a cut above it" to
            EqState(on = true, bands = listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 9.0, -12.0)),
        "cuts only" to EqState(on = true, bands = listOf(-3.0, 0.0, -6.0, 0.0, -2.0, 0.0, 0.0, 0.0, 0.0, 0.0), treble = -3.0),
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
        // A rate that drops a cut gets more room than the others (the 16 kHz cut no longer holds the 8 kHz boost).
        val held = EqPlan.of(settings.first { it.first.startsWith("a boost held") }.second)
        assertThat(held.preGainDbAt(32_000)).isLessThan(held.preGainDbAt(44_100))
    }

    @Test fun `at a rate not worked out ahead, the cut is never less than the room there - quieter, never louder`() {
        for ((name, state) in settings) {
            val plan = EqPlan.of(state)
            for (rate in intArrayOf(7_350, 37_800, 50_000, 47_250, 705_600)) {
                // (Within rounding: a curve's peak found by search can come out 1e-14 dB over another search's.)
                assertWithMessage("$name at $rate Hz").that(plan.preGainDbAt(rate)).isAtMost(EqMath.preGainDb(state, rate) + 1e-9)
            }
        }
    }

    @Test fun `the filters are the solved bands then Bass then Treble, 0 when off - and the curve shapes only when on and away from flat`() {
        val state = EqState(on = true, bands = listOf(1.0, -2.0, 3.0, -4.0, 5.0, 0.0, 0.5, 0.0, -1.5, 2.0), bass = 6.0, treble = -2.5)
        val on = EqPlan.of(state)
        val solved = EqMath.solve(state.bands.toDoubleArray())
        assertThat((0 until EqMath.FILTERS).map { on.filterDb(it) })
            .containsExactlyElementsIn(solved.toList() + listOf(6.0, -2.5)).inOrder()
        assertThat(on.shapes).isTrue()
        val off = EqPlan.of(state.copy(on = false))
        assertThat((0 until EqMath.FILTERS).map { off.filterDb(it) }).containsExactlyElementsIn(List(12) { 0.0 })
        assertThat(off.shapes).isFalse()
        assertThat(off.preGainDbAt(48_000)).isEqualTo(0.0)
        assertThat(EqPlan.of(EqState(on = true, treble = 0.5)).shapes).isTrue()
        assertThat(EqPlan.of(EqState(on = true)).shapes).isFalse()
        assertThat(EqPlan.OFF.shapes).isFalse()
    }

    @Test fun `held to compare - flat filters, the compare level at every rate, and the settings still shape`() {
        for ((name, state) in settings) {
            val held = EqPlan.of(state, comparing = true)
            val level = EqMath.compareLevelDb(state)
            assertWithMessage(name).that(held.compareLevelDb).isEqualTo(level)
            assertWithMessage(name).that((0 until EqMath.FILTERS).map { held.filterDb(it) }).containsExactlyElementsIn(List(12) { 0.0 })
            for (rate in intArrayOf(44_100, 48_000, 22_050, 32_000, 50_000)) {
                assertWithMessage("$name at $rate Hz").that(held.preGainDbAt(rate)).isEqualTo(level)
            }
            // What the limiter and its delay follow is the settings: a hold never takes them out of the path.
            assertWithMessage(name).that(held.shapes).isEqualTo(EqPlan.of(state).shapes)
            assertWithMessage(name).that(held.comparing).isTrue()
        }
    }

    @Test fun `the compare level is never above 0 - and for a boost, above the room's cut, as loud as the curve plays`() {
        for ((name, state) in settings) {
            assertWithMessage(name).that(EqPlan.of(state).compareLevelDb).isAtMost(0.0)
        }
        for (name in listOf("the Bass look", "Bright, Treble up", "everything at the top")) {
            val plan = EqPlan.of(settings.first { it.first == name }.second)
            assertWithMessage(name).that(plan.compareLevelDb).isGreaterThan(plan.preGainDbAt(48_000))
        }
    }
}
