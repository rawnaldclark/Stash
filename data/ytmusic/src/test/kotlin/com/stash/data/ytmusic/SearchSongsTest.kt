package com.stash.data.ytmusic

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * [YTMusicApiClient.searchSongs], the Search tab's Songs: the songs-filtered search, whose
 * rows are catalogue songs with their album and length (signed out, the unfiltered search
 * answers flat rows with neither, uploads and episodes among them).
 */
class SearchSongsTest {

    private fun fixture(name: String): String =
        this::class.java.classLoader!!.getResourceAsStream("fixtures/$name")!!
            .bufferedReader().use { it.readText() }

    /** The live songs shelf ("mii channel", 2026-09-27) inside a search answer's envelope. */
    private val songsAnswer by lazy {
        """{"contents":{"tabbedSearchResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[
           {"musicShelfRenderer": ${fixture("search_songs_shelf_live.json")}}
        ]}}}}]}}}"""
    }

    private fun clientAnswering(body: String?, status: Int = 200): Pair<YTMusicApiClient, InnerTubeClient> {
        val inner = mock<InnerTubeClient>()
        runBlocking {
            whenever(inner.searchWithStatus(any(), anyOrNull())).thenReturn(
                InnerTubeClient.RequestOutcome(body = body?.let { Json.parseToJsonElement(it).jsonObject }, statusCode = status),
            )
        }
        return YTMusicApiClient(inner) to inner
    }

    @Test fun `asks the songs-filtered search`() = runBlocking<Unit> {
        val (client, inner) = clientAnswering(songsAnswer)
        client.searchSongs("mii channel")
        verify(inner).searchWithStatus(eq("mii channel"), eq(InnerTubeClient.SONGS_FILTER_PARAMS))
    }

    @Test fun `every song of the shelf, in YouTube's order, with album and length`() = runBlocking {
        val (client, _) = clientAnswering(songsAnswer)
        val songs = client.searchSongs("mii channel")
        assertEquals(listOf("Ba1mzFtR_Zk", "jXX93PprOMQ", "-fKJLtBYCAo", "JRW5TbVApFw"), songs.take(4).map { it.videoId })
        assertEquals("all five rows: the Search tab cuts the list itself", 5, songs.size)
        val first = songs.first()
        assertEquals("Mii Channel Theme", first.album)
        assertEquals(313.0, first.durationSeconds, 0.0)
    }

    @Test fun `a flat answer is read too`() = runBlocking {
        val flat = """{"contents":{"tabbedSearchResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":
            {"contents": ${fixture("search_flat_live_rows.json")}}}}}]}}}"""
        val (client, _) = clientAnswering(flat)
        assertTrue(client.searchSongs("mii channel").isNotEmpty())
    }

    @Test fun `an answer with no songs is an empty list`() = runBlocking {
        val (client, _) = clientAnswering("{}")
        assertTrue(client.searchSongs("zzqqxx").isEmpty())
    }

    @Test fun `no answer at all throws, so the caller can tell it from no songs`() = runBlocking<Unit> {
        val (client, _) = clientAnswering(body = null, status = InnerTubeClient.RequestOutcome.STATUS_NETWORK_ERROR)
        try {
            client.searchSongs("radiohead")
            fail("expected SearchUnavailableException")
        } catch (e: SearchUnavailableException) {
            assertTrue(e.noResponse)
        }
    }
}
