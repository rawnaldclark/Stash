package com.stash.data.download.files

import com.stash.core.model.AlbumCoverStorageMode
import com.stash.core.model.Track
import com.stash.core.data.prefs.AlbumCoverStoragePreference
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AlbumArtCacheTest {

    private val cacheDir = File(System.getProperty("java.io.tmpdir"), "albumart-test-${System.nanoTime()}")
    private val persistDir = File(System.getProperty("java.io.tmpdir"), "persistart-test-${System.nanoTime()}")
    private val fileOrganizer: FileOrganizer = mockk()
    private val httpClient: OkHttpClient = mockk()
    private lateinit var subject: AlbumArtCache

    /**
     * Stands in for the Android decoder: the "image" is fitted as-is, and its long side is
     * whatever [longSideOf] says for those bytes (default: unknown size, as for undecodable art).
     */
    private var longSideOf: (ByteArray) -> Int = { 0 }

    /** Bytes the fake scaler "runs out of memory" on, as a 4000px decode might. */
    private var outOfMemoryOn: (ByteArray) -> Boolean = { false }
    private val scaler = object : EmbedArtScaler() {
        override suspend fun fit(bytes: ByteArray, maxPx: Int): EmbedArtScaler.Fitted? =
            if (outOfMemoryOn(bytes)) null else EmbedArtScaler.Fitted(bytes, longSideOf(bytes))
    }

    @Before fun setUp() {
        cacheDir.mkdirs()
        every { fileOrganizer.getAlbumArtDir() } returns cacheDir
        subject = AlbumArtCache(fileOrganizer, httpClient, scaler, DownloadedCoverStore(persistDir), coverPolicy())
    }

    /** A real policy over a stubbed preference — the address tests pick the mode per case. */
    private fun coverPolicy(mode: AlbumCoverStorageMode = AlbumCoverStorageMode.PERMANENT): DownloadedCoverPolicy {
        val preference = mockk<AlbumCoverStoragePreference>()
        coEvery { preference.current() } returns mode
        return DownloadedCoverPolicy(preference)
    }

    /** A fresh cache with a specific storage mode in force. */
    private fun subject(mode: AlbumCoverStorageMode): AlbumArtCache =
        AlbumArtCache(fileOrganizer, httpClient, scaler, DownloadedCoverStore(persistDir), coverPolicy(mode))

    @After fun tearDown() {
        cacheDir.deleteRecursively()
        persistDir.deleteRecursively()
    }

    @Test fun `returns null when track has no albumArtUrl`() = runTest {
        val result = subject.resolveArt(stubTrack(albumArtUrl = null))
        assertNull(result)
    }

    @Test fun `persistArtFile copies a resolved cover into the durable store`() = runTest {
        val body = ByteArray(512) { 0x5A }
        stubHttp200(body)
        val cached = subject.resolveArt(stubTrack(albumArtUrl = "https://i.scdn.co/image/abc"))!!
        val path = subject.persistArtFile(cached)
        assertNotNull(path)
        assertTrue(body.contentEquals(File(path!!).readBytes()))
        // Same bytes, same durable file: an album's songs share it.
        assertEquals(path, subject.persistArtFile(cached))
    }

    @Test fun `persistArtFile is null for a gone or empty cache file`() {
        assertNull(subject.persistArtFile(File(persistDir, "no-such-file.jpg")))
        val empty = File(persistDir, "empty.jpg").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(0)) }
        assertNull(subject.persistArtFile(empty))
    }

    // ── addressForNewCover (#928 storage modes) ────────────────────────

    @Test fun `permanent copies always record the durable copy`() = runTest {
        val art = File(cacheDir, "cover.jpg").apply { writeBytes(ByteArray(64) { 7 }) }
        val path = subject(AlbumCoverStorageMode.PERMANENT).addressForNewCover("/music/a.flac", art, artEmbedded = true)
        assertNotNull(path)
        // The copy exists in the durable store and carries the art's bytes.
        assertTrue(ByteArray(64) { 7 }.contentEquals(File(path!!).readBytes()))
    }

    @Test fun `read-from-audio-files records the file's own picture, no copy`() = runTest {
        val art = File(cacheDir, "cover.jpg").apply { writeBytes(ByteArray(64) { 7 }) }
        val path = subject(AlbumCoverStorageMode.ORIGINAL).addressForNewCover("/music/a.flac", art, artEmbedded = true)
        assertEquals("embedded:/music/a.flac", path)
        // Nothing was written to the durable store.
        assertTrue(persistDir.listFiles().orEmpty().filter { it.name.startsWith(DownloadedCoverStore.PREFIX) }.isEmpty())
    }

    @Test fun `combined records the embedded picture and copies only when the file has none`() = runTest {
        val art = File(cacheDir, "cover.jpg").apply { writeBytes(ByteArray(64) { 7 }) }
        val embedded = subject(AlbumCoverStorageMode.COMBINED).addressForNewCover("/music/a.flac", art, artEmbedded = true)
        assertEquals("embedded:/music/a.flac", embedded)
        // The embed failed (or nothing was embedded): the copy is the backup.
        val backup = subject(AlbumCoverStorageMode.COMBINED).addressForNewCover("/music/b.flac", art, artEmbedded = false)
        assertNotNull(backup)
        assertTrue(backup!!.startsWith(persistDir.absolutePath))
    }

    @Test fun `no resolved art means no address, in every mode`() = runTest {
        for (mode in AlbumCoverStorageMode.entries) {
            assertNull(subject(mode).addressForNewCover("/music/a.flac", null, artEmbedded = false))
        }
    }

    @Test fun `fetches and caches a fresh URL`() = runTest {
        val body = ByteArray(1024) { 0xFF.toByte() }
        stubHttp200(body)
        val result = subject.resolveArt(stubTrack(albumArtUrl = "https://i.scdn.co/image/abc"))
        assertNotNull(result)
        assertEquals(1024L, result!!.length())
    }

    /** Written beside the cache file and renamed in, so no reader sees it half-written. */
    @Test fun `a cached cover is written whole, leaving nothing else behind`() = runTest {
        val body = ByteArray(4096) { it.toByte() }
        stubHttp200(body)
        val result = subject.resolveArt(stubTrack(albumArtUrl = "https://i.scdn.co/image/abc"))
        assertNotNull(result)
        assertTrue(body.contentEquals(result!!.readBytes()))
        assertEquals(listOf(result.name), cacheDir.list()!!.toList())
    }

    @Test fun `second call hits cache`() = runTest {
        val body = ByteArray(2048)
        stubHttp200(body)
        subject.resolveArt(stubTrack(albumArtUrl = "https://i.scdn.co/image/abc"))
        subject.resolveArt(stubTrack(albumArtUrl = "https://i.scdn.co/image/abc"))
        verify(exactly = 1) { httpClient.newCall(any()) }
    }

    @Test fun `404 returns null`() = runTest {
        stubHttp(code = 404, body = ByteArray(0))
        val result = subject.resolveArt(stubTrack(albumArtUrl = "https://i.scdn.co/image/missing"))
        assertNull(result)
    }

    @Test fun `non-image content-type returns null`() = runTest {
        stubHttp(code = 200, body = ByteArray(64), contentType = "text/html")
        val result = subject.resolveArt(stubTrack(albumArtUrl = "https://i.scdn.co/image/wrong"))
        assertNull(result)
    }

    @Test fun `zero-byte response returns null`() = runTest {
        stubHttp200(body = ByteArray(0))
        val result = subject.resolveArt(stubTrack(albumArtUrl = "https://i.scdn.co/image/empty"))
        assertNull(result)
    }

    @Test fun `same album URL with different size suffixes shares the cache`() = runTest {
        val body = ByteArray(512)
        stubHttp200(body)
        subject.resolveArt(stubTrack(albumArtUrl = "https://lh3.googleusercontent.com/abc=w64-h64"))
        subject.resolveArt(stubTrack(albumArtUrl = "https://lh3.googleusercontent.com/abc=w640-h640"))
        // Both URLs canonicalise to the same 640px form so we should fetch once
        verify(exactly = 1) { httpClient.newCall(any()) }
    }

    @Test fun `yt-music multi-suffix variants all canonicalise to the same cache entry`() = runTest {
        val body = ByteArray(256)
        stubHttp200(body)
        val urls = listOf(
            "https://lh3.googleusercontent.com/abc=w64-h64",
            "https://lh3.googleusercontent.com/abc=w640-h640",
            "https://lh3.googleusercontent.com/abc=w64-h64-l50-rj",
            "https://lh3.googleusercontent.com/abc=w300-h300-l90-rj",
            "https://lh3.googleusercontent.com/abc=w120-h120-p-l90-rj",
            "https://lh3.googleusercontent.com/abc=w120-h120-p-rj",
        )
        urls.forEach { subject.resolveArt(stubTrack(albumArtUrl = it)) }
        // All variants canonicalise to the same URL → exactly one HTTP fetch
        verify(exactly = 1) { httpClient.newCall(any()) }
    }

    // The embedded cover used to be fetched at 640, shrinking the 1024px covers the library
    // stores (and the ~1400px originals behind them) in every downloaded file.
    @Test fun `yt-music art is fetched as a 1200 jpeg whatever size was stored`() = runTest {
        val call = stubHttp200(ByteArray(128))
        val requests = mutableListOf<Request>()
        every { httpClient.newCall(capture(requests)) } returns call
        subject.resolveArt(stubTrack(albumArtUrl = "https://lh3.googleusercontent.com/abc=w1024-h1024-l90-rj"))
        assertEquals("https://lh3.googleusercontent.com/abc=w1200-h1200-l90-rj", requests.single().url.toString())
    }

    // Qobuz, Last.fm and Spotify embeds used to be whatever was stored (600, 770, 640). They now
    // ask for the original and the scaler fits it within 1200; the stored URL stays the floor.

    @Test fun `qobuz embeds the max variant instead of the stored 600`() = runTest {
        val big = ByteArray(300) { 1 }
        val requests = stubUrls(mapOf(QOBUZ_MAX to (200 to big), QOBUZ_600 to (200 to ByteArray(10))))
        val file = subject.resolveArt(stubTrack(albumArtUrl = QOBUZ_600))
        assertEquals(listOf(QOBUZ_MAX), requests)
        assertEquals(300L, file!!.length())
    }

    @Test fun `a missing or failing bigger variant falls back to the stored url`() = runTest {
        val stored = ByteArray(60) { 2 }
        val requests = stubUrls(mapOf(QOBUZ_MAX to (503 to ByteArray(0)), QOBUZ_600 to (200 to stored)))
        val file = subject.resolveArt(stubTrack(albumArtUrl = QOBUZ_600))
        assertEquals(listOf(QOBUZ_MAX, QOBUZ_600), requests)
        assertEquals(60L, file!!.length())
    }

    @Test fun `a lastfm original smaller than the stored 770 embeds the stored url`() = runTest {
        val original = ByteArray(35) { 3 }
        val rendered770 = ByteArray(77) { 4 }
        longSideOf = { if (it.size == 35) 350 else 770 }
        val requests = stubUrls(mapOf(LASTFM_ORIG to (200 to original), LASTFM_770 to (200 to rendered770)))
        val file = subject.resolveArt(stubTrack(albumArtUrl = LASTFM_770))
        assertEquals(listOf(LASTFM_ORIG, LASTFM_770), requests)
        assertEquals(77L, file!!.length())
    }

    @Test fun `a lastfm original at least the stored size is embedded`() = runTest {
        val original = ByteArray(120) { 5 }
        longSideOf = { 1200 }
        val requests = stubUrls(mapOf(LASTFM_ORIG to (200 to original), LASTFM_770 to (200 to ByteArray(7))))
        val file = subject.resolveArt(stubTrack(albumArtUrl = LASTFM_770))
        assertEquals(listOf(LASTFM_ORIG), requests)
        assertEquals(120L, file!!.length())
    }

    // R2: one failed attempt at the bigger variant must not make the stored cover the album's
    // embed for good.
    @Test fun `after a transient failure the next download tries the bigger variant again`() = runTest {
        val big = ByteArray(300) { 6 }
        val stored = ByteArray(60) { 7 }
        var maxCode = 503
        val requests = mutableListOf<String>()
        every { httpClient.newCall(any()) } answers {
            val request = firstArg<Request>()
            val url = request.url.toString()
            requests += url
            val (code, body) = if (url == QOBUZ_MAX) maxCode to big else 200 to stored
            val call = mockk<Call>()
            every { call.execute() } returns Response.Builder()
                .request(request).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody("image/jpeg".toMediaType())).build()
            call
        }
        val first = subject.resolveArt(stubTrack(albumArtUrl = QOBUZ_600))
        assertEquals(60L, first!!.length())

        maxCode = 200
        val second = subject.resolveArt(stubTrack(albumArtUrl = QOBUZ_600))
        assertEquals(300L, second!!.length())
        assertEquals(listOf(QOBUZ_MAX, QOBUZ_600, QOBUZ_MAX), requests)
    }

    @Test fun `while the bigger variant keeps failing the stored cover comes from the cache`() = runTest {
        val requests = stubUrls(mapOf(QOBUZ_MAX to (503 to ByteArray(0)), QOBUZ_600 to (200 to ByteArray(60))))
        subject.resolveArt(stubTrack(albumArtUrl = QOBUZ_600))
        val again = subject.resolveArt(stubTrack(albumArtUrl = QOBUZ_600))
        assertEquals(60L, again!!.length())
        // The big variant is retried; the stored one is not fetched twice.
        assertEquals(listOf(QOBUZ_MAX, QOBUZ_600, QOBUZ_MAX), requests)
    }

    // R3: running out of memory shrinking the bigger variant embeds the stored cover, not nothing.
    @Test fun `out of memory fitting the bigger variant embeds the stored cover`() = runTest {
        val big = ByteArray(300) { 8 }
        outOfMemoryOn = { it.size == 300 }
        val requests = stubUrls(mapOf(QOBUZ_MAX to (200 to big), QOBUZ_600 to (200 to ByteArray(60))))
        val file = subject.resolveArt(stubTrack(albumArtUrl = QOBUZ_600))
        assertEquals(listOf(QOBUZ_MAX, QOBUZ_600), requests)
        assertEquals(60L, file!!.length())
    }

    @Test fun `when both the bigger variant and the stored url fail there is no art`() = runTest {
        stubUrls(mapOf(QOBUZ_MAX to (404 to ByteArray(0)), QOBUZ_600 to (500 to ByteArray(0))))
        assertNull(subject.resolveArt(stubTrack(albumArtUrl = QOBUZ_600)))
        assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
    }

    @Test fun `network failure returns null and leaves no cache file`() = runTest {
        val call: Call = mockk()
        every { httpClient.newCall(any()) } returns call
        every { call.execute() } throws java.io.IOException("connection reset")

        val track = stubTrack(albumArtUrl = "https://i.scdn.co/image/network-error")
        val result = subject.resolveArt(track)

        assertNull(result)
        // No cache file should remain
        assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
    }

    // Eight downloads run at once, and an album's songs start together: each used to find the
    // cache empty and fetch the same cover for itself. Real threads here, not a test scheduler.
    @Test fun `downloads of one album at once fetch its cover once`() = runBlocking(Dispatchers.Default) {
        val body = ByteArray(2048) { 1 }
        val fetches = AtomicInteger()
        val secondFetch = CountDownLatch(1)
        val firstFetchMayAnswer = CountDownLatch(1)
        val call = slowCall(firstFetchMayAnswer) { imageResponse(body) }
        every { httpClient.newCall(any()) } answers {
            if (fetches.incrementAndGet() > 1) secondFetch.countDown()
            call
        }
        val track = stubTrack(albumArtUrl = "https://i.scdn.co/image/abc")

        val covers = (1..8).map { async { subject.resolveArt(track) } }
        // The first fetch stays open until a second one starts, or long enough to say none will.
        secondFetch.await(500, TimeUnit.MILLISECONDS)
        firstFetchMayAnswer.countDown()
        val files = withTimeout(10_000) { covers.awaitAll() }

        assertEquals("one cover, one fetch", 1, fetches.get())
        assertEquals(1, files.map { it?.path }.distinct().size)
        assertTrue(files.all { it != null && body.contentEquals(it.readBytes()) })
    }

    // The ones that waited look for themselves when the fetch they waited on brought nothing:
    // one failed request must not leave the album's other songs without their cover.
    @Test fun `a cover fetch that fails does not cost the downloads waiting on it their art`() =
        runBlocking(Dispatchers.Default) {
            val body = ByteArray(512) { 2 }
            val fetches = AtomicInteger()
            val firstFetchMayAnswer = CountDownLatch(1)
            val failing = slowCall(firstFetchMayAnswer) { throw java.io.IOException("connection reset") }
            val working = slowCall(CountDownLatch(0)) { imageResponse(body) }
            every { httpClient.newCall(any()) } answers {
                if (fetches.incrementAndGet() == 1) failing else working
            }
            val track = stubTrack(albumArtUrl = "https://i.scdn.co/image/abc")

            val covers = (1..2).map { async { subject.resolveArt(track) } }
            Thread.sleep(300)
            firstFetchMayAnswer.countDown()
            val files = withTimeout(10_000) { covers.awaitAll() }

            assertEquals("only the download whose own fetch failed goes without", 1, files.count { it == null })
            assertEquals(1, files.count { it != null && body.contentEquals(it.readBytes()) })
        }

    // A cancelled download's fetch still lets go of the ones waiting on it.
    @Test fun `a cancelled download's cover fetch does not strand the ones waiting on it`() =
        runBlocking(Dispatchers.Default) {
            val body = ByteArray(512) { 3 }
            val fetchOpen = CountDownLatch(1)
            val fetchMayAnswer = CountDownLatch(1)
            val call = mockk<Call>()
            every { httpClient.newCall(any()) } returns call
            every { call.execute() } answers {
                fetchOpen.countDown()
                fetchMayAnswer.await(5, TimeUnit.SECONDS)
                imageResponse(body)
            }
            val track = stubTrack(albumArtUrl = "https://i.scdn.co/image/abc")

            val first = launch { subject.resolveArt(track) }
            assertTrue(fetchOpen.await(5, TimeUnit.SECONDS))
            val second = async { subject.resolveArt(track) }
            Thread.sleep(200)
            first.cancel()
            fetchMayAnswer.countDown()

            val cover = withTimeout(10_000) { second.await() }
            assertNotNull(cover)
            assertTrue(body.contentEquals(cover!!.readBytes()))
        }

    // ─── helpers ───────────────────────────────────────────────────────

    /** A call whose `execute()` waits for [mayAnswer] (5 s at most), then gives [answer]. */
    private fun slowCall(mayAnswer: CountDownLatch, answer: () -> Response): Call {
        val call = mockk<Call>()
        every { call.execute() } answers {
            mayAnswer.await(5, TimeUnit.SECONDS)
            answer()
        }
        return call
    }

    private fun imageResponse(body: ByteArray): Response = Response.Builder()
        .request(Request.Builder().url("https://example.test/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody("image/jpeg".toMediaType()))
        .build()

    private fun stubTrack(albumArtUrl: String?) = Track(
        id = 1, title = "T", artist = "A", albumArtUrl = albumArtUrl,
    )

    private fun stubHttp200(body: ByteArray): Call = stubHttp(200, body, "image/jpeg")

    private fun stubHttp(code: Int, body: ByteArray, contentType: String = "image/jpeg"): Call {
        val call = mockk<Call>()
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.test/").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(body.toResponseBody(contentType.toMediaType()))
            .build()
        every { httpClient.newCall(any()) } returns call
        every { call.execute() } returns response
        return call
    }

    /** Answers each URL in [responses] with its (code, body); returns the URLs requested, in order. */
    private fun stubUrls(responses: Map<String, Pair<Int, ByteArray>>): List<String> {
        val requested = mutableListOf<String>()
        every { httpClient.newCall(any()) } answers {
            val request = firstArg<Request>()
            val url = request.url.toString()
            requested += url
            val (code, body) = responses[url] ?: (404 to ByteArray(0))
            val call = mockk<Call>()
            every { call.execute() } returns Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("x")
                .body(body.toResponseBody("image/jpeg".toMediaType()))
                .build()
            call
        }
        return requested
    }

    private companion object {
        const val QOBUZ_600 = "https://static.qobuz.com/images/covers/25/40/0060254794025_600.jpg"
        const val QOBUZ_MAX = "https://static.qobuz.com/images/covers/25/40/0060254794025_max.jpg"
        const val LASTFM_770 = "https://lastfm-img.freetls.fastly.net/i/u/770x0/c9ebed7e766b45dabedaa8ee759b5181.jpg"
        const val LASTFM_ORIG = "https://lastfm-img.freetls.fastly.net/i/u/ar0/c9ebed7e766b45dabedaa8ee759b5181.jpg"
    }
}
