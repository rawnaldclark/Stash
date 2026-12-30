package com.stash.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.CaratulasTransitionPreference
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The Carátulas section's own ViewModel (the screen's other sections each carry one too), so
 * the monolithic [SettingsViewModel] stays untouched: the master switch and the in-app switch —
 * nothing more. The crossfade is not consulted at all any more (rama «Transiciones de
 * carátulas 2», the total decoupling): the hand-over fires on a track change alone, playing or
 * paused, at its own fixed intermediate duration, so there is no crossfade state to mirror and
 * no keep-without-crossfade option to carry.
 *
 * The section's Deshacer row is gone (punto 3): the Undo lives in the cover transition sheet's
 * top bar, where it watches that session's transition picks only — [CaratulasTransitionPickerViewModel]
 * carries it, memory-only, no shared stack. Nothing records into any undo history from here any
 * more, and the switches are free flips with nothing to bring back.
 *
 * The widgets-and-system switch is gone too (punto 5): the widget, the floating island, the
 * control centre and KLWP now take each new cover directly — no transition, no hold — so there
 * is nothing left for a switch to turn there, and the row left the section with it.
 *
 * Nothing is refused here: animations are never mandatory, so every switch is free to flip.
 * The master off turns the in-app hand-over off outright, and the section grays out everything
 * that depends on it instead of bouncing a switch back. The settings can never contradict
 * each other.
 */
@HiltViewModel
class CaratulasSettingsViewModel @Inject constructor(
    private val caratulas: CaratulasTransitionPreference,
) : ViewModel() {

    /**
     * The master switch — cover animations everywhere. On by default. Off, no surface
     * animates its cover, whatever the crossfade does.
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

    /** Persists the master flip — freely: animations are never mandatory. */
    fun onMasterToggle(enabled: Boolean) {
        viewModelScope.launch { caratulas.setMasterEnabled(enabled) }
    }

    /** Persists the in-app switch flip. */
    fun onInAppToggle(enabled: Boolean) {
        viewModelScope.launch { caratulas.setEnabledInApp(enabled) }
    }
}
