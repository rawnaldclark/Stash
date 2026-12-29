package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A plain in-memory [CaratulasTransitionPreference], so the undo runs without a DataStore. */
private class FakeCaratulas : CaratulasTransitionPreference {
    val master = MutableStateFlow(true)
    val inApp = MutableStateFlow(true)
    val widgets = MutableStateFlow(true)
    val keep = MutableStateFlow(false)
    val storedId = MutableStateFlow(CaratulasTransitions.DEFAULT_ID)

    override val masterEnabled: Flow<Boolean> = master
    override val enabledInApp: Flow<Boolean> = inApp
    override val enabledWidgetsSystem: Flow<Boolean> = widgets
    override val keepWithoutCrossfade: Flow<Boolean> = keep
    override val selectedTransitionId: Flow<String> = storedId

    override suspend fun setMasterEnabled(enabled: Boolean) { master.value = enabled }
    override suspend fun setEnabledInApp(enabled: Boolean) { inApp.value = enabled }
    override suspend fun setEnabledWidgetsSystem(enabled: Boolean) { widgets.value = enabled }
    override suspend fun setKeepWithoutCrossfade(enabled: Boolean) { keep.value = enabled }
    override suspend fun setSelectedTransitionId(id: String) { storedId.value = id }
}

/**
 * The Deshacer coordinator (punto 1): every change records the previous state first, one undo
 * brings exactly that state back (the newest snapshot first, LIFO), and the stack never grows
 * past its fixed capacity.
 */
class CaratulasUndoTest {

    @Test fun `undo restores the state before the last change`() = runBlocking {
        val prefs = FakeCaratulas()
        val undo = CaratulasUndo(prefs)
        assertFalse(undo.canUndo.value)
        assertEquals(false, undo.undo()) // nothing recorded yet: nothing restored

        undo.rememberCurrent()
        prefs.storedId.value = "empuje_vertical"
        prefs.master.value = false
        assertTrue(undo.canUndo.value)

        assertTrue(undo.undo())
        assertEquals(CaratulasTransitions.DEFAULT_ID, prefs.storedId.value)
        assertEquals(true, prefs.master.value)
        assertFalse(undo.canUndo.value)
    }

    @Test fun `undo walks back several changes newest first`() = runBlocking {
        val prefs = FakeCaratulas()
        val undo = CaratulasUndo(prefs)

        undo.rememberCurrent() // S1: the starting state
        prefs.inApp.value = false
        undo.rememberCurrent() // S2
        prefs.keep.value = true
        undo.rememberCurrent() // S3
        prefs.storedId.value = "cubo"

        assertTrue(undo.undo()) // S3: the pick's write comes off first
        assertEquals(CaratulasTransitions.DEFAULT_ID, prefs.storedId.value)
        assertEquals(true, prefs.keep.value)
        assertEquals(false, prefs.inApp.value)
        assertTrue(undo.undo()) // S2
        assertEquals(false, prefs.keep.value)
        assertEquals(false, prefs.inApp.value)
        assertTrue(undo.undo()) // S1: back to the start
        assertEquals(true, prefs.inApp.value)
        assertFalse(undo.canUndo.value)
    }

    @Test fun `the stack never grows past its fixed capacity`() = runBlocking {
        val prefs = FakeCaratulas()
        val undo = CaratulasUndo(prefs)
        assertEquals(CaratulasTransitions.DEFAULT_ID, prefs.storedId.value)

        // Fifteen rounds push fifteen snapshots; a 10-deep stack evicts the oldest, so only
        // rounds 5..14 survive. Each snapshot captured the id AS IT WAS before that round's
        // write: round 5's snapshot holds round 4's value ("t4"), the last one undo restores.
        repeat(CaratulasUndo.CARATULAS_UNDO_CAPACITY + 5) { round ->
            undo.rememberCurrent()
            prefs.storedId.value = "t$round"
        }

        var undone = 0
        while (undo.undo()) undone++
        assertEquals(CaratulasUndo.CARATULAS_UNDO_CAPACITY, undone)
        assertEquals("t${CARATULAS_EVICTED_ID_INDEX}", prefs.storedId.value)
        assertFalse(undo.canUndo.value)
    }

    @Test fun `undo after the stack saturates restores the oldest survivor`() = runBlocking {
        val prefs = FakeCaratulas()
        val undo = CaratulasUndo(prefs)

        // Overfill the stack, then undo once: the newest snapshot — the state before the last
        // write — is what comes back, the same LIFO order a non-saturated stack follows.
        repeat(CaratulasUndo.CARATULAS_UNDO_CAPACITY) { round ->
            undo.rememberCurrent()
            prefs.storedId.value = "s$round"
        }
        prefs.storedId.value = "s-final"
        undo.rememberCurrent()

        assertTrue(undo.undo())
        assertEquals("s-final", prefs.storedId.value)
        assertTrue(undo.canUndo.value)
    }

    @Test fun `the capacity constant stays at ten`() {
        assertEquals(10, CaratulasUndo.CARATULAS_UNDO_CAPACITY)
    }
}

private const val CARATULAS_EVICTED_ID_INDEX = 4
