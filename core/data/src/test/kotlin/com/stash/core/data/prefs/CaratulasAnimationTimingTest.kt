package com.stash.core.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The cover animation's timing, resolved from the crossfade: two thirds of the crossfade's own
 * while it is on, the fixed 2 s default while the keep-transitions-without-crossfade option
 * carries it. Pure function — no DataStore needed.
 */
class CaratulasAnimationTimingTest {

    @Test fun `the animation scales to two thirds of the crossfade while it is on`() {
        assertEquals(2000L, caratulasAnimationMs(crossfadeOn = true, crossfadeMs = 3000L))
        assertEquals(4000L, caratulasAnimationMs(crossfadeOn = true, crossfadeMs = 6000L))
        assertEquals(8000L, caratulasAnimationMs(crossfadeOn = true, crossfadeMs = 12000L))
    }

    @Test fun `the crossfade is clamped before scaling`() {
        // Under 1 s clamps up to 1000 first: two thirds of 1000, not of 500.
        assertEquals(666L, caratulasAnimationMs(crossfadeOn = true, crossfadeMs = 500L))
        // Over 12 s clamps down to 12000 first.
        assertEquals(8000L, caratulasAnimationMs(crossfadeOn = true, crossfadeMs = 99_999L))
    }

    @Test fun `without crossfade the animation runs at the fixed two-second default`() {
        assertEquals(2000L, caratulasAnimationMs(crossfadeOn = false, crossfadeMs = 6000L))
        assertEquals(2000L, caratulasAnimationMs(crossfadeOn = false, crossfadeMs = 12000L))
        assertEquals(2000L, caratulasAnimationMs(crossfadeOn = false, crossfadeMs = 1000L))
    }

    @Test fun `the no-crossfade default is two seconds`() {
        assertEquals(2000L, CaratulasTransitions.NO_CROSSFADE_MS)
    }
}
