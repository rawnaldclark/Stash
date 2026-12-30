package com.stash.data.ytmusic

import com.stash.core.auth.TokenManager
import com.stash.core.auth.youtube.YouTubeCookieHelper
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock

/** Whether YouTube's search refuses this phone just now: what counts as a refusal, and how long it stands. */
class YouTubeSearchGateTest {
    private var now = 0L
    private val gate = YouTubeSearchGate { now }
    private val server = MockWebServer().also { it.start() }
    private val client = InnerTubeClient(OkHttpClient(), mock<TokenManager>(), mock<YouTubeCookieHelper>(), searchGate = gate)
        .also { it.apiBaseOverride = server.url("/youtubei/v1").toString().trimEnd('/') }
    private val api = YTMusicApiClient(client)

    @After fun tearDown() { server.shutdown() }

    private fun answer(code: Int) = MockResponse().setResponseCode(code).setBody("{}")

    @Test fun `a refusal stands for two minutes, and any answered search ends it`() {
        assertFalse(gate.refuses)
        for (code in listOf(403, 429)) {
            gate.note(code)
            assertTrue(gate.refuses)
            now += YouTubeSearchGate.REFUSED_FOR_NS - 1
            assertTrue(gate.refuses)
            now += 1
            assertFalse(gate.refuses)
        }
        gate.note(403)
        gate.note(200)
        assertFalse(gate.refuses)
    }

    @Test fun `no answer and a server's own error say nothing about it`() {
        for (code in listOf(-1, 401, 404, 500, 503)) {
            gate.note(code)
            assertFalse("$code", gate.refuses)
        }
        gate.note(403)
        gate.note(-1)
        gate.note(500)
        assertTrue(gate.refuses)
    }

    @Test fun `every search is noted as it goes`() = runBlocking {
        server.enqueue(answer(403))
        assertNull(client.search("Radiohead Within"))
        assertTrue(api.searchRefused)

        server.enqueue(answer(200))
        client.search("Radiohead Within")
        assertFalse(api.searchRefused)

        client.apiBaseOverride = "http://127.0.0.1:1" // nobody there
        assertNull(client.search("Radiohead Within"))
        assertFalse(api.searchRefused)
    }

    @Test fun `a refusal counts though the caller stopped waiting before it came`() = runBlocking {
        server.enqueue(answer(403).setHeadersDelay(600, TimeUnit.MILLISECONDS))
        assertNull(withTimeoutOrNull(100) { client.search("Radiohead Within") })
        assertTrue(gate.refuses)
    }

    @Test fun `a page that is refused is not a search that is refused`() = runBlocking {
        server.enqueue(answer(403))
        assertNull(client.browse("FEmusic_home"))
        assertEquals(1, server.requestCount)
        assertFalse(gate.refuses)
    }
}
