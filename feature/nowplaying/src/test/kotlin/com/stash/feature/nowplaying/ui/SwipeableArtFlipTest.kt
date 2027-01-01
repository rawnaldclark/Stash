package com.stash.feature.nowplaying.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.stash.core.ui.theme.StashTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Turning the cover over by hand while Cycle album art (on by default) turns it by itself: one tap on the album's back,
 * whoever turned it up, brings the front cover back. It used to take two when the cycle had: the first tap turned from the
 * back the cycle showed to the back a tap shows. The faces and what the screen does with them are Now Playing's own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "xxhdpi")
class SwipeableArtFlipTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    /** The cycle's page: 0 the front cover, 1 the back, 2 and up the pages inside. */
    private var page by mutableIntStateOf(0)
    private var album by mutableStateOf("Loveless")
    private var seeks = false

    /** The page the back face was last given. */
    private var backPage by mutableIntStateOf(0)
    private var backUp = false

    private fun show() {
        rule.setContent {
            StashTheme {
                Box(Modifier.size(300.dp).testTag("art")) {
                    SwipeableArt(
                        trackKey = 1L,
                        gesturesEnabled = true,
                        canNext = true,
                        canPrevious = true,
                        canSeek = seeks,
                        positionMs = { 0L },
                        durationMs = 200_000L,
                        onNext = {},
                        onPrevious = {},
                        onSeekTo = {},
                        flipKey = album,
                        back = { m -> Box(m.fillMaxSize()) { Text("back face, page $backPage") } },
                        onShowBackChange = { up ->
                            if (up && !backUp) backPage = 0
                            if (!up && backUp) page = 0
                            backUp = up
                        },
                        pageShown = page > 0,
                        onTurnToFront = {
                            backPage = page - 1
                            page = 0
                        },
                    ) { m -> Box(m.fillMaxSize()) { Text(if (page == 0) "front cover" else "cycled page $page") } }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun tap(xFraction: Float = 0.5f) {
        rule.onNodeWithTag("art").performTouchInput {
            down(androidx.compose.ui.geometry.Offset(width * xFraction, height / 2f))
            up()
        }
        rule.waitForIdle()
    }

    private fun shown(): String =
        listOf("front cover", "cycled page 1", "cycled page 3", "back face, page 0", "back face, page 2")
            .filter { rule.onAllNodesWithText(it, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            .joinToString()

    @Test
    fun `one tap on the back the cycle shows brings the front cover back`() {
        show()
        page = 1
        rule.waitForIdle()
        assertEquals("cycled page 1", shown())

        tap()

        assertEquals("front cover", shown())
        assertEquals(false, backUp)
    }

    @Test
    fun `a page inside turns to the front cover too, and it is that page that turns`() {
        show()
        page = 3
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false

        rule.onNodeWithTag("art").performTouchInput { down(center); up() }
        rule.mainClock.advanceTimeBy(100)
        assertEquals("back face, page 2", shown()) // past the tap, before the edge-on midpoint: the page it was
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals("front cover", shown())
    }

    @Test
    fun `from the front a tap still turns the back up, and the next one turns it down`() {
        show()

        tap()
        assertEquals("back face, page 0", shown())

        tap()
        assertEquals("front cover", shown())
    }

    @Test
    fun `after a cycled page was turned to the front, the next tap turns the back up`() {
        show()
        page = 3
        rule.waitForIdle()
        tap()

        tap()

        assertEquals("back face, page 0", shown())
    }

    @Test
    fun `on a side where a double tap seeks, a lone tap does the same`() {
        seeks = true
        show()
        page = 1
        rule.waitForIdle()

        rule.onNodeWithTag("art").performTouchInput {
            down(androidx.compose.ui.geometry.Offset(width * 0.1f, height / 2f))
            up()
        }
        rule.mainClock.advanceTimeBy(2_000) // the double-tap window, then the turn
        rule.waitForIdle()

        assertEquals("front cover", shown())
    }

    @Test
    fun `another album starts on its own front`() {
        show()
        tap()
        assertEquals("back face, page 0", shown())

        album = "Souvlaki"
        rule.waitForIdle()

        assertEquals("front cover", shown())
    }
}
