package com.stash.core.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaratulasMasterRuleTest {

    @Test fun `the master off stops the hand-over even with crossfade on`() {
        assertFalse(caratulasMasterActive(master = false, crossfadeOn = true, keepWithout = false))
        assertFalse(caratulasMasterActive(master = false, crossfadeOn = true, keepWithout = true))
    }

    @Test fun `the master on runs with the crossfade's blend`() {
        assertTrue(caratulasMasterActive(master = true, crossfadeOn = true, keepWithout = false))
        assertTrue(caratulasMasterActive(master = true, crossfadeOn = true, keepWithout = true))
    }

    @Test fun `without crossfade the keep option carries the hand-over`() {
        assertTrue(caratulasMasterActive(master = true, crossfadeOn = false, keepWithout = true))
    }

    @Test fun `master on with neither timing source pauses the hand-over`() {
        assertFalse(caratulasMasterActive(master = true, crossfadeOn = false, keepWithout = false))
    }

    @Test fun `default transition id is fundido`() {
        assertEquals("fundido", CaratulasTransitions.DEFAULT_ID)
    }
}
