package com.stash.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** What a service's own number says of a song's loudness, and which numbers say nothing. */
class StatedLevelTest {

    @Test fun `YouTube counts from -14 LUFS, over it or under it, and gives no peak`() {
        val loud = StatedLevel.ofYouTube(5.3f)!!
        assertEquals(-8.7f, loud.lufs, 0.001f)
        assertNull(loud.peakDbfs)
        assertEquals(-16.04f, StatedLevel.ofYouTube(-2.04f)!!.lufs, 0.001f)
        assertEquals("0 is a loudness too", -14f, StatedLevel.ofYouTube(0f)!!.lufs, 0f)
        assertNull(StatedLevel.ofYouTube(null))
    }

    @Test fun `ReplayGain counts from -18 LUFS, and its peak is a share of full scale`() {
        val song = StatedLevel.ofReplayGain(gainDb = -9.74f, peak = 0.5f)!!
        assertEquals(-8.26f, song.lufs, 0.001f)
        assertEquals(-6.02f, song.peakDbfs!!, 0.01f)
        assertEquals(0f, StatedLevel.ofReplayGain(-3f, 1f)!!.peakDbfs!!, 0f)
    }

    @Test fun `a gain with no peak is still a loudness`() {
        for (peak in listOf(null, 0f, Float.NaN, -1f)) {
            val song = StatedLevel.ofReplayGain(-6f, peak)!!
            assertEquals(-12f, song.lufs, 0f)
            assertNull("peak $peak", song.peakDbfs)
        }
    }

    @Test fun `a catalog that never measured the song says nothing`() {
        assertNull(StatedLevel.ofReplayGain(null, 0.9f))
        assertNull(StatedLevel.ofReplayGain(0f, 0f))
        assertNull(StatedLevel.ofReplayGain(0f, null))
        assertNotNull("a song that needs no gain has a peak", StatedLevel.ofReplayGain(0f, 0.8f))
    }

    @Test fun `a number no recording can have is not believed`() {
        assertNull(StatedLevel.ofYouTube(40f))
        assertNull(StatedLevel.ofYouTube(-80f))
        assertNull(StatedLevel.ofYouTube(Float.NaN))
        assertNull(StatedLevel.ofReplayGain(-51f, 1f))
        assertNull(StatedLevel.of(null, -1f))
    }

    @Test fun `a peak no recording can have is left out, and the loudness stays`() {
        for (peak in listOf(40f, 0.0001f, Float.POSITIVE_INFINITY)) {
            val song = StatedLevel.ofReplayGain(-9f, peak)!!
            assertEquals(-9f, song.lufs, 0f)
            assertNull("peak $peak", song.peakDbfs)
        }
        assertEquals("a lossy copy can go over full scale", 1f, StatedLevel.ofReplayGain(-9f, 1.122f)!!.peakDbfs!!, 0.01f)
    }

    @Test fun `Tidal's own numbers, as its answers have them`() {
        // Tidal gives ReplayGain's numbers: read from -14 LUFS, the second would be as loud as -3.9, which no song is.
        assertEquals(-10.21f, StatedLevel.ofReplayGain(-7.79f, 0.94406f)!!.lufs, 0.001f)
        val loud = StatedLevel.ofReplayGain(-10.1f, 0.901468f)!!
        assertEquals(-7.9f, loud.lufs, 0.001f)
        assertEquals(-0.9f, loud.peakDbfs!!, 0.01f)
    }
}
