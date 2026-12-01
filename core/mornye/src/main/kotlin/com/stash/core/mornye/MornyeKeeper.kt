package com.stash.core.mornye

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** A song kept from an extension: the file now at the place asked for, and what the engine says it is. */
class MornyeKept(val file: File, val codec: String?, val quality: String?)

/**
 * Keeps a song from an extension: downloads it (a job that is not for playing, so its file is the caller's and not the
 * song cache's), waits until it is whole, and MOVES the file to where the caller wants it. Nothing is fetched by URL.
 *
 * - **Slots.** The engine lets three downloads run at once and queues the rest. Keeping takes one at a time here
 *   ([slots] = 1): a sync of many songs can never hold more than one of the three, so a play always has two to start in
 *   at once, and never waits behind a queue of kept songs.
 * - **Files.** Only the file of THIS job (`forPlayback = false`) is ever moved; one that is inside the song cache
 *   ([MornyeEngine.isInReadyCache]) is refused, never taken from it. The job is released on every way out (done,
 *   failed, cancelled, a move that failed): the engine removes its work folder, stops a download still running, and
 *   the cache never sees the file.
 * - **Waiting.** A queued job is not stalled. One that is running must write bytes (or advance) within [stallMs].
 */
class MornyeKeeper(
    private val engine: MornyeEngine,
    private val pollMs: Long = POLL_MS,
    private val stallMs: Long = STALL_MS,
    slots: Int = 1,
) {
    private val slots = Semaphore(slots)

    /**
     * Downloads the song [id] of the extension [key] at the quality option [quality] (null: the extension's own choice)
     * and moves it to [destination]. [onProgress] gets bytes written and the total (0 when not known). Throws
     * [MornyeException] when the song cannot be had, [IOException] when its file cannot be moved; a cancelled caller
     * leaves nothing behind. The caller's own time limit is the caller's (cancel this coroutine).
     */
    suspend fun keep(
        key: String,
        id: String,
        quality: String?,
        destination: File,
        onProgress: (written: Long, total: Long) -> Unit = { _, _ -> },
    ): MornyeKept = slots.withPermit {
        val started = engine.startDownload(key, id, quality, forPlayback = false)
        try {
            val done = awaitDone(started.token, onProgress)
            val file = File(done.file ?: throw MornyeException(MornyeTrouble.Failed("the song has no file")))
            if (engine.isInReadyCache(file)) throw IOException("The song is in the cache and is not moved from it")
            move(file, destination)
            MornyeKept(destination, done.codec, done.quality)
        } finally {
            // Whatever happened: the job goes (a download still running stops, the work folder is removed).
            withContext(NonCancellable) { runCatching { engine.release(started.token) } }
        }
    }

    private suspend fun awaitDone(token: String, onProgress: (Long, Long) -> Unit): MornyeDownload {
        var lastProgress = System.nanoTime()
        var seenWritten = -1L
        var seenStage: String? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val now = engine.status(token)
            now.failure?.let { throw MornyeException(it) }
            if (now.finished && now.done) return now
            if (now.finished) throw MornyeException(MornyeTrouble.Failed("the song did not finish"))
            onProgress(now.written, now.total ?: 0L)
            val queued = now.stage.equals("queued", ignoreCase = true)
            if (queued || now.written > seenWritten || now.stage != seenStage) {
                seenWritten = maxOf(seenWritten, now.written)
                seenStage = now.stage
                lastProgress = System.nanoTime()
            } else if ((System.nanoTime() - lastProgress) / 1_000_000 > stallMs) {
                throw MornyeException(MornyeTrouble.Failed("the song stopped coming in"))
            }
            delay(pollMs)
        }
    }

    /** Moves [from] to [to]: a rename on one volume, else a copy then a delete; the engine's folder is removed on release. */
    private fun move(from: File, to: File) {
        to.parentFile?.mkdirs()
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            try {
                Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
                runCatching { from.delete() }
            } catch (copy: IOException) {
                runCatching { to.delete() }
                throw IOException("The song could not be moved")
            }
        }
    }

    companion object {
        const val POLL_MS = 500L

        /** A running download that writes nothing for this long is given up. */
        const val STALL_MS = 90_000L
    }
}
