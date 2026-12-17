package com.stash.core.media.equalizer.dsp

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.plansOf
import com.stash.core.media.tuning.SongShift
import com.stash.core.model.TuningMath
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin

/**
 * Room for what a pitch shift does to a loud master's peaks ([FloatDspChain.headroomWhileTuned]): a fixed step
 * down while the audio coming out of the stage is shifted, then [LookAheadLimiter]; nothing at all while it isn't.
 * As rules, with a stage that only delays, so what the rest of the chain does can be read off the samples.
 */
class FloatDspChainHeadroomTest {

    private companion object {
        const val RATE = 48_000
        const val STAGE_DELAY = 64
        val ROOM = 10f.pow(-TUNED_HEADROOM_DB / 20f)

        /** [GainRamp.RAMP_MS] in frames: how long the room takes to come in or go. */
        const val RAMP = RATE * GainRamp.RAMP_MS / 1000

        /** A song's own tuning that makes the 432 reference a ratio of exactly 1: a song recorded at 432. */
        val AT_432: Float = TuningMath.cents(432f).toFloat()
    }

    private class DelayStage(private val channels: Int) : PitchStage {
        override val latencyFrames = STAGE_DELAY
        private val line = FloatArray(STAGE_DELAY * channels)
        private var at = 0
        override fun setFactor(factor: Float) = Unit
        override fun process(samples: FloatArray, frames: Int) {
            for (i in 0 until frames * channels) {
                val delayed = line[at]
                line[at] = samples[i]
                samples[i] = delayed
                at = (at + 1) % line.size
            }
        }
        override fun reset() {
            line.fill(0f)
            at = 0
        }
        override fun release() = Unit
    }

    private var hz = 432f
    private var eq = EqState()
    private var loudness = LoudnessState(enabled = false)

    /** The play the next frame belongs to, and its song's own tuning. */
    private var serial = 0
    private var cents = 0f
    private val song = object : SongShift {
        override fun serial() = serial
        override fun cents() = cents
        override fun measure() = false
    }

    private fun chain(headroom: Boolean = true, tuned: Boolean = true, channels: Int = 1) =
        FloatDspChain(plansOf { eq }, { loudness }, { hz }, PitchStageFactory { _, ch -> DelayStage(ch) }, song).apply {
            headroomWhileTuned = headroom
            configure(RATE, channels)
            if (tuned) engageTuning(true)
        }

    private fun FloatDspChain.run(x: FloatArray, channels: Int = 1, buffer: Int = 512): FloatArray {
        val y = x.copyOf()
        var at = 0
        while (at < y.size) {
            val n = minOf(buffer * channels, y.size - at)
            val block = y.copyOfRange(at, at + n)
            process(block, n / channels)
            block.copyInto(y, at)
            at += n
        }
        return y
    }

    private fun tone(amplitude: Float, seconds: Double = 1.0, hz: Double = 220.0) =
        FloatArray((RATE * seconds).toInt()) { amplitude * sin(2 * PI * hz * it / RATE).toFloat() }

    /** Loud music: a chord whose peaks are over the old limiter's threshold, with something below 100 Hz for the bass shelf. */
    private fun loud(seconds: Double = 1.0) = FloatArray((RATE * seconds).toInt()) {
        (0.6 * sin(2 * PI * 61.0 * it / RATE) + 0.35 * sin(2 * PI * 440.0 * it / RATE) + 0.25 * sin(2 * PI * 3_100.0 * it / RATE)).toFloat()
    }

    @Test fun `while Tuning shifts, every song is the same step down - from its first frame, with no fade`() {
        for (level in floatArrayOf(0.05f, 0.25f, 0.6f)) {
            val c = chain()
            val y = c.run(FloatArray(RATE / 2) { level })
            val lag = c.latencyFrames
            for (i in 0 until lag) assertThat(y[i]).isEqualTo(0f)
            for (i in lag until y.size) assertThat(y[i]).isEqualTo(level * ROOM)
        }
        assertThat(TUNED_HEADROOM_DB).isEqualTo(3f)
    }

    @Test fun `a ratio of exactly 1 is the Tuning-off output, delayed - sample for sample, loud or not, equaliser or not`() {
        cents = AT_432
        assertThat(TuningMath.factor(hz, cents)).isEqualTo(1f) // the precondition: nothing is shifted
        val x = loud()
        assertThat(x.maxOf { abs(it) }).isGreaterThan(SoftLimiter.THRESHOLD) // something the old limiter would have taken off
        for (settings in listOf(
            EqState() to LoudnessState(enabled = false),
            EqState(on = true, bands = listOf(3.0, -2.0, 0.0, 1.5, 6.0, 0.0, 2.0, 0.0, -1.0, 0.0), bass = 5.0, treble = 1.5) to
                LoudnessState(enabled = true, currentTrackGainDb = -3.5f),
        )) {
            eq = settings.first
            loudness = settings.second
            val tuned = chain()
            val off = chain(tuned = false)
            val lag = tuned.latencyFrames
            assertThat(lag).isGreaterThan(STAGE_DELAY) // the look-ahead's delay is there, compensated like the stage's
            val a = tuned.run(x)
            val b = off.run(x)
            for (i in 0 until lag) assertThat(a[i]).isEqualTo(0f)
            // Tuning off, the equaliser has the same limiter (its look-ahead in from the stream's start: the delay
            // that stays is the stage's alone); with no equaliser, nothing.
            val more = lag - off.latencyFrames
            assertThat(more).isEqualTo(if (eq.on) STAGE_DELAY else lag)
            for (i in 0 until x.size - more) {
                assertWithMessage("frame $i with $settings").that(a[i + more]).isEqualTo(b[i])
            }
        }
    }

    @Test fun `a ratio of 1 after Tuning was switched off under a stream - the level comes back, eased, and then nothing is touched`() {
        val c = chain()
        val a = c.run(FloatArray(RATE / 4) { 0.25f })
        assertThat(a.last()).isEqualTo(0.25f * ROOM)
        hz = 440f // the reference is standard again: the stage stays in the path until the rebuild, shifting nothing
        val b = c.run(FloatArray(RATE / 4) { 0.25f })
        assertThat(b.last()).isEqualTo(0.25f)
        // Eased, not stepped: 3 dB over 15 ms is never more than a hundredth of the level a frame.
        for (i in 1 until b.size) assertThat(abs(b[i] - b[i - 1])).isLessThan(0.25f * 0.01f)
    }

    /** Song one ([first]) for [n1] frames, then song two at [second] joining it on the same stream. */
    private fun join(c: FloatDspChain, first: Float, n1: Int, second: Float, n2: Int, centsOne: Float, centsTwo: Float): FloatArray {
        serial = 1
        cents = centsOne
        val a = c.run(FloatArray(n1) { first })
        serial = 2
        cents = centsTwo
        val b = c.run(FloatArray(n2) { second })
        return a + b
    }

    @Test fun `a join from a shifted song to one at a ratio of 1 - the room goes where the next song comes out, not before`() {
        val c = chain()
        val n1 = 5_000
        val y = join(c, 0.25f, n1, 0.5f, RATE / 2, centsOne = 0f, centsTwo = AT_432)
        val seam = n1 + c.latencyFrames // where the next song's first frame is heard
        for (i in c.latencyFrames until seam) assertThat(y[i]).isEqualTo(0.25f * ROOM) // the first song to its last frame
        assertThat(y[seam]).isEqualTo(0.5f * ROOM) // the ramp starts on the next song's first frame
        assertThat(y[seam + 1]).isGreaterThan(0.5f * ROOM)
        for (i in seam + RAMP until y.size) assertThat(y[i]).isEqualTo(0.5f) // and then it is untouched
    }

    @Test fun `a join from a song at a ratio of 1 to a shifted one - the first is untouched to its last frame, the next turned down from its first`() {
        val c = chain()
        val n1 = 5_000
        val y = join(c, 0.25f, n1, 0.5f, RATE / 2, centsOne = AT_432, centsTwo = 0f)
        val seam = n1 + c.latencyFrames
        for (i in c.latencyFrames until seam) assertThat(y[i]).isEqualTo(0.25f)
        assertThat(y[seam]).isEqualTo(0.5f)
        assertThat(y[seam + 1]).isLessThan(0.5f)
        for (i in seam + RAMP until y.size) assertThat(y[i]).isEqualTo(0.5f * ROOM)
    }

    @Test fun `a join into a shifted song - its peaks are held under the ceiling from its first frame`() {
        val c = chain()
        val n1 = 4_800
        serial = 1
        cents = AT_432
        val a = c.run(FloatArray(n1) { 0.3f })
        serial = 2
        cents = 0f
        val b = c.run(FloatArray(RATE / 2) { if (it % 400 == 0) 2.5f else 0.3f }) // hits well over full scale, the first on the join
        val y = a + b
        for (v in y) assertThat(abs(v)).isAtMost(LookAheadLimiter.CEILING)
        // The first song is untouched: neither stepped down nor limited, but for the look-ahead's glide into the
        // next song's first hit.
        val seam = n1 + c.latencyFrames
        val lookAhead = LookAheadLimiter().apply { configure(RATE, 1) }.delayFrames
        for (i in c.latencyFrames until seam - lookAhead) assertThat(y[i]).isEqualTo(0.3f)
    }

    @Test fun `songs within 3 cents join on the one stage - what it still holds of the last song is shifted now, and limited from the join`() {
        val c = chain()
        val n1 = 5_000
        // The first at a ratio of 1 and over the ceiling (nothing grew, so nothing is limited), the next a cent away.
        val y = join(c, 1.5f, n1, 0.3f, RATE * 4, centsOne = AT_432, centsTwo = AT_432 + 1f)
        val seam = n1 + c.latencyFrames
        // All that was out before the join went through as it came: a delay, over the ceiling or not.
        for (i in c.latencyFrames until n1) assertThat(y[i]).isEqualTo(1.5f)
        // What the stage still held at the join comes out at the next song's ratio: limited, to the last frame.
        for (i in seam - STAGE_DELAY until seam) assertThat(abs(y[i])).isAtMost(LookAheadLimiter.CEILING)
        // The next song is turned down from its first frame. The limiter lets go of that dip as of any hit (its
        // slow stage over [LookAheadLimiter.SLOW_RELEASE_MS]), and then it is the step down and nothing else.
        assertThat(y[seam]).isAtMost(0.3f)
        for (i in seam + RATE * 7 / 2 until y.size) assertThat(y[i]).isWithin(0.3f * ROOM * 0.01f).of(0.3f * ROOM)
    }

    @Test fun `the delay it reports is the stage's and the limiter's together - audio arrives exactly that late`() {
        val c = chain()
        val limiter = LookAheadLimiter().apply { configure(RATE, 1) }
        assertThat(c.latencyFrames).isEqualTo(STAGE_DELAY + limiter.delayFrames)
        val x = FloatArray(4_000)
        x[100] = 0.5f
        val y = c.run(x)
        assertThat(y[100 + c.latencyFrames]).isEqualTo(0.5f * ROOM)
        assertThat(y.count { it != 0f }).isEqualTo(1)
    }

    @Test fun `it is the stage, the room, then the limiter - and the old limiter after it has nothing left to do`() {
        val c = chain(channels = 2)
        val x = FloatArray(RATE * 2) { 2.4f * sin(2 * PI * 110.0 * (it / 2) / RATE).toFloat() * (if (it % 2 == 0) 1f else 0.5f) }
        val y = c.run(x, channels = 2)

        val expected = x.copyOf()
        DelayStage(2).process(expected, expected.size / 2)
        for (i in expected.indices) expected[i] *= ROOM
        LookAheadLimiter().apply { configure(RATE, 2) }.process(expected, expected.size / 2, 2)
        for (i in y.indices) assertThat(y[i]).isEqualTo(expected[i])
        assertThat(y.maxOf { abs(it) }).isAtMost(SoftLimiter.THRESHOLD) // under where SoftLimiter starts: it changed nothing
        assertThat(y.maxOf { abs(it) }).isGreaterThan(SoftLimiter.THRESHOLD * 0.98f) // and the level is used
    }

    @Test fun `a seek empties the limiter with the rest`() {
        val c = chain()
        c.run(tone(3f))
        c.reset()
        val y = c.run(FloatArray(RATE / 4) { 0.3f })
        val lag = c.latencyFrames
        for (i in 0 until lag) assertThat(y[i]).isEqualTo(0f)
        for (i in lag until y.size) assertThat(y[i]).isEqualTo(0.3f * ROOM) // no reduction left over from before the seek
    }

    @Test fun `with Tuning off none of it is in the path - the equaliser's sound is as it was, bit for bit`() {
        eq = EqState(on = true, bands = listOf(4.0, 0.0, -3.0, 2.0, 5.0, 0.0, 0.0, 1.0, 0.0, -2.0), bass = 6.0, treble = -1.0)
        loudness = LoudnessState(enabled = true, currentTrackGainDb = 2.5f)
        val x = loud()
        val with = chain(headroom = true, tuned = false)
        val without = chain(headroom = false, tuned = false)
        assertThat(with.latencyFrames).isEqualTo(0)
        val a = with.run(x)
        val b = without.run(x)
        for (i in a.indices) assertThat(a[i]).isEqualTo(b[i])
    }

    @Test fun `until the output provider asks for it, a tuned chain is as it was`() {
        val c = chain(headroom = false)
        assertThat(c.latencyFrames).isEqualTo(STAGE_DELAY)
        val y = c.run(FloatArray(2_000) { 0.25f })
        assertThat(y.last()).isEqualTo(0.25f)
    }

    @Test fun `the equaliser's boost goes through the same limiter while tuned - no clipping there either`() {
        eq = EqState(on = true, bands = listOf(12.0, 12.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), bass = 6.0)
        val c = chain()
        val y = c.run(tone(0.8f, seconds = 2.0, hz = 60.0))
        assertThat(y.maxOf { abs(it) }).isAtMost(LookAheadLimiter.CEILING)
        // Nothing is made quieter for the boost (the spec of 12-17): the limiter took what went over.
        assertThat(c.limitedFrames).isGreaterThan(0L)
    }
}
