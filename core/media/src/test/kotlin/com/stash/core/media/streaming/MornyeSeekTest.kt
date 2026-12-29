package com.stash.core.media.streaming

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.test.utils.FakeRenderer
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.mornye.MornyeBackend
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyePlays
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Seeking in a song a Mornye extension put together from pieces (Tidal's), as the player does it: from the bytes of the piece
 * that holds the place, not from the start of the song. And in a FLAC whose header leaves its length out (Amazon's may).
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MornyeSeekTest {
    /** Tidal's: FLAC in an MP4 in pieces, with no index. */
    private val song = resource("/mornye-pieces.mp4")

    /** Amazon's, once FFmpeg has copied it out of its MP4: a FLAC that does not say how long it is. */
    private val copied = resource("/mornye-no-count.flac")

    private fun resource(name: String) = checkNotNull(javaClass.getResourceAsStream(name)).use { it.readBytes() }

    private class Backend(private val song: ByteArray, private val whole: Boolean) : MornyeBackend {
        override val isAvailable = true

        override fun call(method: String, argsJson: String): String = when (method) {
            "startDownload", "status", "awaitReady" ->
                """{"token":"job1","key":"tidal","id":"t1","playable":true,"finished":$whole,"done":$whole,"written":${song.size},"total":${song.size},"codec":"flac","content_type":"audio/mp4"}"""
            else -> "{}"
        }

        override fun readAt(token: String, offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int, waitMs: Int): Int {
            if (offset >= song.size) return 0
            val n = minOf(length, song.size - offset.toInt())
            song.copyInto(buffer, bufferOffset, offset.toInt(), offset.toInt() + n)
            return n
        }
    }

    /** Where in the file the player opened the song, in order. */
    private val opens = CopyOnWriteArrayList<Long>()

    /** Reads from the song's start come in drops, so a player that has to fetch from further on is not served from what it has. */
    @Volatile private var slowFromTheStart = false

    private inner class Watched(private val real: DataSource) : DataSource by real {
        private var drops = false

        override fun open(dataSpec: DataSpec): Long {
            opens += dataSpec.position
            drops = slowFromTheStart && dataSpec.position == 0L
            return real.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!drops) return real.read(buffer, offset, length)
            try {
                Thread.sleep(20)
            } catch (e: InterruptedException) {
                throw InterruptedIOException("stopped")
            }
            return real.read(buffer, offset, minOf(length, 256))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var player: ExoPlayer? = null

    @After fun tearDown() {
        player?.release()
        scope.cancel()
    }

    /** The song loaded and paused at its start. */
    private fun loaded(backend: Backend, extractors: ExtractorsFactory): ExoPlayer {
        val engine = MornyeEngine(
            backend, File("/s"), File("/r"), { "ab".repeat(32) }, "1",
            dispatcher = Dispatchers.IO, controlDispatcher = Dispatchers.IO, waitDispatcher = Dispatchers.IO,
        )
        val plays = MornyePlays(engine, scope)
        val uri = runBlocking { plays.prepare("tidal", "t1", null, 5_000).uri }
        val source = ProgressiveMediaSource.Factory(DataSource.Factory { Watched(MornyeDataSource(plays, engine)) }, extractors)
            .createMediaSource(MediaItem.fromUri(uri))
        val p = TestExoPlayerBuilder(ApplicationProvider.getApplicationContext<Context>())
            .setRenderers(FakeRenderer(C.TRACK_TYPE_AUDIO)).build().also { player = it }
        p.setMediaSource(source)
        p.prepare()
        TestPlayerRunHelper.run(p).untilState(Player.STATE_READY)
        return p
    }

    @Test fun `a seek plays on from the piece that holds the place`() {
        val backend = Backend(song, whole = true)
        val p = loaded(backend, MornyeExtractors())
        assertThat(p.isCurrentMediaItemSeekable).isTrue()

        // A file this small is loaded whole at once: stopped and prepared again, the player has to fetch from the place.
        p.stop()
        opens.clear()
        slowFromTheStart = true
        p.seekTo(7_500)
        p.prepare()
        TestPlayerRunHelper.run(p).untilState(Player.STATE_READY)

        assertThat(p.currentPosition).isEqualTo(7_500)
        val index = checkNotNull(
            FragmentIndex.of({ at, into -> song.copyInto(into, 0, at.toInt(), at.toInt() + into.size); true }, song.size.toLong()),
        )
        assertThat(opens).containsExactly(0L, index.positionOf(index.at(7_500_000))).inOrder()

        p.play()
        TestPlayerRunHelper.run(p).untilState(Player.STATE_ENDED)
        assertThat(p.currentPosition).isAtLeast(11_000)
    }

    @Test fun `a FLAC that does not say how long it is plays on from the place too, and has a length`() {
        val p = loaded(Backend(copied, whole = true), MornyeExtractors())
        assertThat(p.isCurrentMediaItemSeekable).isTrue()
        assertThat(p.duration).isEqualTo(12_000)

        p.stop()
        opens.clear()
        slowFromTheStart = true
        p.seekTo(7_500)
        p.prepare()
        TestPlayerRunHelper.run(p).untilState(Player.STATE_READY)

        assertThat(p.currentPosition).isEqualTo(7_500)
        assertThat(opens.last()).isGreaterThan(copied.size / 3L)
        p.play()
        TestPlayerRunHelper.run(p).untilState(Player.STATE_ENDED)
        assertThat(p.currentPosition).isAtLeast(11_000)
    }

    @Test fun `without it Media3 starts such songs over`() {
        assertThat(loaded(Backend(song, whole = true), DefaultExtractorsFactory()).isCurrentMediaItemSeekable).isFalse()
        player?.release()
        assertThat(loaded(Backend(copied, whole = true), DefaultExtractorsFactory()).isCurrentMediaItemSeekable).isFalse()
    }

    @Test fun `a song still coming in is played as before`() {
        val p = loaded(Backend(song, whole = false), MornyeExtractors())
        assertThat(p.isCurrentMediaItemSeekable).isFalse()
    }
}
