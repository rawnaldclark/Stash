package com.stash.core.data.db.dao

import kotlinx.coroutines.flow.first

/** The Songs list's rows in Download mode, in its order. */
internal suspend fun TrackDao.libraryRows(): List<LibraryTrackRow> = rowsOf(getLibraryIdsByDateAdded().first())

/** The Songs list's rows in Stream only, in its order. */
internal suspend fun TrackDao.libraryRowsWithOnline(): List<LibraryTrackRow> = rowsOf(getLibraryWithOnlineIdsByDateAdded().first())

private suspend fun TrackDao.rowsOf(ids: List<Long>): List<LibraryTrackRow> {
    val rows = getLibraryRows(ids).associateBy { it.id }
    return ids.map { rows.getValue(it) }
}
