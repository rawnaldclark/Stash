package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow

/**
 * The carátulas (album-cover) transition preferences: the master switch (cover animations)
 * and which transition is selected. One global transition for every surface — there is no
 * per-surface choice, and NO second switch any more: the redundant «Cover transitions in the
 * app» toggle left with the bifurcation it gated (rama «Transiciones de carátulas 2»), so the
 * mini player, Now Playing and the fullscreen art ALWAYS run the one unified system — the
 * master alone says whether anything animates, and the selected transition says how. There
 * are no widgets in this flow, so the old widgets-and-system switch is gone from storage's
 * interface too; a value left in the file by an older build survives harmlessly, unread.
 *
 * NOTHING here knows about the audio crossfade: the cover hand-over is fully decoupled from
 * it. It fires strictly on a track change — manual (Next/Prev) or automatic (a track ends and
 * the next one starts) — the same whether the player is playing or paused, and its duration
 * is the FIXED [CaratulasTransitions.TRANSITION_MS] (2 s), never a function of the blend's
 * configured seconds. No time, state, duration or activation of the crossfade reaches these
 * preferences.
 *
 * Animations are never mandatory: the master switch turns them ALL off — every in-app
 * surface at once — whatever the crossfade does. Nothing is refused.
 *
 * Lives in `:core:data` so feature modules can inject it without depending on a concrete
 * preferences implementation. The DataStore-backed implementation is
 * [CaratulasTransitionPreferencesManager], bound via Hilt in `RepositoryModule`.
 */
interface CaratulasTransitionPreference {

    /**
     * The master switch for cover animations: everything everywhere, the ONE switch left.
     * Off, and no surface animates its cover — every surface swaps directly, whatever the
     * crossfade does. Default true.
     */
    val masterEnabled: Flow<Boolean>

    /** The selected transition's id, defaulting to [CaratulasTransitions.DEFAULT_ID] ("fundido"). */
    val selectedTransitionId: Flow<String>

    /** Persists the master switch — always, freely: animations are never mandatory. */
    suspend fun setMasterEnabled(value: Boolean)

    /** Persists the selected transition id (one of the `:core:ui` catalog's ids). */
    suspend fun setSelectedTransitionId(id: String)
}

/** The ids the preference stores. The catalog itself lives in `:core:ui` (CaratulasTransition). */
object CaratulasTransitions {

    /** The default and initial transition: a plain crossfade between the two covers. */
    const val DEFAULT_ID = "fundido"

    /**
     * The cover transition's own duration, FIXED (rama «Transiciones de carátulas 2»): the
     * 2 seconds the listener settled on — kept over the earlier round's 1.5 s — bidirectional
     * and the same on every surface, manual or automatic, playing or paused. Steady of pace,
     * with no abrupt cut, and not adjustable: it is never a function of the audio crossfade —
     * the hand-over runs at this very beat whether the blend is on, off, long or short.
     */
    const val TRANSITION_MS = 2_000L
}

/**
 * One snapshot of the carátulas transition system, combined from the switches. NOTHING of the
 * audio crossfade reaches this state (the decoupling): the hand-over fires on a track change
 * alone, playing or paused, and the duration is always the fixed
 * [CaratulasTransitions.TRANSITION_MS]. Every in-app surface — the mini player, the big art,
 * the fullscreen art — reads this one value; no surface carries a second switch to fork it.
 */
data class CaratulasTransitionState(
    /**
     * Whether the unified system animates at all: the master switch alone. Every in-app
     * surface obeys the same value — there is no in-app/widgets split to resolve any more.
     */
    val active: Boolean,

    /**
     * The animation's own duration, always the fixed [CaratulasTransitions.TRANSITION_MS]
     * — no timing source left to resolve, no blend to wait for.
     */
    val durationMs: Long,

    val selectedId: String,
)
