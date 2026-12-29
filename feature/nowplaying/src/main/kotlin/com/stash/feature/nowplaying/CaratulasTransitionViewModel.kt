package com.stash.feature.nowplaying

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.CaratulasTransitions
import com.stash.core.data.prefs.CaratulasTransitionSync
import com.stash.core.ui.caratulas.CaratulasTransition
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** What an in-app surface runs its cover hand-over with, resolved from the sync. */
data class CaratulasRuntime(
    val transition: CaratulasTransition,
    val durationMs: Long,
    val active: Boolean,
)

/**
 * The in-app surfaces' view of the carátulas transition system (rama `transiciones`): the global
 * transition, the animation's own duration (two thirds of the crossfade's while it is on, the
 * fixed 2 s default while the keep-without-crossfade option carries it — already resolved by the
 * sync, nothing re-clamped here), and whether the hand-over runs at all (crossfade off with the
 * keep option off, or the in-app switch off, pauses it). Everything arrives already resolved —
 * [CaratulasTransition.fromId] falls back to Fundido, so a stored id the catalog doesn't know
 * can't break a surface. Nothing here touches the network: it reads DataStore-backed flows.
 */
@HiltViewModel
class CaratulasTransitionViewModel @Inject constructor(
    caratulasSync: CaratulasTransitionSync,
) : ViewModel() {

    val state: StateFlow<CaratulasRuntime> = caratulasSync.state
        .map { sync ->
            CaratulasRuntime(
                transition = CaratulasTransition.fromId(sync.selectedId),
                durationMs = sync.durationMs,
                active = sync.inAppActive,
            )
        }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            CaratulasRuntime(CaratulasTransition.DEFAULT, CaratulasTransitions.NO_CROSSFADE_MS, false),
        )
}
