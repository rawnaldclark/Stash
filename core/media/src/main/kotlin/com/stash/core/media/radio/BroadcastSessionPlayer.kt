package com.stash.core.media.radio

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.ListenableFuture

/**
 * What the media session shows while a live station plays. Android's media controls read title and artist, and a station has
 * neither until it sends a song: here they are the station's name, then the song with the station under it. Formatted only
 * after ExoPlayer merges the ICY or ID3 tags: set on the MediaItem, they would mask every song that follows.
 */
@OptIn(UnstableApi::class)
internal class BroadcastSessionPlayer(
    local: Player,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) : ForwardingSimpleBasePlayer(local) {

    /** When the station was paused, whoever paused it (a button, a call, headphones pulled out). */
    private var pausedAtMs = C.TIME_UNSET

    /** Shows [local]'s station, on this one instance for as long as the service lives: it attaches a listener for good. */
    fun follow(local: Player) = setPlayer(local)

    /** The station ended: lets go of the phone's player, so that music plays with nothing listening in between. */
    fun rest() {
        setPlayer(object : SimpleBasePlayer(applicationLooper) {
            override fun getState(): State = State.Builder().build()
        })
        pausedAtMs = C.TIME_UNSET
    }

    override fun getState(): State {
        pausedAtMs = if (player.playWhenReady) C.TIME_UNSET else if (pausedAtMs == C.TIME_UNSET) clock() else pausedAtMs
        val base = super.getState()
        val metadata = base.currentMetadata
        if (metadata.mediaType != MediaMetadata.MEDIA_TYPE_RADIO_STATION) return base
        val name = metadata.station?.toString() ?: return base
        val song = broadcastInfo(name, metadata.title?.toString(), metadata.artist?.toString(), failed = false).nowPlaying
        val display = metadata.buildUpon()
            .setTitle(song ?: name)
            .setArtist(if (song == null) null else name)
            .build()
        return base.buildUpon().setPlaylist(base.timeline, base.currentTracks, display).build()
    }

    /**
     * Play after a pause of [REJOIN_AFTER_MS] or more joins the station where it is now. Without this the last minute that
     * was read before the pause plays first, however old it is, and then the stream breaks off to connect again.
     */
    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        val since = pausedAtMs
        if (playWhenReady && since != C.TIME_UNSET && clock() - since >= REJOIN_AFTER_MS) player.seekToDefaultPosition()
        return super.handleSetPlayWhenReady(playWhenReady)
    }

    companion object {
        const val REJOIN_AFTER_MS = 30_000L
    }
}
