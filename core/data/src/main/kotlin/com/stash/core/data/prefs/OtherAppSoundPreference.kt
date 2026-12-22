package com.stash.core.data.prefs

import kotlinx.coroutines.flow.Flow

/**
 * What the music does under another app's short sound that only asks for room: directions, a message tone.
 * A sound that asks for silence (a call, a voice message) pauses the music whatever is chosen here.
 */
enum class OtherAppSound {
    /** Quieter until the sound ends. */
    LOWER,

    /** Paused, and playing again when the sound ends. */
    PAUSE,

    /** Carries on at full volume. */
    KEEP,
}

/** Settings › Playback › When another app plays sound. */
interface OtherAppSoundPreference {
    /** [OtherAppSound.LOWER] until chosen otherwise. */
    val choice: Flow<OtherAppSound>
    suspend fun setChoice(choice: OtherAppSound)
}
