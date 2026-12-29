package com.stash.core.media.streaming

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import com.google.common.truth.Truth.assertThat
import com.stash.core.mornye.MornyeBackend
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyePlays
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What the player's data source for a Mornye song does with the engine's bytes, and that it never keeps a song held. */
@RunWith(RobolectricTestRunner::class)
class MornyeDataSourceTest {
    private class Backend(var data: ByteArray) : MornyeBackend {
        override val isAvailable = true
        val calls = CopyOnWriteArrayList<String>()
        val tryAgains = AtomicInteger(0)
        @Volatile var alwaysTryAgain = false
        @Volatile var failReads = false

        /** What a download that is started now answers; null: it starts. */
        @Volatile var gone: String? = null

        /** What the engine says of the bytes written so far: it grows with every ask while [growing]. */
        val written = java.util.concurrent.atomic.AtomicLong(0)
        @Volatile var growing = false
        val reads = CopyOnWriteArrayList<Long>()

        override fun call(method: String, argsJson: String): String {
            calls += method
            if (method == "startDownload") gone?.let { return it }
            if (method == "status" && growing) written.incrementAndGet()
            return when (method) {
                "startDownload", "status", "awaitReady" ->
                    """{"token":"job1","key":"jio","id":"t1","playable":true,"finished":false,"done":false,"written":${written.get()},"total":${data.size},"codec":"aac","content_type":"audio/mp4"}"""
                else -> "{}"
            }
        }

        override fun readAt(token: String, offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int, waitMs: Int): Int {
            reads += offset
            if (failReads) throw IOException("the download failed: a detail an extension wrote")
            if (alwaysTryAgain || tryAgains.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
                Thread.sleep(minOf(waitMs, 10).toLong())
                return MornyeBackend.TRY_AGAIN
            }
            if (offset >= data.size) return 0
            val n = minOf(length, data.size - offset.toInt(), 4)
            data.copyInto(buffer, bufferOffset, offset.toInt(), offset.toInt() + n)
            return n
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun tearDown() {
        scope.cancel()
    }

    private fun source(
        backend: Backend,
        graceMs: Long = 60_000,
        stallMs: Long = 30_000,
    ): Pair<MornyeDataSource, MornyePlays> {
        val engine = MornyeEngine(
            backend, File("/s"), File("/r"), { "ab".repeat(32) }, "1",
            dispatcher = Dispatchers.IO, controlDispatcher = Dispatchers.IO, waitDispatcher = Dispatchers.IO,
        )
        val plays = MornyePlays(engine, scope, pendingMs = 60_000, graceMs = graceMs)
        return MornyeDataSource(plays, engine, readWaitMs = 20, stallMs = stallMs) to plays
    }

    private fun uriFor(plays: MornyePlays): String = runBlocking { plays.prepare("jio", "t1", null, 5_000).uri }

    private fun readAll(source: MornyeDataSource, out: java.io.ByteArrayOutputStream) {
        val buffer = ByteArray(16)
        while (true) {
            val n = source.read(buffer, 0, buffer.size)
            if (n == C.RESULT_END_OF_INPUT) return
            out.write(buffer, 0, n)
        }
    }

    private fun releases(backend: Backend) = backend.calls.count { it == "release" }

    private fun waitFor(what: String, check: () -> Boolean) {
        repeat(300) {
            if (check()) return
            Thread.sleep(10)
        }
        error("never: $what")
    }

    @Test fun `it reads the whole song, from the start and from a position`() {
        val backend = Backend("0123456789abcdef".toByteArray())
        val (source, plays) = source(backend)
        val uri = uriFor(plays)
        assertThat(source.open(DataSpec(Uri.parse(uri)))).isEqualTo(16)
        val all = java.io.ByteArrayOutputStream().also { readAll(source, it) }
        assertThat(String(all.toByteArray())).isEqualTo("0123456789abcdef")
        source.close()

        // A seek opens it again at a byte: the length left is what is asked for.
        assertThat(source.open(DataSpec(Uri.parse(uri), 10, C.LENGTH_UNSET.toLong()))).isEqualTo(6)
        val tail = java.io.ByteArrayOutputStream().also { readAll(source, it) }
        assertThat(String(tail.toByteArray())).isEqualTo("abcdef")
        assertThat(backend.reads).contains(10L)
        source.close()
    }

    @Test fun `a song still coming in answers try again and is read when the bytes arrive`() {
        val backend = Backend("abcdefgh".toByteArray()).apply { tryAgains.set(5) }
        val (source, plays) = source(backend)
        source.open(DataSpec(Uri.parse(uriFor(plays))))
        val out = java.io.ByteArrayOutputStream().also { readAll(source, it) }
        assertThat(String(out.toByteArray())).isEqualTo("abcdefgh")
        source.close()
    }

    @Test fun `a song that stops coming in is given up on, not waited for`() {
        val backend = Backend("abcdefgh".toByteArray()).apply { alwaysTryAgain = true }
        val (source, plays) = source(backend, stallMs = 150)
        source.open(DataSpec(Uri.parse(uriFor(plays))))
        val began = System.nanoTime()
        assertThrows(IOException::class.java) { source.read(ByteArray(8), 0, 8) }
        assertThat((System.nanoTime() - began) / 1_000_000).isLessThan(5_000)
        source.close()
    }

    @Test fun `closing from another thread ends a read that is waiting`() {
        val backend = Backend("abcdefgh".toByteArray()).apply { alwaysTryAgain = true }
        val (source, plays) = source(backend, stallMs = 60_000)
        source.open(DataSpec(Uri.parse(uriFor(plays))))
        var thrown: Throwable? = null
        val reader = Thread {
            try {
                source.read(ByteArray(8), 0, 8)
            } catch (e: IOException) {
                thrown = e
            }
        }
        reader.start()
        Thread.sleep(100)
        val began = System.nanoTime()
        source.close()
        reader.join(5_000)
        assertThat(reader.isAlive).isFalse()
        assertThat(thrown).isInstanceOf(IOException::class.java)
        assertThat((System.nanoTime() - began) / 1_000_000).isLessThan(2_000)
    }

    @Test fun `the song is let go however the source ends`() {
        // 1. closed after a full read
        run {
            val backend = Backend("abcdefgh".toByteArray())
            val (source, plays) = source(backend, graceMs = 50)
            source.open(DataSpec(Uri.parse(uriFor(plays))))
            readAll(source, java.io.ByteArrayOutputStream())
            source.close()
            source.close() // twice is harmless
            waitFor("released after a full read") { releases(backend) == 1 }
        }
        // 2. closed before a single byte was read (a skip)
        run {
            val backend = Backend("abcdefgh".toByteArray())
            val (source, plays) = source(backend, graceMs = 50)
            source.open(DataSpec(Uri.parse(uriFor(plays))))
            source.close()
            waitFor("released after a skip") { releases(backend) == 1 }
        }
        // 3. a read that fails (the download died)
        run {
            val backend = Backend("abcdefgh".toByteArray())
            val (source, plays) = source(backend, graceMs = 50)
            source.open(DataSpec(Uri.parse(uriFor(plays))))
            backend.failReads = true
            val thrown = runCatching { source.read(ByteArray(8), 0, 8) }.exceptionOrNull()
            assertThat(thrown).isInstanceOf(IOException::class.java)
            // What the extension wrote is not repeated in the message.
            assertThat(thrown!!.message).doesNotContain("detail")
            source.close()
            waitFor("released after a failed read") { releases(backend) == 1 }
        }
        // 4. an open that fails after the song was taken (a position past the end)
        run {
            val backend = Backend("abcdefgh".toByteArray())
            val (source, plays) = source(backend, graceMs = 50)
            val uri = uriFor(plays)
            assertThrows(IOException::class.java) { source.open(DataSpec(Uri.parse(uri), 100, C.LENGTH_UNSET.toLong())) }
            source.close()
            waitFor("released after a failed open") { releases(backend) == 1 }
        }
    }

    @Test fun `an address that is not ours or not known is an IOException`() {
        val (source, _) = source(Backend(ByteArray(4)))
        assertThrows(IOException::class.java) { source.open(DataSpec(Uri.parse("https://example.org/a.mp3"))) }
        assertThrows(IOException::class.java) { source.open(DataSpec(Uri.parse("stash-mornye://play/unknownhandle"))) }
        source.close()
    }

    @Test fun `a song that cannot be had is said once, and Media3 does not try it again`() {
        val backend = Backend("abcdefgh".toByteArray())
        val (source, plays) = source(backend, graceMs = 50)
        val uri = uriFor(plays)
        source.open(DataSpec(Uri.parse(uri)))
        source.close()
        waitFor("the song is let go") { releases(backend) == 1 }
        backend.gone = """{"failure":"Verification required","trouble":"failed"}"""

        for (address in listOf(uri, "stash-mornye://play/of-an-earlier-run")) {
            val lost = assertThrows(MornyeSongLostException::class.java) { source.open(DataSpec(Uri.parse(address))) }
            source.close()
            assertThat(MornyeSongLostException.isIn(androidx.media3.common.PlaybackException("Source error", lost, 2000))).isTrue()
            assertThat(MornyeSongLostException.isIn(IOException(lost.message))).isTrue()
            val load = androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo(
                androidx.media3.exoplayer.source.LoadEventInfo(1, DataSpec(Uri.parse(address)), 0),
                androidx.media3.exoplayer.source.MediaLoadData(C.DATA_TYPE_MEDIA),
                lost, 1,
            )
            assertThat(androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy().getRetryDelayMsFor(load)).isEqualTo(C.TIME_UNSET)
        }
        assertThat(MornyeSongLostException.isIn(IOException("The Mornye song could not be read"))).isFalse()
        assertThat(MornyeSongLostException.isIn(null)).isFalse()
    }

    @Test fun `a read of nothing is nothing, and an unopened source cannot be read`() {
        val (source, _) = source(Backend(ByteArray(4)))
        assertThat(source.read(ByteArray(4), 0, 0)).isEqualTo(0)
        assertThrows(IOException::class.java) { source.read(ByteArray(4), 0, 4) }
    }

    @Test fun `an interrupted reader stops at once, and the song is let go after the grace`() {
        val backend = Backend("0123456789abcdef".toByteArray()).apply { alwaysTryAgain = true }
        val (source, plays) = source(backend, graceMs = 50)
        val uri = uriFor(plays)
        source.open(DataSpec(Uri.parse(uri)))
        val outcome = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val reader = Thread {
            try {
                source.read(ByteArray(8), 0, 8)
            } catch (e: Throwable) {
                outcome.set(e)
            } finally {
                source.close()
            }
        }
        reader.start()
        Thread.sleep(100)
        reader.interrupt() // what the player does to cancel a load
        reader.join(2_000)
        assertThat(reader.isAlive).isFalse()
        assertThat(outcome.get()).isInstanceOf(java.io.InterruptedIOException::class.java)
        waitFor("the song is let go") { releases(backend) == 1 }
    }

    @Test fun `a failed read says nothing the extension wrote and keeps no cause`() {
        val backend = Backend("0123456789abcdef".toByteArray())
        val (source, plays) = source(backend)
        val uri = uriFor(plays)
        source.open(DataSpec(Uri.parse(uri)))
        backend.failReads = true
        val thrown = assertThrows(IOException::class.java) { source.read(ByteArray(8), 0, 8) }
        assertThat(thrown.cause).isNull()
        assertThat(thrown.message).doesNotContain("extension wrote")
        source.close()
    }

    @Test fun `a download that goes on writing is no stall, however long it takes, and one that stops is`() {
        val backend = Backend("0123456789abcdef".toByteArray()).apply { alwaysTryAgain = true; growing = true }
        val (source, plays) = source(backend, stallMs = 150)
        val uri = uriFor(plays)
        source.open(DataSpec(Uri.parse(uri)))
        val outcome = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val reader = Thread {
            try {
                source.read(ByteArray(8), 0, 8)
            } catch (e: Throwable) {
                outcome.set(e)
            }
        }
        reader.start()
        // Several stall limits go by while bytes keep arriving: still waiting.
        Thread.sleep(600)
        assertThat(reader.isAlive).isTrue()
        assertThat(outcome.get()).isNull()
        // Then the bytes stop: the stall limit applies from there.
        backend.growing = false
        reader.join(3_000)
        assertThat(reader.isAlive).isFalse()
        assertThat(outcome.get()).isInstanceOf(IOException::class.java)
        source.close()
    }
}
