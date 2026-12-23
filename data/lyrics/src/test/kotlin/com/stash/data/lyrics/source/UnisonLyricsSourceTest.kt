package com.stash.data.lyrics.source

import com.stash.core.common.Clock
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * Unison: the order its ids are asked in (one per request), how each format maps onto the pipeline,
 * the credit it carries (submitter + song page), and what opens the skip window.
 * Robolectric for real org.json + android.util.Log.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class UnisonLyricsSourceTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpClient()
    private val seen = CopyOnWriteArrayList<RecordedRequest>()

    /** The answer for every request; default 404. */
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

    private fun source(
        isrcResolver: IsrcResolver? = null,
        appleMusicIds: AppleMusicIdResolver? = null,
    ) = UnisonLyricsSource(
        client, "test", baseUrl = server.url("/").toString().trimEnd('/'), clock = clock,
        isrcResolver = isrcResolver, appleMusicIds = appleMusicIds, lyricsDns = Dns.SYSTEM,
    )

    private fun query(
        spotify: String? = null,
        apple: String? = null,
        tidal: String? = null,
        isrc: String? = null,
        youtube: String? = null,
        interactive: Boolean = true,
        searchForIds: Boolean = false,
    ) = LyricsQuery(
        trackId = 1L, title = "Explorer", artist = "Justice, Connan Mockasin", album = "Hyperdrama",
        albumArtist = null, durationMs = 200_000L, youtubeVideoId = youtube, isrc = isrc,
        interactive = interactive, onDemand = true, spotifyTrackId = spotify, appleMusicId = apple,
        tidalTrackId = tidal, searchForIds = searchForIds,
    )

    private fun submitter(keyId: String? = KEY_ID, name: String? = "boidu"): JSONObject =
        JSONObject().apply {
            keyId?.let { put("keyId", it) }
            name?.let { put("displayName", it) }
        }

    private fun body(
        format: String = "ttml",
        lyrics: String = TTML,
        syncType: String = "richsync",
        videoId: String? = VIDEO_ID,
        hidden: Boolean = false,
        submitter: JSONObject? = submitter(),
    ): String {
        val data = JSONObject()
            .put("format", format).put("lyrics", lyrics).put("syncType", syncType)
            .put("language", "en").put("hidden", hidden)
        videoId?.let { data.put("videoId", it) }
        submitter?.let { data.put("submitter", it) }
        return JSONObject().put("success", true).put("data", data).toString()
    }

    private fun ok(json: String) = MockResponse().setResponseCode(200).setBody(json)

    private fun answerEverything(json: String) { handler = { ok(json) } }

    // ── order ───────────────────────────────────────────────────────────────────

    @Test fun `it is an on-demand source`() {
        assertTrue(source().onDemandOnly)
    }

    @Test fun `ids are asked one at a time, Spotify then Apple then Tidal then ISRC then YouTube then title and artist`() = runTest {
        val result = source().resolve(
            query(spotify = SPOTIFY, apple = "1724935872", tidal = "12345", isrc = "FR8EU2300090", youtube = VIDEO_ID),
        )

        assertNull(result)
        val urls = seen.map { it.requestUrl!! }
        assertEquals(listOf("spotify", "apple_music", "tidal", "isrc", "v", "song"), urls.map { it.queryParameterNames.first() })
        assertTrue("every id request carries only its own id", urls.take(5).all { it.querySize == 1 })
        assertEquals(listOf(SPOTIFY, "1724935872", "12345", "FR8EU2300090", VIDEO_ID), urls.take(5).map { it.queryParameterValue(0) })
        assertTrue(urls.all { it.encodedPath == "/lyrics" })
    }

    @Test fun `the first hit ends the walk`() = runTest {
        answerEverything(body())

        val result = source().resolve(query(spotify = SPOTIFY, isrc = "FR8EU2300090"))

        assertNotNull(result)
        assertEquals(1, seen.size)
        assertEquals(SPOTIFY, seen[0].requestUrl!!.queryParameter("spotify"))
    }

    @Test fun `a miss on one id falls through to the next`() = runTest {
        handler = { req -> if (req.requestUrl!!.queryParameter("isrc") != null) ok(body()) else MockResponse().setResponseCode(404) }

        val result = source().resolve(query(spotify = SPOTIFY, isrc = "FR8EU2300090"))

        assertNotNull(result)
        assertEquals(listOf("spotify", "isrc"), seen.map { it.requestUrl!!.queryParameterNames.first() })
    }

    @Test fun `title and artist go last, with the main artist only and the duration in seconds`() = runTest {
        source().resolve(query())

        assertEquals(1, seen.size)
        val url = seen[0].requestUrl!!
        assertEquals("Explorer", url.queryParameter("song"))
        assertEquals("Justice", url.queryParameter("artist"))
        assertEquals("200", url.queryParameter("duration"))
    }

    @Test fun `a first lookup takes the Apple Music id that is cached and searches nothing`() = runTest {
        val apple = mockk<AppleMusicIdResolver>()
        every { apple.cached(any()) } returns "1724935872"

        source(appleMusicIds = apple).resolve(query())

        assertEquals("1724935872", seen[0].requestUrl!!.queryParameter("apple_music"))
        verify(exactly = 1) { apple.cached(any()) }
        coVerify(exactly = 0) { apple.resolve(any()) }
    }

    @Test fun `an upgrade pass searches for the Apple Music id and for an ISRC`() = runTest {
        val apple = mockk<AppleMusicIdResolver>()
        coEvery { apple.resolve(any()) } returns "999"
        val isrcs = mockk<IsrcResolver>()
        coEvery { isrcs.resolve(any()) } returns "us-aaa-00-00001"

        source(isrcResolver = isrcs, appleMusicIds = apple).resolve(query(searchForIds = true))

        assertEquals(listOf("apple_music", "isrc", "song"), seen.map { it.requestUrl!!.queryParameterNames.first() })
        assertEquals("999", seen[0].requestUrl!!.queryParameter("apple_music"))
        assertEquals("USAAA0000001", seen[1].requestUrl!!.queryParameter("isrc"))
    }

    @Test fun `a first lookup never searches for an ISRC`() = runTest {
        val isrcs = mockk<IsrcResolver>()

        source(isrcResolver = isrcs).resolve(query())

        coVerify(exactly = 0) { isrcs.resolve(any()) }
    }

    @Test fun `the request carries Stash's User-Agent`() = runTest {
        source().resolve(query(spotify = SPOTIFY))
        assertEquals("Stash/test (Android)", seen[0].getHeader("User-Agent"))
    }

    // ── what an answer becomes ──────────────────────────────────────────────────

    @Test fun `richsync TTML is word-synced, credited to the submitter, and keeps the video id for the song link`() = runTest {
        answerEverything(body())

        val r = source().resolve(query(spotify = SPOTIFY))!!

        assertEquals(UnisonLyricsSource.SOURCE_ID, r.sourceId)
        assertNotNull(r.ttml)
        assertEquals("Hello world", r.plainText)
        assertTrue(r.syncedLrc!!.contains("Hello world"))
        assertEquals(VIDEO_ID, r.sourceLyricsId)
        assertEquals("Unison", r.provider)
        assertEquals("en", r.language)
        assertEquals(
            LyricsCredits("boidu", "https://unison.betterlyrics.org/curator/$KEY_ID", null, null),
            r.credits,
        )
    }

    @Test fun `linesync TTML is kept as LRC with no TTML, so it is no word-synced upgrade`() = runTest {
        answerEverything(body(syncType = "linesync"))

        val r = source().resolve(query(spotify = SPOTIFY))!!

        assertNull(r.ttml)
        assertTrue(r.syncedLrc!!.contains("Hello world"))
    }

    @Test fun `an LRC answer is line-synced with no TTML`() = runTest {
        val lrc = "[00:01.00]Hello\n[00:03.00]World"
        answerEverything(body(format = "lrc", lyrics = lrc, syncType = "linesync"))

        val r = source().resolve(query(spotify = SPOTIFY))!!

        assertNull(r.ttml)
        assertEquals(lrc, r.syncedLrc)
        assertEquals("Hello\nWorld", r.plainText)
    }

    @Test fun `plain text is a miss, so LRCLIB and KuGou still get their turn`() = runTest {
        answerEverything(body(format = "plain", lyrics = "just words", syncType = "plain"))

        assertNull(source().resolve(query(spotify = SPOTIFY)))
    }

    @Test fun `a hidden entry is a miss`() = runTest {
        answerEverything(body(hidden = true))

        assertNull(source().resolve(query(spotify = SPOTIFY)))
    }

    @Test fun `no video id means no song page to credit, so the lyrics are not taken`() = runTest {
        answerEverything(body(videoId = null))

        assertNull(source().resolve(query(spotify = SPOTIFY)))
    }

    @Test fun `an answer with no submitter is still lyrics, with no names`() = runTest {
        answerEverything(body(submitter = null))

        val r = source().resolve(query(spotify = SPOTIFY))!!

        assertNull(r.credits)
        assertEquals(VIDEO_ID, r.sourceLyricsId)
    }

    @Test fun `a submitter with no key id has a name but no link`() = runTest {
        answerEverything(body(submitter = submitter(keyId = null)))

        val credits = source().resolve(query(spotify = SPOTIFY))!!.credits!!

        assertEquals("boidu", credits.uploaderName)
        assertNull(credits.uploaderUrl)
    }

    @Test fun `success false is a miss`() = runTest {
        answerEverything("""{"success":false,"error":"Not found","code":"NOT_FOUND"}""")

        assertNull(source().resolve(query(spotify = SPOTIFY)))
    }

    // ── failures ────────────────────────────────────────────────────────────────

    @Test fun `a 404 is a miss without the skip window`() = runTest {
        val s = source()
        assertNull(s.resolve(query(spotify = SPOTIFY)))
        assertNull(s.resolve(query(spotify = SPOTIFY))) // asked again, not skipped
        assertEquals(4, seen.size) // spotify + title/artist, twice
    }

    @Test fun `an interactive 503 (still matching the id) is a miss for that id and the walk moves on`() = runTest {
        handler = { req ->
            if (req.requestUrl!!.queryParameter("spotify") != null) MockResponse().setResponseCode(503).setHeader("Retry-After", "1")
            else ok(body())
        }

        val r = source().resolve(query(spotify = SPOTIFY, isrc = "FR8EU2300090", interactive = true))

        assertNotNull(r)
        assertEquals(listOf("spotify", "isrc"), seen.map { it.requestUrl!!.queryParameterNames.first() })
    }

    @Test fun `a background 503 is retried, and the retry can win`() = runTest {
        var spotifyCalls = 0
        handler = { req ->
            if (req.requestUrl!!.queryParameter("spotify") == null) MockResponse().setResponseCode(404)
            else if (++spotifyCalls == 1) MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
            else ok(body())
        }

        val r = source().resolve(query(spotify = SPOTIFY, interactive = false))

        assertNotNull(r)
        assertEquals(2, spotifyCalls)
    }

    @Test fun `a 429 pauses the source and is thrown, so an upgrade pass hears about it`() = runTest {
        handler = { MockResponse().setResponseCode(429) }
        val s = source()

        assertThrows(AppleTtmlLyricsSource.HttpStatusException::class.java) { runBlocking { s.resolve(query(spotify = SPOTIFY)) } }
        val before = seen.size
        assertThrows(UnisonLyricsSource.SkippedException::class.java) { runBlocking { s.resolve(query(spotify = SPOTIFY)) } }
        assertEquals("no request while the window is open", before, seen.size)
    }

    @Test fun `the skip window closes after ten minutes`() = runTest {
        handler = { MockResponse().setResponseCode(429) }
        val s = source()
        assertThrows(AppleTtmlLyricsSource.HttpStatusException::class.java) { runBlocking { s.resolve(query(spotify = SPOTIFY)) } }

        now += UnisonLyricsSource.SKIP_WINDOW_MS + 1
        handler = { ok(body()) }

        assertNotNull(s.resolve(query(spotify = SPOTIFY)))
    }

    @Test fun `a 403 pauses the source and the rest of that walk is not sent`() = runTest {
        handler = { MockResponse().setResponseCode(403) }
        val s = source()

        assertNull(s.resolve(query(spotify = SPOTIFY, isrc = "FR8EU2300090")))
        assertEquals("the walk stopped at the first 403", 1, seen.size)
        assertThrows(UnisonLyricsSource.SkippedException::class.java) { runBlocking { s.resolve(query(spotify = SPOTIFY)) } }
    }

    @Test fun `a 200 that isn't JSON, a challenge page, pauses the source`() = runTest {
        answerEverything("<html>Just a moment...</html>")
        val s = source()

        assertNull(s.resolve(query(spotify = SPOTIFY)))
        assertThrows(UnisonLyricsSource.SkippedException::class.java) { runBlocking { s.resolve(query(spotify = SPOTIFY)) } }
    }

    @Test fun `a 500 pauses the source`() = runTest {
        handler = { MockResponse().setResponseCode(500) }
        val s = source()

        assertNull(s.resolve(query(spotify = SPOTIFY)))
        assertThrows(UnisonLyricsSource.SkippedException::class.java) { runBlocking { s.resolve(query(spotify = SPOTIFY)) } }
    }

    // ── helpers the UI and the other source lean on ─────────────────────────────

    @Test fun `the song link is built from the stored video id`() {
        assertEquals("https://unison.betterlyrics.org/song/Ugr4KKK_SqY", UnisonLyricsSource.songUrl("Ugr4KKK_SqY"))
        assertEquals("https://unison.betterlyrics.org/song/a%20b", UnisonLyricsSource.songUrl("a b"))
        assertNull(UnisonLyricsSource.songUrl(null))
        assertNull(UnisonLyricsSource.songUrl("  "))
    }

    @Test fun `the main artist is the first credited name`() {
        assertEquals("Justice", UnisonLyricsSource.primaryArtist("Justice, Connan Mockasin"))
        assertEquals("Artist A", UnisonLyricsSource.primaryArtist("Artist A feat. Artist B"))
        assertEquals("Artist A", UnisonLyricsSource.primaryArtist("Artist A & Artist B"))
        assertEquals("Solo", UnisonLyricsSource.primaryArtist("Solo"))
        assertFalse(UnisonLyricsSource.primaryArtist("").isNotEmpty())
    }

    private companion object {
        const val SPOTIFY = "2Rk4JlNc2TPmZe2af99d45"
        const val VIDEO_ID = "Ugr4KKK_SqY"
        const val KEY_ID = "a80e8e35cf2d400a2d6a52abb66118690f0c81a7bfad4c4a1603d61e85ae6ea2"

        /** One word-timed line, in the shape [com.stash.data.lyrics.parser.TtmlParser] reads. */
        val TTML = SpicyLyricsSource.BUILT_TTML_HEAD +
            "<body dur=\"5.000\"><div begin=\"1.000\" end=\"5.000\">" +
            "<p begin=\"1.000\" end=\"2.500\" ttm:agent=\"v1\" itunes:key=\"L1\">" +
            "<span begin=\"1.000\" end=\"1.500\">Hello</span> <span begin=\"1.500\" end=\"2.500\">world</span></p>" +
            "</div></body></tt>"
    }
}