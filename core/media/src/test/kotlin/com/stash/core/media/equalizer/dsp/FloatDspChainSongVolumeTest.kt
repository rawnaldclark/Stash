package com.stash.core.media.equalizer.dsp

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.media.equalizer.EqPlan
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.SongVolume
import com.stash.core.media.tuning.SongShift
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Test

/**
 * A song's own volume as the listener meets it: that much louder or quieter, with everything else off or on, each song at
 * its own from the frame it starts, no click where two songs join or the slider moves, and never over the ceiling.
 */
class FloatDspChainSongVolumeTest {
    private companion object {
        const val RATE = 48_000
        const val BUFFER = 480 // 10 ms: what the output stage hands over at a time
        const val JOIN = RATE * FloatDspChain.JOIN_RAMP_MS / 1000

        /** As in [FloatDspChainBoostTest]: what a move of the equalizer may leave above 4 kHz under a 0.25 tone. */
        const val CLICK_FREE = 3e-5
    }

    private var loudness = LoudnessState(enabled = false)

    /** The play the next frame belongs to, its song's volume, and whether any song is turned up. */
    private var play = 1
    private var volume = 0f
    private var raised = false
    private val own = object : SongVolume {
        override fun serial() = play
        override fun db() = volume
        override fun anyRaised() = raised
    }

    private fun chain() = FloatDspChain({ EqPlan.OFF }, { loudness }, songVolume = own).apply { configure(RATE, 2) }

    private fun give(db: Float) {
        volume = db
        raised = raised || db > 0f
    }

    private fun FloatDspChain.run(x: FloatArray, before: (Int) -> Unit = {}): FloatArray {
        val y = x.copyOf()
        var frame = 0
        while (frame < x.size / 2) {
            before(frame)
            val n = minOf(BUFFER, x.size / 2 - frame)
            val block = y.copyOfRange(frame * 2, (frame + n) * 2)
            if (isActive()) process(block, n) else bypassed()
            block.copyInto(y, frame * 2)
            frame += n
        }
        return y
    }

    private fun sine(hz: Double, seconds: Double, amplitude: Float) = FloatArray((RATE * seconds).toInt() * 2) {
        (amplitude * sin(2 * PI * hz * (it / 2) / RATE)).toFloat()
    }

    private fun rms(x: FloatArray, from: Int = 0, to: Int = x.size): Double {
        var sum = 0.0
        for (i in from until to) sum += x[i].toDouble() * x[i]
        return sqrt(sum / (to - from))
    }

    private fun db(ratio: Double) = 20 * log10(ratio)

    /** What a 4 kHz high-pass leaves of the left channel: of a low tone nothing, of a click plenty ([FloatDspChainEqTest]). */
    private fun clickResidual(y: FloatArray): Double {
        fun highPass(x: DoubleArray, q: Double): DoubleArray {
            val w0 = 2 * PI * 4_000.0 / RATE
            val c = cos(w0)
            val al = sin(w0) / (2 * q)
            val a0 = 1 + al
            val b0 = (1 + c) / 2 / a0
            val b1 = -(1 + c) / a0
            val a1 = -2 * c / a0
            val a2 = (1 - al) / a0
            var s1 = 0.0
            var s2 = 0.0
            return DoubleArray(x.size) { n ->
                val v = b0 * x[n] + s1
                s1 = b1 * x[n] - a1 * v + s2
                s2 = b0 * x[n] - a2 * v
                v
            }
        }
        val r = highPass(highPass(DoubleArray(y.size / 2) { y[it * 2].toDouble() }, 0.5412), 1.3066)
        return (1_000 until r.size).maxOf { abs(r[it]) } // past the stream's own start
    }

    @Test fun `with everything else off the song is exactly that much louder or quieter, from its first frame`() {
        for (db in listOf(-SongVolume.MAX_DB, -3f, 1f, 6f, SongVolume.MAX_DB)) {
            raised = false
            give(db)
            val c = chain()
            val x = sine(220.0, seconds = 0.5, amplitude = 0.25f)
            val y = c.run(x)
            val lag = c.latencyFrames * 2
            val gain = FloatDspChain.dbToLinear(db)
            for (i in 0 until x.size - lag) assertWithMessage("$db dB, sample $i").that(y[i + lag]).isEqualTo(x[i] * gain)
            assertThat(c.limitedFrames).isEqualTo(0L)
        }
    }

    @Test fun `it adds to normalization and to the volume boost`() {
        val x = sine(440.0, seconds = 1.0, amplitude = 0.1f)
        for ((state, want) in listOf(
            LoudnessState(enabled = true, currentTrackGainDb = -6f) to -2.0,
            LoudnessState(enabled = true, currentTrackGainDb = 3f, boostDb = 6f) to 13.0,
            LoudnessState(enabled = false, currentTrackGainDb = -6f, boostDb = 6f) to 10.0,
        )) {
            loudness = state
            give(4f)
            val y = chain().run(x)
            assertWithMessage("$state").that(db(rms(y, from = RATE) / rms(x, from = RATE))).isWithin(0.05).of(want)
        }
    }

    @Test fun `a loud song turned all the way up, with the boost up as well, stays under the ceiling`() {
        loudness = LoudnessState(enabled = false, boostDb = LoudnessState.BOOST_MAX_DB)
        give(SongVolume.MAX_DB)
        val c = chain()
        val y = c.run(sine(60.0, seconds = 2.0, amplitude = 0.99f))
        assertThat(y.maxOf { abs(it) }).isAtMost(LookAheadLimiter.CEILING)
        assertThat(c.limitedFrames).isGreaterThan(0L)
    }

    @Test fun `songs that join with no gap each play at their own volume, and nothing clicks or moves in time`() {
        // One tone that runs on across the joins, as a live album does: +10, none, -10, +4.
        val volumes = listOf(SongVolume.MAX_DB, 0f, -SongVolume.MAX_DB, 4f)
        raised = true
        val each = RATE / 2
        val x = sine(100.0, seconds = 2.0, amplitude = 0.25f)
        val c = chain()
        val lags = HashSet<Int>()
        val y = c.run(x) { frame ->
            play = 1 + frame / each
            volume = volumes[frame / each]
            if (frame > 0) lags += c.latencyFrames
        }
        assertWithMessage("the delay never moves").that(lags).hasSize(1)
        val lag = c.latencyFrames
        volumes.forEachIndexed { k, db ->
            val gain = FloatDspChain.dbToLinear(db)
            val from = k * each + if (k == 0) 0 else JOIN + 1
            val to = minOf((k + 1) * each, x.size / 2 - lag)
            // To the last frame of the song before, and from the join's few milliseconds on.
            for (f in from until to) {
                assertWithMessage("song ${k + 1}, frame $f").that(y[(f + lag) * 2]).isWithin(2e-6f).of(x[f * 2] * gain)
            }
        }
        val residual = clickResidual(y)
        assertWithMessage("high-passed residual $residual").that(residual).isLessThan(CLICK_FREE)
    }

    @Test fun `a song turned down needs no limiter, and the songs around it aren't touched`() {
        val each = RATE / 2
        val x = sine(100.0, seconds = 1.5, amplitude = 0.9f)
        val c = chain()
        val y = c.run(x) { frame ->
            play = 1 + frame / each
            volume = if (play == 2) -6f else 0f
        }
        assertThat(c.latencyFrames).isEqualTo(0)
        for (i in 0 until each * 2) assertThat(y[i]).isEqualTo(x[i])
        for (i in (2 * each + JOIN + 1) * 2 until x.size) assertThat(y[i]).isEqualTo(x[i])
        assertThat(db(rms(y, from = (each + JOIN + 1) * 2, to = each * 4) / rms(x, from = (each + JOIN + 1) * 2, to = each * 4))).isWithin(0.01).of(-6.0)
        assertThat(c.isActive()).isFalse()
    }

    @Test fun `moved under a playing song it glides, up and down, with no click, and at 0 again it leaves the path`() {
        val c = chain()
        val y = c.run(sine(100.0, seconds = 6.0, amplitude = 0.25f)) { frame ->
            volume = when (frame) {
                in RATE until 2 * RATE -> SongVolume.MAX_DB
                in 2 * RATE until 3 * RATE -> -SongVolume.MAX_DB
                else -> 0f
            }
            raised = volume > 0f
        }
        val residual = clickResidual(y)
        assertWithMessage("high-passed residual $residual").that(residual).isLessThan(CLICK_FREE)
        assertThat(c.isActive()).isFalse()
        assertThat(c.latencyFrames).isEqualTo(0)
        val after = sine(440.0, seconds = 0.5, amplitude = 0.7f)
        assertThat(c.run(after)).isEqualTo(after)
    }

    @Test fun `the first song ever turned up waits for the limiter - never over the ceiling on the way`() {
        val x = sine(70.0, seconds = 1.0, amplitude = 0.89f)
        for (at in 0 until 8) {
            volume = 0f
            raised = false
            val from = RATE / 2 + at * BUFFER
            val y = chain().run(x) { frame -> if (frame >= from) give(SongVolume.MAX_DB) }
            assertWithMessage("from frame $from").that(y.maxOf { abs(it) }).isAtMost(LookAheadLimiter.CEILING)
        }
    }

    @Test fun `after a seek it is there from the first frame`() {
        give(6f)
        val c = chain()
        c.run(sine(440.0, seconds = 0.5, amplitude = 0.2f))
        c.reset()
        play++
        val x = sine(440.0, seconds = 0.5, amplitude = 0.2f)
        val y = c.run(x)
        val lag = c.latencyFrames * 2
        for (i in 0 until x.size - lag) assertThat(y[i + lag]).isEqualTo(x[i] * FloatDspChain.dbToLinear(6f))
    }

    @Test fun `with Tuning in the path the end of the song before keeps that song's volume, and its limiter`() {
        val delay = RATE / 5 // the pitch stage's 200 ms
        val still = object : SongShift by SongShift.STANDARD {
            override fun serial() = play
        }
        // A song at 440 under a 440 reference is "not shifted", and only shifted audio is limited on Tuning's account: what
        // is turned up has to be limited on its own, for as long as it takes to come out.
        val c = FloatDspChain({ EqPlan.OFF }, { loudness }, { 440f }, { _, ch -> FixedDelayFakeStage(ch, delay) }, still, songVolume = own).apply {
            limitWhileTuned = true
            configure(RATE, 2)
            engageTuning(true)
        }
        val join = RATE / 2
        val x = sine(100.0, seconds = 1.5, amplitude = 0.8f)
        give(6f)
        val y = c.run(x) { frame -> if (frame >= join) { play = 2; volume = 0f } }
        assertThat(y.maxOf { abs(it) }).isAtMost(LookAheadLimiter.CEILING)
        // The song before is loud (limited) to its last frame, which comes out this much after the join...
        val lag = c.latencyFrames
        val end = (join + lag) * 2
        assertThat(rms(y, from = end - 2 * RATE / 10, to = end) / rms(x)).isGreaterThan(1.05)
        // ...and once the limiter has let go, the next one is as it was made.
        for (i in end + RATE * 2 * 7 / 10 until y.size) assertThat(y[i]).isWithin(1e-4f).of(x[i - lag * 2])
    }

    @Test fun `where nobody can set one, nothing is in the path`() {
        val c = FloatDspChain({ EqPlan.OFF }, { loudness }).apply { configure(RATE, 2) }
        assertThat(c.isActive()).isFalse()
        assertThat(dspActivation(com.stash.core.media.equalizer.EqState(), loudness).any).isFalse()
        // A song turned down is something, but nothing for the limiter; one turned up anywhere is.
        val down = dspActivation(com.stash.core.media.equalizer.EqState(), loudness, songDb = -3f)
        assertThat(down.any).isTrue()
        assertThat(down.guard).isFalse()
        val elsewhere = dspActivation(com.stash.core.media.equalizer.EqState(), loudness, songsRaised = true)
        assertThat(elsewhere.any).isFalse()
        assertThat(elsewhere.guard).isTrue()
    }

    @Test fun `a volume is a whole number within its range`() {
        assertThat(listOf(-40f, -9.6f, -0.4f, 0.5f, 3.4f, 12f, Float.NaN).map(SongVolume::within)).containsExactly(-10, -10, 0, 1, 3, 10, 0).inOrder()
    }
}
