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

    @Test fun `nothing is made quieter for the boosts - the pre-gain is 0 at every rate, never -0`() {
        for ((name, state) in settings) {
            val plan = EqPlan.of(state)
            assertWithMessage(name).that(1.0 / plan.preGainDb).isPositiveInfinity()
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
        assertThat(off.preGainDb).isEqualTo(0.0)
        assertThat(EqPlan.of(EqState(on = true, treble = 0.5)).shapes).isTrue()
        assertThat(EqPlan.of(EqState(on = true)).shapes).isFalse()
        assertThat(EqPlan.OFF.shapes).isFalse()
    }

    @Test fun `held to compare - flat filters, the compare level as the pre-gain, and the settings still shape`() {
        for ((name, state) in settings) {
            val held = EqPlan.of(state, comparing = true)
            val level = EqMath.compareLevelDb(state)
            assertWithMessage(name).that(held.compareLevelDb).isEqualTo(level)
            assertWithMessage(name).that((0 until EqMath.FILTERS).map { held.filterDb(it) }).containsExactlyElementsIn(List(12) { 0.0 })
            assertWithMessage(name).that(held.preGainDb).isEqualTo(level)
            // What the limiter and its delay follow is the settings: a hold never takes them out of the path.
            assertWithMessage(name).that(held.shapes).isEqualTo(EqPlan.of(state).shapes)
            assertWithMessage(name).that(held.comparing).isTrue()
        }
    }

    @Test fun `the compare level - above 0 for a curve that boosts, below for cuts only, within 12 either way`() {
        for ((name, state) in settings) {
            assertWithMessage(name).that(EqPlan.of(state).compareLevelDb).isIn(com.google.common.collect.Range.closed(-12.0, 12.0))
        }
        for (name in listOf("the Bass look", "Bright, Treble up", "everything at the top")) {
            assertWithMessage(name).that(EqPlan.of(settings.first { it.first == name }.second).compareLevelDb).isGreaterThan(0.0)
        }
        assertThat(EqPlan.of(settings.first { it.first == "cuts only" }.second).compareLevelDb).isLessThan(0.0)
    }
}
