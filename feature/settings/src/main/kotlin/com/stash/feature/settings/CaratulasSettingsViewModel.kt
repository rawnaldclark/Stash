package com.stash.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.CaratulasTransitionPreference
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
 * the keep-transitions-without-crossfade option, and the crossfade state the transitions follow.
 *
 * The section's Deshacer row is GONE (punto 3): the Undo moved into the cover transition sheet's
 * top bar, where it watches that session's transition picks only — [CaratulasTransitionPickerViewModel]
 * carries it, memory-only, no shared stack. Nothing records into any undo history from here any
 * more, and the switches are free flips with nothing to bring back.
 *
 * The widgets-and-system switch is GONE too (punto 5): the widget, the floating island, the
 * control centre and KLWP now take each new cover directly — no transition, no hold — so
 * there is nothing left for a switch to turn there, and the row left the section with it.
 *
 * Nothing is refused here: animations are never mandatory, so every switch is free to flip.
 * The master off turns the in-app hand-over off even while the crossfade stays on, and the
 * section grays out everything that depends on it instead of bouncing a switch back. The
 * keep-without-crossfade option grays out while crossfade is on (it would have nothing to
 * keep: the crossfade already runs the hand-over), so the settings can never contradict
 * each other.
 */
@HiltViewModel
class CaratulasSettingsViewModel @Inject constructor(
    private val caratulas: CaratulasTransitionPreference,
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

    /** Persists the master flip — freely: animations are never mandatory. */
    fun onMasterToggle(enabled: Boolean) {
        viewModelScope.launch { caratulas.setMasterEnabled(enabled) }
    }

    /** Persists the in-app switch flip. */
    fun onInAppToggle(enabled: Boolean) {
        viewModelScope.launch { caratulas.setEnabledInApp(enabled) }
    }

    /** Persists the keep-without-crossfade flip. */
    fun onKeepWithoutToggle(enabled: Boolean) {
        viewModelScope.launch { caratulas.setKeepWithoutCrossfade(enabled) }
    }
}
