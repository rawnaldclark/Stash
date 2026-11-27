package com.stash.data.download.backfill

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.mapper.toDomain
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.DownloadedCoverStore
import com.stash.data.download.files.EmbeddedPictureReader
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * One-shot backfill that gives already-downloaded tracks the durable cover
 * the download pipeline started writing (see [DownloadedCoverStore], #928).
 * Rows downloaded before then only carry the remote `album_art_url` — which
 * is dead offline — so their library rows go blank until this pass runs.
 *
 * ## Loop shape
 * `getTracksNeedingDownloadedArt(limit=50, offset=0)` is called repeatedly,
 * offset always 0: every processed row leaves the `WHERE … album_art_path IS
 * NULL` result set the moment [TrackDao.setAlbumArtPath] fires with either a
 * saved path or the `""` checked-and-none sentinel (the same convention
 * `scanned_songs.album_art_path` uses). A batch that comes back empty ends
 * the loop; a cancel mid-pass leaves processed rows stamped and the next run
 * picks up the rest.
 *
 * ## Per row, two rungs
 *  1. The picture embedded in the audio file itself
 *     ([EmbeddedPictureReader]) — pure offline work, works for plain paths
 *     and SAF `content://` rows alike, and covers tracks with no usable art
 *     URL at all.
 *  2. The remote cover via [AlbumArtCache] (in-flight dedup, sizing and
 *     URL-canonicalisation all apply). Runs only when the embedded read
 *     came up empty and a URL exists; offline it resolves to null.
 *
 * ## Termination guarantee
 * Every row this worker looks at gets stamped — saved path or `""` — so the
 * batch query always makes progress and the loop terminates even when the
 * whole library is unreadable. The `""` rows are retried wholesale on the
 * next app version: the scheduler's once-per-version gate (a new
 * [BackfillVersionTracker] key) re-enqueues the worker on every release, so
 * a track whose file was temporarily unreadable (or whose fetch failed
 * offline) misses at most one release, never forever. That trade (stamp and
 * terminate, retry per version) mirrors how [MetadataBackfillWorker] treats
 * its own failures.
 *
 * No banner or progress surface: the pass is silent housekeeping the user
 * sees as covers simply reappearing, not as work to wait on.
 */
@HiltWorker
class DownloadedArtBackfillWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val trackDao: TrackDao,
    private val albumArtCache: AlbumArtCache,
    private val pictureReader: EmbeddedPictureReader,
    private val coverStore: DownloadedCoverStore,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        while (true) {
            // OFFSET is always 0: each row leaves the result set via the
            // album_art_path stamp (a saved path OR the "" sentinel). See
            // the class KDoc.
            val batch = trackDao.getTracksNeedingDownloadedArt(BATCH_SIZE, offset = 0)
            if (batch.isEmpty()) break
            for (entity in batch) {
                processEntity(entity)
            }
        }
        return Result.success()
    }

    private suspend fun processEntity(entity: TrackEntity) {
        val pathString = entity.filePath ?: return stamp(entity.id, null)

        // Rung 1: the cover embedded in the audio file — offline, and the
        // bytes the file's own tags carry.
        val embedded = runCatching { pictureReader.read(pathString) }
            .onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "embedded read failed for ${entity.id}: ${e.message}")
            }
            .getOrNull()
        embedded?.let { bytes ->
            coverStore.save(bytes)?.let { path -> return stamp(entity.id, path) }
        }

        // Rung 2: the remote cover, through the same fetch/dedup rules the
        // download pipeline uses. Offline this resolves to null.
        val fromUrl = entity.albumArtUrl?.takeIf { it.isNotBlank() }?.let { url ->
            runCatching { albumArtCache.resolveArt(entity.toDomain()) }
                .onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w(TAG, "art resolve failed for ${entity.id}: ${e.message}")
                }
                .getOrNull()
        }?.let { art -> runCatching { albumArtCache.persistArtFile(art) }.getOrNull() }
        stamp(entity.id, fromUrl)
    }

    /**
     * Writes [path] on the row — a saved cover's absolute path, or `""` when
     * null: "checked, and none obtainable this pass" (keeps the batch query
     * moving; retried wholesale on the next app version). A throwing write is
     * logged and swallowed, as in [MetadataBackfillWorker]: the row would be
     * retried on the next batch query and the outer worker run ends anyway.
     */
    private suspend fun stamp(trackId: Long, path: String?) {
        runCatching { trackDao.setAlbumArtPath(trackId, path ?: "") }
            .onFailure { Log.w(TAG, "setAlbumArtPath failed for $trackId: ${it.message}") }
    }

    companion object {
        private const val TAG = "DownloadedArtBackfill"

        /**
         * Rows per batch. Each row costs a [android.media.MediaMetadataRetriever]
         * pass (and, when it has no embedded art, a possible network fetch), so
         * the batch stays small to bound both memory and the gap between
         * progress stamps. Same size as the metadata backfill's batch.
         */
        const val BATCH_SIZE = 50

        const val UNIQUE_WORK_NAME = "downloaded_art_backfill"
    }
}
