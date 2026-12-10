package com.stash.data.ytmusic

import com.stash.data.ytmusic.model.AlbumDetail
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [AlbumResponseParser]'s album artist, against album pages trimmed from live answers
 * (2026-12-10). A compilation's header names "Various Artists" with no link, and a soundtrack's
 * can link some of its acts and not others; reading links only made the first "Unknown artist"
 * (the search card said "Various Artists") and dropped the unlinked act from the second.
 */
class AlbumHeaderArtistTest {

    private fun fixture(name: String): String =
        this::class.java.classLoader!!.getResourceAsStream("fixtures/$name")!!
            .bufferedReader().use { it.readText() }

    private fun parse(id: String, json: String): AlbumDetail =
        AlbumResponseParser.parse(id, Json.parseToJsonElement(json).jsonObject)

    @Test fun `a compilation's unlinked Various Artists is its artist`() {
        val album = parse("MPREb_EWFYPI5IQ4q", fixture("album_various_artists_compilation.json"))
        assertEquals("Various Artists", album.artist)
        assertNull("no act to open", album.artistId)
        assertEquals("2013", album.year)
        // Each song keeps its own act: the album's artist is only the fallback.
        assertEquals(listOf("The In Crowd", "The Hi-Fi's", "Tintern Abbey"), album.tracks.map { it.artist })
    }

    @Test fun `a strapline with an unlinked act reads as written, the first link gives the id`() {
        val album = parse("MPREb_cvH7HkBox75", fixture("album_partly_linked_artists.json"))
        assertEquals("Karsh Kale, Dub Sharma, Rishi Rich & DIVINE", album.artist)
        assertEquals("UCMfxcLBV_F9mBv_dya9navw", album.artistId)
        assertEquals("2019", album.year)
    }

    @Test fun `every act linked still joins them with commas`() {
        val album = parse("MPREx", header("""[
            {"text":"JAY-Z","navigationEndpoint":{"browseEndpoint":{"browseId":"UCa"}}},
            {"text":" & "},
            {"text":"Kanye West","navigationEndpoint":{"browseEndpoint":{"browseId":"UCb"}}}]"""))
        assertEquals("JAY-Z, Kanye West", album.artist)
        assertEquals("UCa", album.artistId)
    }

    @Test fun `a header naming no artist is Unknown artist`() {
        assertEquals(AlbumDetail.UNKNOWN_ARTIST, parse("MPREx", header(null)).artist)
        assertEquals(AlbumDetail.UNKNOWN_ARTIST, parse("MPREx", header("""[{"text":" "}]""")).artist)
    }

    /** An album answer whose header's strapline runs are [runs] (none when null). */
    private fun header(runs: String?): String {
        val strapline = runs?.let { ""","straplineTextOne":{"runs":$it}""" }.orEmpty()
        return """{"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[
            {"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"An Album"}]},
             "subtitle":{"runs":[{"text":"Album"},{"text":" • "},{"text":"2011"}]}$strapline}}]}}}}]}}}"""
    }
}
