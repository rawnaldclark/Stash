package com.stash.feature.search

import com.stash.data.ytmusic.model.TrackSummary

/** One line of the album page's tracklist: a disc's header, or a song. */
internal sealed interface AlbumRow {
    /**
     * "Disc [number]", shown only on an album with more than one disc. [run] counts the headers (0, 1, ...): a disc
     * that comes back later in the list (discs 1, 2, 1) has its number twice but never its run, so keys use [run].
     */
    data class Disc(val number: Int, val run: Int) : AlbumRow

    /** [track] at [index] of the album's tracklist (the queue position tapping it plays from). */
    data class Song(val index: Int, val track: TrackSummary) : AlbumRow
}

/**
 * The tracklist [tracks] as rows. With [discCount] above 1 a [AlbumRow.Disc] header goes before the first song of each
 * disc, wherever the disc changes; a song that names no disc stays under the disc before it (the first one, from 1).
 * Otherwise there are no headers: every album before this one has none.
 */
internal fun albumRows(tracks: List<TrackSummary>, discCount: Int): List<AlbumRow> {
    val withDiscs = discCount > 1
    val rows = ArrayList<AlbumRow>(tracks.size + discCount)
    var disc = 0
    var run = 0
    tracks.forEachIndexed { index, track ->
        if (withDiscs) {
            val d = track.discNumber ?: disc.coerceAtLeast(1)
            if (d != disc) {
                rows += AlbumRow.Disc(d, run++)
                disc = d
            }
        }
        rows += AlbumRow.Song(index, track)
    }
    return rows
}

/** Where song [index] is in [rows], or null when it is not there. */
internal fun rowPositionOfSong(rows: List<AlbumRow>, index: Int): Int? =
    rows.indexOfFirst { it is AlbumRow.Song && it.index == index }.takeIf { it >= 0 }
