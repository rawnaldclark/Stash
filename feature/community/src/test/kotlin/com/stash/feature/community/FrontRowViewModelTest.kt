package com.stash.feature.community

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.community.CommunityRepository
import com.stash.core.data.community.CommunityResult
import com.stash.core.data.community.StationsRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlaybackSource
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
import com.stash.core.model.community.CommunityPost
import com.stash.core.model.community.FollowState
import com.stash.core.model.community.Station
import com.stash.core.model.share.SharedTrack
import com.stash.feature.community.FrontRowViewModel.Note
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FrontRowViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val repo = mockk<CommunityRepository>(relaxed = true)
    private val stations = mockk<StationsRepository>(relaxed = true)
    private val posts = mockk<CommunityPostPlayer>(relaxed = true)
    private val player = mockk<PlayerRepository>(relaxed = true)
    private val tracker = mockk<CommunityListenTracker>(relaxed = true)
    private val playing = MutableStateFlow(PlayerState())

    private val playlist = CommunityPost(id = "AAAAAAAA", kind = "playlist", title = "Late night drive", name = "Maya", count = 2, createdAt = 0, up = 3, down = 0)
    private val song = playlist.copy(id = "BBBBBBBB", kind = "song", title = "Climb", name = "Sam", count = 1)
    private val opened = playlist.copy(tracks = listOf(SharedTrack("T1", "A")))
    private val row = Track(id = 7, title = "Climb", artist = "Laura Misch")

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { player.playerState } returns playing
        every { tracker.listened } returns MutableStateFlow(emptyMap())
        coEvery { repo.open(playlist.id) } returns CommunityResult.Ok(opened)
        coEvery { repo.open(song.id) } returns CommunityResult.Ok(song.copy(track = SharedTrack("Climb", "Laura Misch")))
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    private fun vm() = FrontRowViewModel(repo, stations, posts, player, tracker)
    private fun state(vm: FrontRowViewModel) = vm.state.value

    @Test fun `Play opens the post, plays it, and the button follows the player`() = runTest(dispatcher) {
        coEvery { posts.play(any(), any(), any(), any()) } returns listOf(row)
        val vm = vm(); advanceUntilIdle()
        vm.playOrPause(playlist)
        assertThat(state(vm).starting).isEqualTo(playlist.id)
        advanceUntilIdle()
        coVerify(exactly = 1) { posts.play(opened, false, any(), any()) }
        assertThat(state(vm).starting).isNull()
        playing.value = PlayerState(currentTrack = row, isPlaying = true, source = PlaybackSource.Community(playlist.id, playlist.title))
        advanceUntilIdle()
        assertThat(state(vm).current).isEqualTo(playlist.id)
        assertThat(state(vm).playing).isTrue()

        // The same button now pauses, and then goes on: nothing is opened again.
        vm.playOrPause(playlist); advanceUntilIdle()
        coVerify(exactly = 1) { player.pause() }
        playing.value = playing.value.copy(isPlaying = false); advanceUntilIdle()
        vm.playOrPause(playlist); advanceUntilIdle()
        coVerify(exactly = 1) { player.play() }
        coVerify(exactly = 1) { repo.open(any()) }
    }

    @Test fun `a song post stays the one playing when its radio takes over, until another song`() = runTest(dispatcher) {
        coEvery { posts.play(any(), any(), any(), any()) } answers {
            arg<(Track) -> Unit>(3)(row)
            listOf(row)
        }
        val vm = vm(); advanceUntilIdle()
        vm.playOrPause(song); advanceUntilIdle()
        playing.value = PlayerState(currentTrack = row, isPlaying = true, source = PlaybackSource.Radio("Climb")); advanceUntilIdle()
        assertThat(state(vm).current).isEqualTo(song.id)
        playing.value = PlayerState(currentTrack = row.copy(id = 8), isPlaying = true, source = PlaybackSource.Radio("Climb")); advanceUntilIdle()
        assertThat(state(vm).current).isNull()
        assertThat(state(vm).playing).isFalse()
    }

    @Test fun `a post that's gone, can't be reached or has nothing to play says so and frees the button`() = runTest(dispatcher) {
        val vm = vm(); advanceUntilIdle()
        coEvery { repo.open(playlist.id) } returns CommunityResult.Rejected("gone")
        vm.playOrPause(playlist); advanceUntilIdle()
        assertThat(state(vm).note).isEqualTo(Note.GONE)
        assertThat(state(vm).starting).isNull()
        vm.noteShown()
        coEvery { repo.open(playlist.id) } returns CommunityResult.Failed("offline")
        vm.playOrPause(playlist); advanceUntilIdle()
        assertThat(state(vm).note).isEqualTo(Note.PLAY_FAILED)
        vm.noteShown()
        coEvery { repo.open(playlist.id) } returns CommunityResult.Ok(opened)
        coEvery { posts.play(any(), any(), any(), any()) } returns emptyList()
        vm.playOrPause(playlist); advanceUntilIdle()
        assertThat(state(vm).note).isEqualTo(Note.PLAY_FAILED)
        vm.noteShown()
        coEvery { posts.play(any(), any(), any(), any()) } throws IllegalStateException("database closed")
        vm.playOrPause(playlist); advanceUntilIdle()
        assertThat(state(vm).note).isEqualTo(Note.PLAY_FAILED)
        assertThat(state(vm).starting).isNull()
    }

    @Test fun `keeping a playlist saves one copy however often it's tapped, and a song is liked`() = runTest(dispatcher) {
        coEvery { posts.saveCopy(any()) } returns 12L
        coEvery { posts.like(any()) } returns true
        val vm = vm(); advanceUntilIdle()
        vm.save(playlist); vm.save(playlist); advanceUntilIdle()
        vm.save(playlist); advanceUntilIdle()
        coVerify(exactly = 1) { posts.saveCopy(opened) }
        assertThat(state(vm).saved).containsExactly(playlist.id)
        assertThat(state(vm).note).isEqualTo(Note.SAVED)
        vm.save(song); advanceUntilIdle()
        coVerify(exactly = 1) { posts.like(any()) }
        assertThat(state(vm).saved).containsExactly(playlist.id, song.id)
        assertThat(state(vm).note).isEqualTo(Note.LIKED)
    }

    @Test fun `a save that fails can be tried again`() = runTest(dispatcher) {
        coEvery { posts.saveCopy(any()) } throws IllegalStateException("disk full")
        val vm = vm(); advanceUntilIdle()
        vm.save(playlist); advanceUntilIdle()
        assertThat(state(vm).saved).isEmpty()
        assertThat(state(vm).saving).isEmpty()
        assertThat(state(vm).note).isEqualTo(Note.SAVE_FAILED)
    }

    @Test fun `follow turns the other way each time, and never your own station`() = runTest(dispatcher) {
        coEvery { stations.follow(any(), any()) } returns CommunityResult.Ok(FollowState(following = true, followers = 3))
        val vm = vm(); advanceUntilIdle()
        val station = Station(id = "SSSSSSSS", name = "Night shift")
        vm.follow(station); advanceUntilIdle()
        coVerify(exactly = 1) { stations.follow(station.id, true) }
        vm.follow(station.copy(following = true)); advanceUntilIdle()
        coVerify(exactly = 1) { stations.follow(station.id, false) }
        vm.follow(station.copy(id = "MMMMMMMM", mine = true)); advanceUntilIdle()
        coVerify(exactly = 0) { stations.follow("MMMMMMMM", any()) }
        assertThat(state(vm).note).isNull()
        coEvery { stations.follow(any(), any()) } returns CommunityResult.Failed("offline")
        vm.follow(station); advanceUntilIdle()
        assertThat(state(vm).note).isEqualTo(Note.FOLLOW_FAILED)
    }
}
