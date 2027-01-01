package com.stash.feature.nowplaying.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The blend's sweep and z-index curves (rama «Transiciones de carátulas 2», v5): the
 * transition-only bump its scrims and washes ride — zero at either end of the sweep, so every
 * wash is exactly ABSENT where the canvas's own resting blend takes over and no seam can open
 * at the hand-off — the key the blend's arriving side resolves for, and the keep-alpha of the
 * erase mask that now holds the background ABOVE the art: the exact complement of the art's
 * coverage, so the resting composite is the picture the art-over-blend always drew while no
 * sharp layer can ever paint over the background.
 */
class FullArtBlendSweepTest {

    @Test
    fun `absent at both ends of the sweep`() {
        assertEquals(0f, blendSweepBump(0f), 0f)
        assertEquals(0f, blendSweepBump(1f), 0f)
    }

    @Test
    fun `one whole bump at the middle`() {
        assertEquals(1f, blendSweepBump(0.5f), 1e-6f)
    }

    @Test
    fun `rises into the middle and falls out of it, never leaving its bounds`() {
        assertTrue(blendSweepBump(0.25f) > blendSweepBump(0.1f))
        assertTrue(blendSweepBump(0.75f) > blendSweepBump(0.9f))
        for (i in 0..100) {
            val p = i / 100f
            assertTrue("bump at $p", blendSweepBump(p) in 0f..1f)
        }
    }

    @Test
    fun `the resting mask is the exact complement of the art's coverage`() {
        // The art whole above the melt line: no background there. The art's foot ends whole
        // away at rest (grow 1): the background takes the whole foot's end. The same line the
        // canvas's old foot fade melted on, now held from ABOVE.
        assertEquals(0f, blendKeepAlpha(artAlpha = 1f, grow = 1f, at = 0f), 0f)
        assertEquals(0f, blendKeepAlpha(artAlpha = 1f, grow = 1f, at = ART_FADE_FROM), 0f)
        assertEquals(1f, blendKeepAlpha(artAlpha = 1f, grow = 1f, at = 1f), 0f)
    }

    @Test
    fun `the mask follows the growing art's foot, stop for stop`() {
        // At grow g the art's coverage at the foot's end is (1 - g) — the canvas's old fade —
        // so the blend keeps exactly g there, and nothing above the melt line at any grow.
        assertEquals(0.5f, blendKeepAlpha(artAlpha = 1f, grow = 0.5f, at = 1f), 1e-6f)
        assertEquals(0f, blendKeepAlpha(artAlpha = 1f, grow = 0.5f, at = 0f), 0f)
        assertEquals(0.9f, blendKeepAlpha(artAlpha = 1f, grow = 0.9f, at = 1f), 1e-6f)
    }

    @Test
    fun `the art away hands the whole screen to the background`() {
        // The lyrics' fade (artAlpha 0): the blend covers everything, at every position and
        // every grow — exactly what the art-over-blend drew when the art let go.
        for (i in 0..100) {
            assertEquals("at ${i / 100f}", 1f, blendKeepAlpha(artAlpha = 0f, grow = 1f, at = i / 100f), 0f)
            assertEquals("grow ${i / 100f}", 1f, blendKeepAlpha(artAlpha = 0f, grow = i / 100f, at = 0.8f), 0f)
        }
    }

    @Test
    fun `the mask rises smoothly through the foot and stays within its bounds`() {
        // Monotone up from the melt line to the foot's end — the melt, one direction, no seam.
        var previous = blendKeepAlpha(artAlpha = 1f, grow = 1f, at = ART_FADE_FROM)
        for (i in 0..100) {
            val at = ART_FADE_FROM + (1f - ART_FADE_FROM) * i / 100f
            val keep = blendKeepAlpha(artAlpha = 1f, grow = 1f, at = at)
            assertTrue("keep at $at", keep in 0f..1f)
            assertTrue("monotone at $at", keep >= previous)
            previous = keep
        }
    }

    @Test
    fun `the composite the mask yields is the picture the art-over-blend always drew`() {
        // blend = keep·background + (1 - keep)·art must equal the old art·coverage +
        // (1 - coverage·artAlpha)·background at every point of the foot: the resting look,
        // preserved by algebra, not by approximation.
        for (i in 0..100) {
            val at = ART_FADE_FROM + (1f - ART_FADE_FROM) * i / 100f
            val grow = 1f
            val artAlpha = 1f
            val coverage = 1f - grow * ((at - ART_FADE_FROM) / (1f - ART_FADE_FROM))
            val keep = blendKeepAlpha(artAlpha, grow, at)
            assertEquals("mirror at $at", 1f - artAlpha * coverage, keep, 1e-6f)
        }
    }

    @Test
    fun `the live sweep's arriving song wins over the landing`() {
        assertEquals("b", blendArrivingKey(arriving = "b", settledKey = null, target = "c"))
        assertEquals("b", blendArrivingKey(arriving = "b", settledKey = "c", target = "c"))
    }

    @Test
    fun `the landing holds only the key the sweep settled on`() {
        // The frame or two between the box resting and the canvas taking over: full when it
        // settled on the target, nothing when it retracted home.
        assertEquals("c", blendArrivingKey(arriving = null, settledKey = "c", target = "c"))
        assertNull(blendArrivingKey(arriving = null, settledKey = "a", target = "c"))
        assertNull(blendArrivingKey(arriving = null, settledKey = null, target = "c"))
        assertNull(blendArrivingKey(arriving = null, settledKey = "a", target = null))
    }
}
