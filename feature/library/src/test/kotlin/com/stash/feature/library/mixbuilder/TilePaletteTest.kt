package com.stash.feature.library.mixbuilder

import androidx.compose.ui.graphics.Color
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

/** There is no purple in Stash: no feel or decade tile may fall back to a violet, purple or magenta colour. */
class TilePaletteTest {

    /** Hue in degrees of an sRGB colour; null when it is a grey (no hue to speak of). */
    private fun hueOf(c: Color): Float? {
        val mx = max(c.red, max(c.green, c.blue))
        val mn = min(c.red, min(c.green, c.blue))
        val d = mx - mn
        if (d < 0.04f) return null
        val h = when (mx) {
            c.red -> ((c.green - c.blue) / d) % 6f
            c.green -> (c.blue - c.red) / d + 2f
            else -> (c.red - c.green) / d + 4f
        } * 60f
        return (h + 360f) % 360f
    }

    private fun allTints() = TilePalette.FEEL.values + TilePalette.DECADE.values + TilePalette.OTHER

    @Test
    fun `no tint has a hue between 250 and 330 degrees`() {
        allTints().forEach { assertThat(it.hue in TilePalette.BANNED_FROM..TilePalette.BANNED_TO).isFalse() }
    }

    @Test
    fun `no drawn colour of a tint is violet, purple or magenta`() {
        allTints().forEach { tint ->
            listOf(tint.top, tint.bottom).forEach { colour ->
                val hue = hueOf(colour) ?: return@forEach
                assertThat(hue in TilePalette.BANNED_FROM..TilePalette.BANNED_TO).isFalse()
            }
        }
    }

    @Test
    fun `every feel and every decade tile has a tint`() {
        assertThat(TilePalette.FEEL.keys).containsAtLeastElementsIn(listOf("chill", "energetic", "focus", "party", "melancholy", "romantic"))
        assertThat(TilePalette.DECADE.keys).containsExactlyElementsIn(TilePalette.DECADE_STARTS)
    }
}
