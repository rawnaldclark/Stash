package com.stash.core.data.playlistfile

import android.content.Context
import android.net.Uri
import android.util.Log
import com.stash.core.data.repository.MusicRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** How an export went. */
sealed interface PlaylistFileExportResult {
    /** The file was written, with [songs] lines. */
    data class Saved(val songs: Int) : PlaylistFileExportResult

    /** The playlist has no songs to write: no file is written. */
    data object Empty : PlaylistFileExportResult

    /** The document couldn't be opened or written. */
    data object Failed : PlaylistFileExportResult
}

/**
 * A playlist's page › Share › Save as text file (issue #1111): the playlist's songs, as its page lists them, written as
 * [PlaylistTextExport] has them into the document the listener made in the system file picker.
 */
@Singleton
class PlaylistFileExport @Inject constructor(
    @ApplicationContext private val context: Context,
    private val musicRepository: MusicRepository,
) {
    /** Writes playlist [playlistId] into the document at [uri]; never throws but a cancellation. */
    suspend fun writeText(playlistId: Long, uri: String): PlaylistFileExportResult = withContext(Dispatchers.IO) {
        try {
            val tracks = musicRepository.getSongsByPlaylist(playlistId).first()
            val songs = PlaylistTextExport.count(tracks)
            if (songs == 0) return@withContext PlaylistFileExportResult.Empty
            val bytes = PlaylistTextExport.text(tracks).toByteArray(Charsets.UTF_8)
            // "wt": an existing document the listener picked again is replaced, not written over its start.
            val written = context.contentResolver.openOutputStream(Uri.parse(uri), "wt")?.use { it.write(bytes); true } ?: false
            if (!written) return@withContext PlaylistFileExportResult.Failed
            Log.i(TAG, "wrote $songs songs")
            PlaylistFileExportResult.Saved(songs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "can't write the playlist file: ${e.javaClass.simpleName}")
            PlaylistFileExportResult.Failed
        }
    }

    private companion object {
        const val TAG = "PlaylistFileExport"
    }
}
