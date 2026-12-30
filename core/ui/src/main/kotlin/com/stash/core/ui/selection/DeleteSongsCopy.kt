package com.stash.core.ui.selection

import com.stash.core.model.Track
import com.stash.core.model.keepsFileWhenBlocked

/** What the question before deleting one song says about it, with [alsoBlock] as its tick stands. */
fun deleteSongBody(track: Track, alsoBlock: Boolean): String =
    deleteBody("\"${track.title}\" by ${track.artist}", listOf(track), alsoBlock)

/** What the question before deleting several songs says about them, with [alsoBlock] as its tick stands. */
fun deleteSongsBody(tracks: List<Track>, alsoBlock: Boolean): String =
    deleteBody(if (tracks.size == 1) "1 song" else "${tracks.size} songs", tracks, alsoBlock)

/**
 * Every song leaves the library. A song with no file on this device has nothing more to say, and one the block leaves in the
 * listener's own folder ([keepsFileWhenBlocked]) isn't called deleted: the question says that its file stays.
 */
private fun deleteBody(what: String, tracks: List<Track>, alsoBlock: Boolean): String {
    val (kept, deleted) = tracks.filter { it.isDownloaded }.partition { alsoBlock && it.keepsFileWhenBlocked }
    return buildString {
        append(what).append(" will be removed from your library")
        when (deleted.size) {
            0 -> append(".")
            tracks.size -> append(" and deleted from this device.")
            1 -> append(". 1 of them is also deleted from this device.")
            else -> append(". ${deleted.size} of them are also deleted from this device.")
        }
        when {
            kept.isEmpty() -> Unit
            tracks.size == 1 -> append(" Its file stays where it is.")
            kept.size == 1 -> append(" The file you imported stays where it is.")
            else -> append(" The ${kept.size} files you imported stay where they are.")
        }
    }
}
