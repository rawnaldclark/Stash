package com.stash.core.mornye

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A song kept from an extension: the file now at the place asked for, and what the engine says it is. */
class MornyeKept(
    val file: File,
    val codec: String?,
    val quality: String?,
    val bitDepth: Int? = null,
    val sampleRate: Int? = null,
)

/**
 * Why a keep did not give a file, when it is not the extension's own answer ([MornyeException]): the caller tells these
 * apart, because only the extension's own faults count against it.
 */
class MornyeKeepException(val kind: Kind) : Exception(kind.name) {
    enum class Kind {
        /** Every keep slot was taken for a moment: no penalty, the next source is tried. */
        BUSY,

        /** A running download wrote nothing for too long: the extension's fault. */
        STALLED,

        /** The caller's time limit for the file ran out (counted from when the download started, not from the wait). */
        TOO_SLOW,

        /** Ours: the engine's own refusals (too many downloads, an unknown job), a file in the song cache, a move that failed. */
        LOCAL,
    }
}

/** Moves a file: a rename on one volume, else a copy then a delete; a copy that stopped half way leaves nothing. */
class FileMover(
    private val rename: (Path, Path) -> Unit = { from, to ->
        Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    },
    private val copy: (Path, Path) -> Unit = { from, to -> Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING) },
) {
    /** Copies [from] to [to] and leaves [from] alone; a copy that stopped half way leaves nothing ([IOException]). */
    fun copyKeeping(from: File, to: File) {
        to.parentFile?.mkdirs()
        try {
            copy(from.toPath(), to.toPath())
        } catch (e: IOException) {
            runCatching { to.delete() }
            throw IOException("The song could not be copied")
        }
    }

    /** Moves [from] to [to]; an [IOException] ("The song could not be moved") when neither way worked, with [to] not left. */
    fun move(from: File, to: File) {
        to.parentFile?.mkdirs()
        try {
            rename(from.toPath(), to.toPath())
        } catch (e: IOException) {
            try {
                copy(from.toPath(), to.toPath())
                runCatching { from.delete() }
            } catch (copyFailed: IOException) {
                runCatching { to.delete() }
                throw IOException("The song could not be moved")
            }
        }
    }
}

/**
 * Keeps a song from an extension: downloads it (a job that is not for playing, so its file is the caller's and not the
 * song cache's), waits until it is whole, and MOVES the file to where the caller wants it. Nothing is fetched by URL.
 *
 * - **Slots.** The engine lets three downloads run at once and queues the rest. Keeping takes at most [limit] of them
 *   (1 while a play is going on, more when nothing is playing), so a sync of many songs never starves a play. A keep
 *   waits [permitWaitMs] for a slot and then gives up as [MornyeKeepException.Kind.BUSY]: the next source is tried, with
 *   no penalty. The caller's time limit for the file starts only AFTER the slot is taken.
 * - **Files.** Only the file of THIS job (`forPlayback = false`) is ever moved, and only after [check] has seen what the
 *   engine says it is; one that is inside the song cache ([MornyeEngine.isInReadyCache]) is refused. The job is released
 *   on every way out: the engine removes its work folder, and a download still running stops.
 * - **Waiting.** A queued job is not stalled. One that is running must write bytes, or advance its stage, percent or
 *   message, within [stallMs].
 */
class MornyeKeeper(
    private val engine: MornyeEngine,
    private val pollMs: Long = POLL_MS,
    private val stallMs: Long = STALL_MS,
    private val permitWaitMs: Long = PERMIT_WAIT_MS,
    /** How many keeps may run at once now. */
    private val limit: () -> Int = { 1 },
    private val mover: FileMover = FileMover(),
    /** The finished download of a song a play left in the song cache, or null ([MornyePlays.cachedDownload]). */
    private val cached: suspend (key: String, id: String, quality: String?) -> MornyeDownload? = { _, _, _ -> null },
) {
    private val running = AtomicInteger()

    private fun tryTake(): Boolean {
        while (true) {
            val now = running.get()
            if (now >= limit().coerceAtLeast(1)) return false
            if (running.compareAndSet(now, now + 1)) return true
        }
    }

    private suspend fun takeSlot() {
        val deadline = System.nanoTime() + permitWaitMs * 1_000_000
        while (!tryTake()) {
            if (System.nanoTime() >= deadline) throw MornyeKeepException(MornyeKeepException.Kind.BUSY)
            delay(SLOT_POLL_MS)
        }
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
        // A song a play already brought into the song cache is COPIED out of it (the cache keeps its own file): nothing is
        // downloaded again and no slot is used. Any trouble with the copy (the cache may drop the file meanwhile) falls
        // through to a download. The caller's check applies to it as to a download.
        copyFromCache(key, id, quality, destination, check)?.let { return it }
        takeSlot()
        try {
            val run: suspend () -> MornyeKept = { download(key, id, quality, destination, onProgress, check) }
            return if (timeLimitMs != null) {
                withTimeoutOrNull(timeLimitMs) { run() } ?: throw MornyeKeepException(MornyeKeepException.Kind.TOO_SLOW)
            } else {
                run()
            }
        } finally {
            running.decrementAndGet()
        }
    }

    private suspend fun copyFromCache(
        key: String, id: String, quality: String?, destination: File, check: (MornyeDownload) -> Unit,
    ): MornyeKept? {
        val done = cached(key, id, quality) ?: return null
        val file = File(done.file ?: return null)
        check(done)
        try {
            mover.copyKeeping(file, destination)
        } catch (e: IOException) {
            return null
        }
        return MornyeKept(destination, done.codec, done.quality, done.bitDepth, done.sampleRate)
    }

    private suspend fun download(
        key: String,
        id: String,
        quality: String?,
        destination: File,
        onProgress: (Long, Long) -> Unit,
        check: (MornyeDownload) -> Unit,
    ): MornyeKept {
        val started = try {
            engine.startDownload(key, id, quality, forPlayback = false)
        } catch (e: MornyeException) {
            throw asKeepFailure(e)
        }
        try {
            val done = awaitDone(started.token, onProgress)
            val file = File(done.file ?: throw MornyeException(MornyeTrouble.Failed("the song has no file")))
            if (engine.isInReadyCache(file)) throw MornyeKeepException(MornyeKeepException.Kind.LOCAL)
            check(done)
            try {
                mover.move(file, destination)
            } catch (e: IOException) {
                throw MornyeKeepException(MornyeKeepException.Kind.LOCAL)
            }
            return MornyeKept(destination, done.codec, done.quality, done.bitDepth, done.sampleRate)
        } finally {
            // Whatever happened: the job goes (a download still running stops, the work folder is removed).
            withContext(NonCancellable) { runCatching { engine.release(started.token) } }
        }
    }

    private suspend fun awaitDone(token: String, onProgress: (Long, Long) -> Unit): MornyeDownload {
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

        /** How long a keep waits for a slot before the next source is tried. */
        const val PERMIT_WAIT_MS = 2_000L

        private const val SLOT_POLL_MS = 50L

        /** What the engine says of its own limits and of a job that was cancelled or let go (from the crate's `play` module). */
        internal val LOCAL_WORDS = listOf(
            "unknown download", "too many downloads", "mornye is closed", "the download was cancelled",
            "the download could not start", "the song could not be kept",
        )
    }
}
