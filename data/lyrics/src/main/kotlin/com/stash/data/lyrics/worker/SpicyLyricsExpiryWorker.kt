package com.stash.data.lyrics.worker

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.stash.data.lyrics.LyricsRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/** Daily: Spicy Lyrics rows past the Terms §7 cap are dropped, and fetch again the next time the song plays. */
@HiltWorker
class SpicyLyricsExpiryWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val lyricsRepository: LyricsRepository,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = try {
        val purged = lyricsRepository.purgeSpicy()
        if (purged > 0) Log.i(TAG, "dropped $purged expired Spicy Lyrics row(s)")
        Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Spicy Lyrics expiry failed", e)
        Result.retry()
    }

    companion object {
        private const val TAG = "SpicyLyricsExpiry"
        private const val UNIQUE_NAME = "spicy_lyrics_expiry"

        fun schedulePeriodic(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<SpicyLyricsExpiryWorker>(1, TimeUnit.DAYS).build(),
            )
        }
    }
}