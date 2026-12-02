package com.stash.data.download.backfill

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.mapper.toDomain
import com.stash.core.model.AlbumCoverStorageMode
import com.stash.core.model.EmbeddedArtSource
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.DownloadedCoverPolicy
import com.stash.data.download.files.DownloadedCoverStore
import com.stash.data.download.files.EmbeddedPictureReader
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * One-shot backfill that gives already-downloaded tracks the offline cover
 * the download pipeline started recording (see [DownloadedCoverStore], #928).
 * Rows downloaded before then only carry the remote `album_art_url` — which
 * is dead offline — so their library rows go blank until this pass runs.
 *
 * ## Loop shape
 * `getTracksNeedingDownloadedArt(limit=50, offset=0)` is called repeatedly,
 * offset always 0: every processed row leaves the `WHERE … album_art_path IS
 * NULL` result set the moment [TrackDao.setAlbumArtPath] fires with either a
 * cover address or the `""` checked-and-none sentinel (the same convention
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
 * ## Storage modes (#928)
 * The rungs follow the user's Album cover storage choice
 * ([DownloadedCoverPolicy]): a file that carries its own picture is
 * addressed `embedded:` — no copy written — in the read-from-audio-files and
 * combined modes, and given a durable copy in the permanent mode; a file
 * without one falls to the remote rung, whose cover is stored wherever the
 * mode stores a download's (the read-from-audio-files mode skips the remote
 * rung entirely: nothing it resolves would be written, and the row's URL
 * still draws online). A mode switch to a copy-writing mode re-runs this
 * sweep over the `embedded:` rows too ([includeEmbedded]), re-deriving them
 * under the new rule.
 *
 * ## Termination
 * Every row this worker looks at gets stamped — a cover address or `""` —
 * so the batch query normally makes progress and the loop ends on the first
 * empty batch. The one case that can't progress is a stamp whose DB write
 * keeps failing (a write-broken database): the row stays `IS NULL` and the
 * batch query would hand it back forever, so the loop never continues past
 * a failed write: the run ends with [Result.retry] and WorkManager's backoff
 * spaces the next attempt, by which time every row stamped before the
 * failure stays stamped and only the unstamped tail is read again. The `""`
 * rows are retried wholesale on the next app version: the scheduler's
 * once-per-version gate (a new [BackfillVersionTracker] key) re-enqueues
 * the worker on every release, so a track whose file was temporarily
 * unreadable (or whose fetch failed offline) misses at most one release,
 * never forever. That trade (stamp and terminate, retry per version)
 * mirrors how [MetadataBackfillWorker] treats its own failures.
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
    private val coverPolicy: DownloadedCoverPolicy,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val mode = coverPolicy.mode()
        // A copy-writing mode also re-checks rows already carrying an
        // "embedded:" address: a mode switch asked for durable copies.
        val includeEmbedded = mode != AlbumCoverStorageMode.ORIGINAL
        while (true) {
            // OFFSET is always 0: each row leaves the result set via the
            // album_art_path stamp (a cover address OR the "" sentinel). See
            // the class KDoc.
            val batch = trackDao.getTracksNeedingDownloadedArt(BATCH_SIZE, offset = 0, includeEmbedded = includeEmbedded)
            if (batch.isEmpty()) return Result.success()
            for (entity in batch) {
                // A failed stamp write leaves the row IS NULL, so the next
                // offset-0 query would select it again forever. Stop the run
                // and let WorkManager's backoff retry instead.
                if (!processEntity(entity, mode)) return Result.retry()
            }
        }
    }

    /** Returns false only when the row's stamp write failed (see [stamp]). */
    private suspend fun processEntity(entity: TrackEntity, mode: AlbumCoverStorageMode): Boolean {
        val pathString = entity.filePath ?: return stamp(entity.id, null)

        // Rung 1: the cover embedded in the audio file — offline, and the
        // bytes the file's own tags carry.
        val embedded = runCatching { pictureReader.read(pathString) }
            .onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "embedded read failed for ${entity.id}: ${e.message}")
            }
            .getOrNull()
        if (embedded != null) {
            when (mode) {
                // The file carries its own picture: address it, no copy.
                AlbumCoverStorageMode.ORIGINAL, AlbumCoverStorageMode.COMBINED ->
                    return stamp(entity.id, EmbeddedArtSource.uriFor(pathString))
                AlbumCoverStorageMode.PERMANENT ->
                    coverStore.save(embedded)?.let { path -> return stamp(entity.id, path) }
            }
        }

        // Rung 2: the remote cover, through the same fetch/dedup rules the
        // download pipeline uses. Offline this resolves to null. The
        // read-from-audio-files mode skips it entirely: nothing it resolves
        // would be written anywhere, and the row's URL still draws online.
        if (mode == AlbumCoverStorageMode.ORIGINAL) return stamp(entity.id, null)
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
     * Writes [path] on the row — a cover's address (a durable copy's
     * absolute path, or an `embedded:` address into the row's own audio
     * file), or `""` when null: "checked, and none obtainable this pass"
     * (keeps the batch query moving; retried wholesale on the next app
     * version). Returns false only when the write itself failed (disk full,
     * a locked database): the caller ends the run with [Result.retry]
     * rather than loop over the row it could not stamp. Cancellation is
     * never swallowed.
     */
    private suspend fun stamp(trackId: Long, path: String?): Boolean =
        try {
            trackDao.setAlbumArtPath(trackId, path ?: "")
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "setAlbumArtPath failed for $trackId: ${e.message}")
            false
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
