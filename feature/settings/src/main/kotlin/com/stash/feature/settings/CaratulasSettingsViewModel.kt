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
 * the monolithic [SettingsViewModel] stays untouched: the master switch — nothing more. The
 * crossfade is not consulted at all (rama «Transiciones de carátulas 2», the total decoupling):
 * the hand-over fires on a track change alone, playing or paused, at its own fixed two-second
 * duration, so there is no crossfade state to mirror and no keep-without-crossfade option to
 * carry. And with the redundant in-app switch gone, no second switch survives here either:
 * every in-app surface always runs the one unified system, so the master alone speaks.
 *
 * The section's Deshacer row is gone (punto 3): the Undo lives in the cover transition sheet's
 * top bar, where it watches that session's transition picks only — [CaratulasTransitionPickerViewModel]
 * carries it, memory-only, no shared stack. Nothing records into any undo history from here any
 * more, and the switch is a free flip with nothing to bring back.
 *
 * Nothing is refused here: animations are never mandatory, so the switch is free to flip. The
 * master off turns every hand-over off outright, and the section grays out everything that
 * depends on it instead of bouncing the switch back. The settings can never contradict each
 * other.
 */
@HiltViewModel
class CaratulasSettingsViewModel @Inject constructor(
    private val caratulas: CaratulasTransitionPreference,
) : ViewModel() {

    /**
     * The master switch — cover animations everywhere, the ONE switch left. Off by default
     * since v0.9.130's one-time migration; the warm-up value matches, so the switch never
     * flashes the wrong way while DataStore loads. Off, no surface animates its cover,
     * whatever the crossfade does.
     */
    val master: StateFlow<Boolean> = caratulas.masterEnabled.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        false,
    )

    /** Persists the master flip — freely: animations are never mandatory. */
    fun onMasterToggle(enabled: Boolean) {
        viewModelScope.launch { caratulas.setMasterEnabled(enabled) }
    }
}
