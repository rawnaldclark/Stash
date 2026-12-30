package com.stash.feature.settings.equalizer

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.library.SongVolumeStore
import com.stash.core.media.PlayerRepository
import com.stash.core.media.cast.BrowserOutputs
import com.stash.core.media.cast.BrowserSession
import com.stash.core.media.cast.CastConnection
import com.stash.core.media.cast.CastDevices
import com.stash.core.media.cast.WebCastRemote
import com.stash.core.media.equalizer.BitPerfectDac
import com.stash.core.media.equalizer.EqController
import com.stash.core.media.equalizer.EqDacGate
import com.stash.core.media.equalizer.EqLooks
import com.stash.core.media.equalizer.EqMigration
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.EqStore
import com.stash.core.media.equalizer.LoudnessController
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.LoudnessStore
import com.stash.core.media.equalizer.SongVolumes
import com.stash.core.media.tidal.TidalApp
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** The Sound sheet's ViewModel on the real EqController and DAC gate (the store mocked): what each control does. */
@OptIn(ExperimentalCoroutinesApi::class)
class SoundViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = mockk<EqStore>(relaxed = true)
    private val migration = mockk<EqMigration>(relaxed = true)
    private val cast = MutableStateFlow<CastConnection>(CastConnection.Disconnected)
    private val castDevices = mockk<CastDevices>(relaxed = true).also { every { it.connection } returns cast }
    private val dac = BitPerfectDac("usb:FiiO KA3", "FiiO KA3")

    private lateinit var controller: EqController
    private lateinit var gate: EqDacGate
    private lateinit var loudness: LoudnessController
    private val loudnessStore = mockk<LoudnessStore>(relaxed = true).also { coEvery { it.read() } returns LoudnessState() }
    private val playerState = MutableStateFlow(PlayerState())
    private val player = mockk<PlayerRepository>(relaxed = true).also { every { it.playerState } returns playerState }
    private val volumeStore = mockk<SongVolumeStore>(relaxed = true).also { every { it.all } returns flowOf(mapOf(7L to -3)) }
    private val browser = MutableStateFlow<BrowserSession?>(null)
    private val browsers = mockk<BrowserOutputs>(relaxed = true).also { every { it.session } returns browser }
    private val tidalPlays = MutableStateFlow(false)
    private val tidalApp = mockk<TidalApp>(relaxed = true).also { every { it.playing } returns tidalPlays }

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        coEvery { store.readDacAnswers() } returns emptyMap()
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private suspend fun TestScope.vm(saved: EqState = EqState()): SoundViewModel {
        coEvery { store.read() } returns saved
        gate = EqDacGate(store)
        controller = EqController(store, migration, gate)
        advanceUntilIdle() // its first read, on the test's Main
        loudness = LoudnessController(loudnessStore)
        val volumes = SongVolumes(volumeStore, mockk(relaxed = true))
        return SoundViewModel(controller, gate, loudness, volumes, player, castDevices, browsers = browsers, tidalApp = tidalApp).also { advanceUntilIdle() }
    }

    @Test fun `a drag sets the band on the half dB, leaves the look, and turns the equalizer on`() = runTest(dispatcher) {
        val vm = vm()
        vm.setBand(3, 2.3)
        advanceUntilIdle()
        val s = vm.uiState.value
        assertThat(s.bands[3]).isEqualTo(2.5)
        assertThat(s.look).isNull()
        assertThat(s.on).isTrue()
        vm.setBand(3, 40.0)
        advanceUntilIdle()
        assertThat(vm.uiState.value.bands[3]).isEqualTo(12.0)
    }

    @Test fun `a look chip sets its bands, keeps Bass and Treble, and Reset goes back to Flat`() = runTest(dispatcher) {
        val vm = vm()
        vm.setTreble(2.0)
        vm.pickLook("warm")
        advanceUntilIdle()
        assertThat(vm.uiState.value.bands).isEqualTo(EqLooks.builtIn("warm")!!.bands)
        assertThat(vm.uiState.value.look).isEqualTo("warm")
        assertThat(vm.uiState.value.treble).isEqualTo(2.0)
        assertThat(vm.uiState.value.on).isTrue()
        vm.reset()
        advanceUntilIdle()
        assertThat(vm.uiState.value.bands).isEqualTo(EqState.FLAT)
        assertThat(vm.uiState.value.treble).isEqualTo(0.0)
        assertThat(vm.uiState.value.look).isEqualTo(EqLooks.FLAT_ID)
    }

    @Test fun `save names a look and chooses it, rename renames it, delete leaves the bands as custom`() = runTest(dispatcher) {
        val vm = vm(EqState(on = true))
        vm.setBand(0, 4.0)
        assertThat(vm.saveLook("   ")).isFalse()
        assertThat(vm.saveLook("  Car  ")).isTrue()
        advanceUntilIdle()
        val saved = vm.uiState.value.savedLooks.single()
        assertThat(saved.name).isEqualTo("Car")
        assertThat(vm.uiState.value.look).isEqualTo(saved.id)
        assertThat(vm.uiState.value.savedLook).isEqualTo(saved)
        vm.renameLook(saved.id, "Late night")
        advanceUntilIdle()
        assertThat(vm.uiState.value.savedLooks.single().name).isEqualTo("Late night")
        vm.deleteLook(saved.id)
        advanceUntilIdle()
        assertThat(vm.uiState.value.savedLooks).isEmpty()
        assertThat(vm.uiState.value.look).isNull()
        assertThat(vm.uiState.value.bands[0]).isEqualTo(4.0)
    }

    @Test fun `twelve saved looks are the most - the thirteenth is refused`() = runTest(dispatcher) {
        val vm = vm(EqState(on = true))
        repeat(EqLooks.MAX_SAVED) {
            vm.setBand(1, it * 0.5 + 0.5)
            assertThat(vm.saveLook("Look $it")).isTrue()
        }
        advanceUntilIdle()
        assertThat(vm.uiState.value.canSave).isFalse()
        vm.setBand(1, -3.0)
        assertThat(vm.saveLook("One more")).isFalse()
    }

    @Test fun `hold to compare is held while pressed and let go on release - never while off or casting`() = runTest(dispatcher) {
        val vm = vm(EqState(on = true, bands = EqLooks.builtIn("bass")!!.bands, look = "bass"))
        vm.setComparing(true)
        advanceUntilIdle()
        assertThat(vm.uiState.value.comparing).isTrue()
        assertThat(controller.comparing.value).isTrue()
        vm.setComparing(false)
        advanceUntilIdle()
        assertThat(vm.uiState.value.comparing).isFalse()

        vm.setOn(false)
        advanceUntilIdle()
        vm.setComparing(true)
        advanceUntilIdle()
        assertThat(controller.comparing.value).isFalse()

        vm.setOn(true)
        cast.value = CastConnection.Connected("Living room TV")
        advanceUntilIdle()
        assertThat(vm.uiState.value.castingTo).isEqualTo("Living room TV")
        vm.setComparing(true)
        advanceUntilIdle()
        assertThat(controller.comparing.value).isFalse()
    }

    @Test fun `a bit-perfect DAC is asked once the equalizer would shape the sound, and its answer is the switch`() = runTest(dispatcher) {
        val vm = vm()
        gate.setDac(dac)
        advanceUntilIdle()
        // Flat and off: nothing to choose between.
        assertThat(vm.askDac.value).isNull()
        assertThat(vm.uiState.value.dac).isEqualTo(dac)
        vm.pickLook("bass")
        advanceUntilIdle()
        // Not asked yet: bit-perfect as before, and the question.
        assertThat(vm.askDac.value).isEqualTo(dac)
        assertThat(vm.uiState.value.on).isFalse()
        vm.answerDac(dac, use = false)
        advanceUntilIdle()
        assertThat(vm.askDac.value).isNull()
        assertThat(vm.uiState.value.on).isFalse()
        // The switch on this DAC is its answer; the equalizer's own stays as it was.
        vm.setOn(true)
        advanceUntilIdle()
        assertThat(gate.answers.value[dac.key]).isTrue()
        assertThat(vm.uiState.value.on).isTrue()
        vm.setOn(false)
        advanceUntilIdle()
        assertThat(gate.answers.value[dac.key]).isFalse()
        assertThat(controller.state.value.on).isTrue()
        // An edit means "let me hear it": the DAC kept bit-perfect now uses the equalizer.
        vm.setBass(2.0)
        advanceUntilIdle()
        assertThat(gate.answers.value[dac.key]).isTrue()
        assertThat(vm.uiState.value.on).isTrue()
        // Unplugged: the equalizer's own switch again.
        gate.setDac(null)
        advanceUntilIdle()
        assertThat(vm.uiState.value.dac).isNull()
        assertThat(vm.uiState.value.on).isTrue()
    }

    @Test fun `Use equalizer turns the equalizer on for that DAC`() = runTest(dispatcher) {
        val vm = vm(EqState(on = true, bands = EqLooks.builtIn("vocal")!!.bands, look = "vocal"))
        gate.setDac(dac)
        advanceUntilIdle()
        assertThat(vm.askDac.value).isEqualTo(dac)
        vm.answerDac(dac, use = true)
        advanceUntilIdle()
        assertThat(vm.askDac.value).isNull()
        assertThat(vm.uiState.value.on).isTrue()
    }

    @Test fun `the volume boost is not the equalizer's - its switch, looks and Reset leave it alone, and it them`() = runTest(dispatcher) {
        val vm = vm()
        assertThat(vm.uiState.value.boostDb).isEqualTo(0f) // off until it is turned up
        vm.setBoost(6f)
        advanceUntilIdle()
        assertThat(vm.uiState.value.boostDb).isEqualTo(6f)
        assertThat(vm.uiState.value.on).isFalse()
        vm.pickLook("bass")
        vm.reset()
        vm.setOn(false)
        advanceUntilIdle()
        assertThat(vm.uiState.value.boostDb).isEqualTo(6f)
        vm.setBoost(0f)
        advanceUntilIdle()
        assertThat(vm.uiState.value.boostDb).isEqualTo(0f)
    }

    private fun play(id: Long, title: String) {
        playerState.value = PlayerState(currentTrack = Track(id = id, title = title, artist = "Mira"))
    }

    @Test fun `the song that plays has a volume of its own, and nothing playing has none`() = runTest(dispatcher) {
        val vm = vm()
        assertThat(vm.uiState.value.song).isNull()
        play(7, "Paper Lanterns")
        advanceUntilIdle()
        assertThat(vm.uiState.value.song).isEqualTo(SoundSong(7, "Paper Lanterns", -3f))
        vm.setSongVolume(7, 4.2f)
        advanceUntilIdle()
        assertThat(vm.uiState.value.song).isEqualTo(SoundSong(7, "Paper Lanterns", 4f))
        assertThat(vm.uiState.value.boostDb).isEqualTo(0f)
        assertThat(vm.uiState.value.on).isFalse()
        // The next song has its own, and a drag still meant for the last one doesn't touch it.
        play(8, "Night Market")
        vm.setSongVolume(7, 9f)
        advanceUntilIdle()
        assertThat(vm.uiState.value.song).isEqualTo(SoundSong(8, "Night Market", 0f))
        play(7, "Paper Lanterns")
        advanceUntilIdle()
        assertThat(vm.uiState.value.song!!.db).isEqualTo(4f)
        play(0, "A preview") // nothing to keep it by
        advanceUntilIdle()
        assertThat(vm.uiState.value.song).isNull()
    }

    @Test fun `what plays the music somewhere else is named as out of the boost's reach`() = runTest(dispatcher) {
        val vm = vm()
        assertThat(vm.uiState.value.boostOut).isNull()
        tidalPlays.value = true
        advanceUntilIdle()
        assertThat(vm.uiState.value.boostOut).isEqualTo(BoostOut.TidalApp)
        tidalPlays.value = false
        cast.value = CastConnection.Connected("Living room TV")
        advanceUntilIdle()
        assertThat(vm.uiState.value.boostOut).isEqualTo(BoostOut.Elsewhere("Living room TV"))
        cast.value = CastConnection.Disconnected
        advanceUntilIdle()
        assertThat(vm.uiState.value.boostOut).isNull()
    }

    @Test fun `while a linked browser plays, the boost is out of reach by its name, and back as it was with the phone`() = runTest(dispatcher) {
        val vm = vm()
        vm.setBoost(6f)
        fun session(link: WebCastRemote.Link) = BrowserSession("d_Chrome", "Chrome on Windows", link)
        browser.value = session(WebCastRemote.Link.STARTING) // the phone still plays
        advanceUntilIdle()
        assertThat(vm.uiState.value.boostOut).isNull()
        for (link in listOf(WebCastRemote.Link.READY, WebCastRemote.Link.NEEDS_CLICK, WebCastRemote.Link.RECONNECTING)) {
            browser.value = session(link)
            advanceUntilIdle()
            assertThat(vm.uiState.value.boostOut).isEqualTo(BoostOut.Elsewhere("Chrome on Windows"))
            assertThat(vm.uiState.value.boostDb).isEqualTo(6f)
        }
        browser.value = null
        advanceUntilIdle()
        assertThat(vm.uiState.value.boostOut).isNull()
        assertThat(vm.uiState.value.boostDb).isEqualTo(6f)
    }
}
