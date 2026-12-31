package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Combines the carátulas master switch and the selected transition into the one state every
 * surface reads — the single source of truth:
 *
 *  - the master switch decides WHETHER any cover animation runs at all: off, every surface
 *    swaps its cover without a transition — the listener can silence the animations without
 *    touching anything the ear hears. It is the ONLY switch: the in-app toggle that used to
 *    sit under it is gone (rama «Transiciones de carátulas 2»), so the mini player, Now
 *    Playing and the fullscreen art all follow this same value with nothing left to fork
 *    them, and the widgets-and-system side stays permanently direct — no transition, no hold
 *    — with no switch left in storage to pretend otherwise;
 *  - the duration is ALWAYS the fixed [CaratulasTransitions.TRANSITION_MS] (2 s) — NOTHING of
 *    the audio crossfade reaches this state: no timing source to wait for, no pause tied to
 *    the blend being off, no re-timing when its configured seconds change. The hand-over
 *    fires on a track change alone — manual or automatic, playing or paused — at its own
 *    steady beat.
 *
 * Everything is computed on the device from the preference flows: nothing leaves the phone.
 */
@Singleton
class CaratulasTransitionSync @Inject constructor(
    private val caratulas: CaratulasTransitionPreference,
) {
    /** Emits the combined state; the first emission lands as soon as the flows do. */
    val state: Flow<CaratulasTransitionState> = combine(
        caratulas.masterEnabled,
        caratulas.selectedTransitionId,
    ) { master, selectedId ->
        CaratulasTransitionState(
            // The master switch alone says whether anything animates — nothing else gates it:
            // the crossfade's state is never even read here, and no second switch exists to
            // fork one surface away from another.
            active = master,
            // Fixed — the two seconds the listener settled on — never a function of the
            // crossfade's seconds.
            durationMs = CaratulasTransitions.TRANSITION_MS,
            selectedId = selectedId,
        )
    }
}
