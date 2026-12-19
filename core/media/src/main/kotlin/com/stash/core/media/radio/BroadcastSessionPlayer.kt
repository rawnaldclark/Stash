package com.stash.core.media.radio

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi

/**
 * Android's media controls read title/artist. Format those fields only after ExoPlayer
 * merges ICY/ID3 tags: setting them on the MediaItem would mask subsequent song changes.
 */
@OptIn(UnstableApi::class)
internal class BroadcastSessionPlayer(local: Player) : ForwardingSimpleBasePlayer(local) {
    // Keep one listener across crossfade swaps, as ForwardingSimpleBasePlayer attaches on construction.
    fun follow(local: Player) = setPlayer(local)

    override fun getState(): State {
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
}
