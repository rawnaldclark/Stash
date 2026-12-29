package com.stash.core.mornye

import com.google.common.truth.Truth.assertThat
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertThrows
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

    private fun status(
        token: String, finished: Boolean, file: File?, stage: String = "downloading", written: Long = 1,
        percent: Double? = null, message: String? = null, failure: String = "",
    ) = """{"token":"$token","key":"jio","id":"t1","stage":"$stage","playable":$finished,"finished":$finished,"done":$finished,"written":$written,"total":9,
        "codec":"flac","quality":"FLAC_16","bit_depth":16,"sample_rate":44100${if (percent != null) ""","percent":$percent""" else ""}${if (message != null) ""","message":"$message"""" else ""}${if (file != null) ""","file":${quoted(file)}""" else ""}$failure}"""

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

    private fun keeper(backend: FakeMornyeBackend, stallMs: Long = 60_000, limit: () -> Int = { 1 }) =
        MornyeKeeper(engine(backend), pollMs = 5, stallMs = stallMs, limit = limit)

    @Test fun `a kept song is asked for as a file of its own, at the quality given, and moved to where it is wanted`() = runBlocking<Unit> {
        val song = made(work)
        val backend = backend({ song })
        val destination = File(tmp.newFolder("temp"), "lossless_1.flac")
        val kept = keeper(backend).keep("jio", "t1", "FLAC_16", destination)
        val start = backend.callsTo("startDownload").single()
        assertThat(start["forPlayback"]!!.jsonPrimitive.content).isEqualTo("false")
        assertThat(start["quality"]!!.jsonPrimitive.content).isEqualTo("FLAC_16")
        assertThat(kept.file).isEqualTo(destination)
        assertThat(kept.bitDepth).isEqualTo(16)
        assertThat(kept.sampleRate).isEqualTo(44100)
        assertThat(destination.readText()).isEqualTo("fLaC-bytes")
        assertThat(song.exists()).isFalse() // moved, not copied
        assertThat(released(backend)).containsExactly("job1") // the job goes after the move
    }

    @Test fun `a file inside the song cache is never moved, and the job still goes`() = runBlocking<Unit> {
        val cached = made(ready, "cached.flac")
        val backend = backend({ cached })
        val destination = File(tmp.newFolder("temp"), "x.flac")
        val failure = runCatching { keeper(backend).keep("jio", "t1", null, destination) }.exceptionOrNull()
        assertThat((failure as MornyeKeepException).kind).isEqualTo(MornyeKeepException.Kind.LOCAL)
        assertThat(cached.exists()).isTrue()
        assertThat(destination.exists()).isFalse()
        assertThat(released(backend)).containsExactly("job1")
    }

    @Test fun `the caller's check sees the job before the file is moved, and can refuse it`() = runBlocking<Unit> {
        val song = made(work)
        val backend = backend({ song })
        val destination = File(tmp.newFolder("temp"), "x.flac")
        val seen = mutableListOf<String?>()
        val thrown = runCatching {
            keeper(backend).keep("jio", "t1", null, destination, check = { seen += it.codec; throw IllegalStateException("no") })
        }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(IllegalStateException::class.java)
        assertThat(seen).containsExactly("flac")
        assertThat(song.exists()).isTrue() // not moved
        assertThat(destination.exists()).isFalse()
        assertThat(released(backend)).containsExactly("job1")
    }

    @Test fun `a song that fails says why, leaves no file, and the job goes`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job1", finished = false, file = null) }
            replies["status"] = { status("job1", finished = true, file = null, failure = ""","failure":"gone","trouble":"unavailable"""") }
        }
        val destination = File(tmp.newFolder("temp"), "x.flac")
        val thrown = runCatching { keeper(backend).keep("jio", "t1", null, destination) }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(MornyeException::class.java)
        assertThat((thrown as MornyeException).trouble).isEqualTo(MornyeTrouble.Unavailable("gone"))
        assertThat(destination.exists()).isFalse()
        assertThat(released(backend)).containsExactly("job1")
    }

    @Test fun `the engine's own refusals are ours, the extension's failures are not`() = runBlocking<Unit> {
        for (words in listOf("Too many downloads at once", "Unknown download", "The download was cancelled", "Mornye is closed")) {
            val backend = FakeMornyeBackend().apply {
                replies["startDownload"] = { status("job1", finished = false, file = null) }
                replies["status"] = { status("job1", finished = true, file = null, failure = ""","failure":"$words","trouble":"failed"""") }
            }
            val thrown = runCatching { keeper(backend).keep("jio", "t1", null, File(tmp.newFolder(), "x.flac")) }.exceptionOrNull()
            assertThat((thrown as MornyeKeepException).kind).isEqualTo(MornyeKeepException.Kind.LOCAL)
        }
        val backend = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job1", finished = false, file = null) }
            replies["status"] = { status("job1", finished = true, file = null, failure = ""","failure":"the service said no","trouble":"failed"""") }
        }
        val thrown = runCatching { keeper(backend).keep("jio", "t1", null, File(tmp.newFolder(), "x.flac")) }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(MornyeException::class.java)
    }

    @Test fun `a cancelled keep releases the job and leaves nothing behind`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job1", finished = false, file = null) }
            replies["status"] = { status("job1", finished = false, file = null, written = 1) }
        }
        val destination = File(tmp.newFolder("temp"), "x.flac")
        val scope = CoroutineScope(Dispatchers.Default)
        val keeping = scope.async { keeper(backend, stallMs = 60_000).keep("jio", "t1", null, destination) }
        delay(150)
        keeping.cancel()
        val outcome = runCatching { keeping.await() }.exceptionOrNull()
        assertThat(outcome).isInstanceOf(CancellationException::class.java)
        repeat(100) { if (released(backend).isEmpty()) delay(10) }
        assertThat(released(backend)).containsExactly("job1")
        assertThat(destination.exists()).isFalse()
        scope.cancel()
    }

    @Test fun `a running download that writes nothing is given up, a queued one is not, and moving percent or message is progress`() = runBlocking<Unit> {
        val stuck = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job1", finished = false, file = null) }
            replies["status"] = { status("job1", finished = false, file = null, written = 0) }
        }
        val thrown = runCatching { keeper(stuck, stallMs = 100).keep("jio", "t1", null, File(tmp.newFolder("t1"), "x.flac")) }.exceptionOrNull()
        assertThat((thrown as MornyeKeepException).kind).isEqualTo(MornyeKeepException.Kind.STALLED)

        val song = made(work)
        val polls = AtomicInteger()
        val queued = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job2", finished = false, file = null, stage = "queued", written = 0) }
            replies["status"] = {
                if (polls.incrementAndGet() < 40) status("job2", false, null, stage = "queued", written = 0) else status("job2", true, song)
            }
        }
        val kept = keeper(queued, stallMs = 100).keep("jio", "t1", null, File(tmp.newFolder("t2"), "x.flac"))
        assertThat(kept.file.readText()).isEqualTo("fLaC-bytes")

        // Bytes written stay at 0 (a song joined from pieces) but the percent moves: that is progress, not a stall.
        val song2 = made(work, "second.flac")
        val polls2 = AtomicInteger()
        val joining = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job3", finished = false, file = null) }
            replies["status"] = {
                val n = polls2.incrementAndGet()
                if (n < 60) status("job3", false, null, written = 0, percent = n.toDouble()) else status("job3", true, song2)
            }
        }
        val joined = keeper(joining, stallMs = 100).keep("jio", "t1", null, File(tmp.newFolder("t3"), "x.flac"))
        assertThat(joined.file.exists()).isTrue()
    }

    @Test fun `a second keep waits for a slot as long as it takes, starting nothing meanwhile, and is never turned away as busy`() = runBlocking<Unit> {
        val gate = AtomicBoolean(false)
        val backend = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job${jobs.incrementAndGet()}", finished = false, file = null) }
            replies["status"] = { args ->
                val token = args["token"]!!.jsonPrimitive.content
                if (gate.get()) status(token, true, made(work, "$token.flac")) else status(token, false, null, written = 1)
            }
        }
        val keeper = keeper(backend)
        val scope = CoroutineScope(Dispatchers.Default)
        val first = scope.async { keeper.keep("jio", "t1", null, File(tmp.newFolder("a"), "x.flac")) }
        delay(100)
        val second = scope.async { keeper.keep("jio", "t2", null, File(tmp.newFolder("b"), "y.flac")) }
        delay(400) // far longer than the old 2 s cut-off would be for a test; still waiting, still nothing started for it
        assertThat(second.isCompleted).isFalse()
        assertThat(backend.callsTo("startDownload")).hasSize(1)
        gate.set(true)
        assertThat(first.await().file.exists()).isTrue()
        assertThat(second.await().file.exists()).isTrue() // it got its slot and kept the song
        scope.cancel()
    }

    @Test fun `a keep waiting for a slot can be cancelled`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job${jobs.incrementAndGet()}", finished = false, file = null) }
            replies["status"] = { args -> status(args["token"]!!.jsonPrimitive.content, false, null, written = 1) }
        }
        val keeper = keeper(backend)
        val scope = CoroutineScope(Dispatchers.Default)
        val first = scope.async { keeper.keep("jio", "t1", null, File(tmp.newFolder("a"), "x.flac")) }
        delay(100)
        val second = scope.async { keeper.keep("jio", "t2", null, File(tmp.newFolder("b"), "y.flac")) }
        delay(100)
        second.cancel()
        assertThat(runCatching { second.await() }.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(backend.callsTo("startDownload")).hasSize(1)
        first.cancel()
        scope.cancel()
    }

    @Test fun `two keeps run at once when the limit allows it`() = runBlocking<Unit> {
        val gate = AtomicBoolean(false)
        val running = AtomicInteger()
        val most = AtomicInteger()
        val backend = FakeMornyeBackend().apply {
            replies["startDownload"] = {
                // Counted first: what updateAndGet is given runs again when two starts meet.
                val now = running.incrementAndGet()
                most.updateAndGet { maxOf(it, now) }
                status("job${jobs.incrementAndGet()}", finished = false, file = null)
            }
            replies["status"] = { args ->
                val token = args["token"]!!.jsonPrimitive.content
                if (gate.get()) status(token, true, made(work, "$token.flac")) else status(token, false, null, written = 1)
            }
            replies["release"] = { running.decrementAndGet(); "{}" }
        }
        val keeper = keeper(backend, limit = { 2 })
        val scope = CoroutineScope(Dispatchers.Default)
        val all = (1..2).map { n -> scope.async { keeper.keep("jio", "t$n", null, File(tmp.newFolder("d$n"), "x.flac")) } }
        // As soon as both have started, however busy the machine is.
        withTimeoutOrNull(10_000) { while (most.get() < 2) delay(5) }
        assertThat(most.get()).isEqualTo(2)
        gate.set(true)
        all.forEach { it.await() }
        scope.cancel()
    }

    @Test fun `the time limit starts after the slot is taken, not while waiting for it`() = runBlocking<Unit> {
        val holdUntil = System.nanoTime() + 400_000_000L
        val backend = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job${jobs.incrementAndGet()}", finished = false, file = null) }
            replies["status"] = { args ->
                val token = args["token"]!!.jsonPrimitive.content
                // The first job takes 400 ms; later ones are quick.
                if (token == "job1" && System.nanoTime() < holdUntil) status(token, false, null, written = 1)
                else status(token, true, made(work, "$token.flac"))
            }
        }
        val keeper = keeper(backend)
        val scope = CoroutineScope(Dispatchers.Default)
        val first = scope.async { keeper.keep("jio", "t1", null, File(tmp.newFolder("a"), "x.flac")) }
        delay(50)
        // The second waits about 350 ms for the slot; its own limit of 300 ms must not run out while it waits.
        val second = keeper.keep("jio", "t2", null, File(tmp.newFolder("b"), "y.flac"), timeLimitMs = 300)
        assertThat(second.file.exists()).isTrue()
        first.await()
        scope.cancel()
    }

    @Test fun `a keep that runs past its own time limit is too slow, and the job goes`() = runBlocking<Unit> {
        val backend = FakeMornyeBackend().apply {
            replies["startDownload"] = { status("job1", finished = false, file = null) }
            replies["status"] = { status("job1", finished = false, file = null, written = 1) }
        }
        val thrown = runCatching {
            keeper(backend).keep("jio", "t1", null, File(tmp.newFolder("t"), "x.flac"), timeLimitMs = 150)
        }.exceptionOrNull()
        assertThat((thrown as MornyeKeepException).kind).isEqualTo(MornyeKeepException.Kind.TOO_SLOW)
        assertThat(released(backend)).containsExactly("job1")
    }

    // ------------------------------------------------------------------------------- a song a play already cached

    private fun cachedSong(file: File, quality: String = "FLAC_16", released: AtomicBoolean = AtomicBoolean(false)) = CachedSong(cachedDownload(file, quality)) { released.set(true) }

    private fun cachedDownload(file: File, quality: String = "FLAC_16") = MornyeDownload(
        token = "play1", key = "jio", id = "t1", stage = "ready", percent = 100.0, message = null, playable = true, finished = true,
        done = true, written = 10, total = 10, codec = "flac", contentType = null, container = null, sampleRate = 44100, bitDepth = 16,
        durationMs = null, bitrate = null, file = file.path, quality = quality, failure = null,
    )

    @Test fun `a song a play left in the cache is copied out of it, not downloaded again, and the cache keeps its file`() = runBlocking<Unit> {
        val cachedFile = made(ready, "cached.flac", "cached-bytes")
        val released = AtomicBoolean(false)
        val backend = backend({ made(work) })
        val keeper = MornyeKeeper(engine(backend), pollMs = 5, cached = { _, _, _ -> cachedSong(cachedFile, released = released) })
        val destination = File(tmp.newFolder("temp"), "x.flac")
        val kept = keeper.keep("jio", "t1", "FLAC_16", destination, check = { assertThat(it.codec).isEqualTo("flac") })
        assertThat(released.get()).isTrue() // what the cache lookup started is let go once the copy is made
        assertThat(backend.callsTo("startDownload")).isEmpty() // nothing downloaded, no slot used
        assertThat(destination.readText()).isEqualTo("cached-bytes")
        assertThat(cachedFile.exists()).isTrue() // copied, not moved
        assertThat(kept.bitDepth).isEqualTo(16)
    }

    @Test fun `a cached copy that fails is dropped and the song is downloaded instead`() = runBlocking<Unit> {
        val cachedFile = made(ready, "cached.flac", "cached-bytes")
        val song = made(work)
        val backend = backend({ song })
        val broken = FileMover(copy = { _: File, target: File, _: (Long) -> Unit -> target.writeText("par"); throw IOException("gone") })
        val keeper = MornyeKeeper(engine(backend), pollMs = 5, mover = broken, cached = { _, _, _ -> cachedSong(cachedFile) })
        val destination = File(tmp.newFolder("temp"), "x.flac")
        keeper.keep("jio", "t1", "FLAC_16", destination)
        assertThat(backend.callsTo("startDownload")).hasSize(1)
        assertThat(cachedFile.exists()).isTrue()
    }

    @Test fun `a cached song the check refuses is not refused, the song is downloaded afresh`() = runBlocking<Unit> {
        val cachedFile = made(ready, "cached.flac")
        val song = made(work)
        val backend = backend({ song })
        val keeper = MornyeKeeper(engine(backend), pollMs = 5, cached = { _, _, _ -> cachedSong(cachedFile) })
        val destination = File(tmp.newFolder("temp"), "x.flac")
        val seen = mutableListOf<String?>()
        // The cached file is refused (another quality than the song can be kept at), the download passes the same check.
        keeper.keep("jio", "t1", "FLAC_16", destination, check = { seen += it.token; if (it.token == "play1") throw IllegalStateException("no") })
        assertThat(seen.first()).isEqualTo("play1")
        assertThat(backend.callsTo("startDownload")).hasSize(1) // never a refusal of the song: a fresh download
        assertThat(destination.exists()).isTrue()
        assertThat(cachedFile.exists()).isTrue()
    }

    @Test fun `a cached file that is another quality than the one asked for is not used`() = runBlocking<Unit> {
        val cachedFile = made(ready, "cached.flac", "cd-quality")
        val backend = backend({ made(work) })
        val keeper = MornyeKeeper(engine(backend), pollMs = 5, cached = { _, _, _ -> cachedSong(cachedFile, quality = "FLAC_16") })
        val destination = File(tmp.newFolder("temp"), "x.flac")
        keeper.keep("jio", "t1", "FLAC_24", destination)
        assertThat(backend.callsTo("startDownload")).hasSize(1)
        assertThat(destination.readText()).isEqualTo("fLaC-bytes") // the fresh download, not the cached CD file
    }

    @Test fun `copying out of the cache can be cancelled between chunks and leaves nothing`() = runBlocking<Unit> {
        val cachedFile = made(ready, "cached.flac", "cached-bytes")
        val chunks = AtomicInteger()
        val slow = FileMover(
            copy = { from: File, to: File, onChunk: (Long) -> Unit ->
                to.writeText("part")
                repeat(1000) { n -> chunks.incrementAndGet(); Thread.sleep(2); onChunk(n.toLong()) }
                from.copyTo(to, overwrite = true)
            },
        )
        val keeper = MornyeKeeper(engine(backend({ made(work) })), pollMs = 5, mover = slow, cached = { _, _, _ -> cachedSong(cachedFile) })
        val destination = File(tmp.newFolder("temp"), "x.flac")
        val scope = CoroutineScope(Dispatchers.Default)
        val keeping = scope.async { keeper.keep("jio", "t1", "FLAC_16", destination) }
        delay(100)
        keeping.cancel()
        assertThat(runCatching { keeping.await() }.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        repeat(100) { if (destination.exists()) delay(10) }
        assertThat(destination.exists()).isFalse() // no half copy
        assertThat(chunks.get()).isLessThan(1000) // it stopped between chunks, not at the end
        assertThat(cachedFile.exists()).isTrue()
        scope.cancel()
    }

    @Test fun `a copy says how far it is`() = runBlocking<Unit> {
        val cachedFile = made(ready, "cached.flac", "cached-bytes")
        val keeper = MornyeKeeper(engine(backend({ made(work) })), pollMs = 5, cached = { _, _, _ -> cachedSong(cachedFile) })
        val seen = mutableListOf<Pair<Long, Long>>()
        keeper.keep("jio", "t1", "FLAC_16", File(tmp.newFolder("temp"), "x.flac"), onProgress = { w, t -> seen += w to t })
        assertThat(seen).isNotEmpty()
        assertThat(seen.last().first).isEqualTo(cachedFile.length())
    }

    @Test fun `a time limit that runs out before the download is whole is too slow, and one that has moved the file never deletes it`() = runBlocking<Unit> {
        // The limit is read between polls, before the move: a song that finished in time is kept even if the limit then passes.
        val song = made(work)
        val backend = backend({ song }, finishedAfter = 2)
        val kept = keeper(backend).keep("jio", "t1", null, File(tmp.newFolder("t"), "x.flac"), timeLimitMs = 60_000)
        assertThat(kept.file.exists()).isTrue()
        val slowMover = FileMover(copy = { from: File, to: File, _: (Long) -> Unit -> Thread.sleep(200); from.copyTo(to, overwrite = true) }, rename = { _, _ -> throw IOException("x") })
        val k2 = MornyeKeeper(engine(backend({ made(work, "second.flac") })), pollMs = 5, mover = slowMover)
        val moved = k2.keep("jio", "t1", null, File(tmp.newFolder("t2"), "y.flac"), timeLimitMs = 50)
        assertThat(moved.file.exists()).isTrue() // the move took longer than the limit: still kept
    }

    // ---------------------------------------------------------------------------------------- moving the file

    @Test fun `when a rename is not possible the file is copied then the original removed`() {
        val from = made(work, "a.flac", "data")
        val to = File(tmp.newFolder("elsewhere"), "a.flac")
        FileMover(rename = { _, _ -> throw IOException("cross-device") }).move(from, to)
        assertThat(to.readText()).isEqualTo("data")
        assertThat(from.exists()).isFalse()
    }

    @Test fun `a copy that stops half way leaves no partial file and says the song could not be moved`() {
        val from = made(work, "b.flac", "data")
        val to = File(tmp.newFolder("elsewhere2"), "b.flac")
        val mover = FileMover(
            rename = { _, _ -> throw IOException("cross-device") },
            copy = { _: File, target: File, _: (Long) -> Unit -> target.writeText("par"); throw IOException("disk full") },
        )
        assertThrows(IOException::class.java) { mover.move(from, to) }
        assertThat(to.exists()).isFalse() // no partial copy
        assertThat(from.exists()).isTrue() // the original is untouched
    }
}
