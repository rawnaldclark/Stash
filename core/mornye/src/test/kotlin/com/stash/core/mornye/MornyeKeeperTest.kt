package com.stash.core.mornye

import com.google.common.truth.Truth.assertThat
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Keeping a song from an extension: the file is moved out of the engine's work folder, never out of the song cache. */
class MornyeKeeperTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var work: File
    private lateinit var ready: File
    private val jobs = AtomicInteger()

    @Before fun setUp() {
        work = tmp.newFolder("work")
        ready = tmp.newFolder("mornye-ready")
    }

    @After fun tearDown() = Unit

    private fun status(token: String, finished: Boolean, file: File?, stage: String = "downloading", written: Long = 1, failure: String = "") =
        """{"token":"$token","key":"jio","id":"t1","stage":"$stage","playable":$finished,"finished":$finished,"done":$finished,"written":$written,"total":9,
        "codec":"flac","quality":"FLAC_16"${if (file != null) ""","file":${quoted(file)}""" else ""}$failure}"""

    private fun quoted(file: File) = "\"" + file.path.replace("\\", "\\\\") + "\""

    /** A library where every kept song is a job whose file is made when the job is asked about. */
    private fun backend(songFile: () -> File, finishedAfter: Int = 2) = FakeMornyeBackend().apply {
        replies["startDownload"] = { status("job${jobs.incrementAndGet()}", finished = false, file = null) }
        val asked = AtomicInteger()
        replies["status"] = { args ->
            val token = args["token"]!!.jsonPrimitive.content
            if (asked.incrementAndGet() >= finishedAfter) status(token, finished = true, file = songFile()) else status(token, false, null, written = asked.get().toLong())
        }
    }

    private fun engine(backend: FakeMornyeBackend) = MornyeEngine(
        backend, File("/store"), ready, { "ab".repeat(32) }, "1",
        dispatcher = Dispatchers.IO, controlDispatcher = Dispatchers.IO, waitDispatcher = Dispatchers.IO,
    )

    private fun made(dir: File, name: String = "song.flac", text: String = "fLaC-bytes") = File(dir, name).apply { writeText(text) }

    private fun released(backend: FakeMornyeBackend) = backend.callsTo("release").map { it["token"]!!.jsonPrimitive.content }

    @Test fun `a kept song is asked for as a file of its own, at the quality given, and moved to where it is wanted`() = runBlocking<Unit> {
        val song = made(work)
        val backend = backend({ song })
        val destination = File(tmp.newFolder("temp"), "lossless_1.flac")
        val kept = MornyeKeeper(engine(backend), pollMs = 5).keep("jio", "t1", "FLAC_16", destination)
        val start = backend.callsTo("startDownload").single()
        assertThat(start["forPlayback"]!!.jsonPrimitive.content).isEqualTo("false")
        assertThat(start["quality"]!!.jsonPrimitive.content).isEqualTo("FLAC_16")
        assertThat(kept.file).isEqualTo(destination)
        assertThat(destination.readText()).isEqualTo("fLaC-bytes")
        assertThat(song.exists()).isFalse() // moved, not copied
        assertThat(released(backend)).containsExactly("job1") // the job goes after the move
    }

    @Test fun `a file inside the song cache is never moved, and the job still goes`() = runBlocking<Unit> {
        val cached = made(ready, "cached.flac")
        val backend = backend({ cached })
        val destination = File(tmp.newFolder("temp"), "x.flac")
        val failure = runCatching { MornyeKeeper(engine(backend), pollMs = 5).keep("jio", "t1", null, destination) }.exceptionOrNull()
        assertThat(failure).isNotNull()
        assertThat(cached.exists()).isTrue()
        assertThat(destination.exists()).isFalse()
        assertThat(released(backend)).containsExactly("job1")
    }

    @Test fun `a song that fails says why, leaves no file, and the job goes`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job1", finished = false, file = null) }
            replies["status"] = { status("job1", finished = true, file = null, failure = ""","failure":"gone","trouble":"unavailable"""") }
        }
        val destination = File(tmp.newFolder("temp"), "x.flac")
        val thrown = runCatching { MornyeKeeper(engine(backend), pollMs = 5).keep("jio", "t1", null, destination) }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(MornyeException::class.java)
        assertThat((thrown as MornyeException).trouble).isEqualTo(MornyeTrouble.Unavailable("gone"))
        assertThat(destination.exists()).isFalse()
        assertThat(released(backend)).containsExactly("job1")
    }

    @Test fun `a cancelled keep releases the job and leaves nothing behind`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job1", finished = false, file = null) }
            replies["status"] = { status("job1", finished = false, file = null, written = 1) }
        }
        val destination = File(tmp.newFolder("temp"), "x.flac")
        val scope = CoroutineScope(Dispatchers.Default)
        val keeping = scope.async { MornyeKeeper(engine(backend), pollMs = 5, stallMs = 60_000).keep("jio", "t1", null, destination) }
        delay(150)
        keeping.cancel()
        val outcome = runCatching { keeping.await() }.exceptionOrNull()
        assertThat(outcome).isInstanceOf(CancellationException::class.java)
        repeat(100) { if (released(backend).isEmpty()) delay(10) }
        assertThat(released(backend)).containsExactly("job1")
        assertThat(destination.exists()).isFalse()
        scope.cancel()
    }

    @Test fun `a running download that writes nothing is given up, a queued one is not`() = runBlocking<Unit> {
        val stuck = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job1", finished = false, file = null) }
            replies["status"] = { status("job1", finished = false, file = null, written = 0) }
        }
        val thrown = runCatching {
            MornyeKeeper(engine(stuck), pollMs = 5, stallMs = 100).keep("jio", "t1", null, File(tmp.newFolder("t1"), "x.flac"))
        }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(MornyeException::class.java)

        val song = made(work)
        val polls = AtomicInteger()
        val queued = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job2", finished = false, file = null, stage = "queued", written = 0) }
            replies["status"] = {
                if (polls.incrementAndGet() < 40) status("job2", false, null, stage = "queued", written = 0) else status("job2", true, song)
            }
        }
        val kept = MornyeKeeper(engine(queued), pollMs = 5, stallMs = 100).keep("jio", "t1", null, File(tmp.newFolder("t2"), "x.flac"))
        assertThat(kept.file.readText()).isEqualTo("fLaC-bytes")
    }

    @Test fun `songs are kept one at a time, so a play always has the other download slots`() = runBlocking<Unit> {
        val running = AtomicInteger()
        val most = AtomicInteger()
        val song = made(work)
        val backend = FakeMornyeBackend().apply {
            replies["startDownload"] = {
                most.updateAndGet { maxOf(it, running.incrementAndGet()) }
                status("job${jobs.incrementAndGet()}", finished = false, file = null)
            }
            replies["status"] = { args ->
                Thread.sleep(5)
                status(args["token"]!!.jsonPrimitive.content, finished = true, file = song)
            }
            replies["release"] = { running.decrementAndGet(); "{}" }
        }
        val keeper = MornyeKeeper(engine(backend), pollMs = 5)
        val scope = CoroutineScope(Dispatchers.Default)
        val all = (1..3).map { n ->
            scope.async {
                // The one file is made again for each: the keeper moves it away.
                made(work)
                keeper.keep("jio", "t$n", null, File(tmp.newFolder("d$n"), "x.flac"))
            }
        }
        all.forEach { runCatching { it.await() } }
        assertThat(most.get()).isEqualTo(1)
        scope.cancel()
    }
}
