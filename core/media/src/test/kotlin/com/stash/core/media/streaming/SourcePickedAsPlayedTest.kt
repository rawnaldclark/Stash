package com.stash.core.media.streaming

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.test.utils.ExoPlayerTestRunner
import androidx.media3.test.utils.FakeMediaSource
import androidx.media3.test.utils.FakeRenderer
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.media.output.songKeyOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress

/**
 * A placeholder's source is picked as the song is prepared, not when its queue is built. On the Pixel 5 (12-22) Tidal was
 * switched on while a queue played: the sources built before that couldn't read Tidal's manifests, so each song failed twice
 * and the player gave up after the third. A Listen Together host's recording failed the same way on a listener with Tidal.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SourcePickedAsPlayedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** What the listener has switched on, now: it may change while a queue stands. */
    private var tidalOn = false

    private val cache = StreamUrlCache()
    private val resolver: StreamSourceRegistry = mockk(relaxed = true)
    private val dao: TrackDao = mockk { coEvery { getById(any()) } returns null }

    /** The items the DASH sources were made from, in order: a minute of audio each. */
    private val fromManifests = mutableListOf<MediaItem>()
    private val streaming: StreamingMediaSourceFactory = mockk(relaxed = true) {
        every { createDashMediaSource(any(), any(), any()) } answers {
            val shown = firstArg<MediaItem>().buildUpon().setUri(secondArg<String>()).setMimeType(MimeTypes.APPLICATION_MPD).build()
            fromManifests += shown
            FakeMediaSource(
                FakeTimeline(FakeTimeline.TimelineWindowDefinition.Builder().setDurationUs(60_000_000).setMediaItem(shown).build()),
                ExoPlayerTestRunner.AUDIO_FORMAT,
            )
        }
    }

    private val factory = StashMediaSourceFactory(
        context = context,
        streamingFactory = streaming,
        streamingTrackId = { null },
        isJioSaavnOrigin = { false },
        httpClient = OkHttpClient(),
        resolver = resolver,
        urlCache = cache,
        trackDao = dao,
        resolveBeforeSourcePick = { tidalOn },
        resolveDispatcher = Dispatchers.Unconfined,
        onStreamPicked = { trackId, stream -> picked += trackId to stream?.origin },
    )

    /** What the service is told each placeholder plays, for how loud its service says it is. */
    private val picked = java.util.Collections.synchronizedList(mutableListOf<Pair<Long, String?>>())

    private val server = MockWebServer()
    private var player: ExoPlayer? = null

    @After fun release() {
        player?.release()
        server.shutdown()
    }

    private fun manifest(id: Long) = StreamUrl(
        "https://relay.test/dash/td/$id.mpd", System.currentTimeMillis() + 600_000L,
        codec = "flac", bitsPerSample = 24, origin = TidalStreamResolver.ORIGIN, isDash = true,
    )

    private fun song(id: Long) = MediaItem.Builder().setMediaId("$id").setUri("stash-resolve://track/$id").build()

    /** Row 7 in this listener's library is another edit of the host's song, which this item plays. */
    private val hostsUri: Uri = stashResolveUri(
        trackId = 7L, youtubeId = "host", title = "Song", artist = "Artist", durationMs = 260_000L, isrc = "HOSTISRC",
    ).withRowOverride()
    private val hostsRecording = MediaItem.Builder().setMediaId("7").setUri(hostsUri).build()
    private fun rowSeven() = coEvery { dao.getById(7L) } returns TrackEntity(
        id = 7L, title = "Song", artist = "Artist", youtubeId = "mine", isrc = "MYISRC", durationMs = 200_000L,
    )

    /** Prepares [source] as the player does, and lets its look-up run. */
    private fun prepare(source: MediaSource) {
        source.prepareSource({ _, _ -> }, null, PlayerId.UNSET)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `a queue made before Tidal was switched on plays its songs from Tidal`() {
        (1L..3L).forEach { cache.put(it, manifest(it)) }
        val p = TestExoPlayerBuilder(context).setRenderers(FakeRenderer(C.TRACK_TYPE_AUDIO)).setMediaSourceFactory(factory).build()
            .also { player = it }
        p.setMediaItems((1L..3L).map(::song)) // every source is built here

        tidalOn = true
        p.prepare()
        p.play()
        TestPlayerRunHelper.run(p).untilState(Player.STATE_ENDED) // throws on a player error

        assertThat(fromManifests.map { it.mediaId }).containsExactly("1", "2", "3").inOrder()
        assertThat(picked.distinct()).containsExactly(1L to "tidal", 2L to "tidal", 3L to "tidal").inOrder()
    }

    @Test fun `a plain stream is told as its data source opens it, a host's recording never`() {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        repeat(2) { server.enqueue(MockResponse().setBody("OPUS")) }
        fun stream() = StreamUrl("http://127.0.0.1:${server.port}/song.webm", System.currentTimeMillis() + 600_000L, origin = "youtube")
        cache.put(1L, stream())
        factory.dataSourceFactoryFor(song(1)).createDataSource().run { open(DataSpec(Uri.parse("stash-resolve://track/1"))); close() }
        assertThat(picked).containsExactly(1L to "youtube")

        rowSeven()
        coEvery { resolver.resolve(any(), any(), any(), any()) } returns stream()
        factory.dataSourceFactoryFor(hostsRecording).createDataSource().run { open(DataSpec(hostsUri)); close() }
        assertThat(picked).containsExactly(1L to "youtube")
    }

    @Test fun `with nothing on that answers a manifest, a song is not looked up before its data source opens`() {
        prepare(factory.createMediaSource(song(1)))

        coVerify(exactly = 0) { resolver.resolve(any(), any(), any(), any()) }
        coVerify(exactly = 0) { dao.getById(any()) }
    }

    private fun youTube(busyUntilMs: Long?) = StreamUrl(
        "https://yt.test/1.webm", System.currentTimeMillis() + 6 * 3_600_000L,
        codec = "opus", origin = "youtube", losslessBusyUntilMs = busyUntilMs,
    )

    @Test fun `a song YouTube filled in for is looked up again by its next play, with Stash's own Tidal off too`() {
        coEvery { dao.getById(1L) } returns TrackEntity(id = 1L, title = "Song", artist = "Artist", durationMs = 200_000L)
        cache.put(1L, youTube(busyUntilMs = System.currentTimeMillis() - 60_000L))
        val flac = StreamUrl("https://ext.test/1.flac", System.currentTimeMillis() + 600_000L, codec = "flac", origin = "qbdlx")
        coEvery { resolver.resolve(any(), any(), any(), any()) } returns flac

        prepare(factory.createMediaSource(song(1)))

        coVerify(exactly = 1) { resolver.resolve(any(), any(), any(), any()) }
        assertThat(cache.get(1L)).isEqualTo(flac)
    }

    @Test fun `when nothing answers that next play, what filled in before still plays`() {
        coEvery { dao.getById(1L) } returns TrackEntity(id = 1L, title = "Song", artist = "Artist", durationMs = 200_000L)
        val before = youTube(busyUntilMs = System.currentTimeMillis() - 60_000L)
        cache.put(1L, before)
        coEvery { resolver.resolve(any(), any(), any(), any()) } returns null

        prepare(factory.createMediaSource(song(1)))

        assertThat(cache.get(1L)).isEqualTo(before)
    }

    @Test fun `a song that has no lossless version keeps its YouTube link for later plays`() {
        cache.put(1L, youTube(busyUntilMs = null))

        prepare(factory.createMediaSource(song(1)))

        coVerify(exactly = 0) { resolver.resolve(any(), any(), any(), any()) }
    }

    @Test fun `a host's recording that Tidal answers with a manifest plays from it, and is not taken for the listener's own edit`() {
        rowSeven()
        tidalOn = true
        val asked = mutableListOf<TrackEntity>()
        coEvery { resolver.resolve(capture(asked), any(), any(), any()) } returns manifest(99)
        cache.put(7L, StreamUrl("https://cdn/my-edit.flac", System.currentTimeMillis() + 600_000L, origin = "qbdlx"))

        prepare(factory.createMediaSource(hostsRecording))

        assertThat(asked.map { it.youtubeId }).containsExactly("host")
        assertThat(asked.single().durationMs).isEqualTo(260_000L)
        val shown = fromManifests.single()
        assertThat(shown.localConfiguration?.uri).isEqualTo(Uri.parse("https://relay.test/dash/td/99.mpd"))
        assertThat(picked).isEmpty() // the row's level isn't the host's
        // Its tuning stays the recording's, though its address no longer says whose it is.
        assertThat(songKeyOf(shown)).isEqualTo("pin:yt:host")
        // The row keeps its own link: the host's edit must not play when this song plays on its own.
        assertThat(cache.get(7L)?.url).isEqualTo("https://cdn/my-edit.flac")
    }

    @Test fun `a host's recording that is a plain file is looked up once, and again for a later play`() {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        repeat(2) { server.enqueue(MockResponse().setBody("OPUS")) }
        rowSeven()
        tidalOn = true
        coEvery { resolver.resolve(any(), any(), any(), any()) } returns
            StreamUrl("http://127.0.0.1:${server.port}/host.webm", System.currentTimeMillis() + 600_000L, origin = "youtube")

        prepare(factory.createMediaSource(hostsRecording))
        verify(exactly = 0) { streaming.createDashMediaSource(any(), any(), any()) }
        fun open() = factory.dataSourceFactoryFor(hostsRecording).createDataSource().run { open(DataSpec(hostsUri)); close() }
        open()
        coVerify(exactly = 1) { resolver.resolve(any(), any(), any(), any()) }

        open()
        coVerify(exactly = 2) { resolver.resolve(any(), any(), any(), any()) }
        assertThat(cache.get(7L)).isNull()
    }
}
