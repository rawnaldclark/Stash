package com.stash.data.download.lossless

/** What an on-demand check of one lossless source found. Never persisted. */
sealed interface ProbeState {
    data object Checking : ProbeState
    data object Ready : ProbeState

    /** Held back for now and coming back by itself: a Qobuz login in its cooldown, an add-on set aside, a busy Tidal. */
    data object Paused : ProbeState

    /** Stash's Tidal: today's allowance is spent (the daily-allowance line shows when it resets). */
    data object LimitReached : ProbeState
    data object NotAnswering : ProbeState
    data object Off : ProbeState
}
