package com.stash.feature.search

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import com.stash.core.data.cache.AlbumCache
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.media.actions.TrackActionsDelegate
import com.stash.core.model.TrackItem
import com.stash.core.media.preview.PreviewState
import com.stash.core.model.MusicSource
import com.stash.core.model.Playlist
import com.stash.core.model.Track
import com.stash.data.ytmusic.model.AlbumDetail
import com.stash.data.ytmusic.model.TrackSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * Unit tests for [AlbumDiscoveryViewModel].
 *
 * Covers the seven behaviours the Album Discovery plan pinned as load-bearing:
 *
 *  1. Hero hydrates from the five nav args BEFORE the cache emits — first
 *     frame paints title/artist/cover.
 *  2. Once the cache resolves, status flips to Fresh, tracks populate, and
 *     the preview prefetcher is kicked exactly once with the top 6 videoIds.
 *  3. A cold-miss cache failure transitions to Error and emits a
 *     Snackbar-bound user message.
 *  4. [AlbumDiscoveryViewModel.retry] flips status back to Loading and
 *     re-runs the fetch.
 *  5. `onDownloadAllClicked` snapshots only non-downloaded tracks into
 *     [AlbumDiscoveryUiState.downloadConfirmQueue].
 *  6. `onDownloadAllConfirmed` enqueues the captured snapshot — NOT a
 *     re-filter of `delegate.downloadedIds.value` at confirm time.
 *  7. `shuffleDownloaded` resolves the downloaded subset via
 *     [MusicRepository.findByYoutubeIds], shuffles, and hands to
 *     [PlayerRepository.setQueue]. No-op when the intersection is empty.
 *
 * Per-row preview + download paths live in `TrackActionsDelegateTest` and
 * are not duplicated here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AlbumDiscoveryViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun tear() { Dispatchers.resetMain() }

    private fun vmWith(
        cache: AlbumCache = mock(),
        prefetcher: PreviewPrefetcher = mock(),
        delegate: TrackActionsDelegate = stubDelegate(),
        playerRepository: PlayerRepository = mock(),
        musicRepository: MusicRepository = mock(),
        savedAlbums: List<com.stash.core.data.album.SavedAlbum> = emptyList(),
        savedAlbumsFlow: kotlinx.coroutines.flow.Flow<List<com.stash.core.data.album.SavedAlbum>>? = null,
        cardArtist: String = "John Frusciante",
    ): AlbumDiscoveryViewModel = AlbumDiscoveryViewModel(
        savedStateHandle = SavedStateHandle(
            mapOf(
                "browseId" to "MPREb_xxx",
                "title" to "Curtains",
                "artist" to cardArtist,
                "thumbnailUrl" to "url",
                "year" to "2005",
            ),
        ),
        albumCache = cache,
        ytMusicApiClient = mock(),
        prefetcher = prefetcher,
        playerRepository = playerRepository,
        musicRepository = savedAlbumsFlow?.let { musicRepository.withSavedAlbums(it) } ?: musicRepository.withSavedAlbums(savedAlbums),
        streamingPreference = mock(),
        delegate = delegate,
        losslessPrefetcher = mock(),
    )

    /**
     * Whether [AlbumDiscoveryViewModel.isSaved] comes to read [value], waiting in real time: the check runs on
     * Dispatchers.Default, outside the test scheduler, so reading `.value` after advanceUntilIdle can beat it.
     */
    private suspend fun AlbumDiscoveryViewModel.savedBecomes(value: Boolean): Boolean =
        withContext(Dispatchers.Default) { withTimeoutOrNull(10_000) { isSaved.first { it == value } } } != null

    /**
     * Returns a [TrackActionsDelegate] mock with all flows stubbed to their
     * default initial values. The VM's `init` calls `bindToScope`; we ignore
     * the scope (the mock is a no-op) and trust the delegate's own tests to
     * cover the real bind semantics.
     */
    private fun stubDelegate(
        downloadedIds: Set<String> = emptySet(),
        userPlaylists: List<Playlist> = emptyList(),
    ): TrackActionsDelegate = mock {
        on { previewState } doReturn
            MutableStateFlow(PreviewState.Idle as PreviewState).asStateFlow()
        on { userMessages } doReturn MutableSharedFlow<String>().asSharedFlow()
        on { downloadingIds } doReturn MutableStateFlow<Set<String>>(emptySet()).asStateFlow()
        on { this.downloadedIds } doReturn MutableStateFlow(downloadedIds).asStateFlow()
        on { previewLoadingId } doReturn MutableStateFlow<String?>(null).asStateFlow()
        on { this.userPlaylists } doReturn kotlinx.coroutines.flow.flowOf(userPlaylists)
    }

    private fun trackSummary(id: String): TrackSummary = TrackSummary(
        videoId = id,
        title = "title-$id",
        artist = "artist",
        album = null,
        durationSeconds = 30.0,
        thumbnailUrl = "thumb-$id",
    )

    private fun albumDetail(
        tracks: List<TrackSummary> = (1..3).map { trackSummary("v$it") },
    ) = AlbumDetail(
        id = "MPREb_xxx",
        title = "Curtains",
        artist = "John Frusciante",
        artistId = "UCxxx",
        thumbnailUrl = "u",
        year = "2005",
        tracks = tracks,
        moreByArtist = emptyList(),
    )

    /**
     * A compilation's header used to come back as "Unknown artist" (its "Various Artists" has no
     * link): the page said so although the search card said "Various Artists". Whatever header
     * names no artist, the card's artist stands, and the page's save, play and library backfill
     * all file the album under it.
     */
    @Test
    fun `a header naming no artist keeps the card's, for the page, the queue and the library`() = runTest {
        val detail = albumDetail().copy(artist = AlbumDetail.UNKNOWN_ARTIST, artistId = null)
        val cache = mock<AlbumCache>().also { whenever(it.get(eq("MPREb_xxx"), any())).thenReturn(detail) }
        val player = mock<PlayerRepository>()
        val repo = mock<MusicRepository>()
        val vm = vmWith(cache = cache, playerRepository = player, musicRepository = repo, cardArtist = "Various Artists")
        advanceUntilIdle()

        assertEquals("Various Artists", vm.uiState.value.hero.artist)
        verify(repo).backfillAlbumForTracks(listOf("v1", "v2", "v3"), "Curtains", "Various Artists")

        vm.playAlbum(0); advanceUntilIdle()
        val queued = argumentCaptor<List<Track>>()
        verify(player).setQueue(queued.capture(), eq(0), any())
        assertTrue(queued.firstValue.all { it.albumArtist == "Various Artists" })
        assertTrue("each song keeps its own act", queued.firstValue.all { it.artist == "artist" })
        assertEquals("Various Artists", vm.trackItemFor(detail.tracks.first()).albumArtist)
    }

    @Test
    fun `the header's artist wins when it names one, the placeholder only when nobody does`() {
        assertEquals("Various Artists", AlbumDiscoveryViewModel.heroArtist("Various Artists", "Some Card"))
        assertEquals("Various Artists", AlbumDiscoveryViewModel.heroArtist(AlbumDetail.UNKNOWN_ARTIST, "Various Artists"))
        assertEquals("YouTube Music", AlbumDiscoveryViewModel.heroArtist("", "YouTube Music"))
        assertEquals(AlbumDetail.UNKNOWN_ARTIST, AlbumDiscoveryViewModel.heroArtist(AlbumDetail.UNKNOWN_ARTIST, ""))
    }

    @Test
    fun `initial state paints hero from nav args before cache emits`() = runTest {
        val cache = mock<AlbumCache>()
        // Never emits — mimic slow fetch so we catch the pre-cache frame.
        whenever(cache.get(any(), any())).doSuspendableAnswer { awaitCancellation() }

        val vm = vmWith(cache = cache)

        val first = vm.uiState.value
        assertEquals("Curtains", first.hero.title)
        assertEquals("John Frusciante", first.hero.artist)
        assertEquals("url", first.hero.thumbnailUrl)
        assertEquals("2005", first.hero.year)
        assertEquals(0, first.hero.trackCount)
        assertEquals(0L, first.hero.totalDurationMs)
        assertTrue(first.status is AlbumDiscoveryStatus.Loading)
        assertTrue(first.tracks.isEmpty())
    }

    @Test
    fun `cache emit transitions to Fresh and kicks prefetch`() = runTest {
        val detail = albumDetail(tracks = (1..3).map { trackSummary("v$it") })
        val cache = mock<AlbumCache>().also {
            whenever(it.get(eq("MPREb_xxx"), any())).thenReturn(detail)
        }
        val prefetcher = mock<PreviewPrefetcher>()

        val vm = vmWith(cache = cache, prefetcher = prefetcher)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(AlbumDiscoveryStatus.Fresh, state.status)
        assertEquals(3, state.tracks.size)
        assertEquals(3, state.hero.trackCount)
        // 3 tracks × 30s × 1000 = 90_000ms.
        assertEquals(90_000L, state.hero.totalDurationMs)
        verify(prefetcher).prefetch(eq(listOf("v1", "v2", "v3")))
    }

    @Test
    fun `cache failure transitions to Error and emits user message`() = runTest {
        val cache = mock<AlbumCache>()
        whenever(cache.get(eq("MPREb_xxx"), any()))
            .doSuspendableAnswer { throw RuntimeException("network down") }

        val vm = vmWith(cache = cache)
        vm.userMessages.test {
            advanceUntilIdle()
            assertEquals("Couldn't load album — tap Retry.", awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        // #481: plain words with a Retry — never the exception's own text.
        assertEquals(
            AlbumDiscoveryStatus.Error("Check your connection and try again.", canRetry = true),
            vm.uiState.value.status,
        )
    }

    @Test
    fun `retry flips status to Loading and re-fetches cache`() = runTest {
        val detail = albumDetail()
        val cache = mock<AlbumCache>()
        whenever(cache.get(eq("MPREb_xxx"), any())).thenReturn(detail)

        val vm = vmWith(cache = cache)
        advanceUntilIdle()
        assertTrue(vm.uiState.value.status is AlbumDiscoveryStatus.Fresh)

        vm.retry()
        // Loading flip happens synchronously inside retry() before the
        // relaunched fetch coroutine runs.
        assertTrue(vm.uiState.value.status is AlbumDiscoveryStatus.Loading)

        advanceUntilIdle()
        assertTrue(vm.uiState.value.status is AlbumDiscoveryStatus.Fresh)
        verify(cache, times(2)).get(eq("MPREb_xxx"), any())
    }

    @Test
    fun `onDownloadAllClicked snapshots non-downloaded tracks`() = runTest {
        val detail = albumDetail(tracks = listOf("v1", "v2", "v3").map(::trackSummary))
        val cache = mock<AlbumCache>().also {
            whenever(it.get(any(), any())).thenReturn(detail)
        }
        // v2 is already downloaded — snapshot should exclude it.
        val delegate = stubDelegate(downloadedIds = setOf("v2"))

        val vm = vmWith(cache = cache, delegate = delegate)
        advanceUntilIdle()

        vm.onDownloadAllClicked()

        val state = vm.uiState.value
        assertTrue(state.showDownloadConfirm)
        assertEquals(
            listOf("v1", "v3"),
            state.downloadConfirmQueue.map { it.videoId },
        )
    }

    @Test
    fun `onDownloadAllConfirmed enqueues snapshot into delegate`() = runTest {
        val detail = albumDetail(tracks = listOf("v1", "v2").map(::trackSummary))
        val cache = mock<AlbumCache>().also {
            whenever(it.get(any(), any())).thenReturn(detail)
        }
        val delegate = stubDelegate()

        val vm = vmWith(cache = cache, delegate = delegate)
        advanceUntilIdle()

        vm.onDownloadAllClicked()
        vm.onDownloadAllConfirmed()

        // Both v1 and v2 are downloaded via the delegate.
        val captor = argumentCaptor<TrackItem>()
        verify(delegate, times(2)).downloadTrack(captor.capture())
        assertEquals(listOf("v1", "v2"), captor.allValues.map { it.videoId })

        // Confirm clears the dialog state.
        val state = vm.uiState.value
        assertFalse(state.showDownloadConfirm)
        assertTrue(state.downloadConfirmQueue.isEmpty())
    }

    @Test
    fun `addAlbumToQueue calls batch addToQueue with all tracks`() = runTest {
        val detail = albumDetail(
            tracks = listOf("v1", "v2", "v3").map(::trackSummary),
        )
        val cache = mock<AlbumCache>().also {
            whenever(it.get(any(), any())).thenReturn(detail)
        }
        val player = mock<PlayerRepository>()
        // addToQueue now returns Boolean (added/not); without a stub the suspend
        // call unboxes null and NPEs. Matches the sibling tests below.
        whenever(player.addToQueue(any<List<Track>>())).thenReturn(true)

        val vm = vmWith(cache = cache, playerRepository = player)
        advanceUntilIdle()

        vm.addAlbumToQueue()
        advanceUntilIdle()

        val captor = argumentCaptor<List<Track>>()
        verify(player).addToQueue(captor.capture())
        assertEquals(
            listOf("v1", "v2", "v3"),
            captor.firstValue.mapNotNull { it.youtubeId },
        )
    }

    @Test
    fun `addAlbumToQueue emits snackbar with track count`() = runTest {
        val detail = albumDetail(
            tracks = listOf("v1", "v2", "v3").map(::trackSummary),
        )
        val cache = mock<AlbumCache>().also {
            whenever(it.get(any(), any())).thenReturn(detail)
        }
        val player = mock<PlayerRepository>()
        whenever(player.addToQueue(any<List<Track>>())).thenReturn(true)

        val vm = vmWith(cache = cache, playerRepository = player)
        advanceUntilIdle()

        vm.userMessages.test {
            vm.addAlbumToQueue()
            advanceUntilIdle()
            assertEquals("Added album to queue", awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `addAlbumToQueue reports when the repository rejects the album`() = runTest {
        val detail = albumDetail(
            tracks = listOf("v1", "v2", "v3").map(::trackSummary),
        )
        val cache = mock<AlbumCache>().also {
            whenever(it.get(any(), any())).thenReturn(detail)
        }
        val player = mock<PlayerRepository>()
        whenever(player.addToQueue(any<List<Track>>())).thenReturn(false)

        val vm = vmWith(cache = cache, playerRepository = player)
        advanceUntilIdle()

        vm.userMessages.test {
            vm.addAlbumToQueue()
            advanceUntilIdle()
            assertEquals("Couldn't add album to queue", awaitItem())
            // A live station says itself why it takes no songs
            whenever(player.stationPlays).thenReturn(true)
            vm.addAlbumToQueue()
            advanceUntilIdle()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `addAlbumToQueue no-ops when album not loaded`() = runTest {
        val cache = mock<AlbumCache>()
        // Never resolves — album stays in Loading, tracks stays empty.
        whenever(cache.get(any(), any())).doSuspendableAnswer { awaitCancellation() }
        val player = mock<PlayerRepository>()

        val vm = vmWith(cache = cache, playerRepository = player)

        vm.addAlbumToQueue()
        advanceUntilIdle()

        verify(player, times(0)).addToQueue(any<List<Track>>())
    }

    @Test
    fun `shuffleDownloaded plays only downloaded subset`() = runTest {
        val detail = albumDetail(
            tracks = listOf("v1", "v2", "v3").map(::trackSummary),
        )
        val cache = mock<AlbumCache>().also {
            whenever(it.get(any(), any())).thenReturn(detail)
        }
        // Downloaded set includes v1 and v3 from this album, plus v99 from
        // another album that must be filtered out by the album-tracks
        // intersect.
        val delegate = stubDelegate(downloadedIds = setOf("v1", "v3", "v99"))
        val tracks = listOf(
            Track(id = 1, title = "t1", artist = "a", youtubeId = "v1", isDownloaded = true),
            Track(id = 3, title = "t3", artist = "a", youtubeId = "v3", isDownloaded = true),
        )
        val repo = mock<MusicRepository>()
        // findByYoutubeIds should be called with the intersected ids only
        // (the order of the intersect is unspecified — match by content).
        whenever(repo.findByYoutubeIds(argThat { size == 2 && containsAll(setOf("v1", "v3")) }))
            .thenReturn(tracks)
        val player = mock<PlayerRepository>()

        val vm = vmWith(
            cache = cache,
            delegate = delegate,
            playerRepository = player,
            musicRepository = repo,
        )
        advanceUntilIdle()

        vm.shuffleDownloaded()
        advanceUntilIdle()

        // Captured queue should contain exactly the two downloaded rows.
        val captor = argumentCaptor<List<Track>>()
        verify(player).setQueue(captor.capture(), eq(0), any())
        assertEquals(setOf("v1", "v3"), captor.firstValue.mapNotNull { it.youtubeId }.toSet())
    }

    // ── #304: "Save" keeps the album in the library without downloading it ──

    @Test
    fun `save persists the tracks and files them under one playlist keyed by the album`() = runTest {
        val cache = mock<AlbumCache>().also {
            whenever(it.get(eq("MPREb_xxx"), any())).thenReturn(albumDetail())
        }
        val repo = mock<MusicRepository>()
        whenever(repo.ensureTrackPersisted(any())).thenReturn(11L, 12L, 13L)
        whenever(repo.ensureCustomPlaylist(any(), any(), anyOrNull())).thenReturn(77L)
        val vm = vmWith(cache = cache, musicRepository = repo)
        advanceUntilIdle()

        vm.userMessages.test {
            vm.saveAlbum()
            advanceUntilIdle()
            assertEquals("Saved to your library", awaitItem())
        }

        // One playlist per album (keyed by source + browse id), named after it, wearing its art.
        verify(repo).ensureCustomPlaylist(eq("Curtains"), eq("album:youtube:MPREb_xxx"), eq("u"))
        verify(repo).addTracksToPlaylist(listOf(11L, 12L, 13L), 77L)
    }

    @Test
    fun `leaving while the album playlist is being made still files every track`() = runTest {
        val cache = mock<AlbumCache>().also {
            whenever(it.get(eq("MPREb_xxx"), any())).thenReturn(albumDetail())
        }
        val repo = mock<MusicRepository>()
        whenever(repo.ensureTrackPersisted(any())).thenReturn(11L, 12L, 13L)
        whenever(repo.ensureCustomPlaylist(any(), any(), anyOrNull())).doSuspendableAnswer { delay(1_000); 77L }
        val vm = vmWith(cache = cache, musicRepository = repo)
        advanceUntilIdle()

        vm.saveAlbum()
        runCurrent() // now suspended inside ensureCustomPlaylist
        vm.viewModelScope.cancel() // the screen closes
        advanceUntilIdle()

        verify(repo).addTracksToPlaylist(listOf(11L, 12L, 13L), 77L)
    }

    @Test
    fun `an album already in the library reports saved and is not written again`() = runTest {
        val cache = mock<AlbumCache>().also {
            whenever(it.get(eq("MPREb_xxx"), any())).thenReturn(albumDetail())
        }
        val repo = mock<MusicRepository>()
        val vm = vmWith(cache = cache, musicRepository = repo, savedAlbums = listOf(savedAlbum(77L, "album:youtube:MPREb_xxx")))
        advanceUntilIdle()

        assertTrue(vm.isSaved.first { it })
        vm.userMessages.test {
            vm.saveAlbum()
            advanceUntilIdle()
            assertEquals("Already in your library", awaitItem())
        }
        verify(repo, never()).ensureCustomPlaylist(any(), any(), anyOrNull())
        verify(repo, never()).addTracksToPlaylist(any(), any())
    }

    // ── Saved on any service (owner, 2026-11-02) ─────────────────────────

    @Test
    fun `an album saved on YouTube Music and synced reports saved`() = runTest {
        val cache = mock<AlbumCache>().also { whenever(it.get(eq("MPREb_xxx"), any())).thenReturn(albumDetail()) }
        val repo = mock<MusicRepository>()
        val synced = savedAlbum(5L, "MPREb_xxx", source = MusicSource.YOUTUBE)
        val vm = vmWith(cache = cache, musicRepository = repo, savedAlbums = listOf(synced))
        advanceUntilIdle()

        assertTrue(vm.isSaved.first { it })
        vm.saveAlbum()
        advanceUntilIdle()
        verify(repo, never()).ensureCustomPlaylist(any(), any(), anyOrNull())
    }

    @Test
    fun `the same album saved from another service reports saved once its songs load`() = runTest {
        val cache = mock<AlbumCache>().also { whenever(it.get(eq("MPREb_xxx"), any())).thenReturn(albumDetail()) }
        val fromSpotify = savedAlbum(
            6L, "album:spotify:curtains", title = "Curtains", artist = "John Frusciante",
            songs = listOf("title-v1", "title-v2", "title-v3"),
        )
        val sameNameOtherSongs = savedAlbum(
            7L, "album:qobuz:other", title = "Curtains", artist = "John Frusciante", songs = listOf("x", "y", "z"),
        )

        val saved = MutableStateFlow(listOf(fromSpotify))
        val vm = vmWith(cache = cache, savedAlbumsFlow = saved)
        advanceUntilIdle()
        assertTrue("the same title, artist and songs saved from Spotify reads Saved", vm.savedBecomes(true))

        // Only an album that shares the name is left. The page read Saved, so reading not Saved now can only
        // be the check run over this list: it has finished, and found nothing.
        saved.value = listOf(sameNameOtherSongs)
        assertTrue("an album that only shares the name isn't this one", vm.savedBecomes(false))
    }

    @Test
    fun `Download all also saves the album, in album order, without a second message`() = runTest {
        val detail = albumDetail(tracks = listOf("v1", "v2").map(::trackSummary))
        val cache = mock<AlbumCache>().also { whenever(it.get(any(), any())).thenReturn(detail) }
        val repo = mock<MusicRepository>()
        whenever(repo.ensureTrackPersisted(any())).thenReturn(11L, 12L)
        whenever(repo.ensureCustomPlaylist(any(), any(), anyOrNull())).thenReturn(77L)
        val delegate = stubDelegate()
        val vm = vmWith(cache = cache, musicRepository = repo, delegate = delegate)
        advanceUntilIdle()

        vm.userMessages.test {
            vm.onDownloadAllClicked()
            vm.onDownloadAllConfirmed()
            advanceUntilIdle()
            expectNoEvents()
        }

        verify(delegate, times(2)).downloadTrack(any())
        verify(repo).ensureCustomPlaylist(eq("Curtains"), eq("album:youtube:MPREb_xxx"), eq("u"))
        verify(repo).addTracksToPlaylist(listOf(11L, 12L), 77L)
    }

    @Test
    fun `Download all on a saved album downloads without saving it again`() = runTest {
        val cache = mock<AlbumCache>().also { whenever(it.get(any(), any())).thenReturn(albumDetail()) }
        val repo = mock<MusicRepository>()
        val delegate = stubDelegate()
        val vm = vmWith(
            cache = cache, musicRepository = repo, delegate = delegate,
            savedAlbums = listOf(savedAlbum(77L, "album:youtube:MPREb_xxx")),
        )
        advanceUntilIdle()
        assertTrue(vm.isSaved.first { it })

        vm.onDownloadAllClicked()
        vm.onDownloadAllConfirmed()
        advanceUntilIdle()

        verify(delegate, times(3)).downloadTrack(any())
        verify(repo, never()).ensureCustomPlaylist(any(), any(), anyOrNull())
    }
}
