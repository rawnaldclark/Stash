package com.stash.core.data.playlistfile

import com.stash.core.model.Track

/**
 * A playlist as a plain text file (issue #1111): a song a line, "Artist - Title", in the playlist's order. It is the list
 * [TextPlaylist] reads back, and the one converters (TuneMyMusic, Soundiiz) take to move a playlist to another service.
 * Pure Kotlin: [PlaylistFileExport] writes the file.
 */
object PlaylistTextExport {
    const val MIME_TYPE = "text/plain"

    /**
     * [tracks] as the file's text: UTF-8, each line ending in `\n`. A song with no artist is its title alone, and one with
     * neither is left out. A line break or tab in a song's words becomes a space, so every song stays one line.
     */
    fun text(tracks: List<Track>): String {
        val out = StringBuilder()
        for (track in tracks) {
            line(track.artist, track.title)?.let { out.append(it).append('\n') }
        }
        return out.toString()
    }

    /** How many lines [text] gives [tracks]: the songs the file holds. */
    fun count(tracks: List<Track>): Int = tracks.count { line(it.artist, it.title) != null }

    /**
     * The name offered for the file: the playlist's, without the characters a file name can't hold, and ".txt". A playlist
     * with no usable name is "Playlist.txt".
     */
    fun fileName(playlistName: String): String {
        val base = oneLine(playlistName.replace(UNSAFE_IN_NAME, " "))
            .trim('.', ' ')
            .take(MAX_NAME)
            .trim()
            .ifEmpty { "Playlist" }
        return "$base.txt"
    }

    private fun line(artist: String, title: String): String? {
        val a = oneLine(artist)
        val t = oneLine(title)
        return when {
            t.isEmpty() -> null
            a.isEmpty() -> t
            else -> "$a - $t"
        }
    }

    /** Control characters (line breaks, tabs) as spaces, every run of whitespace one space. */
    private fun oneLine(s: String): String = s.replace(CONTROL, " ").replace(SPACES, " ").trim()

    private val CONTROL = Regex("\\p{Cntrl}")
    private val SPACES = Regex("\\s+")

    /** What Windows, Android's storage and most file systems refuse in a name. */
    private val UNSAFE_IN_NAME = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")

    private const val MAX_NAME = 100
}
