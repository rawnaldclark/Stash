package com.stash.data.download.shrink

import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.sync.DownloadSlots
import com.stash.core.data.sync.SyncNotificationManager
import com.stash.core.data.R
import com.stash.data.download.files.LibraryRewriteGate
import com.stash.data.download.files.LibrarySizeHolder
import com.stash.data.download.lossless.LosslessSourcePreferences
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Starts and stops the workers; a class of its own so that tests need no WorkManager. */
@Singleton
open class ShrinkWork @Inject constructor(@ApplicationContext private val context: Context) {
    private val manager get() = WorkManager.getInstance(context)

    open fun start() {
        manager.enqueueUniqueWork(
            RUN,
            // REPLACE: after a pause the cancelled one may still be closing down.
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<ShrinkLibraryWorker>()
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                .build(),
        )
    }

    open fun stop() {
        manager.cancelUniqueWork(RUN)
    }

    open suspend fun isAlive(): Boolean = manager.getWorkInfosForUniqueWorkFlow(RUN).first().any { !it.state.isFinished }

    /** A FLAC has come into the library: it is made smaller once downloads are quiet. */
    open fun startNew() {
        manager.enqueueUniqueWork(
            NEW,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<ShrinkNewSongsWorker>()
                .setInitialDelay(1, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
                .build(),
        )
    }

    private companion object {
        const val RUN = "shrink-library"
        const val NEW = "shrink-new-songs"
    }
}

/** Told of every download that reaches the library, by the step they all end in ([com.stash.data.download.shared.TrackFinalizer]). */
@Singleton
open class ShrinkNewSongs @Inject constructor(
    private val prefs: LosslessSourcePreferences,
    private val work: ShrinkWork,
) {
    open suspend fun onSaved(extension: String) {
        if (extension == "flac" && prefs.smallerDownloads.first() != null) work.startNew()
    }
}

/** Shrinks the library's songs with a notification that says how far it is, whatever screen is open. */
@HiltWorker
class ShrinkLibraryWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val shrinker: LibraryShrinker,
    private val notifications: SyncNotificationManager,
    private val sizes: LibrarySizeHolder,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo = info(0, 0)

    override suspend fun doWork(): Result = try {
        shrinker.work { run -> show(run) }
        Result.success()
    } catch (e: CancellationException) {
        shrinker.onStopped()
        throw e
    } finally {
        sizes.refresh() // the songs are as many as before, so nothing else tells "Storage used"
    }

    private suspend fun show(run: ShrinkRun) {
        // Refused when the app is in the background and was not in front when this started: it works on without.
        runCatching { setForeground(info(run.done, run.songs.size)) }
            .onFailure { if (it is CancellationException) throw it else Log.w("ShrinkLibraryWorker", "no notification: ${it.message}") }
    }

    private fun info(done: Int, total: Int): ForegroundInfo {
        val context = applicationContext
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, REQUEST_OPEN, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        return ForegroundInfo(
            SyncNotificationManager.NOTIFICATION_ID_SHRINK,
            notifications.buildProgressNotification(
                title = context.getString(R.string.shrink_notification_title),
                text = if (total == 0) "" else context.getString(R.string.shrink_notification_text, done, total),
                progress = if (total == 0) -1f else done.toFloat() / total,
                pauseIntent = WorkManager.getInstance(context).createCancelPendingIntent(id),
                contentIntent = open,
            ),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private companion object {
        const val REQUEST_OPEN = 9016
    }
}

/**
 * Makes the FLACs that came in since the listener chose light FLAC or Opus for new downloads
 * ([LosslessSourcePreferences.smallerDownloads]) into that, when no download is going. A song that is playing waits for
 * the next try; one that can't be made smaller stays as it came.
 */
@HiltWorker
class ShrinkNewSongsWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val prefs: LosslessSourcePreferences,
    private val trackDao: TrackDao,
    private val shrinker: SongShrinker,
    private val library: LibraryShrinker,
    private val slots: DownloadSlots,
    private val gate: LibraryRewriteGate,
    private val sizes: LibrarySizeHolder,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val choice = prefs.smallerDownloads.first() ?: return Result.success()
        val level = ShrinkLevel.of(choice.level) ?: return Result.success()
        if (!gate.tryAcquire(OWNER)) return Result.retry()
        try {
            var waiting = false
            val failed = HashSet<Long>()
            while (true) {
                val id = trackDao.getNewToShrink(choice.since).firstOrNull { it !in failed } ?: break
                // Downloads go first, as this takes the processor and the disk, and so does a run somebody is watching.
                if (slots.permits.availablePermits != DownloadSlots.COUNT) return Result.retry()
                if (library.run.value?.phase == ShrinkRun.Phase.RUNNING) return Result.retry()
                if (prefs.smallerDownloads.first() != choice) return Result.retry()
                when (shrinker.shrink(id, level)) {
                    SongShrinker.Outcome.InUse -> { waiting = true; failed += id }
                    SongShrinker.Outcome.NoRoom -> return Result.success()
                    // Its next try would end the same way: it stays as it came.
                    is SongShrinker.Outcome.Failed -> { trackDao.setShrunkTo(id, TrackEntity.SHRUNK_KEEP_FULL); failed += id }
                    else -> failed += id
                }
            }
            return if (waiting) Result.retry() else Result.success()
        } finally {
            gate.release(OWNER)
            sizes.refresh()
        }
    }

    private companion object {
        const val OWNER = "New songs made smaller"
    }
}
