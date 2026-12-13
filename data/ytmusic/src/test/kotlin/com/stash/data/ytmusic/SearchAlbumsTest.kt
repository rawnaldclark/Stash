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
 * [YTMusicApiClient.searchAlbums], the Search tab's extra Albums: the albums-filtered search,
 * whose rows are list items ("Album • <artist> • <year>") the unfiltered Albums shelf's few
 * cards leave some albums out of. The rows here are shaped as the flat search's album rows are.
 */
class SearchAlbumsTest {

    private fun row(id: String, title: String, subtitle: List<String>): String {
        val runs = subtitle.joinToString(",") { """{"text":"$it"}""" }
        return """{"musicResponsiveListItemRenderer":{
            "navigationEndpoint":{"browseEndpoint":{"browseId":"$id"}},
            "thumbnail":{"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[{"url":"https://lh3.googleusercontent.com/$id=w226-h226","width":226}]}}},
            "flexColumns":[
              {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"$title"}]}}},
              {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[$runs]}}}]}}"""
    }

    /** An albums-filtered answer: one untitled-or-titled shelf of list items inside the search envelope. */
    private val albumsAnswer = """{"contents":{"tabbedSearchResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[
        {"musicShelfRenderer":{"contents":[
          ${row("MPREb_box", "Love, Poetry and Revolution", listOf("Album", " • ", "Various Artists", " • ", "2021"))},
          ${row("MPREb_ep", "Love Poetry", listOf("EP", " • ", "Somebody", " • ", "2013"))}
        ]}}
    ]}}}}]}}}"""

    private fun clientAnswering(body: String?, status: Int = 200): Pair<YTMusicApiClient, InnerTubeClient> {
        val inner = mock<InnerTubeClient>()
        runBlocking {
            whenever(inner.searchWithStatus(any(), anyOrNull())).thenReturn(
                InnerTubeClient.RequestOutcome(body = body?.let { Json.parseToJsonElement(it).jsonObject }, statusCode = status),
            )
        }
        return YTMusicApiClient(inner) to inner
    }

    @Test fun `asks the albums-filtered search`() = runBlocking<Unit> {
        val (client, inner) = clientAnswering(albumsAnswer)
        client.searchAlbums("love poetry and revolution")
        verify(inner).searchWithStatus(eq("love poetry and revolution"), eq(InnerTubeClient.ALBUMS_FILTER_PARAMS))
    }

    @Test fun `every album of the shelf, in YouTube's order, with artist, year and kind`() = runBlocking {
        val (client, _) = clientAnswering(albumsAnswer)
        val albums = client.searchAlbums("love poetry")
        assertEquals(listOf("MPREb_box", "MPREb_ep"), albums.map { it.id })
        val box = albums.first()
        assertEquals("Love, Poetry and Revolution", box.title)
        assertEquals("Various Artists", box.artist)
        assertEquals("2021", box.year)
        assertEquals("Album", box.releaseType)
        assertEquals("EP", albums.last().releaseType)
    }

    @Test fun `an answer with no albums is an empty list`() = runBlocking {
        val (client, _) = clientAnswering("{}")
        assertTrue(client.searchAlbums("zzqqxx").isEmpty())
    }

    @Test fun `no answer at all throws, so the caller can tell it from no albums`() = runBlocking<Unit> {
        val (client, _) = clientAnswering(body = null, status = InnerTubeClient.RequestOutcome.STATUS_NETWORK_ERROR)
        try {
            client.searchAlbums("radiohead")
            fail("expected SearchUnavailableException")
        } catch (e: SearchUnavailableException) {
            assertTrue(e.noResponse)
        }
    }
}
