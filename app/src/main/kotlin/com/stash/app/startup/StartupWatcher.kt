package com.stash.app.startup

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.core.view.OneShotPreDrawListener
import com.stash.core.common.startup.StartupSettled

/**
 * Marks [StartupSettled] for this process at the first of:
 * - [AFTER_FULLY_DRAWN_MS] after the first screen reports itself fully drawn (Home, once its content is in);
 * - [AFTER_FIRST_FRAME_MS] after the first screen's first frame, for a first screen that doesn't report;
 * - [NO_SCREEN_MS] after the app started, for a start that shows no screen (a job, a widget, a media button).
 *
 * Only the process's first screen is watched: later activities and later foregrounds don't wait for anything.
 */
internal object StartupWatcher {

    const val AFTER_FULLY_DRAWN_MS = 500L
    const val AFTER_FIRST_FRAME_MS = 3_000L
    const val NO_SCREEN_MS = 5_000L

    fun watch(app: Application) {
        val main = Handler(Looper.getMainLooper())
        // Each path posts the same mark; the first to run wins and the others do nothing.
        val settle = Runnable { StartupSettled.markSettled() }
        main.postDelayed(settle, NO_SCREEN_MS)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            // Resumed, not created: a trampoline that finishes in onCreate (ResumePlaybackActivity) is never the first screen.
            override fun onActivityResumed(activity: Activity) {
                app.unregisterActivityLifecycleCallbacks(this)
                if (StartupSettled.isSettled) return
                (activity as? ComponentActivity)?.fullyDrawnReporter?.addOnReportDrawnListener {
                    main.postDelayed(settle, AFTER_FULLY_DRAWN_MS)
                }
                OneShotPreDrawListener.add(activity.window.decorView) { main.postDelayed(settle, AFTER_FIRST_FRAME_MS) }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}
