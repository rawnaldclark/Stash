package com.stash.feature.nowplaying.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which page a tap on the cycling art acts on: the one the listener still sees while the next fades in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PageInViewTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var index by mutableIntStateOf(0)
    private var album by mutableStateOf("Loveless")
    private var snap by mutableIntStateOf(0)
    private var inView = -1

    private fun show() {
        rule.mainClock.autoAdvance = false
        rule.setContent { inView = rememberPageInView(index, album, snap).value }
        rule.mainClock.advanceTimeByFrame()
    }

    /**
     * Moves the clock on by [ms]. On Robolectric's paused looper Compose's own apply loop (a main-looper task) doesn't
     * run as the test clock moves, so the writes are applied here: the test's own, and what the effect wrote.
     */
    private fun advance(ms: Long) {
        repeat((ms / STEP_MS).toInt()) {
            rule.runOnUiThread { Snapshot.sendApplyNotifications() }
            rule.mainClock.advanceTimeBy(STEP_MS)
        }
    }

    @Test
    fun `the page fading in counts from the middle of its fade`() {
        show()
        index = 1
        advance(500)
        assertEquals(0, inView)
        advance(500)
        assertEquals(1, inView)
    }

    @Test
    fun `a page shown at once, and a new album, count at once`() {
        show()
        index = 2
        advance(1_500)
        assertEquals(2, inView)

        index = 0
        snap++
        advance(2 * STEP_MS)
        assertEquals(0, inView)

        index = 3
        album = "Souvlaki"
        advance(2 * STEP_MS)
        assertEquals(3, inView)
    }

    private companion object {
        const val STEP_MS = 50L
    }
}
