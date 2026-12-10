package com.stash.core.ui.components

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.snapshots.Snapshot
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * How long a snackbar with an action (Now Playing's "Undo" after "Find a better match") stays on screen: its time
 * counts from when it shows, so a line it waited behind doesn't cut it short. On virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppSnackbarTimingTest {

    @Test
    fun `on screen at once, it goes after exactly its time`() = runTest {
        var takenDown = false
        val result = showFor<String>(
            shownForMs = 8_000L,
            show = {
                try {
                    awaitCancellation()
                } finally {
                    takenDown = true
                }
            },
            onScreen = {},
        )
        assertThat(result).isNull()
        assertThat(currentTime).isEqualTo(8_000L)
        assertThat(takenDown).isTrue()
    }

    @Test
    fun `a wait for its turn takes none of its time`() = runTest {
        val result = showFor<String>(
            shownForMs = 8_000L,
            show = { awaitCancellation() },
            onScreen = { delay(4_000L) }, // behind a short line
        )
        assertThat(result).isNull()
        assertThat(currentTime).isEqualTo(12_000L)
    }

    @Test
    fun `a tap on the action ends it there`() = runTest {
        val result = showFor(
            shownForMs = 8_000L,
            show = {
                delay(3_000L)
                "Undo"
            },
            onScreen = {},
        )
        assertThat(result).isEqualTo("Undo")
        assertThat(currentTime).isEqualTo(3_000L)
    }

    @Test
    fun `never on screen in time, it goes unshown`() = runTest {
        var takenDown = false
        val result = showFor<String>(
            shownForMs = 8_000L,
            show = {
                try {
                    awaitCancellation()
                } finally {
                    takenDown = true
                }
            },
            onScreen = { awaitCancellation() },
            onScreenWithinMs = 20_000L,
        )
        assertThat(result).isNull()
        assertThat(currentTime).isEqualTo(20_000L)
        assertThat(takenDown).isTrue()
    }

    @Test
    fun `the caller's own cancellation is not swallowed`() = runTest {
        var returned = false
        val job = launch {
            showFor<String>(shownForMs = 8_000L, show = { awaitCancellation() }, onScreen = {})
            returned = true
        }
        advanceTimeBy(2_000L)
        job.cancel()
        runCurrent()
        assertThat(job.isCancelled).isTrue()
        assertThat(returned).isFalse()
    }

    @Test
    fun `an Undo that waits behind another line still gets its eight seconds on screen`() = runTest {
        val host = SnackbarHostState()
        appliesSnapshots()
        // A line showing, and another waiting its turn. The host's composable times each line out; here the test does.
        backgroundScope.launch { host.showSnackbar("Saved to Liked") }
        runCurrent()
        backgroundScope.launch { host.showSnackbar("Back to the original version") }
        runCurrent()
        var undone = false
        AppSnackbar(host, backgroundScope).show("Now the video, from 1:02", "Undo") { undone = true }
        runCurrent()
        // The line showing goes at once; the one that was waiting shows first, for its 4 s.
        assertThat(host.message()).isEqualTo("Back to the original version")
        advanceTimeBy(4_000L)
        host.currentSnackbarData?.dismiss()
        runCurrent()
        assertThat(host.message()).isEqualTo("Now the video, from 1:02")
        // Its eight seconds from here, not from the call (that would end it at 8 s, after 4 s on screen).
        advanceTimeBy(7_900L)
        runCurrent()
        assertThat(host.message()).isEqualTo("Now the video, from 1:02")
        advanceTimeBy(200L)
        runCurrent()
        assertThat(host.currentSnackbarData).isNull()
        assertThat(undone).isFalse()
    }

    @Test
    fun `a tap on Undo runs the action`() = runTest {
        val host = SnackbarHostState()
        appliesSnapshots()
        var undone = false
        AppSnackbar(host, backgroundScope).show("Now the video, from 1:02", "Undo") { undone = true }
        runCurrent()
        advanceTimeBy(5_000L)
        host.currentSnackbarData?.performAction()
        runCurrent()
        assertThat(undone).isTrue()
        assertThat(host.currentSnackbarData).isNull()
    }

    @Test
    fun `a second Undo takes the place of the first, even one still waiting its turn`() = runTest {
        val host = SnackbarHostState()
        appliesSnapshots()
        backgroundScope.launch { host.showSnackbar("Saved to Liked") }
        runCurrent()
        backgroundScope.launch { host.showSnackbar("Back to the original version") }
        runCurrent()
        val snackbar = AppSnackbar(host, backgroundScope)
        var firstUndone = false
        snackbar.show("Now the video, from 1:02", "Undo") { firstUndone = true }
        runCurrent()
        snackbar.show("Now the song, from 1:05", "Undo") {}
        runCurrent()
        // The second dismissed the line that was showing; the first never comes.
        assertThat(host.message()).isEqualTo("Now the song, from 1:05")
        advanceTimeBy(7_900L)
        runCurrent()
        assertThat(host.message()).isEqualTo("Now the song, from 1:05")
        advanceTimeBy(30_000L)
        runCurrent()
        assertThat(host.currentSnackbarData).isNull()
        assertThat(firstUndone).isFalse()
    }

    private fun SnackbarHostState.message(): String? = currentSnackbarData?.visuals?.message

    /** What the app's frame loop does: tells snapshotFlow about state written outside a composition. */
    private fun TestScope.appliesSnapshots() {
        backgroundScope.launch {
            while (true) {
                Snapshot.sendApplyNotifications()
                delay(16L)
            }
        }
    }
}
