package com.stash.feature.nowplaying.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.stash.core.ui.theme.StashTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The credit under the album's pages turned up by hand. On the Pixel 5 (2026-12-30) it stayed touchable, unseen, once full
 * art was out, and at the largest text size it broke in two and the page dots lay on it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi") // a phone: Robolectric's own screen is 320 dp wide, too narrow for the art
@GraphicsMode(GraphicsMode.Mode.NATIVE) // the credit at its real width
class AlbumPackageCreditTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var fullArtOut by mutableStateOf(false)

    private fun show(art: Dp, pages: Int, fontScale: Float, fromDiscogs: Boolean = true) {
        rule.setContent {
            StashTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    Box(Modifier.padding(40.dp).size(art).testTag("art")) {
                        AlbumPackage(
                            pageCount = pages,
                            credit = { if (fromDiscogs && !fullArtOut) "https://www.discogs.com/release/1" else null },
                        ) { n -> Box(Modifier.fillMaxSize()) { Text("page $n") } }
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun credit() = rule.onNodeWithText(CREDIT, useUnmergedTree = true)

    private fun dots() = rule.onNodeWithTag(PAGE_INDICATOR_TAG, useUnmergedTree = true)

    /** On one line in the gap under the art: not over the picture, and no deeper than at the usual text size. */
    private fun assertCreditInTheGap() {
        val art = rule.onNodeWithTag("art").getUnclippedBoundsInRoot()
        val line = credit().getUnclippedBoundsInRoot()
        assertTrue("credit from ${line.top}, the art ends at ${art.bottom}", line.top > art.bottom - 8.dp)
        assertTrue("credit to ${line.bottom}, the art ends at ${art.bottom}", line.bottom < art.bottom + 16.dp)
        assertTrue("credit from ${line.left} to ${line.right}, the art is ${art.left} to ${art.right}", line.left >= art.left && line.right <= art.right)
    }

    @Test
    fun `at the usual text size the dots and the credit sit side by side`() {
        show(art = 320.dp, pages = 8, fontScale = 1f)
        credit().assertIsDisplayed()
        dots().assertIsDisplayed()
        assertCreditInTheGap()
        assertTrue(dots().getUnclippedBoundsInRoot().right < credit().getUnclippedBoundsInRoot().left)
    }

    @Test
    fun `at the largest text size the credit stays on one line, and dots with no room beside it give way`() {
        show(art = 220.dp, pages = 9, fontScale = 2f)
        credit().assertIsDisplayed()
        assertCreditInTheGap()
        dots().assertIsNotDisplayed()
    }

    @Test
    fun `without a credit the dots are always there`() {
        show(art = 220.dp, pages = 9, fontScale = 2f, fromDiscogs = false)
        dots().assertIsDisplayed()
    }

    @Test
    fun `once full art draws the art, nothing of the credit is left to touch, and it comes back after`() {
        show(art = 320.dp, pages = 3, fontScale = 1f)
        assertEquals(1, credits())
        fullArtOut = true
        rule.waitForIdle()
        assertEquals(0, credits())
        fullArtOut = false
        rule.waitForIdle()
        assertEquals(1, credits())
    }

    private fun credits() = rule.onAllNodesWithText(CREDIT, useUnmergedTree = true).fetchSemanticsNodes().size

    private companion object {
        const val CREDIT = "Data provided by Discogs"
    }
}
