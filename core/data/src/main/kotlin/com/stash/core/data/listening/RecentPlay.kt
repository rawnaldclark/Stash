package com.stash.core.data.listening

import com.stash.core.data.db.dao.RecentPlayRow
import com.stash.core.data.db.entity.TrackEntity
import com.stash.data.ytmusic.model.AlbumSource

/**
 * One card of Home's "Your listening" rail (owner's option A, 2026-12-10): an album, a playlist (a mix, the
 * Liked list) or a song, whichever the listener went back to. Newest first; every song heard from an album or a
 * playlist counts as that album or playlist, and repeated plays are one card.
 */
sealed interface RecentPlay {
    /** The song of the newest listen: a song card's song, and an album card's cover. */
    val track: TrackEntity

    /** When that listen started (epoch ms). */
    val lastPlayedAt: Long

    /** A song heard on its own (or from a radio, a search, before v83, on another device). */
    data class Song(override val track: TrackEntity, override val lastPlayedAt: Long) : RecentPlay

    /**
     * An album: the library's ([albumId] null: its songs are found by [name] and [artist]) or one streamed from its
     * page ([albumId] "<catalog>:<browse id>", loaded again to play it). A playlist page only streamed, not in the
     * library, is one too ([streamedPlaylist]; [artist] is its maker): see PlaybackSource.Album.
     */
    data class Album(
        val name: String,
        val artist: String,
        val albumId: String?,
        override val track: TrackEntity,
        override val lastPlayedAt: Long,
    ) : RecentPlay {
        /** A streamed playlist page (YouTube Music's, Qobuz's), not an album: its card says "Playlist". */
        val streamedPlaylist: Boolean
            get() = albumId?.substringBefore(':', missingDelimiterValue = "") in STREAMED_PLAYLIST_CATALOGS
    }

    /** A playlist in the library; [mix] for one the app or a service makes. [covers]: up to four, in its order. */
    data class Playlist(
        val playlistId: Long,
        val name: String,
        val songs: Int,
        val covers: List<String>,
        val mix: Boolean,
        override val track: TrackEntity,
        override val lastPlayedAt: Long,
    ) : RecentPlay

    /** The Liked list ([filter]: "ALL", or the service it was narrowed to). [covers]: the newest likes'. */
    data class Liked(
        val filter: String,
        val songs: Int,
        val covers: List<String>,
        override val track: TrackEntity,
        override val lastPlayedAt: Long,
    ) : RecentPlay

    companion object {
        /** Covers in a playlist card's mosaic. */
        const val MOSAIC = 4

        /** The catalogs of [Album.albumId] that are playlist pages ([AlbumSource]'s names). */
        val STREAMED_PLAYLIST_CATALOGS: Set<String> = setOf(AlbumSource.YOUTUBE_PLAYLIST.name, AlbumSource.QOBUZ_PLAYLIST.name)

        /**
         * [row] as a card. [playlistCovers] and [liked] are asked only for a playlist and the Liked list. A
         * playlist row with no usable id (never written so, but read defensively) is its song.
         */
        suspend fun of(
            row: RecentPlayRow,
            playlistCovers: suspend (Long) -> List<String>,
            liked: suspend () -> Pair<Int, List<String>>,
        ): RecentPlay = when (row.fromKind) {
            PlayedFrom.Kind.ALBUM -> Album(
                name = row.fromName.orEmpty(),
                artist = row.fromArtist.orEmpty(),
                albumId = row.fromId?.takeIf { it.isNotBlank() },
                track = row.track,
                lastPlayedAt = row.lastPlayedAt,
            )
            PlayedFrom.Kind.PLAYLIST, PlayedFrom.Kind.MIX -> row.fromId?.toLongOrNull()?.let { id ->
                Playlist(
                    playlistId = id,
                    // The name it has now; the one it had when played if the row has none.
                    name = row.playlistName?.takeIf { it.isNotBlank() } ?: row.fromName.orEmpty(),
                    songs = row.playlistSongs ?: 0,
                    covers = playlistCovers(id),
                    mix = row.fromKind == PlayedFrom.Kind.MIX,
                    track = row.track,
                    lastPlayedAt = row.lastPlayedAt,
                )
            } ?: Song(row.track, row.lastPlayedAt)
            PlayedFrom.Kind.LIKED -> {
                val (songs, covers) = liked()
                Liked(row.fromId?.takeIf { it.isNotBlank() } ?: PlayedFrom.LIKED_ALL, songs, covers, row.track, row.lastPlayedAt)
            }
            else -> Song(row.track, row.lastPlayedAt)
        }
    }
}
