package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow

/** What the music does while another app asks to be heard for a moment: directions, a message tone, a call. */
enum class OtherAppSound {
    /** Quieter under a sound that only asks for room (directions, a tone); paused for one that asks for silence. */
    LOWER,

    /** Paused for any of them, and playing again when it ends. */
    PAUSE,

    /** Carries on at full volume. Only an app that takes over for good (another player) still stops it. */
    KEEP,
}

/** Settings › Playback › When another app plays sound. */
interface OtherAppSoundPreference {
    /** [OtherAppSound.LOWER] until chosen otherwise. */
    val choice: Flow<OtherAppSound>
    suspend fun setChoice(choice: OtherAppSound)
}
