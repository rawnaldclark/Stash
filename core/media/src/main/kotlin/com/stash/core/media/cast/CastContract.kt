package com.stash.core.media.cast

import com.stash.core.data.weblink.handoff.WireSong
import kotlinx.coroutines.flow.StateFlow

/**
 * Google Cast, as the rest of the app sees it (spec 2026-10-06 §2).
 *
 * Implemented in the app module (`com.stash.app.cast`, over the Google Cast
 * SDK), so core:media and the feature modules stay free of Cast SDK types.
 *
 * Main thread only, like the Cast SDK underneath.
 */
interface CastDevices {
    /** Where casting stands. [CastConnection.Unavailable] hides the cast button. */
    val connection: StateFlow<CastConnection>

    /** Speakers found on the network. Only kept fresh between [startScan] and [stopScan]. */
    val devices: StateFlow<List<CastDevice>>

    /** The connected receiver, or null. The playback service plays through it while non-null. */
    val remote: StateFlow<CastRemote?>

    fun startScan()
    fun stopScan()
    fun connect(deviceId: String)
    fun disconnect()
}

data class CastDevice(val id: String, val name: String)

sealed interface CastConnection {
    /** No Cast on this phone (Play Services missing or failed to start). */
    data object Unavailable : CastConnection
    data object Disconnected : CastConnection
    data class Connecting(val deviceName: String) : CastConnection
    data class Connected(val deviceName: String) : CastConnection
}

/**
 * One connected receiver running the Default Media Receiver. It holds a single
 * song at a time: the phone owns the queue (spec §1).
 */
interface CastRemote {
    val status: CastStatus

    /** The music still comes out of this phone (its Tidal app plays): the volume is the phone's own, not a receiver's. */
    val onThisPhone: Boolean get() = false

    /** Plays [media] now, replacing whatever the receiver held, including a song [setNext] queued. */
    fun load(media: CastMedia, startPositionMs: Long, autoplay: Boolean)

    /**
     * Queues [media] to play right after the current song, so the receiver
     * buffers it ahead and moves on without a gap (spec §3). Replaces any song
     * queued before; null just clears it. When the receiver moves on, its
     * status reports [media]'s contentId.
     */
    fun setNext(media: CastMedia?)

    /**
     * Jumps to the song [setNext] queued, which the receiver has already
     * buffered. False when nothing is queued after all (queueing failed, or
     * the receiver already moved on): the caller loads the song instead.
     */
    fun playNext(): Boolean

    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun stop()

    /** 0..1, the receiver's own volume. */
    fun setVolume(level: Float)
    fun setMuted(muted: Boolean)

    /** Called on the main thread whenever [status] may have changed. */
    fun addListener(listener: () -> Unit)
    fun removeListener(listener: () -> Unit)
}

/**
 * What the receiver is told to play. For a speaker [url] points at [CastMediaServer]; a browser (Remote v2) gets [song] instead,
 * the sync-v1 §2.1 Song it finds the music by, and [url] is empty.
 */
data class CastMedia(
    /** Identifies the song in [CastStatus.contentId] — the MediaItem's mediaId plus a load counter. */
    val contentId: String,
    val url: String,
    val contentType: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    val artworkUrl: String?,
    val durationMs: Long,
    /** The song a browser resolves (by YouTube id, ISRC, or its words), as the handoff sends it. Null for a speaker. */
    val song: WireSong? = null,
    /** "Playing from" (the queue's source label), shown by a browser. */
    val from: String? = null,
    /** False when [durationMs] may be a music video's, with its intro and outro, and not the song's. */
    val lengthIsTheSongs: Boolean = true,
)

data class CastStatus(
    val playerState: PlayerState,
    val idleReason: IdleReason,
    /** The [CastMedia.contentId] the receiver holds, or null when it holds nothing. */
    val contentId: String?,
    /** Interpolated between status messages, so it moves smoothly. */
    val positionMs: Long,
    /** 0 when the receiver doesn't know yet. */
    val durationMs: Long,
    val volume: Float,
    val muted: Boolean,
    /** False when the receiver can't set its volume (Safari on iOS): the volume keys and the device volume are left alone. */
    val canSetVolume: Boolean = true,
) {
    enum class PlayerState { IDLE, LOADING, BUFFERING, PLAYING, PAUSED }
    enum class IdleReason { NONE, FINISHED, CANCELLED, INTERRUPTED, ERROR }

    companion object {
        val EMPTY = CastStatus(PlayerState.IDLE, IdleReason.NONE, null, 0L, 0L, 1f, false)
    }
}
