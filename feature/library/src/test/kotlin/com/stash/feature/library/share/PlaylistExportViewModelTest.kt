package com.stash.feature.library.share

import androidx.lifecycle.ViewModelStore
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.library.FirstNames
import com.stash.core.data.library.SongEdit
import com.stash.core.data.playlistfile.PlaylistFileExport
import com.stash.core.data.playlistfile.PlaylistFileExportResult
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.youtube.ExportedYouTubePlaylists
import com.stash.core.model.Track
import com.stash.data.ytmusic.YouTubeExportMiss
import com.stash.data.ytmusic.YouTubeExportMiss.Why
import com.stash.data.ytmusic.YouTubeExportSong
import com.stash.data.ytmusic.YouTubeMusicExportResult
import com.stash.data.ytmusic.YouTubeMusicPlaylistExport
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Issue #1111: the share sheet's "Save as text file" and "Add to YouTube Music". */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaylistExportViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val export = mockk<PlaylistFileExport>()
    private val youTube = mockk<YouTubeMusicPlaylistExport>()
    private val music = mockk<MusicRepository>()
    private val exported = mockk<ExportedYouTubePlaylists>(relaxed = true)
    private val exports by lazy {
        PlaylistYouTubeExports(youTube, music, exported, RuntimeEnvironment.getApplication(), CoroutineScope(SupervisorJob() + dispatcher))
    }
    private fun newVm() = PlaylistExportViewModel(export, youTube, exports, RuntimeEnvironment.getApplication())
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
        assertThat(off.youTubeState(7).first().available).isFalse()
        coEvery { youTube.canExport() } returns true
        val on = newVm(); on.checkYouTube(); advanceUntilIdle()
        assertThat(on.youTubeState(7).first().available).isTrue()
    }

    @Test fun `adding to YouTube Music sends the songs with their videos and lists what wasn't found`() = runTest(dispatcher) {
        coEvery { music.getSongsByPlaylist(7) } returns flowOf(
            listOf(
                Track(title = "Paranoid Android", artist = "Radiohead", durationMs = 387_000, youtubeId = "fHiGbolFFGw", explicit = false),
                Track(title = "Unknown song", artist = "Nobody"),
            ),
        )
        val missing = YouTubeExportSong("Nobody", "Unknown song")
        val answer = CompletableDeferred<YouTubeMusicExportResult>()
        coEvery { youTube.export("Road trip", any(), any(), any()) } coAnswers { answer.await() }
        val vm = newVm()
        vm.addToYouTubeMusic(7, "Road trip")
        assertThat(vm.youTubeState(7).first().working).isTrue()
        answer.complete(YouTubeMusicExportResult.Created("PLx", added = 1, listOf(YouTubeExportMiss(missing, Why.NOT_FOUND))))
        advanceUntilIdle()
        coVerify {
            youTube.export(
                "Road trip",
                listOf(YouTubeExportSong("Radiohead", "Paranoid Android", "fHiGbolFFGw", false, 387_000), missing),
                any(),
                any(),
            )
        }
        val s = vm.youTubeState(7).first()
        assertThat(s.working).isFalse()
        assertThat(s.isError).isFalse()
        assertThat(s.message).isEqualTo("Added 1 song to a private playlist on YouTube Music.")
        assertThat(s.playlistUrl).isEqualTo("https://music.youtube.com/playlist?list=PLx")
        assertThat(s.missing).containsExactly("Nobody - Unknown song")
        assertThat(s.missingTitle).isEqualTo("Not found on YouTube Music")
    }

    @Test fun `a renamed song is looked for by the names it came with, and listed by the listener's`() = runTest(dispatcher) {
        FirstNames.keep(mapOf(3L to SongEdit("Starlings", "Elbow", "", "")))
        try {
            coEvery { music.getSongsByPlaylist(7) } returns flowOf(listOf(Track(id = 3, title = "Birds Test", artist = "Nobody Test")))
            val asked = YouTubeExportSong("Elbow", "Starlings")
            coEvery { youTube.export("Road trip", listOf(asked), any(), any()) } returns
                YouTubeMusicExportResult.Created("PLx", added = 0, listOf(YouTubeExportMiss(asked, Why.NOT_FOUND)))
            val vm = newVm()
            vm.addToYouTubeMusic(7, "Road trip"); advanceUntilIdle()
            assertThat(vm.youTubeState(7).first().missing).containsExactly("Nobody Test - Birds Test")
        } finally {
            FirstNames.keep(emptyMap())
        }
    }

    @Test fun `songs missing for another reason than no match are listed too, and the message says why`() = runTest(dispatcher) {
        fun missing(why: Why, vararg titles: String) = titles.map { YouTubeExportMiss(YouTubeExportSong("Air", it), why) }
        coEvery { music.getSongsByPlaylist(7) } returns flowOf(listOf(Track(title = "Sexy Boy", artist = "Air")))
        coEvery { youTube.export(any(), any(), any(), any()) } returns YouTubeMusicExportResult.Created(
            "PLx", added = 3,
            missing(Why.NOT_FOUND, "Unknown") + missing(Why.REFUSED, "Deleted") + missing(Why.FAILED, "Dropped", "Dropped too") +
                missing(Why.PAST_LIMIT, "One too many"),
        )
        val vm = newVm()
        vm.addToYouTubeMusic(7, "Road trip"); advanceUntilIdle()
        val s = vm.youTubeState(7).first()
        assertThat(s.isError).isFalse()
        assertThat(s.message).isEqualTo(
            "Added 3 songs to a private playlist on YouTube Music. YouTube Music didn't take 1 other song. " +
                "2 songs couldn't be looked up or added just now. 1 song didn't fit: a playlist there holds 5,000.",
        )
        assertThat(s.missingTitle).isEqualTo("Not added")
        assertThat(s.missing).containsExactly("Air - Unknown", "Air - Deleted", "Air - Dropped", "Air - Dropped too", "Air - One too many")
            .inOrder()
    }

    @Test fun `the playlist made is remembered at once, and an export goes on when that fails`() = runTest(dispatcher) {
        coEvery { music.getSongsByPlaylist(any()) } returns flowOf(listOf(Track(title = "Sexy Boy", artist = "Air")))
        val rest = CompletableDeferred<YouTubeMusicExportResult>()
        coEvery { youTube.export(any(), any(), any(), any()) } coAnswers {
            arg<suspend (String) -> Unit>(2)("PLx")
            rest.await()
        }
        coEvery { exported.remember(any(), 8) } throws java.io.IOException("no room")
        val vm = newVm()
        vm.addToYouTubeMusic(7, "Road trip")
        vm.addToYouTubeMusic(8, "Another")
        advanceUntilIdle()
        // Before the rest of the songs are in: Stash may be closed on the way.
        assertThat(vm.youTubeState(7).first().working).isTrue()
        coVerify(exactly = 1) { exported.remember("PLx", 7) }

        rest.complete(YouTubeMusicExportResult.Created("PLx", added = 1, emptyList()))
        advanceUntilIdle()
        assertThat(vm.youTubeState(8).first().message).isEqualTo("Added 1 song to a private playlist on YouTube Music.")
    }

    @Test fun `no YouTube Music playlist when nothing matched, said as an error`() = runTest(dispatcher) {
        coEvery { music.getSongsByPlaylist(7) } returns flowOf(listOf(Track(title = "Sexy Boy", artist = "Air")))
        val song = YouTubeExportSong("Air", "Sexy Boy")
        coEvery { youTube.export(any(), any(), any(), any()) } returns
            YouTubeMusicExportResult.NothingMatched(listOf(YouTubeExportMiss(song, Why.FAILED)))
        val vm = newVm()
        vm.addToYouTubeMusic(7, "Road trip"); advanceUntilIdle()
        val s = vm.youTubeState(7).first()
        assertThat(s.isError).isTrue()
        assertThat(s.playlistUrl).isNull()
        assertThat(s.message).contains("Couldn't reach YouTube Music")

        coEvery { youTube.export(any(), any(), any(), any()) } returns YouTubeMusicExportResult.NothingMatched(
            listOf(YouTubeExportMiss(song, Why.NOT_FOUND), YouTubeExportMiss(YouTubeExportSong("Air", "Run"), Why.FAILED)),
        )
        vm.addToYouTubeMusic(7, "Road trip"); advanceUntilIdle()
        assertThat(vm.youTubeState(7).first()).isEqualTo(
            YouTubeExportUiState(
                available = true, isError = true, missing = listOf("Air - Sexy Boy", "Air - Run"), missingTitle = "Not added",
                message = "None of these songs were found on YouTube Music, so no playlist was made. " +
                    "1 song couldn't be looked up or added just now.",
            ),
        )
    }

    @Test fun `an empty playlist sends nothing to YouTube Music`() = runTest(dispatcher) {
        coEvery { music.getSongsByPlaylist(7) } returns flowOf(emptyList())
        val vm = newVm()
        vm.addToYouTubeMusic(7, "Road trip"); advanceUntilIdle()
        coVerify(exactly = 0) { youTube.export(any(), any(), any(), any()) }
        assertThat(vm.youTubeState(7).first().message).isEqualTo("This playlist has no songs to add.")
    }

    @Test fun `an export goes on when its page is left, and the sheet says what came of it when it is opened again`() = runTest(dispatcher) {
        coEvery { music.getSongsByPlaylist(7) } returns flowOf(listOf(Track(title = "Paranoid Android", artist = "Radiohead")))
        val answer = CompletableDeferred<YouTubeMusicExportResult>()
        coEvery { youTube.export(any(), any(), any(), any()) } coAnswers {
            arg<(Int, Int) -> Unit>(3)(1, 3)
            answer.await()
        }
        val page = ViewModelStore()
        newVm().also { page.put("export-7", it) }.addToYouTubeMusic(7, "Road trip")
        advanceUntilIdle()
        page.clear()
        advanceUntilIdle()

        // Opened again while it is still at it: how far it is, and a tap doesn't start a second one. Another playlist's sheet says nothing of it.
        val back = newVm()
        assertThat(back.youTubeState(7).first()).isEqualTo(YouTubeExportUiState(available = true, working = true, done = 1, total = 3))
        assertThat(back.youTubeState(8).first()).isEqualTo(YouTubeExportUiState())
        back.addToYouTubeMusic(7, "Road trip")
        answer.complete(YouTubeMusicExportResult.Created("PLx", added = 1, emptyList()))
        advanceUntilIdle()
        coVerify(exactly = 1) { youTube.export(any(), any(), any(), any()) }
        assertThat(newVm().youTubeState(7).first().playlistUrl).isEqualTo("https://music.youtube.com/playlist?list=PLx")
    }

    @Test fun `asked to sign in, the words go once there is a sign-in`() = runTest(dispatcher) {
        coEvery { music.getSongsByPlaylist(7) } returns flowOf(listOf(Track(title = "Sexy Boy", artist = "Air")))
        coEvery { youTube.export(any(), any(), any(), any()) } returns YouTubeMusicExportResult.NotSignedIn
        val vm = newVm()
        vm.addToYouTubeMusic(7, "Road trip"); advanceUntilIdle()
        assertThat(vm.youTubeState(7).first().message).contains("Sign in to YouTube")
        assertThat(vm.youTubeState(7).first().available).isFalse()
        coEvery { youTube.canExport() } returns true
        vm.checkYouTube(); advanceUntilIdle()
        assertThat(vm.youTubeState(7).first()).isEqualTo(YouTubeExportUiState(available = true))
    }
}
