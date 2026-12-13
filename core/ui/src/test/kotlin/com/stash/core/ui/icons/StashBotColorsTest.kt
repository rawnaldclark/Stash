package com.stash.core.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.PathParser
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The bot's colour mapping on the covers the mockup page shows (stash-bot-face-v2, the "pale, black, loud red,
 * purple" row and the in-band case). Each accent is that cover's accent role; the others are its vibrant, muted
 * and dominant colours.
 */
class StashBotColorsTest {
    private fun hex(v: Long) = Color((0xFF000000L or v).toInt())

    private fun body(accent: Long, vararg others: Long) =
        BotColors.forAccent(hex(accent), others.map { hex(it) }).body.let(BotColorMap::oklch)

    @Test fun `a pale accent is capped at the top of the lightness band`() {
        // Interloper: accent L 0.93 -> 0.82, chroma lifted to the floor, hue kept.
        val c = BotColors.forAccent(hex(0xe3edce), listOf(hex(0xe3edce), hex(0x436053), hex(0x0b1d1d)))
        val o = BotColorMap.oklch(c.body)
        assertThat(o[0]).isWithin(0.012f).of(0.82f)
        assertThat(o[2]).isWithin(4f).of(122f)
        // At the pale end the rim is stronger and the eyes fully neutral and darkest.
        assertThat(c.halo).isGreaterThan(BotColors.forAccent(hex(0xc35523)).halo)
        assertThat(BotColorMap.oklch(c.ink)[0]).isLessThan(0.2f)
    }

    @Test fun `a black accent with a colourless cover is raised to the floor and takes the mint`() {
        val o = body(0x000001, 0x000001, 0x4b4c50, 0x000000)
        assertThat(o[0]).isWithin(0.012f).of(0.72f)
        assertThat(o[2]).isWithin(5f).of(165f)
        assertThat(o[1]).isWithin(0.012f).of(0.075f)
    }

    @Test fun `nothing at all falls back to the mint`() {
        val o = BotColorMap.oklch(BotColors.forAccent(Color(0xFF808080)).body)
        assertThat(o[2]).isWithin(5f).of(165f)
        assertThat(o[1]).isGreaterThan(0.06f)
    }

    @Test fun `a grey accent takes the hue of the covers first real colour`() {
        // RHCP: a white accent, a maroon muted colour (h 25) after a white vibrant one.
        val o = body(0xfffeff, 0xfffeff, 0x573431, 0xdedde1)
        assertThat(o[2]).isWithin(5f).of(25f)
    }

    @Test fun `a loud red keeps its hue and its chroma is capped`() {
        // DAMN.: accent chroma 0.233 -> 0.125 (the cap), lightness near 0.78.
        val o = body(0xe40f11, 0xe40f11, 0x6a3844, 0x6a3844)
        assertThat(o[1]).isWithin(0.012f).of(0.125f)
        assertThat(o[0]).isWithin(0.012f).of(0.781f)
        assertThat(o[2]).isWithin(4f).of(29f)
    }

    @Test fun `a purple accent moves to the nearest pink`() {
        // Seasons: purple at h 310 goes to pink (348).
        val o = body(0x943fc7, 0x321444, 0x966ca0, 0x05090a)
        assertThat(o[2]).isWithin(5f).of(348f)
    }

    @Test fun `a purple nearer the blue moves to blue`() {
        // Kimbie: h 297 goes to the blue side (268), so no purple anywhere in Stash.
        val o = body(0x6e628c, 0x403e45, 0x403e45, 0x6b6c71)
        assertThat(o[2]).isWithin(5f).of(268f)
    }

    @Test fun `an accent already in the band keeps its lightness, chroma and hue`() {
        // In Rainbows: L 0.78, chroma 0.115 (0.154 x 0.75), hue 42.
        val o = body(0xc35523, 0xda6530, 0x535c56, 0xda6530)
        assertThat(o[0]).isWithin(0.012f).of(0.782f)
        assertThat(o[1]).isWithin(0.012f).of(0.115f)
        assertThat(o[2]).isWithin(4f).of(42f)
    }

    @Test fun `every colour stays in the band and the eyes are always dark`() {
        val accents = listOf(0x000001L, 0xfffffe, 0xe40f11, 0x943fc7, 0x317c9c, 0xe3edce, 0xf3ecb9, 0x4d6e5d, 0xbe489e)
        for (a in accents) {
            val c = BotColors.forAccent(hex(a))
            val o = BotColorMap.oklch(c.body)
            assertThat(o[0]).isAtLeast(0.70f)
            assertThat(o[0]).isAtMost(0.84f)
            assertThat(BotColorMap.oklch(c.ink)[0]).isLessThan(0.25f)
            val h = o[2]
            // Not purple: hues 282..334 are never worn (grey bodies at this chroma floor are mint at least).
            assertThat(h < 282f || h >= 334f).isTrue()
        }
    }

    @Test fun `the glyph and the paths parse`() {
        assertThat(StashBot.Glyph.name).isEqualTo("Stash.Bot")
        listOf(
            StashBot.S_HEAD, StashBot.S_BAND, StashBot.S_MOUTH, StashBot.L_HEAD, StashBot.L_BAND, StashBot.L_MOUTH,
            StashBot.L_SMILE, StashBot.NOTE, StashBot.NOTES, StashBot.STAR,
        ).plus(StashBot.S_EYES).plus(StashBot.L_EYES).plus(StashBot.S_HAPPY).plus(StashBot.L_HAPPY)
            .forEach { assertThat(PathParser().parsePathString(it).toNodes()).isNotEmpty() }
    }
}
