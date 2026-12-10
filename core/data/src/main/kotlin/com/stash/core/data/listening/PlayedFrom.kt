package com.stash.core.data.listening

import com.stash.core.model.PlaybackSource
import com.stash.core.model.PlaylistType

/**
 * What a listen was played from, as `listening_events` keeps it (v83: `played_from_kind`, `_id`, `_name`,
 * `_artist`). Home's "Your listening" shows an album, a playlist or the Liked list as one card for every song
 * heard from it; every other kind shows its songs one by one.
 *
 * Written once, when the listen is recorded ([com.stash.core.media.listening.ListeningRecorder]), from the
 * queue's [PlaybackSource] as it was when the song started. Never synced or exported.
 */
data class PlayedFrom(
    /** One of [Kind]. */
    val kind: String,
    /** See `ListeningEventEntity.playedFromId`. */
    val id: String? = null,
    val name: String? = null,
    /** An album's artist. */
    val artist: String? = null,
) {
    /** The values of `played_from_kind`. */
    object Kind {
        const val ALBUM = "album"
        const val PLAYLIST = "playlist"

        /** A playlist the app or a service makes: a Stash Mix, Daily Discover, a synced Daily Mix. */
        const val MIX = "mix"
        const val LIKED = "liked"
        const val ARTIST = "artist"
        const val RADIO = "radio"
        const val SEARCH = "search"

        /** Known to be none of the above: a single song, a queue from History, a Community post, another app's queue. */
        const val NONE = "none"
    }

    companion object {
        val NONE = PlayedFrom(Kind.NONE)

        /**
         * [source] as a listen keeps it. A playlist is a [Kind.MIX] when [playlistType] says the app or a
         * service makes it ([MIX_TYPES]), else a [Kind.PLAYLIST] (an unknown type too). An album without a name
         * can't be shown or found again, so it is [NONE].
         */
        fun of(source: PlaybackSource, playlistType: PlaylistType?): PlayedFrom = when (source) {
            is PlaybackSource.Album ->
                if (source.name.isBlank()) NONE
                else PlayedFrom(Kind.ALBUM, source.albumId, source.name, source.artist.takeIf { it.isNotBlank() })
            is PlaybackSource.Playlist -> PlayedFrom(
                kind = if (playlistType in MIX_TYPES) Kind.MIX else Kind.PLAYLIST,
                id = source.playlistId.toString(),
                name = source.name.takeIf { it.isNotBlank() },
            )
            is PlaybackSource.Liked -> PlayedFrom(Kind.LIKED, source.filter.ifBlank { LIKED_ALL })
            is PlaybackSource.Artist -> PlayedFrom(Kind.ARTIST, name = source.name.takeIf { it.isNotBlank() })
            is PlaybackSource.Radio -> PlayedFrom(Kind.RADIO, name = source.label.takeIf { it.isNotBlank() })
            is PlaybackSource.Search -> PlayedFrom(Kind.SEARCH)
            is PlaybackSource.Library,
            is PlaybackSource.AllSongs,
            is PlaybackSource.Handoff,
            is PlaybackSource.Listening,
            is PlaybackSource.Community,
            is PlaybackSource.Unknown,
            -> NONE
        }

        /** The Liked list unfiltered ([PlaybackSource.Liked.filter]). */
        const val LIKED_ALL = "ALL"

        /** Playlists the app or a service makes: Stash Mixes and Daily Discover, the downloads mix, a synced Daily Mix. */
        private val MIX_TYPES = setOf(PlaylistType.STASH_MIX, PlaylistType.DAILY_MIX, PlaylistType.DOWNLOADS_MIX)
    }
}
