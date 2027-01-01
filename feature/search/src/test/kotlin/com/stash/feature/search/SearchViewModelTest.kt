package com.stash.feature.search

import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import com.stash.core.data.discovery.QobuzAlbumSearch
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.media.PlayerRepository
import com.stash.core.media.StreamRoutingResult
import com.stash.core.media.actions.TrackActionsDelegate
import com.stash.core.media.preview.PreviewState
import com.stash.core.model.TrackItem
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.AlbumSource
import com.stash.data.ytmusic.model.AlbumSummary
import com.stash.data.ytmusic.model.ArtistSummary
import com.stash.data.ytmusic.model.SearchAllResults
import com.stash.data.ytmusic.model.SearchResultSection
import com.stash.data.ytmusic.model.TrackSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever

/**
 * Unit tests for [SearchViewModel] — pin the search-query pipeline.
 *
 * The preview/download paths were extracted to
 * [com.stash.core.media.actions.TrackActionsDelegate] in the Album Discovery
 * phase-1 migration; coverage for cache hits, extractor misses, yt-dlp retry,
 * download success/failure, refresh, etc. lives in `TrackActionsDelegateTest`.
 * This file only exercises the parts still owned by the VM:
 *
 *  1. Blank / below-min-length queries emit [SearchStatus.Idle] without a
 *     [YTMusicApiClient.searchAll] call.
 *  2. A typed-past-the-minimum query triggers `searchAll` after the 300 ms
 *     debounce window.
 *  3. A new keystroke mid-search cancels the previous in-flight call
 *     ([flatMapLatest]).
 *  4. A thrown `searchAll` surfaces a snackbar message on
 *     [SearchViewModel.userMessages].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun `blank or short query emits Idle without calling searchAll`() = runTest {
        val api = mock<YTMusicApiClient>()
        val vm = newVm(api = api)

        vm.onQueryChanged("")
        advanceUntilIdle()
        assertEquals(SearchStatus.Idle, vm.uiState.value.status)

        vm.onQueryChanged("a") // below MIN_QUERY_LENGTH (2)
        advanceUntilIdle()
        assertEquals(SearchStatus.Idle, vm.uiState.value.status)

        verify(api, never()).searchAll(any())
    }

    @Test
    fun `onQueryChanged triggers searchAll after debounce`() = runTest {
        val api = mock<YTMusicApiClient>()
        whenever(api.searchAll(eq("abc"))).doReturn(SearchAllResults(emptyList()))
        val vm = newVm(api = api)

        vm.onQueryChanged("abc")
        // Before the debounce, no call should have gone out yet.
        advanceTimeBy(100)
        verify(api, never()).searchAll(any())

        advanceUntilIdle()
        verify(api, atLeastOnce()).searchAll(eq("abc"))
    }

    @Test
    fun `flatMapLatest cancels prior query on new keystroke`() = runTest {
        val api = mock<YTMusicApiClient>()
        val neverCompletes = CompletableDeferred<SearchAllResults>()
        // First query: suspend forever so flatMapLatest has something to cancel.
        whenever(api.searchAll(eq("foo"))).doSuspendableAnswer {
            neverCompletes.await()
        }
        whenever(api.searchAll(eq("foobar"))).doReturn(SearchAllResults(emptyList()))

        val vm = newVm(api = api)

        vm.onQueryChanged("foo")
        // Drive past the 300 ms debounce so the first search actually launches,
        // but not past its completion (it never completes).
        advanceTimeBy(400)
        vm.onQueryChanged("foobar")
        advanceUntilIdle()

        // The second query resolved — i.e. the first one was cancelled.
        verify(api, atLeastOnce()).searchAll(eq("foobar"))
    }

    @Test
    fun `an error shows plain words on the error screen, without a second snackbar`() = runTest {
        val api = mock<YTMusicApiClient>()
        whenever(api.searchAll(any())).doSuspendableAnswer {
            throw RuntimeException("boom")
        }
        val vm = newVm(api = api)
        vm.userMessages.test {
            vm.onQueryChanged("abc")
            advanceUntilIdle()
            assertEquals(SearchStatus.Error(SearchErrorCopy.NO_ANSWER), vm.uiState.value.status)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    /**
     * YouTube Music not answering used to come back as an empty answer, so an
     * offline search showed "No results" with no Retry.
     */
    @Test
    fun `a search YouTube never answered is an offline error, not No results`() = runTest {
        val api = mock<YTMusicApiClient>()
        whenever(api.searchAll(any())).doSuspendableAnswer {
            throw com.stash.data.ytmusic.SearchUnavailableException(statusCode = -1)
        }
        val vm = newVm(api = api)

        vm.onQueryChanged("abc")
        advanceUntilIdle()

        assertEquals(SearchStatus.Error(SearchErrorCopy.OFFLINE), vm.uiState.value.status)
    }

    /**
     * A failed search was a dead end: no Retry, and the same text typed again
     * was dropped by distinctUntilChanged. Retry and the keyboard Search key
     * now run it again.
     */
    @Test
    fun `retry and the Search key re-run a failed query`() = runTest {
        val api = mock<YTMusicApiClient>()
        whenever(api.searchAll(any())).doSuspendableAnswer {
            throw java.net.UnknownHostException("Unable to resolve host music.youtube.com")
        }
        val vm = newVm(api = api)
        vm.onQueryChanged("abc")
        advanceUntilIdle()
        val error = vm.uiState.value.status as SearchStatus.Error
        assertEquals("No internet connection, or YouTube Music can't be reached.", error.message)

        vm.retry()
        advanceUntilIdle()
        verify(api, org.mockito.kotlin.times(2)).searchAll(eq("abc"))

        vm.onSearchCommitted()
        advanceUntilIdle()
        verify(api, org.mockito.kotlin.times(3)).searchAll(eq("abc"))
    }

    /**
     * After process death the Search tab came back blank. The query now lives
     * in SavedStateHandle: typing writes it, and a restored ViewModel shows it
     * and searches it again.
     */
    @Test
    fun `typing saves the query for process death`() = runTest {
        val handle = SavedStateHandle()
        val vm = newVm(savedStateHandle = handle)

        vm.onQueryChanged("radiohead")

        assertEquals("radiohead", handle.get<String>(SearchViewModel.KEY_QUERY))
    }

    @Test
    fun `a restored query is shown and searched again`() = runTest {
        val api = mock<YTMusicApiClient>()
        whenever(api.searchAll(eq("radiohead"))).doReturn(SearchAllResults(emptyList()))
        val vm = newVm(
            api = api,
            savedStateHandle = SavedStateHandle(mapOf(SearchViewModel.KEY_QUERY to "radiohead")),
        )

        assertEquals("radiohead", vm.uiState.value.query)
        advanceUntilIdle()
        verify(api, atLeastOnce()).searchAll(eq("radiohead"))
        assertEquals(SearchStatus.Empty, vm.uiState.value.status)
    }

    // ------------------------------------------------------------------
    // Task 20: onResultTap — streaming on vs off
    // ------------------------------------------------------------------

    @Test
    fun `onResultTap in Download mode still plays the full stream, never the preview`() = runTest {
        // The Download switch decides what sync writes to disk, never what
        // plays. (Until 2026-09-17 a tap with streaming off played a 30 s
        // preview instead.)
        val delegate = stubDelegate()
        val playerRepository = mock<PlayerRepository> {
            onBlocking { playFromStream(any()) } doReturn StreamRoutingResult.Item(
                androidx.media3.common.MediaItem.fromUri("https://example/song"),
            )
        }
        val streamingPreference = mock<StreamingPreference> {
            onBlocking { current() } doReturn false
        }
        val vm = newVm(
            delegate = delegate,
            playerRepository = playerRepository,
            streamingPreference = streamingPreference,
        )

        vm.onResultTap(sampleTrack())
        advanceUntilIdle()

        verifyBlocking(playerRepository) { playFromStream(any()) }
        verify(delegate, never()).previewTrack(any())
    }

    @Test
    fun `onResultTap streaming on calls playFromStream not preview`() = runTest {
        val delegate = stubDelegate()
        val playerRepository = mock<PlayerRepository> {
            onBlocking { playFromStream(any()) } doReturn StreamRoutingResult.Item(
                androidx.media3.common.MediaItem.fromUri("https://example/song"),
            )
        }
        val streamingPreference = mock<StreamingPreference> {
            onBlocking { current() } doReturn true
        }
        val vm = newVm(
            delegate = delegate,
            playerRepository = playerRepository,
            streamingPreference = streamingPreference,
        )

        vm.onResultTap(sampleTrack())
        advanceUntilIdle()

        verifyBlocking(playerRepository) { playFromStream(any()) }
        verify(delegate, never()).previewTrack(any())
    }

    @Test
    fun `onResultTap streaming on but no connectivity emits snackbar`() = runTest {
        val playerRepository = mock<PlayerRepository> {
            onBlocking { playFromStream(any()) } doReturn StreamRoutingResult.NoConnectivity
        }
        val streamingPreference = mock<StreamingPreference> {
            onBlocking { current() } doReturn true
        }
        val vm = newVm(
            playerRepository = playerRepository,
            streamingPreference = streamingPreference,
        )

        vm.userMessages.test {
            vm.onResultTap(sampleTrack())
            // Says "no internet connection", never "offline" (that's the mode's name).
            assertEquals("No internet connection, and this song isn't downloaded.", awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `onResultTap refused by Offline names the mode and the way out`() = runTest {
        // The mode is "Offline" / "Online" on screen (2026-11-01); the refusal must
        // use those words, not the old "Download mode" / "Stream only".
        val playerRepository = mock<PlayerRepository> {
            onBlocking { playFromStream(any()) } doReturn StreamRoutingResult.DownloadMode
        }
        val streamingPreference = mock<StreamingPreference> {
            onBlocking { current() } doReturn false
        }
        val vm = newVm(
            playerRepository = playerRepository,
            streamingPreference = streamingPreference,
        )

        vm.userMessages.test {
            vm.onResultTap(sampleTrack())
            assertEquals("Offline plays only your downloads. Switch to Online to play this.", awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `onResultTap streaming on but cellular refused emits snackbar`() = runTest {
        val playerRepository = mock<PlayerRepository> {
            onBlocking { playFromStream(any()) } doReturn StreamRoutingResult.CellularRefused
        }
        val streamingPreference = mock<StreamingPreference> {
            onBlocking { current() } doReturn true
        }
        val vm = newVm(
            playerRepository = playerRepository,
            streamingPreference = streamingPreference,
        )

        vm.userMessages.test {
            vm.onResultTap(sampleTrack())
            val msg = awaitItem()
            assertTrue(msg.contains("cellular", ignoreCase = true))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `onResultTap streaming on but not available emits snackbar`() = runTest {
        val playerRepository = mock<PlayerRepository> {
            onBlocking { playFromStream(any()) } doReturn StreamRoutingResult.NotAvailable
        }
        val streamingPreference = mock<StreamingPreference> {
            onBlocking { current() } doReturn true
        }
        val vm = newVm(
            playerRepository = playerRepository,
            streamingPreference = streamingPreference,
        )

        vm.userMessages.test {
            vm.onResultTap(sampleTrack())
            val msg = awaitItem()
            assertTrue(msg.contains("couldn't find", ignoreCase = true))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `tappedTrackId emits on tap and clears after playFromStream returns`() = runTest {
        val gate = CompletableDeferred<StreamRoutingResult>()
        val playerRepo = mock<PlayerRepository> {
            onBlocking { playFromStream(any()) } doSuspendableAnswer { gate.await() }
        }
        val streamingPref = mock<StreamingPreference> {
            onBlocking { current() } doReturn true
        }
        val vm = newVm(
            playerRepository = playerRepo,
            streamingPreference = streamingPref,
        )

        val emissions = mutableListOf<Long?>()
        val collectJob = backgroundScope.launch {
            vm.tappedTrackId.collect { emissions.add(it) }
        }

        val item = sampleTrack()
        vm.onResultTap(item)
        runCurrent()

        val expectedId = item.videoId.hashCode().toLong()
        assertTrue(expectedId in emissions)

        gate.complete(StreamRoutingResult.Item(mock()))
        runCurrent()
        assertEquals(null, emissions.last())

        collectJob.cancel()
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun newVm(
        api: YTMusicApiClient = mock(),
        prefetcher: PreviewPrefetcher = mock(),
        delegate: TrackActionsDelegate = stubDelegate(),
        // Every tap streams now, so the default player must answer
        // playFromStream — a bare mock returns null and the tap coroutine dies.
        playerRepository: PlayerRepository = mock {
            onBlocking { playFromStream(any()) } doReturn StreamRoutingResult.Item(
                androidx.media3.common.MediaItem.fromUri("https://example/song"),
            )
        },
        streamingPreference: StreamingPreference = mock {
            onBlocking { current() } doReturn false
        },
        recentSearchesStore: RecentSearchesStore = mock {
            on { recent } doReturn kotlinx.coroutines.flow.flowOf(emptyList())
        },
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
        qobuz: QobuzAlbumSearch = QobuzAlbumSearch { emptyList() },
    ): SearchViewModel = SearchViewModel(
        api = api,
        prefetcher = prefetcher,
        delegate = delegate,
        losslessPrefetcher = mock(),
        playerRepository = playerRepository,
        streamingPreference = streamingPreference,
        recentSearchesStore = recentSearchesStore,
        savedStateHandle = savedStateHandle,
        qobuzAlbums = qobuz,
    )

    /** A YouTube Music client whose searches answer [all], [songs] and [albums] (a bare mock's filtered searches answer null). */
    private suspend fun ytApi(
        all: suspend () -> SearchAllResults = { SearchAllResults(emptyList()) },
        songs: suspend () -> List<TrackSummary> = { emptyList() },
        albums: suspend () -> List<AlbumSummary> = { emptyList() },
    ): YTMusicApiClient = mock<YTMusicApiClient>().also { api ->
        whenever(api.searchAll(any())).doSuspendableAnswer { all() }
        whenever(api.searchSongs(any())).doSuspendableAnswer { songs() }
        whenever(api.searchAlbums(any<String>())).doSuspendableAnswer { albums() }
    }

    private fun ytSong(id: String, title: String) = TrackSummary(
        videoId = id, title = title, artist = "Miles Davis", album = "Kind of Blue", durationSeconds = 300.0,
        thumbnailUrl = "https://lh3.googleusercontent.com/$id", musicVideoType = "ATV",
    )

    private val ytAnswer = SearchAllResults(
        sections = listOf(SearchResultSection.Artists(listOf(ArtistSummary("UC1", "Miles Davis", null)))),
        topAlbum = AlbumSummary("MPREkob", "Kind of Blue", "Miles Davis", null, "1959", releaseType = "Album"),
    )

    private val qobuzLegacy = AlbumSummary(
        "0888880696069", "Kind Of Blue (Legacy Edition)", "Miles Davis", null, "1959", AlbumSource.QOBUZ, trackCount = 21,
    )

    private fun SearchViewModel.results(): List<SearchResultSection> =
        (uiState.value.status as? SearchStatus.Results)?.sections.orEmpty()

    private fun SearchViewModel.albumIds(): List<String> =
        results().filterIsInstance<SearchResultSection.Albums>().flatMap { s -> s.albums.map { it.id } }

    private fun SearchViewModel.songIds(): List<String> =
        results().filterIsInstance<SearchResultSection.Songs>().flatMap { s -> s.tracks.map { it.videoId } }

    // ------------------------------------------------------------------
    // Three sources: YouTube Music's two searches and Qobuz's albums
    // ------------------------------------------------------------------

    @Test
    fun `YouTube's answer shows before Qobuz answers, and Qobuz's albums join it once in`() = runTest {
        val qobuzGate = CompletableDeferred<List<AlbumSummary>>()
        val api = ytApi(all = { ytAnswer }, songs = { listOf(ytSong("s1", "So What")) })
        val vm = newVm(api = api, qobuz = QobuzAlbumSearch { qobuzGate.await() })

        vm.onQueryChanged("kind of blue")
        advanceTimeBy(400)
        runCurrent()

        assertEquals(listOf("MPREkob"), vm.albumIds())
        assertEquals("the songs answered too", listOf("s1"), vm.songIds())

        qobuzGate.complete(listOf(qobuzLegacy))
        runCurrent()
        assertEquals(listOf("MPREkob", "0888880696069"), vm.albumIds())
    }

    @Test
    fun `Qobuz past its budget is left out and YouTube's results stay`() = runTest {
        val api = ytApi(all = { ytAnswer })
        val vm = newVm(api = api, qobuz = QobuzAlbumSearch { kotlinx.coroutines.awaitCancellation() })

        vm.onQueryChanged("kind of blue")
        advanceTimeBy(400)
        runCurrent()
        assertEquals(listOf("MPREkob"), vm.albumIds())

        advanceTimeBy(SearchViewModel.QOBUZ_BUDGET_MS + 100)
        runCurrent()
        assertEquals(listOf("MPREkob"), vm.albumIds())
        assertTrue(vm.uiState.value.status is SearchStatus.Results)
    }

    @Test
    fun `Qobuz failing leaves YouTube's results as they are`() = runTest {
        val api = ytApi(all = { ytAnswer })
        val vm = newVm(api = api, qobuz = QobuzAlbumSearch { throw java.io.IOException("qobuz down") })

        vm.onQueryChanged("kind of blue")
        advanceUntilIdle()

        assertEquals(listOf("MPREkob"), vm.albumIds())
        assertTrue(vm.results().any { it is SearchResultSection.Artists })
    }

    @Test
    fun `YouTube failing while Qobuz answers shows Qobuz's albums, not the error`() = runTest {
        val api = ytApi(
            all = { throw com.stash.data.ytmusic.SearchUnavailableException(statusCode = 503) },
            songs = { throw com.stash.data.ytmusic.SearchUnavailableException(statusCode = 503) },
        )
        val vm = newVm(api = api, qobuz = QobuzAlbumSearch { listOf(qobuzLegacy) })

        vm.onQueryChanged("kind of blue")
        advanceUntilIdle()

        assertEquals(listOf("0888880696069"), vm.albumIds())
    }

    /** Search showed only albums while YouTube refused the phone, as if there were no such song (Pixel 5, Dec 30). */
    @Test
    fun `results without songs because YouTube refused say so, and the Search key asks again`() = runTest {
        var refuses = true
        val api = ytApi(
            all = { if (refuses) throw com.stash.data.ytmusic.SearchUnavailableException(statusCode = 403) else ytAnswer },
            songs = {
                if (refuses) throw com.stash.data.ytmusic.SearchUnavailableException(statusCode = 403)
                listOf(ytSong("sowhat", "So What"))
            },
        )
        val vm = newVm(api = api, qobuz = QobuzAlbumSearch { listOf(qobuzLegacy) })

        vm.onQueryChanged("kind of blue")
        advanceUntilIdle()
        assertTrue((vm.uiState.value.status as SearchStatus.Results).songsMissing)

        refuses = false
        vm.onSearchCommitted()
        advanceUntilIdle()
        assertEquals(listOf("sowhat"), vm.songIds())
        assertFalse((vm.uiState.value.status as SearchStatus.Results).songsMissing)
    }

    @Test
    fun `results without a song are complete when every search answered`() = runTest {
        val vm = newVm(api = ytApi(all = { ytAnswer }))

        vm.onQueryChanged("miles davis")
        advanceUntilIdle()

        assertFalse((vm.uiState.value.status as SearchStatus.Results).songsMissing)
    }

    @Test
    fun `YouTube failing with Qobuz empty is the error screen`() = runTest {
        val api = ytApi(
            all = { throw java.net.UnknownHostException("music.youtube.com") },
            songs = { throw java.net.UnknownHostException("music.youtube.com") },
        )
        val vm = newVm(api = api, qobuz = QobuzAlbumSearch { emptyList() })

        vm.onQueryChanged("kind of blue")
        advanceUntilIdle()

        assertEquals(SearchStatus.Error(SearchErrorCopy.OFFLINE), vm.uiState.value.status)
    }

    @Test
    fun `the songs search failing leaves the unfiltered rows in Songs`() = runTest {
        val row = ytSong("flat1", "So What")
        val api = ytApi(
            all = { SearchAllResults(listOf(SearchResultSection.Songs(listOf(row)))) },
            songs = { throw com.stash.data.ytmusic.SearchUnavailableException(statusCode = 500) },
        )
        val vm = newVm(api = api)

        vm.onQueryChanged("so what")
        advanceUntilIdle()

        assertEquals(listOf("flat1"), vm.songIds())
    }

    @Test
    fun `the albums search failing leaves YouTube's albums, and the search succeeds`() = runTest {
        val api = ytApi(
            all = { ytAnswer },
            albums = { throw com.stash.data.ytmusic.SearchUnavailableException(statusCode = 500) },
        )
        val vm = newVm(api = api)

        vm.onQueryChanged("kind of blue")
        advanceUntilIdle()

        assertEquals(listOf("MPREkob"), vm.albumIds())
        assertTrue(vm.uiState.value.status is SearchStatus.Results)
    }

    @Test
    fun `an albums search that never answers is left out after the settle wait`() = runTest {
        val api = ytApi(all = { ytAnswer }, albums = { CompletableDeferred<List<AlbumSummary>>().await() })
        val vm = newVm(api = api)

        vm.onQueryChanged("kind of blue")
        advanceUntilIdle()

        assertEquals(listOf("MPREkob"), vm.albumIds())
        assertTrue(vm.uiState.value.status is SearchStatus.Results)
    }

    @Test
    fun `an album only the albums-filtered search lists is shown`() = runTest {
        val box = AlbumSummary("MPREbox", "Kind of Blue Box Set", "Various Artists", null, "2021", releaseType = "Album")
        val api = ytApi(all = { ytAnswer }, albums = { listOf(box) })
        val vm = newVm(api = api)

        vm.onQueryChanged("kind of blue")
        advanceUntilIdle()

        assertEquals(setOf("MPREkob", "MPREbox"), vm.albumIds().toSet())
    }

    @Test
    fun `a slow songs search settles in once, after YouTube's first answer`() = runTest {
        val songsGate = CompletableDeferred<List<TrackSummary>>()
        val api = ytApi(all = { ytAnswer }, songs = { songsGate.await() })
        val vm = newVm(api = api)
        val seen = mutableListOf<SearchStatus>()
        val collect = backgroundScope.launch { vm.uiState.collect { seen += it.status } }

        vm.onQueryChanged("kind of blue")
        advanceTimeBy(400)
        runCurrent()
        assertTrue("first answer shown without the songs", vm.songIds().isEmpty() && vm.albumIds().isNotEmpty())

        songsGate.complete(listOf(ytSong("s1", "So What")))
        runCurrent()
        assertEquals(listOf("s1"), vm.songIds())
        assertEquals("Loading, the first answer, the settled one", 2, seen.count { it is SearchStatus.Results })
        collect.cancel()
    }

    @Test
    fun `a new keystroke cancels the old search, Qobuz's request with it`() = runTest {
        var qobuzCancelled = false
        val api = ytApi(all = { ytAnswer })
        val qobuz = QobuzAlbumSearch { q ->
            if (q == "kind of") {
                try { kotlinx.coroutines.awaitCancellation() } finally { qobuzCancelled = true }
            } else {
                listOf(qobuzLegacy)
            }
        }
        val vm = newVm(api = api, qobuz = qobuz)

        vm.onQueryChanged("kind of")
        advanceTimeBy(400)
        runCurrent()
        vm.onQueryChanged("kind of blue")
        advanceTimeBy(400)
        runCurrent()

        assertTrue("the old Qobuz request was cancelled", qobuzCancelled)
        assertEquals(listOf("MPREkob", "0888880696069"), vm.albumIds())
    }

    @Test
    fun `Qobuz is asked from three letters only`() = runTest {
        var asked = 0
        val api = ytApi(all = { ytAnswer })
        val vm = newVm(api = api, qobuz = QobuzAlbumSearch { asked++; emptyList() })

        vm.onQueryChanged("ki")
        advanceUntilIdle()
        assertEquals(0, asked)

        vm.onQueryChanged("kin")
        advanceUntilIdle()
        assertEquals(1, asked)
    }

    @Test
    fun `a query searched before shows at once from the cache`() = runTest {
        val api = ytApi(all = { ytAnswer })
        val vm = newVm(api = api)

        vm.onQueryChanged("kind of blue")
        advanceUntilIdle()
        vm.onQueryChanged("kind of blu")
        advanceUntilIdle()
        vm.onQueryChanged("Kind of Blue ")
        advanceUntilIdle()

        // "kind of blue" and "kind of blu" asked; "Kind of Blue " (any case, spaces) is the first one again.
        verify(api, org.mockito.kotlin.times(2)).searchAll(any())
        assertEquals(listOf("MPREkob"), vm.albumIds())
    }

    @Test
    fun `a search that lost a source is not kept, and asks again`() = runTest {
        val api = ytApi(all = { ytAnswer })
        val vm = newVm(api = api, qobuz = QobuzAlbumSearch { throw java.io.IOException("qobuz down") })

        vm.onQueryChanged("kind of blue")
        advanceUntilIdle()
        vm.onQueryChanged("kind of blu")
        advanceUntilIdle()
        vm.onQueryChanged("kind of blue")
        advanceUntilIdle()

        verify(api, org.mockito.kotlin.times(2)).searchAll(eq("kind of blue"))
    }

    private fun sampleTrack(): TrackItem = TrackItem(
        videoId = "vid123",
        title = "Hit Song",
        artist = "Hit Artist",
        durationSeconds = 200.0,
        thumbnailUrl = null,
        album = null,
    )

    /**
     * Returns a [TrackActionsDelegate] mock with all flows stubbed to their
     * default initial values. The VM's `init` calls `bindToScope`; we ignore
     * the scope (the mock is a no-op) and trust the delegate's own tests to
     * cover the real bind semantics.
     */
    private fun stubDelegate(): TrackActionsDelegate = mock {
        on { previewState } doReturn
            MutableStateFlow(PreviewState.Idle as PreviewState).asStateFlow()
        on { userMessages } doReturn MutableSharedFlow<String>().asSharedFlow()
        on { downloadingIds } doReturn MutableStateFlow<Set<String>>(emptySet()).asStateFlow()
        on { downloadedIds } doReturn MutableStateFlow<Set<String>>(emptySet()).asStateFlow()
        on { previewLoadingId } doReturn MutableStateFlow<String?>(null).asStateFlow()
        on { userPlaylists } doReturn kotlinx.coroutines.flow.flowOf(emptyList())
    }

    // ------------------------------------------------------------------
    // Recent searches: record on commit, NOT on keystroke
    // ------------------------------------------------------------------

    @Test
    fun `onQueryChanged does not record a recent search`() = runTest {
        val store = mock<RecentSearchesStore> {
            on { recent } doReturn kotlinx.coroutines.flow.flowOf(emptyList())
        }
        val vm = newVm(recentSearchesStore = store)

        vm.onQueryChanged("beatles")
        advanceUntilIdle()

        verifyBlocking(store, never()) { record(any()) }
    }

    @Test
    fun `onSearchCommitted records the trimmed query`() = runTest {
        val store = mock<RecentSearchesStore> {
            on { recent } doReturn kotlinx.coroutines.flow.flowOf(emptyList())
        }
        val vm = newVm(recentSearchesStore = store)

        vm.onQueryChanged("  beatles  ")
        vm.onSearchCommitted()
        advanceUntilIdle()

        verifyBlocking(store) {
            record(RecentSearch(RecentSearch.Type.QUERY, "beatles"))
        }
    }

    @Test
    fun `opening an artist profile records an artist entry with avatar`() = runTest {
        // The reported bug: search an artist, open the profile, back out —
        // nothing was saved, because artist taps were pure navigation.
        val store = mock<RecentSearchesStore> {
            on { recent } doReturn kotlinx.coroutines.flow.flowOf(emptyList())
        }
        val vm = newVm(recentSearchesStore = store)

        vm.onArtistOpened(id = "UC123", name = "Lil Wayne", avatarUrl = "https://img/w.jpg")
        advanceUntilIdle()

        verifyBlocking(store) {
            record(
                RecentSearch(
                    type = RecentSearch.Type.ARTIST,
                    text = "Lil Wayne",
                    thumbnailUrl = "https://img/w.jpg",
                    artistId = "UC123",
                ),
            )
        }
    }

    @Test
    fun `tapping a track result records a track entry with thumbnail`() = runTest {
        val store = mock<RecentSearchesStore> {
            on { recent } doReturn kotlinx.coroutines.flow.flowOf(emptyList())
        }
        val vm = newVm(recentSearchesStore = store)

        vm.onResultTap(sampleTrack().copy(thumbnailUrl = "https://img/t.jpg"))
        advanceUntilIdle()

        verifyBlocking(store) {
            record(
                RecentSearch(
                    type = RecentSearch.Type.TRACK,
                    text = "Hit Song",
                    subtitle = "Hit Artist",
                    thumbnailUrl = "https://img/t.jpg",
                    videoId = "vid123",
                    durationSeconds = 200.0,
                ),
            )
        }
    }

    @Test
    fun `tapping a recent track with a video id plays it in one tap`() = runTest {
        val player = mock<PlayerRepository> {
            onBlocking { playFromStream(any()) } doReturn StreamRoutingResult.Item(
                androidx.media3.common.MediaItem.fromUri("https://example/song"),
            )
        }
        val vm = newVm(playerRepository = player)

        vm.onRecentSearchTapped(
            RecentSearch(
                type = RecentSearch.Type.TRACK, text = "Hit Song", subtitle = "Hit Artist",
                videoId = "vid123", durationSeconds = 200.0,
            ),
        )
        advanceUntilIdle()

        verifyBlocking(player) { playFromStream(sampleTrack()) }
        assertEquals("", vm.uiState.value.query)
    }

    @Test
    fun `onSearchCommitted with blank query records nothing`() = runTest {
        val store = mock<RecentSearchesStore> {
            on { recent } doReturn kotlinx.coroutines.flow.flowOf(emptyList())
        }
        val vm = newVm(recentSearchesStore = store)

        vm.onQueryChanged("   ")
        vm.onSearchCommitted()
        advanceUntilIdle()

        verifyBlocking(store, never()) { record(any()) }
    }

}
