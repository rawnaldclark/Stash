package com.stash.core.media.service

import com.stash.core.media.equalizer.dsp.LookAheadLimiter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossfadeFadeTest {
    @Test fun `equal power endpoints`() {
        val (out0, in0) = equalPowerVolumes(0f)
        assertEquals(1f, out0, 0.001f); assertEquals(0f, in0, 0.001f)
        val (out1, in1) = equalPowerVolumes(1f)
        assertEquals(0f, out1, 0.001f); assertEquals(1f, in1, 0.001f)
    }

    @Test fun `equal power is constant power`() {
        for (t in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            val (o, i) = equalPowerVolumes(t)
            assertEquals("power at t=$t", 1f, o * o + i * i, 0.001f)
        }
    }

    @Test fun `arm only when all conditions hold`() {
        val base = ArmInputs(
            enabled = true, repeatOne = false, hasResolvedNext = true,
            remainingMs = 5000, trackDurationMs = 200_000, crossfadeMs = 6000,
        )
        assertTrue(shouldArm(base))
        assertFalse(shouldArm(base.copy(enabled = false)))
        assertFalse(shouldArm(base.copy(repeatOne = true)))
        assertFalse(shouldArm(base.copy(hasResolvedNext = false)))
        assertFalse("remaining > duration", shouldArm(base.copy(remainingMs = 7000)))
        assertFalse("track too short", shouldArm(base.copy(trackDurationMs = 10_000)))
    }

    @Test fun `with the volume boost up, two peaks at the ceiling never add up past full scale - and the balance stays`() {
        for (step in 0..100) {
            val t = step / 100f
            val (o, i) = boostedFadeVolumes(t)
            val (plainOut, plainIn) = equalPowerVolumes(t)
            assertTrue("t=$t", (o + i) * LookAheadLimiter.CEILING <= 1.0001f)
            assertEquals("balance at t=$t", plainOut * i, plainIn * o, 1e-4f)
            assertTrue("at most 2 dB down at t=$t", o * o + i * i > 0.62f)
        }
        // The ends are the songs alone, at full volume.
        assertEquals(1f, boostedFadeVolumes(0f).first, 0.001f)
        assertEquals(1f, boostedFadeVolumes(1f).second, 0.001f)
    }
}
