package com.stash.core.data.link

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

/** A Deezer link read from Deezer's open catalog, whose answers all come with HTTP 200, refusals too. */
class DeezerLinkClientTest {

    private val server = MockWebServer()
    private val client = DeezerLinkClient(OkHttpClient())
    private val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
    private var answer: (path: String) -> String = { NO_DATA }

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked += request.path!!
                return MockResponse().setBody(answer(request.path!!))
            }
        }
        server.start()
        client.baseUrl = server.url("/")
        client.busyWaitMs = 1
    }

    @After fun tearDown() = server.shutdown()

    private fun song(n: Int) =
        """{"id":$n,"readable":true,"title":"Song $n","title_short":"Song $n","isrc":"QZ5C816%05d","duration":249,"artist":{"id":1,"name":"Artist $n"},"album":{"id":9,"title":"Album $n","cover_big":"https://cdn-images.dzcdn.net/images/cover/$n/500x500.jpg"},"type":"track"}""".format(n)

    private fun page(from: Int, count: Int, total: Int) =
        """{"data":[${(from until from + count).joinToString(",") { song(it) }}],"total":$total${if (from + count < total) ",\"next\":\"https://api.deezer.com/more\"" else ""}}"""

    private val head =
        """{"id":77,"title":"Road trip","public":true,"nb_tracks":230,"picture_xl":"https://cdn-images.dzcdn.net/images/playlist/a/1000x1000.jpg","creator":{"id":5,"name":"Sam"},"type":"playlist","tracks":{"data":[${song(0)}]}}"""

    private fun indexOf(path: String) = Regex("""index=(\d+)""").find(path)!!.groupValues[1].toInt()

    @Test fun `a long playlist comes whole, each song with its ISRC, length and cover`() = runBlocking<Unit> {
        answer = { path -> if (path == "/playlist/77") head else indexOf(path).let { page(it, minOf(100, 230 - it), 230) } }

        val list = (client.playlist("77") as DeezerLinkClient.Fetch.Ok).value

        assertThat(list.title).isEqualTo("Road trip")
        assertThat(list.byline).isEqualTo("Sam")
        assertThat(list.coverUrl).isEqualTo("https://cdn-images.dzcdn.net/images/playlist/a/1000x1000.jpg")
        assertThat(list.partial).isFalse()
        assertThat(list.songs.map { it.title }).isEqualTo((0 until 230).map { "Song $it" })
        val first = list.songs.first()
        assertThat(first.artist).isEqualTo("Artist 0")
        assertThat(first.album).isEqualTo("Album 0")
        assertThat(first.durationMs).isEqualTo(249_000)
        assertThat(first.isrc).isEqualTo("QZ5C81600000")
        assertThat(first.artwork).containsExactly("https://cdn-images.dzcdn.net/images/cover/0/500x500.jpg")
        assertThat(asked).containsExactly(
            "/playlist/77", "/playlist/77/tracks?limit=100&index=0", "/playlist/77/tracks?limit=100&index=100", "/playlist/77/tracks?limit=100&index=200",
        ).inOrder()
    }

    @Test fun `a server that hands out shorter pages than asked for loses no song`() = runBlocking<Unit> {
        answer = { path -> if (path == "/playlist/77") head else indexOf(path).let { page(it, minOf(25, 60 - it), 60) } }
        assertThat((client.playlist("77") as DeezerLinkClient.Fetch.Ok).value.songs).hasSize(60)
    }

    @Test fun `one that stops half way gives the songs it had, and says so`() = runBlocking<Unit> {
        answer = { path ->
            when {
                path == "/playlist/77" -> head
                indexOf(path) == 0 -> page(0, 100, 230)
                else -> QUOTA
            }
        }
        val list = (client.playlist("77") as DeezerLinkClient.Fetch.Ok).value
        assertThat(list.songs).hasSize(100)
        assertThat(list.partial).isTrue()
    }

    @Test fun `asked too often, it waits and asks again`() = runBlocking<Unit> {
        var refusals = 2
        answer = { path -> if (refusals-- > 0) QUOTA else if (path == "/playlist/77") head else page(0, 3, 3) }
        assertThat((client.playlist("77") as DeezerLinkClient.Fetch.Ok).value.songs).hasSize(3)
    }

    @Test fun `a private or missing playlist is not there, a busy Deezer is unavailable`() = runBlocking<Unit> {
        assertThat(client.playlist("77")).isEqualTo(DeezerLinkClient.Fetch.NotFound)
        answer = { """{"error":{"type":"OAuthException","message":"An active access token must be used","code":200}}""" }
        assertThat(client.playlist("77")).isEqualTo(DeezerLinkClient.Fetch.NotFound)
        answer = { QUOTA }
        assertThat(client.playlist("77")).isEqualTo(DeezerLinkClient.Fetch.Unavailable)
        answer = { "<html>try later</html>" }
        assertThat(client.playlist("77")).isEqualTo(DeezerLinkClient.Fetch.Unavailable)
    }

    @Test fun `an album's songs carry the album's name and cover, and a song names everyone on it`() = runBlocking<Unit> {
        answer = { path ->
            when {
                path == "/album/9" -> """{"id":9,"title":"Blonde","cover_xl":"https://cdn-images.dzcdn.net/images/cover/b/1000x1000.jpg","artist":{"name":"Frank Ocean"}}"""
                path.startsWith("/album/9/tracks") -> """{"data":[{"title":"Ivy","isrc":"QZ5C81600002","duration":249,"artist":{"name":"Frank Ocean"}}],"total":1}"""
                path == "/track/3" -> """{"title":"Song 3","duration":200,"isrc":"QZ5C81600003","artist":{"name":"A"},"contributors":[{"name":"A"},{"name":"B"},{"name":"A"}],"album":{"title":"Al"}}"""
                else -> NO_DATA
            }
        }
        val album = (client.album("9") as DeezerLinkClient.Fetch.Ok).value
        assertThat(album.byline).isEqualTo("Frank Ocean")
        assertThat(album.songs.single().album).isEqualTo("Blonde")
        assertThat(album.songs.single().artwork).containsExactly("https://cdn-images.dzcdn.net/images/cover/b/1000x1000.jpg")

        val song = (client.track("3") as DeezerLinkClient.Fetch.Ok).value.songs.single()
        assertThat(song.artist).isEqualTo("A, B")
        assertThat(song.durationMs).isEqualTo(200_000)
    }

    @Test fun `a short link is what the page it lands on names`() = runBlocking<Unit> {
        answer = { """<html><head><meta property="og:url" content="https://www.deezer.com/us/playlist/2255104706"/></head></html>""" }
        assertThat(client.resolveShortLink(server.url("/s/abc").toString())).isEqualTo(MusicLink.DeezerPlaylist("2255104706"))
        answer = { "<html>nothing here</html>" }
        assertThat(client.resolveShortLink(server.url("/s/abc").toString())).isNull()
    }

    private companion object {
        const val NO_DATA = """{"error":{"type":"DataException","message":"no data","code":800}}"""
        const val QUOTA = """{"error":{"type":"Exception","message":"Quota limit exceeded","code":4}}"""
    }
}
