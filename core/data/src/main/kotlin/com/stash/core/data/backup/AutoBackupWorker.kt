package com.stash.core.data.backup

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.stash.core.common.notification.OpenStashRequest
import com.stash.core.common.notification.openStashPendingIntent
import com.stash.core.data.R
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Saves an automatic backup ([AutoBackups.save]). A folder that is gone is not tried again until the next one is due, since
 * only the listener can mend it; anything else gets [MAX_TRIES] tries. When none of them worked a notification says so: a
 * backup that quietly stopped is found out about on the day it is needed.
 */
@HiltWorker
class AutoBackupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val backups: AutoBackups,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = when (backups.save()) {
        AutoBackups.Outcome.SAVED -> {
            NotificationManagerCompat.from(applicationContext).cancel(NOTIFICATION_ID)
            Result.success()
        }
        AutoBackups.Outcome.OFF -> Result.success()
        AutoBackups.Outcome.FOLDER_GONE -> {
            tell(applicationContext.getString(R.string.auto_backup_folder_gone_text))
            Result.success()
        }
        AutoBackups.Outcome.NOT_SAVED -> if (runAttemptCount + 1 < MAX_TRIES) {
            Result.retry()
        } else {
            // Success, not failure: the job goes on, and the next one is tried when it is due.
            tell(applicationContext.getString(R.string.auto_backup_not_saved_text))
            Result.success()
        }
    }

    // Without the notification permission nothing shows, and Settings still says what is wrong.
    @SuppressLint("MissingPermission")
    private fun tell(text: String) {
        val context = applicationContext
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.auto_backup_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(context.getString(R.string.auto_backup_problem_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openStashPendingIntent(context, OpenStashRequest.AUTO_BACKUP))
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }.onFailure { Log.w(TAG, "couldn't say a backup failed", it) }
    }

    companion object {
        private const val TAG = "AutoBackup"
        internal const val MAX_TRIES = 4
        internal const val CHANNEL_ID = "auto_backup"
        internal const val NOTIFICATION_ID = 9013
    }
}
