package com.stash.core.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The early cover hand-over's window (the crossfade sync, punto 1): the wall-clock remaining at
 * which the arriving song's cover is offered, so the transition starts inside the outgoing
 * track's last seconds and its midpoint lands on the audio blend's own midpoint — covering the
 * outgoing's end and the incoming's start symmetrically. Pure function — no DataStore needed.
 */
class CaratulasHandoverTimingTest {

    @Test fun `the hand-over opens half an animation before the blend's midpoint`() {
        // 12 s crossfade, 8 s animation: the offer opens with 10 s left; the animation's
        // crossing rides 4 s later, exactly on the blend's 6 s midpoint.
        assertEquals(
            10_000L,
            caratulasHandoverStartRemainingMs(crossfadeOn = true, crossfadeMs = 12_000L, animationMs = 8_000L),
        )
        assertEquals(
            5_000L,
            caratulasHandoverStartRemainingMs(crossfadeOn = true, crossfadeMs = 6_000L, animationMs = 4_000L),
        )
    }

    @Test fun `with the crossfade off nothing opens early`() {
        assertEquals(
            0L,
            caratulasHandoverStartRemainingMs(crossfadeOn = false, crossfadeMs = 12_000L, animationMs = 8_000L),
        )
        assertEquals(
            0L,
            caratulasHandoverStartRemainingMs(crossfadeOn = false, crossfadeMs = 1_000L, animationMs = 2_000L),
        )
    }

    @Test fun `the crossfade is clamped before the window resolves`() {
        // 500 ms clamps up to 1000 first; two thirds is 666; the window opens at 833 ms left.
        assertEquals(
            833L,
            caratulasHandoverStartRemainingMs(crossfadeOn = true, crossfadeMs = 500L, animationMs = 666L),
        )
        // Over 12 s clamps down to 12000 first.
        assertEquals(
            10_000L,
            caratulasHandoverStartRemainingMs(crossfadeOn = true, crossfadeMs = 99_999L, animationMs = 8_000L),
        )
    }

    @Test fun `the window never opens before the blend itself does`() {
        // An animation longer than the blend would still open at the blend's start, never earlier.
        assertEquals(
            12_000L,
            caratulasHandoverStartRemainingMs(crossfadeOn = true, crossfadeMs = 12_000L, animationMs = 20_000L),
        )
    }
}
