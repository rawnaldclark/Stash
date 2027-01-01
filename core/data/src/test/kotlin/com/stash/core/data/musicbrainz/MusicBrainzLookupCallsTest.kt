package com.stash.core.data.musicbrainz

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

/** The back cover lookup's MusicBrainz calls: a busy server is retried, anything else fails soft. */
class MusicBrainzLookupCallsTest {

    private val server = MockWebServer()
    private lateinit var client: MusicBrainzClientImpl

    @Before fun setUp() {
        server.start()
        client = MusicBrainzClientImpl(OkHttpClient()).apply {
            base = server.url("/").toString()
            minIntervalMs = 0L
            busyRetryMs = 0L
            patientRetryMs = 0L
        }
    }

    @After fun tearDown() = server.shutdown()

    private val groups = """{"release-groups":[{"id":"rg","score":100,"title":"Abbey Road"}]}"""

    @Test fun `a 503 is retried and the answer comes through`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody(groups))

        val body = client.searchReleaseGroups("The Beatles", "Abbey Road")

        assertThat(body.toString()).contains("Abbey Road")
        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test fun `a server busy past the retries is a failure`() = runTest {
        repeat(20) { server.enqueue(MockResponse().setResponseCode(503)) }
        assertThat(client.searchReleaseGroups("The Beatles", "Abbey Road")).isNull()
        assertThat(server.requestCount).isEqualTo(20)
    }

    @Test fun `a back cover's lookup outlasts a busy spell that a mix's doesn't wait for`() = runTest {
        repeat(19) { server.enqueue(MockResponse().setResponseCode(503)) }
        server.enqueue(MockResponse().setBody(groups))
        assertThat(client.searchReleaseGroups("The Beatles", "Abbey Road")).isNotNull()
        assertThat(server.requestCount).isEqualTo(20)

        repeat(3) { server.enqueue(MockResponse().setResponseCode(503)) }
        assertThat(client.searchArtists("The Beatles")).isNull()
        assertThat(server.requestCount).isEqualTo(23)
    }

    @Test fun `a busy server is asked steadily, never twice in a second`() = runTest {
        client.busyRetryMs = 2_000L
        client.patientRetryMs = 1_200L
        // MusicBrainz answers in bursts while it is busy: a wait that grows steps over them.
        repeat(6) { server.enqueue(MockResponse().setResponseCode(503)) }
        server.enqueue(MockResponse().setBody("{}"))
        val began = testScheduler.currentTime
        assertThat(client.browseReleases("rg")).isNotNull()
        // Six waits of 1.2 to 1.8 s.
        assertThat(testScheduler.currentTime - began).isIn(com.google.common.collect.Range.closed(7_200L, 10_800L))

        // A mix, which someone waits on, waits 2 + 2 s, as it always did.
        repeat(3) { server.enqueue(MockResponse().setResponseCode(503)) }
        val mix = testScheduler.currentTime
        client.searchRecordings("tag:shoegaze")
        assertThat(testScheduler.currentTime - mix).isEqualTo(4_000L)
    }

    @Test fun `a song on an album is searched for whoever sings it, an album by its words`() = runTest {
        repeat(2) { server.enqueue(MockResponse().setBody("{}")) }
        client.searchRecordingsOnAlbum("This Is Halloween", "The Nightmare Before Christmas")
        client.searchReleaseGroupsByWords("Depeche Mode", "The Singles 86-98")

        fun query() = server.takeRequest().requestUrl!!.queryParameter("query")
        assertThat(query()).isEqualTo("recording:\"This Is Halloween\" AND release:\"The Nightmare Before Christmas\"")
        assertThat(query()).isEqualTo("releasegroup:(the singles 86 98) AND artist:\"Depeche Mode\"")
    }

    @Test fun `a title of marks alone has no words to search for`() = runTest {
        assertThat(client.searchReleaseGroupsByWords("Sigur Rós", "( )").toString()).isEqualTo("""{"release-groups":[]}""")
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test fun `a gateway with no server free is a busy server`() = runTest {
        server.enqueue(MockResponse().setResponseCode(502))
        server.enqueue(MockResponse().setResponseCode(504))
        server.enqueue(MockResponse().setBody(groups))
        assertThat(client.searchReleaseGroups("The Beatles", "Abbey Road")).isNotNull()
    }

    @Test fun `a call that times out is made once more, not again and again`() = runTest {
        client = MusicBrainzClientImpl(
            OkHttpClient.Builder().readTimeout(200, java.util.concurrent.TimeUnit.MILLISECONDS).build(),
        ).apply { base = server.url("/").toString(); minIntervalMs = 0L; busyRetryMs = 0L; patientRetryMs = 0L }
        val hangs = MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE)
        server.enqueue(hangs)
        server.enqueue(MockResponse().setBody(groups))
        assertThat(client.searchReleaseGroups("The Beatles", "Abbey Road")).isNotNull()

        server.enqueue(hangs)
        server.enqueue(hangs)
        assertThat(client.searchReleaseGroups("The Beatles", "Abbey Road")).isNull()
        assertThat(server.requestCount).isEqualTo(4)
    }

    @Test fun `with the search servers down, the ISRC's own page answers`() = runTest {
        repeat(20) { server.enqueue(MockResponse().setResponseCode(503)) }
        // The page names the recording, the recording its releases: asked for both at once, the page answers 400.
        server.enqueue(MockResponse().setBody("""{"isrc":"USGF19942501","recordings":[{"id":"r","title":"Smells Like Teen Spirit"}]}"""))
        server.enqueue(
            MockResponse().setBody(
                """{"id":"r","title":"Smells Like Teen Spirit","releases":[
                {"id":"x","title":"Nevermind","release-group":{"id":"rg","title":"Nevermind","primary-type":"Album","secondary-types":[]}}]}""",
            ),
        )

        val found = client.searchRecordingsByIsrc("USGF19942501")!!

        assertThat(com.stash.core.data.backcover.releaseGroupFromIsrcSearch(found, "Nevermind")).isEqualTo("rg")
        repeat(20) { assertThat(server.takeRequest().path).startsWith("/recording?query=") }
        assertThat(server.takeRequest().path).isEqualTo("/isrc/USGF19942501?fmt=json")
        assertThat(server.takeRequest().path).isEqualTo("/recording/r?inc=releases+release-groups&type=album&status=official&fmt=json")
    }

    @Test fun `an ISRC whose page isn't there is an answer, no recordings`() = runTest {
        repeat(20) { server.enqueue(MockResponse().setResponseCode(503)) }
        server.enqueue(MockResponse().setResponseCode(404))
        assertThat(client.searchRecordingsByIsrc("XX0000000000").toString()).isEqualTo("""{"recordings":[]}""")
    }

    @Test fun `any other error fails at once`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        assertThat(client.browseReleases("rg")).isNull()
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test fun `a body that isn't JSON is a failure`() = runTest {
        // The search's, then the ISRC's own page's.
        repeat(2) { server.enqueue(MockResponse().setBody("<html>maintenance</html>")) }
        assertThat(client.searchRecordingsByIsrc("USGF19942501")).isNull()
    }

    @Test fun `a release group's links are asked for with url-rels, and retried when busy`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody(java.io.File("src/test/resources/backcover/mb_rg_urlrels_rumours.json").readText()))

        val rels = client.releaseGroupUrlRels("f6a4b0a1-5a0d-3a61-bb8b-57b8f1a2c7e6")

        assertThat(rels.toString()).contains("discogs.com/master/38722")
        server.takeRequest()
        assertThat(server.takeRequest().path).isEqualTo("/release-group/f6a4b0a1-5a0d-3a61-bb8b-57b8f1a2c7e6?inc=url-rels&fmt=json")
    }

    @Test fun `the search asks for the album and the artist by phrase`() = runTest {
        server.enqueue(MockResponse().setBody(groups))
        client.searchReleaseGroups("The Beatles", "Sgt. Pepper's Lonely Hearts Club Band")
        val path = server.takeRequest().path!!
        assertThat(path).startsWith("/release-group?query=")
        assertThat(java.net.URLDecoder.decode(path, "UTF-8"))
            .contains("releasegroup:\"Sgt. Pepper's Lonely Hearts Club Band\" AND artist:\"The Beatles\"")
    }
}
