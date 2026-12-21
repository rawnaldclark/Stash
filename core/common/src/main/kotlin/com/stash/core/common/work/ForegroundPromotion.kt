package com.stash.core.common.work

import android.app.ActivityManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException

/**
 * Whether a WorkManager job may put itself in the foreground now, and the job's one way of doing it (#1109).
 *
 * A job's first `setForeground` makes WorkManager call `startForegroundService()` for its
 * `SystemForegroundService`. Off screen, Android can let that call through (most likely because the
 * playback service keeps the process in the foreground-service state while Stash casts) and then
 * refuse the service's own `startForeground()`, or the notify intent that carries it. WorkManager
 * swallows that refusal (2.9+), so the service never calls `startForeground()`, and Android kills
 * the whole app ~10 s later with `ForegroundServiceDidNotStartInTimeException`. That
 * crash can't be caught around `setForeground`: it arrives later, on the main thread, and it took the
 * cast session down with it ("playback stops after about 5 minutes").
 *
 * So on Android 12+ a job that is not yet in the foreground asks to be only while the app is on screen,
 * where Android always allows it. Off screen it carries on as an ordinary job, which every caller already
 * does when the promotion is refused. Android 11 and older have no such limit, so nothing changes there.
 * Once promoted, later calls only update the notification (WorkManager sends no second
 * `startForegroundService()` for the same job), so they always go through.
 *
 * One instance per job run: it remembers whether this run got into the foreground, and a promotion
 * Android refused is not asked for again in the same run.
 *
 * @param mayPromote Whether a job may go into the foreground now; [mayPromoteNow] in the app, a fake in tests.
 */
class ForegroundPromotion(private val mayPromote: () -> Boolean = ::mayPromoteNow) {

    /** True once this run is in the foreground. */
    @Volatile
    var promoted: Boolean = false
        private set

    /** A promotion was refused in this run: the job stays a plain one. */
    @Volatile
    private var refused = false

    /**
     * Puts the job in the foreground, or updates its notification when it already is, by running [promote]:
     * the job builds its `ForegroundInfo` and calls its own `setForeground` there. Building it inside
     * counts too, so a notification that can't be built (WorkManager not ready) is a refusal, not a crash.
     * Never throws but for cancellation: a refusal is logged and the job carries on in the background.
     *
     * @return whether the job is in the foreground now.
     */
    suspend fun show(promote: suspend () -> Unit): Boolean {
        if (!promoted && (refused || !mayPromote())) return false
        return try {
            promote()
            promoted = true
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!promoted) refused = true
            Log.w(TAG, "the job carries on without its notification: ${e.javaClass.simpleName}")
            promoted
        }
    }

    private companion object {
        const val TAG = "ForegroundPromotion"
    }
}

/** Android 11 and older start a foreground service from anywhere; Android 12+ only from the screen (see [isAppOnScreen]). */
fun mayPromoteNow(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || isAppOnScreen()

/**
 * Whether Stash is on screen: its process is at the top (an activity the person sees, screen on).
 * A process that only runs a foreground service (music playing or casting with the screen off) is not.
 * A failed read says yes, which keeps the old behaviour (try, and carry on if refused).
 */
fun isAppOnScreen(): Boolean = try {
    val state = ActivityManager.RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(state)
    importanceIsOnScreen(state.importance)
} catch (e: Exception) {
    true
}

/** [ActivityManager.RunningAppProcessInfo.importance] values that mean on screen (lower is more important). */
internal fun importanceIsOnScreen(importance: Int): Boolean =
    importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
