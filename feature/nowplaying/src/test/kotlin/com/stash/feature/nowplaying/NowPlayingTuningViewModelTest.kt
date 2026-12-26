package com.stash.feature.nowplaying

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.audio.SongTunings
import com.stash.core.media.PlayerRepository
import com.stash.core.media.tuning.TuningController
import com.stash.core.media.tuning.TuningMonitor
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
import com.stash.core.model.tuning.SongTuning
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** The line about the playing song, and "Measure again". */
@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingTuningViewModelTest {

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    private val reference = MutableStateFlow(432f)
    private val state = MutableStateFlow(PlayerState())
    private val tunings = mutableMapOf<Long, MutableStateFlow<SongTuning>>()

    private val output = MutableStateFlow<TuningMonitor.Reading?>(null)
    private val held = MutableStateFlow<TuningController.HeldShift?>(null)
    private val tuning: TuningController = mockk(relaxed = true) {
        every { effectiveHz } returns reference
        every { outputReading } returns output
        every { heldShift } returns held
        every { available } returns true
    }
    private val player: PlayerRepository = mockk(relaxed = true) { every { playerState } returns state }
    private val songTunings: SongTunings = mockk {
        every { observe(any()) } answers { tunings.getOrPut(firstArg()) { MutableStateFlow(SongTuning.NotMeasured) } }
    }

    private fun song(id: Long, file: String? = "/music/$id.flac") = Track(id = id, title = "Song $id", artist = "Artist", filePath = file)

    private fun vm() = NowPlayingTuningViewModel(tuning, player, songTunings)

    // ── the rule ────────────────────────────────────────────────────────

    @Test fun `retuned, a measured song says where it was and how far it moved`() {
        val line = SongTuningLine.of(432f, SongTuning.Measured(7.85f)) as SongTuningLine.Shifted
        assertThat(line.songHz).isWithin(0.01).of(442.0)
        assertThat(line.cents).isWithin(0.01).of(39.62)
        assertThat(line.lower).isTrue()
    }

    @Test fun `a song under the reference moves up`() {
        val line = SongTuningLine.of(432f, SongTuning.Measured(-45.2f)) as SongTuningLine.Shifted
        assertThat(line.lower).isFalse()
        assertThat(line.cents).isWithin(0.01).of(13.43)
    }

    @Test fun `a song within half a cent of the reference is already there`() {
        assertThat(SongTuningLine.of(432f, SongTuning.Measured(-31.5f))).isEqualTo(SongTuningLine.AlreadyThere(432f))
        assertThat(SongTuningLine.of(432f, SongTuning.Measured(-31.0f))).isInstanceOf(SongTuningLine.Shifted::class.java)
    }

    @Test fun `retuned, a song with no reading says it was shifted as a standard recording`() {
        assertThat(SongTuningLine.of(432f, SongTuning.NoPitch)).isEqualTo(SongTuningLine.NoPitch)
        assertThat(SongTuningLine.of(432f, SongTuning.NotMeasured)).isEqualTo(SongTuningLine.NotMeasured)
    }

    @Test fun `at standard only a measured song has a line, and nothing is shifted`() {
        val line = SongTuningLine.of(440f, SongTuning.Measured(21.7f)) as SongTuningLine.RecordedAt
        assertThat(line.songHz).isWithin(0.01).of(445.55)
        assertThat(SongTuningLine.of(440f, SongTuning.NoPitch)).isEqualTo(SongTuningLine.None)
        assertThat(SongTuningLine.of(440f, SongTuning.NotMeasured)).isEqualTo(SongTuningLine.None)
    }

    @Test fun `the output's line is the pitch it landed on, and whether that's the reference`() {
        val on = OutputTuningLine.of(432f, TuningMonitor.Reading(cents = -31.4, confidence = 1.0, seconds = 12.0))!!
        assertThat(on.hz).isWithin(0.02).of(432.09)
        assertThat(on.onTarget).isTrue()

        val off = OutputTuningLine.of(432f, TuningMonitor.Reading(cents = -20.0, confidence = 1.0, seconds = 12.0))!!
        assertThat(off.offCents).isWithin(0.01).of(11.77)
        assertThat(off.onTarget).isFalse()
    }

    @Test fun `no output line at standard, before a reading, or for output with nothing to read`() {
        val reading = TuningMonitor.Reading(cents = -31.4, confidence = 1.0, seconds = 12.0)
        assertThat(OutputTuningLine.of(440f, reading)).isNull()
        assertThat(OutputTuningLine.of(432f, null)).isNull()
        assertThat(OutputTuningLine.of(432f, reading.copy(confidence = 0.1))).isNull()
    }

    // ── the view model ──────────────────────────────────────────────────

    @Test fun `a play that began without a reading says so to its end, though the reading has landed since`() = runTest(UnconfinedTestDispatcher()) {
        val vm = vm()
        backgroundScope.launch { vm.songLine.collect() }
        state.value = PlayerState(currentTrack = song(1))
        held.value = TuningController.HeldShift(key = "1", cents = 0f, measured = false) // started as a standard recording

        tunings.getValue(1L).value = SongTuning.Measured(7.85f) // measured while it plays: for the next play
        assertThat(vm.songLine.value).isEqualTo(SongTuningLine.NotMeasured)

        held.value = TuningController.HeldShift(key = "1", cents = 7.85f, measured = true) // played again
        val line = vm.songLine.value as SongTuningLine.Shifted
        assertThat(line.songHz).isWithin(0.01).of(442.0)
    }

    @Test fun `the line says what this play is shifted by, not what was learnt after it began`() {
        val row = SongTuning.Measured(7.85f)
        // Another song's play, or none yet: the row speaks.
        assertThat(playedAs(row, null, "1")).isEqualTo(row)
        assertThat(playedAs(row, TuningController.HeldShift("2", 0f, measured = false), "1")).isEqualTo(row)
        // This play started on a piece read ahead of the stream (-17.4), and the row was filled in later.
        assertThat(playedAs(row, TuningController.HeldShift("1", -17.4f, measured = true), "1")).isEqualTo(SongTuning.Measured(-17.4f))
        assertThat(playedAs(SongTuning.NotMeasured, TuningController.HeldShift("1", -17.4f, measured = true), "1"))
            .isEqualTo(SongTuning.Measured(-17.4f))
        // Measured, with nothing to read: that is what it says.
        assertThat(playedAs(SongTuning.NoPitch, TuningController.HeldShift("1", 0f, measured = true), "1")).isEqualTo(SongTuning.NoPitch)
    }

    @Test fun `at standard pitch the line is about the recording alone`() = runTest(UnconfinedTestDispatcher()) {
        reference.value = 440f
        val vm = vm()
        backgroundScope.launch { vm.songLine.collect() }
        state.value = PlayerState(currentTrack = song(1))
        held.value = TuningController.HeldShift(key = "1", cents = 0f, measured = false) // from before Tuning was switched off
        tunings.getValue(1L).value = SongTuning.Measured(7.85f)
        assertThat(vm.songLine.value).isInstanceOf(SongTuningLine.RecordedAt::class.java)
    }

    @Test fun `the output line follows the monitor`() = runTest(UnconfinedTestDispatcher()) {
        val vm = vm()
        backgroundScope.launch { vm.outputLine.collect() }
        assertThat(vm.outputLine.value).isNull()

        output.value = TuningMonitor.Reading(cents = -31.7, confidence = 1.0, seconds = 8.0)
        assertThat(vm.outputLine.value!!.onTarget).isTrue()

        output.value = null // the next song
        assertThat(vm.outputLine.value).isNull()
    }

    @Test fun `the line follows the playing song, its reading and the reference`() = runTest(UnconfinedTestDispatcher()) {
        val vm = vm()
        backgroundScope.launch { vm.songLine.collect() }
        assertThat(vm.songLine.value).isEqualTo(SongTuningLine.NotMeasured) // nothing playing

        state.value = PlayerState(currentTrack = song(1))
        assertThat(vm.songLine.value).isEqualTo(SongTuningLine.NotMeasured)

        tunings.getValue(1L).value = SongTuning.Measured(7.85f) // the reading lands while it plays
        assertThat(vm.songLine.value).isInstanceOf(SongTuningLine.Shifted::class.java)

        reference.value = 440f
        assertThat(vm.songLine.value).isInstanceOf(SongTuningLine.RecordedAt::class.java)

        state.value = PlayerState(currentTrack = song(2))
        assertThat(vm.songLine.value).isEqualTo(SongTuningLine.None)
    }

    @Test fun `measure again is offered only for a song with a file on this phone`() = runTest(UnconfinedTestDispatcher()) {
        val vm = vm()
        backgroundScope.launch { vm.canMeasure.collect() }
        assertThat(vm.canMeasure.value).isFalse()

        state.value = PlayerState(currentTrack = song(1))
        assertThat(vm.canMeasure.value).isTrue()

        state.value = PlayerState(currentTrack = song(2, file = null)) // a stream
        assertThat(vm.canMeasure.value).isFalse()
    }

    @Test fun `measure again measures the playing song, once at a time`() = runTest(UnconfinedTestDispatcher()) {
        val gate = CompletableDeferred<Boolean>()
        coEvery { songTunings.measureAgain(1L) } coAnswers { gate.await() }
        state.value = PlayerState(currentTrack = song(1))
        val vm = vm()

        vm.measureAgain()
        vm.measureAgain() // a second tap while it runs
        assertThat(vm.measuring.value).isTrue()

        gate.complete(true)
        assertThat(vm.measuring.value).isFalse()
        coVerify(exactly = 1) { songTunings.measureAgain(1L) }
    }

    @Test fun `with nothing playing, measure again does nothing`() = runTest(UnconfinedTestDispatcher()) {
        val vm = vm()
        vm.measureAgain()
        assertThat(vm.measuring.value).isFalse()
        coVerify(exactly = 0) { songTunings.measureAgain(any()) }
    }
}
