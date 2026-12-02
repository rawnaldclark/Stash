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
 * The persistent cover files of downloaded tracks, in their own directory:
 * `filesDir/downloaded_art/`. A file is named by its content (SHA-1), so every
 * track on one album shares it, and a row stores the absolute path in
 * `tracks.album_art_path` — the same convention [LocalImportCoordinator] uses.
 *
 * **Why `filesDir` and not `cacheDir` (#928).** Before this store, a
 * download's cover lived only in the audio file's own embedded art and in
 * [FileOrganizer.getAlbumArtDir] (`cacheDir/albumart/`) — both of which the
 * UI never reads for library rows, which load `album_art_path` first and fall
 * back to the remote `album_art_url`. Offline, that fallback is dead, and the
 * only surviving copies (the embedded art, the evictable cacheDir files) are
 * not looked at — so library rows went blank. `filesDir/` is durable storage
 * Android does not clear under storage pressure, the same home the scanned
 * songs' covers ([com.stash.feature.library.allsongs.ScannedCoverStore],
 * `filesDir/scanned_art/`) already use.
 *
 * **Part of the download, not a cache — so there is no eviction.** A cover
 * here is bytes the library already owns: the picture embedded in the audio
 * file, or the thumbnail the download fetched. The folder grows with the
 * library and never past it, and a cover goes away when the last track
 * recording it goes — every delete path checks whether another row still
 * shows it first (the same guard the audio files have, see
 * [com.stash.core.data.repository.MusicRepositoryImpl]). A size cap would
 * re-introduce #928 at scale: an evicted file's row is already stamped, so
 * nothing re-derives it and that row's art is blank for good — and an LRU
 * drops precisely the albums far down a long library, the ones a listener
 * with thousands of songs is scrolling to. That is why the scanned songs'
 * cover store is unbounded too. The only housekeeping is
 * [sweepStaleTempFiles]: a `.tmp` a dead process left behind is not a cover.
 */
@Singleton
class DownloadedCoverStore @VisibleForTesting internal constructor(val dir: File) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(File(context.filesDir, DIR_NAME))

    /**
     * Saves [bytes] and returns the absolute path to store: null when there
     * is nothing to save or the write failed (the caller leaves
     * `album_art_path` alone, so a later download of the album or the
     * downloaded-art backfill tries again).
     */
    fun save(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        return try {
            dir.mkdirs()
            val hash = MessageDigest.getInstance("SHA-1").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            val file = File(dir, "$PREFIX$hash.jpg")
            // Written whole or not at all: to a temp name, then renamed. A
            // file of the wrong size (one an older build left half-written)
            // is replaced. An atomic replace, as AlbumArtCache does:
            // File.renameTo can't replace an existing file everywhere.
            if (!file.exists() || file.length() != bytes.size.toLong()) {
                val tmp = File(dir, "$PREFIX${UUID.randomUUID()}.tmp")
                try {
                    tmp.writeBytes(bytes)
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    tmp.delete()
                }
                // The one moment a `.tmp` can outlive its writer is the
                // writer dying mid-move, so a completed write is the cheap
                // checkpoint to clear any a dead process left behind.
                sweepStaleTempFiles()
            }
            file.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "cover save failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * Deletes `.tmp` files older than [TMP_AGE_MS] — the half-written
     * leftovers of a process that died between writing and renaming. A young
     * one is left alone: it may belong to a save in flight on another thread.
     */
    @VisibleForTesting
    internal fun sweepStaleTempFiles() {
        try {
            val stale = System.currentTimeMillis() - TMP_AGE_MS
            dir.listFiles()
                ?.filter { it.name.endsWith(TMP_SUFFIX) && it.lastModified() < stale }
                ?.forEach { it.delete() }
        } catch (e: Exception) {
            Log.w(TAG, "temp sweep failed: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        /** In `filesDir`, next to `scanned_art` and `cloud_art`. */
        const val DIR_NAME = "downloaded_art"

        const val PREFIX = "cover_"

        /** A half-written file older than this is left over from a dead process. */
        const val TMP_AGE_MS = 60_000L

        private const val TMP_SUFFIX = ".tmp"
        private const val TAG = "DownloadedCoverStore"
    }
}
