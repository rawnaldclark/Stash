package com.stash.feature.settings.shrink

import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.ShrinkableTrack
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.media.output.DacRates
import com.stash.core.media.output.HiResOutputController
import com.stash.core.model.DownloadMode
import com.stash.data.download.files.LibrarySizeBreakdown
import com.stash.data.download.files.LibrarySizeHolder
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.LosslessSourcePreferences.SmallerDownloads
import com.stash.data.download.shrink.LibraryShrinker
import com.stash.data.download.shrink.ShrinkLevel
import com.stash.data.download.shrink.ShrinkPlan
import com.stash.data.download.shrink.ShrinkPlans
import com.stash.data.download.shrink.ShrinkRun
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ShrinkLibraryViewModelTest {
    private val run = MutableStateFlow<ShrinkRun?>(null)
    private val now = MutableStateFlow<Long?>(null)
    private val dac = MutableStateFlow<DacRates?>(null)
    private val mode = MutableStateFlow(DownloadMode.LOSSLESS)
    private val ceiling = MutableStateFlow(LosslessQualityTier.MAX)
    private val smaller = MutableStateFlow<SmallerDownloads?>(null)
    private val onDisk = MutableStateFlow(LibrarySizeBreakdown(1_000, 0, 0))
    private var plans = plans(ShrinkLevel.KHZ_48 to 2, ShrinkLevel.CD to 3, ShrinkLevel.LIGHT to 5, ShrinkLevel.OPUS to 5)

    private val shrinker = mockk<LibraryShrinker>(relaxed = true) {
        every { run } returns this@ShrinkLibraryViewModelTest.run
        every { now } returns this@ShrinkLibraryViewModelTest.now
        coEvery { plans() } answers { plans }
    }
    private val dao = mockk<TrackDao>(relaxed = true)
    private val prefs = mockk<LosslessSourcePreferences>(relaxed = true) {
        every { downloadMode } returns mode
        every { rateCeiling } returns ceiling
        every { smallerDownloads } returns smaller
    }
    private val output = mockk<HiResOutputController> { every { dacRates } returns dac }

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun tearDown() = Dispatchers.resetMain()

    private fun plans(vararg songs: Pair<ShrinkLevel, Int>) = ShrinkPlans(
        1_000, 5, ShrinkLevel.entries.map { level -> plan(level, songs.toMap()[level] ?: 0) },
    )

    private fun plan(level: ShrinkLevel, songs: Int) = ShrinkPlan(
        level, (1L..songs).map { ShrinkableTrack(it, "Song $it", "", "", null, null, "/$it", 100, 1, 96_000, 24, null) }, songs * 100L, songs * 50L,
    )

    private fun TestScope.open() = ShrinkLibraryViewModel(shrinker, dao, prefs, mockk<LibrarySizeHolder> { every { size } returns onDisk }, SavedStateHandle(), output).also { model ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { model.state.collect {} }
    }

    @Test fun `it opens on 48 kHz, on the plugged-in DAC's level, or where there is something to give back`() = runTest {
        val model = open()
        assertThat(model.state.value.level).isEqualTo(ShrinkLevel.KHZ_48)
        assertThat(model.state.value.dacLevel).isNull()

        dac.value = DacRates("Small DAC", 44_100)
        assertThat(model.state.value.level).isEqualTo(ShrinkLevel.CD)
        assertThat(model.state.value.dacLevel).isEqualTo(ShrinkLevel.CD)
        // A DAC that plays everything asks for nothing.
        dac.value = DacRates("Big DAC", 384_000)
        assertThat(model.state.value.dacLevel).isNull()
        assertThat(model.state.value.level).isEqualTo(ShrinkLevel.KHZ_48)

        // A library of CD quality songs: 48 kHz would give nothing back.
        plans = plans(ShrinkLevel.LIGHT to 5, ShrinkLevel.OPUS to 5)
        assertThat(open().state.value.level).isEqualTo(ShrinkLevel.LIGHT)
        plans = plans()
        assertThat(open().state.value.level).isEqualTo(ShrinkLevel.KHZ_48)
    }

    @Test fun `the listener's pick stays when a DAC comes in`() = runTest {
        val model = open()
        model.pick(ShrinkLevel.OPUS)
        dac.value = DacRates("DAC", 48_000)
        assertThat(model.state.value.level).isEqualTo(ShrinkLevel.OPUS)
        assertThat(model.state.value.dacLevel).isEqualTo(ShrinkLevel.KHZ_48)
    }

    @Test fun `new downloads are offered only where it changes something`() = runTest {
        val model = open()
        assertThat(model.state.value.offersNewDownloads).isTrue()
        ceiling.value = LosslessQualityTier.HI_RES_48
        assertThat(model.state.value.offersNewDownloads).isFalse()
        model.pick(ShrinkLevel.LIGHT)
        assertThat(model.state.value.offersNewDownloads).isTrue()
        smaller.value = SmallerDownloads("LIGHT", 0)
        assertThat(model.state.value.offersNewDownloads).isFalse()
        // While they come in light, 48 kHz would change them again.
        model.pick(ShrinkLevel.KHZ_48)
        assertThat(model.state.value.offersNewDownloads).isTrue()
        mode.value = DownloadMode.OPUS
        assertThat(model.state.value.offersNewDownloads).isFalse()
    }

    @Test fun `the button starts what is on screen, and sets new downloads only when asked`() = runTest {
        val model = open()
        model.shrink(newDownloadsToo = false)
        coVerify(exactly = 1) { shrinker.start(plans[ShrinkLevel.KHZ_48], 1_000) }
        coVerify(exactly = 0) { shrinker.useForNewDownloads(any()) }

        model.pick(ShrinkLevel.LIGHT)
        model.shrink(newDownloadsToo = true)
        coVerify { shrinker.start(plans[ShrinkLevel.LIGHT], 1_000) }
        coVerify { shrinker.useForNewDownloads(ShrinkLevel.LIGHT) }
    }

    @Test fun `the library is read again when a run is over`() = runTest {
        val model = open()
        plans = plans(ShrinkLevel.OPUS to 5)
        run.value = ShrinkRun(ShrinkLevel.KHZ_48, listOf(1, 2))
        assertThat(model.state.value.plans!![ShrinkLevel.KHZ_48].songs).hasSize(2)
        run.value = run.value!!.copy(done = 2, phase = ShrinkRun.Phase.DONE)
        assertThat(model.state.value.plans!![ShrinkLevel.KHZ_48].songs).isEmpty()
    }

    @Test fun `the library's size is what Storage used says, when the rows know less`() = runTest {
        onDisk.value = LibrarySizeBreakdown(5_000, 0, 0)
        val model = open()
        assertThat(model.state.value.plans!!.libraryBytes).isEqualTo(5_000)
        onDisk.value = LibrarySizeBreakdown(700, 0, 0) // not walked since
        assertThat(model.state.value.plans!!.libraryBytes).isEqualTo(1_000)
    }

    @Test fun `a big run's wall shows every so many-th song, from the first to near the last`() {
        assertThat(wallOf(0)).isEmpty()
        assertThat(wallOf(3)).containsExactly(0, 1, 2).inOrder()
        val wall = wallOf(10_000)
        assertThat(wall).hasSize(204)
        assertThat(wall).isInStrictOrder()
        assertThat(wall.first()).isEqualTo(0)
        assertThat(wall.last()).isAtLeast(9_900)
        assertThat(wall.last()).isLessThan(10_000)
    }

    @Test fun `sizes read as in the rest of Settings`() {
        assertThat(sizeParts(0)).isEqualTo("0" to "MB")
        assertThat(sizeText(1_717_986_918)).isEqualTo("1.6 GB")
        assertThat(sizeText(73_400_320)).isEqualTo("70 MB")
        assertThat(sizeText(1024L * 1024 * 1024 * 2048)).isEqualTo("2.0 TB")
        assertThat(sizeText(400)).isEqualTo("0 KB")
    }
}
