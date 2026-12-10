package com.stash.core.ui.components

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.AccessibilityManager
import androidx.compose.ui.platform.LocalAccessibilityManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The app's own snackbar: the scaffold's host, above the bottom chrome (or above the system bar over an open
 * player). For a screen or a Home section that has no host of its own. A message is shown from the scaffold's
 * scope, so it outlives the screen that sent it (a post taken down, then Back).
 */
@Stable
class AppSnackbar(
    private val host: SnackbarHostState,
    private val scope: CoroutineScope,
    private val accessibility: AccessibilityManager? = null,
) {
    /** The lines showing or waiting their turn (main thread only). */
    private val pending = mutableSetOf<String>()

    /** The snackbar with an action showing, or waiting its turn (main thread only): the next one takes its place. */
    private var actionShown: Job? = null

    /**
     * Queues [message] as a short snackbar. A line already showing or waiting isn't queued again, so three failed
     * votes in a row say it once, not three times one after another.
     */
    fun show(message: String) {
        if (message.isBlank() || !pending.add(message)) return
        scope.launch {
            try {
                host.showSnackbar(message, duration = SnackbarDuration.Short)
            } finally {
                pending.remove(message)
            }
        }
    }

    /**
     * Shows [message] with [actionLabel] ("Undo") at once, in place of whatever shows (and of the last one shown
     * here, even one still waiting its turn), for [ACTION_SHOWN_MS] on screen (longer when the accessibility settings
     * ask for more time to act); [onAction] runs if the action is tapped. For a change the user may want back
     * straight away: the time is this snackbar's own, counted from when it shows ([showFor]), so neither the host's
     * timer nor a line it waited behind cuts it short.
     */
    fun show(message: String, actionLabel: String, onAction: () -> Unit) {
        actionShown?.cancel()
        actionShown = scope.launch {
            host.currentSnackbarData?.dismiss()
            val shownFor = accessibility?.calculateRecommendedTimeoutMillis(
                ACTION_SHOWN_MS,
                containsText = true,
                containsControls = true,
            ) ?: ACTION_SHOWN_MS
            // Its own object, so the host's current snackbar is told apart from any other with the same words.
            val visuals = ActionVisuals(message, actionLabel)
            val result = showFor(
                shownForMs = shownFor,
                show = { host.showSnackbar(visuals) },
                onScreen = { snapshotFlow { host.currentSnackbarData?.visuals }.first { it === visuals } },
                onScreenWithinMs = ACTION_WAIT_MS,
            )
            if (result == SnackbarResult.ActionPerformed) onAction()
        }
    }

    internal companion object {
        /** How long a snackbar with an action stays on screen: time to read it and reach for Undo. */
        const val ACTION_SHOWN_MS = 8_000L

        /** How long one may wait behind other lines before it goes unshown: by then the offer is stale. */
        const val ACTION_WAIT_MS = 20_000L
    }
}

/** A snackbar with an action that stays until [AppSnackbar] takes it down (the host never times it). */
private class ActionVisuals(override val message: String, override val actionLabel: String) : SnackbarVisuals {
    override val withDismissAction: Boolean get() = false
    override val duration: SnackbarDuration get() = SnackbarDuration.Indefinite
}

/**
 * Runs [show] (it returns once what it shows is gone) for [shownForMs], counted from the moment [onScreen] returns
 * (what it shows is on screen), not from this call: a wait behind another snackbar in the host's queue takes none of
 * that time. Gives up, unshown, when it isn't on screen within [onScreenWithinMs]. Returns what [show] returned, or
 * null when the time ran out first (cancelling [show], which takes it down).
 */
internal suspend fun <T : Any> showFor(
    shownForMs: Long,
    show: suspend () -> T,
    onScreen: suspend () -> Unit,
    onScreenWithinMs: Long = Long.MAX_VALUE,
): T? = coroutineScope {
    val shown = async { show() }
    val timer = launch {
        if (withTimeoutOrNull(onScreenWithinMs) { onScreen() } != null) delay(shownForMs)
        shown.cancel()
    }
    try {
        shown.await()
    } catch (e: CancellationException) {
        ensureActive() // the caller's own cancellation goes on up
        null // the time ran out: show was cancelled, which took it down
    } finally {
        timer.cancel()
    }
}

/** An [AppSnackbar] over [host], showing from this composition's scope. */
@Composable
fun rememberAppSnackbar(host: SnackbarHostState): AppSnackbar {
    val scope = rememberCoroutineScope()
    val accessibility = LocalAccessibilityManager.current
    return remember(host, scope, accessibility) { AppSnackbar(host, scope, accessibility) }
}

/** The scaffold's [AppSnackbar]; null outside it (a preview, a test), where callers fall back to their own. */
val LocalAppSnackbar = staticCompositionLocalOf<AppSnackbar?> { null }
