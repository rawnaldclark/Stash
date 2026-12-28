package com.stash.core.ui.components

import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp

/** The answer for this app's package manager; a test's next app has its own. */
@Volatile private var tvAnswer: Pair<PackageManager, Boolean>? = null

/**
 * Whether Stash runs on a TV (Android TV's leanback feature). Asked of the system once: before Android 11 every
 * question is a call to another process, and rows and cards ask as they scroll in.
 */
fun Context.isTv(): Boolean {
    val packages = applicationContext?.packageManager ?: packageManager
    tvAnswer?.let { (asked, answer) -> if (asked === packages) return answer }
    return packages.hasSystemFeature(PackageManager.FEATURE_LEANBACK).also { tvAnswer = packages to it }
}

@Composable
@ReadOnlyComposable
fun isTv(): Boolean = LocalContext.current.isTv()

/**
 * Outline an existing clickable/selectable/focusable target on TV. Install immediately before
 * the target's interactive modifier; no extra focus target is introduced.
 */
fun Modifier.tvFocusRing(shape: Shape = RoundedCornerShape(12.dp), color: Color? = null): Modifier = composed {
    if (!isTv()) return@composed this
    var focused by remember { mutableStateOf(false) }
    onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(3.dp, color ?: MaterialTheme.colorScheme.primary, shape) else Modifier)
}

/** A horizontal value control must not interpret vertical D-pad keys as value changes on TV. */
fun Modifier.tvSliderNavigation(): Modifier = composed {
    if (!isTv()) return@composed this
    val manager = LocalFocusManager.current
    tvFocusRing().onPreviewKeyEvent { event ->
        val direction = when (event.key) {
            Key.DirectionUp -> FocusDirection.Up
            Key.DirectionDown -> FocusDirection.Down
            else -> return@onPreviewKeyEvent false
        }
        if (event.type == KeyEventType.KeyDown) manager.moveFocus(direction)
        true
    }
}
