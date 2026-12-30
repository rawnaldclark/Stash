package com.stash.feature.nowplaying.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.stash.core.ui.theme.StashTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The credit Discogs' terms ask for beside its pictures, while the framed cover turns through the album by itself: the
 * Pixel 5 showed the pictures without it on 2026-12-30.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "xxhdpi")
class CyclingArtCreditTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    /** 0 the front, 1 the back (the archive's), 2 and 3 the pages inside (Discogs'). */
    private var index by mutableIntStateOf(0)

    private fun show() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            StashTheme {
                Box(Modifier.padding(40.dp).size(300.dp).testTag("art")) {
                    CyclingArt(
                        pageCount = 3,
                        index = index,
                        onIndexChange = {},
                        running = false,
                        snapKey = 0,
                        load = { true },
                        credit = { n -> "https://www.discogs.com/release/1".takeIf { n >= 2 } },
                    ) { n -> Box(Modifier.fillMaxSize()) { Text("page $n") } }
                }
            }
        }
        advance(100)
    }

    /** As in [PageInViewTest]: the writes are applied here, since Robolectric's paused looper doesn't. */
    private fun advance(ms: Long) {
        repeat((ms / STEP_MS).toInt()) {
            rule.runOnUiThread { Snapshot.sendApplyNotifications() }
            rule.mainClock.advanceTimeBy(STEP_MS)
        }
    }

    private fun credits() = rule.onAllNodesWithText(CREDIT, useUnmergedTree = true).fetchSemanticsNodes().size

    @Test
    fun `the credit comes with the first picture from Discogs, and stays until the last has faded out`() {
        show()
        assertEquals(0, credits())
        index = 1
        advance(2_000)
        assertEquals("the archive's back needs none", 0, credits())

        index = 2
        advance(200)
        assertEquals("up while the picture fades in", 1, credits())
        advance(2_000)
        assertEquals(1, credits())

        index = 3
        advance(700)
        assertEquals("one credit while one page gives way to the next", 1, credits())
        advance(2_000)

        index = 0
        advance(700)
        assertEquals("the picture is still fading out", 1, credits())
        advance(2_000)
        assertEquals(0, credits())
    }

    @Test
    fun `the credit sits below the art, never over a scan`() {
        show()
        index = 2
        advance(2_000)
        val art = rule.onNodeWithTag("art").getUnclippedBoundsInRoot()
        val credit = rule.onNodeWithText(CREDIT, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("credit from ${credit.top} to ${credit.bottom}, the art ends at ${art.bottom}", credit.bottom > art.bottom)
        assertTrue("credit from ${credit.top}, the art ends at ${art.bottom}", credit.top > art.bottom - 6.dp)
    }

    private companion object {
        const val STEP_MS = 50L
        const val CREDIT = "Data provided by Discogs"
    }
}
