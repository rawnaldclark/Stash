package com.stash.core.media.streaming

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.delay
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

/**
 * The full-timeline queue puts EVERY stream track into ExoPlayer as a
 * `stash-resolve://track/<id>` placeholder; this source turns the placeholder
 * into a playable stream at open() time on the loader thread — cache first,
 * then a deadline-bounded registry resolve — and dispatches the read to the
 * origin-appropriate delegate. Failure/timeout must THROW (IOException) so
 * the onPlayerError cascade guard owns the policy; it must never hang.
 */
@RunWith(RobolectricTestRunner::class)
class LazyResolvingDataSourceTest {

    private val resolver: StreamSourceRegistry = mockk { every { searchRefusedFor(any()) } returns false }
    /** Every link may be played unless a test says its add-on left ([StreamUrlCache.isServable]). */
    private val urlCache: StreamUrlCache = mockk(relaxUnitFun = true) { every { isServable(any()) } returns true }
    private val trackDao: TrackDao = mockk()
    private val httpSource: DataSource = mockk(relaxed = true)
    private val jioSaavnSource: DataSource = mockk(relaxed = true)

    private fun source(deadlineMs: Long = 45_000L) = LazyResolvingDataSource(
        resolver = resolver,
        urlCache = urlCache,
        trackDao = trackDao,
        httpDelegate = { httpSource },
        jioSaavnDelegate = { jioSaavnSource },
        resolveDeadlineMs = deadlineMs,
    )

    private val fileSource: DataSource = mockk(relaxed = true)
    private val fileUri = Uri.parse("file:///music/song.flac")

    /** [source] with downloads wired: a row marked downloaded has [fileUri]. */
    private fun sourceWithDownloads() = LazyResolvingDataSource(
        resolver = resolver,
        urlCache = urlCache,
        trackDao = trackDao,
        httpDelegate = { httpSource },
        jioSaavnDelegate = { jioSaavnSource },
        downloadedFile = { row -> if (row.isDownloaded) fileUri else null },
        localDelegate = { fileSource },
    )

    private fun placeholderSpec(trackId: Long, position: Long = 0L) =
        DataSpec.Builder().setUri(Uri.parse("$STASH_RESOLVE_SCHEME://track/$trackId")).setPosition(position).build()

    private fun stream(url: String, origin: String) = StreamUrl(
        url = url,
        expiresAtMs = Long.MAX_VALUE,
        origin = origin,
    )

    @Test
    fun `cache hit opens delegate with the cached url and skips the resolver`() {
        every { urlCache.get(42L) } returns stream("https://cdn/x.flac", "squid")
        val spec = slot<DataSpec>()
        every { httpSource.open(capture(spec)) } returns 100L

        source().open(placeholderSpec(42L))

        assertThat(spec.captured.uri.toString()).isEqualTo("https://cdn/x.flac")
        coVerify(exactly = 0) { trackDao.getById(any()) }
    }

    @Test
    fun `cache miss resolves via registry and caches the result`() {
        every { urlCache.get(42L) } returns null
        coEvery { trackDao.getById(42L) } returns TrackEntity(id = 42L, title = "t", artist = "a")
        coEvery { resolver.resolve(any(), any(), any()) } returns stream("https://cdn/y.flac", "qbdlx")
        every { httpSource.open(any()) } returns 100L

        source().open(placeholderSpec(42L))

        verify { urlCache.put(42L, any()) }
        verify { httpSource.open(any()) }
    }

    @Test
    fun `an add-on's answer is noted before it opens, and one from an add-on that left meanwhile is never opened - review-888 m1`() {
        val gone = stream("https://media.gone.example/42.flac", "addon:gone")
        val next = stream("https://cdn/y.flac", "qbdlx")
        val told = mutableListOf<String?>()
        every { urlCache.get(42L) } returns null
        every { urlCache.isServable(gone) } answers { told += "asked"; false }
        coEvery { trackDao.getById(42L) } returns TrackEntity(id = 42L, title = "t", artist = "a")
        coEvery { resolver.resolve(any(), any(), any()) } returnsMany listOf(gone, next)
        every { httpSource.open(any()) } returns 100L
        val lazy = LazyResolvingDataSource(
            resolver = resolver,
            urlCache = urlCache,
            trackDao = trackDao,
            httpDelegate = { httpSource },
            jioSaavnDelegate = { jioSaavnSource },
            addonDelegate = { httpSource },
            onOpened = { _, stream -> told += stream.origin },
        )

        lazy.open(placeholderSpec(42L))

        // Noted first (a leave from then on finds the song), then asked; then resolved again without it.
        assertThat(told.take(2)).containsExactly("addon:gone", "asked").inOrder()
        verify { urlCache.invalidate(42L) }
        verify(exactly = 1) { httpSource.open(match { it.uri.toString() == next.url }) }
        verify(exactly = 0) { httpSource.open(match { it.uri.toString() == gone.url }) }
        assertThat(told.last()).isEqualTo("qbdlx")
    }

    @Test
    fun `jiosaavn origin routes to its no-redirect delegate`() {
        every { urlCache.get(8L) } returns
            stream("https://aac.saavncdn.com/song_320.mp4", JioSaavnStreamResolver.ORIGIN)
        every { jioSaavnSource.open(any()) } returns 100L

        source().open(placeholderSpec(8L))

        verify(exactly = 1) { jioSaavnSource.open(any()) }
        verify(exactly = 0) { httpSource.open(any()) }
    }

    @Test
    fun `dao miss falls back to resolver inputs carried in the uri query params`() {
        // Search-surface tracks have synthetic ids with NO Room row — the
        // placeholder URI must carry enough for the resolver on its own.
        every { urlCache.get(99L) } returns null
        coEvery { trackDao.getById(99L) } returns null
        val entity = slot<TrackEntity>()
        coEvery { resolver.resolve(capture(entity), any(), any()) } returns
            stream("https://cdn/z.m4a", "youtube")
        every { httpSource.open(any()) } returns 100L

        val uri = stashResolveUri(
            trackId = 99L, youtubeId = "vid123",
            title = "Song", artist = "Artist", album = "Album",
            durationMs = 123_000L, isrc = "USX123",
        )
        source().open(DataSpec.Builder().setUri(uri).build())

        assertThat(entity.captured.youtubeId).isEqualTo("vid123")
        assertThat(entity.captured.title).isEqualTo("Song")
        assertThat(entity.captured.artist).isEqualTo("Artist")
        assertThat(entity.captured.isrc).isEqualTo("USX123")
        verify { httpSource.open(any()) }
    }

    @Test
    fun `an override item resolves the ids it carries, not its row's, and stays out of the url cache`() {
        // Listen Together: the listener's row 7 is another edit of the host's song.
        coEvery { trackDao.getById(7L) } returns TrackEntity(
            id = 7L, title = "Song", artist = "Artist", youtubeId = "mine", isrc = "MYISRC", durationMs = 200_000L,
        )
        val entity = slot<TrackEntity>()
        coEvery { resolver.resolve(capture(entity), any(), any()) } returns stream("https://yt/host.webm", "youtube")
        every { httpSource.open(any()) } returns 100L

        val uri = stashResolveUri(
            trackId = 7L, youtubeId = "host", title = "Song", artist = "Artist",
            durationMs = 260_000L, isrc = "HOSTISRC",
        ).withRowOverride()
        source().open(DataSpec.Builder().setUri(uri).build())

        assertThat(entity.captured.youtubeId).isEqualTo("host")
        assertThat(entity.captured.isrc).isEqualTo("HOSTISRC")
        assertThat(entity.captured.durationMs).isEqualTo(260_000L)
        // The row's own cached URL is the wrong edit; the host's must not become it.
        verify(exactly = 0) { urlCache.get(any()) }
        verify(exactly = 0) { urlCache.put(any(), any()) }
    }

    @Test
    fun `failed resolve throws IOException so the cascade guard owns the failure`() {
        every { urlCache.get(42L) } returns null
        coEvery { trackDao.getById(42L) } returns null

        assertThrows(IOException::class.java) { source().open(placeholderSpec(42L)) }
    }

    @Test
    fun `hung resolve hits the deadline and throws instead of blocking forever`() {
        every { urlCache.get(42L) } returns null
        coEvery { trackDao.getById(42L) } returns TrackEntity(id = 42L, title = "t", artist = "a")
        coEvery { resolver.resolve(any(), any(), any()) } coAnswers { delay(60_000); null }

        assertThrows(IOException::class.java) { source(deadlineMs = 200L).open(placeholderSpec(42L)) }
    }

    @Test
    fun `a song nothing has while YouTube refuses searches is final, any other miss is tried again`() {
        fun retried(e: IOException) = androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy().getRetryDelayMsFor(
            androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(
                androidx.media3.exoplayer.source.LoadEventInfo(1, placeholderSpec(42L), 0),
                androidx.media3.exoplayer.source.MediaLoadData(androidx.media3.common.C.DATA_TYPE_MEDIA),
                e, 1,
            ),
        ) != androidx.media3.common.C.TIME_UNSET
        every { urlCache.get(42L) } returns null
        coEvery { trackDao.getById(42L) } returns TrackEntity(id = 42L, title = "t", artist = "a")
        coEvery { resolver.resolve(any(), any(), any()) } returns null

        val miss = assertThrows(IOException::class.java) { source().open(placeholderSpec(42L)) }
        assertThat(YouTubeSearchRefusedException.isIn(miss)).isFalse()
        assertThat(retried(miss)).isTrue()

        every { resolver.searchRefusedFor(42L) } returns true
        val refused = assertThrows(YouTubeSearchRefusedException::class.java) { source().open(placeholderSpec(42L)) }
        assertThat(retried(refused)).isFalse()
        assertThat(YouTubeSearchRefusedException.isIn(androidx.media3.common.PlaybackException("Source error", refused, 2000))).isTrue()
        assertThat(YouTubeSearchRefusedException.isIn(IOException(refused.message))).isTrue()
        assertThat(YouTubeSearchRefusedException.isIn(null)).isFalse()
    }

    @Test
    fun `an extension's kept song that can't be opened ends the same way when nothing else has it`() {
        every { urlCache.get(5L) } returns stream(keptLink, "addon:mornye.amazon")
        coEvery { trackDao.getById(5L) } returns TrackEntity(id = 5L, title = "t", artist = "a")
        coEvery { resolver.resolve(any(), any(), any()) } returns null
        every { resolver.searchRefusedFor(5L) } returns true
        val lost = MornyeSongLostException(com.stash.core.mornye.MornyeTrouble.Failed("Verification required"))

        assertThrows(YouTubeSearchRefusedException::class.java) {
            LazyResolvingDataSource(
                resolver, urlCache, trackDao, { httpSource }, { jioSaavnSource }, addonDelegate = { lostSongs(lost) },
            ).open(placeholderSpec(5L))
        }
    }

    @Test
    fun `non-placeholder specs pass through to the http delegate untouched`() {
        val spec = DataSpec.Builder().setUri(Uri.parse("https://direct/a.flac")).build()
        every { httpSource.open(spec) } returns 5L

        source().open(spec)

        verify { httpSource.open(spec) }
        verify(exactly = 0) { urlCache.get(any()) }
    }

    @Test
    fun `a re-open at an offset reuses the pinned stream after the url cache was cleared`() {
        // A tier change clears StreamUrlCache; the seek that follows must not
        // re-resolve to the new tier's file and splice it into the old extractor.
        every { urlCache.get(42L) } returns stream("https://cdn/hires.flac", "qbdlx") andThen null
        val specs = mutableListOf<DataSpec>()
        // The whole 10 000-byte file, then its last 5 000 bytes.
        every { httpSource.open(capture(specs)) } returnsMany listOf(10_000L, 5_000L)

        val s = source()
        s.open(placeholderSpec(42L))
        s.close()
        s.open(placeholderSpec(42L, position = 5_000L))

        assertThat(specs.map { it.uri.toString() })
            .containsExactly("https://cdn/hires.flac", "https://cdn/hires.flac")
        coVerify(exactly = 0) { resolver.resolve(any(), any(), any()) }
    }

    @Test
    fun `a re-resolve that lands on another source or tier fails instead of splicing`() {
        // The pinned URL lapsed during a long pause; the re-resolve now serves the
        // YouTube rung. Its bytes from offset N must never reach the FLAC extractor.
        val expired = stream("https://cdn/hires.flac", "qbdlx").copy(expiresAtMs = System.currentTimeMillis() - 1)
        every { urlCache.get(42L) } returns expired andThen null
        coEvery { trackDao.getById(42L) } returns TrackEntity(id = 42L, title = "t", artist = "a")
        coEvery { resolver.resolve(any(), any(), any()) } returns stream("https://yt/v.webm", "youtube")
        every { httpSource.open(any()) } returns 100L

        val s = source()
        s.open(placeholderSpec(42L))
        s.close()

        assertThrows(IOException::class.java) { s.open(placeholderSpec(42L, position = 5_000L)) }
        verify(exactly = 0) { httpSource.open(match { it.uri.toString() == "https://yt/v.webm" }) }
    }

    @Test
    fun `a re-resolve to the same file is accepted, and a file of another length is not`() {
        val expired = stream("https://cdn/a.flac?v=1", "qbdlx").copy(expiresAtMs = System.currentTimeMillis() - 1)
        every { urlCache.get(42L) } returns expired andThen
            expired.copy(url = "https://cdn/a.flac?v=2") andThen
            expired.copy(url = "https://cdn/a.flac?v=3")
        // 1000 bytes from 0; the same 1000 from 400; then a 2000-byte file.
        every { httpSource.open(any()) } returnsMany listOf(1_000L, 600L, 1_600L)

        val s = source()
        s.open(placeholderSpec(42L))
        s.close()
        assertThat(s.open(placeholderSpec(42L, position = 400L))).isEqualTo(600L)
        s.close()
        assertThrows(IOException::class.java) { s.open(placeholderSpec(42L, position = 400L)) }
    }

    @Test
    fun `read and close forward to whichever delegate was opened`() {
        every { urlCache.get(42L) } returns stream("https://cdn/x.flac", "squid")
        every { httpSource.open(any()) } returns 10L
        every { httpSource.read(any(), any(), any()) } returns 4

        val s = source()
        s.open(placeholderSpec(42L))
        s.read(ByteArray(4), 0, 4)
        s.close()

        verify { httpSource.read(any(), 0, 4) }
        verify { httpSource.close() }
    }

    @Test
    fun `a cloud copy opens through the cloud delegate`() {
        every { urlCache.get(5L) } returns stream("stash-cloud://dropbox/1/abc?v=1", CloudCopyFinder.ORIGIN)
        val cloud: DataSource = mockk(relaxed = true)
        every { cloud.open(any()) } returns 100L

        LazyResolvingDataSource(
            resolver, urlCache, trackDao, { httpSource }, { jioSaavnSource }, cloudDelegate = { cloud },
        ).open(placeholderSpec(5L))

        verify(exactly = 1) { cloud.open(any()) }
        verify(exactly = 0) { httpSource.open(any()) }
    }

    @Test
    fun `a cloud copy that won't open falls back to the stream chain in the same open`() {
        every { urlCache.get(5L) } returns stream("stash-cloud://dropbox/1/abc?v=1", CloudCopyFinder.ORIGIN)
        val cloud: DataSource = mockk(relaxed = true)
        every { cloud.open(any()) } throws java.io.IOException("404")
        val finder: CloudCopyFinder = mockk(relaxUnitFun = true)
        coEvery { trackDao.getById(5L) } returns TrackEntity(id = 5L, title = "t", artist = "a")
        coEvery { resolver.resolve(any(), any(), any()) } returns stream("https://cdn/q.flac", "qbdlx")
        val spec = slot<DataSpec>()
        every { httpSource.open(capture(spec)) } returns 100L

        val length = LazyResolvingDataSource(
            resolver, urlCache, trackDao, { httpSource }, { jioSaavnSource },
            cloudDelegate = { cloud }, cloudCopies = finder,
        ).open(placeholderSpec(5L))

        assertThat(length).isEqualTo(100L)
        assertThat(spec.captured.uri.toString()).isEqualTo("https://cdn/q.flac")
        verify { finder.markFailed("stash-cloud://dropbox/1/abc?v=1") }
        verify { urlCache.invalidate(5L) }
    }

    @Test
    fun `a cloud copy's fallback from an add-on that left meanwhile is never opened - review-888 R2-m2`() {
        every { urlCache.get(5L) } returns stream("stash-cloud://dropbox/1/abc?v=1", CloudCopyFinder.ORIGIN)
        val cloud: DataSource = mockk(relaxed = true)
        every { cloud.open(any()) } throws java.io.IOException("401")
        val gone = stream("https://media.gone.example/5.flac", "addon:gone")
        val next = stream("https://cdn/q.flac", "qbdlx")
        val told = mutableListOf<String?>()
        every { urlCache.isServable(gone) } answers { told += "asked"; false }
        coEvery { trackDao.getById(5L) } returns TrackEntity(id = 5L, title = "t", artist = "a")
        coEvery { resolver.resolve(any(), any(), any()) } returnsMany listOf(gone, next)
        every { httpSource.open(any()) } returns 100L

        LazyResolvingDataSource(
            resolver, urlCache, trackDao, { httpSource }, { jioSaavnSource },
            addonDelegate = { httpSource }, cloudDelegate = { cloud }, cloudCopies = mockk(relaxUnitFun = true),
            onOpened = { _, s -> told += s.origin },
        ).open(placeholderSpec(5L))

        // The fallback's answer is noted first (a leave from then on finds the song), then asked; then the
        // song is resolved again without it.
        assertThat(told).containsAtLeast("addon:gone", "asked", "qbdlx").inOrder()
        verify(exactly = 0) { httpSource.open(match { it.uri.toString() == gone.url }) }
        verify(exactly = 1) { httpSource.open(match { it.uri.toString() == next.url }) }
    }

    /** A Mornye extension's kept link, and a delegate that can't open it for [why]. */
    private val keptLink = "stash-mornye://play/abc"

    private fun lostSongs(why: java.io.IOException): DataSource =
        mockk<DataSource>(relaxed = true).also { every { it.open(match { spec -> spec.uri.toString() == keptLink }) } throws why }

    @Test
    fun `an extension's kept song that can't be opened plays from the next source in the same open`() {
        // Tidal's and Amazon Music's, each in the words the engine gives for it (Pixel 5, 12-29).
        val lost = listOf(
            "addon:mornye.tidal" to MornyeSongLostException(com.stash.core.mornye.MornyeTrouble.Verify(null, "Tidal needs verification")),
            "addon:mornye.amazon" to MornyeSongLostException(com.stash.core.mornye.MornyeTrouble.Failed("Verification required")),
            "addon:mornye.amazon" to MornyeSongLostException(com.stash.core.mornye.MornyeTrouble.Failed("Signed-session bootstrap returned HTTP 429")),
        )
        for ((origin, why) in lost) {
            io.mockk.clearMocks(urlCache, httpSource, answers = false)
            every { urlCache.get(5L) } returns stream(keptLink, origin)
            coEvery { trackDao.getById(5L) } returns TrackEntity(id = 5L, title = "t", artist = "a")
            coEvery { resolver.resolve(any(), any(), any()) } returns stream("https://rr1.googlevideo.example/5", "youtube")
            every { httpSource.open(any()) } returns 100L
            val told = mutableListOf<String?>()

            val length = LazyResolvingDataSource(
                resolver, urlCache, trackDao, { httpSource }, { jioSaavnSource },
                addonDelegate = { lostSongs(why) }, onOpened = { _, s -> told += s.origin },
            ).open(placeholderSpec(5L))

            assertThat(length).isEqualTo(100L)
            assertThat(told.last()).isEqualTo("youtube")
            verify(exactly = 1) { urlCache.invalidate(5L) }
            verify(exactly = 1) { httpSource.open(match { it.uri.toString() == "https://rr1.googlevideo.example/5" }) }
        }
    }

    @Test
    fun `nothing else fails over in the open - another error, or a song already playing`() {
        every { urlCache.get(5L) } returns stream(keptLink, "addon:mornye.tidal")
        coEvery { trackDao.getById(5L) } returns TrackEntity(id = 5L, title = "t", artist = "a")
        fun open(why: java.io.IOException, delegate: DataSource = lostSongs(why)) = LazyResolvingDataSource(
            resolver, urlCache, trackDao, { httpSource }, { jioSaavnSource }, addonDelegate = { delegate },
        )
        assertThrows(java.io.IOException::class.java) { open(java.io.IOException("The Mornye song could not be read")).open(placeholderSpec(5L)) }

        // Played already, and let go since: another file can't go on in the middle of this one. The player's error path has it.
        val lost = MornyeSongLostException(com.stash.core.mornye.MornyeTrouble.Failed("Verification required"))
        val delegate: DataSource = mockk(relaxed = true)
        every { delegate.open(any()) } returns 100L andThenThrows lost
        val playing = open(lost, delegate)
        playing.open(placeholderSpec(5L))
        assertThrows(MornyeSongLostException::class.java) { playing.open(placeholderSpec(5L, position = 40L)) }
        coVerify(exactly = 0) { resolver.resolve(any(), any(), any()) }
    }

    @Test
    fun `a song downloaded after it was queued plays its file, even with a stream cached`() {
        every { urlCache.get(42L) } returns stream("https://cdn/x.flac", "squid")
        coEvery { trackDao.getById(42L) } returns TrackEntity(id = 42L, title = "t", artist = "a", isDownloaded = true)
        val spec = slot<DataSpec>()
        every { fileSource.open(capture(spec)) } returns 100L

        sourceWithDownloads().open(placeholderSpec(42L))

        assertThat(spec.captured.uri).isEqualTo(fileUri)
        verify(exactly = 0) { httpSource.open(any()) }
        coVerify(exactly = 0) { resolver.resolve(any(), any(), any()) }
    }

    @Test
    fun `a song that started from its file re-opens from its file`() {
        coEvery { trackDao.getById(42L) } returns TrackEntity(id = 42L, title = "t", artist = "a", isDownloaded = true)
        every { fileSource.open(any()) } returns 100L
        val source = sourceWithDownloads()
        source.open(placeholderSpec(42L))
        source.close()

        // The row changes under it (deleted, say): the seek stays on the file it sniffed.
        coEvery { trackDao.getById(42L) } returns TrackEntity(id = 42L, title = "t", artist = "a")
        val spec = slot<DataSpec>()
        every { fileSource.open(capture(spec)) } returns 50L
        source.open(placeholderSpec(42L, position = 50L))

        assertThat(spec.captured.uri).isEqualTo(fileUri)
        assertThat(spec.captured.position).isEqualTo(50L)
        verify(exactly = 0) { httpSource.open(any()) }
    }

    @Test
    fun `a song already streaming keeps its stream when its download lands mid-song`() {
        every { urlCache.get(42L) } returns stream("https://cdn/x.flac", "squid")
        coEvery { trackDao.getById(42L) } returns TrackEntity(id = 42L, title = "t", artist = "a")
        every { httpSource.open(any()) } returns 100L
        val source = sourceWithDownloads()
        source.open(placeholderSpec(42L))
        source.close()

        coEvery { trackDao.getById(42L) } returns TrackEntity(id = 42L, title = "t", artist = "a", isDownloaded = true)
        every { httpSource.open(any()) } returns 50L
        source.open(placeholderSpec(42L, position = 50L))

        verify(exactly = 2) { httpSource.open(any()) }
        verify(exactly = 0) { fileSource.open(any()) }
    }
    fun `Download mode resolves nothing and fails the open, so the song is skipped`() {
        val source = LazyResolvingDataSource(
            resolver = resolver,
            urlCache = urlCache,
            trackDao = trackDao,
            httpDelegate = { httpSource },
            jioSaavnDelegate = { jioSaavnSource },
            streamAllowed = { false },
        )

        assertThrows(IOException::class.java) { source.open(placeholderSpec(42L)) }

        coVerify(exactly = 0) { resolver.resolve(any(), any(), any()) }
        verify(exactly = 0) { urlCache.get(any()) }
        verify(exactly = 0) { httpSource.open(any()) }
    }
}
