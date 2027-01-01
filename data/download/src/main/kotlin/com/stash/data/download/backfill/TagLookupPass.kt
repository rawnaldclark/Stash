package com.stash.data.download.backfill

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.stash.data.download.files.LibraryRewriteGate
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.prefs.CatalogueTagsPreference
import com.stash.core.data.sync.DownloadSlots
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.MetadataEmbedder
import com.stash.data.download.files.OwedTagLookups
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.concurrent.TimeUnit

/** Whether a song's file is in use right now (playing or next, or being sent to a computer): the pass leaves it for later. */
fun interface TagPassGuard {
    suspend fun inUse(trackId: Long): Boolean

    /** Nothing is ever in use (tests). */
    object Never : TagPassGuard {
        override suspend fun inUse(trackId: Long): Boolean = false
    }
}

/**
 * Fills in the album, year, track number and genre of the songs a download saved without their catalogue lookup
 * ([OwedTagLookups]) because the catalogue was busy in a bulk sync.
 *
 * - **When:** [TagLookupPass.schedule] enqueues it (unique, a minute after the first debt, and at each app start
 *   with debts left). It runs only while downloads are idle: if any download slot is taken it asks WorkManager to
 *   try again ([Result.retry], a minute apart) and takes no slot itself, so it never holds up a download or playback.
 * - **How:** one song at a time through [MetadataEmbedder.embedMetadataReporting] on its patient path (one catalogue
 *   request per 3.2 s), which writes only the blanks. It stops between songs when a download starts or the Settings
 *   switch ([CatalogueTagsPreference]) goes off, and a lookup itself sends nothing with the switch off. A cancel
 *   (the work stopped) is rethrown, and the song in hand stays owed.
 * - **Leaves alone:** a song that is playing, next in the queue or being sent ([TagPassGuard]) stays owed for the
 *   next run. A song whose file is gone, that is not a local file (SAF), or that was removed is dropped from the debt.
 * - **Survives restarts:** the debt is in a DataStore, and the work is WorkManager's.
 */
@HiltWorker
class TagLookupPassWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val owed: OwedTagLookups,
    private val trackDao: TrackDao,
    private val metadataEmbedder: MetadataEmbedder,
    private val albumArtCache: AlbumArtCache,
    private val preference: CatalogueTagsPreference,
    private val downloadSlots: DownloadSlots,
    private val guard: TagPassGuard,
    private val gate: LibraryRewriteGate,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        var waiting = false
        for (entry in owed.entries()) {
            currentCoroutineContext().ensureActive()
            // Switched off: nothing is sent, and the debt waits for the switch to come back on.
            if (!preference.current()) return Result.success()
            if (!downloadsIdle()) return Result.retry()
            // A pass that moves or shrinks the files has the library: both writing one file would lose one's work.
            if (gate.heldBy != null) return Result.retry()
            val id = resolve(entry) ?: continue
            when (settle(id)) {
                Settled.DONE -> Unit
                Settled.LATER -> waiting = true
                Settled.CATALOGUE_BUSY -> return Result.retry()
            }
        }
        // Songs left for later, or a download saved some more while this ran (a KEEP enqueue ignores it).
        return if (waiting || !owed.isEmpty()) Result.retry() else Result.success()
    }

    private fun downloadsIdle(): Boolean = downloadSlots.permits.availablePermits == DownloadSlots.COUNT

    /**
     * The track id a debt is for. A path debt (a song saved before its row existed) becomes an id debt once the row
     * is there; a path with no row, or no file, is dropped.
     */
    private suspend fun resolve(entry: String): Long? {
        if (!entry.startsWith(OwedTagLookups.PATH_PREFIX)) return entry.toLongOrNull() ?: run { owed.removeEntry(entry); null }
        val row = trackDao.getByFilePath(entry.removePrefix(OwedTagLookups.PATH_PREFIX))
        owed.removeEntry(entry)
        return row?.id?.also { owed.add(it) }
    }

    private enum class Settled { DONE, LATER, CATALOGUE_BUSY }

    private suspend fun settle(id: Long): Settled {
        val entity = trackDao.getById(id)
        val path = entity?.filePath
        if (entity == null || !entity.isDownloaded || path == null || path.startsWith("content://")) {
            owed.remove(id)
            return Settled.DONE
        }
        val file = File(path)
        if (!file.exists()) {
            owed.remove(id)
            return Settled.DONE
        }
        if (guard.inUse(id)) return Settled.LATER
        val track = entity.toDomain()
        val art = try {
            albumArtCache.resolveArt(track)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        return try {
            val report = metadataEmbedder.embedMetadataReporting(file, track, art, patient = true)
            if (report.lookupBusy) {
                Settled.CATALOGUE_BUSY // resting after a refusal: still owed
            } else {
                owed.remove(id)
                Settled.DONE
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The file could not be tagged (ffmpeg failed): not tried again, or one bad file would hold the pass.
            Log.w(TAG, "owed lookup for track $id failed: ${e.message}")
            owed.remove(id)
            Settled.DONE
        }
    }

    private companion object {
        const val TAG = "TagLookupPass"
    }
}

/** Starts [TagLookupPassWorker]. */
object TagLookupPass {
    const val UNIQUE_WORK_NAME = "tag_lookup_pass"

    /** How long after the first debt the pass first looks, so a sync in progress has time to finish. */
    const val FIRST_DELAY_MINUTES = 1L

    /** Idempotent: one pass is queued at a time ([ExistingWorkPolicy.KEEP]). */
    fun schedule(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<TagLookupPassWorker>()
                .setInitialDelay(FIRST_DELAY_MINUTES, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
                .build(),
        )
    }

    /** At app start, and when the Settings switch goes on: run the pass if anything is owed. */
    suspend fun scheduleIfOwed(context: Context, owed: OwedTagLookups) {
        if (!owed.isEmpty()) schedule(context)
    }
}
