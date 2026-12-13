package com.stash.feature.search

import androidx.lifecycle.SavedStateHandle
import com.stash.core.data.cache.AlbumCache
import com.stash.core.data.discography.TidalAlbumException
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.media.actions.TrackActionsDelegate
import com.stash.core.media.preview.PreviewState
import com.stash.core.model.Track
import com.stash.data.ytmusic.model.AlbumDetail
import com.stash.data.ytmusic.model.AlbumSource
import com.stash.data.ytmusic.model.TrackSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/** The Tidal branch of [AlbumDiscoveryViewModel]: a pasted or shared Tidal album or song link opens the album page. */
@OptIn(ExperimentalCoroutinesApi::class)
class AlbumDiscoveryViewModelTidalTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun tear() { Dispatchers.resetMain() }

    private fun song(n: Int, disc: Int = 1) = TrackSummary(
        videoId = "", title = "Song $n", artist = "Artist", album = "The Album", durationSeconds = 200.0,
        thumbnailUrl = null, explicit = n == 2, isrc = "USAAA2400$n", remoteId = "td:900$n", trackNumber = n, discNumber = disc,
    )

    private fun detail(discs: Int = 1) = AlbumDetail(
        id = "58990523", title = "The Album", artist = "Artist", artistId = null, thumbnailUrl = null, year = "2024",
        tracks = listOf(song(1), song(2), song(3, disc = discs)), moreByArtist = emptyList(), discCount = discs,
    )

    private fun streaming(on: Boolean): StreamingPreference = mock { on { enabled } doReturn flowOf(on) }

    private fun delegate(): TrackActionsDelegate = mock {
        on { previewState } doReturn MutableStateFlow(PreviewState.Idle as PreviewState).asStateFlow()
        on { userMessages } doReturn MutableSharedFlow<String>().asSharedFlow()
        on { downloadingIds } doReturn MutableStateFlow(emptySet<String>()).asStateFlow()
        on { downloadedIds } doReturn MutableStateFlow(emptySet<String>()).asStateFlow()
        on { previewLoadingId } doReturn MutableStateFlow<String?>(null).asStateFlow()
        on { userPlaylists } doReturn MutableStateFlow(emptyList())
    }

    private fun vm(
        cache: AlbumCache,
        browseId: String = "58990523",
        highlight: String? = null,
        streaming: StreamingPreference = streaming(true),
        player: PlayerRepository = mock(),
        musicRepo: MusicRepository = mock(),
    ) = AlbumDiscoveryViewModel(
        savedStateHandle = SavedStateHandle(
            mapOf(
                "browseId" to browseId,
                "title" to "Tidal album",
                "artist" to "",
                "thumbnailUrl" to null,
                "year" to null,
                "source" to AlbumSource.TIDAL,
                "highlightTrack" to highlight,
            ),
        ),
        albumCache = cache,
        ytMusicApiClient = mock(),
        prefetcher = mock(),
        playerRepository = player,
        musicRepository = musicRepo.withSavedAlbums(),
        streamingPreference = streaming,
        delegate = delegate(),
        losslessPrefetcher = mock(),
    )

    @Test fun `an album link loads that album from the Tidal source`() = runTest {
        val cache = mock<AlbumCache>()
        whenever(cache.get(eq("58990523"), eq(AlbumSource.TIDAL))).thenReturn(detail())
        val vm = vm(cache)
        advanceUntilIdle()

        assertEquals(AlbumDiscoveryStatus.Fresh, vm.uiState.value.status)
        assertEquals("The Album", vm.uiState.value.hero.title)
        assertEquals(3, vm.uiState.value.tracks.size)
        assertNull(vm.uiState.value.highlightIndex)
        verify(cache, never()).tidalAlbumIdOfTrack(any())
    }

    @Test fun `a track link with no album finds the album from the song and scrolls to it`() = runTest {
        val cache = mock<AlbumCache>()
        whenever(cache.tidalAlbumIdOfTrack("9002")).thenReturn("58990523")
        whenever(cache.get(eq("58990523"), eq(AlbumSource.TIDAL))).thenReturn(detail())
        val vm = vm(cache, browseId = "", highlight = "9002")
        advanceUntilIdle()

        verify(cache).tidalAlbumIdOfTrack("9002")
        assertEquals(AlbumDiscoveryStatus.Fresh, vm.uiState.value.status)
        assertEquals(1, vm.uiState.value.highlightIndex)
    }

    @Test fun `an album's track link keeps the album and highlights the song, also a td-prefixed one`() = runTest {
        val cache = mock<AlbumCache>()
        whenever(cache.get(eq("58990523"), eq(AlbumSource.TIDAL))).thenReturn(detail())
        val vm = vm(cache, highlight = "td:9003")
        advanceUntilIdle()

        verify(cache, never()).tidalAlbumIdOfTrack(any())
        assertEquals(2, vm.uiState.value.highlightIndex)
    }

    @Test fun `a song that is not on the album is simply not highlighted`() = runTest {
        val cache = mock<AlbumCache>()
        whenever(cache.get(eq("58990523"), eq(AlbumSource.TIDAL))).thenReturn(detail())
        val vm = vm(cache, highlight = "424242")
        advanceUntilIdle()
        assertEquals(AlbumDiscoveryStatus.Fresh, vm.uiState.value.status)
        assertNull(vm.uiState.value.highlightIndex)
    }

    @Test fun `a track link that cannot find its album says so in plain words`() = runTest {
        val cache = mock<AlbumCache>()
        whenever(cache.tidalAlbumIdOfTrack("9002")).thenThrow(TidalAlbumException(TidalAlbumException.Reason.NOT_FOUND))
        val vm = vm(cache, browseId = "", highlight = "9002")
        advanceUntilIdle()
        assertEquals(
            AlbumDiscoveryStatus.Error(TidalAlbumException.Reason.NOT_FOUND.message, canRetry = false),
            vm.uiState.value.status,
        )
    }

    @Test fun `download mode opens nothing and never asks Tidal`() = runTest {
        val cache = mock<AlbumCache>()
        val vm = vm(cache, streaming = streaming(false))
        advanceUntilIdle()
        assertEquals(
            AlbumDiscoveryStatus.Error(TidalAlbumException.Reason.OFFLINE.message, canRetry = true),
            vm.uiState.value.status,
        )
        verify(cache, never()).get(any(), any())
    }

    @Test fun `every refusal is worded and Retry is offered only where it can help`() = runTest {
        for (reason in TidalAlbumException.Reason.entries) {
            val cache = mock<AlbumCache>()
            whenever(cache.get(eq("58990523"), eq(AlbumSource.TIDAL))).thenThrow(TidalAlbumException(reason))
            val vm = vm(cache)
            advanceUntilIdle()
            assertEquals(reason.name, AlbumDiscoveryStatus.Error(reason.message, reason.canRetry), vm.uiState.value.status)
        }
        assertEquals("Tidal does not offer this album here.", TidalAlbumException.Reason.REGION.message)
    }

    @Test fun `play queues each song with its own ISRC and twin, persisted, with no YouTube id`() = runTest {
        val cache = mock<AlbumCache>()
        whenever(cache.get(any(), any())).thenReturn(detail())
        val musicRepo = mock<MusicRepository>()
        whenever(musicRepo.ensureTrackPersisted(any())).thenReturn(11L, 12L, 13L)
        val player = mock<PlayerRepository>()
        val vm = vm(cache, musicRepo = musicRepo, player = player)
        advanceUntilIdle()

        vm.playAlbum(1); advanceUntilIdle()

        val cap = argumentCaptor<List<Track>>()
        verify(player).setQueue(cap.capture(), eq(1), any())
        assertEquals(listOf(11L, 12L, 13L), cap.firstValue.map { it.id })
        assertTrue(cap.firstValue.all { it.youtubeId == null })
        assertEquals(listOf("USAAA24001", "USAAA24002", "USAAA24003"), cap.firstValue.map { it.isrc })
        assertEquals(listOf(false, true, false), cap.firstValue.map { it.explicit == true })
    }

    @Test fun `a multi-disc album says so for the page's disc headers`() = runTest {
        val cache = mock<AlbumCache>()
        whenever(cache.get(any(), any())).thenReturn(detail(discs = 2))
        val vm = vm(cache)
        advanceUntilIdle()
        assertEquals(2, vm.uiState.value.discCount)
    }

    @Test fun `the row menu carries the song's ISRC and twin like a tap on the row`() = runTest {
        val cache = mock<AlbumCache>()
        whenever(cache.get(any(), any())).thenReturn(detail())
        val vm = vm(cache)
        advanceUntilIdle()

        val item = vm.trackItemFor(song(2))
        assertEquals("USAAA24002", item.isrc)
        assertEquals(true, item.explicit)
        assertEquals("The Album", item.album)
        assertEquals(false, vm.trackItemFor(song(1)).explicit)
    }

    @Test fun `an album with no songs is its own plain message, with no Retry`() = runTest {
        val cache = mock<AlbumCache>()
        whenever(cache.get(eq("58990523"), eq(AlbumSource.TIDAL)))
            .thenThrow(TidalAlbumException(TidalAlbumException.Reason.EMPTY))
        val vm = vm(cache)
        advanceUntilIdle()
        assertEquals(
            AlbumDiscoveryStatus.Error("This album has no songs Tidal can play here.", canRetry = false),
            vm.uiState.value.status,
        )
    }
}
