package com.stash.core.media.tuning

import com.google.common.truth.Truth.assertThat
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.dsp.FloatDspChain
import com.stash.core.media.equalizer.dsp.PitchStage
import com.stash.core.media.equalizer.dsp.PitchStageFactory
import com.stash.core.model.TuningMath
import org.junit.Test

/**
 * The rule, on every path a song can take through a player: **the ratio a song starts with is the ratio it ends
 * with.**
 *
 * A player here is what one ExoPlayer has for Tuning: its [SongStreams] and [SongShiftHold], and the output chain
 * ([FloatDspChain]) with pitch stages that keep a tape of every frame they were given and the ratio they were at.
 * The events are driven in the order Media3 1.9.2 sends them (see `SongTaps`): a flush builds a new output and a
 * new chain; a gapless join keeps both. Every frame of a song carries that song's mark, so the tape says which
 * ratio each frame of each song was shifted by.
 */
class TuningSteadyPitchTest {

    private companion object {
        const val RATE = 48_000
        const val LATENCY = 96
        const val A = 0.10f
        const val B = 0.20f
        const val C = 0.30f
    }

    /** A pitch stage that only delays, and writes down each frame it is given with the ratio it is at. */
    private class TapeStage(override val latencyFrames: Int) : PitchStage {
        private val line = FloatArray(latencyFrames)
        private var pos = 0
        private var factor = Float.NaN
        val tape = ArrayList<Pair<Float, Float>>() // (the frame, the ratio it was shifted by)

        override fun setFactor(factor: Float) {
            this.factor = factor
        }

        override fun process(samples: FloatArray, frames: Int) {
            for (i in 0 until frames) {
                tape += samples[i] to factor
                val delayed = line[pos]
                line[pos] = samples[i]
                samples[i] = delayed
                pos = (pos + 1) % line.size
            }
        }

        override fun reset() {
            line.fill(0f)
            pos = 0
        }

        override fun release() = Unit
    }

    private var hz = 432f
    private var now = 0L
    private val known = HashMap<String?, SongReading>()
    private val readings = SongReadings { known[it] ?: SongReading.None(coming = false) }

    private inner class Player {
        val streams = SongStreams()
        val hold = SongShiftHold(streams, readings) { now }
        val stages = ArrayList<TapeStage>()
        val heard = ArrayList<Float>()
        private lateinit var chain: FloatDspChain
        private var offset = 1_000L

        private fun newChain() = FloatDspChain(
            { EqState() }, { LoudnessState(enabled = true, currentTrackGainDb = 0f) }, { hz },
            PitchStageFactory { _, _ -> TapeStage(LATENCY).also { stages += it } }, hold,
        ).apply {
            configure(RATE, 1)
            engageTuning(true)
        }

        /** A tap, a skip, a resume: the sink is emptied (Media3 then builds a new output), and a stream starts. */
        fun start(key: String, resumed: Boolean = false) {
            streams.onFlush()
            chain = newChain()
            offset = 1_000L
            streams.onStreamRead(offset, key, fresh = true, resumed = resumed)
            streams.onOutputStream(offset)
        }

        /** The next song follows on the same output: read ahead earlier, announced after the last buffer. */
        fun join(key: String) {
            streams.onBuffer()
            offset += 10_000_000L
            streams.onStreamRead(offset, key, fresh = false)
            streams.onOutputStream(offset)
        }

        /** A seek inside the playing song: the renderer's position is reset, the sink emptied, a new output built. */
        fun seekInside() {
            streams.onPositionReset()
            streams.onFlush()
            chain = newChain()
        }

        /** Its output rebuilt under the song (a route change, Tuning's stage added): same stream, new chain. */
        fun rebuildOutput() {
            chain = newChain()
        }

        fun play(mark: Float, frames: Int, buffer: Int = 64) {
            var left = frames
            while (left > 0) {
                val n = minOf(buffer, left)
                val samples = FloatArray(n) { mark }
                chain.process(samples, n)
                heard += samples.toList()
                left -= n
            }
        }

        /** End of stream: the output pushes silence through to carry the last frames out. */
        fun drain() {
            val samples = FloatArray(LATENCY)
            chain.process(samples, LATENCY, tail = true)
            heard += samples.toList()
        }

        /** Every ratio the frames marked [mark] were shifted by, on any stage. */
        fun ratiosOf(mark: Float): Set<Float> = stages.flatMap { s -> s.tape.filter { it.first == mark }.map { it.second } }.toSet()
    }

    private fun ratio(cents: Float) = TuningMath.factor(hz, cents)

    @Test fun `a tap - the song plays at its own ratio from its first frame`() {
        known["1"] = SongReading.Known(7.85f, settled = true) // recorded at 442
        val p = Player()
        p.start("1")
        p.play(A, 5_000)
        assertThat(p.ratiosOf(A)).containsExactly(ratio(7.85f))
        assertThat(ratio(7.85f).toDouble()).isWithin(1e-5).of(432.0 / 442.0)
    }

    @Test fun `a reading that lands while the song plays does not move it`() {
        val p = Player()
        p.start("1") // nothing known: a standard recording
        p.play(A, 2_000)
        known["1"] = SongReading.Known(21.7f, settled = true) // twelve seconds in, as it used to be applied
        p.play(A, 20_000)
        assertThat(p.ratiosOf(A)).containsExactly(ratio(0f))
    }

    @Test fun `a skip - the next song starts at its own ratio, none of the last one's`() {
        known["1"] = SongReading.Known(-31.77f, settled = true)
        known["2"] = SongReading.Known(12f, settled = true)
        val p = Player()
        p.start("1")
        p.play(A, 3_000)
        p.start("2")
        p.play(B, 3_000)
        assertThat(p.ratiosOf(A)).containsExactly(ratio(-31.77f))
        assertThat(p.ratiosOf(B)).containsExactly(ratio(12f))
    }

    @Test fun `a seek inside the song keeps its ratio, whatever was learnt since`() {
        known["1"] = SongReading.Known(10f, settled = true)
        val p = Player()
        p.start("1")
        p.play(A, 3_000)
        known["1"] = SongReading.Known(30f, settled = true)
        p.seekInside()
        p.play(A, 3_000)
        p.start("1", resumed = true) // a seek once the next song was read ahead: the renderer is rebuilt
        p.play(A, 3_000)
        assertThat(p.ratiosOf(A)).containsExactly(ratio(10f))
    }

    @Test fun `a stream resolved again mid-song, and Listen Together's seeks, keep the ratio`() {
        known["1"] = SongReading.None(coming = false)
        val p = Player()
        p.start("1")
        p.play(A, 3_000)
        known["1"] = SongReading.Known(-14f, settled = true) // kept after a minute, for the next play
        repeat(3) {
            p.start("1", resumed = true)
            p.play(A, 1_000)
        }
        assertThat(p.ratiosOf(A)).containsExactly(ratio(0f))
    }

    @Test fun `the output rebuilt under a song (a route change, Tuning's own switch) keeps the ratio`() {
        known["1"] = SongReading.Known(10f, settled = true)
        val p = Player()
        p.start("1")
        p.play(A, 3_000)
        known["1"] = SongReading.Known(30f, settled = true)
        p.rebuildOutput()
        p.play(A, 3_000)
        assertThat(p.ratiosOf(A)).containsExactly(ratio(10f))
    }

    @Test fun `a gapless join is frame-accurate - the next song's first frame already has its own ratio`() {
        known["1"] = SongReading.Known(10f, settled = true)
        known["2"] = SongReading.Known(-20f, settled = true)
        val p = Player()
        p.start("1")
        p.play(A, 1_000, buffer = 64)
        p.join("2")
        p.play(B, 1_000, buffer = 64)
        p.drain()

        // Each song went through at one ratio, start to end.
        assertThat(p.ratiosOf(A)).containsExactly(ratio(10f))
        assertThat(p.ratiosOf(B)).containsExactly(ratio(-20f))
        // Two stages: the first song's was never retuned, not even for the silence that carried its end out.
        assertThat(p.stages).hasSize(2)
        assertThat(p.stages[0].tape.map { it.second }.toSet()).containsExactly(ratio(10f))
        assertThat(p.stages[0].tape.count { it.first == 0f }).isEqualTo(LATENCY)
        assertThat(p.stages[1].tape.first()).isEqualTo(B to ratio(-20f))
        // And what is heard is the first song to its last frame, then the second from its first: frames in, frames out.
        val expected = List(LATENCY) { 0f } + List(1_000) { A } + List(1_000) { B }
        assertThat(p.heard).hasSize(2_000 + LATENCY)
        for (i in expected.indices) assertThat(p.heard[i]).isWithin(1e-6f).of(expected[i])
    }

    @Test fun `a join to a song with no reading assumes 440 and holds it, though the reading lands a moment later`() {
        known["1"] = SongReading.Known(10f, settled = true)
        known["2"] = SongReading.None(coming = true) // its stream's piece is still being measured
        val p = Player()
        p.start("1")
        p.play(A, 1_000)
        p.join("2")
        p.play(B, 500)
        known["2"] = SongReading.Known(-20f, settled = false)
        p.play(B, 20_000)
        assertThat(p.ratiosOf(B)).containsExactly(ratio(0f))
        assertThat(p.ratiosOf(A)).containsExactly(ratio(10f))
    }

    @Test fun `songs with the same ratio join on one stage, untouched`() {
        known["1"] = SongReading.Known(10f, settled = true)
        known["2"] = SongReading.Known(10f, settled = true)
        val p = Player()
        p.start("1")
        p.play(A, 1_000)
        p.join("2")
        p.play(B, 1_000)
        assertThat(p.stages).hasSize(1)
        assertThat(p.ratiosOf(A) + p.ratiosOf(B)).containsExactly(ratio(10f))
    }

    @Test fun `songs within three cents of each other join on the one stage, the next at its own ratio from its first frame`() {
        known["1"] = SongReading.Known(10f, settled = true)
        known["2"] = SongReading.Known(11.5f, settled = true) // the next track of the same album
        val p = Player()
        p.start("1")
        p.play(A, 1_000)
        p.join("2")
        p.play(B, 1_000)
        assertThat(p.stages).hasSize(1) // no second rendering to add: music that runs on across the join is left whole
        assertThat(p.ratiosOf(A)).containsExactly(ratio(10f)) // as each frame went in
        assertThat(p.ratiosOf(B)).containsExactly(ratio(11.5f))
        assertThat(p.stages[0].tape.first { it.first == B }.second).isEqualTo(ratio(11.5f))
    }

    @Test fun `three songs back to back, then a skip - each at its own ratio throughout`() {
        known["1"] = SongReading.Known(10f, settled = true)
        known["2"] = SongReading.Known(-20f, settled = true)
        known["3"] = SongReading.Known(33f, settled = true)
        val p = Player()
        p.start("1")
        p.play(A, 2_000)
        p.join("2")
        p.play(B, 2_000)
        p.join("3")
        p.play(C, 700)
        p.start("1") // skipped back to the first
        p.play(A, 2_000)
        assertThat(p.ratiosOf(A)).containsExactly(ratio(10f))
        assertThat(p.ratiosOf(B)).containsExactly(ratio(-20f))
        assertThat(p.ratiosOf(C)).containsExactly(ratio(33f))
    }

    @Test fun `repeat-one - each time round holds its own ratio, and a reading kept meanwhile starts with the next`() {
        known["1"] = SongReading.None(coming = false)
        val p = Player()
        p.start("1")
        p.play(A, 2_000)
        known["1"] = SongReading.Known(-9f, settled = true)
        p.play(A, 2_000)
        p.join("1") // round again
        p.play(B, 2_000) // (marked apart, to tell the rounds from each other)
        assertThat(p.ratiosOf(A)).containsExactly(ratio(0f))
        assertThat(p.ratiosOf(B)).containsExactly(ratio(-9f))
    }

    @Test fun `a crossfade - each side keeps its own ratio while both play`() {
        known["1"] = SongReading.Known(10f, settled = true)
        known["2"] = SongReading.Known(-20f, settled = true)
        val master = Player()
        val spare = Player()
        master.start("1")
        master.play(A, 2_000)
        spare.start("2") // primed, then fading in while the master fades out
        repeat(10) {
            master.play(A, 200)
            spare.play(B, 200)
        }
        assertThat(master.ratiosOf(A)).containsExactly(ratio(10f))
        assertThat(spare.ratiosOf(B)).containsExactly(ratio(-20f))
    }

    @Test fun `a resume after a restart - the song is picked up mid-way at the ratio its reading gives`() {
        known["1"] = SongReading.Known(10f, settled = true)
        val p = Player() // a new process: nothing held
        p.start("1", resumed = true)
        p.play(A, 3_000)
        assertThat(p.ratiosOf(A)).containsExactly(ratio(10f))
    }

    @Test fun `the end of a stream is carried out at the song's own ratio, whatever the player has moved on to`() {
        known["1"] = SongReading.Known(10f, settled = true)
        known["2"] = SongReading.Known(-20f, settled = true)
        val p = Player()
        p.start("1")
        p.play(A, 1_000)
        p.join("2") // the next song has another format: Media3 ends this output and opens a new one for it
        p.drain()
        assertThat(p.stages).hasSize(1)
        assertThat(p.stages[0].tape.map { it.second }.toSet()).containsExactly(ratio(10f))
        assertThat(p.heard.count { it == A }).isEqualTo(1_000)
    }

    @Test fun `only the listener moving the reference changes a playing song's ratio - with the song's offset as fixed`() {
        known["1"] = SongReading.Known(10f, settled = true)
        val p = Player()
        p.start("1")
        p.play(A, 1_000)
        known["1"] = SongReading.Known(30f, settled = true)
        hz = 444f
        p.play(A, 1_000)
        assertThat(p.ratiosOf(A)).containsExactly(TuningMath.factor(432f, 10f), TuningMath.factor(444f, 10f))
    }
}
