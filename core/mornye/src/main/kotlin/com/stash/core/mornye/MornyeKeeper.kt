package com.stash.core.mornye

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A song kept from an extension: the file now at the place asked for, and what the engine says it is. */
class MornyeKept(
    val file: File,
    val codec: String?,
    val quality: String?,
    val bitDepth: Int? = null,
    val sampleRate: Int? = null,
    /** The file's own length, as the engine measured it. */
    val durationMs: Long? = null,
)

/**
 * Why a keep did not give a file, when it is not the extension's own answer ([MornyeException]): the caller tells these
 * apart, because only the extension's own faults count against it.
 */
class MornyeKeepException(val kind: Kind) : Exception(kind.name) {
    enum class Kind {
        /** A running download wrote nothing for too long: the extension's fault. */
        STALLED,

        /** The caller's time limit for the file ran out (counted from when the download started, not from the wait). */
        TOO_SLOW,

        /** Ours: the engine's own refusals (too many downloads, an unknown job), a file in the song cache, a move that failed. */
        LOCAL,
    }
}

/**
 * Moves a file: a rename on one volume, else a copy then a delete. A copy is made in chunks, so it can be cancelled between
 * them and can say how far it is; one that stopped half way, or was cancelled, leaves nothing.
 */
class FileMover(
    private val rename: (File, File) -> Unit = { from, to ->
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    },
    /** Copies [File] to [File], calling the third argument with the bytes copied so far after each chunk. */
    private val copy: (File, File, (Long) -> Unit) -> Unit = ::copyInChunks,
) {
    /**
     * Copies [from] to [to] and leaves [from] alone. [onChunk] is called after each chunk with the bytes copied: it may
     * throw (a cancellation) to stop. An [IOException] ("The song could not be copied") when it failed; [to] is never left
     * half written.
     */
    fun copyKeeping(from: File, to: File, onChunk: (Long) -> Unit = {}) {
        to.parentFile?.mkdirs()
        try {
            copy(from, to, onChunk)
        } catch (e: IOException) {
            runCatching { to.delete() }
            throw IOException("The song could not be copied")
        } catch (e: Throwable) {
            // A cancellation, or anything else: no half copy stays.
            runCatching { to.delete() }
            throw e
        }
    }

    /** Moves [from] to [to]; an [IOException] ("The song could not be moved") when neither way worked, with [to] not left. */
    fun move(from: File, to: File, onChunk: (Long) -> Unit = {}) {
        to.parentFile?.mkdirs()
        try {
            rename(from, to)
        } catch (e: IOException) {
            try {
                copy(from, to, onChunk)
                runCatching { from.delete() }
            } catch (copyFailed: IOException) {
                runCatching { to.delete() }
                throw IOException("The song could not be moved")
            } catch (stopped: Throwable) {
                runCatching { to.delete() }
                throw stopped
            }
        }
    }

    companion object {
        private const val CHUNK = 256 * 1024

        /** The real copy: a buffer at a time, so [onChunk] runs between chunks. */
        fun copyInChunks(from: File, to: File, onChunk: (Long) -> Unit) {
            from.inputStream().use { input ->
                to.outputStream().use { out ->
                    val buffer = ByteArray(CHUNK)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        total += n
                        onChunk(total)
                    }
                }
            }
        }
    }
}

/** A finished song a play left in the song cache, and what to do when the keep is done with it. */
class CachedSong(val download: MornyeDownload, val release: suspend () -> Unit = {})

/**
 * Keeps a song from an extension: downloads it (a job that is not for playing, so its file is the caller's and not the
 * song cache's), waits until it is whole, and MOVES the file to where the caller wants it. Nothing is fetched by URL.
 *
 * - **Slots.** The engine lets three downloads run at once and queues the rest. Keeping takes at most [limit] of them
 *   (1 while a play is going on, more when nothing is playing), so a sync of many songs never starves a play. A keep that
 *   finds them taken WAITS for one (it never gives up as busy: a busy sync must not turn lossless songs into lossy ones),
 *   and the caller's time limit for the file starts only AFTER the slot is taken.
 * - **Files.** Only the file of THIS job (`forPlayback = false`) is ever moved, and only after [check] has seen what the
 *   engine says it is; one that is inside the song cache ([MornyeEngine.isInReadyCache]) is refused. The job is released
 *   on every way out: the engine removes its work folder, and a download still running stops.
 * - **A song a play left in the cache** is COPIED out of it (the cache keeps its own file), when it is the quality asked
 *   for and the caller's [check] accepts it; any doubt (another quality, a refused check, the file gone) is simply "not
 *   usable": the song is downloaded afresh, with no penalty and no refusal.
 * - **Waiting.** A queued job is not stalled. One that is running must write bytes, or advance its stage, percent or
 *   message, within [stallMs]. The time limit is checked between polls, never by cancelling: a file already moved is
 *   never taken back by a timeout.
 */
class MornyeKeeper(
    private val engine: MornyeEngine,
    private val pollMs: Long = POLL_MS,
    private val stallMs: Long = STALL_MS,
    /** How many keeps may run at once now. */
    private val limit: () -> Int = { 1 },
    private val mover: FileMover = FileMover(),
    /** The finished download of a song a play left in the song cache, or null ([MornyePlays.cachedSong]). */
    private val cached: suspend (key: String, id: String, quality: String?) -> CachedSong? = { _, _, _ -> null },
) {
    private val running = AtomicInteger()

    private fun tryTake(): Boolean {
        while (true) {
            val now = running.get()
            if (now >= limit().coerceAtLeast(1)) return false
            if (running.compareAndSet(now, now + 1)) return true
        }
    }

    /** Waits (cancellably) for a slot. */
    private suspend fun takeSlot() {
        while (!tryTake()) delay(SLOT_POLL_MS)
    }

    /**
     * Downloads the song [id] of the extension [key] at the quality option [quality] (null: the extension's own choice)
     * and moves it to [destination]. [onProgress] gets bytes written and the total (0 when not known). [timeLimitMs]
     * bounds the download itself (not the wait for a slot). [check] sees the finished job before the file is moved and
     * throws to refuse it (a file that is not what was asked for). Throws [MornyeException] for the extension's own
     * answer, [MornyeKeepException] for anything else; a cancelled caller leaves nothing behind.
     */
    suspend fun keep(
        key: String,
        id: String,
        quality: String?,
        destination: File,
        timeLimitMs: Long? = null,
        onProgress: (written: Long, total: Long) -> Unit = { _, _ -> },
        check: (MornyeDownload) -> Unit = {},
    ): MornyeKept {
        copyFromCache(key, id, quality, destination, onProgress, check)?.let { return it }
        takeSlot()
        try {
            val deadline = timeLimitMs?.let { System.nanoTime() + it * 1_000_000 }
            return download(key, id, quality, destination, deadline, onProgress, check)
        } finally {
            running.decrementAndGet()
        }
    }

    private suspend fun copyFromCache(
        key: String, id: String, quality: String?, destination: File,
        onProgress: (Long, Long) -> Unit, check: (MornyeDownload) -> Unit,
    ): MornyeKept? {
        val found = try {
            cached(key, id, quality)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val song = found ?: return null
        try {
            val done = song.download
            val file = File(done.file ?: return null)
            // Only the quality that was asked for: the cache is keyed by song, so a file there may be another quality.
            if (quality == null || done.quality != quality || !file.isFile) return null
            try {
                check(done)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                return null // not usable: download it afresh, never refuse the song for what the cache happened to hold
            }
            val context = currentCoroutineContext()
            val total = file.length()
            try {
                withContext(Dispatchers.IO) {
                    mover.copyKeeping(file, destination) { written ->
                        context.ensureActive()
                        onProgress(written, total)
                    }
                }
            } catch (e: IOException) {
                return null
            }
            return MornyeKept(destination, done.codec, done.quality, done.bitDepth, done.sampleRate, done.durationMs)
        } finally {
            withContext(NonCancellable) { runCatching { song.release() } }
        }
    }

    private suspend fun download(
        key: String,
        id: String,
        quality: String?,
        destination: File,
        deadline: Long?,
        onProgress: (Long, Long) -> Unit,
        check: (MornyeDownload) -> Unit,
    ): MornyeKept {
        val started = try {
            engine.startDownload(key, id, quality, forPlayback = false)
        } catch (e: MornyeException) {
            throw asKeepFailure(e)
        }
        try {
            val done = awaitDone(started.token, deadline, onProgress)
            val file = File(done.file ?: throw MornyeException(MornyeTrouble.Failed("the song has no file")))
            if (engine.isInReadyCache(file)) throw MornyeKeepException(MornyeKeepException.Kind.LOCAL)
            check(done)
            val context = currentCoroutineContext()
            try {
                withContext(Dispatchers.IO) {
                    mover.move(file, destination) { written ->
                        context.ensureActive()
                        onProgress(written, done.total ?: written)
                    }
                }
            } catch (e: IOException) {
                throw MornyeKeepException(MornyeKeepException.Kind.LOCAL)
            }
            return MornyeKept(destination, done.codec, done.quality, done.bitDepth, done.sampleRate, done.durationMs)
        } finally {
            // Whatever happened: the job goes (a download still running stops, the work folder is removed).
            withContext(NonCancellable) { runCatching { engine.release(started.token) } }
        }
    }

    private suspend fun awaitDone(token: String, deadline: Long?, onProgress: (Long, Long) -> Unit): MornyeDownload {
        var lastProgress = System.nanoTime()
        var seenWritten = -1L
        var seenStage: String? = null
        var seenPercent: Double? = null
        var seenMessage: String? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val now = try {
                engine.status(token)
            } catch (e: MornyeException) {
                throw asKeepFailure(e)
            }
            now.failure?.let { throw asKeepFailure(MornyeException(it)) }
            if (now.finished && now.done) return now
            if (now.finished) throw MornyeException(MornyeTrouble.Failed("the song did not finish"))
            onProgress(now.written, now.total ?: 0L)
            // The limit is read here, between polls, before anything is moved: a timeout never lands on a finished move.
            if (deadline != null && System.nanoTime() > deadline) throw MornyeKeepException(MornyeKeepException.Kind.TOO_SLOW)
            val queued = now.stage.equals("queued", ignoreCase = true)
            val moved = now.written > seenWritten || now.stage != seenStage || now.percent != seenPercent || now.message != seenMessage
            if (queued || moved) {
                seenWritten = maxOf(seenWritten, now.written)
                seenStage = now.stage
                seenPercent = now.percent
                seenMessage = now.message
                lastProgress = System.nanoTime()
            } else if ((System.nanoTime() - lastProgress) / 1_000_000 > stallMs) {
                throw MornyeKeepException(MornyeKeepException.Kind.STALLED)
            }
            delay(pollMs)
        }
    }

    /**
     * The engine's own refusals and its cancel of our job (too many downloads, an unknown job, closed) are ours, not the
     * extension's; anything else the engine says is the extension's answer.
     */
    private fun asKeepFailure(e: MornyeException): Exception {
        val trouble = e.trouble
        if (trouble is MornyeTrouble.Failed) {
            val said = trouble.message.lowercase()
            if (LOCAL_WORDS.any { it in said }) return MornyeKeepException(MornyeKeepException.Kind.LOCAL)
        }
        return e
    }

    companion object {
        const val POLL_MS = 500L

        /** A running download that writes nothing for this long is given up. */
        const val STALL_MS = 90_000L

        private const val SLOT_POLL_MS = 50L

        /** What the engine says of its own limits and of a job that was cancelled or let go (from the crate's `play` module). */
        internal val LOCAL_WORDS = listOf(
            "unknown download", "too many downloads", "mornye is closed", "the download was cancelled",
            "the download could not start", "the song could not be kept",
        )
    }
}
