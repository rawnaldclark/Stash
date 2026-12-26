package com.stash.data.download.files

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The covers of downloaded and imported songs, kept on the phone for good: `files/downloaded_art/`,
 * where Android never deletes anything (#928). The cover a download embeds lives in
 * [AlbumArtCache]'s folder under `cacheDir`, which Android (or a phone's cleaner app) may empty at
 * any time; a song's row records the copy here instead ([com.stash.core.data.db.entity.TrackEntity.albumArtPath]),
 * so its cover shows with no connection.
 *
 * A file is named by its content, as the cloud and scanned songs' covers are: the songs of one
 * album share one file. Rows record its absolute path, as they do for cloud covers. A cover file is
 * deleted only with the last song that records it (`artUsedByAnotherTrack`).
 */
@Singleton
class DownloadedArtStore @VisibleForTesting internal constructor(val dir: File) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(File(context.filesDir, DIR_NAME))

    /**
     * Saves [bytes] and returns the file's absolute path, or null when there is nothing to save or
     * it couldn't be written (the next pass tries again). A file of the same content already there
     * is reused.
     */
    fun save(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        return try {
            dir.mkdirs()
            val hash = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
            val file = File(dir, "$PREFIX$hash.jpg")
            // Written whole or not at all: to a temp name, then moved into place. A file of the
            // wrong size (a write cut short by a full disk) is replaced.
            if (!file.isFile || file.length() != bytes.size.toLong()) {
                val tmp = File(dir, "$PREFIX${UUID.randomUUID()}.tmp")
                try {
                    tmp.writeBytes(bytes)
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    tmp.delete()
                }
            } else {
                // Reused: made new again, so the start's sweep of covers no song records (which spares
                // a file written in the last hour) can't delete it before the caller's row records it.
                file.setLastModified(System.currentTimeMillis())
            }
            file.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "a cover couldn't be saved: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    companion object {
        /** In `filesDir`. The record's cover reader lists it among the library's cover folders. */
        const val DIR_NAME = "downloaded_art"
        const val PREFIX = "art_"
        private const val TAG = "DownloadedArtStore"
    }
}
