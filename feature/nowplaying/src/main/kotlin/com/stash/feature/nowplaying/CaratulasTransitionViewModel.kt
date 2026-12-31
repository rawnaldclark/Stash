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
 * The in-app surfaces' view of the carátulas transition system (rama «Transiciones de
 * carátulas 2»): the global transition, the animation's own FIXED duration (2 s — already
 * resolved by the sync, nothing of the crossfade consulted anywhere), and whether the
 * hand-over runs at all (the master switch alone — the redundant in-app toggle is gone, so
 * every surface follows the same value with nothing left to fork it). Everything arrives
 * already resolved — [CaratulasTransition.fromId] falls back to Fundido, so a stored id the
 * catalog doesn't know can't break a surface. Nothing here touches the network: it reads
 * DataStore-backed flows.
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
                active = sync.active,
            )
        }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            CaratulasRuntime(CaratulasTransition.DEFAULT, CaratulasTransitions.TRANSITION_MS, false),
        )
}
