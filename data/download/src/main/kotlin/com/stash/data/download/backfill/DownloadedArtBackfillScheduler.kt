package com.stash.data.download.backfill

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Auto-enqueues [DownloadedArtBackfillWorker] exactly once per `versionCode`,
 * giving every existing install one quiet sweep that backfills the durable
 * covers the download pipeline started writing (#928).
 *
 * Same shape as [MetadataBackfillScheduler]: called from
 * [com.stash.app.StashApplication.onCreate] on a background coroutine,
 * idempotent via [BackfillVersionTracker] with its own stable key, and
 * crash-resilient (an enqueue the process dies before marking is absorbed by
 * [ExistingWorkPolicy.KEEP] on the next launch).
 *
 * **No network constraint** — deliberately unlike the metadata backfill.
 * The worker's first rung (the art already embedded in each downloaded file)
 * is pure offline work; its second rung (the remote cover) simply resolves
 * to null offline and gets retried on the next version's sweep. Constraining
 * on connectivity would hold the offline half hostage to the online half.
 */
@Singleton
class DownloadedArtBackfillScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val versionTracker: BackfillVersionTracker,
) {
    /**
     * Re-runs the sweep right away: a storage-mode change (or Cleanup
     * clearing the stored copies) wants the rows re-derived under the new
     * rule. REPLACE, not KEEP — the once-per-version gate's work has
     * usually already run and finished, and KEEP would leave that finished
     * run in place. The worker is idempotent and self-draining, so an
     * overlap is only wasted work, never wrong rows.
     */
    fun requestBackfillNow() {
        WorkManager.getInstance(context).enqueueUniqueWork(
            DownloadedArtBackfillWorker.UNIQUE_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<DownloadedArtBackfillWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build(),
        )
    }

    suspend fun scheduleIfNeeded() {
        if (!versionTracker.shouldRunForCurrentVersion(DOWNLOADED_ART_BACKFILL_KEY)) return
        WorkManager.getInstance(context).enqueueUniqueWork(
            DownloadedArtBackfillWorker.UNIQUE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<DownloadedArtBackfillWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build(),
        )
        versionTracker.markEnqueuedForCurrentVersion(DOWNLOADED_ART_BACKFILL_KEY)
    }

    private companion object {
        /**
         * Stable preference-key string for the downloaded-art backfill.
         * Renaming it would re-fire the sweep on every existing install that
         * already ran it (harmless — the worker is idempotent — but noisy);
         * keep it stable the way the metadata backfill's key is kept.
         */
        const val DOWNLOADED_ART_BACKFILL_KEY = "downloaded_art_backfill_enqueued_for_version"
    }
}
