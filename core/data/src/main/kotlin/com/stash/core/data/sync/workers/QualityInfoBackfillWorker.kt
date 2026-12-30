package com.stash.core.data.sync.workers

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.stash.core.data.audio.AudioDurationExtractor
import com.stash.core.data.db.dao.TrackDao
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * One-shot batch worker that fills in `bits_per_sample` + `sample_rate_hz`
 * for downloaded lossless tracks where those columns are still NULL.
 *
 * Triggered once per install and sweep version (a SharedPreferences flag
 * in StashApplication.onCreate), after files already in the user's folder
 * were recognised as downloads (those come with no quality), and manually
 * from the Settings → Library Health → "Refresh quality info" row.
 *
 * Processes up to [BATCH_LIMIT] rows per run; if more remain it
 * re-enqueues itself, from the row after the last one it looked at, so the
 * user's library drains over a few background runs rather than one
 * long-blocking job. Going by row, a sweep ends even when some files never
 * give their values, and those don't stand in the way of the rest. The DAO
 * predicate (`bits_per_sample IS NULL OR sample_rate_hz IS NULL`) is
 * idempotent — re-runs after everything is populated cost a single empty
 * SELECT.
 *
 * Skipped silently when the file is missing on disk (legacy storage
 * relocations) or when MediaExtractor + STREAMINFO both fail to
 * produce values (corrupt or unsupported files). Such rows simply stay
 * NULL — the badge falls back to plain "FLAC" rendering, and the Library's
 * FLAC filter lists them under Unknown.
 */
@HiltWorker
open class QualityInfoBackfillWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val trackDao: TrackDao,
    private val audioExtractor: AudioDurationExtractor,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val candidates = trackDao.getMissingQualityInfo(afterId = inputData.getLong(KEY_AFTER_ID, 0L), limit = BATCH_LIMIT)
        if (candidates.isEmpty()) {
            Log.i(TAG, "QualityInfoBackfill: nothing to do")
            return Result.success()
        }
        Log.i(TAG, "QualityInfoBackfill: ${candidates.size} tracks to probe")
        var updated = 0
        for (track in candidates) {
            val filePath = track.filePath ?: continue
            val meta = audioExtractor.extract(filePath) ?: continue
            if (meta.sampleRateHz != null || meta.bitsPerSample != null) {
                runCatching {
                    trackDao.updateQualityInfo(
                        trackId = track.id,
                        sampleRateHz = meta.sampleRateHz,
                        bitsPerSample = meta.bitsPerSample,
                    )
                    updated++
                }.onFailure { e ->
                    Log.w(TAG, "updateQualityInfo failed for trackId=${track.id}", e)
                }
            }
        }
        Log.i(TAG, "QualityInfoBackfill complete: updated $updated/${candidates.size}")
        // A full batch: there are likely more, in the rows after this one's last.
        if (candidates.size >= BATCH_LIMIT) enqueueNext(candidates.last().id)
        return Result.success()
    }

    /** Overridden in tests: WorkManager needs an app. */
    internal open fun enqueueNext(afterId: Long) = enqueue(applicationContext, afterId)

    companion object {
        private const val TAG = "QualityInfoBackfill"
        const val BATCH_LIMIT = 500
        internal const val KEY_AFTER_ID = "after_id"
        private const val WORK_NAME = "quality_info_backfill"

        /**
         * Asks for a sweep of every row after [afterId]. One at a time: a sweep asked for while one
         * is under way runs after it, so a row that came in behind the running one is read too.
         */
        fun enqueue(context: Context, afterId: Long = 0L, constraints: Constraints = Constraints.NONE) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<QualityInfoBackfillWorker>()
                    .setInputData(workDataOf(KEY_AFTER_ID to afterId))
                    .setConstraints(constraints)
                    .build(),
            )
        }
    }
}
