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
    @Test fun `one song's details are asked for by its id, and nothing said of it is null`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["details"] = { args ->
                if (args["id"]!!.jsonPrimitive.content == "gone") """{"track":null}"""
                else """{"track":{"id":"B1","name":"Yellow","artists":"Coldplay","duration_ms":266000,"isrc":"GBAYE0000267"}}"""
            }
        }
        val engine = MornyeEngine(backend, File("/store"), File("/ready"), { "ab".repeat(32) }, "1")
        val song = engine.details("amazon", "B1")!!
        assertThat(song.durationMs).isEqualTo(266_000)
        assertThat(song.isrc).isEqualTo("GBAYE0000267")
        val asked = backend.callsTo("details").single()
        assertThat(asked["key"]!!.jsonPrimitive.content).isEqualTo("amazon")
        assertThat(asked["id"]!!.jsonPrimitive.content).isEqualTo("B1")
        assertThat(engine.details("amazon", "gone")).isNull()
    }

    private val root = File("/data/no_backup/mornye")
    private val hexKey = "ab".repeat(32)

    private fun engine(
        backend: FakeMornyeBackend,
        enabled: Boolean = true,
        ffmpeg: () -> String? = { "/lib/ffmpeg" },
        ffmpegEnv: () -> Map<String, String> = { mapOf("LD_LIBRARY_PATH" to "/libs") },
        key: () -> String = { hexKey },
        keyReplaced: () -> Boolean = { false },
    ) = MornyeEngine(
        backend,
        root,
        readyDir = File("/data/cache/mornye-ready"),
        masterKey = key,
        appVersion = "9.9.9",
        enabled = enabled,
        keyReplaced = keyReplaced,
        ffmpegPath = ffmpeg,
        ffmpegEnv = ffmpegEnv,
        dispatcher = Dispatchers.IO,
        controlDispatcher = Dispatchers.IO,
        waitDispatcher = Dispatchers.IO,
    )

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

    @Test fun `reading bytes goes to the library at the buffer offset`() {
        val backend = FakeMornyeBackend().apply { bytes = byteArrayOf(1, 2, 3, 4, 5) }
        val engine = engine(backend)
        val buffer = ByteArray(10)
        assertThat(engine.readAt("tok", 2, buffer, 4, 6)).isEqualTo(3)
        assertThat(buffer.toList().subList(4, 7)).containsExactly(3.toByte(), 4.toByte(), 5.toByte()).inOrder()
        assertThat(buffer[0]).isEqualTo(0.toByte())
        assertThat(engine.readAt("tok", 5, buffer, 0, 10)).isEqualTo(0)
        assertThat(backend.reads.first()).containsExactly("tok", 2L, 4, 6, MornyeEngine.DEFAULT_READ_WAIT_MS).inOrder()
    }

    @Test fun `a read that is badly asked is an IOException and never reaches the library`() {
        val backend = FakeMornyeBackend().apply { bytes = byteArrayOf(1, 2, 3) }
        val engine = engine(backend)
        val buffer = ByteArray(4)
        assertThrows(IOException::class.java) { engine.readAt("tok", -1, buffer, 0, 4) }
        assertThrows(IOException::class.java) { engine.readAt("tok", 0, buffer, -1, 2) }
        assertThrows(IOException::class.java) { engine.readAt("tok", 0, buffer, 3, 2) }
        assertThrows(IOException::class.java) { engine.readAt("tok", 0, buffer, 0, -2) }
        assertThrows(IOException::class.java) { engine.readAt("broken", 0, buffer, 0, 1) }
        assertThrows(IOException::class.java) { engine.readAt("minus", 0, buffer, 0, 1) }
        assertThat(backend.reads.map { it[0] }).containsExactly("broken", "minus").inOrder()
    }

    @Test fun `a slow download answers try again, which is not the end of the song`() {
        val backend = FakeMornyeBackend()
        val engine = engine(backend)
        val got = engine.readAt("slow", 0, ByteArray(8), 0, 8, waitMs = 50)
        assertThat(got).isEqualTo(MornyeEngine.READ_TRY_AGAIN)
        assertThat(got).isNotEqualTo(0)
        assertThat(backend.reads.single()[4]).isEqualTo(50)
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

    @Test fun `an answer of the wrong shape is a MornyeException, not a crash`() {
        val backend = FakeMornyeBackend()
        val engine = engine(backend)
        for (reply in listOf("{}", """{"installed":5}""", """{"installed":[1,2]}""", """{"installed":null}""")) {
            backend.replies["install"] = { reply }
            assertThat(trouble { engine.install("official", "x") }).isInstanceOf(MornyeTrouble.Failed::class.java)
        }
        backend.replies["access"] = { """{"access":{"kind":"verification","verified":false,"ran_out":true,"missing":[],"ready":false}}""" }
        assertThat(runBlocking { engine.access("jio") }.ranOut).isTrue()
        backend.replies["access"] = { """{"access":{"kind":"verification","verified":false,"missing":[],"ready":false}}""" }
        assertThat(runBlocking { engine.access("jio") }.ranOut).isFalse()
        backend.replies["access"] = { """{"access":"nope"}""" }
        assertThat(trouble { engine.access("jio") }).isInstanceOf(MornyeTrouble.Failed::class.java)
        backend.replies["addRepository"] = { """{"repository":[]}""" }
        assertThat(trouble { engine.addRepository("https://x.test") }).isInstanceOf(MornyeTrouble.Failed::class.java)
        backend.replies["state"] = { """{"installed":[{"key":5,"enabled":"yes","methods":{"a":1},"access":7}],"catalogue":3}""" }
        // Odd values are read as what they can be; nothing throws.
        assertThat(runBlocking { engine.refreshState().installed.single().enabled }).isFalse()
    }

    @Test fun `a build with Mornye off never opens the engine`() {
        val backend = FakeMornyeBackend()
        val engine = engine(backend, enabled = false)
        assertThat(engine.isAvailable).isFalse()
        assertThat(trouble { engine.search("jio", "x") }).isInstanceOf(MornyeTrouble.Failed::class.java)
        assertThat(backend.calls).isEmpty()
    }

    @Test fun `cancelling a wait does not open an engine that was closed`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["status"] = { status(false, false) }
            replies["awaitReady"] = {
                Thread.sleep(40)
                status(false, false)
            }
        }
        val engine = engine(backend)
        val waiting = async(Dispatchers.Default) { engine.awaitPlayable("tok", 60_000) }
        delay(150)
        engine.close()
        val opensBefore = backend.callsTo("open").size
        waiting.cancel()
        val outcome = runCatching { waiting.await() }.exceptionOrNull()
        // The cancel went straight to the library, and the closed engine stayed closed.
        assertThat(outcome).isInstanceOf(CancellationException::class.java)
        assertThat(backend.callsTo("cancel")).isNotEmpty()
        assertThat(backend.callsTo("open")).hasSize(opensBefore)
    }

    /** A library whose `cancel` blows up. */
    private class CancelBreaks : MornyeBackend {
        private val inner = FakeMornyeBackend().apply {
            replies["status"] = { """{"token":"tok","key":"k","id":"i","playable":false,"finished":false}""" }
            replies["awaitReady"] = {
                Thread.sleep(20)
                """{"token":"tok","key":"k","id":"i","playable":false,"finished":false}"""
            }
        }
        override val isAvailable get() = true
        override fun call(method: String, argsJson: String): String =
            if (method == "cancel") throw IllegalStateException("the library is gone") else inner.call(method, argsJson)
        override fun readAt(token: String, offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int, waitMs: Int) = 0
    }

    @Test fun `a library that fails the cancel does not turn the cancellation into something else`() = runBlocking<Unit> {
        val engine = MornyeEngine(
            CancelBreaks(), root, File("/data/cache/r"), { hexKey }, "1",
            dispatcher = Dispatchers.IO, controlDispatcher = Dispatchers.IO,
        )
        val waiting = async(Dispatchers.Default) { engine.awaitPlayable("tok", 60_000) }
        delay(150)
        waiting.cancel()
        val outcome = runCatching { waiting.await() }.exceptionOrNull()
        assertThat(outcome).isInstanceOf(CancellationException::class.java)
    }

    @Test fun `ffmpeg and its environment go to the engine when it opens and again when they change`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply { replies["startDownload"] = { status(false, false) } }
        var path: String? = null
        var libs = emptyMap<String, String>()
        val engine = engine(backend, ffmpeg = { path }, ffmpegEnv = { libs })
        engine.startDownload("jio", "t1")
        // Opened without FFmpeg (the app had not unpacked it yet): nothing to pass on.
        assertThat(backend.callsTo("open").single()["ffmpeg"].toString()).isEqualTo("null")
        assertThat(backend.callsTo("setFfmpeg")).isEmpty()
        path = "/native/libffmpeg.so"
        libs = mapOf("LD_LIBRARY_PATH" to "/a:/b")
        engine.startDownload("jio", "t2")
        engine.startDownload("jio", "t3")
        val given = backend.callsTo("setFfmpeg").single()
        assertThat(given["path"]!!.jsonPrimitive.content).isEqualTo("/native/libffmpeg.so")
        assertThat(given["env"].toString()).contains("/a:/b")
    }

    @Test fun `what an extension wrote is made safe to log`() {
        assertThat(MornyeLog.safe("failed at https://api.example.com/track?token=abcDEF123456 now")).isEqualTo("failed at <url> now")
        assertThat(MornyeLog.safe("Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9 sent")).isEqualTo("Bearer <redacted> sent")
        assertThat(MornyeLog.safe("a\nb\r\tc")).isEqualTo("a b c")
        assertThat(MornyeLog.safe("word ".repeat(100))).hasLength(163)
        // A run that looks like a secret goes, however it is made.
        assertThat(MornyeLog.safe("x".repeat(500))).isEqualTo("<redacted>")
        assertThat(MornyeLog.safe(null)).isEmpty()
        assertThat(MornyeLog.safe(MornyeTrouble.Verify("https://x.test/v?code=1", "go to https://x.test/v?code=1")))
            .isEqualTo("needs verification: go to <url>")
    }

    @Test fun `a Keystore that refuses is a failed call that says nothing of why`() {
        val backend = FakeMornyeBackend()
        val engine = engine(backend, key = { throw IllegalStateException("keystore locked: secret detail") })
        val said = trouble { engine.search("jio", "x") }
        assertThat(said).isEqualTo(MornyeTrouble.Failed("The Mornye key is not available"))
        assertThat(backend.calls).isEmpty()
    }

    @Test fun `a cancelled caller is not turned into a key failure`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend()
        val engine = engine(backend, key = { throw CancellationException("stop") })
        val outcome = runCatching { engine.search("jio", "x") }.exceptionOrNull()
        assertThat(outcome).isInstanceOf(CancellationException::class.java)
        assertThat(outcome).isNotInstanceOf(MornyeException::class.java)
    }

    @Test fun `the engine says when the key was made anew`() = runBlocking<Unit> {
        val fresh = engine(FakeMornyeBackend())
        assertThat(fresh.keyWasReplaced.value).isFalse()
        fresh.refreshState()
        assertThat(fresh.keyWasReplaced.value).isFalse()

        var replaced = false
        val engine = engine(FakeMornyeBackend(), keyReplaced = { replaced })
        assertThat(engine.keyWasReplaced.value).isFalse()
        // Read once the key has been drawn, which is when the engine opens.
        replaced = true
        engine.refreshState()
        assertThat(engine.keyWasReplaced.value).isTrue()
    }

    @Test fun `an answer without what the app needs is a MornyeException`() {
        val backend = FakeMornyeBackend()
        val engine = engine(backend)
        backend.replies["startDownload"] = { """{"key":"jio","id":"t1","playable":false,"finished":false}""" }
        assertThat(trouble { engine.startDownload("jio", "t1") }).isInstanceOf(MornyeTrouble.Failed::class.java)
        backend.replies["search"] = { """{"tracks":[{"name":"No id"}]}""" }
        assertThat(trouble { engine.search("jio", "x") }).isInstanceOf(MornyeTrouble.Failed::class.java)
        backend.replies["install"] = { """{"installed":{"display_name":"No key"}}""" }
        assertThat(trouble { engine.install("official", "x") }).isInstanceOf(MornyeTrouble.Failed::class.java)
    }

    @Test fun `a download says the quality it was made at`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["status"] = { status(true, true, ""","quality":"LOSSLESS","done":true""") }
        }
        assertThat(engine(backend).status("tok").quality).isEqualTo("LOSSLESS")
    }

    @Test fun `waiting for a download never opens the engine`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["status"] = { status(false, false) }
            replies["awaitReady"] = { status(true, false) }
        }
        val got = engine(backend).awaitPlayable("tok", 5_000)
        assertThat(got.playable).isTrue()
        assertThat(backend.callsTo("open")).isEmpty()
    }

    @Test fun `cancelling while a download starts lets the job go and stays a cancellation`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["startDownload"] = {
                Thread.sleep(250)
                status(false, false)
            }
        }
        val engine = engine(backend)
        val starting = async(Dispatchers.Default) { engine.startDownload("jio", "t1") }
        delay(100)
        starting.cancel()
        val outcome = runCatching { starting.await() }.exceptionOrNull()
        assertThat(outcome).isInstanceOf(CancellationException::class.java)
        assertThat(outcome).isNotInstanceOf(MornyeException::class.java)
        // The job that was made is released: nobody holds its token.
        assertThat(backend.callsTo("release").map { it["token"]!!.jsonPrimitive.content }).containsExactly("tok")
    }

    @Test fun `an exception carries only safe words`() {
        val e = MornyeException(MornyeTrouble.Failed("could not reach https://api.example.com/t?token=abcDEF123456 today"))
        assertThat(e.message).isEqualTo("could not reach <url> today")
        // The trouble keeps the words as they were, for a screen that shows them.
        assertThat(e.trouble.message).contains("https://api.example.com")
    }
}
