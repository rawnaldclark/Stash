package com.stash.core.data.prefs

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One restore point of the Album covers section: the five carátulas preferences exactly as
 * they were the moment before a change was written — the master switch, the in-app switch,
 * the (now vestigial) widgets-and-system switch, the keep-without-crossfade option and the
 * selected transition's id.
 */
data class CaratulasUndoSnapshot(
    val masterEnabled: Boolean,
    val inApp: Boolean,
    val widgetsSystem: Boolean,
    val keepWithoutCrossfade: Boolean,
    val selectedTransitionId: String,
)

/**
 * The Album covers section's own Deshacer (punto 1, built from scratch — no undo existed
 * anywhere in the settings flow before): every change the section's controls or the
 * transition picker writes records the PREVIOUS state first, and one tap on Deshacer brings
 * that state straight back — the transition pick, any switch, the whole five-preference
 * snapshot — without touching the rest of the app's settings.
 *
 * In-memory only: undo means "as it was moments ago", not a history the app keeps across
 * processes, so nothing is persisted and nothing grows unbounded — the stack holds a fixed
 * number of restore points ([CARATULAS_UNDO_CAPACITY]) and the oldest falls off. [canUndo]
 * drives the button: grayed out while there is nothing to bring back.
 *
 * Both writers inject this one singleton — the section's [CaratulasSettingsViewModel] and
 * the transition picker's ([com.stash.feature.settings.CaratulasTransitionPickerViewModel]) —
 * so a change from either side is undoable from the same stack.
 */
@Singleton
class CaratulasUndo @Inject constructor(
    private val caratulas: CaratulasTransitionPreference,
) {
    private val stack = ArrayDeque<CaratulasUndoSnapshot>()
    private val _canUndo = MutableStateFlow(false)

    /** Whether there is anything to undo: the Deshacer button grays out while it is false. */
    val canUndo: StateFlow<Boolean> = _canUndo

    /**
     * Records the CURRENT preferences as one restore point, before the caller writes its own
     * change. The five flows are read as they are right now — the snapshot is what Deshacer
     * will restore, so the read happens before the write, every time.
     */
    suspend fun rememberCurrent() {
        push(
            CaratulasUndoSnapshot(
                masterEnabled = caratulas.masterEnabled.first(),
                inApp = caratulas.enabledInApp.first(),
                widgetsSystem = caratulas.enabledWidgetsSystem.first(),
                keepWithoutCrossfade = caratulas.keepWithoutCrossfade.first(),
                selectedTransitionId = caratulas.selectedTransitionId.first(),
            ),
        )
    }

    /**
     * Restores the most recent restore point — the state as it was before the last recorded
     * change — and reports whether anything was restored. Flipping the switches back plays
     * the preference flows, so every listening surface (the player, the settings rows) sees
     * the old values land at once.
     */
    suspend fun undo(): Boolean {
        val snapshot = pop() ?: return false
        caratulas.setMasterEnabled(snapshot.masterEnabled)
        caratulas.setEnabledInApp(snapshot.inApp)
        caratulas.setEnabledWidgetsSystem(snapshot.widgetsSystem)
        caratulas.setKeepWithoutCrossfade(snapshot.keepWithoutCrossfade)
        caratulas.setSelectedTransitionId(snapshot.selectedTransitionId)
        return true
    }

    @Synchronized
    private fun push(snapshot: CaratulasUndoSnapshot) {
        while (stack.size >= CARATULAS_UNDO_CAPACITY) stack.removeFirst()
        stack.addLast(snapshot)
        _canUndo.value = true
    }

    @Synchronized
    private fun pop(): CaratulasUndoSnapshot? =
        stack.removeLastOrNull()?.also { _canUndo.value = stack.isNotEmpty() }

    companion object {
        /** The stack's fixed size: ten restore points, then the oldest falls off. */
        const val CARATULAS_UNDO_CAPACITY = 10
    }
}
