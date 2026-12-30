package com.stash.feature.library.record

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.LifecycleResumeEffect

/**
 * For a page that makes room for the keyboard itself (`imePadding`): while it is in front, the keyboard only says how tall it is. Left
 * to choose, Android also pushes the whole window up when the line typed on stands low, as it does under a playlist. The page then
 * moved twice: its top went behind the status bar, Back with it, and the line hung far above the keyboard.
 *
 * It holds only while the page is in front, since the app's other pages with a line to type on count on that push.
 */
@Composable
internal fun KeyboardMakesRoom() {
    val window = LocalView.current.context.activity()?.window ?: return
    LifecycleResumeEffect(window) {
        val before = window.keyboardAdjust
        @Suppress("DEPRECATION") // of a window that fits the system bars; here the insets are read, and this is what sends them
        window.keyboardAdjust = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        onPauseOrDispose { window.keyboardAdjust = before }
    }
}

/** What the window does when the keyboard comes up. Written straight to its attributes: `setSoftInputMode` skips "unspecified", the usual one, so the pages after this one would not get it back. */
private var Window.keyboardAdjust: Int
    get() = attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
    set(adjust) {
        val now = attributes
        now.softInputMode = (now.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST.inv()) or adjust
        attributes = now
    }

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}
