package com.stash.data.spotify

import com.stash.core.auth.spotify.SpotifyAccounts
import com.stash.core.auth.spotify.SpotifyAuthConfig
import com.stash.core.auth.spotify.SpotifyAuthManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Whether a song is in Liked Songs, by the web player's own question. Anything but a clear answer is null. */
class SpotifyInLibraryTest {

    private var asked: Request? = null

    private fun client(code: Int = 200, body: () -> String) = SpotifyApiClient(
        OkHttpClient.Builder().addInterceptor { chain ->
            asked = chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(body().toResponseBody("application/json".toMediaType())).build()
        }.build(),
        mockk<SpotifyAccounts> {
            coEvery { getSpotifyAccessToken() } returns "access-token"
            coEvery { getSpotifyClientId() } returns "client-id"
        },
        mockk<SpotifyAuthManager> {
            every { getClientVersion() } returns "1.2.3.4.g0"
            coEvery { getClientToken("client-id") } returns "client-token"
            every { getSpT() } returns null
        },
    )

    private fun ask(code: Int = 200, body: () -> String): Boolean? = runBlocking { client(code, body).isInLibrary("spotify:track:x1") }

    private fun saved(value: String) = """{"data":{"lookup":[{"__typename":"TrackResponseWrapper","data":{"__typename":"Track","saved":$value}}]}}"""

    @Test fun `yes and no`() {
        assertEquals(true, ask { saved("true") })
        assertEquals(false, ask { saved("false") })
        val url = asked!!.url
        assertEquals("areEntitiesInLibrary", url.queryParameter("operationName"))
        assertEquals("""{"uris":["spotify:track:x1"]}""", url.queryParameter("variables"))
        assertEquals(true, url.queryParameter("extensions")!!.contains(SpotifyAuthConfig.HASH_IN_LIBRARY))
    }

    @Test fun `no clear answer is no answer`() {
        assertNull(ask { saved("null") })
        assertNull(ask { """{"data":{"lookup":[]}}""" })
        assertNull(ask { """{"data":{"lookup":[{"__typename":"UnknownType"}]}}""" })
        assertNull(ask { """{"data":{"lookup":"odd"}}""" })
        assertNull(ask { """{"errors":[{"message":"no"}]}""" })
        // Half an answer: what it couldn't find out can read as "not liked"
        assertNull(ask { saved("false").dropLast(1) + ""","errors":[{"message":"no"}]}""" })
        assertNull(ask(code = 429) { "" })
        assertNull(ask { throw IOException("offline") })
    }
}
