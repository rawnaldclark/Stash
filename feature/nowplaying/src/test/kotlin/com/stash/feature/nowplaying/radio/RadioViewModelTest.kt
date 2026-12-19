package com.stash.feature.nowplaying.radio

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.ArtistSummary
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.social.LikeCoordinator
import com.stash.core.media.PlayerRepository
import com.stash.core.media.radio.InternetStation
import com.stash.core.media.radio.RadioFavourites
import com.stash.core.media.radio.RadioPick
import com.stash.core.media.radio.StationDirectory
import com.stash.core.media.radio.StationFilter
import com.stash.core.model.MusicSource
import com.stash.core.model.Playlist
import com.stash.core.model.Track
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.TrackSummary
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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

@OptIn(ExperimentalCoroutinesApi::class)
class RadioViewModelTest {
    private val music = mockk<MusicRepository>(relaxed = true)
    private val dao = mockk<TrackDao>()
    private val likes = mockk<LikeCoordinator>(relaxed = true)
    private val player = mockk<PlayerRepository>(relaxed = true)
    private val api = mockk<YTMusicApiClient>()
    private val directory = mockk<StationDirectory>()
    private val favourites = mockk<RadioFavourites>(relaxUnitFun = true) {
        every { stations } returns flowOf(emptyList())
    }
    private val streaming = mockk<StreamingPreference> {
        every { enabled } returns flowOf(true)
        coEvery { current() } returns true
    }
    private val vm = RadioViewModel(music, dao, player, likes, api, mockk(), directory, favourites, streaming)

    @Before fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        coEvery { dao.getRecentlyPlayed(any()) } returns listOf(TrackEntity(title = "Song", artist = "Artist"))
        every { music.getAllArtists() } returns flowOf(listOf(ArtistSummary("Artist", 2, 0, null)))
        every { music.getAllPlaylists() } returns flowOf(listOf(
            Playlist(1, "Empty", MusicSource.LOCAL),
            Playlist(2, "Hidden", MusicSource.LOCAL, userHidden = true, trackCount = 4),
            Playlist(3, "Mix", MusicSource.LOCAL, trackCount = 2),
        ))
    }

    @After fun cleanup() = Dispatchers.resetMain()

    @Test fun `songs artists and nonempty visible playlists directly open the shared station builder`() = runTest {
        vm.refresh()
        advanceUntilIdle()
        val library = checkNotNull(vm.library.value)
        val picks = library.recent + library.artists + library.playlists
        assertThat(picks).containsExactly(
            RadioPick.Song("Song", "Artist"), RadioPick.Artist("Artist"), RadioPick.Playlist(3, "Mix"),
        )
        picks.forEach {
            vm.pick(it)
            verify { player.requestRadio(it, false) }
        }
    }

    @Test fun `selecting a broadcast match keeps the exact version for an existing and new playlist`() = runTest {
        val song = TrackSummary("AAAAAAAAAAA", "Song", "Artist", "First", 121.0, null)
        coEvery { api.searchSongs("Artist - Song") } returns listOf(
            song, song, song.copy(videoId = "BBBBBBBBBBB", album = "Live"), song.copy(videoId = ""),
        )
        val choices = checkNotNull(vm.findSong("Artist - Song"))
        assertThat(choices.map { it.album }).containsExactly("First", "Live").inOrder()
        coEvery { music.ensureExactTrackPersisted(match { it.youtubeId == "BBBBBBBBBBB" && it.durationMs == 121000L }) } returns 42L
        coEvery { music.createPlaylist("New") } returns 8L
        vm.save(choices.last(), RadioSave.Playlist(3))
        vm.save(choices.last(), RadioSave.NewPlaylist("New"))
        advanceUntilIdle()
        coVerify { music.addTrackToPlaylist(42, 3) }
        coVerify { music.addTrackToPlaylist(42, 8) }
        coVerify(exactly = 0) { music.ensureTrackPersisted(any()) }
    }

    @Test fun `a known radio song saves to Liked Songs by its persisted id, without a search`() = runTest {
        val song = Track(id = 7, title = "A", artist = "B")
        coEvery { music.ensureTrackPersisted(song) } returns 7L
        vm.save(song, RadioSave.Liked)
        advanceUntilIdle()
        coVerify { likes.setLiked(7, true) }
        coVerify(exactly = 0) { api.searchSongs(any()) }
    }

    @Test fun `failed song persistence never creates an empty playlist`() = runTest {
        coEvery { music.ensureTrackPersisted(any()) } throws IllegalStateException()
        vm.save(Track(title = "A", artist = "B"), RadioSave.NewPlaylist("New"))
        advanceUntilIdle()
        coVerify(exactly = 0) { music.createPlaylist(any()) }
    }

    @Test fun `Download mode never queries the directory even for a pending search`() = runTest {
        coEvery { streaming.current() } returns false
        assertThat(vm.choices(StationFilter.GENRE)).isEmpty()
        assertThat(vm.stations(StationFilter.NAME, "Jazz")).isEmpty()
        coVerify(exactly = 0) { directory.choices(any()) }
        coVerify(exactly = 0) { directory.search(any(), any()) }
    }

    @Test fun `genre browsing puts common formats ahead of place tags without dropping niche tags`() = runTest {
        coEvery { directory.choices(StationFilter.GENRE) } returns listOf("USA", "Pop", "Chiptune", "Jazz")
        assertThat(vm.choices(StationFilter.GENRE)).containsExactly("Pop", "Jazz", "USA", "Chiptune").inOrder()
    }

    @Test fun `starring a station only changes the station registry`() = runTest {
        val station = InternetStation("City FM", "https://city.example.org/fm")
        vm.setFavourite(station, true)
        advanceUntilIdle()
        coVerify { favourites.setFavourite(station, true) }
        coVerify(exactly = 0) { player.tuneIn(any()) }
        coVerify(exactly = 0) { likes.setLiked(any(), any()) }
    }

    @Test fun `a directory station goes to the live player and never the song engine`() = runTest {
        val fm = InternetStation("FM", "https://radio.example.org/live")
        coEvery { directory.search(StationFilter.GENRE, "jazz") } returns listOf(fm)
        vm.tuneIn(checkNotNull(vm.stations(StationFilter.GENRE, "jazz")).single())
        advanceUntilIdle()
        coVerify { player.tuneIn(fm) }
        verify(exactly = 0) { player.requestRadio(any(), any()) }
    }
}
