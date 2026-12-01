package com.stash.data.download.files

import com.google.common.truth.Truth.assertThat
import com.stash.core.common.AppVersionProvider
import com.stash.core.model.Track
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

class ExtraTagsTest {
    private lateinit var server: MockWebServer
    private lateinit var catalogue: CatalogueTags
    private var now = 0L
    private var switchOn = true

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        catalogue = CatalogueTags(OkHttpClient()) { switchOn }.apply {
            baseUrl = server.url("/").toString()
            paceMs = 0
            clock = { now }
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun hit(
        title: String = "Nude",
        artist: String = "Radiohead",
        album: String = "In Rainbows",
        albumArtist: String = "",
        date: String = "2007-10-10T07:00:00Z",
        track: Int = 3,
        disc: Int = 1,
        genre: String = "Alternative",
        ms: Long = 255_400,
    ) = CatalogueHit(title, artist, album, albumArtist, date, track, disc, genre, ms)

    private fun track(title: String = "Nude", artist: String = "Radiohead", album: String = "", ms: Long = 255_000) =
        Track(id = 1, title = title, artist = artist, album = album, durationMs = ms)

    @Test
    fun `picks the same recording on the record it first came out on`() {
        val hits = listOf(
            hit(album = "The Best Of", date = "2008-06-02T07:00:00Z", track = 9, disc = 2, ms = 255_000),
            hit(),
            hit(title = "Nude (Live)", album = "Live Somewhere", date = "2001-01-01T07:00:00Z"),
            hit(artist = "Someone Else", album = "Covers", date = "1999-01-01T07:00:00Z", genre = "Pop"),
            hit(album = "Hits of the 2000s", albumArtist = "Various Artists", date = "2005-01-01T07:00:00Z", genre = "Rock"),
            hit(album = "Radio Edits - Single", date = "2006-01-01T07:00:00Z", ms = 199_000),
        )

        assertThat(CatalogueMatch.pick(track(), hits))
            .isEqualTo(ExtraTags(album = "In Rainbows", year = 2007, trackNumber = 3, discNumber = 1, genre = "Alternative"))
        // Another song, or the same title at another length, is not guessed at.
        assertThat(CatalogueMatch.pick(track(title = "Reckoner"), hits)).isNull()
        assertThat(CatalogueMatch.pick(track(ms = 400_000), hits)).isNull()
    }

    @Test
    fun `a release label is not another version and a credit of several matches one`() {
        val hits = listOf(hit(title = "Dreams", artist = "Fleetwood Mac", album = "Rumours", date = "1977-02-04T08:00:00Z", track = 2, genre = "Rock", ms = 257_000))
        assertThat(CatalogueMatch.pick(track(title = "Dreams - 2004 Remaster", artist = "Fleetwood Mac", ms = 257_800), hits)?.album).isEqualTo("Rumours")
        assertThat(CatalogueMatch.pick(track(title = "Dreams (Live)", artist = "Fleetwood Mac", ms = 257_800), hits)).isNull()

        val single = listOf(hit(title = "Song (feat. B)", artist = "A & B", album = "Song (feat. B) - Single", date = "2020-05-01T07:00:00Z", track = 1, genre = "Hip-Hop/Rap", ms = 200_000))
        val found = CatalogueMatch.pick(track(title = "Song", artist = "A, B", ms = 201_000), single)
        assertThat(found?.album).isEqualTo("Song (feat. B)")
        assertThat(CatalogueMatch.query(track(title = "Song (feat. B) - 2011 Remaster", artist = "A, B"))).isEqualTo("a song")
    }

    @Test
    fun `only blanks are filled and a track number only for the same album`() {
        val found = ExtraTags(album = "In Rainbows", year = 2007, trackNumber = 3, discNumber = 1, genre = "Alternative")

        // A bare file takes it all (disc one is not worth writing).
        assertThat(found.onlyBlanks(ExistingTags(), track()))
            .isEqualTo(ExtraTags(album = "In Rainbows", year = 2007, trackNumber = 3, genre = "Alternative"))
        // A track Stash knows on another album keeps it: only the genre is taken.
        assertThat(found.onlyBlanks(ExistingTags(), track(album = "The Best Of")))
            .isEqualTo(ExtraTags(genre = "Alternative"))
        // The same album by name takes the numbers, not the album again.
        assertThat(found.onlyBlanks(ExistingTags(album = "in rainbows", hasGenre = true), track()))
            .isEqualTo(ExtraTags(year = 2007, trackNumber = 3))
        // A file a source tagged in full is left as it is, and is not even looked up.
        val full = ExistingTags(album = "In Rainbows", hasGenre = true, hasYear = true, hasTrackNumber = true)
        assertThat(found.onlyBlanks(full, track()).isEmpty).isTrue()
        assertThat(full.isComplete(track())).isTrue()
        assertThat(ExistingTags(hasGenre = true, hasYear = true, hasTrackNumber = true).isComplete(track())).isFalse()
    }

    @Test
    fun `the extra tags are written under ffmpeg's names and the track's own album wins`() {
        val version = object : AppVersionProvider {
            override val versionName = "0.9.126"
            override val versionCode = 162
        }
        fun args(track: Track, extra: ExtraTags?) = MetadataEmbedder
            .buildFfmpegArgs(File("/tmp/in.flac"), File("/tmp/out.flac"), track, null, version, extraTags = extra)
            .let { all -> all.indices.filter { all[it] == "-metadata" }.map { all[it + 1] } }

        val bare = args(track(), ExtraTags(album = "In Rainbows", year = 2007, trackNumber = 3, discNumber = 2, genre = "Alternative"))
        assertThat(bare).containsAtLeast("album=In Rainbows", "genre=Alternative", "date=2007", "track=3", "disc=2")

        val known = args(track(album = "The Best Of"), ExtraTags(album = "In Rainbows", genre = "Alternative"))
        assertThat(known).contains("album=The Best Of")
        assertThat(known).doesNotContain("album=In Rainbows")

        val none = args(track(), null)
        assertThat(none.none { it.startsWith("genre=") || it.startsWith("date=") || it.startsWith("track=") }).isTrue()
    }

    @Test
    fun `the catalogue is asked for the first artist and the title and its answer is read`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"resultCount":2,"results":[
                {"wrapperType":"track","kind":"song","trackName":"Nude","artistName":"Radiohead","collectionName":"In Rainbows","releaseDate":"2007-10-10T07:00:00Z","trackNumber":3,"discNumber":1,"primaryGenreName":"Alternative","trackTimeMillis":255400,"somethingNew":true},
                {"wrapperType":"track","kind":"music-video","trackName":"Nude","artistName":"Radiohead","collectionName":"Videos","releaseDate":"2001-01-01T07:00:00Z","trackNumber":1,"discNumber":1,"primaryGenreName":"Alternative","trackTimeMillis":255400}
                ]}""",
            ),
        )

        val found = catalogue.lookUp(track(artist = "Radiohead, Someone"))

        assertThat(found).isEqualTo(ExtraTags(album = "In Rainbows", year = 2007, trackNumber = 3, discNumber = 1, genre = "Alternative"))
        val asked = server.takeRequest().requestUrl!!
        assertThat(asked.encodedPath).isEqualTo("/search")
        assertThat(asked.queryParameter("term")).isEqualTo("radiohead nude")
        assertThat(asked.queryParameter("entity")).isEqualTo("song")
    }

    @Test
    fun `a failure is no answer, and a turned-away request leaves the catalogue alone for a while`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500))
        assertThat(catalogue.lookUp(track())).isNull()
        server.enqueue(MockResponse().setBody("not json"))
        assertThat(catalogue.lookUp(track())).isNull()

        server.enqueue(MockResponse().setResponseCode(403))
        assertThat(catalogue.lookUp(track())).isNull()
        val asked = server.requestCount
        // While it cools off, nothing is asked at all.
        assertThat(catalogue.lookUp(track())).isNull()
        assertThat(server.requestCount).isEqualTo(asked)
        // After the wait it is asked again.
        now += 120_001
        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        assertThat(catalogue.lookUp(track())).isNull()
        assertThat(server.requestCount).isEqualTo(asked + 1)
    }

    private val oneHit = """{"results":[{"kind":"song","trackName":"Nude","artistName":"Radiohead","collectionName":"In Rainbows","releaseDate":"2007-10-10T07:00:00Z","trackNumber":3,"discNumber":1,"primaryGenreName":"Alternative","trackTimeMillis":255400}]}"""

    @Test
    fun `with the switch off nothing is sent to the catalogue`() = runBlocking {
        switchOn = false
        server.enqueue(MockResponse().setBody(oneHit))

        assertThat(catalogue.lookUp(track())).isNull()
        assertThat(catalogue.lookUpPatiently(track())).isNull()
        assertThat(server.requestCount).isEqualTo(0)

        switchOn = true
        assertThat(catalogue.lookUp(track())?.album).isEqualTo("In Rainbows")
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `a download never waits for a deep queue, it is tagged without the lookup`() = runBlocking {
        catalogue.paceMs = 3_200
        server.enqueue(MockResponse().setBody(oneHit))
        // The first song takes the free slot at once.
        assertThat(catalogue.lookUp(track())?.album).isEqualTo("In Rainbows")

        // The next slot is 3.2 s away, past the second a download may wait: no lookup, no request, no wait.
        val started = System.nanoTime()
        assertThat(catalogue.lookUp(track(title = "Reckoner"))).isNull()
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(500)
        assertThat(server.requestCount).isEqualTo(1)

        // A skipped song booked nothing: once the pace has passed, the next one is asked.
        now += 3_200
        server.enqueue(MockResponse().setBody(oneHit))
        assertThat(catalogue.lookUp(track())?.album).isEqualTo("In Rainbows")
        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test
    fun `a patient lookup waits its turn behind the pace`() = runBlocking {
        catalogue.paceMs = 300
        server.enqueue(MockResponse().setBody(oneHit))
        server.enqueue(MockResponse().setBody(oneHit))
        assertThat(catalogue.lookUp(track())?.album).isEqualTo("In Rainbows")

        // 300 ms is within a download's second too, but the clock is frozen, so the wait is the whole 300 ms.
        val started = System.nanoTime()
        assertThat(catalogue.lookUpPatiently(track())?.album).isEqualTo("In Rainbows")
        assertThat((System.nanoTime() - started) / 1_000_000).isAtLeast(250)
        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test
    fun `a lookup that waited through a refusal does not send its request`() = runBlocking {
        catalogue.paceMs = 800
        catalogue.coolOffMs = 120_000
        server.enqueue(MockResponse().setResponseCode(429).setHeadersDelay(200, java.util.concurrent.TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody(oneHit))
        // Booked together: the first goes at once, the second waits 800 ms for its slot.
        val first = async(Dispatchers.IO) { catalogue.lookUp(track()) }
        delay(50)
        val second = async(Dispatchers.IO) { catalogue.lookUp(track()) }
        // The first is refused while the second waits; the second finds the catalogue resting when it wakes.
        assertThat(first.await()).isNull()
        assertThat(second.await()).isNull()
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `a song skipped for a deep queue or a rest is Busy, one with nothing is not`() = runBlocking {
        catalogue.paceMs = 3_200
        server.enqueue(MockResponse().setBody(oneHit))
        assertThat(catalogue.ask(track(), patient = false)).isInstanceOf(CatalogueAnswer.Found::class.java)

        // The next slot is past a download's second: Busy, so it is owed a lookup. A patient ask is not Busy.
        assertThat(catalogue.ask(track(), patient = false)).isEqualTo(CatalogueAnswer.Busy)

        // Resting after a refusal is Busy too.
        now += 3_200
        server.enqueue(MockResponse().setResponseCode(429))
        assertThat(catalogue.ask(track(), patient = false)).isEqualTo(CatalogueAnswer.Busy)
        assertThat(catalogue.ask(track(), patient = false)).isEqualTo(CatalogueAnswer.Busy)

        // Switch off, or nothing to ask with, is nothing owed.
        now += 130_000
        switchOn = false
        assertThat(catalogue.ask(track(), patient = false)).isEqualTo(CatalogueAnswer.NoMatch)
        switchOn = true
        assertThat(catalogue.ask(track(title = "", artist = ""), patient = false)).isEqualTo(CatalogueAnswer.NoMatch)
    }

    private fun raw(
        genre: String? = null, year: String? = null, date: String? = null, ext: String = "opus", album: String? = null,
        track: String? = null, ms: Long? = null,
    ) = ExistingTags.fromRaw(album, genre, year, date, track, ext, ms)

    @Test
    fun `yt-dlp's placeholder genre and upload date count as blank, so the catalogue's replace them`() {
        val youtube = raw(genre = "Music", date = "20160406", album = "Paramore")
        assertThat(youtube.hasGenre).isFalse()
        assertThat(youtube.hasYear).isFalse()
        // Its year is derived from that date by the tag reader: still the upload date.
        assertThat(raw(genre = "music", year = "2016", date = "20160406").hasYear).isFalse()
        assertThat(raw(genre = "MUSIC", date = "20160406T000000.000Z").hasYear).isFalse()
        assertThat(raw(genre = "Entertainment").hasGenre).isFalse()

        val found = ExtraTags(album = "Paramore", year = 2013, trackNumber = 3, genre = "Rock")
        assertThat(found.onlyBlanks(youtube, track(album = "Paramore")))
            .isEqualTo(ExtraTags(year = 2013, trackNumber = 3, genre = "Rock"))
        assertThat(youtube.isComplete(track(album = "Paramore"))).isFalse()
    }

    @Test
    fun `a real genre and a real year stay`() {
        for (date in listOf("1997", "1997-05-21", "1997-05-21T00:00:00Z")) {
            assertThat(raw(genre = "Alternative", date = date).hasYear).isTrue()
            assertThat(raw(genre = "Alternative", date = date).hasGenre).isTrue()
        }
        assertThat(raw(genre = "Comedy", year = "1997").hasGenre).isTrue()
        assertThat(raw(year = "1997").hasYear).isTrue()
        // A lossless source tags its own files: 19970521 is a release date there, never an upload date.
        assertThat(raw(ext = "flac", date = "19970521").hasYear).isTrue()
        // An implausible run of digits is no upload date.
        assertThat(ExistingTags.isUploadDate("19970521")).isFalse()
        assertThat(ExistingTags.isUploadDate("20161340")).isFalse()
        assertThat(ExistingTags.isUploadDate("20160406")).isTrue()

        val found = ExtraTags(album = "In Rainbows", year = 2007, trackNumber = 3, genre = "Pop")
        val real = raw(genre = "Alternative", date = "1997-05-21", album = "In Rainbows", track = "3")
        assertThat(found.onlyBlanks(real, track(album = "In Rainbows")).isEmpty).isTrue()
    }

    @Test
    fun `an MP4 file's date is not read as a year, and its length is kept`() {
        assertThat(raw(ext = "m4a", date = "20160406").hasYear).isFalse()
        assertThat(raw(ext = "m4a", year = "2013", date = "20160406").hasYear).isTrue()
        assertThat(raw(ext = "m4a", year = "20160406").hasYear).isFalse()
        assertThat(raw(ext = "m4a", ms = 309_000).durationMs).isEqualTo(309_000)
        assertThat(raw(ms = -5).durationMs).isEqualTo(0)
    }

    @Test
    fun `an edition of the same album is the same album, another record is not`() {
        assertThat(CatalogueMatch.albumKey("Paramore (Deluxe Edition)")).isEqualTo(CatalogueMatch.albumKey("Paramore"))
        assertThat(CatalogueMatch.albumKey("Riot! [2011 Remaster]")).isEqualTo(CatalogueMatch.albumKey("riot"))
        assertThat(CatalogueMatch.albumKey("Hits - Expanded Edition")).isEqualTo(CatalogueMatch.albumKey("Hits"))
        assertThat(CatalogueMatch.albumKey("Paramore - Single")).isEqualTo(CatalogueMatch.albumKey("Paramore"))
        assertThat(CatalogueMatch.albumKey("Paramore (Live at Wembley)")).isNotEqualTo(CatalogueMatch.albumKey("Paramore"))

        val found = ExtraTags(album = "Paramore (Deluxe Edition)", year = 2013, trackNumber = 7, genre = "Rock")
        val file = ExistingTags(album = "Paramore", hasGenre = true, hasYear = false, hasTrackNumber = false)
        assertThat(found.onlyBlanks(file, track(album = "Paramore")))
            .isEqualTo(ExtraTags(year = 2013, trackNumber = 7))
    }

    @Test
    fun `a failed request, a 5xx, a rest and a garbled answer are Busy, a real answer settles`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500))
        assertThat(catalogue.ask(track(), patient = false)).isEqualTo(CatalogueAnswer.Busy)
        server.enqueue(MockResponse().setResponseCode(503))
        assertThat(catalogue.ask(track(), patient = false)).isEqualTo(CatalogueAnswer.Busy)
        server.enqueue(MockResponse().setBody("<html>sign in to the wifi</html>"))
        assertThat(catalogue.ask(track(), patient = false)).isEqualTo(CatalogueAnswer.Busy)

        // Turned away: this song is owed one too, not only the ones after it.
        server.enqueue(MockResponse().setResponseCode(429))
        assertThat(catalogue.ask(track(), patient = false)).isEqualTo(CatalogueAnswer.Busy)
        now += 130_000

        server.enqueue(MockResponse().setBody("""{"results":[]}"""))
        assertThat(catalogue.ask(track(), patient = false)).isEqualTo(CatalogueAnswer.NoMatch)
        server.enqueue(MockResponse().setBody(oneHit))
        assertThat(catalogue.ask(track(), patient = false)).isInstanceOf(CatalogueAnswer.Found::class.java)
    }

    @Test
    fun `a download never holds the catalogue longer than its budget, on a slow answer or a failed connect`() = runBlocking {
        catalogue.inlineBudgetMs = 400
        server.enqueue(MockResponse().setBody(oneHit).setHeadersDelay(5, java.util.concurrent.TimeUnit.SECONDS))
        var started = System.nanoTime()
        assertThat(catalogue.ask(track(), patient = false)).isEqualTo(CatalogueAnswer.Busy)
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(2_000)

        // Nothing listening: a refused connection is Busy, at once.
        val port = server.port
        server.shutdown()
        catalogue.baseUrl = "http://127.0.0.1:$port/"
        started = System.nanoTime()
        assertThat(catalogue.ask(track(), patient = false)).isEqualTo(CatalogueAnswer.Busy)
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(2_000)
        server = MockWebServer().also { it.start() }
    }
}
