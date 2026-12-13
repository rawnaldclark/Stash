package com.stash.core.data.cache

import com.stash.core.data.discography.QobuzAlbumFetcher
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.AlbumDetail
import com.stash.data.ytmusic.model.TrackSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
class AlbumCacheTest {

    private fun detail(id: String) = AlbumDetail(
        id = id, title = "T", artist = "A", artistId = null,
        thumbnailUrl = null, year = null, tracks = emptyList(), moreByArtist = emptyList(),
    )

    /** Unused in these YT-path tests — the QOBUZ branch is covered by AlbumCacheRoutingTest. */
    private val noFetcher = object : QobuzAlbumFetcher {
        override suspend fun getAlbum(qobuzAlbumId: String): AlbumDetail = error("unused")
        override suspend fun getPlaylist(playlistId: String): AlbumDetail = error("unused")
    }

    @Test
    fun `miss fetches and caches`() = runTest {
        val api = mock<YTMusicApiClient>()
        whenever(api.getAlbum(eq("X"))).thenReturn(detail("X"))
        val cache = AlbumCache(api, noFetcher, mock())

        val result = cache.get("X")

        assertEquals("X", result.id)
        verify(api).getAlbum(eq("X"))
        verifyNoMoreInteractions(api)
    }

    @Test
    fun `hit within TTL returns cached without second network call`() = runTest {
        val api = mock<YTMusicApiClient>()
        whenever(api.getAlbum(eq("X"))).thenReturn(detail("X"))
        val cache = AlbumCache(api, noFetcher, mock())

        val first = cache.get("X")
        val second = cache.get("X")

        assertSame(first, second)
        verify(api).getAlbum(eq("X"))
        verifyNoMoreInteractions(api)
    }

    @Test
    fun `hit past TTL refetches`() = runTest {
        val api = mock<YTMusicApiClient>()
        val first = detail("X")
        val second = first.copy(title = "T2")
        whenever(api.getAlbum(eq("X"))).thenReturn(first, second)

        // Inject a clock we can advance.
        var fakeNow = 0L
        val cache = object : AlbumCache(api, noFetcher, mock()) { override fun now() = fakeNow }

        val got1 = cache.get("X")
        fakeNow = AlbumCache.TTL_MS + 1
        val got2 = cache.get("X")

        assertEquals("T", got1.title)
        assertEquals("T2", got2.title)
        verify(api, times(2)).getAlbum(eq("X"))
    }

    @Test
    fun `invalidate evicts`() = runTest {
        val api = mock<YTMusicApiClient>()
        val a = detail("X")
        val b = a.copy(title = "T2")
        whenever(api.getAlbum(eq("X"))).thenReturn(a, b)
        val cache = AlbumCache(api, noFetcher, mock())

        cache.get("X")
        cache.invalidate("X")
        val afterInvalidate = cache.get("X")

        assertEquals("T2", afterInvalidate.title)
    }

    @Test
    fun `concurrent gets for same key result in one fetch`() = runTest {
        val api = mock<YTMusicApiClient>()
        val hang = CompletableDeferred<AlbumDetail>()
        // getAlbum is suspend — use doSuspendableAnswer (NOT thenAnswer, which can't call .await).
        whenever(api.getAlbum(eq("X"))).doSuspendableAnswer { hang.await() }
        val cache = AlbumCache(api, noFetcher, mock())

        val j1 = async { cache.get("X") }
        val j2 = async { cache.get("X") }
        hang.complete(detail("X"))

        j1.await(); j2.await()
        verify(api).getAlbum(eq("X"))
        verifyNoMoreInteractions(api)
    }

    /**
     * #481: YTMusicApiClient.getAlbum answers a browse that didn't come back with a
     * blank, track-less album. Cached, that was an empty page with no Retry for 30
     * minutes. It is a failed load: thrown, never kept, so the next get asks again.
     */
    @Test
    fun `a blank YouTube album with no tracks is a failed load and is not cached`() = runTest {
        val api = mock<YTMusicApiClient>()
        val nothing = detail("X").copy(title = "")
        val album = detail("X").copy(tracks = listOf(TrackSummary("v1", "Song", "A", "T", 200.0, null)))
        whenever(api.getAlbum(eq("X"))).thenReturn(nothing, album)
        val cache = AlbumCache(api, noFetcher, mock())

        val failure = runCatching { cache.get("X") }.exceptionOrNull()
        assertTrue("got $failure", failure is IOException)

        assertSame(album, cache.get("X"))
        verify(api, times(2)).getAlbum(eq("X"))
    }

    /** Bounded: every album opened used to stay in memory for the life of the process. */
    @Test
    fun `the least recently used album is evicted past the bound`() = runTest {
        val api = mock<YTMusicApiClient>()
        whenever(api.getAlbum(org.mockito.kotlin.any())).thenAnswer { detail(it.getArgument(0)) }
        val cache = AlbumCache(api, noFetcher, mock())

        cache.get("first")
        cache.get("kept")
        repeat(AlbumCache.MAX_ENTRIES - 2) { cache.get("other$it") } // now full
        cache.get("kept") // touched, so "first" is now the eldest
        cache.get("new") // one past the bound

        cache.get("kept")
        cache.get("first")
        verify(api, times(1)).getAlbum(eq("kept"))
        verify(api, times(2)).getAlbum(eq("first"))
    }
}
