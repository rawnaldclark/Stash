package com.stash.feature.nowplaying.radio

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.RadioDepthPreference
import com.stash.core.data.prefs.RadioEnginePreference
import com.stash.core.data.radio.RadioEngine
import com.stash.core.data.radio.RadioEngineId
import com.stash.core.data.radio.RadioEngines
import com.stash.core.data.radio.RadioPreview
import com.stash.core.data.radio.RadioPreviewer
import com.stash.core.data.radio.RadioSeed
import com.stash.core.data.radio.RadioStation
import com.stash.core.data.radio.v2.RadioDepth
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.media.radio.RadioPick
import com.stash.core.media.radio.RadioSheet
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.model.Track
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.SearchAllResults
import com.stash.data.ytmusic.model.TrackSummary
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** The Start a radio sheet's engine row and its online search. */
@OptIn(ExperimentalCoroutinesApi::class)
class StartRadioViewModelTest {

    private class Pref(initial: RadioEngineId) : RadioEnginePreference {
        val saved = MutableStateFlow(initial)
        override val engine = saved
        override suspend fun current(): RadioEngineId = saved.value
        override suspend fun setEngine(id: RadioEngineId) { saved.value = id }
    }

    private class FakeEngine(
        override val id: RadioEngineId,
        private val ok: Boolean = true,
    ) : RadioEngine {
        override suspend fun available(): Boolean = ok
        override suspend fun start(seed: RadioSeed): Pair<RadioStation, List<Track>> =
            object : RadioStation { override suspend fun nextBatch(): List<Track> = emptyList() } to emptyList()
    }

    private class PreviewingEngine(id: RadioEngineId) : RadioEngine by FakeEngine(id), RadioPreviewer {
        override val id: RadioEngineId = id
        var previews = 0
        override suspend fun preview(seed: RadioSeed): RadioPreview {
            previews++
            return RadioPreview(listOf("Slowdive"), listOf(com.stash.core.data.radio.RadioPreviewSong(Track(id = 1, title = "T$previews", artist = "A"), emptyList())))
        }
    }

    private val sheet = RadioSheet()
    private val api = mockk<YTMusicApiClient>()
    private val connectivity = mockk<ConnectivityMonitor> { every { isConnected() } returns true }
    private lateinit var pref: Pref
    private lateinit var stash: PreviewingEngine

    @Before fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @After fun tearDown() = Dispatchers.resetMain()

    private fun viewModel(chosen: RadioEngineId = RadioEngineId.STASH, youTubeLinked: Boolean = false): StartRadioViewModel {
        pref = Pref(chosen)
        stash = PreviewingEngine(RadioEngineId.STASH)
        val engines = RadioEngines(
            setOf(stash, FakeEngine(RadioEngineId.CLASSIC), FakeEngine(RadioEngineId.YOUTUBE_MUSIC, ok = youTubeLinked)),
            pref,
        )
        val depth = mockk<RadioDepthPreference>(relaxed = true)
        coEvery { depth.depth() } returns RadioDepth.DEFAULT
        val trackDao = mockk<TrackDao>(relaxed = true)
        coEvery { trackDao.getRecentlyPlayed(any()) } returns emptyList()
        val music = mockk<MusicRepository>(relaxed = true)
        every { music.getAllPlaylists() } returns flowOf(emptyList())
        every { music.getAllArtists() } returns flowOf(emptyList())
        return StartRadioViewModel(sheet, mockk<PlayerRepository>(relaxed = true), engines, pref, api, connectivity, depth, music, trackDao, mockk<Context>(relaxed = true))
    }

    private fun open() = sheet.open(RadioPick.Song("Alison", "Slowdive", "v0"))

    @Test
    fun `the row lists the three engines, YouTube Music unavailable without an account`() = runTest {
        val vm = viewModel()
        open(); advanceUntilIdle()
        val s = vm.state.value
        assertThat(s.engines.map { it.id }).containsExactly(RadioEngineId.STASH, RadioEngineId.CLASSIC, RadioEngineId.YOUTUBE_MUSIC).inOrder()
        assertThat(s.engines.first { it.id == RadioEngineId.YOUTUBE_MUSIC }.available).isFalse()
        assertThat(s.engines.first { it.id == RadioEngineId.CLASSIC }.available).isTrue()
        assertThat(s.engine).isEqualTo(RadioEngineId.STASH)
    }

    @Test
    fun `picking an engine writes the shared preference, and the preview follows it`() = runTest {
        val vm = viewModel()
        open(); advanceUntilIdle()
        assertThat(vm.state.value.canPreview).isTrue()
        assertThat(vm.state.value.preview).isInstanceOf(RadioPreviewState.Ready::class.java)

        vm.setEngine(RadioEngineId.CLASSIC); advanceUntilIdle()
        assertThat(pref.saved.value).isEqualTo(RadioEngineId.CLASSIC)
        assertThat(vm.state.value.canPreview).isFalse()
        assertThat(vm.state.value.preview).isEqualTo(RadioPreviewState.Hidden)

        val before = stash.previews
        vm.setEngine(RadioEngineId.STASH); advanceUntilIdle()
        assertThat(pref.saved.value).isEqualTo(RadioEngineId.STASH)
        assertThat(vm.state.value.canPreview).isTrue()
        assertThat(stash.previews).isGreaterThan(before) // a fresh preview for the current seeds
        assertThat(vm.state.value.preview).isInstanceOf(RadioPreviewState.Ready::class.java)
    }

    @Test
    fun `an engine that cannot serve is not picked, and the next sheet opens on the saved choice`() = runTest {
        val vm = viewModel()
        open(); advanceUntilIdle()
        vm.setEngine(RadioEngineId.YOUTUBE_MUSIC); advanceUntilIdle()
        assertThat(pref.saved.value).isEqualTo(RadioEngineId.STASH)

        vm.setEngine(RadioEngineId.CLASSIC); advanceUntilIdle()
        sheet.close(); advanceUntilIdle()
        open(); advanceUntilIdle()
        assertThat(vm.state.value.engine).isEqualTo(RadioEngineId.CLASSIC)
        assertThat(vm.state.value.canPreview).isFalse()
    }

    @Test
    fun `a linked YouTube Music account makes it pickable`() = runTest {
        val vm = viewModel(youTubeLinked = true)
        open(); advanceUntilIdle()
        vm.setEngine(RadioEngineId.YOUTUBE_MUSIC); advanceUntilIdle()
        assertThat(pref.saved.value).isEqualTo(RadioEngineId.YOUTUBE_MUSIC)
        assertThat(vm.state.value.canPreview).isFalse()
    }

    private fun song(id: String, title: String) =
        TrackSummary(videoId = id, title = title, artist = "Slowdive", album = null, durationSeconds = 1.0, thumbnailUrl = null)

    @Test
    fun `typing searches online after a pause and the results are picks that toggle like library items`() = runTest {
        val vm = viewModel()
        coEvery { api.searchSongs("Slowdive") } returns listOf(song("v1", "Souvlaki Space Station"))
        coEvery { api.searchAll("Slowdive") } returns SearchAllResults(emptyList())
        open(); advanceUntilIdle()

        vm.setQuery("Slow"); advanceTimeBy(100); vm.setQuery("Slowdive")
        advanceTimeBy(200)
        assertThat(vm.state.value.search).isEqualTo(RadioSearchState.Idle) // still inside the 300 ms pause
        advanceUntilIdle()
        val results = vm.state.value.search as RadioSearchState.Results
        assertThat(results.songs).containsExactly(RadioPick.Song("Souvlaki Space Station", "Slowdive", "v1", null))
        coVerify(exactly = 0) { api.searchSongs("Slow") } // the first keystroke never searched

        vm.toggle(results.songs.first())
        assertThat(vm.state.value.seeds.map { it.label }).containsExactly("Alison", "Souvlaki Space Station").inOrder()
    }

    @Test
    fun `offline the search says so and does not call the service`() = runTest {
        every { connectivity.isConnected() } returns false
        val vm = viewModel()
        open(); advanceUntilIdle()
        vm.setQuery("Slowdive"); advanceUntilIdle()
        assertThat(vm.state.value.search).isEqualTo(RadioSearchState.Offline)
        coVerify(exactly = 0) { api.searchSongs(any()) }
    }

    @Test
    fun `clearing the text goes back to the library tabs`() = runTest {
        val vm = viewModel()
        open(); advanceUntilIdle()
        vm.setQuery("x"); vm.setQuery(""); advanceUntilIdle()
        assertThat(vm.state.value.search).isEqualTo(RadioSearchState.Idle)
        assertThat(vm.state.value.query).isEmpty()
    }

    @Test
    fun `a search result cannot go past the limit`() = runTest {
        val vm = viewModel()
        open(); advanceUntilIdle()
        repeat(StartRadioViewModel.MAX_SEEDS + 3) { vm.toggle(RadioPick.Song("T$it", "A$it", "id$it")) }
        assertThat(vm.state.value.seeds).hasSize(StartRadioViewModel.MAX_SEEDS)
    }
}
