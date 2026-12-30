package com.stash.feature.library

import com.google.common.truth.Truth.assertThat
import com.stash.core.auth.TokenManager
import com.stash.core.auth.model.AuthState
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlaybackSource
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
import com.stash.data.download.files.LocalImportState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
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
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify

/**
 * NON_FLAC source filter — the batch-upgrade worklist (spec 2026-07-22 §3) — plus the
 * Downloaded / Online filters, the FLAC filter's sample rates, and the Songs-tap queue following
 * the Stream-only switch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibraryViewModelSourceFilterTest {

    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val downloadedOpus =
        Track(id = 1L, title = "A", artist = "X", isDownloaded = true, fileFormat = "opus")
    private val downloadedFlac =
        Track(id = 2L, title = "B", artist = "X", isDownloaded = true, fileFormat = "flac")
    private val streamOnlyOpus =
        Track(id = 3L, title = "C", artist = "X", isDownloaded = false, fileFormat = "opus")

    @Test fun non_flac_keeps_only_downloaded_lossy_tracks() = runTest {
        val vm = buildVm(musicRepoMock(listOf(downloadedOpus, downloadedFlac, streamOnlyOpus)))
        vm.setSourceFilter(SourceFilter.NON_FLAC)

        val state = vm.uiState.first { !it.isLoading && it.sourceFilter == SourceFilter.NON_FLAC }

        assertThat(state.tracks.map { it.id }).containsExactly(1L)
    }

    // ── FLAC, one sample rate ─────────────────────────────────────────────

    private fun flac(id: Long, rateHz: Int?, bits: Int? = 24, format: String = "flac", downloaded: Boolean = true) =
        Track(
            id = id, title = "T$id", artist = "X", isDownloaded = downloaded, fileFormat = format,
            sampleRateHz = rateHz, bitsPerSample = bits,
        )

    private val everyRate = listOf(
        flac(10L, 192_000), flac(11L, 44_100, bits = 16), flac(12L, 96_000), flac(13L, 48_000),
        // Not read yet, and a file that gave nonsense: both are "unknown".
        flac(14L, null, bits = null), flac(15L, 0),
        // 24-bit at a CD's rate goes by its rate; so does any other lossless file.
        flac(16L, 44_100), flac(17L, 96_000, format = "ALAC"),
        // Neither is a FLAC on the phone.
        flac(18L, 48_000, format = "opus"), flac(19L, 88_200, downloaded = false),
    )

    @Test fun flac_offers_the_rates_the_library_has_lowest_first_and_unknown_last() = runTest {
        val vm = buildVm(musicRepoMock(everyRate))
        vm.setSourceFilter(SourceFilter.FLAC)

        val state = vm.uiState.first { !it.isLoading && it.sourceFilter == SourceFilter.FLAC }

        assertThat(state.flacRates).containsExactly(44_100, 48_000, 96_000, 192_000, UNKNOWN_FLAC_RATE).inOrder()
        assertThat(state.flacRate).isNull()
        assertThat(state.tracks.map { it.id }).containsExactly(10L, 11L, 12L, 13L, 14L, 15L, 16L, 17L)
    }

    @Test fun a_picked_rate_keeps_only_its_flacs_and_every_rate_stays_on_offer() = runTest {
        val vm = buildVm(musicRepoMock(everyRate))
        vm.setFlacRate(96_000)

        val state = vm.uiState.first { !it.isLoading && it.flacRate == 96_000 }

        assertThat(state.sourceFilter).isEqualTo(SourceFilter.FLAC)
        assertThat(state.tracks.map { it.id }).containsExactly(12L, 17L)
        assertThat(state.flacRates).hasSize(5)
    }

    @Test fun every_flac_is_under_one_of_the_rates() = runTest {
        val vm = buildVm(musicRepoMock(everyRate))
        vm.setSourceFilter(SourceFilter.FLAC)
        val all = vm.uiState.first { !it.isLoading && it.sourceFilter == SourceFilter.FLAC }

        val byRate = all.flacRates.flatMap { rate ->
            vm.setFlacRate(rate)
            vm.uiState.first { it.flacRate == rate }.tracks.map { it.id }
        }

        assertThat(byRate).containsExactlyElementsIn(all.tracks.map { it.id })
    }

    @Test fun leaving_flac_forgets_the_rate() = runTest {
        val vm = buildVm(musicRepoMock(everyRate))
        vm.setFlacRate(48_000)
        vm.setSourceFilter(SourceFilter.ALL)
        val all = vm.uiState.first { !it.isLoading && it.sourceFilter == SourceFilter.ALL }
        assertThat(all.flacRates).isEmpty()

        vm.setSourceFilter(SourceFilter.FLAC)
        val flac = vm.uiState.first { it.sourceFilter == SourceFilter.FLAC }
        assertThat(flac.flacRate).isNull()
        assertThat(flac.tracks).hasSize(8)
    }

    @Test fun the_saved_rate_comes_back_with_the_flac_filter() = runTest {
        val vm = buildVm(musicRepoMock(everyRate), savedFilter = SourceFilter.FLAC, savedFlacRate = 192_000)

        val state = vm.uiState.first { !it.isLoading && it.sourceFilter == SourceFilter.FLAC }

        assertThat(state.flacRate).isEqualTo(192_000)
        assertThat(state.tracks.map { it.id }).containsExactly(10L)
    }

    @Test fun rates_are_written_the_usual_way() {
        assertThat(listOf(44_100, 48_000, 88_200, 96_000, 176_400, 192_000, 22_050).map(::flacRateLabel)).containsExactly(
            "44.1 kHz", "48 kHz", "88.2 kHz", "96 kHz", "176.4 kHz", "192 kHz", "22.05 kHz",
        ).inOrder()
    }

    @Test fun downloaded_keeps_only_tracks_on_the_phone() = runTest {
        val vm = buildVm(musicRepoMock(listOf(downloadedOpus, downloadedFlac, streamOnlyOpus)), streaming = true)
        vm.setSourceFilter(SourceFilter.DOWNLOADED)

        val state = vm.uiState.first { !it.isLoading && it.sourceFilter == SourceFilter.DOWNLOADED }

        assertThat(state.tracks.map { it.id }).containsExactly(1L, 2L)
    }

    @Test fun online_keeps_only_tracks_not_downloaded() = runTest {
        val vm = buildVm(musicRepoMock(listOf(downloadedOpus, downloadedFlac, streamOnlyOpus)), streaming = true)
        vm.setSourceFilter(SourceFilter.ONLINE)

        val state = vm.uiState.first { !it.isLoading && it.sourceFilter == SourceFilter.ONLINE }

        assertThat(state.tracks.map { it.id }).containsExactly(3L)
    }

    @Test fun saved_online_filter_reads_as_all_in_download_mode() = runTest {
        // A Stream-only user picked Online, then switched Download mode on: every row is
        // downloaded and the chip is hidden, so the saved filter must not empty the list.
        val vm = buildVm(musicRepoMock(listOf(downloadedOpus, downloadedFlac)), streaming = false)
        vm.setSourceFilter(SourceFilter.ONLINE)

        val state = vm.uiState.first { !it.isLoading && it.tracks.isNotEmpty() }

        assertThat(state.sourceFilter).isEqualTo(SourceFilter.ALL)
        assertThat(state.tracks.map { it.id }).containsExactly(1L, 2L)
    }

    @Test fun stream_only_tap_on_downloaded_row_queues_the_whole_list() = runTest {
        val playerRepo = mock<PlayerRepository> { MutableStateFlow(PlayerState()).let { s -> on { playerState } doReturn s; on { shownState } doReturn s } }
        val list = listOf(downloadedOpus, streamOnlyOpus, downloadedFlac)
        val vm = buildVm(musicRepoMock(list), streaming = true, playerRepository = playerRepo)

        vm.playTrack(downloadedFlac, list)
        dispatcher.scheduler.advanceUntilIdle()

        verify(playerRepo).playSongFromList(list, 2, source = PlaybackSource.Library)
    }

    @Test fun download_mode_tap_on_downloaded_row_queues_only_downloaded_rows() = runTest {
        val playerRepo = mock<PlayerRepository> { MutableStateFlow(PlayerState()).let { s -> on { playerState } doReturn s; on { shownState } doReturn s } }
        val list = listOf(downloadedOpus, streamOnlyOpus, downloadedFlac)
        val vm = buildVm(musicRepoMock(list), streaming = false, playerRepository = playerRepo)

        vm.playTrack(downloadedFlac, list)
        dispatcher.scheduler.advanceUntilIdle()

        verify(playerRepo).playSongFromList(listOf(downloadedOpus, downloadedFlac), 1, source = PlaybackSource.Library)
    }

    // ── harness (mirrors LibraryViewModelSortTest) ────────────────────────
    private fun musicRepoMock(allTracks: List<Track>): MusicRepository = mock {
        on { getAllTracks() } doReturn flowOf(allTracks)
        on { getLibraryTracksIncludingOnline() } doReturn flowOf(allTracks)
        on { getAllPlaylists() } doReturn flowOf(emptyList())
        on { getAllArtists() } doReturn flowOf(emptyList())
        on { getLibraryAlbums() } doReturn flowOf(emptyList())
        on { getPickablePlaylists() } doReturn flowOf(emptyList())
        on { getRecentlyAdded(any()) } doReturn flowOf(emptyList())
    }

    private fun buildVm(
        musicRepository: MusicRepository,
        streaming: Boolean = false,
        savedFilter: SourceFilter = SourceFilter.ALL,
        savedFlacRate: Int? = null,
        playerRepository: PlayerRepository = mock { MutableStateFlow(PlayerState()).let { s -> on { playerState } doReturn s; on { shownState } doReturn s } },
    ): LibraryViewModel = LibraryViewModel(
        musicRepository = musicRepository,
        playerRepository = playerRepository,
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
            onBlocking { getSourceFilter() } doReturn savedFilter
            onBlocking { getFlacRate() } doReturn savedFlacRate
        },
        libraryDeepLinkController = com.stash.core.data.navigation.LibraryDeepLinkController(),
        artistImageDao = mock { on { observeAll() } doReturn flowOf(emptyList()) },
        sharedMixRepository = org.mockito.kotlin.mock { on { observeActiveFollowedIds() }.thenReturn(kotlinx.coroutines.flow.flowOf(emptyList())) },
        context = RuntimeEnvironment.getApplication(),
    )
}
