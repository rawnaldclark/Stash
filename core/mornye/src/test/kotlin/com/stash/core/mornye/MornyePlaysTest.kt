package com.stash.core.mornye

import com.google.common.truth.Truth.assertThat
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test

class MornyePlaysTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val jobs = AtomicInteger()

    @After fun tearDown() {
        scope.cancel()
    }

    private fun status(token: String, playable: Boolean = true, finished: Boolean = false, extra: String = "") =
        """{"token":"$token","key":"jio","id":"t1","playable":$playable,"finished":$finished,"done":${playable && finished},"written":1,"total":9,"codec":"aac"$extra}"""

    /** A library where every download is a new job `jobN`, readable at once. */
    private fun backend() = FakeMornyeBackend().apply {
        replies["startDownload"] = { status("job${jobs.incrementAndGet()}", playable = false) }
        replies["status"] = { args -> status(args["token"]!!.jsonPrimitive.content, finished = true) }
        replies["awaitReady"] = { args -> status(args["token"]!!.jsonPrimitive.content) }
    }

    private fun engine(backend: FakeMornyeBackend) = MornyeEngine(
        backend, File("/store"), File("/ready"), { "ab".repeat(32) }, "1",
        dispatcher = Dispatchers.IO, controlDispatcher = Dispatchers.IO, waitDispatcher = Dispatchers.IO,
    )

    /** Songs that are not ready in time do not go on here, as on mobile data, unless a test says so ([unhurried]). */
    private fun plays(backend: FakeMornyeBackend, pendingMs: Long = 60_000, graceMs: Long = 60_000, kept: Int = 128) =
        MornyePlays(engine(backend), scope, pendingMs, graceMs, kept, mayFinish = { false })

    private fun unhurried(backend: FakeMornyeBackend, lateMs: Long = 60_000) =
        MornyePlays(engine(backend), scope, 60_000, 60_000, runningCheckMs = 20, mayFinish = { true }, lateMs = lateMs)

    /** A library whose songs can be read only once [ready] is set. */
    private fun slowBackend(ready: java.util.concurrent.atomic.AtomicBoolean) = backend().apply {
        fun now(token: String) = status(token, playable = ready.get(), finished = ready.get())
        replies["status"] = { args -> now(args["token"]!!.jsonPrimitive.content) }
        replies["awaitReady"] = { args -> Thread.sleep(10); now(args["token"]!!.jsonPrimitive.content) }
    }

    private fun released(backend: FakeMornyeBackend) = backend.callsTo("release").map { it["token"]!!.jsonPrimitive.content }

    private suspend fun waitFor(what: String, check: () -> Boolean) {
        repeat(200) {
            if (check()) return
            delay(10)
        }
        error("never: $what")
    }

    @Test fun `a prepared song has a handle and an address the player can open`() = runBlocking<Unit> {
        val prepared = plays(backend()).prepare("jio", "t1", null, 5_000)
        assertThat(prepared.uri).isEqualTo("stash-mornye://play/${prepared.handle}")
        assertThat(MornyePlays.handleOf(prepared.uri)).isEqualTo(prepared.handle)
        assertThat(MornyePlays.handleOf("https://x.test/a")).isNull()
        assertThat(prepared.download.codec).isEqualTo("aac")
    }

    @Test fun `a song made and never played lets its job go`() = runBlocking<Unit> {
        val backend = backend()
        plays(backend, pendingMs = 80).prepare("jio", "t1", null, 5_000)
        waitFor("the pending job is let go") { released(backend) == listOf("job1") }
    }

    @Test fun `a lease keeps the job, and the last one closing lets it go after the grace`() = runBlocking<Unit> {
        val backend = backend()
        val plays = plays(backend, pendingMs = 60_000, graceMs = 100)
        val prepared = plays.prepare("jio", "t1", null, 5_000)
        val one = plays.open(prepared.handle)
        val two = plays.open(prepared.handle)
        assertThat(one.token).isEqualTo("job1")
        one.close()
        delay(300)
        assertThat(released(backend)).isEmpty() // another lease is still out
        two.close()
        two.close() // closing twice changes nothing
        waitFor("the job goes after the grace") { released(backend) == listOf("job1") }
        assertThat(released(backend)).hasSize(1)
    }

    @Test fun `opening again after the job went starts it again, and the URL still works`() = runBlocking<Unit> {
        val backend = backend()
        val plays = plays(backend, pendingMs = 60, graceMs = 60)
        val prepared = plays.prepare("jio", "t1", "LOSSLESS", 5_000)
        waitFor("pending expires") { released(backend) == listOf("job1") }
        val lease = plays.open(prepared.handle)
        assertThat(lease.token).isEqualTo("job2")
        val starts = backend.callsTo("startDownload")
        assertThat(starts).hasSize(2)
        assertThat(starts[1]["quality"]!!.jsonPrimitive.content).isEqualTo("LOSSLESS")
        lease.close()
    }

    /** What `state` answers while the extension [key] is verified, or has to be again. */
    private fun stateOf(key: String, ready: Boolean) = STATE_WITH_ONE.replace(""""key":"jio"""", """"key":"$key"""")
        .replace(""""access":{"kind":"none","verified":true,"missing":[],"ready":true}""", """"access":{"kind":"verification","verified":$ready,"missing":[],"ready":$ready}""")

    @Test fun `a kept song whose extension has to be verified again is not asked for twice, and is asked as soon as it is`() = runBlocking<Unit> {
        // Tidal's words the engine takes for a verification; Amazon Music's it passes on as a plain failure, and so does a
        // gateway that was asked too often (Pixel 5, 12-29: two songs skipped after 30 s of silence).
        val words = listOf(
            "tidal" to """"failure":"Tidal needs verification","trouble":"verify","url":null""",
            "amazon" to """"failure":"Verification required","trouble":"failed"""",
            "amazon" to """"failure":"Signed-session bootstrap returned HTTP 429","trouble":"failed"""",
        )
        for ((key, said) in words) {
            val verified = java.util.concurrent.atomic.AtomicBoolean(true)
            val backend = backend().apply {
                replies["state"] = { stateOf(key, verified.get()) }
                val start = replies["startDownload"]!!
                replies["startDownload"] = { args -> if (verified.get()) start(args) else "{$said}" }
            }
            val engine = engine(backend)
            val plays = MornyePlays(engine, scope, 60, 60, mayFinish = { false })
            val kept = plays.prepare(key, "t1", null, 5_000)
            waitFor("its job is let go") { released(backend).size == 1 }
            verified.set(false)

            val asked = backend.callsTo("startDownload").size
            val lost = runCatching { plays.open(kept.handle) }.exceptionOrNull()
            assertThat(lost).isInstanceOf(MornyeException::class.java)
            // The extension is known to wait for its page now, so it leaves the sources.
            assertThat(engine.installed.value.single().access.ready).isFalse()
            // What looks for the song next hears the same at once: the extension is not asked again.
            val again = runCatching { plays.prepare(key, "t1", null, 5_000) }.exceptionOrNull()
            assertThat((again as MornyeException).trouble).isEqualTo((lost as MornyeException).trouble)
            assertThat(backend.callsTo("startDownload")).hasSize(asked + 1)

            // Its page is passed: the song is asked for at once.
            verified.set(true)
            engine.refreshState()
            assertThat(plays.prepare(key, "t1", null, 5_000).handle).isNotEqualTo(kept.handle)
        }
    }

    @Test fun `after a kept song could not be opened, others have little time for a moment, and the song is asked for again later`() = runBlocking<Unit> {
        val now = AtomicLong(0)
        val down = java.util.concurrent.atomic.AtomicBoolean(false)
        val ready = java.util.concurrent.atomic.AtomicBoolean(true)
        val backend = slowBackend(ready).apply {
            replies["state"] = { stateOf("tidal", ready = true) }
            val start = replies["startDownload"]!!
            replies["startDownload"] = { args -> if (down.get()) """{"failure":"HTTP 503","trouble":"failed"}""" else start(args) }
        }
        val plays = MornyePlays(engine(backend), scope, 60, 60, mayFinish = { false }, nanoTime = now::get)
        val kept = plays.prepare("tidal", "t1", null, 5_000)
        waitFor("its job is let go") { released(backend).size == 1 }
        down.set(true)
        runCatching { plays.open(kept.handle) }
        down.set(false)

        // One that fills in and is not on the phone yet is not waited for long; without that it would be waited for a minute.
        ready.set(false)
        val began = System.nanoTime()
        assertThat(runCatching { plays.prepare("amazon", "a1", null, 60_000) }.exceptionOrNull()).isNotNull()
        assertThat((System.nanoTime() - began) / 1_000_000).isLessThan(20_000)
        // One that is there plays.
        ready.set(true)
        plays.prepare("amazon", "a2", null, 60_000)

        // The song itself: not within the song that plays now, and then it is.
        now.set(MornyePlays.LOST_FOR_NS - 1)
        assertThat(runCatching { plays.prepare("tidal", "t1", null, 5_000) }.exceptionOrNull()).isInstanceOf(MornyeException::class.java)
        now.set(MornyePlays.LOST_FOR_NS)
        plays.prepare("tidal", "t1", null, 5_000)
    }

    @Test fun `a handle that is not known is an IOException`() {
        assertThrows(IOException::class.java) { runBlocking { plays(backend()).open("nope") } }
    }

    @Test fun `a song that fails to download lets its job go and says why`() = runBlocking<Unit> {
        val backend = backend().apply {
            replies["status"] = { args ->
                status(args["token"]!!.jsonPrimitive.content, playable = false, finished = true, extra = ""","failure":"gone","trouble":"unavailable"""")
            }
        }
        val thrown = runCatching { plays(backend).prepare("jio", "t1", null, 5_000) }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(MornyeException::class.java)
        assertThat((thrown as MornyeException).trouble).isEqualTo(MornyeTrouble.Unavailable("gone"))
        assertThat(released(backend)).containsExactly("job1")
    }

    @Test fun `a song that is still not readable at the deadline is let go`() = runBlocking<Unit> {
        val backend = backend().apply {
            replies["status"] = { args -> status(args["token"]!!.jsonPrimitive.content, playable = false) }
            replies["awaitReady"] = { args -> Thread.sleep(20); status(args["token"]!!.jsonPrimitive.content, playable = false) }
        }
        val thrown = runCatching { plays(backend).prepare("jio", "t1", null, 100) }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(MornyeException::class.java)
        assertThat(released(backend)).containsExactly("job1")
    }

    @Test fun `a song not ready in time goes on coming in, and the next ask takes over where it is`() = runBlocking<Unit> {
        val ready = java.util.concurrent.atomic.AtomicBoolean(false)
        val backend = slowBackend(ready)
        val plays = unhurried(backend)
        assertThat(runCatching { plays.prepare("apple", "t1", "ALAC", 60) }.exceptionOrNull()).isInstanceOf(MornyeNotReadyYet::class.java)
        assertThat(released(backend)).isEmpty()

        // Asked again and still not there: it took too long now, and goes on all the same.
        assertThat(runCatching { plays.prepare("apple", "t1", "ALAC", 60) }.exceptionOrNull()).isInstanceOf(MornyeException::class.java)
        assertThat(released(backend)).isEmpty()

        // A look-ahead that gives up on its second ask does not stop it either.
        val asking = async(Dispatchers.Default) { plays.prepare("apple", "t1", "ALAC", 60_000) }
        delay(100)
        asking.cancel()
        runCatching { asking.await() }
        assertThat(backend.callsTo("cancel")).isEmpty()
        assertThat(released(backend)).isEmpty()

        ready.set(true)
        val prepared = plays.prepare("apple", "t1", "ALAC", 5_000)
        assertThat(plays.open(prepared.handle).token).isEqualTo("job1")
        assertThat(backend.callsTo("startDownload")).hasSize(1)
    }

    @Test fun `a song that came whole meanwhile is let go, and stays in the ready cache for its next ask`() = runBlocking<Unit> {
        val ready = java.util.concurrent.atomic.AtomicBoolean(false)
        val backend = slowBackend(ready)
        val plays = unhurried(backend)
        runCatching { plays.prepare("apple", "t1", "ALAC", 60) }
        ready.set(true)
        waitFor("the finished song's job is let go") { released(backend) == listOf("job1") }
        assertThat(plays.prepare("apple", "t1", "ALAC", 5_000).download.playable).isTrue()
        assertThat(backend.callsTo("startDownload")).hasSize(2) // the engine answers it from its cache
    }

    @Test fun `an extension has one such song at a time, and a hung one is let go`() = runBlocking<Unit> {
        val backend = slowBackend(java.util.concurrent.atomic.AtomicBoolean(false))
        val plays = unhurried(backend, lateMs = 400)
        assertThat(runCatching { plays.prepare("apple", "t1", null, 60) }.exceptionOrNull()).isInstanceOf(MornyeNotReadyYet::class.java)
        // Another song of an extension that hangs is its fault, and is let go at once.
        assertThat(runCatching { plays.prepare("apple", "t2", null, 60) }.exceptionOrNull()).isInstanceOf(MornyeException::class.java)
        assertThat(released(backend)).containsExactly("job2")
        // Another extension has its own.
        assertThat(runCatching { plays.prepare("tidal", "t1", null, 60) }.exceptionOrNull()).isInstanceOf(MornyeNotReadyYet::class.java)
        waitFor("the hung songs are let go in the end") { released(backend).containsAll(listOf("job1", "job3")) }
    }

    /** As [slowBackend], but every look at a song finds more of it, by [more] ("written" or "percent"). */
    private fun movingBackend(more: String) = slowBackend(java.util.concurrent.atomic.AtomicBoolean(false)).apply {
        val looks = java.util.concurrent.atomic.AtomicInteger()
        val told = { args: kotlinx.serialization.json.JsonObject ->
            val token = args["token"]!!.jsonPrimitive.content
            """{"token":"$token","key":"tidal","id":"t1","playable":false,"finished":false,"done":false,"$more":${looks.incrementAndGet()}}"""
        }
        replies["status"] = told
        replies["awaitReady"] = told
    }

    @Test fun `a song that is only slow is no failure, whether or not it may go on, and one that stands still is`() = runBlocking<Unit> {
        // In bytes, or in pieces (Tidal's extension says only how far along it is).
        for (more in listOf("written", "percent")) {
            val backend = movingBackend(more)
            assertThat(runCatching { plays(backend).prepare("tidal", "t1", null, 60) }.exceptionOrNull()).isInstanceOf(MornyeNotReadyYet::class.java)
            assertThat(released(backend)).hasSize(1)
        }

        // The next song of an album while the one before it is still coming in: let go, and no failure either.
        val backend = movingBackend("percent")
        val plays = unhurried(backend)
        assertThat(runCatching { plays.prepare("tidal", "t1", null, 60) }.exceptionOrNull()).isInstanceOf(MornyeNotReadyYet::class.java)
        assertThat(released(backend)).isEmpty()
        assertThat(runCatching { plays.prepare("tidal", "t2", null, 60) }.exceptionOrNull()).isInstanceOf(MornyeNotReadyYet::class.java)
        assertThat(released(backend)).hasSize(1)

        val still = slowBackend(java.util.concurrent.atomic.AtomicBoolean(false))
        assertThat(runCatching { plays(still).prepare("tidal", "t1", null, 60) }.exceptionOrNull()).isInstanceOf(MornyeException::class.java)
    }

    @Test fun `on mobile data a song not ready in time is let go`() = runBlocking<Unit> {
        val backend = slowBackend(java.util.concurrent.atomic.AtomicBoolean(false))
        assertThat(runCatching { plays(backend).prepare("apple", "t1", null, 60) }.exceptionOrNull()).isInstanceOf(MornyeException::class.java)
        assertThat(released(backend)).containsExactly("job1")
    }

    @Test fun `a song that failed while nobody waited for it is started anew`() = runBlocking<Unit> {
        val failed = java.util.concurrent.atomic.AtomicBoolean(false)
        val backend = slowBackend(java.util.concurrent.atomic.AtomicBoolean(false)).apply {
            val waiting = replies["status"]!!
            replies["status"] = { args ->
                val token = args["token"]!!.jsonPrimitive.content
                when {
                    token != "job1" -> status(token, finished = true)
                    failed.get() -> status(token, playable = false, finished = true, extra = ""","failure":"cut off","trouble":"failed"""")
                    else -> waiting(args)
                }
            }
        }
        // Looked at rarely, so the next ask finds it failed before the watch does.
        val plays = MornyePlays(engine(backend), scope, 60_000, 60_000, runningCheckMs = 30_000, mayFinish = { true })
        runCatching { plays.prepare("apple", "t1", null, 60) }
        failed.set(true)
        val prepared = plays.prepare("apple", "t1", null, 5_000)
        assertThat(plays.open(prepared.handle).token).isEqualTo("job2")
        assertThat(released(backend)).containsExactly("job1")
    }

    @Test fun `a caller cancelled while a song is prepared leaves nothing pinned`() = runBlocking<Unit> {
        val backend = backend().apply {
            replies["status"] = { args -> status(args["token"]!!.jsonPrimitive.content, playable = false) }
            replies["awaitReady"] = { args -> Thread.sleep(20); status(args["token"]!!.jsonPrimitive.content, playable = false) }
        }
        val plays = plays(backend)
        val preparing = async(Dispatchers.Default) { plays.prepare("jio", "t1", null, 60_000) }
        delay(150)
        preparing.cancel()
        val outcome = runCatching { preparing.await() }.exceptionOrNull()
        assertThat(outcome).isInstanceOf(CancellationException::class.java)
        waitFor("the job is let go") { "job1" in released(backend) }
    }

    @Test fun `the oldest songs nobody holds are forgotten past the limit and their jobs let go`() = runBlocking<Unit> {
        val backend = backend()
        val plays = plays(backend, kept = 2)
        val first = plays.prepare("jio", "a", null, 5_000)
        val held = plays.open(first.handle)
        plays.prepare("jio", "b", null, 5_000)
        plays.prepare("jio", "c", null, 5_000)
        // The held song stays; the idle one that was oldest goes.
        assertThat(released(backend)).containsExactly("job2")
        held.close()
        assertThat(plays.open(first.handle).token).isEqualTo("job1")
    }

    @Test fun `releasing everything lets every job go`() = runBlocking<Unit> {
        val backend = backend()
        val plays = plays(backend)
        plays.prepare("jio", "a", null, 5_000)
        plays.prepare("jio", "b", null, 5_000)
        plays.releaseAll()
        assertThat(released(backend)).containsExactly("job1", "job2")
    }

    @Test fun `opening one song lets go of the songs prepared and never played, but the newest`() = runBlocking<Unit> {
        val backend = backend()
        val plays = plays(backend)
        val played = plays.prepare("jio", "a", null, 5_000)   // job1
        plays.prepare("jio", "b", null, 5_000)                // job2 skipped
        plays.prepare("jio", "c", null, 5_000)                // job3 skipped
        plays.prepare("jio", "d", null, 5_000)                // job4 the newest look-ahead
        val lease = plays.open(played.handle)
        assertThat(released(backend)).containsExactly("job2", "job3")
        lease.close()
    }

    @Test fun `a look-ahead still downloading after its pending time is left to finish, then let go`() = runBlocking<Unit> {
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val backend = backend().apply {
            replies["status"] = { args -> status(args["token"]!!.jsonPrimitive.content, finished = !running.get()) }
        }
        val plays = MornyePlays(engine(backend), scope, pendingMs = 50, graceMs = 60_000, runningCheckMs = 30)
        plays.prepare("jio", "a", null, 5_000)
        delay(300)
        assertThat(released(backend)).isEmpty()
        running.set(false)
        waitFor("the finished look-ahead is let go") { released(backend) == listOf("job1") }
    }

    @Test fun `a read that failed lets the job go and the next open starts the song again`() = runBlocking<Unit> {
        val backend = backend()
        val plays = plays(backend)
        val prepared = plays.prepare("jio", "a", null, 5_000)
        val lease = plays.open(prepared.handle)
        lease.failed()
        lease.close()
        waitFor("the dead job is let go") { released(backend) == listOf("job1") }
        val again = plays.open(prepared.handle)
        assertThat(again.token).isEqualTo("job2")
        again.close()
    }

    @Test fun `a read that failed drops the job at once, so the very next open is not handed it`() = runBlocking<Unit> {
        val backend = backend()
        val plays = plays(backend)
        val prepared = plays.prepare("jio", "a", null, 5_000)
        val lease = plays.open(prepared.handle)
        lease.failed()
        // No waiting between the failure and the next open.
        val again = plays.open(prepared.handle)
        assertThat(again.token).isEqualTo("job2")
        again.close()
        lease.close()
    }

    @Test fun `making room never waits behind a song an open is busy with`() = runBlocking<Unit> {
        val backend = backend().apply {
            // The reopened job ("job2") takes a while to become readable.
            replies["status"] = { args ->
                val token = args["token"]!!.jsonPrimitive.content
                if (token == "job2") Thread.sleep(900)
                status(token, finished = true)
            }
        }
        val plays = MornyePlays(engine(backend), scope, pendingMs = 50, graceMs = 60_000, songsKept = 1)
        val a = plays.prepare("jio", "a", null, 5_000)
        waitFor("a's pending job is let go") { released(backend) == listOf("job1") }
        val reopening = scope.async { plays.open(a.handle, waitMs = 5_000) }
        delay(150) // the open now holds a's lock, waiting for its job
        val startedAt = System.nanoTime()
        plays.prepare("jio", "b", null, 5_000) // would evict a, which is busy: skipped, not waited for
        val tookMs = (System.nanoTime() - startedAt) / 1_000_000
        assertThat(tookMs).isLessThan(600)
        reopening.await().close()
    }

    @Test fun `open racing a failed read always hands the lease a token it decided on`() = runBlocking<Unit> {
        val backend = backend()
        val plays = plays(backend)
        val prepared = plays.prepare("jio", "a", null, 5_000)
        repeat(100) {
            val first = plays.open(prepared.handle)
            val failing = scope.async { first.failed() }
            val opening = scope.async { plays.open(prepared.handle) }
            failing.await()
            val second = opening.await()
            assertThat(second.token).isNotEmpty()
            second.close()
            first.close()
        }
    }

    @Test fun `a finished song of a play is found in the cache for keeping, at its real quality, and only there`() = runBlocking<Unit> {
        val dir = java.nio.file.Files.createTempDirectory("plays-ready").toFile()
        try {
            val cached = File(dir, "a.flac").apply { writeText("x") }
            val outside = File.createTempFile("outside", ".flac").apply { writeText("x") }
            var file: File = cached
            var realQuality = "FLAC_16"
            val backend = backend().apply {
                replies["status"] = { args ->
                    status(args["token"]!!.jsonPrimitive.content, finished = true, extra = ""","file":"${file.path.replace("\\", "\\\\")}","quality":"$realQuality"""")
                }
            }
            val engine = MornyeEngine(
                backend, File("/store"), dir, { "ab".repeat(32) }, "1",
                dispatcher = Dispatchers.IO, controlDispatcher = Dispatchers.IO, waitDispatcher = Dispatchers.IO,
            )
            val plays = MornyePlays(engine, scope, 60_000, 60_000, 128)
            plays.prepare("jio", "t1", "FLAC_16", 5_000)
            assertThat(plays.cachedSong("jio", "t1", "FLAC_16")?.download?.file).isEqualTo(cached.path)
            assertThat(plays.cachedSong("jio", "t1", "OTHER")).isNull() // another quality is another file
            assertThat(plays.cachedSong("jio", "t1", null)).isNull() // no quality named: cannot tell what it is
            assertThat(plays.cachedSong("jio", "t2", "FLAC_16")).isNull()
            // The cache is keyed by song: the file's own quality is what counts, not what the play asked for.
            realQuality = "MP3_320"
            assertThat(plays.cachedSong("jio", "t1", "FLAC_16")).isNull()
            realQuality = "FLAC_16"
            file = outside // a file outside the song cache is never offered
            assertThat(plays.cachedSong("jio", "t1", "FLAC_16")).isNull()
            outside.delete()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `a song let go of is asked for again from the cache for keeping, and that job is let go once it was copied`() = runBlocking<Unit> {
        val dir = java.nio.file.Files.createTempDirectory("plays-ready2").toFile()
        try {
            val cached = File(dir, "a.flac").apply { writeText("x") }
            val backend = backend().apply {
                // A job answers from the cache at once, whole.
                replies["startDownload"] = { status("job${jobs.incrementAndGet()}", playable = true, finished = true, extra = ""","file":"${cached.path.replace("\\", "\\\\")}","quality":"FLAC_16"""") }
                replies["status"] = { args -> status(args["token"]!!.jsonPrimitive.content, finished = false, playable = false) } // the first job is gone
            }
            val engine = MornyeEngine(
                backend, File("/store"), dir, { "ab".repeat(32) }, "1",
                dispatcher = Dispatchers.IO, controlDispatcher = Dispatchers.IO, waitDispatcher = Dispatchers.IO,
            )
            val plays = MornyePlays(engine, scope, 60_000, 60_000, 128)
            plays.prepare("jio", "t1", "FLAC_16", 5_000)
            val song = plays.cachedSong("jio", "t1", "FLAC_16")!!
            assertThat(song.download.file).isEqualTo(cached.path)
            assertThat(released(backend)).doesNotContain(song.download.token)
            song.release()
            assertThat(released(backend)).contains(song.download.token)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `a play being started counts as busy before its download is readable`() = runBlocking<Unit> {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val backend = backend().apply {
            replies["awaitReady"] = { args -> runBlocking { gate.await() }; status(args["token"]!!.jsonPrimitive.content) }
        }
        val plays = plays(backend)
        assertThat(plays.isBusy()).isFalse()
        val preparing = scope.async { plays.prepare("jio", "t1", null, 5_000) }
        waitFor("the play is being started") { plays.isBusy() }
        gate.complete(Unit)
        preparing.await()
        assertThat(plays.isBusy()).isTrue() // a song prepared a moment ago still counts
    }

    @Test fun `a play that fails to start leaves nothing counted as busy`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["startDownload"] = { """{"failure":"gone","trouble":"unavailable"}""" }
        }
        val plays = plays(backend)
        runCatching { plays.prepare("jio", "t1", null, 1_000) }
        assertThat(plays.isBusy()).isFalse()
    }
}
