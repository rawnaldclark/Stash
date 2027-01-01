package com.stash.feature.nowplaying

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The card was 60dp at every text size, so the largest one cut the artist's name under the title. */
class MiniPlayerHeightTest {

    @Test fun `up to somewhat larger text the card is as it was`() {
        for (scale in listOf(0.85f, 1f, 1.15f)) assertEquals(60.dp, miniPlayerHeight(Density(2.75f, scale)))
    }

    @Test fun `with large text both lines fit between the 8dp above and below`() {
        for (scale in listOf(1.5f, 2f)) {
            val density = Density(2.75f, scale)
            val letters = with(density) { 14.sp.toDp() * (18f / 14f) + 12.sp.toDp() * (16f / 12f) }
            val height = miniPlayerHeight(density)
            assertTrue("$scale", height > 60.dp)
            assertTrue("$scale", height - 16.dp >= letters - 0.01.dp)
        }
    }
}
