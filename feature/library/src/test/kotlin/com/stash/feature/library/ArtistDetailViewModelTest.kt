package com.stash.feature.library

import androidx.lifecycle.SavedStateHandle
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.db.entity.ArtistImageEntity
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * Pins the batch (multi-select) contract on [ArtistDetailViewModel]. Mirrors
 * [LikedSongsDetailViewModelTest] — same harness, same idioms — but Artist has
 * NO delete batch: the toolbar exposes only Play next / Add to queue /
 * Add to playlist / Download.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ArtistDetailViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun playSelectedNext_loops_addNext_per_track() = runTest {
        val playerRepo = playerRepoMock()
        val vm = buildVm(playerRepository = playerRepo)
        val tracks = listOf(track(1L), track(2L), track(3L))

        vm.playSelectedNext(tracks)
        runCurrent()

        tracks.forEach { t -> verify(playerRepo).addNext(t) }
    }

    @Test
    fun addSelectedToQueue_uses_batch_overload() = runTest {
        val playerRepo = playerRepoMock()
        val vm = buildVm(playerRepository = playerRepo)
        val tracks = listOf(track(1L), track(2L))

        vm.addSelectedToQueue(tracks)
        runCurrent()

        // batch overload, single call
        verify(playerRepo).addToQueue(tracks)
    }

    @Test
    fun downloadSelected_queues_each_id_and_emits_rollup() = runTest {
        val musicRepo = musicRepoMock()
        val vm = buildVm(musicRepository = musicRepo)
        val ids = listOf(1L, 2L, 3L)

        val messages = collectMessages(vm)
        vm.downloadSelected(ids)
        runCurrent()

        ids.forEach { id -> verify(musicRepo).queueDownload(id) }
        assertEquals(listOf("Queued 3 songs for download."), messages)
    }

    @Test
    fun removeDownloadsForSelected_removes_each_id_and_emits_rollup() = runTest {
        val musicRepo = musicRepoMock()
        val vm = buildVm(musicRepository = musicRepo)
        val ids = listOf(1L, 2L)

        val messages = collectMessages(vm)
        vm.removeDownloadsForSelected(ids)
        runCurrent()

        ids.forEach { id -> verify(musicRepo).removeDownload(id) }
        assertEquals(listOf("Removed downloads for 2 songs."), messages)
    }

    @Test
    fun saveSelectedToPlaylist_adds_each_id_to_target() = runTest {
        val musicRepo = musicRepoMock()
        val vm = buildVm(musicRepository = musicRepo)
        val ids = listOf(1L, 2L)
        val targetPlaylistId = 99L

        vm.saveSelectedToPlaylist(ids, targetPlaylistId)
        runCurrent()

        verify(musicRepo).addTracksToPlaylist(ids, targetPlaylistId)
    }

    @Test
    fun createPlaylistAndAddTracks_creates_once_then_adds_each_to_new_id() = runTest {
        val musicRepo = musicRepoMock()
        val newPlaylistId = 99L
        whenever(musicRepo.createPlaylistWithTracks(eq("My Mix"), any())).thenReturn(newPlaylistId)
        val vm = buildVm(musicRepository = musicRepo)
        val ids = listOf(1L, 2L, 3L)

        vm.createPlaylistAndAddTracks("My Mix", ids)
        runCurrent()

        verify(musicRepo).createPlaylistWithTracks("My Mix", ids)
    }

    @Test
    fun uiState_exposes_photoUrl_from_artist_image_cache() = runTest {
        val artistImageDao = mock<ArtistImageDao> {
            on { observeByName(any()) } doReturn flowOf(
                ArtistImageEntity(
                    artistName = "Artist",
                    imageUrl = "https://yt3.example/photo.jpg",
                    attemptedAt = 1L,
                ),
            )
        }
        val vm = buildVm(artistImageDao = artistImageDao)
        // drop(1): skip the WhileSubscribed initialValue (photoUrl = null)
        // and grab the first state the combine actually computes.
        val state = vm.uiState.drop(1).first()

        assertEquals("https://yt3.example/photo.jpg", state.photoUrl)
    }

    @Test
    fun uiState_photoUrl_is_null_when_no_cache_row_exists() = runTest {
        val vm = buildVm()
        val state = vm.uiState.drop(1).first()

        assertNull(state.photoUrl)
    }

    @Test
    fun downloadSelected_isolates_per_item_failure() = runTest {
        val musicRepo = musicRepoMock()
        // Second item throws; first and third must still be attempted.
        whenever(musicRepo.queueDownload(eq(2L)))
            .thenThrow(RuntimeException("boom"))
        val vm = buildVm(musicRepository = musicRepo)
        val ids = listOf(1L, 2L, 3L)

        val messages = collectMessages(vm)
        vm.downloadSelected(ids)
        runCurrent()

        // All three repo calls happened despite the middle one throwing.
        verify(musicRepo).queueDownload(1L)
        verify(musicRepo).queueDownload(2L)
        verify(musicRepo).queueDownload(3L)
        // Roll-up reflects only the two that succeeded.
        assertEquals(listOf("Queued 2 songs for download."), messages)
    }

    @Test
    fun downloadSelected_counts_only_true_queue_results() = runTest {
        val musicRepo = musicRepoMock()
        whenever(musicRepo.queueDownload(eq(2L))).thenReturn(false)
        val vm = buildVm(musicRepository = musicRepo)

        val messages = collectMessages(vm)
        vm.downloadSelected(listOf(1L, 2L, 3L))
        runCurrent()

        assertEquals(listOf("Queued 2 songs for download."), messages)
    }

    // ------------------------------------------------------------------
    // Playing from the artist page
    // ------------------------------------------------------------------

    /** Songs 1 and 3 are downloaded, 2 and 4 aren't. */
    private val artistSongs = listOf(
        track(1L).copy(filePath = "/music/1.flac", isDownloaded = true),
        track(2L),
        track(3L).copy(filePath = "/music/3.flac", isDownloaded = true),
        track(4L),
    )

    private fun kotlinx.coroutines.test.TestScope.artistVm(
        playerRepo: PlayerRepository,
        online: Boolean,
    ): ArtistDetailViewModel {
        val vm = buildVm(
            playerRepository = playerRepo,
            musicRepository = mock {
                on { getTracksByArtist(any()) } doReturn flowOf(artistSongs)
                on { getPickablePlaylists() } doReturn flowOf(emptyList())
            },
            connectivityMonitor = mock { on { isConnected() } doReturn online },
        )
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        return vm
    }

    @Test
    fun online_tapping_a_song_that_isnt_downloaded_plays_it_with_every_song_queued() = runTest {
        val playerRepo = playerRepoMock()
        val vm = artistVm(playerRepo, online = true)

        vm.playTrack(2L)
        runCurrent()

        verify(playerRepo).setQueue(eq(artistSongs), eq(1), any())
    }

    @Test
    fun offline_tapping_a_song_that_isnt_downloaded_says_why_and_plays_nothing() = runTest {
        val playerRepo = playerRepoMock()
        val vm = artistVm(playerRepo, online = false)
        val messages = collectMessages(vm)

        vm.playTrack(4L)
        runCurrent()

        verify(playerRepo, never()).setQueue(any(), any(), any())
        assertEquals(listOf("No internet connection, and this song isn't downloaded."), messages)
    }

    @Test
    fun offline_tapping_a_downloaded_song_queues_only_the_downloaded_ones() = runTest {
        val playerRepo = playerRepoMock()
        val vm = artistVm(playerRepo, online = false)

        vm.playTrack(3L)
        runCurrent()

        verify(playerRepo).setQueue(eq(listOf(artistSongs[0], artistSongs[2])), eq(1), any())
    }

    @Test
    fun offline_shuffle_with_nothing_downloaded_says_why() = runTest {
        val playerRepo = playerRepoMock()
        val vm = buildVm(
            playerRepository = playerRepo,
            musicRepository = mock {
                on { getTracksByArtist(any()) } doReturn flowOf(listOf(track(2L), track(4L)))
                on { getPickablePlaylists() } doReturn flowOf(emptyList())
            },
            connectivityMonitor = mock { on { isConnected() } doReturn false },
        )
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        val messages = collectMessages(vm)

        vm.shuffleAll()
        runCurrent()

        verify(playerRepo, never()).setQueue(any(), any(), any())
        assertEquals(listOf("None of this artist's songs are downloaded. Connect to play them."), messages)
    }

    // ------------------------------------------------------------------
    // The page's sort
    // ------------------------------------------------------------------

    /** The page's query order (album, then title): the Album sort. */
    private val pageSongs = listOf(
        Track(id = 1L, title = "Zulu", artist = "Artist", album = "A", playCount = 2, dateAdded = 300),
        Track(id = 2L, title = "alpha", artist = "Artist", album = "B", playCount = 0, dateAdded = 100),
        Track(id = 3L, title = "Bravo", artist = "Artist", album = "B", playCount = 9, dateAdded = 300),
    )

    private fun sortStore(saved: SortOrder? = null): LibraryPreferencesStore = mock {
        onBlocking { getSortOrder(SortList.ARTIST_PAGE) } doReturn saved
    }

    private fun sortedVm(store: LibraryPreferencesStore?, playerRepo: PlayerRepository = playerRepoMock()) = buildVm(
        playerRepository = playerRepo,
        musicRepository = mock {
            on { getTracksByArtist(any()) } doReturn flowOf(pageSongs)
            on { getPickablePlaylists() } doReturn flowOf(emptyList())
        },
        libraryPreferencesStore = store,
    )

    @Test
    fun the_page_lists_in_each_of_its_orders() = runTest {
        val vm = sortedVm(sortStore())
        backgroundScope.launch { vm.uiState.collect {} }
        val expected = mapOf(
            SortOrder.ALBUM to listOf(1L, 2L, 3L),
            SortOrder.ALPHABETICAL to listOf(2L, 3L, 1L),
            SortOrder.MOST_PLAYED to listOf(3L, 1L, 2L),
            // The same date: the later row first.
            SortOrder.RECENT to listOf(3L, 1L, 2L),
        )
        assertEquals(SortList.ARTIST_PAGE.options.toSet(), expected.keys)

        for ((order, ids) in expected) {
            vm.setSortOrder(order)
            runCurrent()
            val state = vm.uiState.value
            assertEquals("$order", order, state.sortOrder)
            assertEquals("$order", ids, state.tracks.map { it.id })
        }
    }

    @Test
    fun the_page_opens_in_the_saved_order_never_showing_another_first() = runTest {
        val vm = sortedVm(sortStore(saved = SortOrder.MOST_PLAYED))
        val seen = mutableListOf<List<Long>>()
        backgroundScope.launch { vm.uiState.collect { if (!it.isLoading) seen += it.tracks.map { t -> t.id } } }
        runCurrent()

        assertEquals(listOf(listOf(3L, 1L, 2L)), seen)
        assertEquals(SortOrder.MOST_PLAYED, vm.uiState.value.sortOrder)
    }

    @Test
    fun the_page_opens_by_album_with_nothing_saved() = runTest {
        val vm = sortedVm(sortStore(saved = null))
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()

        assertEquals(SortOrder.ALBUM, vm.uiState.value.sortOrder)
        assertEquals(listOf(1L, 2L, 3L), vm.uiState.value.tracks.map { it.id })
    }

    @Test
    fun a_saved_order_the_page_does_not_offer_opens_by_album() = runTest {
        // Songs' File size was never an artist page order.
        val vm = sortedVm(sortStore(saved = SortOrder.FILE_SIZE))
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()

        assertEquals(SortOrder.ALBUM, vm.uiState.value.sortOrder)
    }

    @Test
    fun a_pick_is_saved_for_every_artist_page() = runTest {
        val store = sortStore()
        val vm = sortedVm(store)

        vm.setSortOrder(SortOrder.RECENT)
        runCurrent()

        verify(store).setSortOrder(SortList.ARTIST_PAGE, SortOrder.RECENT)
    }

    @Test
    fun a_tapped_song_queues_the_page_in_its_shown_order() = runTest {
        val playerRepo = playerRepoMock()
        val vm = sortedVm(sortStore(saved = SortOrder.ALPHABETICAL), playerRepo)
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()

        vm.playTrack(1L)
        runCurrent()

        verify(playerRepo).setQueue(eq(listOf(pageSongs[1], pageSongs[2], pageSongs[0])), eq(2), any())
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun track(id: Long) = Track(id = id, title = "Track $id", artist = "Artist")

    /** Collects [ArtistDetailViewModel.userMessages] into a list for the test. */
    private fun kotlinx.coroutines.test.TestScope.collectMessages(
        vm: ArtistDetailViewModel,
    ): List<String> {
        val messages = mutableListOf<String>()
        backgroundScope.launch { vm.userMessages.collect { messages.add(it) } }
        runCurrent()
        return messages
    }

    private fun playerRepoMock(): PlayerRepository = mock {
        MutableStateFlow(PlayerState()).let { s -> on { playerState } doReturn s; on { shownState } doReturn s }
    }

    private fun musicRepoMock(): MusicRepository = mock {
        on { getTracksByArtist(any()) } doReturn flowOf(emptyList())
        on { getPickablePlaylists() } doReturn flowOf(emptyList())
        onBlocking { queueDownload(any()) } doReturn true
    }

    /**
     * Builds an [ArtistDetailViewModel] for tests. Collaborators default to
     * plain mocks with the minimum stubs for the VM's `stateIn` flow to start
     * without NPEs. The `artistName` route arg is supplied via [SavedStateHandle].
     */
    private fun buildVm(
        playerRepository: PlayerRepository = mock {
            MutableStateFlow(PlayerState()).let { s -> on { playerState } doReturn s; on { shownState } doReturn s }
        },
        musicRepository: MusicRepository = mock {
            on { getTracksByArtist(any()) } doReturn flowOf(emptyList())
            on { getPickablePlaylists() } doReturn flowOf(emptyList())
        },
        artistImageDao: ArtistImageDao = mock {
            on { observeByName(any()) } doReturn flowOf(null)
        },
        savedStateHandle: SavedStateHandle = SavedStateHandle(
            mapOf("artistName" to "Artist"),
        ),
        connectivityMonitor: ConnectivityMonitor = mock { on { isConnected() } doReturn true },
        libraryPreferencesStore: LibraryPreferencesStore? = null,
    ): ArtistDetailViewModel = ArtistDetailViewModel(
        savedStateHandle = savedStateHandle,
        context = RuntimeEnvironment.getApplication(),
        musicRepository = musicRepository,
        playerRepository = playerRepository,
        artistImageDao = artistImageDao,
        connectivityMonitor = connectivityMonitor,
        libraryPreferencesStore = libraryPreferencesStore,
    )
}
