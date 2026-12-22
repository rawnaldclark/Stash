package com.stash.data.ytmusic

import com.stash.core.auth.TokenManager
import com.stash.core.auth.youtube.YouTubeCookieHelper
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** Issue #1111: making a YouTube Music playlist and adding to it. */
class InnerTubeClientPlaylistWriteTest {
    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() { server.shutdown() }

    private fun client(signedIn: Boolean = true): InnerTubeClient {
        val token = mock<TokenManager>()
        val cookies = mock<YouTubeCookieHelper>()
        runBlocking {
            whenever(token.getYouTubeCookie()).thenReturn(if (signedIn) "SAPISID=fake" else null)
            whenever(token.getYouTubeIdentity()).thenReturn(null)
        }
        whenever(cookies.extractSapiSid(any())).thenReturn("fake")
        whenever(cookies.generateAuthHeader(any())).thenReturn("SAPISIDHASH fake")
        return InnerTubeClient(OkHttpClient(), token, cookies).also {
            it.apiBaseOverride = server.url("/youtubei/v1").toString().trimEnd('/')
        }
    }

    @Test fun `create posts the title, a private status and the videos in order, signed in`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"playlistId":"PLnew123"}"""))
        val id = client().createPlaylist("Road trip", "Exported from Stash", listOf("aaaaaaaaaaa", "bbbbbbbbbbb"))
        assertEquals(PlaylistEdit.Done("PLnew123"), id)
        val r = server.takeRequest()
        assertTrue(r.path!!, r.path!!.startsWith("/youtubei/v1/playlist/create"))
        assertEquals("SAPISIDHASH fake", r.getHeader("Authorization"))
        val sent = r.body.readUtf8()
        assertTrue(sent, sent.contains(""""title":"Road trip""""))
        assertTrue(sent, sent.contains(""""privacyStatus":"PRIVATE""""))
        assertTrue(sent, sent.contains(""""videoIds":["aaaaaaaaaaa","bbbbbbbbbbb"]"""))
    }

    @Test fun `create is never sent signed out`() = runBlocking<Unit> {
        assertEquals(PlaylistEdit.Failed, client(signedIn = false).createPlaylist("Road trip", "", listOf("aaaaaaaaaaa")))
        assertEquals(0, server.requestCount)
    }

    @Test fun `an empty playlist is asked for without a list of videos`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"playlistId":"PLnew123"}"""))
        assertEquals(PlaylistEdit.Done("PLnew123"), client().createPlaylist("Road trip", "", emptyList()))
        val sent = server.takeRequest().body.readUtf8()
        assertFalse(sent, sent.contains("videoIds"))
    }

    @Test fun `a refused or empty answer makes no playlist`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(403).setBody("no"))
        assertEquals(PlaylistEdit.Failed, client().createPlaylist("Road trip", "", listOf("aaaaaaaaaaa")))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"other":1}"""))
        assertEquals(PlaylistEdit.Failed, client().createPlaylist("Road trip", "", listOf("aaaaaaaaaaa")))
    }

    @Test fun `only HTTP 400 is about what was sent`() = runBlocking<Unit> {
        for (status in listOf(400, 401, 403, 404, 409, 429, 500, 503)) {
            val expected = if (status == 400) PlaylistEdit.Refused else PlaylistEdit.Failed
            server.enqueue(MockResponse().setResponseCode(status))
            assertEquals("create, $status", expected, client().createPlaylist("Road trip", "", listOf("aaaaaaaaaaa")))
            server.enqueue(MockResponse().setResponseCode(status))
            assertEquals("add, $status", expected, client().addToPlaylist("PLnew123", listOf("aaaaaaaaaaa")))
        }
        // Offline.
        val gone = client()
        server.shutdown()
        assertEquals(PlaylistEdit.Failed, gone.createPlaylist("Road trip", "", listOf("aaaaaaaaaaa")))
        assertEquals(PlaylistEdit.Failed, gone.addToPlaylist("PLnew123", listOf("aaaaaaaaaaa")))
    }

    @Test fun `add sends one ACTION_ADD_VIDEO a video and reads STATUS_SUCCEEDED`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"STATUS_SUCCEEDED"}"""))
        assertEquals(PlaylistEdit.Done("VLPLnew123"), client().addToPlaylist("VLPLnew123", listOf("ccccccccccc", "ddddddddddd")))
        val r = server.takeRequest()
        assertTrue(r.path!!, r.path!!.startsWith("/youtubei/v1/browse/edit_playlist"))
        val sent = r.body.readUtf8()
        assertTrue("the VL prefix is dropped: $sent", sent.contains(""""playlistId":"PLnew123""""))
        assertEquals(2, Regex("ACTION_ADD_VIDEO").findAll(sent).count())
        assertTrue(sent, sent.contains(""""addedVideoId":"ddddddddddd""""))
    }

    @Test fun `add fails on any other status`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"STATUS_FAILED"}"""))
        assertEquals(PlaylistEdit.Failed, client().addToPlaylist("PLnew123", listOf("ccccccccccc")))
    }
}
