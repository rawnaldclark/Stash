package com.stash.data.ytmusic

import com.stash.core.auth.TokenManager
import com.stash.core.auth.youtube.YouTubeCookieHelper
import com.stash.data.ytmusic.YouTubeExportMiss.Why
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * The export to YouTube Music (issue #1111) against a stand-in that refuses what the real one is reported to refuse
 * (ytmusicapi issues 209, 434 and 642): HTTP 400 for a whole call with one deleted or private video in it, and for a title with
 * < or > in it.
 */
class YouTubeMusicExportRefusalsTest {
    private val youTube = StandIn()
    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer().also { it.dispatcher = youTube; it.start() } }
    @After fun tearDown() { server.shutdown() }

    private class StandIn : Dispatcher() {
        /** Deleted and private videos. */
        var gone = emptySet<String>()

        /** The HTTP status the first add gets instead of an answer. */
        var firstAddFailsWith: Int? = null

        var title: String? = null
        val playlist = mutableListOf<String>()
        var creates = 0
        var adds = 0

        @Synchronized override fun dispatch(request: RecordedRequest): MockResponse {
            val sent = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            return if (request.path!!.contains("playlist/create")) {
                creates++
                val name = sent["title"]!!.jsonPrimitive.content
                val videos = (sent["videoIds"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
                if (name.any { it in "<>" } || videos.any { it in gone }) return REFUSED
                title = name
                playlist += videos
                MockResponse().setBody("""{"playlistId":"PLmade"}""")
            } else {
                firstAddFailsWith?.takeIf { adds == 0 }?.let { adds++; return MockResponse().setResponseCode(it) }
                adds++
                val videos = sent["actions"]!!.jsonArray.map { it.jsonObject["addedVideoId"]!!.jsonPrimitive.content }
                if (videos.any { it in gone }) return REFUSED
                playlist += videos
                MockResponse().setBody("""{"status":"STATUS_SUCCEEDED"}""")
            }
        }

        private companion object {
            val REFUSED: MockResponse = MockResponse().setResponseCode(400)
                .setBody("""{"error":{"code":400,"message":"Precondition check failed.","status":"FAILED_PRECONDITION"}}""")
        }
    }

    private fun export(name: String, songs: List<YouTubeExportSong>): YouTubeMusicExportResult.Created {
        val token = mock<TokenManager>()
        val cookies = mock<YouTubeCookieHelper>()
        runBlocking {
            whenever(token.getYouTubeCookie()).thenReturn("SAPISID=fake")
            whenever(token.getYouTubeIdentity()).thenReturn(null)
        }
        whenever(cookies.extractSapiSid(any())).thenReturn("fake")
        whenever(cookies.generateAuthHeader(any())).thenReturn("SAPISIDHASH fake")
        val client = InnerTubeClient(OkHttpClient(), token, cookies).also {
            it.apiBaseOverride = server.url("/youtubei/v1").toString().trimEnd('/')
        }
        return runBlocking { YouTubeMusicPlaylistExport(client).export(name, songs) } as YouTubeMusicExportResult.Created
    }

    private fun id(n: Int) = "v" + n.toString().padStart(10, '0')
    private fun song(n: Int) = YouTubeExportSong("Artist", "Song $n", youtubeId = id(n))
    private fun refused(vararg n: Int) = n.map { YouTubeExportMiss(song(it), Why.REFUSED) }

    @Test fun `a deleted video costs its own song, not the 50 it was sent with`() {
        youTube.gone = setOf(id(77))
        val r = export("Road trip", (1..120).map(::song))
        assertEquals(((1..120) - 77).map(::id), youTube.playlist)
        assertEquals(YouTubeMusicExportResult.Created("PLmade", added = 119, missing = refused(77)), r)
        // The two batches of 50 and 20, and at most 12 more to find the one.
        assertTrue("${youTube.adds} adds", youTube.adds <= 2 + 12)
    }

    @Test fun `several deleted videos, the first and the last of a batch too, and the rest keep their order`() {
        val gone = intArrayOf(51, 100, 101, 113, 114, 120)
        youTube.gone = gone.map(::id).toSet()
        val r = export("Road trip", (1..120).map(::song))
        assertEquals(((1..120) - gone.toSet()).map(::id), youTube.playlist)
        assertEquals(refused(*gone), r.missing)
        assertEquals(114, r.added)
    }

    @Test fun `a deleted video among the first songs doesn't keep the playlist from being made`() {
        youTube.gone = setOf(id(3))
        val r = export("Road trip", (1..60).map(::song))
        // Refused with its first 50 songs, so made empty.
        assertEquals(2, youTube.creates)
        assertEquals(((1..60) - 3).map(::id), youTube.playlist)
        assertEquals(YouTubeMusicExportResult.Created("PLmade", added = 59, missing = refused(3)), r)
    }

    @Test fun `a playlist full of deleted videos makes a bounded number of calls, and every song is accounted for`() {
        // Every tenth song still exists.
        youTube.gone = ((1..600) - (10..600 step 10)).map(::id).toSet()
        val r = export("Old times", (1..600).map(::song))
        assertTrue("${youTube.adds} adds", youTube.adds <= 600 / YouTubeMusicPlaylistExport.CHUNK + YouTubeMusicPlaylistExport.MAX_SPLIT_CALLS)
        assertEquals(youTube.playlist.size, r.added)
        assertEquals(youTube.playlist.sorted(), youTube.playlist)
        assertEquals(((1..600).map(::id) - youTube.playlist.toSet()), r.missing.map { it.song.youtubeId })
        assertEquals(setOf(Why.REFUSED), r.missing.map { it.why }.toSet())
    }

    @Test fun `signed out, too many requests or trouble at YouTube splits nothing`() {
        for (status in listOf(401, 403, 429, 500, 503)) {
            youTube.playlist.clear()
            youTube.adds = 0
            youTube.firstAddFailsWith = status
            val r = export("Road trip", (1..120).map(::song))
            assertEquals("adds after a $status", 2, youTube.adds)
            assertEquals(((1..50) + (101..120)).map(::id), youTube.playlist)
            assertEquals((51..100).map { YouTubeExportMiss(song(it), Why.FAILED) }, r.missing)
            assertEquals(70, r.added)
        }
    }

    @Test fun `a name with angle brackets goes with look-alikes`() {
        export("songs <3 <mine>", listOf(song(1)))
        assertEquals("songs ‹3 ‹mine›", youTube.title)
        assertEquals(1, youTube.creates)
    }
}
