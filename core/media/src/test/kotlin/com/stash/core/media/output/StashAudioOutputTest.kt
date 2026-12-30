package com.stash.core.media.output

import android.media.AudioDeviceInfo
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.audio.AudioOutput
import com.google.common.truth.Truth.assertThat
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.MeasuredLevel
import com.stash.core.media.equalizer.SongLevelBook
import com.stash.core.media.equalizer.plansOf
import com.stash.core.media.equalizer.dsp.FloatDspChain
import com.stash.core.media.equalizer.dsp.dspActivation
import com.stash.core.model.StatedLevel
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The output stage against a fake platform output: zero-copy passthrough when
 * idle, exact conversion and accounting otherwise, bit-perfect volume handled
 * in software, and replan delivered as a recoverable write error.
 */
class StashAudioOutputTest {

    /** Records what reaches the "AudioTrack"; accepts up to [capacity] bytes per write. */
    private class FakeOutput(var capacity: Int = Int.MAX_VALUE) : AudioOutput {
        val bytes = ByteArrayOutputStream()
        var lastBuffer: ByteBuffer? = null
        var lastVolume = -1f
        var plays = 0
        override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
            lastBuffer = buffer
            val n = minOf(capacity, buffer.remaining())
            repeat(n) { bytes.write(buffer.get().toInt()) }
            return !buffer.hasRemaining()
        }
        override fun play() { plays++ }
        override fun pause() = Unit
        override fun flush() = Unit
        override fun stop() = Unit
        override fun release() = Unit
        override fun setVolume(volume: Float) { lastVolume = volume }
        override fun isOffloadedPlayback() = false
        override fun getAudioSessionId() = 0
        override fun getSampleRate() = 48_000
        override fun getBufferSizeInFrames() = 0L
        override fun getPositionUs() = 0L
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

    private val controller = mockk<HiResOutputController>(relaxed = true) {
        every { activate(any()) } returns true
    }
    private var eq = EqState()
    /** Off: with loudness on, the limiter's delay is in every stream (the EQ tests below bring it themselves). */
    private var loudness = LoudnessState(enabled = false)

    private fun sharedPlan() =
        OutputPlan(MixerDecision.Shared(MixerDecision.Reason.MODE_STANDARD), SampleFormat.FLOAT, null, null)

    private fun bitPerfectPlan(format: SampleFormat): OutputPlan {
        val option = MixerOption(format, 48_000, 2, bitPerfect = true, index = 0)
        return OutputPlan(MixerDecision.Configure(option, format), format, null, Any())
    }

    private fun output(
        inner: FakeOutput,
        inFormat: SampleFormat,
        plan: OutputPlan,
        speed: Float = 1f,
        dsp: FloatDspChain = FloatDspChain(plansOf { eq }, { loudness }),
        session: OutputSession = OutputSession(mainPlayback = true),
    ) = StashAudioOutput(
        inner = inner,
        inFormat = inFormat,
        outFormat = plan.trackFormat,
        channelCount = 2,
        streamSampleRate = 48_000,
        plan = plan,
        dsp = dsp,
        controller = controller,
        session = session.also { it.speed = speed },
        platformAttributes = mockk(relaxed = true),
        bufferTier = TrackBufferSizing.tierFor(speed),
    )

    private fun floats(vararg v: Float): ByteBuffer =
        ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).apply { v.forEach { putFloat(it) }; flip() }

    private fun ByteArrayOutputStream.asBuffer(): ByteBuffer =
        ByteBuffer.wrap(toByteArray()).order(ByteOrder.nativeOrder())

    @Test fun `idle float stream goes to the AudioTrack untouched and uncopied`() {
        val inner = FakeOutput()
        val out = output(inner, SampleFormat.FLOAT, sharedPlan())
        val buf = floats(0.1f, -0.2f, 0.3f, -0.4f)
        assertThat(out.write(buf, 1, 0L)).isTrue()
        assertThat(inner.lastBuffer).isSameInstanceAs(buf)
    }

    @Test fun `16-bit decoder output is widened to float exactly`() {
        val inner = FakeOutput()
        val out = output(inner, SampleFormat.INT16, sharedPlan())
        val buf = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
            .putShort(16384).putShort(-32768).putShort(1).putShort(0).apply { flip() }
        assertThat(out.write(buf, 1, 0L)).isTrue()
        val got = inner.bytes.asBuffer()
        assertThat(got.getFloat(0)).isEqualTo(0.5f)
        assertThat(got.getFloat(4)).isEqualTo(-1f)
        assertThat(got.getFloat(8)).isEqualTo(1f / 32768f)
    }

    @Test fun `active EQ shapes the stream, partial writes keep exact accounting`() {
        eq = EqState(on = true, bands = List(10) { -6.0 }) // a cut: the filters shape it, the limiter's delay comes in
        val inner = FakeOutput(capacity = 12) // 1.5 float frames per call
        val out = output(inner, SampleFormat.FLOAT, sharedPlan())
        val buf = floats(0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f)
        var calls = 0
        while (!out.write(buf, 1, 0L)) {
            calls++
            // never consumes a frame the "AudioTrack" didn't take
            assertThat(buf.position() % 8).isEqualTo(0)
        }
        assertThat(calls).isGreaterThan(0)
        // Every frame the "AudioTrack" took is accounted for: the three written and the delay's silence ahead of them.
        assertThat(inner.bytes.size() % 8).isEqualTo(0)
    }

    @Test fun `bit-perfect at unity volume is the exact integer image of the source`() {
        eq = EqState(on = true, bands = List(10) { 6.0 }) // must be bypassed
        val inner = FakeOutput()
        val out = output(inner, SampleFormat.FLOAT, bitPerfectPlan(SampleFormat.INT24))
        out.setVolume(1f)
        val x = 1234567 / 8388608f
        assertThat(out.write(floats(x, -x), 1, 0L)).isTrue()
        val b = inner.bytes.toByteArray()
        val left = (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8) or (b[2].toInt() shl 16)
        assertThat(left).isEqualTo(1234567)
        assertThat(inner.lastVolume).isEqualTo(1f)
    }

    /** [frames] stereo frames of [value]. */
    private fun frames(frames: Int, value: Float = 0.1f): ByteBuffer = floats(*FloatArray(frames * 2) { value })

    @Test fun `bit-perfect never puts the limiter in - no delay, so the position is the track's`() {
        eq = EqState(on = true, bands = List(10) { 6.0 }) // bypassed: and its limiter with it
        val dsp = FloatDspChain(plansOf { eq }, { loudness })
        val out = output(FakeOutput(), SampleFormat.FLOAT, bitPerfectPlan(SampleFormat.INT24), dsp = dsp)
        repeat(20) { out.write(frames(480), 1, 0L) }
        assertThat(dsp.latencyFrames).isEqualTo(0)
    }

    @Test fun `the EQ on from a stream's first frame - the limiter's delay is in at once, counted, and played out at the end`() {
        eq = EqState(on = true, bands = listOf(3.0) + List(9) { 0.0 })
        val dsp = FloatDspChain(plansOf { eq }, { loudness })
        val inner = FakeOutput()
        val out = output(inner, SampleFormat.FLOAT, sharedPlan(), dsp = dsp)
        val written = 10 * 480
        repeat(10) { out.write(frames(480), 1, 0L) }
        val lag = dsp.latencyFrames
        assertThat(lag).isGreaterThan(0)
        val got = inner.bytes.asBuffer()
        for (f in 0 until lag) assertThat(got.getFloat(f * 8)).isEqualTo(0f) // its delay of silence first
        assertThat(got.getFloat(lag * 8)).isNotEqualTo(0f)
        // End of stream: the frames still in the look-ahead come out, so every frame written is heard.
        out.stop()
        assertThat(inner.bytes.size()).isEqualTo((written + lag) * 8)
    }

    @Test fun `the EQ switched on under a playing stream - its delay comes in once, by a fade, and every frame is still played`() {
        val dsp = FloatDspChain(plansOf { eq }, { loudness })
        val inner = FakeOutput()
        val out = output(inner, SampleFormat.FLOAT, sharedPlan(), dsp = dsp)
        repeat(10) { out.write(frames(480), 1, 0L) } // the stream is playing, untouched
        assertThat(dsp.latencyFrames).isEqualTo(0)
        eq = EqState(on = true, bands = listOf(3.0) + List(9) { 0.0 })
        val lags = ArrayList<Int>()
        repeat(100) {
            out.write(frames(480), 1, 0L)
            lags += dsp.latencyFrames
        }
        // The position steps back by the look-ahead (5 ms) once, at the change: no slide, nothing after.
        assertThat(dsp.latencyFrames).isGreaterThan(0)
        assertThat(lags.distinct()).containsExactly(dsp.latencyFrames)
        // End of stream: what the look-ahead holds comes out, so every frame written is heard.
        out.stop()
        assertThat(inner.bytes.size()).isEqualTo((110 * 480 + dsp.latencyFrames) * 8)
    }

    // --- a streamed song, with streams left as they are (LoudnessState.streams off, everyone's default) ---

    /** What services say of their streams: YouTube (no peak), a loud and a quiet Qobuz or Tidal song. */
    private val saidOfStreams = listOf(StatedLevel(-7f), StatedLevel(-8f, peakDbfs = 0.4f), StatedLevel(-24f, peakDbfs = -12f))

    /** A player whose song streams: nobody measured it, and its service says it is [said] loud. */
    private fun streaming(said: StatedLevel) = OutputSession(mainPlayback = true).apply {
        trackGainDb = 0f // what the service sets for a song without a measurement
        level.levels = SongLevelBook { MeasuredLevel(lufs = null, peakDbfs = null) }.also {
            runBlocking { it.read(1) }
            it.heard(1, said)
        }
        songs.onFlush()
        songs.onStreamRead(1_000, "1", fresh = true)
        songs.onOutputStream(1_000)
    }

    /** Loud music up to full scale, where a gain or a limiter at work would show. */
    private val music = FloatArray(20 * 480 * 2).also { val random = java.util.Random(7); for (i in it.indices) it[i] = random.nextFloat() * 2f - 1f }

    /** What reaches the "AudioTrack" of [music], played through a chain that goes by [loudnessNow]. */
    private fun heard(session: OutputSession, loudnessNow: () -> LoudnessState): ByteArray {
        val inner = FakeOutput()
        val out = output(inner, SampleFormat.FLOAT, sharedPlan(), dsp = FloatDspChain(plansOf { eq }, loudnessNow), session = session)
        for (at in music.indices step 960) assertThat(out.write(floats(*music.copyOfRange(at, at + 960)), 1, 0L)).isTrue()
        out.stop()
        return inner.bytes.toByteArray()
    }

    @Test fun `a streamed song reaches the AudioTrack to the bit as in 0_9_129, whatever its service says`() {
        val settings = LoudnessState() // as everyone has them
        assertThat(settings.streams).isFalse()
        // 0.9.129 knew nothing of what a service says: no gain, and the limiter's delay, since normalization is on.
        val before = heard(OutputSession(mainPlayback = true)) { settings }
        val lag = before.size / 8 - music.size / 2
        val samples = ByteBuffer.wrap(before).order(ByteOrder.nativeOrder())
        for (i in music.indices) assertThat(samples.getFloat((lag * 2 + i) * 4)).isEqualTo(music[i]) // late, never changed
        for (said in saidOfStreams) {
            val session = streaming(said)
            assertThat(session.loudness(settings)).isSameInstanceAs(settings)
            assertThat(dspActivation(eq, session.loudness(settings))).isEqualTo(dspActivation(eq, settings))
            assertThat(dspActivation(eq, session.loudness(settings)).any).isFalse()
            assertThat(heard(session) { session.loudness(settings) }).isEqualTo(before)
        }
    }

    @Test fun `with normalization off no stage touches a streamed song, even with the switch for streams on`() {
        for (settings in listOf(LoudnessState(enabled = false), LoudnessState(enabled = false, streams = true))) {
            for (said in saidOfStreams) {
                val session = streaming(said)
                val inner = FakeOutput()
                val dsp = FloatDspChain(plansOf { eq }, { session.loudness(settings) })
                val out = output(inner, SampleFormat.FLOAT, sharedPlan(), dsp = dsp, session = session)
                val buf = floats(0.1f, -0.2f, 1f, -1f)
                assertThat(out.write(buf, 1, 0L)).isTrue()
                assertThat(inner.lastBuffer).isSameInstanceAs(buf)
                assertThat(dsp.latencyFrames).isEqualTo(0)
            }
        }
    }

    @Test fun `with the switch on the same streams are evened out`() {
        val settings = LoudnessState(streams = true)
        val gains = saidOfStreams.map { streaming(it).loudness(settings).currentTrackGainDb }
        assertThat(gains).containsExactly(-7f, -6f, 10f).inOrder()
        val asItIs = heard(OutputSession(mainPlayback = true)) { settings }
        for (said in saidOfStreams) {
            val session = streaming(said)
            assertThat(heard(session) { session.loudness(settings) }).isNotEqualTo(asItIs)
        }
    }

    @Test fun `bit-perfect applies the player's volume itself, keeping the track at unity`() {
        val inner = FakeOutput()
        val out = output(inner, SampleFormat.FLOAT, bitPerfectPlan(SampleFormat.INT32))
        out.setVolume(0.25f)
        assertThat(inner.lastVolume).isEqualTo(1f)
        out.flush() // snaps the ramp to the target
        out.write(floats(0.5f, 0.5f), 1, 0L)
        val v = inner.bytes.asBuffer().getInt(0) / 2147483648.0
        assertThat(v).isWithin(1e-6).of(0.125)
    }

    @Test fun `replan waits for written audio, then fails once as recoverable`() {
        val inner = FakeOutput()
        val out = output(inner, SampleFormat.FLOAT, sharedPlan())
        out.play()
        out.requestReplan()
        // Nothing written yet: a failure now would be fatal, so it waits.
        assertThat(out.write(floats(0f, 0f), 1, 0L)).isTrue()
        val e = assertThrows(AudioOutput.WriteException::class.java) { out.write(floats(0f, 0f), 1, 0L) }
        assertThat(e.isRecoverable).isTrue()
        assertThat(out.write(floats(0f, 0f), 1, 0L)).isTrue() // only once
    }

    @Test fun `after a seek, replan again waits for fresh audio`() {
        // DefaultAudioSink zeroes its written count on flush; a replan thrown
        // before new audio would reach it as non-recoverable (fatal).
        val inner = FakeOutput()
        val out = output(inner, SampleFormat.FLOAT, sharedPlan())
        out.play()
        out.write(floats(0f, 0f), 1, 0L)
        out.flush()
        out.requestReplan()
        assertThat(out.write(floats(0f, 0f), 1, 0L)).isTrue()
        assertThrows(AudioOutput.WriteException::class.java) { out.write(floats(0f, 0f), 1, 0L) }
    }

    @Test fun `replan waits for play - a paused or buffering player only pre-fills`() {
        // ExoPlayer makes a second recoverable error fatal until READY, and play() comes after READY.
        val out = output(FakeOutput(), SampleFormat.FLOAT, sharedPlan())
        out.write(floats(0f, 0f), 1, 0L)
        out.requestReplan()
        repeat(3) { assertThat(out.write(floats(0f, 0f), 1, 0L)).isTrue() } // pre-filling: no rebuild
        out.play()
        assertThrows(AudioOutput.WriteException::class.java) { out.write(floats(0f, 0f), 1, 0L) }
        assertThat(out.write(floats(0f, 0f), 1, 0L)).isFalse() // once
    }

    @Test fun `a paused stream that is to be rebuilt isn't heard first`() {
        // It would be a moment of the song on the output it leaves, at that one's volume.
        val inner = FakeOutput()
        val out = output(inner, SampleFormat.FLOAT, sharedPlan())
        out.write(floats(0f, 0f), 1, 0L)
        out.requestReplan()
        out.play()
        out.positionUs
        assertThrows(AudioOutput.WriteException::class.java) { out.write(floats(0f, 0f), 1, 0L) }
        out.positionUs
        assertThat(inner.plays).isEqualTo(0)
        verify(exactly = 0) { controller.activate(out) }
    }

    @Test fun `it plays what it has where no write follows - its source dried up, or all of the song is in it`() {
        var now = 0L
        val inner = FakeOutput()
        val out = output(inner, SampleFormat.FLOAT, sharedPlan(), session = OutputSession(mainPlayback = true, nowMs = { now }))
        out.write(floats(0f, 0f), 1, 0L)
        out.requestReplan()
        out.play()
        now = 1_000
        out.positionUs
        assertThat(inner.plays).isEqualTo(0)
        now = 1_001
        out.positionUs
        assertThat(inner.plays).isEqualTo(1)
        assertThrows(AudioOutput.WriteException::class.java) { out.write(floats(0f, 0f), 1, 0L) } // now it can be

        val short = FakeOutput()
        val end = output(short, SampleFormat.FLOAT, sharedPlan())
        end.write(floats(0f, 0f), 1, 0L)
        end.requestReplan()
        end.play()
        end.stop()
        end.positionUs
        assertThat(short.plays).isEqualTo(1)
    }

    @Test fun `play activates the stream with the controller`() {
        val out = output(FakeOutput(), SampleFormat.FLOAT, sharedPlan())
        out.play()
        verify { controller.activate(out) }
    }

    @Test fun `Listen Together's speed nudges keep the track`() {
        // Drift correction steers between 0.97x and 1.03x: a rebuild per nudge was a re-seek per nudge.
        val out = output(FakeOutput(), SampleFormat.FLOAT, sharedPlan())
        out.write(floats(0f, 0f), 1, 0L)
        out.setPlaybackParameters(PlaybackParameters(1.03f))
        out.setPlaybackParameters(PlaybackParameters(0.97f))
        out.setPlaybackParameters(PlaybackParameters(1f))
        assertThat(out.write(floats(0f, 0f), 1, 0L)).isTrue() // no replan thrown
        verify(exactly = 3) { controller.onSpeedChanged(out) }
    }

    @Test fun `everyday speeds up to 2x keep the 1x-sized track`() {
        val out = output(FakeOutput(), SampleFormat.FLOAT, sharedPlan())
        out.write(floats(0f, 0f), 1, 0L)
        out.setPlaybackParameters(PlaybackParameters(1.5f))
        out.setPlaybackParameters(PlaybackParameters(2f))
        assertThat(out.write(floats(0f, 0f), 1, 0L)).isTrue()
    }

    @Test fun `a speed past 2x rebuilds the track at the larger size`() {
        val out = output(FakeOutput(), SampleFormat.FLOAT, sharedPlan())
        out.play()
        out.write(floats(0f, 0f), 1, 0L)
        out.setPlaybackParameters(PlaybackParameters(3f))
        val e = assertThrows(AudioOutput.WriteException::class.java) { out.write(floats(0f, 0f), 1, 0L) }
        assertThat(e.isRecoverable).isTrue()
    }

    @Test fun `back from 3x to 1x the doubled track is rebuilt, so the EQ answers quickly again`() {
        val out = output(FakeOutput(), SampleFormat.FLOAT, sharedPlan(), speed = 3f)
        out.play()
        out.write(floats(0f, 0f), 1, 0L)
        out.setPlaybackParameters(PlaybackParameters(4f)) // same tier: kept
        assertThat(out.write(floats(0f, 0f), 1, 0L)).isTrue()
        out.setPlaybackParameters(PlaybackParameters(1f))
        assertThrows(AudioOutput.WriteException::class.java) { out.write(floats(0f, 0f), 1, 0L) }
    }
}
