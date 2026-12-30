package com.stash.data.download.files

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

/** "Find other covers": both catalogues asked by the song's words, one cover an album, this artist's first. */
class CoverFinderTest {
    private val server = MockWebServer()
    private val asked = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private var apple: MockResponse = MockResponse().setResponseCode(500)
    private var deezer: MockResponse = MockResponse().setResponseCode(500)
    private lateinit var finder: CoverFinder

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                asked += url.queryParameter("term") ?: url.queryParameter("q").orEmpty()
                return if (url.encodedPath.startsWith("/apple")) apple else deezer
            }
        }
        server.start()
        finder = CoverFinder(OkHttpClient()).apply {
            itunes = server.url("/apple").toString()
            this.deezer = server.url("/deezer").toString()
        }
    }

    @After fun tearDown() = server.shutdown()

    private fun appleSays(vararg hits: Triple<String, String, String>) {
        apple = MockResponse().setBody(
            hits.joinToString(",", """{"resultCount":${hits.size},"results":[""", "]}") { (artist, album, art) ->
                """{"kind":"song","artistName":"$artist","collectionName":"$album","artworkUrl100":"https://is1-ssl.mzstatic.com/$art/100x100bb.jpg"}"""
            },
        )
    }

    @Test fun `one cover an album from both, this artist's before the others'`() = runBlocking<Unit> {
        appleSays(Triple("Covers Band", "Tribute", "t"), Triple("Mira Okafor", "Night Market", "n"), Triple("Mira Okafor", "Night Market", "n"))
        deezer = MockResponse().setBody(
            """{"data":[{"title":"x","artist":{"name":"Mira Okafor"},"album":{"title":"Night market","cover_xl":"https://cdn/x.jpg"}},
            {"artist":{"name":"Mira Okafor"},"album":{"title":"Live in Lagos","cover_big":"https://cdn/live.jpg","cover_xl":null}},{"artist":null,"album":null}],"total":3}""",
        )
        val covers = finder.find("Paper Lanterns (Official Video) [HD]", "Mira Okafor, Someone Else")

        assertThat(covers).containsExactly(
            CoverChoice("https://is1-ssl.mzstatic.com/n/600x600bb.jpg", "Night Market"),
            CoverChoice("https://cdn/live.jpg", "Live in Lagos"),
            CoverChoice("https://is1-ssl.mzstatic.com/t/600x600bb.jpg", "Tribute"),
        ).inOrder()
        assertThat(asked).containsExactly("Mira Okafor Paper Lanterns", "Mira Okafor Paper Lanterns")
    }

    @Test fun `one catalogue down is no matter, both down is not the same as none`() = runBlocking<Unit> {
        assertThat(finder.find("Paper Lanterns", "Mira")).isNull()
        appleSays(Triple("Mira", "Night Market", "n"))
        assertThat(finder.find("Paper Lanterns", "Mira")).hasSize(1)
        appleSays()
        assertThat(finder.find("Paper Lanterns", "Mira")).isEmpty()
        apple = MockResponse().setBody("<html>not the catalogue</html>")
        assertThat(finder.find("Paper Lanterns", "Mira")).isNull()
    }

    @Test fun `a title that is all brackets is still asked for`() = runBlocking<Unit> {
        appleSays()
        finder.find("(Intro)", "Mira")
        assertThat(asked).contains("Mira (Intro)")
    }
}
