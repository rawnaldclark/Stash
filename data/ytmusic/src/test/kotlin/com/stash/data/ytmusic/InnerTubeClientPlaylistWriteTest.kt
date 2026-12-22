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
import org.junit.Assert.assertNull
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
        assertEquals("PLnew123", id)
        val r = server.takeRequest()
        assertTrue(r.path!!, r.path!!.startsWith("/youtubei/v1/playlist/create"))
        assertEquals("SAPISIDHASH fake", r.getHeader("Authorization"))
        val sent = r.body.readUtf8()
        assertTrue(sent, sent.contains(""""title":"Road trip""""))
        assertTrue(sent, sent.contains(""""privacyStatus":"PRIVATE""""))
        assertTrue(sent, sent.contains(""""videoIds":["aaaaaaaaaaa","bbbbbbbbbbb"]"""))
    }

    @Test fun `create is never sent signed out`() = runBlocking<Unit> {
        assertNull(client(signedIn = false).createPlaylist("Road trip", "", listOf("aaaaaaaaaaa")))
        assertEquals(0, server.requestCount)
    }

    @Test fun `a refused or empty answer makes no playlist`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(403).setBody("no"))
        assertNull(client().createPlaylist("Road trip", "", listOf("aaaaaaaaaaa")))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"other":1}"""))
        assertNull(client().createPlaylist("Road trip", "", listOf("aaaaaaaaaaa")))
    }

    @Test fun `add sends one ACTION_ADD_VIDEO a video and reads STATUS_SUCCEEDED`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"STATUS_SUCCEEDED"}"""))
        assertTrue(client().addToPlaylist("VLPLnew123", listOf("ccccccccccc", "ddddddddddd")))
        val r = server.takeRequest()
        assertTrue(r.path!!, r.path!!.startsWith("/youtubei/v1/browse/edit_playlist"))
        val sent = r.body.readUtf8()
        assertTrue("the VL prefix is dropped: $sent", sent.contains(""""playlistId":"PLnew123""""))
        assertEquals(2, Regex("ACTION_ADD_VIDEO").findAll(sent).count())
        assertTrue(sent, sent.contains(""""addedVideoId":"ddddddddddd""""))
    }

    @Test fun `add fails on any other status`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"STATUS_FAILED"}"""))
        assertFalse(client().addToPlaylist("PLnew123", listOf("ccccccccccc")))
    }
}
