package com.stash.feature.library

import com.google.common.truth.Truth.assertThat
import com.stash.core.auth.TokenManager
import com.stash.core.auth.model.AuthState
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlaybackSource
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
import com.stash.data.download.files.LocalImportState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking

/**
 * The Library header's Shuffle on Songs plays what Songs shows, in Stream only and in Download mode. In Download
 * mode it used to play every downloaded song, whatever the filter or the search had narrowed the list to.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModelShuffleSongsTest {

    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val opus = Track(id = 1L, title = "Climb", artist = "Laura Misch", isDownloaded = true, fileFormat = "opus")
    private val flac = Track(id = 2L, title = "Currents", artist = "Tame Impala", isDownloaded = true, fileFormat = "flac")
    private val flac2 = Track(id = 3L, title = "Dummy", artist = "Portishead", isDownloaded = true, fileFormat = "flac")
    private val online = Track(id = 4L, title = "Sky", artist = "Laura Misch", isDownloaded = false)

    /** Whether the player found downloaded songs to shuffle. */
    private var hasDownloads = true
    private val player: PlayerRepository by lazy {
        mock<PlayerRepository> {
            val state = MutableStateFlow(PlayerState())
            on { playerState } doReturn state
            on { shownState } doReturn state
            onBlocking { shuffleLibrary() } doReturn hasDownloads
        }
    }

    @Test fun download_mode_shuffles_only_what_the_filter_shows() = runTest {
        val vm = buildVm(listOf(opus, flac, flac2), streaming = false)
        vm.setSourceFilter(SourceFilter.FLAC)
        val state = vm.uiState.first { !it.isLoading && it.sourceFilter == SourceFilter.FLAC }

        shuffle(vm, state)

        assertThat(queued()).containsExactly(2L, 3L)
        verifyBlocking(player, never()) { shuffleLibrary() }
    }

    @Test fun download_mode_shuffles_only_what_the_search_shows() = runTest {
        val vm = buildVm(listOf(opus, flac, flac2), streaming = false)
        vm.setSearchQuery("misch")
        val state = vm.uiState.first { !it.isLoading && it.searchQuery == "misch" }

        shuffle(vm, state)

        assertThat(queued()).containsExactly(1L)
        verifyBlocking(player, never()) { shuffleLibrary() }
    }

    @Test fun download_mode_with_nothing_narrowed_shuffles_every_download() = runTest {
        val vm = buildVm(listOf(opus, flac, flac2), streaming = false)
        val state = vm.uiState.first { !it.isLoading }

        val said = shuffle(vm, state)

        verifyBlocking(player) { shuffleLibrary() }
        verifyBlocking(player, never()) { setQueue(any(), any(), any()) }
        assertThat(said).isEmpty()
    }

    @Test fun download_mode_with_nothing_downloaded_says_so() = runTest {
        hasDownloads = false
        val vm = buildVm(emptyList(), streaming = false)
        val state = vm.uiState.first { !it.isLoading }

        assertThat(shuffle(vm, state).single()).startsWith("Nothing downloaded to shuffle yet")
    }

    @Test fun a_filter_on_songs_does_not_narrow_the_other_pages_in_download_mode() = runTest {
        // The page shows no filter, so nothing there says why most songs would be missing.
        val vm = buildVm(listOf(opus, flac, flac2), streaming = false)
        vm.setSourceFilter(SourceFilter.FLAC)
        vm.selectTab(LibraryTab.PLAYLISTS)
        val state = vm.uiState.first { !it.isLoading && it.activeTab == LibraryTab.PLAYLISTS && it.sourceFilter == SourceFilter.FLAC }

        shuffle(vm, state)

        verifyBlocking(player) { shuffleLibrary() }
    }

    @Test fun stream_only_shuffles_online_songs_too() = runTest {
        val vm = buildVm(listOf(opus, flac, online), streaming = true)
        val state = vm.uiState.first { !it.isLoading && it.streamingMode }

        shuffle(vm, state)

        assertThat(queued()).containsExactly(1L, 2L, 4L)
        verifyBlocking(player, never()) { shuffleLibrary() }
    }

    @Test fun stream_only_shuffles_only_what_the_filter_shows() = runTest {
        val vm = buildVm(listOf(opus, flac, online), streaming = true)
        vm.setSourceFilter(SourceFilter.ONLINE)
        val state = vm.uiState.first { !it.isLoading && it.streamingMode && it.sourceFilter == SourceFilter.ONLINE }

        shuffle(vm, state)

        assertThat(queued()).containsExactly(4L)
    }

    @Test fun a_search_with_no_match_says_so_and_leaves_the_queue_alone() = runTest {
        for (streaming in listOf(false, true)) {
            val vm = buildVm(listOf(opus, flac), streaming = streaming)
            vm.setSearchQuery("zzz")
            val state = vm.uiState.first { !it.isLoading && it.searchQuery == "zzz" && it.streamingMode == streaming }

            assertThat(shuffle(vm, state)).containsExactly("No songs match “zzz”")
        }
        verifyBlocking(player, never()) { setQueue(any(), any(), any()) }
        verifyBlocking(player, never()) { shuffleLibrary() }
    }

    @Test fun an_empty_library_in_stream_only_says_so() = runTest {
        val vm = buildVm(emptyList(), streaming = true)
        val state = vm.uiState.first { !it.isLoading && it.streamingMode }

        assertThat(shuffle(vm, state)).containsExactly("No songs yet")
        verifyBlocking(player, never()) { setQueue(any(), any(), any()) }
    }

    @Test fun a_big_list_is_queued_whole_each_song_once() = runTest {
        // The player keeps the order and holds 500 of them at a time (PlayerRepositoryBigQueueTest).
        val library = (1L..5_000L).map { Track(id = it, title = "T$it", artist = "A", isDownloaded = true, fileFormat = "flac") }
        val vm = buildVm(library, streaming = false)
        vm.setSourceFilter(SourceFilter.FLAC)
        val state = vm.uiState.first { !it.isLoading && it.sourceFilter == SourceFilter.FLAC }

        shuffle(vm, state)

        val ids = queued()
        assertThat(ids).hasSize(5_000)
        assertThat(ids.toSet()).hasSize(5_000)
        assertThat(ids).isNotEqualTo(state.tracks.map { it.id })
    }

    // ── harness (mirrors LibraryViewModelSourceFilterTest) ────────────────

    /** Taps Shuffle as the screen showing [state] does; returns what the snackbar said. */
    private fun TestScope.shuffle(vm: LibraryViewModel, state: LibraryUiState): List<String> {
        val said = mutableListOf<String>()
        val listening = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { vm.userMessages.collect { said += it } }
        vm.shuffleSongs(state, emptyLibrary = "No songs yet")
        advanceUntilIdle()
        listening.cancel()
        return said
    }

    /** The ids of the queue the player was given, started from its first song. */
    private fun queued(): List<Long> {
        val tracks = argumentCaptor<List<Track>>()
        verifyBlocking(player) { setQueue(tracks.capture(), eq(0), eq(PlaybackSource.Library)) }
        return tracks.firstValue.map { it.id }
    }

    private fun buildVm(tracks: List<Track>, streaming: Boolean): LibraryViewModel {
        val musicRepository: MusicRepository = mock {
            on { getAllTracks() } doReturn flowOf(tracks)
            on { getLibraryTracksIncludingOnline() } doReturn flowOf(tracks)
            on { getAllPlaylists() } doReturn flowOf(emptyList())
            on { getAllArtists() } doReturn flowOf(emptyList())
            on { getLibraryAlbums() } doReturn flowOf(emptyList())
            on { getPickablePlaylists() } doReturn flowOf(emptyList())
            on { getRecentlyAdded(any()) } doReturn flowOf(emptyList())
        }
        return LibraryViewModel(
            musicRepository = musicRepository,
            playerRepository = player,
            tokenManager = mock<TokenManager> {
                on { youTubeAuthState } doReturn MutableStateFlow<AuthState>(AuthState.NotConnected)
            },
            spotifyAccounts = mock { on { spotifyAuthState } doReturn MutableStateFlow<AuthState>(AuthState.NotConnected) },
            playlistImageHelper = mock(),
            localImportCoordinator = mock { on { state } doReturn MutableStateFlow<LocalImportState>(LocalImportState.Idle) },
            streamingPreference = mock { on { enabled } doReturn flowOf(streaming) },
            flacUpgradeEnqueuer = mock(),
            libraryPreferencesStore = mock {
                onBlocking { getSortOrder() } doReturn SortOrder.RECENT
                onBlocking { getSourceFilter() } doReturn SourceFilter.ALL
            },
            libraryDeepLinkController = com.stash.core.data.navigation.LibraryDeepLinkController(),
            artistImageDao = mock { on { observeAll() } doReturn flowOf(emptyList()) },
            sharedMixRepository = mock { on { observeActiveFollowedIds() } doReturn flowOf(emptyList()) },
        )
    }
}
