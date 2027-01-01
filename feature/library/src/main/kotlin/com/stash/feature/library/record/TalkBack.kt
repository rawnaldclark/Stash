package com.stash.feature.library.record

import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/** Whether the screen is read aloud and explored by touch (TalkBack). Asked at the moment it matters: it can be switched at any time. */
@Composable
internal fun rememberTalkBack(): () -> Boolean {
    val context = LocalContext.current
    return remember(context) { { context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true } }
}
