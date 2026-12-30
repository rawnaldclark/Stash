package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow

/**
 * The carátulas (album-cover) transition preferences: the master switch (cover animations
 * everywhere), where the transitions play (inside the app, and on the widgets and system
 * surfaces), and which transition is selected. One global transition for every surface — there
 * is no per-surface choice.
 *
 * NOTHING here knows about the audio crossfade any more (rama «Transiciones de carátulas 2»):
 * the cover hand-over is fully decoupled from it. It fires strictly on a track change — manual
 * (Next/Prev) or automatic (a track ends and the next one starts) — the same whether the player
 * is playing or paused, and its duration is the FIXED, intermediate
 * [CaratulasTransitions.TRANSITION_MS] (1.5 s), never a function of the blend's configured
 * seconds. No time, state, duration or activation of the crossfade reaches these preferences.
 *
 * Animations are never mandatory: the master switch turns them ALL off — inside the app, on the
 * widgets and on the system surfaces — whatever the crossfade does; and the where-switches are
 * free to flip too (both may sit off with the master on: the sections simply have nothing to
 * show). Nothing is refused.
 *
 * Lives in `:core:data` so feature modules can inject it without depending on a concrete
 * preferences implementation. The DataStore-backed implementation is
 * [CaratulasTransitionPreferencesManager], bound via Hilt in `RepositoryModule`.
 */
interface CaratulasTransitionPreference {

    /**
     * The master switch for cover animations: everything everywhere. Off, and no surface
     * animates its cover, whatever the crossfade does. Default true.
     */
    val masterEnabled: Flow<Boolean>

    /** Cover transitions inside the app (mini player, Now Playing). Default true. */
    val enabledInApp: Flow<Boolean>

    /**
     * The cover hand-over on the home-screen widget and the system surfaces — kept in storage
     * for compatibility, but nothing reads it: those surfaces take each new cover directly.
     */
    val enabledWidgetsSystem: Flow<Boolean>

    /** The selected transition's id, defaulting to [CaratulasTransitions.DEFAULT_ID] ("fundido"). */
    val selectedTransitionId: Flow<String>

    /** Persists the master switch — always, freely: animations are never mandatory. */
    suspend fun setMasterEnabled(value: Boolean)

    /** Persists the in-app switch — freely: the master alone governs whether anything plays. */
    suspend fun setEnabledInApp(value: Boolean)

    /** Persists the widgets-and-system switch — freely, same as the in-app one. */
    suspend fun setEnabledWidgetsSystem(value: Boolean)

    /** Persists the selected transition id (one of the `:core:ui` catalog's ids). */
    suspend fun setSelectedTransitionId(id: String)
}

/** The ids the preference stores. The catalog itself lives in `:core:ui` (CaratulasTransition). */
object CaratulasTransitions {

    /** The default and initial transition: a plain crossfade between the two covers. */
    const val DEFAULT_ID = "fundido"

    /**
     * The cover transition's own duration, FIXED and intermediate (rama «Transiciones de
     * carátulas 2»): 1.5 s — between 1 and 2 seconds, mid-short, quick enough not to get in
     * the way and slow enough not to pass unnoticed, at a steady pace and with no abrupt cut.
     * Not adjustable, and never a function of the audio crossfade: the hand-over runs at this
     * very beat whether the blend is on, off, long or short.
     */
    const val TRANSITION_MS = 1_500L
}

/**
 * One snapshot of the carátulas transition system, combined from the switches. NOTHING of the
 * audio crossfade reaches this state (the decoupling): the hand-over fires on a track change
 * alone, playing or paused, and the duration is always the fixed
 * [CaratulasTransitions.TRANSITION_MS]. Every surface (in-app renderer, widget hold,
 * MediaSession art hold) reads this one value.
 */
data class CaratulasTransitionState(
    val inAppActive: Boolean,
    val widgetsSystemActive: Boolean,

    /**
     * The animation's own duration, always the fixed intermediate
     * [CaratulasTransitions.TRANSITION_MS] — no timing source left to resolve, no blend to
     * wait for.
     */
    val durationMs: Long,

    val selectedId: String,
)
