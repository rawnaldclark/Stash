package com.stash.feature.library

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.auth.model.AuthState
import com.stash.core.data.album.SavedAlbum
import com.stash.core.data.db.dao.ArtistSummary
import com.stash.core.data.genre.ArtistGenreIndex
import com.stash.core.data.genre.ArtistGenreRepository
import com.stash.core.data.genre.WeightedGenre
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.MusicSource
import com.stash.core.model.PlayerState
import com.stash.core.model.Playlist
import com.stash.core.model.PlaylistType
import com.stash.core.model.Track
import com.stash.data.download.files.LocalImportState
import com.stash.feature.library.SortOrder.ALBUM
import com.stash.feature.library.SortOrder.ALPHABETICAL
import com.stash.feature.library.SortOrder.ARTIST
import com.stash.feature.library.SortOrder.DURATION
import com.stash.feature.library.SortOrder.FILE_SIZE
import com.stash.feature.library.SortOrder.GENRE
import com.stash.feature.library.SortOrder.MOST_PLAYED
import com.stash.feature.library.SortOrder.MOST_SONGS
import com.stash.feature.library.SortOrder.RECENT
import com.stash.feature.library.SortOrder.RECENTLY_PLAYED
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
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
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify

/**
 * Each Library list's own sort through the ViewModel: every order each tab offers, with ties,
 * never-played rows and names in mixed case; which sort each list starts in from what was saved
 * (a list's own pick, else the one sort all lists shared before); and that a pick is saved for
 * its list alone. The orders' own rules: [LibrarySortingTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibraryViewModelSortTest {

    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    // ── The library ─────────────────────────────────────────────────────────

    // In the order the database gives them (newest first): Recently added keeps it.
    private val songs = listOf(
        Track(10, "banana", "Drake", album = "Views", playCount = 3, lastPlayed = 500, durationMs = 200, fileSizeBytes = 3_000),
        Track(11, "Apple", "abba", album = "Gold", durationMs = 300, fileSizeBytes = 1_000),
        Track(12, "apple", "ABBA", album = "Arrival", playCount = 3, lastPlayed = 900, durationMs = 200, fileSizeBytes = 5_000),
        Track(13, "Cherry", "", album = "", durationMs = 100),
        Track(14, "date", "Cher", album = "Believe", playCount = 9, lastPlayed = 100, durationMs = 300, fileSizeBytes = 2_000),
    )

    /** Songs' (and Liked's) order under each of its sorts. */
    private val songOrders = mapOf(
        RECENT to listOf(10L, 11L, 12L, 13L, 14L),
        // "Apple" and "apple" tie: the row id.
        ALPHABETICAL to listOf(11L, 12L, 10L, 13L, 14L),
        // "abba" and "ABBA" are one artist, album by album; the song with no artist last.
        ARTIST to listOf(12L, 11L, 14L, 10L, 13L),
        ALBUM to listOf(12L, 14L, 11L, 10L, 13L),
        // Never played last. Orders by a number leave ties in the order the songs came in.
        MOST_PLAYED to listOf(14L, 10L, 12L, 11L, 13L),
        RECENTLY_PLAYED to listOf(12L, 10L, 14L, 11L, 13L),
        DURATION to listOf(11L, 14L, 10L, 12L, 13L),
        FILE_SIZE to listOf(12L, 10L, 14L, 11L, 13L),
    )

    private val playlists = listOf(
        Playlist(1, "road trip", MusicSource.BOTH, trackCount = 10, dateAdded = 100),
        Playlist(2, "Gym", MusicSource.BOTH, trackCount = 40, dateAdded = 300),
        Playlist(3, "Chill", MusicSource.BOTH, trackCount = 10, dateAdded = 300),
        Playlist(4, "zz pinned", MusicSource.BOTH, trackCount = 1, dateAdded = 999, pinned = true),
        Playlist(5, "Road Trip", MusicSource.BOTH, trackCount = 10, dateAdded = 100),
    )

    private val playlistOrders = mapOf(
        // Pinned first whatever the order.
        RECENT to listOf(4L, 3L, 2L, 1L, 5L),
        ALPHABETICAL to listOf(4L, 3L, 2L, 1L, 5L),
        MOST_SONGS to listOf(4L, 2L, 3L, 1L, 5L),
    )

    // What TrackDao.getAllArtists gives: one row per credit, with the new sort keys.
    private val artistRows = listOf(
        ArtistSummary("Drake", trackCount = 5, totalDurationMs = 300, artUrl = null, latestDateAdded = 900, totalPlays = 3, lastPlayed = 70),
        ArtistSummary("ABBA", trackCount = 9, totalDurationMs = 100, artUrl = null, latestDateAdded = 500, totalPlays = 12, lastPlayed = 50),
        ArtistSummary("cher", trackCount = 2, totalDurationMs = 900, artUrl = null, latestDateAdded = 500, totalPlays = 12, lastPlayed = 70),
        ArtistSummary("Eve", trackCount = 5, totalDurationMs = 900, artUrl = null, latestDateAdded = 100, totalPlays = 0, lastPlayed = null),
    )

    private val artistOrders = mapOf(
        MOST_SONGS to listOf("ABBA", "Drake", "Eve", "cher"),
        ALPHABETICAL to listOf("ABBA", "cher", "Drake", "Eve"),
        RECENT to listOf("Drake", "ABBA", "cher", "Eve"),
        // Eve was never played: last.
        MOST_PLAYED to listOf("ABBA", "cher", "Drake", "Eve"),
        RECENTLY_PLAYED to listOf("cher", "Drake", "ABBA", "Eve"),
        DURATION to listOf("cher", "Eve", "Drake", "ABBA"),
    )

    private fun savedAlbum(id: Long, title: String, artist: String, tracks: Int, added: Long) = SavedAlbum(
        playlistId = id, title = title, artist = artist, artUrl = null, source = MusicSource.SPOTIFY,
        sourceId = "spotify:album:$id", dateAdded = added, trackCount = tracks, downloadedCount = tracks,
    )

    private val albums = listOf(
        savedAlbum(1, "Scorpion", "Drake", tracks = 25, added = 100),
        savedAlbum(2, "Gold", "ABBA", tracks = 19, added = 300),
        savedAlbum(3, "gold", "Abba", tracks = 19, added = 300),
        savedAlbum(4, "Arrival", "", tracks = 10, added = 200),
    )

    private val albumOrders = mapOf(
        RECENT to listOf(2L, 3L, 4L, 1L),
        ALPHABETICAL to listOf(4L, 2L, 3L, 1L),
        // The album with no artist last.
        ARTIST to listOf(2L, 3L, 1L, 4L),
        MOST_SONGS to listOf(1L, 2L, 3L, 4L),
    )

    // ── Every order of every tab ────────────────────────────────────────────

    @Test fun songs_in_every_order() = runTest {
        val vm = buildVm()
        assertThat(songOrders.keys + GENRE).containsExactlyElementsIn(SortList.SONGS.options)
        for ((order, ids) in songOrders) {
            vm.setSortOrder(LibraryTab.TRACKS, order)
            val state = vm.uiState.first { !it.isLoading && it.sorts.songs == order && it.tracks.size == songs.size }
            assertWithMessage("$order").that(state.tracks.map { it.id }).containsExactlyElementsIn(ids).inOrder()
        }
    }

    @Test fun liked_in_every_order() = runTest {
        // Liked in Stash: 10 at 50 and 12 at 70; the rest are synced likes with no like time.
        val liked = songs.map {
            when (it.id) {
                10L -> it.copy(stashLikedAt = 50)
                12L -> it.copy(stashLikedAt = 70)
                else -> it
            }
        }
        val vm = buildVm(liked = liked)
        assertThat(songOrders.keys).containsExactlyElementsIn(SortList.LIKED.options)
        for ((order, ids) in songOrders) {
            vm.setSortOrder(LibraryTab.LIKED, order)
            // Recently liked: the newest like first, then the synced likes as they came.
            val expected = if (order == RECENT) listOf(12L, 10L, 11L, 13L, 14L) else ids
            val shown = vm.likedTracks.first { list -> list.map { it.id } == expected }
            assertWithMessage("$order").that(shown.map { it.id }).containsExactlyElementsIn(expected).inOrder()
        }
    }

    @Test fun playlists_in_every_order() = runTest {
        val vm = buildVm()
        assertThat(playlistOrders.keys).containsExactlyElementsIn(SortList.PLAYLISTS.options)
        for ((order, ids) in playlistOrders) {
            vm.setSortOrder(LibraryTab.PLAYLISTS, order)
            val state = vm.uiState.first { !it.isLoading && it.sorts.playlists == order && it.playlists.size == playlists.size }
            assertWithMessage("$order").that(state.playlists.map { it.id }).containsExactlyElementsIn(ids).inOrder()
        }
    }

    @Test fun artists_in_every_order() = runTest {
        val vm = buildVm()
        assertThat(artistOrders.keys).containsExactlyElementsIn(SortList.ARTISTS.options)
        for ((order, names) in artistOrders) {
            vm.setSortOrder(LibraryTab.ARTISTS, order)
            val state = vm.uiState.first { !it.isLoading && it.sorts.artists == order && it.artists.size == artistRows.size }
            assertWithMessage("$order").that(state.artists.map { it.name }).containsExactlyElementsIn(names).inOrder()
        }
    }

    @Test fun albums_in_every_order() = runTest {
        val vm = buildVm()
        assertThat(albumOrders.keys).containsExactlyElementsIn(SortList.ALBUMS.options)
        for ((order, ids) in albumOrders) {
            vm.setSortOrder(LibraryTab.ALBUMS, order)
            val state = vm.uiState.first { !it.isLoading && it.sorts.albums == order && it.albums.size == albums.size }
            assertWithMessage("$order").that(state.albums.map { it.playlistId }).containsExactlyElementsIn(ids).inOrder()
        }
    }

    @Test fun a_tab_s_sort_leaves_the_other_tabs_as_they_were() = runTest {
        val vm = buildVm()
        vm.setSortOrder(LibraryTab.ARTISTS, RECENTLY_PLAYED)

        val state = vm.uiState.first { !it.isLoading && it.sorts.artists == RECENTLY_PLAYED && it.tracks.isNotEmpty() }

        assertThat(state.sorts).isEqualTo(LibrarySorts().copy(artists = RECENTLY_PLAYED))
        assertThat(state.tracks.map { it.id }).containsExactlyElementsIn(songOrders.getValue(RECENT)).inOrder()
    }

    // ── What each list starts in ────────────────────────────────────────────

    @Test fun a_first_run_starts_each_list_in_its_default() = runTest {
        val vm = buildVm()
        advanceUntilIdle()

        val state = vm.uiState.first { !it.isLoading }

        assertThat(state.sorts).isEqualTo(LibrarySorts(RECENT, RECENT, RECENT, MOST_SONGS, RECENT, RECENT))
    }

    @Test fun an_old_shared_sort_becomes_the_order_each_list_showed_under_it() = runTest {
        // "Most played" under the one shared sort: song counts on Playlists, Artists and Albums,
        // titles on this device.
        val vm = buildVm(store = storeMock(shared = MOST_PLAYED))
        advanceUntilIdle()

        val state = vm.uiState.first { !it.isLoading && it.sorts.songs == MOST_PLAYED }

        assertThat(state.sorts).isEqualTo(
            LibrarySorts(
                songs = MOST_PLAYED, liked = MOST_PLAYED, playlists = MOST_SONGS,
                artists = MOST_SONGS, albums = MOST_SONGS, device = ALPHABETICAL,
            ),
        )
        assertThat(state.artists.map { it.name }).containsExactlyElementsIn(artistOrders.getValue(MOST_SONGS)).inOrder()
    }

    @Test fun a_list_s_own_saved_sort_wins_over_the_old_shared_one() = runTest {
        val vm = buildVm(store = storeMock(shared = ALPHABETICAL, perList = mapOf(SortList.ARTISTS to RECENTLY_PLAYED, SortList.SONGS to FILE_SIZE)))
        advanceUntilIdle()

        val state = vm.uiState.first { !it.isLoading && it.sorts.artists == RECENTLY_PLAYED }

        assertThat(state.sorts).isEqualTo(
            LibrarySorts(
                songs = FILE_SIZE, liked = ALPHABETICAL, playlists = ALPHABETICAL,
                artists = RECENTLY_PLAYED, albums = ALPHABETICAL, device = ALPHABETICAL,
            ),
        )
    }

    @Test fun a_saved_sort_the_list_does_not_offer_falls_back_to_the_shared_one() = runTest {
        // Genre was only ever a Songs order; Artists under the shared Duration was by total length.
        val vm = buildVm(store = storeMock(shared = DURATION, perList = mapOf(SortList.ARTISTS to GENRE, SortList.ALBUMS to ALBUM)))
        advanceUntilIdle()

        val state = vm.uiState.first { !it.isLoading && it.sorts.songs == DURATION }

        assertThat(state.sorts.artists).isEqualTo(DURATION)
        assertThat(state.sorts.albums).isEqualTo(MOST_SONGS)
    }

    @Test fun a_pick_is_saved_for_its_list_alone() = runTest {
        val store = storeMock()
        val vm = buildVm(store = store)

        vm.setSortOrder(LibraryTab.ALBUMS, ARTIST)
        advanceUntilIdle()

        verify(store).setSortOrder(SortList.ALBUMS, ARTIST)
        verify(store, never()).setSortOrder(eq(SortList.SONGS), any())
        verify(store, never()).setSortOrder(eq(SortList.ARTISTS), any())
    }

    @Test fun a_pick_made_before_the_saved_sorts_load_wins_on_its_tab_only() = runTest {
        val vm = buildVm(store = storeMock(shared = MOST_PLAYED))

        // Before init's read has run (nothing has been dispatched yet).
        vm.setSortOrder(LibraryTab.ARTISTS, ALPHABETICAL)
        advanceUntilIdle()

        val state = vm.uiState.first { !it.isLoading && it.sorts.songs == MOST_PLAYED }
        assertThat(state.sorts.artists).isEqualTo(ALPHABETICAL)
        assertThat(state.sorts.playlists).isEqualTo(MOST_SONGS)
    }

    // ── Genre ───────────────────────────────────────────────────────────────

    /** Pixel 5, Dec 30: a song given another artist moved to that artist's genre only when the Library was opened again. */
    @Test fun an_artist_typed_while_the_genre_order_is_open_is_asked_about_at_once() = runTest {
        val genres: ArtistGenreRepository = mock {
            on { genreIndex } doReturn flowOf(ArtistGenreIndex.of(mapOf("Drake" to listOf(WeightedGenre("hip-hop", 1f)))))
        }
        val library = MutableStateFlow(songs)
        val vm = buildVm(library = library, store = storeMock(perList = mapOf(SortList.SONGS to GENRE)), genres = genres)
        backgroundScope.launch { vm.uiState.collect {} }
        suspend fun shownWith(artist: String) {
            library.value = songs.map { if (it.id == 14L) it.copy(artist = artist) else it }
            vm.uiState.first { state -> state.genreSections.isNotEmpty() && state.tracks.any { it.id == 14L && it.artist == artist } }
        }

        shownWith("Cher")
        verify(genres, times(1)).requestRefresh(false) // the order opening; ABBA and Cher were there then

        shownWith("Elbow")
        verify(genres, times(2)).requestRefresh(false)

        shownWith("Drake") // the genre is known
        shownWith("Elbow") // asked about already
        verify(genres, times(2)).requestRefresh(false)
    }

    // ── Kept from before the per-tab sorts ──────────────────────────────────

    @Test fun librarySongCount_is_the_unfiltered_total_regardless_of_source_filter() = runTest {
        val vm = buildVm()
        vm.setSourceFilter(SourceFilter.FLAC)   // narrows the visible list, NOT the hero count

        val state = vm.uiState.first { !it.isLoading && it.sourceFilter == SourceFilter.FLAC }

        assertThat(state.librarySongCount).isEqualTo(songs.size)
    }

    @Test fun cold_start_keeps_all_tracks_visible_when_library_contains_lossless_audio() = runTest {
        val mixedFormats = listOf(
            Track(id = 1L, title = "Lossless", artist = "X", fileFormat = "flac"),
            Track(id = 2L, title = "New OPUS", artist = "X", fileFormat = "opus"),
        )
        val vm = buildVm(tracks = mixedFormats)

        val state = vm.uiState.first { !it.isLoading }

        assertThat(state.sourceFilter).isEqualTo(SourceFilter.ALL)
        assertThat(state.tracks.map { it.id }).containsExactly(1L, 2L)
    }

    // ── Harness (mirrors LibraryViewModelLikedOrderTest) ────────────────────

    /** The saved prefs: [shared] is the old one sort, [perList] each list's own pick. */
    private fun storeMock(
        shared: SortOrder = RECENT,
        perList: Map<SortList, SortOrder> = emptyMap(),
    ): LibraryPreferencesStore = mock {
        onBlocking { getSortOrder() } doReturn shared
        for ((list, order) in perList) onBlocking { getSortOrder(list) } doReturn order
        onBlocking { getSourceFilter() } doReturn SourceFilter.ALL
    }

    private val likedPlaylist = Playlist(
        id = 7L, name = "Liked in Stash", source = MusicSource.SPOTIFY, type = PlaylistType.STASH_LIKED, trackCount = 5,
    )

    private fun buildVm(
        tracks: List<Track> = songs,
        liked: List<Track> = emptyList(),
        store: LibraryPreferencesStore = storeMock(),
        library: Flow<List<Track>> = flowOf(tracks),
        genres: ArtistGenreRepository? = null,
    ): LibraryViewModel {
        val musicRepository: MusicRepository = mock {
            on { getAllTracks() } doReturn library
            on { getLibraryTracksIncludingOnline() } doReturn library
            on { getAllPlaylists() } doReturn flowOf(playlists)
            on { getAllArtists() } doReturn flowOf(artistRows)
            on { getLibraryAlbums() } doReturn flowOf(albums)
            on { getPickablePlaylists() } doReturn flowOf(emptyList())
            on { getRecentlyAdded(any()) } doReturn flowOf(emptyList())
            on { getPlaylistsByType(any()) } doReturn flowOf(emptyList())
            if (liked.isNotEmpty()) {
                on { getPlaylistsByType(eq(PlaylistType.STASH_LIKED)) } doReturn flowOf(listOf(likedPlaylist))
                on { getTracksByPlaylist(eq(7L)) } doReturn flowOf(liked)
                on { getShownTracksByPlaylist(eq(7L)) } doReturn flowOf(liked)
            }
        }
        return LibraryViewModel(
            musicRepository = musicRepository,
            playerRepository = mock { MutableStateFlow(PlayerState()).let { s -> on { playerState } doReturn s; on { shownState } doReturn s } },
            tokenManager = mock {
                on { soundCloudSession } doReturn flowOf(null)
                on { youTubeAuthState } doReturn MutableStateFlow<AuthState>(AuthState.NotConnected)
            },
            spotifyAccounts = mock { on { spotifyAuthState } doReturn MutableStateFlow<AuthState>(AuthState.NotConnected) },
            playlistImageHelper = mock(),
            localImportCoordinator = mock { on { state } doReturn MutableStateFlow<LocalImportState>(LocalImportState.Idle) },
            streamingPreference = mock { on { enabled } doReturn flowOf(false) },
            flacUpgradeEnqueuer = mock(),
            libraryPreferencesStore = store,
            libraryDeepLinkController = com.stash.core.data.navigation.LibraryDeepLinkController(),
            artistImageDao = mock { on { observeAll() } doReturn flowOf(emptyList()) },
            sharedMixRepository = mock { on { observeActiveFollowedIds() }.thenReturn(flowOf(emptyList())) },
            context = RuntimeEnvironment.getApplication(),
            artistGenreRepository = genres,
        )
    }
}
