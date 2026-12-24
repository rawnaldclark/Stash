package com.stash.feature.nowplaying.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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

    @Test
    fun `the page fading in counts from the middle of its fade`() {
        show()
        index = 1
        rule.mainClock.advanceTimeBy(500)
        assertEquals(0, inView)
        rule.mainClock.advanceTimeBy(500)
        assertEquals(1, inView)
    }

    @Test
    fun `a page shown at once, and a new album, count at once`() {
        show()
        index = 2
        rule.mainClock.advanceTimeBy(1_500)
        assertEquals(2, inView)

        index = 0
        snap++
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        assertEquals(0, inView)

        index = 3
        album = "Souvlaki"
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        assertEquals(3, inView)
    }
}
