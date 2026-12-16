package com.stash.core.media.output

import android.media.AudioDeviceInfo
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.audio.AudioOutput
import com.google.common.truth.Truth.assertThat
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.dsp.FixedDelayFakeStage
import com.stash.core.media.equalizer.dsp.FloatDspChain
import com.stash.core.media.equalizer.dsp.PitchStageFactory
import com.stash.core.media.tuning.SongReading
import com.stash.core.media.tuning.SongReadings
import com.stash.core.media.tuning.SongShiftHold
import com.stash.core.model.TuningMath
import io.mockk.mockk
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Test

/**
 * The start of a retuned song: its first frame is held back, without blocking and for a bounded time, while its
 * tuning reading is on its way, so it starts at the pitch it keeps. Driven as `DefaultAudioSink` drives its output:
 * a write that isn't taken is offered again. The clock is the test's.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class StashAudioOutputStartGateTest {

    private companion object {
        const val RATE = 48_000
        const val CH = 2
        const val FRAME = 4 * CH
        const val LATENCY = 480
    }

    private class FakeTrack : AudioOutput {
        var writtenBytes = 0L
        var playedFrames = 0L
        val writtenFrames: Long get() = writtenBytes / FRAME

        override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
            writtenBytes += buffer.remaining()
            buffer.position(buffer.limit())
            return true
        }
        override fun stop() = Unit
        override fun getPositionUs(): Long = playedFrames * 1_000_000L / RATE
        override fun getSampleRate() = RATE
        override fun play() = Unit
        override fun pause() = Unit
        override fun flush() = Unit
        override fun release() = Unit
        override fun setVolume(volume: Float) = Unit
        override fun isOffloadedPlayback() = false
        override fun getAudioSessionId() = 0
        override fun getBufferSizeInFrames() = 0L
        override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
        override fun isStalled() = false
        override fun addListener(listener: AudioOutput.Listener) = Unit
        override fun removeListener(listener: AudioOutput.Listener) = Unit
        override fun setPlaybackParameters(playbackParams: PlaybackParameters) = Unit
        override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) = Unit
        override fun setOffloadEndOfStream() = Unit
        override fun attachAuxEffect(effectId: Int) = Unit
        override fun setAuxEffectSendLevel(level: Float) = Unit
        override fun setPreferredDevice(preferredDevice: AudioDeviceInfo?) = Unit
    }

    private var hz = 432f
    private var now = 0L
    private val known = HashMap<String?, SongReading>()
    private val session = OutputSession(mainPlayback = true, nowMs = { now }).apply {
        shift.readings = SongReadings { known[it] ?: SongReading.None(coming = false) }
    }
    private val stages = mutableListOf<FixedDelayFakeStage>()
    private val track = FakeTrack()

    private fun output(): StashAudioOutput {
        val plan = OutputPlan(MixerDecision.Shared(MixerDecision.Reason.MODE_STANDARD), SampleFormat.FLOAT, null, null)
        return StashAudioOutput(
            inner = track, inFormat = SampleFormat.FLOAT, outFormat = plan.trackFormat, channelCount = CH,
            streamSampleRate = RATE, plan = plan,
            dsp = FloatDspChain(
                { EqState() }, { LoudnessState(enabled = true, currentTrackGainDb = 0f) }, { hz },
                PitchStageFactory { _, ch -> FixedDelayFakeStage(ch, LATENCY).also { stages += it } },
                session.shift,
            ),
            controller = mockk(relaxed = true), session = session,
            platformAttributes = mockk(relaxed = true), bufferTier = 1,
        )
    }

    private fun audio(frames: Int = 1_024): ByteBuffer {
        val b = ByteBuffer.allocateDirect(frames * FRAME).order(ByteOrder.nativeOrder())
        repeat(frames * CH) { b.putFloat(0.1f) }
        b.flip()
        return b
    }

    private fun start(key: String) {
        session.songs.onFlush()
        session.songs.onStreamRead(1_000, key, fresh = true)
        session.songs.onOutputStream(1_000)
    }

    private fun join(key: String) {
        session.songs.onBuffer()
        session.songs.onStreamRead(9_000_000, key, fresh = false)
        session.songs.onOutputStream(9_000_000)
    }

    @Test fun `a cold tap whose reading lands in time starts at the song's own pitch`() {
        known["1"] = SongReading.None(coming = true) // a piece of its stream is being measured
        start("1")
        val out = output()
        val buf = audio()

        assertThat(out.write(buf, 1, 0L)).isFalse()
        assertThat(buf.remaining()).isEqualTo(1_024 * FRAME) // nothing taken: the sink offers it again
        assertThat(track.writtenFrames).isEqualTo(0)
        now += 250
        assertThat(out.write(buf, 1, 0L)).isFalse()

        known["1"] = SongReading.Known(-17.4f, settled = false)
        now += 10
        assertThat(out.write(buf, 1, 0L)).isTrue()
        assertThat(buf.hasRemaining()).isFalse()
        assertThat(stages.single().factor).isEqualTo(TuningMath.factor(432f, -17.4f))
    }

    @Test fun `a reading that is late - the song starts after the wait as a standard recording, and stays one`() {
        known["1"] = SongReading.None(coming = true)
        start("1")
        val out = output()
        assertThat(out.write(audio(), 1, 0L)).isFalse()
        now += SongShiftHold.START_WAIT_MS
        assertThat(out.write(audio(), 1, 0L)).isTrue()
        assertThat(stages.single().factor).isEqualTo(TuningMath.factor(432f, 0f))

        known["1"] = SongReading.Known(-17.4f, settled = false) // 200 ms too late
        repeat(50) { assertThat(out.write(audio(), 1, 0L)).isTrue() }
        assertThat(stages.single().factor).isEqualTo(TuningMath.factor(432f, 0f))
        assertThat(stages).hasSize(1)
    }

    @Test fun `no reading to wait for - not sure, a failed fetch, not allowed - starts at once`() {
        known["1"] = SongReading.None(coming = false)
        start("1")
        assertThat(output().write(audio(), 1, 0L)).isTrue()
    }

    @Test fun `a skip while waiting - the new song's stream has its own wait`() {
        known["1"] = SongReading.None(coming = true)
        known["2"] = SongReading.Known(4f, settled = true)
        start("1")
        val first = output()
        assertThat(first.write(audio(), 1, 0L)).isFalse()
        now += 100
        first.flush()
        first.release() // Media3 releases the output on a flush and builds the next song a new one

        start("2")
        val second = output()
        assertThat(second.write(audio(), 1, 0L)).isTrue()
        assertThat(stages.last().factor).isEqualTo(TuningMath.factor(432f, 4f))
        assertThat(track.writtenFrames).isEqualTo(1_024L)
    }

    @Test fun `a gapless join is never held back`() {
        known["1"] = SongReading.Known(10f, settled = true)
        known["2"] = SongReading.None(coming = true)
        start("1")
        val out = output()
        repeat(10) { assertThat(out.write(audio(), 1, 0L)).isTrue() }
        track.playedFrames = 2_000 // the listener is still hearing song 1

        join("2")
        assertThat(out.write(audio(), 1, 0L)).isTrue() // straight on: the first frame follows the last
        assertThat(stages).hasSize(2)
        assertThat(stages[1].factor).isEqualTo(TuningMath.factor(432f, 0f))
    }

    @Test fun `the next song after the player ran dry (its stream was found late) may wait like a start`() {
        known["1"] = SongReading.Known(10f, settled = true)
        known["2"] = SongReading.None(coming = true)
        start("1")
        val out = output()
        repeat(10) { assertThat(out.write(audio(), 1, 0L)).isTrue() }
        track.playedFrames = track.writtenFrames // everything handed over has been played: silence

        join("2")
        assertThat(out.write(audio(), 1, 0L)).isFalse()
        known["2"] = SongReading.Known(-20f, settled = false)
        assertThat(out.write(audio(), 1, 0L)).isTrue()
        assertThat(stages[1].factor).isEqualTo(TuningMath.factor(432f, -20f))
    }

    @Test fun `at standard pitch nothing is asked and nothing waits`() {
        hz = 440f
        known["1"] = SongReading.None(coming = true)
        start("1")
        assertThat(output().write(audio(), 1, 0L)).isTrue()
        assertThat(session.shift.held).isNull()
        assertThat(stages).isEmpty()
    }
}
