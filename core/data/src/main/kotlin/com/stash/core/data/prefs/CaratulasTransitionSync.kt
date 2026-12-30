package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Combines the carátulas switches and the selected transition into the one state every surface
 * reads — the single source of truth:
 *
 *  - the master switch decides WHETHER any cover animation runs at all: off, every surface
 *    swaps its cover without a transition — the listener can silence the animations without
 *    touching anything the ear hears;
 *  - the where-switches decide WHERE it plays: the in-app switch governs the app's surfaces
 *    (mini player and Now Playing) — the widgets-and-system side is PERMANENTLY DIRECT (each
 *    new cover lands at once there, no transition, no hold), so its old switch survives in
 *    storage but nothing reads it;
 *  - the duration is ALWAYS the fixed, intermediate [CaratulasTransitions.TRANSITION_MS]
 *    (1.5 s) — NOTHING of the audio crossfade reaches this state any more (rama
 *    «Transiciones de carátulas 2»): no timing source to wait for, no pause tied to the blend
 *    being off, no re-timing when its configured seconds change. The hand-over fires on a
 *    track change alone — manual or automatic, playing or paused — at its own steady beat.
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
        caratulas.enabledInApp,
        caratulas.selectedTransitionId,
    ) { master, inApp, selectedId ->
        CaratulasTransitionState(
            // The hand-over runs while the master and the in-app switch both say so — nothing
            // else gates it: the crossfade's state is never even read here.
            inAppActive = master && inApp,
            // The widgets-and-system surfaces stay PERMANENTLY DIRECT: the widget of the home
            // screen, the floating island, the control centre and KLWP take each new cover
            // DIRECTLY and reliably, without a relevo that retains the previous one nor an
            // animation that jams the interface or hides the image. The old switch survives in
            // preferences for compatibility, but nothing consumes it: this state always
            // reports inactive there, and the consumers (the MediaSession art hold and the
            // widget hold) stay without effect by design.
            widgetsSystemActive = false,
            // Fixed, intermediate, never a function of the crossfade's seconds.
            durationMs = CaratulasTransitions.TRANSITION_MS,
            selectedId = selectedId,
        )
    }
}
