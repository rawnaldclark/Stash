package com.stash.feature.nowplaying.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The transition-only bump the blend's scrims and washes ride (the blend integration, rama
 * «Transiciones de carátulas 2»): zero at either end of the sweep — so every wash the
 * integration adds is exactly ABSENT where the canvas's own resting blend takes over, and no
 * seam can open at the hand-off — with its whole peak in between.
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
}
