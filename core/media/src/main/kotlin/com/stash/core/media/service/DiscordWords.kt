package com.stash.core.media.service

import androidx.media3.common.MediaItem
import com.stash.core.media.EXTRA_REMOTE_ART_URL

/**
 * What Discord is told of a song: which it is, its title, artist, album and cover. Words the player shows
 * beside those, such as a lyric line on a car's screen ([CarLyrics]), are left out: they change every few
 * seconds and Discord has nothing new to show.
 */
internal fun discordWords(item: MediaItem?): List<String?>? = item?.let {
    val meta = it.mediaMetadata
    listOf(
        it.mediaId,
        meta.title?.toString(),
        meta.artist?.toString(),
        meta.albumTitle?.toString(),
        meta.artworkUri?.toString(),
        meta.extras?.getString(EXTRA_REMOTE_ART_URL),
    )
}
