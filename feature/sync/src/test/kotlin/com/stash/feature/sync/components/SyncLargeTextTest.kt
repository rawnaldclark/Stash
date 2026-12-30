package com.stash.feature.sync.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.sync.SyncViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Sync tab at the largest text size: "Downloads" broke in two, and an account's name and counts were cut. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h851dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SyncLargeTextTest {

    @get:Rule val rule = createComposeRule()

    private fun show(fontScale: Float, width: Dp, content: @Composable () -> Unit) = rule.setContent {
        StashTheme {
            CompositionLocalProvider(LocalDensity provides Density(2f, fontScale)) { Box(Modifier.width(width)) { content() } }
        }
    }

    private fun layoutOf(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    /** Not by `hasVisualOverflow`: a plain text's layout for the tests has all the room there was, and says so of any shorter one. */
    private fun assertWhole(text: String) = with(layoutOf(text)) {
        assertFalse(text, didOverflowHeight)
        for (line in 0 until lineCount) {
            assertTrue("$text is cut at the side", getLineRight(line) <= size.width + 1f)
            assertFalse(text, isLineEllipsized(line))
            // A line ends where a word does.
            val end = getLineEnd(line)
            assertTrue("$text breaks inside a word", end == text.length || text[end - 1] == ' ' || text[end] == ' ')
        }
    }

    private val busy = SyncViewModel.DownloadsSummary(downloading = 2, waiting = 14, failed = 1)
    private val going = "2 downloading · 14 waiting · 1 failed"

    @Test fun `Downloads stays in one piece beside what's going on`() {
        show(fontScale = 2f, width = 361.dp) { SyncDownloadsRow(summary = busy, onClick = {}) }
        assertEquals(1, layoutOf("Downloads").lineCount)
        assertWhole("Downloads")
        assertWhole(going)
        // Under the title, from the same edge.
        val title = rule.onNodeWithText("Downloads", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val under = rule.onNodeWithText(going, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(under.top >= title.bottom)
        assertEquals(title.left, under.left)
    }

    @Test fun `at the usual text size a short line stands at the right of the title, as before`() {
        show(fontScale = 1f, width = 361.dp) { SyncLinkRow(title = "Auto-sync", trailing = "Off", onClick = {}) }
        val title = rule.onNodeWithText("Auto-sync", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val off = rule.onNodeWithText("Off", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(off.top < title.bottom)
        assertEquals(357f, off.right.value, 1f)
    }

    @Test fun `an account's name and counts are whole in half the phone's width`() {
        show(fontScale = 2f, width = 174.dp) {
            AccountCard(name = "YouTube Music", brandColor = Color.Red, arts = emptyList(), subtitle = "0 playlists · 0 mixes", onClick = {})
        }
        assertWhole("YouTube Music")
        assertWhole("0 playlists · 0 mixes")
    }
}
