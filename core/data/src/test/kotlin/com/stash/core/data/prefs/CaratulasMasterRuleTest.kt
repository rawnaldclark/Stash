package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The hand-over's own rule after the total decoupling (rama «Transiciones de carátulas 2»): it
 * runs while the master switch says so — NOTHING else. The crossfade's state is never even
 * read: with it on, off, long or short, the state that reaches the surfaces is the same,
 * because the duration is the hand-over's own fixed one and the trigger is the track change
 * alone. And with the redundant in-app toggle gone, the master alone speaks for every surface
 * at once — there is no second switch whose flip could be verified here. Verified straight
 * against [CaratulasTransitionSync] with a fake preference — no DataStore needed.
 */
class CaratulasMasterRuleTest {

    /** A hand-written preference the tests flip directly; nothing persists. */
    private class FakeCaratulas(
        master: Boolean = true,
        selected: String = CaratulasTransitions.DEFAULT_ID,
    ) : CaratulasTransitionPreference {
        val masterFlow = MutableStateFlow(master)
        val selectedFlow = MutableStateFlow(selected)

        override val masterEnabled: Flow<Boolean> = masterFlow
        override val selectedTransitionId: Flow<String> = selectedFlow

        override suspend fun setMasterEnabled(value: Boolean) { masterFlow.value = value }
        override suspend fun setSelectedTransitionId(id: String) { selectedFlow.value = id }

        /** The migration is the real store's pass; the fake never runs it. */
        override suspend fun migrateMasterDefaultOnce() = Unit
    }

    @Test fun `the master off stops the hand-over outright`() = runTest {
        CaratulasTransitionSync(FakeCaratulas(master = false)).state.first().let { state ->
            assertFalse(state.active)
        }
    }

    @Test fun `the master on runs the hand-over on every surface, at the fixed duration`() = runTest {
        CaratulasTransitionSync(FakeCaratulas(master = true)).state.first().let { state ->
            assertTrue(state.active)
            assertEquals(CaratulasTransitions.TRANSITION_MS, state.durationMs)
        }
    }

    @Test fun `the fixed duration is the two seconds the listener settled on`() {
        assertEquals(2_000L, CaratulasTransitions.TRANSITION_MS)
    }

    @Test fun `nothing of the crossfade is consulted — no state to mirror, no keep option`() = runTest {
        // The sync's only dependency is the carátulas preference itself: there is no crossfade
        // flow to feed it, and the state it emits carries no crossfade field at all. The test
        // compiling against this constructor IS the assertion — the coupling is gone for good.
        val sync = CaratulasTransitionSync(FakeCaratulas())
        assertEquals(CaratulasTransitions.TRANSITION_MS, sync.state.first().durationMs)
    }

    @Test fun `the selected id rides along, whatever the master says`() = runTest {
        CaratulasTransitionSync(FakeCaratulas(master = false, selected = "persiana")).state.first().let { state ->
            assertEquals("persiana", state.selectedId)
        }
    }

    @Test fun `default transition id is fundido`() {
        assertEquals("fundido", CaratulasTransitions.DEFAULT_ID)
    }
}
