package com.stash.core.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The cover animation's timing after the total decoupling (rama «Transiciones de carátulas
 * 2»): a FIXED intermediate duration — never a function of the crossfade's own seconds, on or
 * off. Pure constant — no DataStore needed. The two seconds the listener settled on, kept
 * over the earlier round's 1.5 s, inside the agreed intermediate band of 1 to 2 seconds.
 */
class CaratulasAnimationTimingTest {

    @Test fun `the animation runs at the fixed intermediate duration`() {
        assertEquals(2_000L, CaratulasTransitions.TRANSITION_MS)
    }

    @Test fun `the fixed duration sits between one and two seconds`() {
        // Mid-short: quick enough not to get in the way, slow enough not to pass unnoticed.
        assertTrue(CaratulasTransitions.TRANSITION_MS >= 1_000L)
        assertTrue(CaratulasTransitions.TRANSITION_MS <= 2_000L)
    }
}
