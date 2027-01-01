package com.stash.core.ui.selection

import android.content.res.Resources
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import com.stash.core.model.keepsFileWhenBlocked
import com.stash.core.ui.R

/** What the question before deleting one song says about it, with [alsoBlock] as its tick stands. */
fun deleteSongBody(track: Track, alsoBlock: Boolean, resources: Resources): String =
    deleteBody(listOf(track), alsoBlock, resources) { withFile ->
        resources.getString(if (withFile) R.string.delete_song_body_file else R.string.delete_song_body, track.title, track.artist)
    }

/** What the question before deleting several songs says about them, with [alsoBlock] as its tick stands. */
fun deleteSongsBody(tracks: List<Track>, alsoBlock: Boolean, resources: Resources): String =
    deleteBody(tracks, alsoBlock, resources) { withFiles ->
        resources.getQuantityString(if (withFiles) R.plurals.delete_songs_body_files else R.plurals.delete_songs_body, tracks.size, tracks.size)
    }

/**
 * Every song leaves the library. A song with no file on this device has nothing more to say, and one the block leaves in the
 * listener's own folder ([keepsFileWhenBlocked]), or a file of theirs On this device found, isn't called deleted: the question says that its file stays.
 *
 * @param first The first sentence; true when every song's file goes with it.
 */
private fun deleteBody(tracks: List<Track>, alsoBlock: Boolean, resources: Resources, first: (Boolean) -> String): String {
    val (kept, deleted) = tracks.filter { it.isDownloaded }.partition { it.source == MusicSource.DEVICE || (alsoBlock && it.keepsFileWhenBlocked) }
    val allGo = deleted.isNotEmpty() && deleted.size == tracks.size
    return listOfNotNull(
        first(allGo),
        if (deleted.isEmpty() || allGo) null else resources.getQuantityString(R.plurals.delete_songs_some_files, deleted.size, deleted.size),
        when {
            kept.isEmpty() -> null
            tracks.size == 1 -> resources.getString(R.string.delete_song_file_stays)
            else -> resources.getQuantityString(R.plurals.delete_songs_files_stay, kept.size, kept.size)
        },
    ).joinToString(" ")
}
