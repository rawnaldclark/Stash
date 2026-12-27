package com.stash.core.data.madeforyou

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.stash.core.data.sync.SyncNotificationManager
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/** What Stash Bot is making right now, for the places outside its screen (Home). [got] songs of [of] are in. */
data class BotNow(val title: String, val change: Boolean = false, val got: Int = 0, val of: Int = Brief.DEFAULT_COUNT, val covers: List<String> = emptyList())

/**
 * Stash Bot at work, whether or not its screen is open: a playlist asked for is made to the end while the listener does something
 * else. The making itself is done by its page's logic; this is what the rest of the app sees of it, and what keeps the phone from
 * putting the app to sleep half way ([BotRunWorker]).
 */
@Singleton
class BotRun @Inject constructor(@ApplicationContext private val context: Context, private val notifications: SyncNotificationManager) {
    private val _now = MutableStateFlow<BotNow?>(null)

    /** Null while nothing is being made. */
    val now: StateFlow<BotNow?> = _now.asStateFlow()

    fun started(what: BotNow) {
        _now.value = what
        // No WorkManager (a unit test's JVM), no keeping awake: the making goes on all the same while the app is up.
        runCatching { BotRunWorker.start(context) }
    }

    fun moved(what: BotNow) {
        if (_now.value != null) _now.value = what
    }

    fun ended() {
        _now.value = null
    }

    /** It is done and its screen is not in front. */
    fun tellReady(name: String, songs: Int, change: Boolean, playlistId: Long) = notifications.showStashBot(
        title = "“$name” is ready",
        text = (if (songs == 1) "1 song" else "$songs songs") + if (change) ", changed as you asked" else ", made by Stash Bot",
        playlistId = playlistId,
    )

    /** It couldn't be made, and its screen is not in front to say so. [playlistId]: the one a change was asked for. */
    fun tellFailed(why: String, playlistId: Long) = notifications.showStashBot("Stash Bot couldn't finish", why, playlistId)

    /** The listener is looking at it: nothing to tell any more. */
    fun seen() = notifications.cancelStashBot()
}

/**
 * Holds the app awake while Stash Bot is making something, and does nothing itself. An app that is out of sight may be frozen after a
 * minute, and the answer takes about that long; expedited work started while the app is in front may run on. If Android has no such
 * time left to give, it runs as ordinary work, and the making goes on for as long as the app is up, as it did before.
 */
@HiltWorker
class BotRunWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val run: BotRun,
    private val notifications: SyncNotificationManager,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // In a new process (the old one was killed) nothing is being made, so this ends at once.
        run.now.first { it == null }
        return Result.success()
    }

    /** Before Android 12 expedited work runs as a short foreground service, which has to show itself. */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val shown = notifications.buildProgressNotification(title = "Stash Bot", text = "Making your playlist", progress = -1f)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ForegroundInfo(SyncNotificationManager.NOTIFICATION_ID_BOT_MAKING, shown, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(SyncNotificationManager.NOTIFICATION_ID_BOT_MAKING, shown)
        }
    }

    companion object {
        const val WORK_NAME = "stash_bot_making"

        fun start(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<BotRunWorker>().setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build(),
            )
        }
    }
}
