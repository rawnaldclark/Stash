package com.stash.core.model

/**
 * A song as a menu's "View Artist" and "View Album" see it: what finding its artist's or album's page needs. A library
 * track, a search result and a Your record song all become one ([toPageQuery] for a [Track]).
 *
 * @property videoId The song's YouTube Music video id when known: its artist is then read from the song itself, which
 *   tells apart two acts with one name. Null looks the song up by artist and title first.
 */
data class MusicPageQuery(
    val title: String,
    val artist: String,
    val album: String = "",
    val albumArtist: String = "",
    val videoId: String? = null,
)

fun Track.toPageQuery(): MusicPageQuery =
    MusicPageQuery(title = title, artist = artist, album = album, albumArtist = albumArtist, videoId = youtubeId)
