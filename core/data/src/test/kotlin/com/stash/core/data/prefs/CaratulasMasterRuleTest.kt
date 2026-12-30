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
 * runs while the master and the in-app switch say so — NOTHING else. The crossfade's state is
 * never even read: with it on, off, long or short, the state that reaches the surfaces is the
 * same, because the duration is the hand-over's own fixed intermediate one and the trigger is
 * the track change alone. Verified straight against [CaratulasTransitionSync] with a fake
 * preference — no DataStore needed.
 */
class CaratulasMasterRuleTest {

    /** A hand-written preference the tests flip directly; nothing persists. */
    private class FakeCaratulas(
        master: Boolean = true,
        inApp: Boolean = true,
        widgets: Boolean = true,
        selected: String = CaratulasTransitions.DEFAULT_ID,
    ) : CaratulasTransitionPreference {
        val masterFlow = MutableStateFlow(master)
        val inAppFlow = MutableStateFlow(inApp)
        val widgetsFlow = MutableStateFlow(widgets)
        val selectedFlow = MutableStateFlow(selected)

        override val masterEnabled: Flow<Boolean> = masterFlow
        override val enabledInApp: Flow<Boolean> = inAppFlow
        override val enabledWidgetsSystem: Flow<Boolean> = widgetsFlow
        override val selectedTransitionId: Flow<String> = selectedFlow

        override suspend fun setMasterEnabled(value: Boolean) { masterFlow.value = value }
        override suspend fun setEnabledInApp(value: Boolean) { inAppFlow.value = value }
        override suspend fun setEnabledWidgetsSystem(value: Boolean) { widgetsFlow.value = value }
        override suspend fun setSelectedTransitionId(id: String) { selectedFlow.value = id }
    }

    @Test fun `the master off stops the hand-over outright`() = runTest {
        CaratulasTransitionSync(FakeCaratulas(master = false)).state.first().let { state ->
            assertFalse(state.inAppActive)
        }
    }

    @Test fun `the in-app switch off stops it with the master on`() = runTest {
        CaratulasTransitionSync(FakeCaratulas(master = true, inApp = false)).state.first().let { state ->
            assertFalse(state.inAppActive)
        }
    }

    @Test fun `both switches on run the hand-over, at the fixed duration`() = runTest {
        CaratulasTransitionSync(FakeCaratulas(master = true, inApp = true)).state.first().let { state ->
            assertTrue(state.inAppActive)
            assertEquals(CaratulasTransitions.TRANSITION_MS, state.durationMs)
        }
    }

    @Test fun `nothing of the crossfade is consulted — no state to mirror, no keep option`() = runTest {
        // The sync's only dependency is the carátulas preference itself: there is no crossfade
        // flow to feed it, and the state it emits carries no crossfade field at all. The test
        // compiling against this constructor IS the assertion — the coupling is gone for good.
        val sync = CaratulasTransitionSync(FakeCaratulas())
        assertEquals(CaratulasTransitions.TRANSITION_MS, sync.state.first().durationMs)
    }

    @Test fun `the widgets-and-system side stays permanently direct`() = runTest {
        CaratulasTransitionSync(FakeCaratulas(widgets = true)).state.first().let { state ->
            assertFalse(state.widgetsSystemActive)
        }
    }

    @Test fun `default transition id is fundido`() {
        assertEquals("fundido", CaratulasTransitions.DEFAULT_ID)
    }
}
