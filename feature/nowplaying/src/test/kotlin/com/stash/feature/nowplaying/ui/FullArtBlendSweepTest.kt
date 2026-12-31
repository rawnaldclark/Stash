package com.stash.feature.nowplaying.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The blend's sweep curves (the blend integration, rama «Transiciones de carátulas 2»):
 * the transition-only bump its scrims and washes ride — zero at either end of the sweep,
 * so every wash is exactly ABSENT where the canvas's own resting blend takes over and no
 * seam can open at the hand-off, its whole peak in between — and the arriving side's own
 * smoothstep, which leaves and lands on precisely the endpoints' pictures with no jump in
 * its velocity at either end (v4's continuous interpolation).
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
    fun `the arriving curve is exactly the endpoints' pictures`() {
        // No jump at 0.0 (the resting stack untouched) nor at 1.0 (the arriving page whole):
        // the interpolation's first and last frames ARE the pictures the canvas draws.
        assertEquals(0f, blendArriveAlpha(0f), 0f)
        assertEquals(1f, blendArriveAlpha(1f), 0f)
    }

    @Test
    fun `the arriving curve rises smoothly and monotonically within its bounds`() {
        var previous = 0f
        for (i in 0..100) {
            val alpha = blendArriveAlpha(i / 100f)
            assertTrue("alpha at ${i / 100f}", alpha in 0f..1f)
            assertTrue("monotone at ${i / 100f}", alpha >= previous)
            previous = alpha
        }
    }

    @Test
    fun `the arriving curve is symmetric around its middle`() {
        for (i in 1..99) {
            val p = i / 100f
            assertEquals("mirror at $p", blendArriveAlpha(1f - p), blendArriveAlpha(p), 1e-6f)
        }
    }

    @Test
    fun `the arriving curve eases out of and into its endpoints`() {
        // The smoothstep's own slope is zero at both ends: the dissolve's first and last
        // steps are infinitely gentle, so neither end of the interpolation can read as a cut.
        val eps = 1e-3f
        assertTrue(blendArriveAlpha(eps) < eps)
        assertTrue(blendArriveAlpha(1f - eps) > 1f - eps)
    }
}
