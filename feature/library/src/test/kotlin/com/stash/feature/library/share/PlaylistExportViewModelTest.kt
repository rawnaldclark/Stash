package com.stash.feature.library.share

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.playlistfile.PlaylistFileExport
import com.stash.core.data.playlistfile.PlaylistFileExportResult
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.Track
import com.stash.data.ytmusic.YouTubeExportSong
import com.stash.data.ytmusic.YouTubeMusicExportResult
import com.stash.data.ytmusic.YouTubeMusicPlaylistExport
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Issue #1111: the share sheet's "Save as text file". */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistExportViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val export = mockk<PlaylistFileExport>()
    private val youTube = mockk<YouTubeMusicPlaylistExport>()
    private val music = mockk<MusicRepository>()
    private fun newVm() = PlaylistExportViewModel(export, youTube, music)
    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun `a saved file says how many songs it holds`() = runTest(dispatcher) {
        coEvery { export.writeText(7, "content://doc/1") } returns PlaylistFileExportResult.Saved(42)
        val vm = newVm()
        vm.save(7, "content://doc/1")
        assertThat(vm.state.value.working).isTrue()
        advanceUntilIdle()
        assertThat(vm.state.value).isEqualTo(PlaylistExportUiState(message = "Saved 42 songs."))
    }

    @Test fun `an empty playlist or a failed write is said as an error`() = runTest(dispatcher) {
        coEvery { export.writeText(7, "content://empty") } returns PlaylistFileExportResult.Empty
        coEvery { export.writeText(7, "content://gone") } returns PlaylistFileExportResult.Failed
        val vm = newVm()
        vm.save(7, "content://empty"); advanceUntilIdle()
        assertThat(vm.state.value.isError).isTrue()
        assertThat(vm.state.value.message).isEqualTo("This playlist has no songs to save.")
        vm.save(7, "content://gone"); advanceUntilIdle()
        assertThat(vm.state.value).isEqualTo(PlaylistExportUiState(message = "Couldn't save the file.", isError = true))
    }

    @Test fun `closing the picker writes nothing`() = runTest(dispatcher) {
        val vm = newVm()
        vm.save(7, null); advanceUntilIdle()
        coVerify(exactly = 0) { export.writeText(any(), any()) }
        assertThat(vm.state.value).isEqualTo(PlaylistExportUiState())
    }

    @Test fun `the picker offers the playlist's name as a txt file`() {
        assertThat(newVm().fileName("Late night / drive")).isEqualTo("Late night drive.txt")
    }

    @Test fun `YouTube Music is offered only with a YouTube sign-in`() = runTest(dispatcher) {
        coEvery { youTube.canExport() } returns false
        val off = newVm(); off.checkYouTube(); advanceUntilIdle()
        assertThat(off.youTubeState.value.available).isFalse()
        coEvery { youTube.canExport() } returns true
        val on = newVm(); on.checkYouTube(); advanceUntilIdle()
        assertThat(on.youTubeState.value.available).isTrue()
    }

    @Test fun `adding to YouTube Music sends the songs with their videos and lists what wasn't found`() = runTest(dispatcher) {
        coEvery { music.getSongsByPlaylist(7) } returns flowOf(
            listOf(
                Track(title = "Paranoid Android", artist = "Radiohead", youtubeId = "fHiGbolFFGw", explicit = false),
                Track(title = "Unknown song", artist = "Nobody"),
            ),
        )
        val missing = YouTubeExportSong("Nobody", "Unknown song")
        coEvery { youTube.export("Road trip", any(), any()) } returns
            YouTubeMusicExportResult.Created("PLx", added = 1, notFound = listOf(missing))
        val vm = newVm()
        vm.addToYouTubeMusic(7, "Road trip")
        assertThat(vm.youTubeState.value.working).isTrue()
        advanceUntilIdle()
        coVerify {
            youTube.export(
                "Road trip",
                listOf(YouTubeExportSong("Radiohead", "Paranoid Android", "fHiGbolFFGw", false), missing),
                any(),
            )
        }
        val s = vm.youTubeState.value
        assertThat(s.working).isFalse()
        assertThat(s.isError).isFalse()
        assertThat(s.message).isEqualTo("Added 1 song to a private playlist on YouTube Music.")
        assertThat(s.playlistUrl).isEqualTo("https://music.youtube.com/playlist?list=PLx")
        assertThat(s.notFound).containsExactly("Nobody - Unknown song")
    }

    @Test fun `no YouTube Music playlist when nothing matched, said as an error`() = runTest(dispatcher) {
        coEvery { music.getSongsByPlaylist(7) } returns flowOf(listOf(Track(title = "Sexy Boy", artist = "Air")))
        coEvery { youTube.export(any(), any(), any()) } returns
            YouTubeMusicExportResult.NothingMatched(listOf(YouTubeExportSong("Air", "Sexy Boy")), offline = true)
        val vm = newVm()
        vm.addToYouTubeMusic(7, "Road trip"); advanceUntilIdle()
        assertThat(vm.youTubeState.value.isError).isTrue()
        assertThat(vm.youTubeState.value.playlistUrl).isNull()
        assertThat(vm.youTubeState.value.message).contains("Couldn't reach YouTube Music")
    }

    @Test fun `an empty playlist sends nothing to YouTube Music`() = runTest(dispatcher) {
        coEvery { music.getSongsByPlaylist(7) } returns flowOf(emptyList())
        val vm = newVm()
        vm.addToYouTubeMusic(7, "Road trip"); advanceUntilIdle()
        coVerify(exactly = 0) { youTube.export(any(), any(), any()) }
        assertThat(vm.youTubeState.value.message).isEqualTo("This playlist has no songs to add.")
    }
}
