package com.stash.feature.nowplaying

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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

/** The song on screen and its place in the queue change together: a cover animation reads from them which way to go. */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingSongPlaceTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun track(id: Long, videoId: String? = null) =
        Track(id = id, title = "T$id", artist = "A", youtubeId = videoId, dateAdded = 0L)

    private val queue = (1L..3L).map { track(it) }
    private val player = MutableStateFlow(PlayerState(currentTrack = queue[1], queue = queue, currentIndex = 1))
    private val firstRow = MutableSharedFlow<Track?>(replay = 1)
    private val musicRepository: MusicRepository = mockk(relaxed = true) {
        every { observeTrackById(any()) } returns flowOf(null)
        every { observeTrackById(1L) } returns firstRow
        every { observeTrackById(2L) } returns flowOf(track(2))
        every { observeTrackByYoutubeId(any()) } returns flowOf(null)
    }

    private fun newViewModel() = NowPlayingViewModel(
        playerRepository = mockk<PlayerRepository>(relaxed = true) {
            every { playerState } returns player
            every { currentPosition } returns MutableStateFlow(0L)
        },
        musicRepository = musicRepository,
        likeCoordinator = mockk(relaxed = true) { every { mirrorFailures } returns MutableSharedFlow() },
        losslessUpgrader = mockk(relaxed = true),
        lyricsRepository = mockk(relaxed = true),
        lyricsPreference = mockk(relaxed = true),
        nowPlayingPreference = mockk(relaxed = true),
        lyricsSidecarWriter = mockk(relaxed = true),
        appContext = RuntimeEnvironment.getApplication(),
        sleepTimerController = mockk(relaxed = true),
        ytMusicApiClient = mockk(relaxed = true),
    )

    @Test fun `while the last song stands, so does its place`() = runTest(dispatcher) {
        val vm = newViewModel()
        advanceUntilIdle()
        val before = vm.uiState.value
        assertThat(before.songPlace).isEqualTo(1)

        // Back to the first song, whose row Room hasn't read yet.
        player.value = player.value.copy(currentTrack = queue[0], currentIndex = 0)
        advanceUntilIdle()
        val waiting = vm.uiState.value
        assertThat(waiting.currentTrack?.id).isEqualTo(2L)
        assertThat(waiting.songPlace).isEqualTo(1)
        assertThat(waiting.songKey).isEqualTo(before.songKey)

        firstRow.emit(track(1))
        advanceUntilIdle()
        val after = vm.uiState.value
        assertThat(after.currentTrack?.id).isEqualTo(1L)
        assertThat(after.songPlace).isEqualTo(0)
        assertThat(after.songKey).isNotEqualTo(before.songKey)
    }

    @Test fun `a stream that is saved meanwhile is still the same song`() = runTest(dispatcher) {
        val saved = MutableStateFlow<Track?>(null)
        every { musicRepository.observeTrackByYoutubeId("vid") } returns saved
        val stream = track("vid".hashCode().toLong(), "vid")
        player.value = PlayerState(currentTrack = stream, queue = queue + stream, currentIndex = 3)
        val vm = newViewModel()
        advanceUntilIdle()
        val before = vm.uiState.value
        assertThat(before.songPlace).isEqualTo(3)

        saved.value = track(77, "vid")
        advanceUntilIdle()
        val after = vm.uiState.value
        assertThat(after.currentTrack?.id).isEqualTo(77L)
        assertThat(after.songKey).isEqualTo(before.songKey)
        assertThat(after.songPlace).isEqualTo(3)
    }
}
