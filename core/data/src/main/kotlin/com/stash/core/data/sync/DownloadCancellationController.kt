package com.stash.core.data.sync

import android.content.Context
import androidx.work.WorkManager
import com.stash.core.data.db.dao.DownloadQueueDao
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Makes cancellation durable before stopping any best-effort runtime work. */
@Singleton
class DownloadCancellationController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloadQueueDao: DownloadQueueDao,
    private val jobs: DownloadJobRegistry,
    private val queueState: DownloadQueueState,
    private val notifications: SyncNotificationManager,
) {
    /**
     * Cancels one download, on purpose: the song stays out of the downloads nobody asks for again
     * (a sync's requeue, a kept playlist's pass, a playlist's Download) until its Retry or a tap
     * ([com.stash.core.data.db.dao.KEPT_OUT_MARK]). Cancelling the last one left also ends a Pause:
     * with nothing queued, "Paused" over an empty queue explained nothing, and the next sync's
     * songs waited for a Resume the user had no reason to tap.
     */
    suspend fun cancel(queueId: Long): Boolean {
        if (downloadQueueDao.markCancelledIfActive(queueId, System.currentTimeMillis(), keptOut = true) == 0) return false
        jobs.cancel(queueId)
        WorkManager.getInstance(context)
            .cancelUniqueWork(SingleTrackDownloadEnqueuer.workName(queueId))
        if (downloadQueueDao.activeIds().isEmpty()) queueEmptied()
        return true
    }

    /**
     * Clear queue: every waiting and running download is cancelled, and the running
     * ones stop (owner, 2026-10-29), and a Pause ends with them (see [cancel]). Returns
     * how many were cancelled.
     *
     * It stops this attempt, nothing more (owner, 2026-11-09): the songs are simply not
     * downloaded, so a playlist shows it isn't fully downloaded ("Download N more") and its
     * Download queues them again. So does the next sync, in Download mode or for a kept
     * playlist, but not a sync already running: that is what the user stopped. A followed
     * mix in Stream-only mode waits for its button or its next update. Before, the songs
     * were kept out like a song cancelled on its own, and a playlist said "Downloaded" with
     * most of it missing.
     *
     * The queue empties at once, whatever its length: one write and one call to WorkManager, not
     * one of each per song. Leaving the screen right after the tap doesn't cut it short
     * (NonCancellable), so nothing it cancelled keeps downloading.
     */
    suspend fun cancelAll(): Int = withContext(NonCancellable) {
        val cancelled = downloadQueueDao.cancelAllActive(System.currentTimeMillis())
        cancelled.forEach(jobs::cancel)
        // Every single-song run, in one call: each works for a row that was just cancelled.
        WorkManager.getInstance(context).cancelAllWorkByTag(SingleTrackDownloadEnqueuer.TAG)
        queueEmptied()
        cancelled.size
    }

    /** Nothing is left to wait for: the Pause ends, and "Downloads slowed down", with the time of its next try, goes. */
    private suspend fun queueEmptied() {
        queueState.setPaused(false)
        notifications.cancelRateLimited()
    }

    /**
     * Rows marked downloading with no job behind them (the app was killed mid-download)
     * go back to waiting, so they don't show as downloading until the next sync. Held
     * against claims, so a download starting now can't be caught between its claim and
     * its registration (DownloadJobRegistry.claimAndRegister).
     */
    suspend fun releaseDeadClaims(): Int = jobs.releaseDeadClaims(downloadQueueDao)
}
