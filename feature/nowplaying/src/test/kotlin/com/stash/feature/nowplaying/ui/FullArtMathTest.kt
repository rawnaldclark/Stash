package com.stash.feature.nowplaying.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FullArtMathTest {

    @Test fun `the song is shared evenly between the pages`() {
        // Paranoid Android, 6:23, over OK Computer OKNOTOK's ten pages: 38.3 s each, once round.
        val s = fullArtSchedule(383_000L, 10)
        assertEquals((0 until 10).toList(), s.pages)
        assertEquals(38_300L, s.holdMs)
        assertEquals(0, s.segmentAt(0L))
        assertEquals(1, s.segmentAt(38_300L))
        assertEquals(9, s.segmentAt(382_999L))
        // A position past the end stays on the last page.
        assertEquals(9, s.segmentAt(400_000L))
    }

    @Test fun `a long song goes round the pages again`() {
        // Eight minutes over two pages: no page held past 40 s, so six rounds of twelve stretches.
        val s = fullArtSchedule(480_000L, 2)
        assertEquals(12, s.pages.size)
        assertEquals(listOf(0, 1, 0, 1), s.pages.take(4))
        assertTrue(s.holdMs <= FULL_ART_MAX_HOLD_MS)
    }

    @Test fun `a short song shows the first pages it has time for`() {
        val s = fullArtSchedule(45_000L, 10)
        assertEquals(listOf(0, 1, 2, 3), s.pages)
        assertTrue(s.holdMs >= FULL_ART_MIN_HOLD_MS)
        assertEquals(listOf(0), fullArtSchedule(6_000L, 10).pages)
    }

    @Test fun `an unknown length goes round the pages for as long as it plays`() {
        val s = fullArtSchedule(0L, 3)
        assertTrue(s.endless)
        assertEquals(FULL_ART_UNKNOWN_HOLD_MS, s.holdMs)
        assertEquals(7, s.segmentAt(7 * FULL_ART_UNKNOWN_HOLD_MS))
        assertEquals(1, s.pageAt(7))
    }

    @Test fun `#387 - with Cycle album art off the page shown stays the whole song`() {
        val s = fullArtSchedule(383_000L, 10, cycle = false)
        assertEquals(listOf(0), s.pages)
        assertEquals(0, s.segmentAt(0L))
        assertEquals(0, s.segmentAt(200_000L))
        assertEquals(0, s.segmentAt(400_000L))
        // An unknown length doesn't turn either
        val unknown = fullArtSchedule(0L, 10, cycle = false)
        assertEquals(false, unknown.endless)
        assertEquals(0, unknown.segmentAt(60 * FULL_ART_UNKNOWN_HOLD_MS))
    }

    @Test fun `a square page pans across its crop then rests`() {
        // 390 x 520 art: a square page is 520 wide, 130 hidden; at 16 px/s that's about 8 s.
        val start = panCrop(1200f, 1200f, 390f, 520f, elapsedS = 0f, direction = 1, holdS = 38f, speedPxPerS = 16f)
        assertEquals(0f, start.left, 0.01f)
        assertEquals(520f, start.width, 0.01f)
        val end = panCrop(1200f, 1200f, 390f, 520f, elapsedS = 9f, direction = 1, holdS = 38f, speedPxPerS = 16f)
        assertEquals(390f, end.right, 0.01f)
        val resting = panCrop(1200f, 1200f, 390f, 520f, elapsedS = 30f, direction = 1, holdS = 38f, speedPxPerS = 16f)
        assertEquals(end.left, resting.left, 0.01f)
        // The other way: from the right edge back to the left.
        val back = panCrop(1200f, 1200f, 390f, 520f, elapsedS = 0f, direction = -1, holdS = 38f, speedPxPerS = 16f)
        assertEquals(390f, back.right, 0.01f)
    }

    @Test fun `a spread too wide to cross in its time is crossed through its middle`() {
        // 2:1 at 520 high is 1040 wide: 650 hidden, but 38 s at 16 px/s crosses only 608.
        val start = panCrop(1200f, 600f, 390f, 520f, elapsedS = 0f, direction = 1, holdS = 38f, speedPxPerS = 16f)
        assertEquals(-21f, start.left, 0.01f)
        val end = panCrop(1200f, 600f, 390f, 520f, elapsedS = 38f, direction = 1, holdS = 38f, speedPxPerS = 16f)
        assertEquals(-629f, end.left, 0.01f)
    }

    @Test fun `the pan never uncovers the art's sides`() {
        for (step in 0..40) {
            for (direction in listOf(1, -1)) {
                val r = panCrop(1169f, 1200f, 390f, 520f, step / 2f, direction, holdS = 20f, speedPxPerS = 16f)
                assertTrue(r.left <= 0.01f)
                assertTrue(r.right >= 389.99f)
                assertEquals(0f, r.top, 0.01f)
            }
        }
    }

    @Test fun `zoom 1 fits the whole cover across the screen`() {
        // 412 x 915 screen: the box is a square the screen's width, so a square cover isn't cropped.
        val (box, extra) = fullArtBox(412f, 915f, zoom = 1f)
        assertEquals(412f, box.height, 0.01f)
        assertEquals(1f, extra, 0.0001f)
        val r = panCrop(1200f, 1200f, box.width, box.height, elapsedS = 5f, direction = 1, holdS = 38f, speedPxPerS = 16f, zoom = extra)
        assertEquals(0f, r.left, 0.01f)
        assertEquals(412f, r.width, 0.01f)
    }

    @Test fun `zoom past the art's tallest scales the page up inside it`() {
        // 2.0x on 412 x 915: the box stops at 62% of the height (567.3); the rest scales the page.
        val (box, extra) = fullArtBox(412f, 915f, zoom = 2f)
        assertEquals(915f * FULL_ART_MAX_HEIGHT, box.height, 0.01f)
        assertEquals(824f / (915f * FULL_ART_MAX_HEIGHT), extra, 0.0001f)
        val r = panCrop(1200f, 1200f, box.width, box.height, elapsedS = 0f, direction = 1, holdS = 38f, speedPxPerS = 16f, zoom = extra)
        assertEquals(824f, r.width, 0.5f)
        // Centred on the side it doesn't pan along.
        assertEquals((box.height - r.height) / 2f, r.top, 0.01f)
    }

    @Test fun `with no pan the page sits centred`() {
        val r = panCrop(1200f, 1200f, 390f, 520f, elapsedS = 5f, direction = 1, holdS = 38f, speedPxPerS = 0f)
        assertEquals(-65f, r.left, 0.01f)
    }

    // ── The shade under the top row ──────────────────────────────────────────

    /** A grey level's luminance (WCAG), from its sRGB value 0..1. */
    private fun luminance(v: Float): Double =
        if (v <= 0.04045f) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)

    private fun luminance(r: Float, g: Float, b: Float): Double = 0.2126 * luminance(r) + 0.7152 * luminance(g) + 0.0722 * luminance(b)

    /** WCAG contrast of an ink (sRGB, drawn at [inkAlpha]) on a white page under black at [shade]. */
    private fun contrastOnWhite(shade: Float, r: Float, g: Float, b: Float, inkAlpha: Float = 1f): Double {
        val ground = 1f - shade
        fun over(c: Float) = c * inkAlpha + ground * (1f - inkAlpha)
        val ink = luminance(over(r), over(g), over(b))
        return (ink + 0.05) / (luminance(ground) + 0.05)
    }

    @Test fun `the shade under the player's own top row is as it was`() {
        // 38 % at the top of the screen, gone 170 dp down, whatever the status bar and the text size.
        val s = topShade(statusBarDp = 24f, text = false)
        assertEquals(170f, s.heightDp, 0f)
        assertEquals(listOf(0f to 0.38f, 1f to 0f), s.stops)
        assertEquals(0.38f, s.alphaAt(0f), 0.0001f)
        assertEquals(0.19f, s.alphaAt(85f), 0.0001f)
        assertEquals(0f, s.alphaAt(170f), 0.0001f)
        assertEquals(s.stops, topShade(statusBarDp = 48f, text = false, fontScale = 2f).stops)
    }

    @Test fun `under a row of small type the shade holds through the status bar and the row`() {
        for (statusBar in listOf(0f, 24f, 36f, 52f)) {
            val s = topShade(statusBar, text = true)
            val foot = statusBar + TOP_ROW_DP
            assertEquals(foot + TOP_SHADE_FALL_DP, s.heightDp, 0.001f)
            assertEquals(TOP_SHADE_TEXT, s.alphaAt(0f), 0.0001f)
            assertEquals(TOP_SHADE_TEXT, s.alphaAt(statusBar + 8f), 0.0001f) // the station's name
            assertEquals(TOP_SHADE_TEXT, s.alphaAt(foot), 0.0001f) // under the LIVE line
            assertEquals(0f, s.alphaAt(s.heightDp), 0.0001f)
        }
    }

    @Test fun `the type's shade only ever falls, and ends without an edge`() {
        val s = topShade(24f, text = true)
        // The stops run top to bottom, darkest first.
        assertEquals(0f, s.stops.first().first, 0f)
        assertEquals(1f, s.stops.last().first, 0.0001f)
        s.stops.zipWithNext { a, b ->
            assertTrue(b.first >= a.first)
            assertTrue(b.second <= a.second)
        }
        // Eased at both ends of the fall: the first and last steps are the smallest.
        val fall = s.stops.drop(1).map { it.second }
        val steps = fall.zipWithNext { a, b -> a - b }
        assertTrue(steps.first() < steps[steps.size / 2])
        assertTrue(steps.last() < steps[steps.size / 2])
        // Half way down the fall it is half as dark.
        assertEquals(TOP_SHADE_TEXT / 2f, s.alphaAt(24f + TOP_ROW_DP + TOP_SHADE_FALL_DP / 2f), 0.001f)
    }

    @Test fun `large text makes the row taller and the shade holds through it`() {
        // At font scale 1 and 1.2 the buttons' 48 dp set the row; at 2 the two lines are 80 dp tall.
        assertEquals(topShade(24f, text = true).heightDp, topShade(24f, text = true, fontScale = 1.2f).heightDp, 0.001f)
        val s = topShade(24f, text = true, fontScale = 2f)
        assertEquals(TOP_SHADE_TEXT, s.alphaAt(24f + 8f + 80f), 0.0001f)
        assertEquals(24f + 88f + TOP_SHADE_FALL_DP, s.heightDp, 0.001f)
    }

    @Test fun `a session's top row reads on a white page, where the icons' shade leaves it unreadable`() {
        // White (the station's name, the chevron, the menu), white at two thirds (the listener count) and LIVE's
        // pink (0xF4A3A3): each at 4.5:1 or better on a pure white page under the type's shade.
        assertTrue(contrastOnWhite(TOP_SHADE_TEXT, 1f, 1f, 1f) >= 4.5)
        assertTrue(contrastOnWhite(TOP_SHADE_TEXT, 1f, 1f, 1f, inkAlpha = 0.66f) >= 4.5)
        assertTrue(contrastOnWhite(TOP_SHADE_TEXT, 0xF4 / 255f, 0xA3 / 255f, 0xA3 / 255f) >= 4.5)
        // The finding: at the LIVE line (64 dp down on a 24 dp status bar) the icons' shade gives white type 2:1.
        val icons = topShade(24f, text = false).alphaAt(64f)
        assertTrue(contrastOnWhite(icons, 1f, 1f, 1f) < 2.0)
        assertTrue(contrastOnWhite(icons, 1f, 1f, 1f, inkAlpha = 0.66f) < 1.6)
    }
}
