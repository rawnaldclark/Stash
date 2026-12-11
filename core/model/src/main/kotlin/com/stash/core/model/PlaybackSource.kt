package com.stash.core.model

/**
 * What a queue is playing FROM — shown in Now Playing ("Playing from Chill
 * Vibes") and persisted alongside the queue so a resumed session remembers
 * its context, not just its tracks.
 */
sealed class PlaybackSource {
    data object Library : PlaybackSource()
    data class Liked(val filter: String) : PlaybackSource()
    data class Playlist(val playlistId: Long, val name: String) : PlaybackSource()
    data class Artist(val name: String) : PlaybackSource()

    /**
     * An album, which [albumId] names so it can be played again from Home's "Your listening": one saved in the
     * library (Library › Albums) as "SAVED:<its playlist id>" ([savedAlbumId]), one streamed from its page as
     * "<catalog>:<browse id>" ("YOUTUBE:MPREb_…", [streamedAlbumId]). A playlist page that isn't in the library
     * (YouTube Music's, Qobuz's) is one too, by its catalog ("YOUTUBE_PLAYLIST:VL…"): it has no library playlist
     * to be a [Playlist] of, and [artist] is then its maker. Null for the songs the library files under one album
     * name (the album page opened from a song), found again by [name] and [artist].
     */
    data class Album(val name: String, val artist: String, val albumId: String? = null) : PlaybackSource()
    data class Radio(val label: String) : PlaybackSource()
    data object Search : PlaybackSource()
    data object AllSongs : PlaybackSource()

    /**
     * A queue continued from a linked browser ("Pick up where you left off", link-sync spec §8.3): the other
     * device's "Playing from" label, as text only. Display only; the queue is this device's own from then on.
     */
    data class Handoff(val label: String) : PlaybackSource()

    /**
     * A queue started from "Your listening" (History, later Top songs): [label] says which part, e.g.
     * "History · Sat, Oct 11". Display only, like [Handoff]; the label may contain "|".
     */
    data class Listening(val label: String) : PlaybackSource()

    /**
     * A Community post's Play or Shuffle: [label] is the post's title. [postId] lets Community count how long
     * the post's songs played (30 s lets you vote on it); the label may contain "|".
     */
    data class Community(val postId: String, val label: String) : PlaybackSource()
    data object Unknown : PlaybackSource()

    /** Pipe-delimited encoding for DataStore. Names containing "|" will
     *  mis-split on restore — acceptable for a display-only label. */
    fun serialize(): String = when (this) {
        is Library -> "LIBRARY"
        is Liked -> "LIKED|$filter"
        is Playlist -> "PLAYLIST|$playlistId|$name"
        is Artist -> "ARTIST|$name"
        is Album -> if (albumId == null) "ALBUM|$name|$artist" else "ALBUM|$name|$artist|$albumId"
        is Radio -> "RADIO|$label"
        is Search -> "SEARCH"
        is AllSongs -> "ALL_SONGS"
        is Handoff -> "HANDOFF|$label"
        is Listening -> "LISTENING|$label"
        is Community -> "COMMUNITY|$postId|$label"
        is Unknown -> "UNKNOWN"
    }

    /** User-facing label for the Now Playing "Playing from" line. */
    val displayLabel: String
        get() = when (this) {
            is Library -> "Library"
            is Liked -> when (filter) {
                "ALL" -> "Liked Songs"
                else -> "Liked Songs (${filter.lowercase().replaceFirstChar { it.uppercase() }})"
            }
            is Playlist -> name
            is Artist -> name
            is Album -> name
            is Radio -> "$label Radio"
            is Search -> "Search"
            is AllSongs -> "On this device"
            is Handoff -> label
            is Listening -> label
            is Community -> label
            is Unknown -> ""
        }

    companion object {
        /** [Album.albumId] for an album streamed from its page: its catalog ("YOUTUBE", "QOBUZ") and browse id. */
        fun streamedAlbumId(catalog: String, browseId: String): String = "$catalog:$browseId"

        /** [Album.albumId]'s catalog for an album saved in the library ([savedAlbumId]). */
        const val SAVED_ALBUM = "SAVED"

        /** [Album.albumId] for an album saved in the library: the playlist row Stash files it as. */
        fun savedAlbumId(playlistId: Long): String = "$SAVED_ALBUM:$playlistId"

        fun deserialize(raw: String?): PlaybackSource {
            if (raw.isNullOrBlank()) return Unknown
            val parts = raw.split("|")
            return when (parts.getOrNull(0)) {
                "LIBRARY" -> Library
                "LIKED" -> Liked(parts.getOrElse(1) { "ALL" })
                "PLAYLIST" -> {
                    val id = parts.getOrNull(1)?.toLongOrNull() ?: return Unknown
                    Playlist(id, parts.getOrElse(2) { "" })
                }
                "ARTIST" -> Artist(parts.getOrElse(1) { "" })
                "ALBUM" -> Album(parts.getOrElse(1) { "" }, parts.getOrElse(2) { "" }, parts.getOrNull(3)?.takeIf { it.isNotEmpty() })
                "RADIO" -> Radio(parts.getOrElse(1) { "" })
                "SEARCH" -> Search
                "ALL_SONGS" -> AllSongs
                "HANDOFF" -> Handoff(parts.drop(1).joinToString("|"))
                "LISTENING" -> Listening(parts.drop(1).joinToString("|"))
                "COMMUNITY" -> Community(parts.getOrElse(1) { "" }, parts.drop(2).joinToString("|"))
                else -> Unknown
            }
        }
    }
}
