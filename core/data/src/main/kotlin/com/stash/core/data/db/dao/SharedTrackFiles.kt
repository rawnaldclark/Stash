package com.stash.core.data.db.dao

import android.util.Log
import kotlinx.coroutines.CancellationException

/**
 * Whether a track other than [trackId] still records [path] as its file.
 * Every place that deletes a track's file asks this first: two rows can
 * share one file (before imports picked a file name of their own, an import
 * named like a downloaded song took that song's file), and deleting the file
 * for one row would leave the other on nothing. The file then goes with the
 * last row that records it.
 *
 * A failed check answers true, so the file is kept: a leftover file is
 * harmless, another song's lost audio is not.
 */
suspend fun TrackDao.fileUsedByAnotherTrack(path: String, trackId: Long): Boolean {
    val others = try {
        countOtherTracksWithFilePath(path, trackId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "couldn't check whether another song plays from $path; keeping it", e)
        return true
    }
    if (others > 0) Log.i(TAG, "kept $path: $others other song(s) still play from it")
    return others > 0
}

/**
 * Whether a track other than [trackId] still records [artPath] as its album
 * art. The same contract as [fileUsedByAnotherTrack], for cover files: the
 * downloaded-art cover store (#928, `DownloadedCoverStore`) names files by
 * their content, so every track on one album records the same
 * `filesDir/downloaded_art/cover_<sha1>.jpg` in `album_art_path` — and
 * deleting the file for one row would leave the album's other rows pointing
 * at nothing, blank offline again. The file goes with the last row that
 * records it.
 *
 * A failed check answers true, so the file is kept: a leftover cover is
 * harmless, a whole album's lost covers offline is not.
 */
suspend fun TrackDao.artUsedByAnotherTrack(artPath: String, trackId: Long): Boolean {
    val others = try {
        countOtherTracksWithAlbumArtPath(artPath, trackId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "couldn't check whether another song shows $artPath; keeping it", e)
        return true
    }
    if (others > 0) Log.i(TAG, "kept $artPath: $others other song(s) still show it")
    return others > 0
}

private const val TAG = "SharedTrackFiles"
