package com.stash.feature.library

import android.content.res.Resources

/**
 * What Your Downloads' own page says after songs were deleted there: of the ones taken out, [kept] stayed for Liked Songs or
 * another playlist and [deleted] are gone. The rule is every playlist's (MusicRepository.removeTrackFromPlaylistAndMaybeDelete),
 * and the question before it says so (`playlist_delete_library_dialog_body`).
 */
internal fun downloadsDeletedMessage(deleted: Int, kept: Int, resources: Resources): String {
    val gone = { resources.getQuantityString(R.plurals.playlist_deleted_from_library_count, deleted, deleted) }
    return when {
        kept == 0 && deleted <= 1 -> resources.getString(R.string.playlist_deleted_from_library)
        kept == 0 -> gone()
        deleted == 0 -> resources.getQuantityString(R.plurals.playlist_downloads_only_left, kept, kept)
        else -> gone() + " " + resources.getQuantityString(R.plurals.playlist_downloads_some_stay, kept, kept)
    }
}
