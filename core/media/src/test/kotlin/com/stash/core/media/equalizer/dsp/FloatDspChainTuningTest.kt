package com.stash.core.media.equalizer.dsp

import com.google.common.truth.Truth.assertThat
import com.stash.core.media.equalizer.EqPlan
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.tuning.SongShift
import org.junit.Test

/** Tuning's place in the chain: first, gated on the reference, with its delay owned by the caller. */
class FloatDspChainTuningTest {

    private var hz = 440f
    private val stages = mutableListOf<FixedDelayFakeStage>()
    private fun chain(factory: PitchStageFactory = PitchStageFactory { _, ch -> FixedDelayFakeStage(ch, 4).also { stages += it } }) =
        FloatDspChain({ EqPlan.OFF }, { LoudnessState(enabled = false) }, { hz }, factory, song)

    /** What the hold would answer for the play the next frame belongs to: 0 is a standard recording. */
    private var songCents = 0f
    private var songSerial = 0
    private var centsAsked = 0
    private val song = object : SongShift {
        override fun serial() = songSerial
        override fun cents(): Float {
            centsAsked++
            return songCents
        }
        override fun measure() = false
    }

    @Test fun `the limiter runs on retuned audio, and 440 touches nothing`() {
        // A phase vocoder can overshoot: with Tuning in, the limiter at the end of the chain holds
        // even a hot signal (no EQ, no normalization) under full scale. (The look-ahead limiter of every stream
        // that plays: headroomWhileTuned, as the output provider sets it.)
        hz = 432f
        val tuned = chain().apply { headroomWhileTuned = true }
        tuned.configure(44_100, 2)
        tuned.engageTuning(tuned.tuningWanted())
        val hot = FloatArray(4_096 * 2) { 1.2f }
        tuned.process(hot, 4_096)
        val filled = tuned.latencyFrames * 2 // past the stage's and the look-ahead's fill-up
        assertThat(hot.drop(filled).all { it in 0.5f..LookAheadLimiter.CEILING }).isTrue()

        hz = 440f
        val standard = chain()
        standard.configure(44_100, 2)
        standard.engageTuning(standard.tuningWanted())
        val same = FloatArray(2_048 * 2) { 1.2f }
        standard.process(same, 2_048)
        assertThat(same.all { it == 1.2f }).isTrue()
        assertThat(dspActivation(EqState(), LoudnessState(enabled = true, currentTrackGainDb = 0f)).any).isFalse()
    }

    @Test fun `at 440 tuning is neither wanted nor built`() {
        val c = chain()
        c.configure(44_100, 2)
        assertThat(c.tuningWanted()).isFalse()
        c.engageTuning(c.tuningWanted())
        assertThat(c.tuningEngaged).isFalse()
        assertThat(c.latencyFrames).isEqualTo(0)
        assertThat(c.isActive()).isFalse()
        assertThat(stages).isEmpty()
    }

    @Test fun `a non-standard reference engages the stage first in the chain, with its delay`() {
        hz = 432f
        val c = chain()
        c.configure(44_100, 2)
        assertThat(c.tuningWanted()).isTrue()
        c.engageTuning(true)
        assertThat(c.tuningEngaged).isTrue()
        assertThat(c.isActive()).isTrue()
        assertThat(c.latencyFrames).isEqualTo(4)
        assertThat(stages.single().factor.toDouble()).isWithin(1e-7).of(432.0 / 440.0)

        val samples = FloatArray(16) { 0.05f * (it + 1) } // 8 stereo frames, all under the limiter
        val input = samples.copyOf()
        c.process(samples, 8)
        // 4 frames of the stage filling up, then the input from its first frame.
        assertThat(samples.copyOfRange(0, 8).toList()).containsExactlyElementsIn(List(8) { 0f })
        for (i in 8 until 16) assertThat(samples[i]).isWithin(1e-6f).of(input[i - 8])
    }

    @Test fun `moving between non-standard references changes the factor live`() {
        hz = 432f
        val c = chain()
        c.configure(48_000, 2)
        c.engageTuning(true)
        hz = 444f
        c.process(FloatArray(4), 2)
        assertThat(stages.single().factor.toDouble()).isWithin(1e-7).of(444.0 / 440.0)
    }

    @Test fun `a song's own tuning sets the factor, the reference over what it was recorded at`() {
        hz = 432f
        songCents = 7.85f // recorded at 442
        val c = chain()
        c.configure(48_000, 2)
        c.engageTuning(true)
        c.process(FloatArray(4), 2) // the song's offset is asked at its first frame
        assertThat(stages.single().factor.toDouble()).isWithin(1e-5).of(432.0 / 442.0)
        assertThat(c.appliedFactor.toDouble()).isWithin(1e-5).of(432.0 / 442.0)
    }

    @Test fun `the song's offset is asked once, at its first frame, and never again while it plays`() {
        hz = 432f
        val c = chain()
        c.configure(48_000, 2)
        c.engageTuning(true)
        assertThat(centsAsked).isEqualTo(0) // not when the stream is built: its reading may still be on its way
        repeat(200) { c.process(FloatArray(960), 480) }
        assertThat(centsAsked).isEqualTo(1)

        songCents = 30f // whatever is learnt meanwhile
        repeat(200) { c.process(FloatArray(960), 480) }
        assertThat(centsAsked).isEqualTo(1)
        assertThat(stages.single().factor.toDouble()).isWithin(1e-7).of(432.0 / 440.0)
    }

    @Test fun `no ratio between two songs' is ever applied - nothing glides`() {
        hz = 432f
        val seen = HashSet<Float>()
        val c = chain(PitchStageFactory { _, ch ->
            object : PitchStage by FixedDelayFakeStage(ch, 4) {
                override fun setFactor(factor: Float) {
                    seen += factor
                }
            }
        })
        c.configure(48_000, 2)
        c.engageTuning(true)
        repeat(50) { c.process(FloatArray(960), 480) }
        songSerial = 1 // the next song joins, half a semitone away
        songCents = 50f
        repeat(50) { c.process(FloatArray(960), 480) }

        val first = (432.0 / 440.0).toFloat()
        val second = com.stash.core.model.TuningMath.factor(432f, 50f)
        assertThat(seen).containsExactly(first, second)
    }

    @Test fun `the next song on the same stream gets a stage of its own, already at its ratio`() {
        hz = 432f
        val c = chain()
        c.configure(48_000, 2)
        c.engageTuning(true)
        c.process(FloatArray(96), 48)
        assertThat(stages).hasSize(1)

        songSerial = 1
        songCents = -31.7667f // a song already at 432
        c.process(FloatArray(96), 48)

        assertThat(stages).hasSize(2)
        assertThat(stages[0].factor.toDouble()).isWithin(1e-7).of(432.0 / 440.0) // still the last song's, playing out
        assertThat(stages[1].factor.toDouble()).isWithin(1e-6).of(1.0)
        assertThat(c.latencyFrames).isEqualTo(4) // the delay is the same: the position doesn't jump
        // The first stage was fed exactly its delay in silence, no more.
        assertThat(stages[0].processedFrames).isEqualTo(48L + 4L)

        songSerial = 2 // and the song after that reuses the first stage
        songCents = 21.7f
        c.process(FloatArray(96), 48)
        assertThat(stages).hasSize(2)
        assertThat(stages[0].factor.toDouble()).isWithin(1e-5).of(432.0 / 445.55)
    }

    @Test fun `without a second stage to be had the one there is takes the next song's ratio at the join`() {
        hz = 432f
        var built = 0
        val c = chain(PitchStageFactory { _, ch -> if (built++ == 0) FixedDelayFakeStage(ch, 4).also { stages += it } else null })
        c.configure(48_000, 2)
        c.engageTuning(true)
        c.process(FloatArray(96), 48)
        songSerial = 1
        songCents = 30f
        c.process(FloatArray(96), 48)
        assertThat(stages.single().factor).isEqualTo(com.stash.core.model.TuningMath.factor(432f, 30f))
        assertThat(c.tuningEngaged).isTrue()
    }

    @Test fun `a seek empties the stage and asks again - for the same play, the hold's answer is the same`() {
        hz = 432f
        songCents = 12f
        val c = chain()
        c.configure(48_000, 2)
        c.engageTuning(true)
        c.process(FloatArray(96), 48)
        c.reset()
        c.process(FloatArray(96), 48)
        assertThat(centsAsked).isEqualTo(2)
        assertThat(stages).hasSize(1) // a seek is not a join: no second stage
        assertThat(stages.single().factor).isEqualTo(com.stash.core.model.TuningMath.factor(432f, 12f))
    }

    @Test fun `a new reference is jumped to, and takes the song's offset with it`() {
        hz = 432f
        val c = chain()
        c.configure(48_000, 2)
        c.engageTuning(true)
        songCents = 30f
        hz = 444f
        c.process(FloatArray(4), 2)
        assertThat(stages.single().factor.toDouble()).isWithin(1e-5).of(444.0 / 440.0 / Math.pow(2.0, 30.0 / 1200.0))
    }

    @Test fun `at 440 a song's own tuning changes nothing`() {
        hz = 440f
        songCents = 21.7f
        val c = chain()
        c.configure(48_000, 2)
        assertThat(c.tuningWanted()).isFalse()
        // Still engaged from before Tuning was switched off: factor 1 until the rebuild.
        hz = 432f
        c.engageTuning(true)
        hz = 440f
        c.process(FloatArray(4), 2)
        assertThat(stages.single().factor).isEqualTo(1f)
    }

    @Test fun `reset empties the stage (a seek)`() {
        hz = 432f
        val c = chain()
        c.configure(48_000, 2)
        c.engageTuning(true)
        val before = stages.single().resets
        c.reset()
        assertThat(stages.single().resets).isEqualTo(before + 1)
    }

    @Test fun `without an engine tuning stays out and stops asking`() {
        hz = 432f
        val c = chain(PitchStageFactory.NONE)
        c.configure(48_000, 2)
        assertThat(c.tuningWanted()).isTrue()
        c.engageTuning(true)
        assertThat(c.tuningEngaged).isFalse()
        assertThat(c.tuningWanted()).isFalse() // so the output stage doesn't rebuild over and over
        assertThat(c.isActive()).isFalse()
    }

    @Test fun `an engine that throws counts as none`() {
        hz = 432f
        val c = chain(PitchStageFactory { _, _ -> error("no memory") })
        c.configure(48_000, 2)
        c.engageTuning(true)
        assertThat(c.tuningEngaged).isFalse()
    }

    @Test fun `taking tuning out or releasing frees the engine`() {
        hz = 432f
        val c = chain()
        c.configure(48_000, 2)
        c.engageTuning(true)
        c.engageTuning(false)
        assertThat(stages.single().released).isTrue()
        assertThat(c.latencyFrames).isEqualTo(0)

        c.engageTuning(true)
        c.release()
        assertThat(stages.last().released).isTrue()
        assertThat(c.tuningEngaged).isFalse()
    }

    @Test fun `a new format drops the old stage`() {
        hz = 432f
        val c = chain()
        c.configure(44_100, 2)
        c.engageTuning(true)
        c.configure(96_000, 2)
        assertThat(stages.single().released).isTrue()
        assertThat(c.tuningEngaged).isFalse()
    }
}
