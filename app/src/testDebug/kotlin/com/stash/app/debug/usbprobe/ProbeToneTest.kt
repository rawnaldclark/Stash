package com.stash.app.debug.usbprobe

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeToneTest {
    /** All of a tone, one value per frame per channel, read back from the bytes [ProbeTone.next] writes. */
    private fun render(tone: ProbeTone, chunkFrames: Int = 1000): List<LongArray> {
        val buffer = ByteArray(tone.frameBytes * chunkFrames)
        val frames = ArrayList<LongArray>()
        while (true) {
            val got = tone.next(buffer)
            if (got == 0) break
            for (f in 0 until got) {
                frames += LongArray(tone.channels) { c ->
                    val at = (f * tone.channels + c) * tone.bytesPerSample
                    var value = 0L
                    for (b in 0 until tone.bytesPerSample) value = value or ((buffer[at + b].toLong() and 0xff) shl (8 * b))
                    // Sign-extend from the sample's width.
                    val shift = 64 - tone.bits
                    (value shl shift) shr shift
                }
            }
        }
        return frames
    }

    @Test fun `the level is minus 20 dBFS and no louder, whatever the format`() {
        assertEquals("the probe's tone level must never be raised", -20.0, ProbeTone.LEVEL_DBFS, 0.0)
        for (rate in listOf(44_100, 48_000, 96_000, 192_000)) {
            for (bits in listOf(16, 24, 32)) {
                val tone = ProbeTone(rate, bits, 2, rate * 2L)
                val frames = render(tone)
                assertEquals(rate * 2, frames.size)
                val peak = frames.maxOf { abs(it[0]) }
                val peakDb = 20 * log10(peak.toDouble() / tone.fullScale)
                assertTrue("$rate Hz $bits-bit peaks at $peakDb dBFS", abs(peakDb + 20.0) < 0.01)
                // A tenth of full scale and not one step more: 3277 of 32767 at 16 bits.
                assertTrue("$rate Hz $bits-bit peak $peak", peak <= Math.round(tone.fullScale * 0.1))
                // The steady middle is a sine: its RMS is 3 dB under its peak.
                val middle = frames.subList(rate / 2, rate / 2 + rate)
                val rms = sqrt(middle.sumOf { (it[0].toDouble() / tone.fullScale).let { v -> v * v } } / middle.size)
                assertEquals(-23.01, 20 * log10(rms), 0.02)
            }
        }
    }

    @Test fun `a tone gets louder only step by step and never past minus 6 dBFS`() {
        assertEquals("the loudest tone must never be raised", -6.0, ProbeTone.LOUDEST_DBFS, 0.0)
        val levels = generateSequence(ProbeTone.LEVEL_DBFS) { ProbePlan.louder(it) }.toList()
        assertEquals(listOf(-20.0, -13.0, -6.0), levels)
        for (level in levels) {
            val tone = ProbeTone(48_000, 16, 2, 48_000, level)
            val peakDb = 20 * log10(render(tone).maxOf { abs(it[0]) }.toDouble() / tone.fullScale)
            assertEquals(level, peakDb, 0.01)
        }
        assertThrows(IllegalArgumentException::class.java) { ProbeTone(48_000, 16, 2, 48_000, -5.9) }
    }

    @Test fun `it is one kilohertz`() {
        val rate = 48_000
        val frames = render(ProbeTone(rate, 16, 2, rate * 3L))
        // Upward zero crossings in the steady second in the middle: one per cycle.
        val middle = frames.subList(rate, 2 * rate + 1).map { it[0] }
        val crossings = middle.zipWithNext().count { (a, b) -> a < 0 && b >= 0 }
        assertTrue("$crossings cycles in a second", crossings in 999..1001)
    }

    @Test fun `it starts and ends at nothing and fades in between`() {
        val rate = 44_100
        val tone = ProbeTone(rate, 24, 2, rate * 1L)
        val frames = render(tone).map { abs(it[0]) }
        assertEquals(0L, frames.first())
        assertEquals(0L, frames.last())
        val fade = (rate * ProbeTone.FADE_MS / 1000).toInt()
        val steadyPeak = frames.subList(fade, frames.size - fade).max()
        // A millisecond in, the tone is still far below its level; by the end of the fade it has reached it.
        val firstMs = frames.subList(0, rate / 1000).max()
        assertTrue("after 1 ms the peak is $firstMs of $steadyPeak", firstMs < steadyPeak / 50)
        val lastMs = frames.subList(frames.size - rate / 1000, frames.size).max()
        assertTrue("in the last ms the peak is $lastMs of $steadyPeak", lastMs < steadyPeak / 50)
        // Each quarter of the fade-in is louder than the one before.
        val quarter = fade / 4
        val steps = (0 until 4).map { k -> frames.subList(k * quarter, (k + 1) * quarter).max() }
        assertTrue("the fade-in rises: $steps", steps.zipWithNext().all { (a, b) -> b > a })
        val fadeOut = (0 until 4).map { k -> frames.subList(frames.size - (k + 1) * quarter, frames.size - k * quarter).max() }
        assertTrue("the fade-out falls: $fadeOut", fadeOut.zipWithNext().all { (a, b) -> b > a })
    }

    @Test fun `every channel carries the same samples and the bytes are little-endian`() {
        val tone = ProbeTone(48_000, 24, 2, 4_800)
        val frames = render(tone)
        assertTrue(frames.all { it[0] == it[1] })
        assertEquals(6, tone.frameBytes)
        // A known sample: a quarter of a cycle in (frame 12 of 48 a cycle) the sine is at its top, before the fade is over.
        val again = ProbeTone(48_000, 16, 1, 48_000)
        val buffer = ByteArray(2 * 48_000)
        assertEquals(48_000, again.next(buffer))
        val at = 24_012 // the middle of the tone, at the top of a cycle
        val value = (buffer[2 * at].toInt() and 0xff) or (buffer[2 * at + 1].toInt() shl 8)
        assertEquals(3277, value) // round(32767 * 0.1)
        assertEquals(value.toLong(), again.sample(at.toLong()))
    }

    @Test fun `it gives exactly its length, in whatever pieces it is asked for`() {
        val whole = render(ProbeTone(44_100, 16, 2, 10_000), chunkFrames = 10_000)
        val pieces = render(ProbeTone(44_100, 16, 2, 10_000), chunkFrames = 333)
        assertEquals(10_000, whole.size)
        assertEquals(whole.map { it.toList() }, pieces.map { it.toList() })
        val tone = ProbeTone(44_100, 16, 2, 0)
        assertEquals(0, tone.next(ByteArray(400)))
        val short = ProbeTone(44_100, 32, 2, 3)
        assertEquals(3, short.next(ByteArray(8 * 100)))
        assertEquals(0, short.next(ByteArray(8 * 100)))
        assertEquals(3L, short.position)
    }

    @Test fun `a format the probe does not play is refused`() {
        assertThrows(IllegalArgumentException::class.java) { ProbeTone(48_000, 8, 2, 100) }
        assertThrows(IllegalArgumentException::class.java) { ProbeTone(48_000, 20, 2, 100) }
        assertThrows(IllegalArgumentException::class.java) { ProbeTone(1_000, 16, 2, 100) }
        assertThrows(IllegalArgumentException::class.java) { ProbeTone(48_000, 16, 0, 100) }
    }
}
