package com.stash.core.mornye

import com.google.common.truth.Truth.assertThat
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertThrows
import org.junit.Test

class MornyeEngineTest {
    private val root = File("/data/no_backup/mornye")
    private val hexKey = "ab".repeat(32)

    private fun engine(backend: FakeMornyeBackend) =
        MornyeEngine(backend, root, masterKey = { hexKey }, appVersion = "9.9.9", ffmpegPath = { "/lib/ffmpeg" }, dispatcher = Dispatchers.IO)

    private fun failure(kind: String, words: String, extra: String = "") =
        """{"failure":"$words","trouble":"$kind"$extra}"""

    private fun trouble(block: suspend () -> Unit): MornyeTrouble = runBlocking {
        try {
            block()
            error("expected a MornyeException")
        } catch (e: MornyeException) {
            e.trouble
        }
    }

    @Test fun `it opens once, with the folder, the key, the version and ffmpeg`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply { replies["state"] = { STATE_WITH_ONE } }
        val engine = engine(backend)
        engine.search("jio", "a")
        engine.search("jio", "b")
        val opens = backend.callsTo("open")
        assertThat(opens).hasSize(1)
        assertThat(opens[0]["root"]!!.jsonPrimitive.content).isEqualTo(root.path)
        assertThat(opens[0]["masterKey"]!!.jsonPrimitive.content).isEqualTo(hexKey)
        assertThat(opens[0]["appVersion"]!!.jsonPrimitive.content).isEqualTo("9.9.9")
        assertThat(opens[0]["ffmpeg"]!!.jsonPrimitive.content).isEqualTo("/lib/ffmpeg")
    }

    @Test fun `opening reads what is installed`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply { replies["state"] = { STATE_WITH_ONE } }
        val engine = engine(backend)
        val state = engine.refreshState()
        assertThat(engine.installed.value.map { it.key }).containsExactly("jio")
        val jio = state.installed.single()
        assertThat(jio.displayName).isEqualTo("JioSaavn")
        assertThat(jio.access.ready).isTrue()
        assertThat(jio.repository).isEqualTo("official")
        assertThat(state.catalogue.single().id).isEqualTo("qobuz")
        assertThat(state.catalogue.single().installed).isNull()
        assertThat(state.repositories.single().official).isTrue()
    }

    @Test fun `a library that is not there fails to open and says so`() {
        val backend = FakeMornyeBackend(isAvailable = false).apply {
            replies["open"] = { failure("failed", "Mornye is not available on this build") }
        }
        val engine = engine(backend)
        assertThat(engine.isAvailable).isFalse()
        val said = trouble { engine.refreshState() }
        assertThat(said).isInstanceOf(MornyeTrouble.Failed::class.java)
        assertThat(engine.installed.value).isEmpty()
    }

    @Test fun `every kind of trouble comes through as its own type`() {
        val backend = FakeMornyeBackend()
        val engine = engine(backend)
        val cases = mapOf(
            failure("failed", "boom") to MornyeTrouble.Failed("boom"),
            failure("unavailable", "gone") to MornyeTrouble.Unavailable("gone"),
            failure("rate_limited", "slow", ""","seconds":30""") to MornyeTrouble.RateLimited(30, "slow"),
            failure("verify", "pass it", ""","url":"https://x.test/v"""") to MornyeTrouble.Verify("https://x.test/v", "pass it"),
            failure("verify", "pass it") to MornyeTrouble.Verify(null, "pass it"),
            failure("missing", "off") to MornyeTrouble.Missing("off"),
        )
        for ((reply, expected) in cases) {
            backend.replies["search"] = { reply }
            assertThat(trouble { engine.search("jio", "x") }).isEqualTo(expected)
        }
    }

    @Test fun `an answer that is not JSON is a failure, not a crash`() {
        val backend = FakeMornyeBackend().apply { replies["search"] = { "not json" } }
        assertThat(trouble { engine(backend).search("jio", "x") }).isInstanceOf(MornyeTrouble.Failed::class.java)
    }

    @Test fun `songs are read with what the extension said of them`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["search"] = {
                """{"tracks":[{"id":"t1","name":"Kesariya","artists":"Arijit Singh","album":"Brahmastra","duration_ms":268000,
                "isrc":"INX","track_number":3,"disc_number":1,"year":"2022","quality":"320","codec":"AAC","bit_depth":null,
                "sample_rate":44100,"artwork":"https://x/a.jpg","atmos":false}]}"""
            }
        }
        val song = engine(backend).search("jio", "kesariya", limit = 5).single()
        assertThat(song.id).isEqualTo("t1")
        assertThat(song.artists).isEqualTo("Arijit Singh")
        assertThat(song.durationMs).isEqualTo(268000L)
        assertThat(song.bitDepth).isNull()
        assertThat(song.sampleRate).isEqualTo(44100)
        assertThat(backend.callsTo("search").single()["limit"]!!.jsonPrimitive.content).isEqualTo("5")
    }

    private fun status(playable: Boolean, finished: Boolean, extra: String = "") =
        """{"token":"tok","key":"jio","id":"t1","stage":"first_byte","percent":12.5,"playable":$playable,
        "finished":$finished,"done":${playable && finished},"written":10$extra}"""

    @Test fun `a download is waited for until it can be read`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend()
        var asked = 0
        backend.replies["status"] = { status(false, false) }
        backend.replies["awaitReady"] = {
            asked++
            if (asked < 3) status(false, false) else status(true, false, ""","codec":"flac","total":99,"content_type":"audio/flac"""")
        }
        val got = engine(backend).awaitPlayable("tok", timeoutMs = 10_000)
        assertThat(got.playable).isTrue()
        assertThat(got.codec).isEqualTo("flac")
        assertThat(got.total).isEqualTo(99L)
        assertThat(got.percent).isEqualTo(12.5)
        assertThat(asked).isEqualTo(3)
    }

    @Test fun `a download that failed throws its trouble`() {
        val backend = FakeMornyeBackend().apply {
            replies["status"] = {
                status(false, true, ""","failure":"limited","trouble":"rate_limited","seconds":9""")
            }
        }
        assertThat(trouble { engine(backend).awaitPlayable("tok", 1_000) }).isEqualTo(MornyeTrouble.RateLimited(9, "limited"))
    }

    @Test fun `waiting past the deadline gives the last status, not an error`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["status"] = { status(false, false) }
            replies["awaitReady"] = { Thread.sleep(30); status(false, false) }
        }
        val got = engine(backend).awaitPlayable("tok", timeoutMs = 100)
        assertThat(got.playable).isFalse()
        assertThat(got.finished).isFalse()
    }

    @Test fun `cancelling a wait cancels the download and stays a cancellation`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["status"] = { status(false, false) }
            replies["awaitReady"] = { Thread.sleep(20); status(false, false) }
        }
        val engine = engine(backend)
        val waiting = async(Dispatchers.Default, start = CoroutineStart.DEFAULT) { engine.awaitPlayable("tok", 60_000) }
        delay(150)
        waiting.cancel()
        val outcome = runCatching { waiting.await() }.exceptionOrNull()
        assertThat(outcome).isInstanceOf(CancellationException::class.java)
        assertThat(outcome).isNotInstanceOf(MornyeException::class.java)
        assertThat(backend.callsTo("cancel").map { it["token"]!!.jsonPrimitive.content }).containsExactly("tok")
    }

    @Test fun `a download is asked for with its quality and what it is for`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply { replies["startDownload"] = { status(false, false) } }
        val started = engine(backend).startDownload("jio", "t1", quality = "LOSSLESS", forPlayback = false)
        assertThat(started.token).isEqualTo("tok")
        val args = backend.callsTo("startDownload").single()
        assertThat(args["quality"]!!.jsonPrimitive.content).isEqualTo("LOSSLESS")
        assertThat(args["forPlayback"]!!.jsonPrimitive.content).isEqualTo("false")
    }

    @Test fun `reading bytes goes to the library and its errors are IOExceptions`() {
        val backend = FakeMornyeBackend().apply { bytes = byteArrayOf(1, 2, 3, 4, 5) }
        val engine = engine(backend)
        val buffer = ByteArray(10)
        assertThat(engine.readAt("tok", 2, buffer, 10)).isEqualTo(3)
        assertThat(buffer.take(3)).containsExactly(3.toByte(), 4.toByte(), 5.toByte()).inOrder()
        assertThat(engine.readAt("tok", 5, buffer, 10)).isEqualTo(0)
        assertThrows(IOException::class.java) { engine.readAt("broken", 0, buffer, 1) }
    }

    @Test fun `installing re-reads what is installed`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["state"] = { STATE_WITH_ONE }
            replies["install"] = { """{"installed":{"key":"jio","display_name":"JioSaavn","enabled":true}}""" }
        }
        val engine = engine(backend)
        val installed = engine.install("official", "jio")
        assertThat(installed.key).isEqualTo("jio")
        assertThat(engine.installed.value.map { it.key }).containsExactly("jio")
    }

    @Test fun `closing lets the engine open again on the next call`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend()
        val engine = engine(backend)
        engine.search("jio", "a")
        engine.close()
        engine.search("jio", "b")
        assertThat(backend.callsTo("open")).hasSize(2)
        assertThat(backend.callsTo("close")).hasSize(1)
    }
}
