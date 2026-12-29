package com.stash.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.CaratulasTransitionPreference
import com.stash.core.data.prefs.CaratulasUndo
import com.stash.core.data.prefs.CrossfadePreference
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The Carátulas section's own ViewModel (the screen's other sections each carry one too), so
 * the monolithic [SettingsViewModel] stays untouched: the master switch, the in-app switch,
 * the keep-transitions-without-crossfade option, the crossfade state the transitions follow,
 * and the section's Deshacer (punto 1) — [canUndo] grays the button while there is nothing to
 * bring back, and [undo] restores exactly the previous state of every preference this section
 * or the transition picker wrote ([CaratulasUndo], the one stack both writers share).
 *
 * The widgets-and-system switch is GONE (punto 5): the widget, the floating island, the
 * control centre and KLWP now take each new cover directly — no transition, no hold — so
 * there is nothing left for a switch to turn there, and the row left the section with it.
 *
 * Nothing is refused here: animations are never mandatory, so every switch is free to flip.
 * The master off turns the in-app hand-over off even while the crossfade stays on, and the
 * section grays out everything that depends on it instead of bouncing a switch back. The
 * keep-without-crossfade option grays out while crossfade is on (it would have nothing to
 * keep: the crossfade already runs the hand-over), so the settings can never contradict
 * each other. Every write records the previous state first, so Deshacer always has it.
 */
@HiltViewModel
class CaratulasSettingsViewModel @Inject constructor(
    private val caratulas: CaratulasTransitionPreference,
    private val undoHistory: CaratulasUndo,
    crossfade: CrossfadePreference,
) : ViewModel() {

    /**
     * The master switch — cover animations, fully independent of the audio crossfade.
     * On by default. Off, no surface animates its cover, whatever the crossfade does.
     */
    val master: StateFlow<Boolean> = caratulas.masterEnabled.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        true,
    )

    /** The in-app cover transitions switch (mini player, Now Playing). On by default. */
    val inApp: StateFlow<Boolean> = caratulas.enabledInApp.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        true,
    )

    /** Whether crossfade is on: with it off, the hand-over reports paused. */
    val crossfadeEnabled: StateFlow<Boolean> = crossfade.enabled.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        false,
    )

    /** The keep-transitions-without-crossfade option. Off by default, free to flip. */
    val keepWithout: StateFlow<Boolean> = caratulas.keepWithoutCrossfade.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        false,
    )

    /** The crossfade's own duration (clamped 1000–12000 ms); the animation scales to 2/3 of it. */
    val durationMs: StateFlow<Long> = crossfade.durationMs.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        6_000L,
    )

    /** Whether the Deshacer button has anything to bring back. */
    val canUndo: StateFlow<Boolean> = undoHistory.canUndo

    /** Persists the master flip, recording the previous state first — Deshacer keeps it. */
    fun onMasterToggle(enabled: Boolean) {
        viewModelScope.launch {
            undoHistory.rememberCurrent()
            caratulas.setMasterEnabled(enabled)
        }
    }

    /** Persists the in-app switch flip, recording the previous state first. */
    fun onInAppToggle(enabled: Boolean) {
        viewModelScope.launch {
            undoHistory.rememberCurrent()
            caratulas.setEnabledInApp(enabled)
        }
    }

    /** Persists the keep-without-crossfade flip, recording the previous state first. */
    fun onKeepWithoutToggle(enabled: Boolean) {
        viewModelScope.launch {
            undoHistory.rememberCurrent()
            caratulas.setKeepWithoutCrossfade(enabled)
        }
    }

    /**
     * Deshacer (punto 1): the last change made in this section — or in the transition picker,
     * which records into the same stack — goes back to the state right before it.
     */
    fun undo() {
        viewModelScope.launch { undoHistory.undo() }
    }
}
