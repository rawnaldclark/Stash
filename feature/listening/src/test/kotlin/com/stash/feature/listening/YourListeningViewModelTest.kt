package com.stash.feature.listening

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.listening.ListeningHistoryPreference
import com.stash.core.data.listening.PlayedFrom
import com.stash.core.data.listening.RecentPlay
import com.stash.core.data.mapper.toDomain
import com.stash.core.media.PlayerRepository
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.model.PlaybackSource
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
import com.stash.feature.listening.FakeHistory.Companion.TODAY
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Test

/** Home's "Your listening": hidden until the first listen, then Recently played and the History door. */
@OptIn(ExperimentalCoroutinesApi::class)
class YourListeningViewModelTest {

    private val paused = MutableStateFlow(false)
    private val preference = mockk<ListeningHistoryPreference>().also { every { it.paused } returns paused }
    private val playerState = MutableStateFlow(PlayerState())
    private val player = mockk<PlayerRepository>(relaxed = true).also {
        every { it.playerState } returns playerState
        every { it.playedFrom(any()) } answers { playerState.value.source }
    }

    /** What a tapped album or playlist card plays ([YourListeningViewModel]'s cardTracks). */
    private var cardSongs: (RecentPlay) -> List<Track> = { emptyList() }
    private val connectivity = mockk<ConnectivityMonitor>().also { every { it.isConnected() } returns true }
    /** Noon on [TODAY], UTC. */
    private val now = MutableStateFlow(TODAY * 86_400_000L + 12 * 3_600_000L)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.viewModel(fake: FakeHistory): YourListeningViewModel {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        return YourListeningViewModel(
            fake.repository(), preference, player, connectivity, now, dispatcher,
            cardTracks = { play, _ -> cardSongs(play) },
        ).also { vm ->
            backgroundScope.launch { vm.state.collect {} }
        }
    }

    @Test fun `Home asks for genres through the once-a-day gate`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        var asks = 0
        val gate = OncePerDayGate()
        val fake = FakeHistory()
        repeat(2) {
            YourListeningViewModel(fake.repository(), preference, player, connectivity, now, dispatcher, { asks++ }, gate)
        }
        assertThat(asks).isEqualTo(1) // the second Home of the day doesn't ask again
        val tomorrow = FakeHistory(today = TODAY + 1)
        YourListeningViewModel(tomorrow.repository(), preference, player, connectivity, now, dispatcher, { asks++ }, gate)
        assertThat(asks).isEqualTo(2)
    }

    @Test fun `no listens yet, the section stays hidden`() = runTest {
        val vm = viewModel(FakeHistory())
        advanceUntilIdle()
        assertThat(vm.state.value).isNull()
    }

    @Test fun `the first listen shows the section`() = runTest {
        val fake = FakeHistory()
        val vm = viewModel(fake)
        advanceUntilIdle()
        assertThat(vm.state.value).isNull()
        fake.add(fake.track(1), TODAY, 60)
        advanceUntilIdle()
        assertThat(vm.state.value?.recent?.map { it.track.id }).containsExactly(1L)
    }

    @Test fun `recently played lists songs once, newest first, with today's count`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY - 1, 600)
        fake.add(fake.track(2), TODAY, 60)
        fake.add(fake.track(1), TODAY, 90)
        val vm = viewModel(fake)
        advanceUntilIdle()
        val s = vm.state.value!!
        assertThat(s.recent.map { it.track.id }).containsExactly(1L, 2L).inOrder()
        assertThat(s.todayPlays).isEqualTo(2)
        assertThat(historyLine(s)).isEqualTo(HistoryLine.Today(2))
    }

    @Test fun `nothing today, the door says when the last song was heard`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY - 1, 600)
        val vm = viewModel(fake)
        advanceUntilIdle()
        assertThat(historyLine(vm.state.value!!)).isEqualTo(HistoryLine.LastPlayed("yesterday"))
    }

    @Test fun `paused, the door says so`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY, 60)
        paused.value = true
        val vm = viewModel(fake)
        advanceUntilIdle()
        assertThat(historyLine(vm.state.value!!)).isEqualTo(HistoryLine.Paused)
    }

    @Test fun `the week card sums the last 7 days with a bar per day and the streak`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY, 60, listenedMs = 120_000)
        fake.add(fake.track(2), TODAY - 1, 60)
        fake.add(fake.track(3), TODAY - 2, 60)
        fake.add(fake.track(4), TODAY - 9, 60) // before the week: no bar, still not in the streak
        val vm = viewModel(fake)
        advanceUntilIdle()
        val week = vm.state.value!!.week
        assertThat(week.plays).isEqualTo(3)
        assertThat(week.listenedMs).isEqualTo(120_000L + 2 * 200_000L)
        assertThat(week.estimated).isTrue()
        assertThat(week.bars).containsExactly(0L, 0L, 0L, 0L, 200_000L, 200_000L, 120_000L).inOrder()
        assertThat(week.streak).isEqualTo(3)
        assertThat(week.songs).isEqualTo(3)
        assertThat(week.today).isEqualTo(TODAY)
    }

    @Test fun `the week card counts a song heard twice once`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY, 60)
        fake.add(fake.track(1), TODAY, 70)
        fake.add(fake.track(2), TODAY - 1, 60)
        val vm = viewModel(fake)
        advanceUntilIdle()
        val week = vm.state.value!!.week
        assertThat(week.plays).isEqualTo(3)
        assertThat(week.songs).isEqualTo(2)
    }

    @Test fun `the streak counts back to the first listen, however long, like Your listening`() = runTest {
        val fake = FakeHistory().apply { fill(days = 450, perDay = 1) }
        val vm = viewModel(fake)
        advanceUntilIdle()
        assertThat(vm.state.value!!.week.streak).isEqualTo(450)
    }

    @Test fun `recently played shows library duplicates of one song once`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1, title = "Garden", artist = "Death Plus"), TODAY, 60)
        fake.add(fake.track(2, title = "garden", artist = "Death Plus"), TODAY, 70)
        fake.add(fake.track(3, title = "Other"), TODAY, 80)
        val vm = viewModel(fake)
        advanceUntilIdle()
        assertThat(vm.state.value!!.recent.map { it.track.id }).containsExactly(3L, 2L).inOrder()
    }

    @Test fun `the Top songs door counts library duplicates as one song`() = runTest {
        val fake = FakeHistory()
        repeat(2) { fake.add(fake.track(1, title = "Garden", artist = "Death Plus"), TODAY, 60 + it) }
        repeat(2) { fake.add(fake.track(2, title = "Garden", artist = "Death Plus"), TODAY, 70 + it) }
        repeat(3) { fake.add(fake.track(3, title = "Other"), TODAY, 80 + it) }
        val vm = viewModel(fake)
        advanceUntilIdle()
        assertThat(vm.state.value!!.topSong?.title).isEqualTo("Garden")
    }

    @Test fun `the Top songs door names the 30-day number one`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1, title = "Taro"), TODAY, 60)
        fake.add(fake.track(1, title = "Taro"), TODAY - 3, 60)
        fake.add(fake.track(2, title = "Other"), TODAY, 70)
        fake.add(fake.track(3, title = "Ancient"), TODAY - 40, 70)
        fake.add(fake.track(3, title = "Ancient"), TODAY - 41, 70)
        fake.add(fake.track(3, title = "Ancient"), TODAY - 42, 70)
        val vm = viewModel(fake)
        advanceUntilIdle()
        assertThat(vm.state.value!!.topSong?.title).isEqualTo("Taro")
    }

    @Test fun `the Top songs door carries the number one's cover`() = runTest {
        val fake = FakeHistory()
        val taro = fake.track(1, title = "Taro").copy(albumArtUrl = "https://art/taro.jpg", albumArtPath = "/art/taro.jpg")
        repeat(2) { fake.add(taro, TODAY, 60 + it) }
        fake.add(fake.track(2, title = "Other").copy(albumArtUrl = "https://art/other.jpg"), TODAY, 70)
        val vm = viewModel(fake)
        advanceUntilIdle()
        val top = vm.state.value!!.topSong!!
        assertThat(top.albumArtPath).isEqualTo("/art/taro.jpg")
        assertThat(top.albumArtUrl).isEqualTo("https://art/taro.jpg")
    }

    @Test fun `nothing in the last 30 days, the Top songs door has no song`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY - 40, 60)
        val vm = viewModel(fake)
        advanceUntilIdle()
        assertThat(vm.state.value!!.topSong).isNull()
    }

    @Test fun `tapping a recent song plays it with the rail queued`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY, 60)
        fake.add(fake.track(2), TODAY, 70)
        fake.add(fake.track(3), TODAY, 80)
        val vm = viewModel(fake)
        advanceUntilIdle()
        val queue = slot<List<Track>>()
        val start = slot<Int>()
        coEvery { player.playSongFromList(capture(queue), capture(start), any()) } returns Unit
        vm.playRecent(vm.state.value!!.recent[1]); advanceUntilIdle()
        assertThat(queue.captured.map { it.id }).containsExactly(3L, 2L, 1L).inOrder()
        assertThat(start.captured).isEqualTo(1)
        coVerify { player.playSongFromList(any(), any(), PlaybackSource.Listening(YourListeningViewModel.RECENT_LABEL)) }
    }

    @Test fun `offline, a recent song that isn't downloaded says so`() = runTest {
        every { connectivity.isConnected() } returns false
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY, 60)
        val vm = viewModel(fake)
        advanceUntilIdle()
        val messages = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.messages.collect { messages += it } }
        runCurrent()
        vm.playRecent(vm.state.value!!.recent[0]); advanceUntilIdle()
        assertThat(messages).containsExactly(SONG_NEEDS_CONNECTION)
        coVerify(exactly = 0) { player.playSongFromList(any(), any(), any()) }
    }

    // ── The mixed rail (owner's option A, 2026-12-10): albums, playlists and songs in one row ──

    private val dummy = PlayedFrom(PlayedFrom.Kind.ALBUM, "SAVED:7", "Dummy", "Portishead")
    private val discover = PlayedFrom(PlayedFrom.Kind.MIX, "9", "Daily Discover")

    @Test fun `an album and a mix heard through are one card each among the songs, newest first`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY, 60, from = dummy)
        fake.add(fake.track(2), TODAY, 64, from = dummy)
        fake.add(fake.track(3), TODAY, 70) // a song on its own
        fake.add(fake.track(4), TODAY, 80, from = discover)
        fake.add(fake.track(5), TODAY, 84, from = discover)
        val vm = viewModel(fake)
        advanceUntilIdle()
        val rail = vm.state.value!!.recent
        assertThat(rail.map { it.key }).containsExactly("playlist:9", "song:3", "album:dummy|portishead").inOrder()
        // Each card's song is its newest listen's (an album card's cover).
        assertThat(rail.map { it.track.id }).containsExactly(5L, 3L, 2L).inOrder()
        assertThat(vm.state.value!!.lastPlayedAt).isEqualTo(rail.first().play.lastPlayedAt)
    }

    @Test fun `a song card plays the rail's songs only, around it`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY, 60)
        fake.add(fake.track(2), TODAY, 64, from = dummy)
        fake.add(fake.track(3), TODAY, 70)
        val vm = viewModel(fake)
        advanceUntilIdle()
        val queue = slot<List<Track>>()
        val start = slot<Int>()
        coEvery { player.playSongFromList(capture(queue), capture(start), any()) } returns Unit
        val song = vm.state.value!!.recent.single { it.track.id == 1L }
        vm.playRecent(song); advanceUntilIdle()
        assertThat(queue.captured.map { it.id }).containsExactly(3L, 1L).inOrder()
        assertThat(start.captured).isEqualTo(1)
        coVerify { player.playSongFromList(any(), any(), PlaybackSource.Listening(YourListeningViewModel.RECENT_LABEL)) }
    }

    @Test fun `tapping an album card plays the album from its start, under its own name`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY, 60, from = dummy)
        val albumSongs = listOf(fake.track(10), fake.track(11)).map { it.toDomain() }
        var asked: RecentPlay? = null
        cardSongs = { asked = it; albumSongs }
        val vm = viewModel(fake)
        advanceUntilIdle()
        vm.playRecent(vm.state.value!!.recent[0]); advanceUntilIdle()
        assertThat(asked).isInstanceOf(RecentPlay.Album::class.java)
        coVerify { player.setQueue(albumSongs, 0, PlaybackSource.Album("Dummy", "Portishead", "SAVED:7")) }
    }

    @Test fun `tapping a mix card plays it as its playlist`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY, 60, from = discover)
        val songs = listOf(fake.track(10).toDomain())
        cardSongs = { songs }
        val vm = viewModel(fake)
        advanceUntilIdle()
        vm.playRecent(vm.state.value!!.recent[0]); advanceUntilIdle()
        coVerify { player.setQueue(songs, 0, PlaybackSource.Playlist(9, "Daily Discover")) }
    }

    @Test fun `tapping the card of the paused queue the player holds carries on instead of starting over`() = runTest {
        val fake = FakeHistory()
        val song = fake.track(1)
        fake.add(song, TODAY, 60, from = discover)
        playerState.value = PlayerState(currentTrack = song.toDomain(), source = PlaybackSource.Playlist(9, "Daily Discover"))
        val vm = viewModel(fake)
        advanceUntilIdle()
        var opened = false
        vm.tapRecent(vm.state.value!!.recent[0]) { opened = true }; advanceUntilIdle()
        coVerify { player.play() }
        coVerify(exactly = 0) { player.setQueue(any(), any(), any()) }
        assertThat(opened).isFalse()
    }

    @Test fun `tapping the card that plays now opens Now Playing, and the music goes on untouched`() = runTest {
        val fake = FakeHistory()
        val song = fake.track(1)
        fake.add(song, TODAY, 60, from = dummy)
        fake.add(fake.track(2), TODAY, 70)
        cardSongs = { listOf(fake.track(10).toDomain()) }
        playerState.value = PlayerState(currentTrack = song.toDomain(), isPlaying = true, source = PlaybackSource.Album("Dummy", "Portishead", "SAVED:7"))
        val vm = viewModel(fake)
        advanceUntilIdle()
        val playing = vm.state.value!!.recent.single { it.playing }
        assertThat(playing.key).isEqualTo("album:dummy|portishead")
        var opened = 0
        vm.tapRecent(playing) { opened++ }; advanceUntilIdle()
        assertThat(opened).isEqualTo(1)
        coVerify(exactly = 0) { player.setQueue(any(), any(), any()) }
        coVerify(exactly = 0) { player.playSongFromList(any(), any(), any()) }
        coVerify(exactly = 0) { player.play() }

        // Any other card still plays.
        vm.tapRecent(vm.state.value!!.recent.single { !it.playing }) { opened++ }; advanceUntilIdle()
        assertThat(opened).isEqualTo(1)
        coVerify(exactly = 1) { player.playSongFromList(any(), any(), any()) }
    }

    @Test fun `a playlist only streamed from its page is one card that plays it again from its page`() = runTest {
        val fake = FakeHistory()
        val coffee = PlayedFrom(PlayedFrom.Kind.ALBUM, "YOUTUBE_PLAYLIST:VLRDCLAK5uy_1", "Coffee Shop Blend", "YouTube Music")
        fake.add(fake.track(1), TODAY, 60, from = coffee)
        fake.add(fake.track(2), TODAY, 64, from = coffee)
        val songs = listOf(fake.track(10), fake.track(11)).map { it.toDomain() }
        var asked: RecentPlay? = null
        cardSongs = { asked = it; songs }
        val vm = viewModel(fake)
        advanceUntilIdle()
        val card = vm.state.value!!.recent.single()
        assertThat((card.play as RecentPlay.Album).streamedPlaylist).isTrue()
        vm.tapRecent(card) {}; advanceUntilIdle()
        assertThat((asked as RecentPlay.Album).albumId).isEqualTo("YOUTUBE_PLAYLIST:VLRDCLAK5uy_1")
        coVerify { player.setQueue(songs, 0, PlaybackSource.Album("Coffee Shop Blend", "YouTube Music", "YOUTUBE_PLAYLIST:VLRDCLAK5uy_1")) }
    }

    @Test fun `offline, an album card with nothing downloaded says so and plays nothing`() = runTest {
        every { connectivity.isConnected() } returns false
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY, 60, from = dummy)
        cardSongs = { listOf(fake.track(10).toDomain()) } // not on the phone
        val vm = viewModel(fake)
        advanceUntilIdle()
        val messages = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.messages.collect { messages += it } }
        runCurrent()
        vm.playRecent(vm.state.value!!.recent[0]); advanceUntilIdle()
        assertThat(messages).containsExactly(TOP_NEEDS_CONNECTION)
        coVerify(exactly = 0) { player.setQueue(any(), any(), any()) }
    }

    @Test fun `an album card whose songs are gone says so`() = runTest {
        val fake = FakeHistory()
        fake.add(fake.track(1), TODAY, 60, from = dummy)
        val vm = viewModel(fake)
        advanceUntilIdle()
        val messages = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.messages.collect { messages += it } }
        runCurrent()
        vm.playRecent(vm.state.value!!.recent[0]); advanceUntilIdle()
        assertThat(messages).containsExactly(CARD_NOTHING_LEFT)
        coVerify(exactly = 0) { player.setQueue(any(), any(), any()) }
    }

    @Test fun `the card of what plays now is marked, and follows the player`() = runTest {
        val fake = FakeHistory()
        val song = fake.track(1)
        fake.add(song, TODAY, 60, from = dummy)
        fake.add(fake.track(2), TODAY, 70)
        val vm = viewModel(fake)
        advanceUntilIdle()
        assertThat(vm.state.value!!.recent.map { it.playing }).containsExactly(false, false)
        playerState.value = PlayerState(currentTrack = song.toDomain(), isPlaying = true, source = PlaybackSource.Album("Dummy", "Portishead"))
        advanceUntilIdle()
        assertThat(vm.state.value!!.recent.map { it.playing }).containsExactly(false, true).inOrder()
        playerState.value = playerState.value.copy(isPlaying = false, playWhenReady = false)
        advanceUntilIdle()
        assertThat(vm.state.value!!.recent.none { it.playing }).isTrue()
    }
}
