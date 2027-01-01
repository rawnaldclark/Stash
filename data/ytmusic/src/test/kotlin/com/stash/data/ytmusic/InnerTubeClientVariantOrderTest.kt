package com.stash.data.ytmusic

import com.google.common.truth.Truth.assertThat
import com.stash.core.auth.TokenManager
import com.stash.core.auth.youtube.YouTubeCookieHelper
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * YouTube blocks clients one policy change at a time (2026-09-06, anonymous,
 * on the Pixel 6: every ANDROID_VR build answered "Sign in to confirm you're
 * not a bot", the Music clients "Please sign in", while VISIONOS served
 * direct URLs). So the audio order carries more than two clients, and the
 * one that last served goes first, so a working day costs one request, not
 * a hunt through the blocked ones.
 */
class InnerTubeClientVariantOrderTest {

    private lateinit var server: MockWebServer
    private lateinit var client: InnerTubeClient

    private val blocked = """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Sign in to confirm you're not a bot"}}"""
    private val served = """{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[""" +
        """{"mimeType":"audio/webm; codecs=\"opus\"","bitrate":140000,"url":"https://rr1.googlevideo.com/videoplayback?id=1"}]}}"""

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        val token: TokenManager = mock()
        val cookies: YouTubeCookieHelper = mock()
        runBlocking { whenever(token.getYouTubeCookie()).thenReturn(null) }
        client = InnerTubeClient(OkHttpClient(), token, cookies).also {
            it.apiBaseOverride = server.url("/youtubei/v1").toString().trimEnd('/')
        }
    }

    @After fun tearDown() { server.shutdown() }

    /** The judge a real play uses: the first direct audio URL, as-is. */
    private val firstDirectUrl: suspend (JsonObject, String?) -> String? = { response, _ ->
        response["streamingData"]?.jsonObject?.get("adaptiveFormats")?.jsonArray
            ?.firstOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.content
    }

    @Test
    fun `the client that last served goes first next time`() = runBlocking {
        // First play: the first two clients are blocked, the third serves.
        server.enqueue(MockResponse().setResponseCode(200).setBody(blocked))
        server.enqueue(MockResponse().setResponseCode(200).setBody(blocked))
        server.enqueue(MockResponse().setResponseCode(200).setBody(served))
        val first = client.playerForAudio("vid1", firstDirectUrl)
        val third = InnerTubeClient.AUDIO_VARIANT_ORDER[2]
        assertThat(first?.variant).isEqualTo(third)
        repeat(3) { server.takeRequest() }

        // Second play: it is asked first, and one request is all it takes.
        server.enqueue(MockResponse().setResponseCode(200).setBody(served))
        val second = client.playerForAudio("vid2", firstDirectUrl)

        assertThat(second?.url).isEqualTo("https://rr1.googlevideo.com/videoplayback?id=1")
        val request = server.takeRequest()
        assertThat(request.getHeader("X-YouTube-Client-Name")).isEqualTo(third.clientNameId)
        assertThat(server.requestCount).isEqualTo(4)
    }

    @Test
    fun `a client with AAC only serves its song, and the next one is asked for in Opus again`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(blocked)) // VISIONOS: a video "made for kids"
        server.enqueue(MockResponse().setResponseCode(200).setBody(served))  // IOS_PRODUCER
        assertThat(client.playerForAudio("vid1", firstDirectUrl)?.variant).isEqualTo(InnerTubeVariant.IOS_PRODUCER)
        repeat(2) { server.takeRequest() }

        server.enqueue(MockResponse().setResponseCode(200).setBody(served))
        assertThat(client.playerForAudio("vid2", firstDirectUrl)?.variant).isEqualTo(InnerTubeVariant.VISIONOS)
        assertThat(server.takeRequest().getHeader("X-YouTube-Client-Name")).isEqualTo(InnerTubeVariant.VISIONOS.clientNameId)
    }

    /** 2026-12-22: about one visitor id in ten is refused by one of YouTube's apps, for every video. */
    @Test
    fun `a client that refuses this visitor with HTTP 400 moves the walk on to the next`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"code":400,"status":"FAILED_PRECONDITION"}}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody(served))

        assertThat(client.playerForAudio("vid1", firstDirectUrl)?.variant).isEqualTo(InnerTubeClient.AUDIO_VARIANT_ORDER[1])
    }

    /**
     * 2026-09-06 on the Pixel 6: IOS returned direct URLs that the tail probe
     * refused with 403 (the GVS wall, even with a web PO token), and the walk
     * ended there. A refused URL must move the walk on to the next client.
     */
    @Test
    fun `a refused direct url moves the walk on to the next client`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(blocked))   // VISIONOS
        server.enqueue(MockResponse().setResponseCode(200).setBody(served))    // IOS_PRODUCER: direct URL, but gated
        server.enqueue(MockResponse().setResponseCode(200).setBody(served))    // ANDROID_VR
        val offered = mutableListOf<String>()
        val judge: suspend (JsonObject, String?) -> String? = { response, _ ->
            val url = firstDirectUrl(response, null)!!
            offered += url
            if (offered.size == 1) null else url // the first offer is the gated one
        }

        val stream = client.playerForAudio("vid1", judge)

        assertThat(stream?.variant).isEqualTo(InnerTubeVariant.ANDROID_VR)
        assertThat(offered).hasSize(2)
        // And the next play asks ANDROID_VR first.
        server.enqueue(MockResponse().setResponseCode(200).setBody(served))
        client.playerForAudio("vid2", firstDirectUrl)
        repeat(3) { server.takeRequest() }
        assertThat(server.takeRequest().getHeader("X-YouTube-Client-Name")).isEqualTo(InnerTubeVariant.ANDROID_VR.clientNameId)
    }
}
