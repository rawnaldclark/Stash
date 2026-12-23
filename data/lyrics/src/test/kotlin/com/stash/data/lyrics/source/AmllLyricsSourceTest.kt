package com.stash.data.lyrics.source

import com.stash.core.common.Clock
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * AMLL TTML DB: ids asked one at a time (Spotify, Apple Music, ISRC), the guarded title/artist search,
 * what a hit becomes, and what opens the skip window. Robolectric for real org.json + android.util.Log.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class AmllLyricsSourceTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpClient()
    private val seen = CopyOnWriteArrayList<RecordedRequest>()

    @Volatile private var handler: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(404) }
    private var now = 1_700_000_000_000L
    private val clock = object : Clock { override fun now() = now }

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request
                return handler(request)
            }
        }
        server.start()
    }

    @After fun tearDown() { server.shutdown() }

    private fun source() = AmllLyricsSource(
        client, "test", baseUrl = server.url("/").toString().trimEnd('/'), clock = clock, lyricsDns = Dns.SYSTEM,
    )

    private fun query(
        spotify: String? = null,
        apple: String? = null,
        isrc: String? = null,
        title: String = "Explorer",
        artist: String = "Justice, Connan Mockasin",
        album: String? = "Hyperdrama",
    ) = LyricsQuery(
        trackId = 1L, title = title, artist = artist, album = album, albumArtist = null,
        durationMs = 200_000L, youtubeVideoId = null, isrc = isrc, interactive = true, onDemand = true,
        spotifyTrackId = spotify, appleMusicId = apple,
    )

    private fun ok(json: String) = MockResponse().setResponseCode(200).setBody(json)

    private fun getBody(id: Long = 111L, ttml: String? = TTML): String {
        val data = JSONObject().put("id", id).put("format", "ttml")
        ttml?.let { data.put("lyrics", it) }
        return JSONObject().put("status", 200).put("data", data).toString()
    }

    private fun item(id: Long, titles: List<String>, artists: List<String>, albums: List<String> = emptyList()) =
        JSONObject().put("id", id)
            .put("musicNames", JSONArray(titles))
            .put("artistNames", JSONArray(artists))
            .put("albumNames", JSONArray(albums))

    private fun searchBody(vararg items: JSONObject): String =
        JSONObject().put("status", 200)
            .put("data", JSONObject().put("items", JSONArray(items.toList())).put("total", items.size))
            .toString()

    /** Search answers [search]; `get` answers [getBody] for the id asked, recording which id that was. */
    private fun serveSearch(search: String) {
        handler = { req ->
            when (req.requestUrl!!.encodedPath) {
                "/v1/lyrics/search" -> ok(search)
                "/v1/lyrics/get" -> ok(getBody(id = req.requestUrl!!.queryParameter("id")?.toLong() ?: 0L))
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    private fun getIds() = seen.filter { it.requestUrl!!.encodedPath == "/v1/lyrics/get" }.mapNotNull { it.requestUrl!!.queryParameter("id") }

    // ── order ───────────────────────────────────────────────────────────────────

    @Test fun `it is an on-demand source`() {
        assertTrue(source().onDemandOnly)
    }

    @Test fun `ids are asked one at a time, Spotify then Apple then ISRC, then the search`() = runTest {
        assertNull(source().resolve(query(spotify = SPOTIFY, apple = "1724935872", isrc = "FR8EU2300090")))

        val urls = seen.map { it.requestUrl!! }
        assertEquals(listOf("/v1/lyrics/get", "/v1/lyrics/get", "/v1/lyrics/get", "/v1/lyrics/search"), urls.map { it.encodedPath })
        assertEquals(listOf("spotifyId", "appleMusicId", "isrc"), urls.take(3).map { it.queryParameterNames.first() })
        assertTrue(urls.take(3).all { it.querySize == 1 })
        assertEquals(listOf(SPOTIFY, "1724935872", "FR8EU2300090"), urls.take(3).map { it.queryParameterValue(0) })
    }

    @Test fun `the first hit ends the walk`() = runTest {
        handler = { ok(getBody()) }

        assertNotNull(source().resolve(query(spotify = SPOTIFY, isrc = "FR8EU2300090")))
        assertEquals(1, seen.size)
    }

    @Test fun `a miss on one id falls through to the next`() = runTest {
        handler = { req -> if (req.requestUrl!!.queryParameter("isrc") != null) ok(getBody()) else MockResponse().setResponseCode(404) }

        assertNotNull(source().resolve(query(spotify = SPOTIFY, isrc = "FR8EU2300090")))
        assertEquals(listOf("spotifyId", "isrc"), seen.map { it.requestUrl!!.queryParameterNames.first() })
    }

    @Test fun `the request carries Stash's User-Agent`() = runTest {
        source().resolve(query(spotify = SPOTIFY))
        assertEquals("Stash/test (Android)", seen[0].getHeader("User-Agent"))
    }

    // ── what a hit becomes ──────────────────────────────────────────────────────

    @Test fun `a hit is word-synced TTML with the lyric id kept and no credit`() = runTest {
        handler = { ok(getBody(id = 269710089745311L)) }

        val r = source().resolve(query(spotify = SPOTIFY))!!

        assertEquals(AmllLyricsSource.SOURCE_ID, r.sourceId)
        assertNotNull(r.ttml)
        assertEquals("Hello world", r.plainText)
        assertTrue(r.syncedLrc!!.contains("Hello world"))
        assertEquals("269710089745311", r.sourceLyricsId)
        assertEquals("AMLL TTML DB", r.provider)
        assertNull(r.credits)
    }

    @Test fun `an answer with no lyrics, or lyrics that aren't TTML, is a miss`() = runTest {
        handler = { ok(getBody(ttml = null)) }
        assertNull(source().resolve(query(spotify = SPOTIFY)))

        handler = { ok(getBody(ttml = "not xml at all")) }
        assertNull(source().resolve(query(spotify = SPOTIFY)))
    }

    @Test fun `a 200 whose body says another status is a miss`() = runTest {
        handler = { ok("""{"status":404,"error":"Not Found","message":"nothing"}""") }

        assertNull(source().resolve(query(spotify = SPOTIFY)))
    }

    // ── the search ──────────────────────────────────────────────────────────────

    @Test fun `with no ids the search asks for the title and the main artist, then fetches the match by id`() = runTest {
        serveSearch(searchBody(item(7L, listOf("Explorer"), listOf("Justice", "Connan Mockasin"))))

        val r = source().resolve(query())

        assertNotNull(r)
        val search = seen[0].requestUrl!!
        assertEquals("/v1/lyrics/search", search.encodedPath)
        assertEquals("Explorer", search.queryParameter("musicName"))
        assertEquals("Justice", search.queryParameter("artistName"))
        assertEquals(listOf("7"), getIds())
        assertEquals("7", r!!.sourceLyricsId)
    }

    @Test fun `a fuzzy hit with another title is never fetched`() = runTest {
        serveSearch(searchBody(item(7L, listOf("Explorer Part 2"), listOf("Justice"))))

        assertNull(source().resolve(query()))
        assertTrue(getIds().isEmpty())
    }

    @Test fun `a hit by another artist is never fetched`() = runTest {
        serveSearch(searchBody(item(7L, listOf("Explorer"), listOf("Somebody Else"))))

        assertNull(source().resolve(query()))
        assertTrue(getIds().isEmpty())
    }

    @Test fun `brackets, case and punctuation don't stop a title matching`() = runTest {
        serveSearch(searchBody(item(7L, listOf("EXPLORER (feat. Connan Mockasin) [Remastered]"), listOf("justice"))))

        assertNotNull(source().resolve(query()))
        assertEquals(listOf("7"), getIds())
    }

    @Test fun `of two exact matches the one on the same album wins, else the first`() = runTest {
        serveSearch(
            searchBody(
                item(1L, listOf("Explorer"), listOf("Justice"), listOf("Some Compilation")),
                item(2L, listOf("Explorer"), listOf("Justice"), listOf("Hyperdrama")),
            ),
        )
        source().resolve(query())
        assertEquals(listOf("2"), getIds())

        seen.clear()
        source().resolve(query(album = "Unlisted Album"))
        assertEquals(listOf("1"), getIds())
    }

    @Test fun `a search with no items is a miss`() = runTest {
        serveSearch(searchBody())

        assertNull(source().resolve(query()))
        assertTrue(getIds().isEmpty())
    }

    // ── failures ────────────────────────────────────────────────────────────────

    @Test fun `a 404 is a miss without the skip window`() = runTest {
        val s = source()
        assertNull(s.resolve(query(spotify = SPOTIFY)))
        assertNull(s.resolve(query(spotify = SPOTIFY))) // asked again, not skipped
        assertEquals(4, seen.size) // get + search, twice
    }

    @Test fun `a 429 pauses the source and is thrown, so an upgrade pass hears about it`() = runTest {
        handler = { MockResponse().setResponseCode(429) }
        val s = source()

        assertThrows(AppleTtmlLyricsSource.HttpStatusException::class.java) { runBlocking { s.resolve(query(spotify = SPOTIFY)) } }
        val before = seen.size
        assertThrows(AmllLyricsSource.SkippedException::class.java) { runBlocking { s.resolve(query(spotify = SPOTIFY)) } }
        assertEquals("no request while the window is open", before, seen.size)
    }

    @Test fun `the skip window closes after ten minutes`() = runTest {
        handler = { MockResponse().setResponseCode(429) }
        val s = source()
        assertThrows(AppleTtmlLyricsSource.HttpStatusException::class.java) { runBlocking { s.resolve(query(spotify = SPOTIFY)) } }

        now += AmllLyricsSource.SKIP_WINDOW_MS + 1
        handler = { ok(getBody()) }

        assertNotNull(s.resolve(query(spotify = SPOTIFY)))
    }

    @Test fun `a 502 pauses the source and the rest of that walk is not sent`() = runTest {
        handler = { MockResponse().setResponseCode(502) }
        val s = source()

        assertNull(s.resolve(query(spotify = SPOTIFY, isrc = "FR8EU2300090")))
        assertEquals("the walk stopped at the first failure", 1, seen.size)
        assertThrows(AmllLyricsSource.SkippedException::class.java) { runBlocking { s.resolve(query(spotify = SPOTIFY)) } }
    }

    @Test fun `a 200 that isn't JSON pauses the source`() = runTest {
        handler = { ok("<html>Just a moment...</html>") }
        val s = source()

        assertNull(s.resolve(query(spotify = SPOTIFY)))
        assertThrows(AmllLyricsSource.SkippedException::class.java) { runBlocking { s.resolve(query(spotify = SPOTIFY)) } }
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    @Test fun `norm keeps letters and digits of any script and drops bracketed parts`() {
        assertEquals("me", AmllLyricsSource.norm("ME! (feat. Brendon Urie)"))
        assertEquals("explorer", AmllLyricsSource.norm("Explorer [Remastered 2023]"))
        assertEquals("夜に駆ける", AmllLyricsSource.norm("夜に駆ける"))
        assertEquals("夜に駆ける", AmllLyricsSource.norm("夜に駆ける（TV size）"))
    }

    @Test fun `the main artist is the first credited name`() {
        assertEquals("Justice", AmllLyricsSource.primaryArtist("Justice, Connan Mockasin"))
        assertEquals("A", AmllLyricsSource.primaryArtist("A feat. B"))
        assertEquals("", AmllLyricsSource.primaryArtist(""))
    }

    private companion object {
        const val SPOTIFY = "2Rk4JlNc2TPmZe2af99d45"

        /** One word-timed line, in the shape [com.stash.data.lyrics.parser.TtmlParser] reads. */
        val TTML = SpicyLyricsSource.BUILT_TTML_HEAD +
            "<body dur=\"5.000\"><div begin=\"1.000\" end=\"5.000\">" +
            "<p begin=\"1.000\" end=\"2.500\" ttm:agent=\"v1\" itunes:key=\"L1\">" +
            "<span begin=\"1.000\" end=\"1.500\">Hello</span> <span begin=\"1.500\" end=\"2.500\">world</span></p>" +
            "</div></body></tt>"
    }
}