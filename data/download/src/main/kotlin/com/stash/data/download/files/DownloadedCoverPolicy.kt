package com.stash.data.download.files

import android.util.Log
import com.stash.core.data.prefs.AlbumCoverStoragePreference
import com.stash.core.model.AlbumCoverStorageMode
import kotlinx.coroutines.CancellationException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one place that turns the album-cover storage setting
 * ([AlbumCoverStoragePreference], Library & Storage) into decisions, so
 * the download pipeline, the imported-file path and the downloaded-art
 * backfill all follow the same rule (#928):
 *
 *  - [AlbumCoverStorageMode.PERMANENT] — a durable copy of every cover.
 *  - [AlbumCoverStorageMode.ORIGINAL] — the audio file's own embedded
 *    picture, addressed by [com.stash.core.model.EmbeddedArtSource];
 *    nothing is written to disk.
 *  - [AlbumCoverStorageMode.COMBINED] — the embedded picture when the
 *    file carries one, a durable copy only when it does not.
 */
@Singleton
class DownloadedCoverPolicy @Inject constructor(
    private val preference: AlbumCoverStoragePreference,
) {
    /**
     * The mode in force right now. A read that fails (a broken DataStore)
     * answers [AlbumCoverStorageMode.PERMANENT] — the fix's original
     * behaviour — the way every other preference reader in this app falls
     * back to its default; covers are never worth failing a download over.
     */
    suspend fun mode(): AlbumCoverStorageMode = try {
        preference.current()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "cover storage mode unreadable; using permanent copies", e)
        AlbumCoverStorageMode.PERMANENT
    }

    /**
     * Whether a durable copy should be written for a track whose audio
     * file already carries [hasEmbeddedArt]. Pure, so callers and tests
     * can decide before doing any I/O.
     */
    fun wantsDurableCopy(mode: AlbumCoverStorageMode, hasEmbeddedArt: Boolean): Boolean = when (mode) {
        AlbumCoverStorageMode.PERMANENT -> true
        AlbumCoverStorageMode.ORIGINAL -> false
        AlbumCoverStorageMode.COMBINED -> !hasEmbeddedArt
    }

    private companion object {
        private const val TAG = "DownloadedCoverPolicy"
    }
}
