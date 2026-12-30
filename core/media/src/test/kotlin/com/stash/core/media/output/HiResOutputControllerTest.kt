package com.stash.core.media.output

import android.content.Context
import android.media.AudioManager
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.prefs.HiResOutputMode
import com.stash.core.data.prefs.HiResOutputPreference
import com.stash.core.data.prefs.TuningPreference
import com.stash.core.media.equalizer.dsp.PitchStage
import com.stash.core.media.tuning.TuningController
import com.stash.core.media.tuning.TuningEngine
import com.stash.core.media.equalizer.EqController
import com.stash.core.media.equalizer.EqDacGate
import com.stash.core.media.equalizer.EqPlan
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.LoudnessController
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.SongVolumes
import com.stash.core.media.equalizer.dsp.FixedDelayFakeStage
import com.stash.core.media.equalizer.dsp.FloatDspChain
import com.stash.core.media.equalizer.dsp.PitchStageFactory
import com.stash.core.media.output.HiResOutputController.Companion.RELEASE_GRACE_MS
import com.stash.core.media.output.usb.ExclusiveDac
import com.stash.core.media.output.usb.ExclusiveMiss
import com.stash.core.media.output.usb.FakeHost
import com.stash.core.media.output.usb.FakeLevels
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * What the controller publishes: only the main playback's streams, and only
 * while one exists. The search preview used to become the "audible" output
 * (its path on the sheet, a bit-perfect DAC retuned to its rate) and a
 * released stream's path stayed up for good, holding crossfade off.
 *
 * Plain JVM: Build.VERSION.SDK_INT reads 0 here, so no mixer preference is
 * ever applied, which keeps these tests about publishing alone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HiResOutputControllerTest {

    private val dispatcher = StandardTestDispatcher()
    private val audioManager = mockk<AudioManager>(relaxed = true)
    private val context = mockk<Context> {
        every { getSystemService(AudioManager::class.java) } returns audioManager
    }
    private val preference = object : HiResOutputPreference {
        override val mode = MutableStateFlow(HiResOutputMode.BIT_PERFECT)
        override suspend fun setMode(mode: HiResOutputMode) {
            this.mode.value = mode
        }
    }
    private val eq = mockk<EqController> {
        every { state } returns MutableStateFlow(EqState())
        every { heard } returns MutableStateFlow(EqState())
        every { plan } returns MutableStateFlow(EqPlan.OFF)
        every { keepsBitPerfect } returns MutableStateFlow(false)
    }
    private val dacGate = mockk<EqDacGate>(relaxed = true)
    private val songVolume = MutableStateFlow(0f)
    private val songVolumes = mockk<SongVolumes> { every { playing } returns songVolume }
    private val loudness = mockk<LoudnessController> { every { state } returns MutableStateFlow(LoudnessState()) }
    private val tuningPreference = object : TuningPreference {
        override val referenceHz = MutableStateFlow(440f)
        override suspend fun setReferenceHz(hz: Float) {
            referenceHz.value = hz
        }
    }
    private var stageBuilds = true
    private val engine = object : TuningEngine {
        override val available = true
        override fun newStage(sampleRate: Int, channels: Int): PitchStage? =
            if (stageBuilds) FixedDelayFakeStage(channels, 8) else null
    }
    private val host = FakeHost()
    private val exclusive = ExclusiveDac(host, FakeLevels(), { host.now }, CoroutineScope(dispatcher), ownThread = false)
    private lateinit var tuning: TuningController
    private lateinit var controller: HiResOutputController

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        tuning = TuningController(tuningPreference, engine)
        controller = HiResOutputController(context, preference, eq, loudness, tuning, dacGate, exclusive, songVolumes)
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun bitPerfectPlan(): OutputPlan {
        val option = MixerOption(SampleFormat.INT24, 48_000, 2, bitPerfect = true, index = 0)
        return OutputPlan(MixerDecision.Configure(option, SampleFormat.INT24), SampleFormat.INT24, null, Any())
    }

    private fun sharedPlan() =
        OutputPlan(MixerDecision.Shared(MixerDecision.Reason.NOT_USB), SampleFormat.FLOAT, null, null)

    private fun stream(mainPlayback: Boolean, plan: OutputPlan) = StashAudioOutput(
        inner = mockk(relaxed = true),
        inFormat = SampleFormat.FLOAT,
        outFormat = plan.trackFormat,
        channelCount = 2,
        streamSampleRate = 48_000,
        plan = plan,
        dsp = FloatDspChain({ EqPlan.OFF }, { LoudnessState(enabled = false) }, tuning::outputHz, PitchStageFactory(tuning::newStage)),
        controller = controller,
        session = OutputSession(mainPlayback),
        platformAttributes = mockk(relaxed = true),
        bufferTier = 1,
    )

    private fun stashStage() = controller.signalPath.value!!.stages.first { it.title == "Stash" }.detail

    @Test fun `the signal path says when the music is retuned - by the stream, not the setting`() = runTest(dispatcher) {
        runCurrent()
        val song = stream(mainPlayback = true, plan = sharedPlan())
        song.play()
        runCurrent()
        assertThat(stashStage()).startsWith("Untouched")

        tuningPreference.referenceHz.value = 432f
        runCurrent()
        // Chosen, but this stream plays on untuned until its rebuild: it isn't called retuned.
        assertThat(stashStage()).startsWith("Untouched")

        val rebuilt = stream(mainPlayback = true, plan = sharedPlan()) // what ExoPlayer builds next
        rebuilt.play()
        runCurrent()
        assertThat(stashStage()).startsWith("Retuned to A = 432 Hz")
    }

    @Test fun `the signal path says when the playing song has a volume of its own`() = runTest(dispatcher) {
        runCurrent()
        stream(mainPlayback = true, plan = sharedPlan()).play()
        songVolume.value = -3f
        runCurrent()
        assertThat(stashStage()).startsWith("Volume for this song")
        songVolume.value = 0f
        runCurrent()
        assertThat(stashStage()).startsWith("Untouched")
    }

    @Test fun `a stream whose stage can't be built is planned and shown untuned`() = runTest(dispatcher) {
        runCurrent()
        tuningPreference.referenceHz.value = 432f
        runCurrent()
        stageBuilds = false
        val song = stream(mainPlayback = true, plan = sharedPlan())
        song.play()
        runCurrent()
        assertThat(stashStage()).startsWith("Untouched")
        assertThat(tuning.stageFailures.value).isEqualTo(1)
        // The next plan for this format leaves tuning out, so bit-perfect is on offer again.
        assertThat(tuning.isRetunedFor(48_000, 2)).isFalse()
    }

    @Test fun `a preview is planned on the shared mixer whatever the mode`() = runTest(dispatcher) {
        runCurrent() // the stored mode (Bit-perfect) arrives
        val plan = controller.prepare(96_000, 2, OutputSession(mainPlayback = false), mockk(relaxed = true))
        assertThat(plan.mixerPath).isEqualTo(MixerPath.SHARED)
        assertThat(plan.trackFormat).isEqualTo(SampleFormat.FLOAT)
        assertThat(plan.device).isNull()
    }

    @Test fun `a preview never becomes the audible output`() = runTest(dispatcher) {
        runCurrent()
        val preview = stream(mainPlayback = false, plan = bitPerfectPlan())
        preview.play()
        runCurrent()
        assertThat(controller.output.value).isNull()
        assertThat(controller.bitPerfectEngaged.value).isFalse()
    }

    @Test fun `a preview played and finished under the paused song leaves its path alone`() = runTest(dispatcher) {
        runCurrent()
        val song = stream(mainPlayback = true, plan = bitPerfectPlan())
        song.play()
        runCurrent()
        val songPath = controller.output.value

        val preview = stream(mainPlayback = false, plan = sharedPlan())
        preview.play()
        preview.release()
        advanceTimeBy(RELEASE_GRACE_MS + 1)
        runCurrent()

        assertThat(controller.output.value).isEqualTo(songPath)
        assertThat(controller.bitPerfectEngaged.value).isTrue()
    }

    @Test fun `a released stream's path is cleared once nothing replaces it`() = runTest(dispatcher) {
        runCurrent()
        val song = stream(mainPlayback = true, plan = bitPerfectPlan())
        song.play()
        runCurrent()
        assertThat(controller.bitPerfectEngaged.value).isTrue()

        song.release()
        runCurrent()
        assertThat(controller.output.value).isNotNull() // still waiting for a successor

        advanceTimeBy(RELEASE_GRACE_MS + 1)
        runCurrent()
        assertThat(controller.output.value).isNull()
        assertThat(controller.bitPerfectEngaged.value).isFalse() // crossfade's hold lets go
        assertThat(controller.signalPath.value).isNull()
    }

    @Test fun `a rebuild's successor takes over without the path going blank`() = runTest(dispatcher) {
        runCurrent()
        val before = stream(mainPlayback = true, plan = bitPerfectPlan())
        before.play()
        runCurrent()

        before.release()
        stream(mainPlayback = true, plan = sharedPlan()).play()
        advanceTimeBy(RELEASE_GRACE_MS + 1)
        runCurrent()

        assertThat(controller.output.value?.mixer).isEqualTo(MixerPath.SHARED)
    }

    @Test fun `a crossfade handed back shows the outgoing song again at once`() = runTest(dispatcher) {
        runCurrent()
        val outgoing = stream(mainPlayback = true, plan = bitPerfectPlan())
        outgoing.play()
        val incoming = stream(mainPlayback = true, plan = sharedPlan())
        incoming.play() // the fade starts: the incoming is the audible stream
        assertThat(controller.output.value?.mixer).isEqualTo(MixerPath.SHARED)

        incoming.release() // fade handed back (a queue edit mid-fade): the outgoing plays on
        assertThat(controller.output.value?.mixer).isEqualTo(MixerPath.BIT_PERFECT)
        advanceTimeBy(RELEASE_GRACE_MS + 1)
        runCurrent()
        assertThat(controller.output.value?.mixer).isEqualTo(MixerPath.BIT_PERFECT)
    }

    @Test fun `a paused stream is not taken for the audible one`() = runTest(dispatcher) {
        runCurrent()
        val paused = stream(mainPlayback = true, plan = bitPerfectPlan())
        paused.play()
        paused.pause()
        val current = stream(mainPlayback = true, plan = sharedPlan())
        current.play()

        current.release()
        advanceTimeBy(RELEASE_GRACE_MS + 1)
        runCurrent()
        assertThat(controller.output.value).isNull()
    }

    @Test fun `an earlier release never cuts a later stream's grace short`() = runTest(dispatcher) {
        runCurrent()
        val first = stream(mainPlayback = true, plan = bitPerfectPlan())
        first.play()
        first.release() // t = 0: its clear is due at RELEASE_GRACE_MS

        advanceTimeBy(RELEASE_GRACE_MS / 2)
        val second = stream(mainPlayback = true, plan = sharedPlan())
        second.play()
        second.release() // its clear is due half a grace later than the first one

        advanceTimeBy(RELEASE_GRACE_MS / 2 + 1)
        runCurrent()
        assertThat(controller.output.value?.mixer).isEqualTo(MixerPath.SHARED) // the first clear stood down

        advanceTimeBy(RELEASE_GRACE_MS / 2)
        runCurrent()
        assertThat(controller.output.value).isNull()
    }

    // ---- Stash's own USB driver ------------------------------------------------------------------------------

    private val music = mockk<android.media.AudioAttributes>(relaxed = true) {
        every { usage } returns android.media.AudioAttributes.USAGE_MEDIA
    }

    private fun plan(session: OutputSession = OutputSession(mainPlayback = true)) = controller.prepare(44_100, 2, session, music)

    /** An AudioTrack that takes whatever it is given. */
    private fun track() = mockk<androidx.media3.exoplayer.audio.AudioOutput>(relaxed = true) {
        every { write(any(), any(), any()) } answers { firstArg<java.nio.ByteBuffer>().run { position(limit()) }; true }
    }

    /** The stream the player would get for [plan] where Android plays it, to be heard on [track]. */
    private fun on(track: androidx.media3.exoplayer.audio.AudioOutput, plan: OutputPlan = plan(), mainPlayback: Boolean = true): StashAudioOutput {
        check(!plan.exclusive)
        return StashAudioOutput(
            inner = track, inFormat = SampleFormat.FLOAT, outFormat = plan.trackFormat, channelCount = 2,
            streamSampleRate = 44_100, plan = plan,
            dsp = FloatDspChain({ EqPlan.OFF }, { LoudnessState(enabled = false) }, tuning::outputHz, PitchStageFactory(tuning::newStage)),
            controller = controller, session = OutputSession(mainPlayback), platformAttributes = music, bufferTier = 1,
        )
    }

    /** The stream the player would get for [plan], on the fake DAC where the plan says so. */
    private fun streamFor(plan: OutputPlan, session: OutputSession = OutputSession(mainPlayback = true)): StashAudioOutput {
        val inner = (plan.decision as? MixerDecision.Exclusive)?.let { exclusive.stream(it, 0) } ?: track()
        return StashAudioOutput(
            inner = inner, inFormat = SampleFormat.FLOAT, outFormat = plan.trackFormat, channelCount = 2,
            streamSampleRate = 44_100, plan = plan,
            dsp = FloatDspChain({ EqPlan.OFF }, { LoudnessState(enabled = false) }, tuning::outputHz, PitchStageFactory(tuning::newStage)),
            controller = controller, session = session, platformAttributes = music, bufferTier = 1,
        )
    }

    private fun floats(value: Float, frames: Int = 4_410): java.nio.ByteBuffer =
        java.nio.ByteBuffer.allocateDirect(frames * 8).order(java.nio.ByteOrder.nativeOrder())
            .also { b -> repeat(frames * 2) { b.putFloat(value) } }.also { it.flip() }

    private fun kotlinx.coroutines.test.TestScope.choose(mode: HiResOutputMode) {
        preference.mode.value = mode
        runCurrent()
    }

    @Test fun `the driver plays the song at its own rate and the path says so`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        val plan = plan()
        assertThat(plan.exclusive).isTrue()
        assertThat(plan.trackFormat).isEqualTo(SampleFormat.INT24)
        val song = streamFor(plan)
        assertThat(controller.crossfadeHeld.value).isFalse()
        song.play()
        song.write(floats(0.5f), 1, 0)
        exclusive.runPending()
        repeat(40) { exclusive.step() }
        runCurrent()
        assertThat(host.dac.format).isEqualTo(44_100 to 24)
        // 0.5 in 24 bits, little-endian: not one bit of it changed.
        assertThat(host.dac.heard.toByteArray().take(6).map { it.toInt() }).containsExactly(0, 0, 64, 0, 0, 64).inOrder()
        assertThat(controller.crossfadeHeld.value).isTrue()
        assertThat(controller.bitPerfectEngaged.value).isFalse() // the EQ is not bypassed
        val driver = controller.signalPath.value!!.stages.first { it.title == SignalPathExplainer.DRIVER_TITLE }
        assertThat(driver.detail).startsWith("44.1 kHz / 24-bit, past Android's mixer")
        assertThat(controller.signalPath.value!!.deviceName).isEqualTo("JA11")
    }

    @Test fun `the player's own volume is done here - no one else would`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        val song = streamFor(plan())
        song.setVolume(0f)
        song.flush()
        val again = streamFor(plan())
        again.setVolume(0f)
        again.play()
        again.write(floats(0.5f), 1, 0)
        exclusive.runPending()
        repeat(40) { exclusive.step() }
        val heard = host.dac.heard.toByteArray()
        assertThat(heard.size).isGreaterThan(20_000)
        assertThat(heard.takeLast(600).all { it.toInt() in -1..1 }).isTrue()
    }

    @Test fun `once Stash has the DAC, Android not listing it changes nothing`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        val song = streamFor(plan())
        song.play()
        exclusive.runPending()
        assertThat(host.androidLists).isFalse()
        assertThat(plan().key).isEqualTo(song.plan.key)
    }

    @Test fun `music that does not go to the DAC is left alone`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        host.androidLists = false
        host.elsewhere = true
        assertThat(plan().exclusive).isFalse()
        assertThat(plan().exclusiveMiss).isNull()
        // Plugged in, and music would come out of the phone: Android never got it back.
        host.elsewhere = false
        assertThat(plan().exclusive).isTrue()
    }

    @Test fun `only the chosen mode uses the driver, and only for the main playback`() = runTest(dispatcher) {
        for (mode in HiResOutputMode.entries - HiResOutputMode.EXCLUSIVE) {
            choose(mode)
            assertThat(plan().exclusive).isFalse()
        }
        choose(HiResOutputMode.EXCLUSIVE)
        assertThat(plan(OutputSession(mainPlayback = false)).exclusive).isFalse()
    }

    @Test fun `what the driver can't play goes through Android, with the reason`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        assertThat(plan(OutputSession(mainPlayback = true).apply { speed = 1.5f }).exclusiveMiss).isEqualTo(ExclusiveMiss.SPEED)
        controller.setBitPerfectHeld(true)
        assertThat(plan().exclusiveMiss).isEqualTo(ExclusiveMiss.LISTEN_TOGETHER)
        controller.setBitPerfectHeld(false)
        host.declared = host.declared.map { it.copy(rates = listOf(48_000)) }
        exclusive.forgetRefusals()
        assertThat(plan().exclusiveMiss).isEqualTo(ExclusiveMiss.RATE_NOT_ON_DAC)
    }

    /** It used to start through Android, at that one's volume, and to jump to the DAC's with the yes. */
    @Test fun `a song that starts without permission waits for the answer, and moves over on yes before it is heard`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        host.permitted = false
        for (filled in listOf(true, false)) { // whether the player had anything to fill its output with before it starts
            val track = track()
            val song = on(track)
            if (filled) song.write(floats(0.1f), 1, 0)
            assertThat(host.events).isEmpty()
            song.play()
            assertThat(host.events).containsExactly("ask")
            repeat(4) {
                assertThat(song.write(floats(0.1f), 1, 0)).isFalse()
                assertThat(song.positionUs).isEqualTo(0)
                host.now += 5_000
            }
            host.permitted = true
            host.question!!(true)
            song.positionUs // the player asks for that as well as writing, in any order
            if (!filled) assertThat(song.write(floats(0.1f), 1, 0)).isTrue() // it only recovers once something was written
            val failure = org.junit.Assert.assertThrows(androidx.media3.exoplayer.audio.AudioOutput.WriteException::class.java) {
                song.write(floats(0.1f), 1, 0)
            }
            assertThat(failure.isRecoverable).isTrue()
            assertThat(plan().exclusive).isTrue()
            // Until the player has built the next output:
            song.positionUs
            assertThat(song.write(floats(0.1f), 1, 0)).isFalse()
            song.release()
            io.mockk.verify(exactly = 0) { track.play() }

            exclusive.forgetRefusals()
            host.permitted = false
            host.events.clear()
        }
    }

    @Test fun `after a no, or without any answer, the song that waited plays through Android`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        host.permitted = false
        for (no in listOf(true, false)) {
            exclusive.forgetRefusals()
            val track = track()
            val song = on(track)
            song.play()
            assertThat(song.write(floats(0.1f), 1, 0)).isFalse()
            io.mockk.verify(exactly = 0) { track.play() }
            if (no) host.question!!(false) else host.now += ExclusiveDac.ANSWER_MS
            assertThat(song.write(floats(0.1f), 1, 0)).isTrue()
            io.mockk.verify(exactly = 1) { track.play() }
            // The next one doesn't wait: nobody is asked twice.
            val next = track()
            on(next).play()
            io.mockk.verify(exactly = 1) { next.play() }
            song.release()
        }
        assertThat(host.events).containsExactly("ask", "ask")
    }

    @Test fun `with the phone locked nobody can answer, and the song plays at once`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        host.permitted = false
        host.screenOn = false
        val track = track()
        on(track).play()
        assertThat(host.events).containsExactly("ask")
        io.mockk.verify(exactly = 1) { track.play() }
    }

    @Test fun `chosen under a playing song, the song falls silent for the question and goes on from where it was`() = runTest(dispatcher) {
        choose(HiResOutputMode.STANDARD)
        val track = track()
        val song = on(track)
        song.play()
        assertThat(song.write(floats(0.1f), 1, 0)).isTrue()
        every { track.positionUs } returns 2_000_000
        host.permitted = false
        choose(HiResOutputMode.EXCLUSIVE)
        assertThat(host.events).containsExactly("ask")
        repeat(3) {
            assertThat(song.write(floats(0.1f), 1, 0)).isFalse()
            assertThat(song.positionUs).isEqualTo(2_000_000)
        }
        io.mockk.verify(exactly = 1) { track.pause() }
        io.mockk.verify(exactly = 1) { track.play() }
        host.question!!(false)
        assertThat(song.write(floats(0.1f), 1, 0)).isTrue()
        io.mockk.verify(exactly = 2) { track.play() }

        // A song whose end is already with Android plays out.
        song.stop()
        exclusive.forgetRefusals()
        controller.onSpeedChanged(song)
        assertThat(host.events).hasSize(2)
        song.positionUs
        io.mockk.verify(exactly = 1) { track.pause() }
    }

    @Test fun `pulled out while Android asks, the song does not go on over the phone's speaker`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        host.permitted = false
        val track = track()
        val song = on(track)
        song.write(floats(0.1f), 1, 0)
        song.play()
        host.unplug()
        song.requestReplan() // the outputs changed: planned again
        repeat(3) {
            song.positionUs
            assertThat(song.write(floats(0.1f), 1, 0)).isFalse()
        }
        host.question!!(false)
        assertThat(song.write(floats(0.1f), 1, 0)).isFalse()
        io.mockk.verify(exactly = 0) { track.play() }
        song.pause()
        song.play() // the listener's doing
        org.junit.Assert.assertThrows(androidx.media3.exoplayer.audio.AudioOutput.WriteException::class.java) {
            song.write(floats(0.1f), 1, 0)
        }
    }

    @Test fun `a preview waits for no answer`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        host.permitted = false
        on(track()).play()
        assertThat(exclusive.asking()).isTrue()
        val track = track()
        on(track, sharedPlan(), mainPlayback = false).play()
        io.mockk.verify(exactly = 1) { track.play() }
    }

    @Test fun `nobody is asked for a DAC that is not going to be used`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        host.permitted = false
        val fast = OutputSession(mainPlayback = true).apply { speed = 1.5f }
        assertThat(plan(fast).exclusiveMiss).isEqualTo(ExclusiveMiss.SPEED)
        controller.setBitPerfectHeld(true)
        val track = track()
        val plan = plan()
        assertThat(plan.exclusiveMiss).isEqualTo(ExclusiveMiss.LISTEN_TOGETHER)
        val song = on(track, plan)
        song.play()
        io.mockk.verify(exactly = 1) { track.play() }
        assertThat(host.events).isEmpty()
        controller.setBitPerfectHeld(false) // the session is over, the song plays on
        assertThat(host.events).containsExactly("ask")
    }

    /** DefaultAudioSink reads the speed back from the output it has and takes that over to the next one. */
    @Test fun `a speed set on the driver's stream is read back, and has the song go on through Android`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        val session = OutputSession(mainPlayback = true)
        val song = streamFor(plan(session), session)
        song.play()
        song.setPlaybackParameters(androidx.media3.common.PlaybackParameters(1.5f))
        assertThat(song.playbackParameters.speed).isEqualTo(1.5f)
        assertThat(plan(session).exclusiveMiss).isEqualTo(ExclusiveMiss.SPEED)
        song.setPlaybackParameters(androidx.media3.common.PlaybackParameters.DEFAULT)
        assertThat(plan(session).exclusive).isTrue()
    }

    /** Plays through the driver until the DAC is pulled out, and what followed from that is over. */
    private fun kotlinx.coroutines.test.TestScope.playUntilUnplugged() {
        choose(HiResOutputMode.EXCLUSIVE)
        val song = streamFor(plan())
        song.play()
        song.write(floats(0.1f), 1, 0)
        exclusive.runPending()
        repeat(40) { exclusive.step() }
        host.unplug()
        exclusive.step()
        host.now += ExclusiveDac.PAUSE_MS + 1
        exclusive.step()
        assertThat(exclusive.returning()).isFalse()
        assertThat(host.capped).isEmpty() // Android's volume is the speaker's now
    }

    @Test fun `a DAC plugged in again has its volume with Android settled before another app plays on it`() = runTest(dispatcher) {
        playUntilUnplugged()
        host.plugIn()
        host.elsewhere = true // Android lists it first and sends its music there a moment later
        val devices = io.mockk.slot<android.media.AudioDeviceCallback>()
        io.mockk.verify { audioManager.registerAudioDeviceCallback(capture(devices), any()) }
        devices.captured.onAudioDevicesAdded(emptyArray())
        runCurrent()
        assertThat(host.capped).isEmpty()
        host.elsewhere = false
        testScheduler.advanceTimeBy(ExclusiveDac.ROUTE_MS)
        runCurrent()
        assertThat(host.capped).hasSize(1)
        devices.captured.onAudioDevicesAdded(emptyArray())
        assertThat(host.capped).hasSize(1) // once: what the listener does from here is theirs
    }

    @Test fun `an ordinary stream of Stash's starts at a settled volume, whether word of the DAC has come or not`() = runTest(dispatcher) {
        playUntilUnplugged()
        host.plugIn()
        host.permitted = false
        val plan = plan()
        assertThat(plan.exclusive).isFalse()
        var settled = -1
        val track = track()
        every { track.play() } answers { settled = host.capped.size }
        val song = on(track, plan)
        host.volumeUnknown = true // Android's sound service is only just starting again
        song.play()
        host.volumeUnknown = false
        assertThat(host.capped).isEmpty()
        host.question!!(false)
        song.positionUs
        assertThat(settled).isEqualTo(1)
    }

    @Test fun `leaving the mode gives the DAC back, and the next stream waits for it instead of playing on the speaker`() =
        runTest(dispatcher) {
            choose(HiResOutputMode.EXCLUSIVE)
            val song = streamFor(plan())
            song.play()
            song.write(floats(0.1f), 1, 0)
            exclusive.runPending()
            choose(HiResOutputMode.STANDARD)
            exclusive.runPending()
            assertThat(host.dac.closed).isTrue()

            val track = track()
            val plan = plan()
            val next = StashAudioOutput(
                inner = track, inFormat = SampleFormat.FLOAT, outFormat = plan.trackFormat, channelCount = 2,
                streamSampleRate = 44_100, plan = plan,
                dsp = FloatDspChain({ EqPlan.OFF }, { LoudnessState(enabled = false) }, tuning::outputHz, PitchStageFactory(tuning::newStage)),
                controller = controller, session = OutputSession(mainPlayback = true), platformAttributes = music, bufferTier = 1,
            )
            next.play()
            assertThat(next.write(floats(0.1f), 1, 0)).isFalse()
            io.mockk.verify(exactly = 0) { track.play() }
            host.androidLists = true
            host.now += ExclusiveDac.SETTLE_MS
            assertThat(next.write(floats(0.1f), 1, 0)).isFalse()
            assertThat(host.capped).isEmpty()
            exclusive.step()
            assertThat(host.capped).hasSize(1) // Android's volume first, then the song
            assertThat(next.write(floats(0.1f), 1, 0)).isTrue()
            io.mockk.verify(exactly = 1) { track.play() }
        }

    @Test fun `a stream that ended while it waited for the DAC still plays its end`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        val before = streamFor(plan())
        before.play()
        exclusive.runPending()
        choose(HiResOutputMode.STANDARD)
        val track = mockk<androidx.media3.exoplayer.audio.AudioOutput>(relaxed = true)
        val plan = plan()
        val next = StashAudioOutput(
            inner = track, inFormat = SampleFormat.FLOAT, outFormat = plan.trackFormat, channelCount = 2,
            streamSampleRate = 44_100, plan = plan,
            dsp = FloatDspChain({ EqPlan.OFF }, { LoudnessState(enabled = false) }, tuning::outputHz, PitchStageFactory(tuning::newStage)),
            controller = controller, session = OutputSession(mainPlayback = true), platformAttributes = music, bufferTier = 1,
        )
        next.play()
        next.stop()
        assertThat(next.positionUs).isEqualTo(0)
        io.mockk.verify(exactly = 0) { track.stop() }
        exclusive.runPending()
        host.androidLists = true
        host.now += ExclusiveDac.SETTLE_MS
        exclusive.step()
        next.positionUs
        io.mockk.verifyOrder {
            track.play()
            track.stop()
        }
    }

    @Test fun `a stream waiting for a DAC that never arrives stays silent until it is played again`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        streamFor(plan()).play()
        exclusive.runPending()
        val track = track()
        val plan = OutputPlan(MixerDecision.Shared(MixerDecision.Reason.NOT_MAIN_PLAYBACK), SampleFormat.FLOAT, null, null)
        val preview = StashAudioOutput(
            inner = track, inFormat = SampleFormat.FLOAT, outFormat = plan.trackFormat, channelCount = 2,
            streamSampleRate = 44_100, plan = plan,
            dsp = FloatDspChain({ EqPlan.OFF }, { LoudnessState(enabled = false) }, tuning::outputHz, PitchStageFactory(tuning::newStage)),
            controller = controller, session = OutputSession(mainPlayback = false), platformAttributes = music, bufferTier = 1,
        )
        preview.play()
        exclusive.runPending()
        host.plugged = null
        exclusive.step()
        host.now += ExclusiveDac.PAUSE_MS + 1
        exclusive.step()
        assertThat(exclusive.returning()).isFalse()
        assertThat(preview.write(floats(0.1f), 1, 0)).isFalse()
        assertThat(preview.positionUs).isEqualTo(0)
        io.mockk.verify(exactly = 0) { track.play() }
        preview.pause()
        preview.play() // the listener, who has seen it stop
        io.mockk.verify(exactly = 1) { track.play() }
        assertThat(preview.write(floats(0.1f), 1, 0)).isTrue()
    }

    @Test fun `the DAC lost at a song's very start is a rebuild, not an error that stops it`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        host.missing += setOf(44_100 to 24, 44_100 to 16) // only the open DAC knows
        val song = streamFor(plan())
        song.play()
        exclusive.runPending()
        // A write of the player's goes through in several pieces: a failure inside the first one would be final.
        assertThat(song.write(floats(0.1f, frames = 12_000), 1, 0)).isTrue()
        val failure = org.junit.Assert.assertThrows(androidx.media3.exoplayer.audio.AudioOutput.WriteException::class.java) {
            song.write(floats(0.1f, frames = 12_000), 1, 0)
        }
        assertThat(failure.isRecoverable).isTrue()
        assertThat(plan().exclusiveMiss).isEqualTo(ExclusiveMiss.RATE_NOT_ON_DAC)
    }

    @Test fun `a preview gets the DAC back from the driver too`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        streamFor(plan()).play()
        exclusive.runPending()
        stream(mainPlayback = false, plan = sharedPlan()).play()
        exclusive.runPending()
        assertThat(host.dac.closed).isTrue()
    }

    @Test fun `the service's end gives the DAC back`() = runTest(dispatcher) {
        choose(HiResOutputMode.EXCLUSIVE)
        streamFor(plan()).play()
        exclusive.runPending()
        controller.releaseAll()
        exclusive.runPending()
        assertThat(host.dac.closed).isTrue()
    }
}
