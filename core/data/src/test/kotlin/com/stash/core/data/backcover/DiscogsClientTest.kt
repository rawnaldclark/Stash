package com.stash.core.data.backcover

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File

class DiscogsClientTest {

    /** Stash's server, which signs, and Discogs. */
    private val signer = MockWebServer()
    private val server = MockWebServer()
    private lateinit var client: DiscogsClientImpl

    @Before fun setUp() {
        signer.start()
        signer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody("""{"url":"${server.url("/")}${request.path!!.removePrefix("/discogs/sign/")}","authorization":"OAuth signed"}""")
        }
        server.start()
        client = client(server.url("/").toString())
    }

    private fun client(discogs: String) =
        DiscogsClientImpl(OkHttpClient(), DiscogsServer(signer.url("/discogs").toString())).apply {
            minIntervalMs = 0L
            this.discogs = discogs
        }

    @After fun tearDown() {
        signer.shutdown()
        server.shutdown()
    }

    /** What Stash's server answers from here on. */
    private fun signerSays(response: MockResponse) {
        signer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = response
        }
    }

    private fun fixture(name: String) = File("src/test/resources/backcover/$name").readText()

    @Test fun `a release is parsed`() = runTest {
        server.enqueue(MockResponse().setBody(fixture("discogs_release_tpab_vinyl.json")))
        val release = client.release(7557957)!!
        assertThat(release.id).isEqualTo(7557957)
        assertThat(release.images).hasSize(10)
        assertThat(release.images[0].url).startsWith("https://i.discogs.com/")
        assertThat(release.images[0].thumb).contains("/h:150/w:150/")
        assertThat(release.formats).containsExactly("Vinyl")
        assertThat(release.formatText).isEqualTo("Gatefold")
        assertThat(release.page).startsWith("https://www.discogs.com/release/7557957")
        val req = server.takeRequest()
        assertThat(req.path).isEqualTo("/releases/7557957")
        assertThat(req.getHeader("User-Agent")).contains("Stash")
    }

    @Test fun `a master's versions are asked for by format and parsed`() = runTest {
        server.enqueue(MockResponse().setBody(fixture("discogs_versions_wwafawdwg.json")))
        val versions = client.versions(1524311, "Vinyl")!!
        assertThat(versions).hasSize(74)
        assertThat(versions.first { it.id == 13414611L }.inCollection).isEqualTo(34131)
        assertThat(signer.takeRequest().path).isEqualTo("/discogs/sign/masters/1524311/versions?format=Vinyl")
        assertThat(server.takeRequest().path).isEqualTo("/masters/1524311/versions?format=Vinyl")
    }

    @Test fun `an album is searched for by its artist and title`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"results":[{"id":5,"type":"artist","title":"Redshape"},
                {"id":11,"type":"master","master_id":11,"title":"Redshape - Square"},
                {"id":12,"type":"release","master_id":0,"title":"Redshape - Square (Remixes)"},
                {"id":13,"type":"release","master_id":11,"title":"Redshape - Square"}]}""",
            ),
        )
        assertThat(client.search("Earth, Wind & Fire", "I Am")).containsExactly(
            DiscogsHit(11, isMaster = true, masterId = 11, title = "Redshape - Square"),
            DiscogsHit(12, isMaster = false, masterId = null, title = "Redshape - Square (Remixes)"),
            DiscogsHit(13, isMaster = false, masterId = 11, title = "Redshape - Square"),
        ).inOrder()
        val asked = signer.takeRequest().requestUrl!!
        assertThat(asked.encodedPath).isEqualTo("/discogs/sign/search")
        assertThat(asked.queryParameter("artist")).isEqualTo("Earth, Wind & Fire")
        assertThat(asked.queryParameter("title")).isEqualTo("I Am")
    }

    @Test fun `a server that signs no searches finds nothing, which is no failure`() = runTest {
        signerSays(MockResponse().setResponseCode(404).setBody("""{"error":"not_found"}"""))
        assertThat(client.search("Redshape", "Square")).isEmpty()
        // A release it won't sign is one: nothing was learned about it.
        assertThat(client.release(1)).isNull()
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test fun `a search Discogs is too busy for is a failure`() = runTest {
        server.enqueue(MockResponse().setResponseCode(429))
        assertThat(client.search("Redshape", "Square")).isNull()
    }

    @Test fun `Discogs is asked at the address that was signed, with its signature`() = runTest {
        // As the server does it: it adds the page's size.
        signerSays(MockResponse().setBody("""{"url":"${server.url("/")}masters/1/versions?format=CD&per_page=100","authorization":"OAuth oauth_signature=\"abc%3D\""}"""))
        server.enqueue(MockResponse().setBody("""{"versions":[]}"""))
        assertThat(client.versions(1, "CD")).isEmpty()
        assertThat(signer.takeRequest().getHeader("Authorization")).isNull()
        val req = server.takeRequest()
        assertThat(req.path).isEqualTo("/masters/1/versions?format=CD&per_page=100")
        assertThat(req.getHeader("Authorization")).isEqualTo("OAuth oauth_signature=\"abc%3D\"")
    }

    @Test fun `only Discogs is asked, whatever address comes back`() = runTest {
        assertThat(client("https://api.discogs.com/").release(1)).isNull()
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test fun `a redirect isn't followed with a signature for another address`() = runTest {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/releases/2")))
        assertThat(client.release(1)).isNull()
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test fun `an image without a URL is skipped`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"id":1,"uri":"https://www.discogs.com/release/1","images":[
                {"type":"primary","uri":"https://i.discogs.com/f.jpeg","width":600,"height":600},
                {"type":"secondary","uri":"","width":600,"height":600}]}""",
            ),
        )
        assertThat(client.release(1)!!.images.map { it.url }).containsExactly("https://i.discogs.com/f.jpeg")
    }

    @Test fun `a 404 is no release, and no versions`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))
        assertThat(client.release(1)).isNull()
        assertThat(client.versions(1, "CD")).isEmpty()
    }

    @Test fun `over the rate limit is a soft failure, asked once`() = runTest {
        server.enqueue(MockResponse().setResponseCode(429))
        assertThat(client.versions(1, "Vinyl")).isNull()
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test fun `turned away for want of a key is told apart from a failure`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"message":"You must authenticate to access this resource."}"""))
        server.enqueue(MockResponse().setResponseCode(403))
        assertThat(runCatching { client.versions(1, "Vinyl") }.exceptionOrNull()).isInstanceOf(DiscogsRefused::class.java)
        assertThat(runCatching { client.release(1) }.exceptionOrNull()).isInstanceOf(DiscogsRefused::class.java)
        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test fun `a server without its key is Discogs turned off, and a busy one a soft failure`() = runTest {
        signerSays(MockResponse().setResponseCode(401).setBody("""{"error":"not_configured"}"""))
        assertThat(runCatching { client.release(1) }.exceptionOrNull()).isInstanceOf(DiscogsRefused::class.java)
        signerSays(MockResponse().setResponseCode(429).setBody("""{"error":"slow_down"}"""))
        assertThat(client.release(1)).isNull()
        // A 404 is the server's word on the route, not Discogs' on the release.
        signerSays(MockResponse().setResponseCode(404).setBody("""{"error":"not_found"}"""))
        assertThat(client.versions(1, "Vinyl")).isNull()
        signerSays(MockResponse().setBody("""{"url":"${server.url("/")}releases/1"}"""))
        assertThat(client.release(1)).isNull()
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test fun `a build without a server never calls`() = runTest {
        val none = DiscogsClientImpl(OkHttpClient(), DiscogsServer("")).apply { minIntervalMs = 0L }
        assertThat(runCatching { none.release(1) }.exceptionOrNull()).isInstanceOf(DiscogsRefused::class.java)
    }

    @Test fun `a busy server or a body that isn't JSON is a failure`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody("<html>maintenance</html>"))
        assertThat(client.versions(1, "Vinyl")).isNull()
        assertThat(client.release(1)).isNull()
    }
}
