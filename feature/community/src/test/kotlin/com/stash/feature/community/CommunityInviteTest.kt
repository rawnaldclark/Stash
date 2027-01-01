package com.stash.feature.community

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.prefs.HomeSectionsPreference
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
import com.stash.feature.community.CommunityHostViewModel.Played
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

/** Home's one-time card about Community: whom it asks, and with which song. */
@OptIn(ExperimentalCoroutinesApi::class)
class CommunityInviteTest {
    private val dispatcher = StandardTestDispatcher()
    private val home = mockk<HomeSectionsPreference>(relaxed = true)
    private val player = mockk<PlayerRepository>(relaxed = true)
    private val unasked = MutableStateFlow(true)
    private val playing = MutableStateFlow(PlayerState())
    private val song = Track(id = 1, title = "Hide To Seek", artist = "Laura Misch", albumArtUrl = "https://i.scdn.co/image/a")

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { home.communityOn } returns MutableStateFlow(false)
        every { home.communityUnasked } returns unasked
        every { player.playerState } returns playing
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun `it waits for a song to play, and a queue that only came back with the app isn't one`() = runTest(dispatcher) {
        val vm = CommunityHostViewModel(home, player); advanceUntilIdle()
        assertThat(vm.invite.value).isNull()
        playing.value = PlayerState(currentTrack = song); advanceUntilIdle()
        assertThat(vm.invite.value).isNull()
        playing.value = PlayerState(currentTrack = song, isPlaying = true); advanceUntilIdle()
        assertThat(vm.invite.value).isEqualTo(Played("Hide To Seek", "https://i.scdn.co/image/a"))
    }

    @Test fun `answered, or never to be asked, there is none`() = runTest(dispatcher) {
        playing.value = PlayerState(currentTrack = song, isPlaying = true)
        val vm = CommunityHostViewModel(home, player); advanceUntilIdle()
        assertThat(vm.invite.value).isNotNull()
        unasked.value = false; advanceUntilIdle()
        assertThat(vm.invite.value).isNull()
    }

    @Test fun `its two buttons turn Community on, or never ask again`() = runTest(dispatcher) {
        val vm = CommunityHostViewModel(home, player)
        vm.notNow(); advanceUntilIdle()
        coVerify(exactly = 1) { home.setCommunityAsked() }
        coVerify(exactly = 0) { home.setCommunityOn(any()) }
        vm.turnOn(); advanceUntilIdle()
        coVerify(exactly = 1) { home.setCommunityOn(true) }
    }
}
