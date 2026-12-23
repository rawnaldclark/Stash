package com.stash.core.data.listenbrainz

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [ListenBrainzPlaylistClient] against a MockWebServer (issue #1113): the weekly list is learned from the token's user name,
 * the public "created for" list is read without the token, and a playlist that can't be read says why.
 *
 * Robolectric only because the client logs through `android.util.Log`; `runBlocking` for real sockets, as
 * [ListenBrainzApiClientTest] does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ListenBrainzPlaylistClientTest {

    private lateinit var server: MockWebServer
    private val preference: ListenBrainzPreference = mockk()
    private lateinit var client: ListenBrainzPlaylistClient

    private val jams = "11111111-1111-4111-8111-111111111111"
    private val exploration = "33333333-3333-4333-8333-333333333333"

    @Before fun setUp() {
        server = MockWebServer().also { it.start() }
        client = ListenBrainzPlaylistClient(OkHttpClient(), preference).apply {
            baseUrl = server.url("/").toString().removeSuffix("/")
        }
        coEvery { preference.tokenNow() } returns "tok-123"
    }

    @After fun tearDown() { server.shutdown() }

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun summary(mbid: String, title: String, patch: String) = """
        { "playlist": { "title": "$title", "identifier": "https://listenbrainz.org/playlist/$mbid", "date": "2026-12-14T04:00:00+00:00",
          "extension": { "${ListenBrainzPlaylists.PLAYLIST_EXTENSION}": {
            "additional_metadata": { "algorithm_metadata": { "source_patch": "$patch" } } } } } }
    """

    @Test fun `weekly reads the user name from the token, then that user's public created for list`() = runBlocking {
        server.enqueue(json("""{"code":200,"message":"Token valid.","valid":true,"user_name":"rob"}"""))
        server.enqueue(
            json(
                """{ "playlists": [
                    ${summary(jams, "Weekly Jams for rob", "weekly-jams")},
                    ${summary(exploration, "Weekly Exploration for rob", "weekly-exploration")}
                ] }""",
            ),
        )

        val weekly = client.weekly()

        assertThat(weekly).isInstanceOf(ListenBrainzPlaylistClient.Weekly.Ok::class.java)
        weekly as ListenBrainzPlaylistClient.Weekly.Ok
        assertThat(weekly.user).isEqualTo("rob")
        assertThat(weekly.playlists.map { it.kind }).containsExactly(
            ListenBrainzPlaylistKind.WEEKLY_JAMS,
            ListenBrainzPlaylistKind.WEEKLY_EXPLORATION,
        ).inOrder()

        val validate = server.takeRequest()
        assertThat(validate.path).isEqualTo("/1/validate-token")
        assertThat(validate.getHeader("Authorization")).isEqualTo("Token tok-123")
        val list = server.takeRequest()
        assertThat(list.path).isEqualTo("/1/user/rob/playlists/createdfor?count=25")
        // Created-for playlists are public: the token stays home.
        assertThat(list.getHeader("Authorization")).isNull()
    }

    @Test fun `a user name with odd characters is one path segment`() = runBlocking {
        server.enqueue(json("""{"valid":true,"user_name":"a b/c"}"""))
        server.enqueue(json("""{ "playlists": [] }"""))

        client.weekly()

        server.takeRequest()
        assertThat(server.takeRequest().path).isEqualTo("/1/user/a%20b%2Fc/playlists/createdfor?count=25")
    }

    @Test fun `weekly with no token stored asks nothing`() = runBlocking {
        coEvery { preference.tokenNow() } returns null

        assertThat(client.weekly()).isEqualTo(ListenBrainzPlaylistClient.Weekly.NotConnected)
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test fun `a token ListenBrainz no longer takes, or a busy server, shows no list`() = runBlocking {
        // validate-token answers 200 for a bad token: `valid` is the answer.
        server.enqueue(json("""{"code":200,"message":"Token invalid.","valid":false}"""))
        assertThat(client.weekly()).isEqualTo(ListenBrainzPlaylistClient.Weekly.Unavailable)

        server.enqueue(json("""{"valid":true,"user_name":"rob"}"""))
        server.enqueue(json("""{"error":"slow down"}""", code = 429))
        assertThat(client.weekly()).isEqualTo(ListenBrainzPlaylistClient.Weekly.Unavailable)
    }

    @Test fun `a listener ListenBrainz has made nothing for yet has an empty list`() = runBlocking {
        server.enqueue(json("""{"valid":true,"user_name":"rob"}"""))
        server.enqueue(json("""{"code":404,"error":"Cannot find user: rob"}""", code = 404))

        assertThat(client.weekly()).isEqualTo(ListenBrainzPlaylistClient.Weekly.Ok("rob", emptyList()))
    }

    @Test fun `a playlist is read with the token, so a private one of theirs opens`() = runBlocking {
        server.enqueue(
            json(
                """{ "playlist": { "title": "Weekly Jams for rob", "identifier": "https://listenbrainz.org/playlist/$jams",
                     "track": [ { "title": "Teardrop", "creator": "Massive Attack" } ] } }""",
            ),
        )

        val fetched = client.playlist(jams.uppercase())

        assertThat(fetched).isInstanceOf(ListenBrainzPlaylistClient.Fetch.Ok::class.java)
        val playlist = (fetched as ListenBrainzPlaylistClient.Fetch.Ok).value
        assertThat(playlist.songs.single().title).isEqualTo("Teardrop")
        val request = server.takeRequest()
        assertThat(request.path).isEqualTo("/1/playlist/$jams")
        assertThat(request.getHeader("Authorization")).isEqualTo("Token tok-123")
    }

    @Test fun `a missing or private playlist is not found, a failing server is unavailable`() = runBlocking {
        server.enqueue(json("""{"code":404,"error":"Cannot find playlist"}""", code = 404))
        assertThat(client.playlist(jams)).isEqualTo(ListenBrainzPlaylistClient.Fetch.NotFound)

        server.enqueue(json("""{"code":401,"error":"Invalid authorization"}""", code = 401))
        assertThat(client.playlist(jams)).isEqualTo(ListenBrainzPlaylistClient.Fetch.NotFound)

        server.enqueue(json("oops", code = 503))
        assertThat(client.playlist(jams)).isEqualTo(ListenBrainzPlaylistClient.Fetch.Unavailable)

        server.enqueue(json("""{ "title": "not a playlist" }"""))
        assertThat(client.playlist(jams)).isEqualTo(ListenBrainzPlaylistClient.Fetch.NotFound)
    }

    @Test fun `a web page in place of the answer says nothing about the playlists`() = runBlocking {
        // ListenBrainz's browser check, which comes with HTTP 200.
        fun page() = MockResponse().setHeader("Content-Type", "text/html; charset=utf-8")
            .setBody("<!doctype html><html><head><title>Verifying your browser</title></head><body><p>Please wait.</p></body></html>")

        // The weekly list: not "none yet".
        server.enqueue(json("""{"valid":true,"user_name":"rob"}"""))
        server.enqueue(page())
        assertThat(client.weekly()).isEqualTo(ListenBrainzPlaylistClient.Weekly.Unavailable)

        // A pasted playlist link: not "it may be private".
        server.enqueue(page())
        assertThat(client.playlist(jams)).isEqualTo(ListenBrainzPlaylistClient.Fetch.Unavailable)

        // The token check, and an answer of one word, which parses as JSON.
        server.enqueue(page())
        assertThat(client.userName("tok-123")).isEqualTo(ListenBrainzPlaylistClient.Fetch.Unavailable)
        server.enqueue(json("wait"))
        assertThat(client.playlist(jams)).isEqualTo(ListenBrainzPlaylistClient.Fetch.Unavailable)
    }
}
