package com.stash.core.media.tidal

/** What the phone's Tidal app plays right now, as its media session reports it. */
internal data class TidalNow(
    /** The session's own name for the song ("TRACK::150502627"), or null while it holds none. */
    val id: String?,
    val title: String?,
    val artist: String?,
    /** Whole seconds, as Tidal reports it. 0 when unknown. */
    val durationMs: Long,
    val state: State,
    val positionMs: Long,
    /** When [positionMs] was true (elapsedRealtime). */
    val positionAtMs: Long,
) {
    enum class State { STOPPED, PAUSED, BUFFERING, PLAYING }

    fun positionAt(nowMs: Long): Long =
        if (state == State.PLAYING) positionMs + (nowMs - positionAtMs).coerceAtLeast(0) else positionMs
}

/**
 * The phone's Tidal app, driven the way any media controller drives a player: through its media session, with the notification
 * access the user gave Stash. Nothing goes through a server, and Stash never sees the Tidal sign-in.
 *
 * Main thread only.
 */
internal interface TidalSession {
    /** What it plays, or null when its session is gone (not started yet, or closed by the system). */
    val now: TidalNow?

    /** Called whenever [now] may have changed. While a song plays that is many times a second. */
    var onChange: (() -> Unit)?

    /** Whether headphone buttons should reach Stash: while its song plays there. Off when the user plays Tidal by hand. */
    var keepButtons: Boolean

    /** Reaches the Tidal app, starting it in the background if it isn't running. False when that doesn't work. */
    suspend fun open(): Boolean

    /** Finds the song and plays it, in place of whatever Tidal plays. Nothing happens when Tidal hasn't got it. */
    fun playSong(title: String, artist: String, album: String?)

    fun play()
    fun pause()
    fun seekTo(positionMs: Long)

    /** Lets go of the app. What it plays goes on unless it was paused first. */
    fun close()
}
