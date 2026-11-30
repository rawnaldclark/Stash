package com.stash.feature.settings.account

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import java.util.WeakHashMap

/**
 * Keeps the activity's window out of screenshots, screen recordings and the recent-apps thumbnail
 * (`WindowManager.LayoutParams.FLAG_SECURE`) for as long as this is in the composition: the account flow's screens that
 * show a recovery code or take a password or sign-in. Cleared when it leaves.
 *
 * Counted per window ([SecureWindows]): the flow cross-fades from one screen to the next, so two screens that each hold it
 * are briefly both composed, and the one leaving must not clear it under the one arriving.
 */
@Composable
internal fun SecureWindow() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = view.context.findActivity()?.window
        if (window != null) SecureWindows.hold(window)
        onDispose { if (window != null) SecureWindows.release(window) }
    }
}

/** How many screens hold each window secure. Main thread only (composition and its effects). */
internal object SecureWindows {
    private val holds = WeakHashMap<Window, Int>()

    fun hold(window: Window) {
        val n = (holds[window] ?: 0) + 1
        holds[window] = n
        if (n == 1) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun release(window: Window) {
        val n = (holds[window] ?: return) - 1
        if (n > 0) {
            holds[window] = n
        } else {
            holds.remove(window)
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}
