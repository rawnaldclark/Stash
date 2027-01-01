package com.stash.core.media.service

import com.stash.core.media.equalizer.dsp.LookAheadLimiter
import org.junit.Assert.assertEquals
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

    /**
     * The service looks every 250 ms, so the first look inside the window comes up to 250 ms late. Whatever that
     * delay is, every length Settings offers fades, and about as long as it says. One second never faded: the
     * margin at the song's end left under half a second of it, below the shortest fade.
     */
    @Test fun `every length the slider offers fades, about as long as it says`() {
        for (seconds in 1..12) for (late in 0L..250L step 10) {
            val picked = seconds * 1_000L
            val length = firstFade(picked, late)
            assertTrue("$seconds s, looked $late ms late: no fade", length != null)
            assertTrue("$seconds s, looked $late ms late: $length ms", length!! in (picked - 250)..picked)
        }
    }

    /** The length of the fade as the poll finds it: a look every 250 ms, the first in the window [lateMs] after it opens. */
    private fun firstFade(pickedMs: Long, lateMs: Long): Long? {
        var remaining = pickedMs + 5_000 - lateMs
        while (remaining > 0) {
            crossfadeLengthNow(remaining, pickedMs)?.let { return it }
            remaining -= 250
        }
        return null
    }

    @Test fun `the fade leaves the end of the song alone`() {
        for (seconds in 1..12) {
            val remaining = seconds * 1_000L + CROSSFADE_HANDOFF_MARGIN_MS
            assertEquals(null, crossfadeLengthNow(remaining + 1, seconds * 1_000L))
            assertEquals(seconds * 1_000L, crossfadeLengthNow(remaining, seconds * 1_000L))
        }
    }

    /** The next song was ready only at the end: a shorter fade, and a hard cut once too little is left. */
    @Test fun `a fade that starts late is shorter, and skipped when almost nothing is left`() {
        assertEquals(2_500L, crossfadeLengthNow(remainingMs = 3_000, pickedMs = 6_000))
        assertEquals(800L, crossfadeLengthNow(remainingMs = 1_300, pickedMs = 6_000))
        assertEquals(null, crossfadeLengthNow(remainingMs = 1_299, pickedMs = 6_000))
        assertEquals(500L, crossfadeLengthNow(remainingMs = 1_000, pickedMs = 1_000))
        assertEquals(null, crossfadeLengthNow(remainingMs = 999, pickedMs = 1_000))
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
