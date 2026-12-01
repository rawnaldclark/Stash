package com.stash.core.mornye

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Songs being played from extensions: the link between a stream URL the app hands the player (`stash-mornye://play/<handle>`)
 * and the engine's download jobs.
 *
 * Why not put the engine's job token in the URL: the player opens one data source per song and OPENS IT AGAIN at a byte
 * position for every seek and every dropped read, and the app keeps a stream URL for half an hour. A job token that dies
 * when the first open is closed would break all of that, and one that is never released would keep a song pinned for good
 * (the cache cap cannot evict a song a job holds). So a URL names a *song* by a handle of its own, and this class keeps
 * the job behind it exactly as long as someone needs it:
 *
 * - [prepare] starts the download, waits until it can be read, and leaves it *pending* for [pendingMs]: a stream that is
 *   resolved and never played (a look-ahead the listener skips, an answer held for a lower quality) lets its job go then.
 * - [open] takes a [MornyeLease] on it (the job is started again if it was let go: the song is then in the ready cache and
 *   starts at once). While a lease is out the job stays. When the last one is closed the job stays [graceMs] more (the
 *   player closes and re-opens at a seek), then it goes: a download still running is cancelled, and the song stays in the
 *   cache for the next play.
 *
 * What a handle names ([key], [id], quality) is kept for as long as the stream URL may be used, a few hundred songs.
 */
class MornyePlays(
    private val engine: MornyeEngine,
    private val scope: CoroutineScope,
    private val pendingMs: Long = PENDING_MS,
    private val graceMs: Long = GRACE_MS,
    private val songsKept: Int = SONGS_KEPT,
) {
    /** A song a stream URL names, and the job behind it, if there is one. */
    private class Entry(val key: String, val id: String, val quality: String?) {
        val lock = Mutex()
        var jobToken: String? = null
        var download: MornyeDownload? = null
        var leases = 0
        var timer: Job? = null
    }

    /** What [prepare] made: the handle for the URL, and how the download stood when it could be read. */
    class Prepared(val handle: String, val download: MornyeDownload) {
        /** The address the player opens. */
        val uri: String get() = URI_PREFIX + handle
    }

    private val tableLock = Mutex()
    private val entries = LinkedHashMap<String, Entry>()

    /**
     * Starts the song [id] of the extension [key] for playing and waits (at most [waitMs]) until it can be read. Throws
     * [MornyeException] when it fails or takes too long (the job is let go first); a cancelled caller lets it go too.
     */
    suspend fun prepare(key: String, id: String, quality: String?, waitMs: Long): Prepared {
        val started = engine.startDownload(key, id, quality, forPlayback = true)
        val ready = try {
            engine.awaitPlayable(started.token, waitMs)
        } catch (e: CancellationException) {
            letGo(started.token)
            throw e
        } catch (e: MornyeException) {
            letGo(started.token)
            throw e
        }
        if (!ready.playable) {
            letGo(started.token)
            throw MornyeException(MornyeTrouble.Failed("the song took too long to download"))
        }
        val handle = newHandle()
        val entry = Entry(key, id, quality).apply {
            jobToken = started.token
            download = ready
        }
        entry.timer = scope.launch { expireAfter(entry, pendingMs) }
        val evicted = tableLock.withLock {
            entries[handle] = entry
            evictOldIdle()
        }
        evicted.forEach { letGo(it) }
        return Prepared(handle, ready)
    }

    /**
     * Takes a lease on the song a handle names, starting it again if its job was let go (waiting at most [waitMs]). Throws
     * [IOException] for a handle that is not known (a URL from an earlier run) and [MornyeException] when the song cannot be had.
     */
    suspend fun open(handle: String, waitMs: Long = REOPEN_WAIT_MS): MornyeLease {
        val entry = tableLock.withLock { entries[handle] } ?: throw IOException("This Mornye stream is not known any more")
        entry.lock.withLock {
            entry.timer?.cancel()
            entry.timer = null
            if (entry.jobToken == null) {
                // Let go earlier: the song is in the ready cache (or is fetched again).
                val started = engine.startDownload(entry.key, entry.id, entry.quality, forPlayback = true)
                val ready = try {
                    engine.awaitPlayable(started.token, waitMs)
                } catch (e: CancellationException) {
                    letGo(started.token)
                    throw e
                } catch (e: MornyeException) {
                    letGo(started.token)
                    throw e
                }
                if (!ready.playable) {
                    letGo(started.token)
                    throw MornyeException(MornyeTrouble.Failed("the song took too long to download"))
                }
                entry.jobToken = started.token
                entry.download = ready
            }
            entry.leases++
            return MornyeLease(handle, entry.jobToken!!, entry.download!!) { returned(entry) }
        }
    }

    /** A lease was closed: the last one starts the grace period. */
    private fun returned(entry: Entry) {
        scope.launch {
            entry.lock.withLock {
                entry.leases = (entry.leases - 1).coerceAtLeast(0)
                if (entry.leases == 0) {
                    entry.timer?.cancel()
                    entry.timer = scope.launch { expireAfter(entry, graceMs) }
                }
            }
        }
    }

    /** After [ms], if no lease is out, lets the job go (a running download is cancelled; the song stays cached). */
    private suspend fun expireAfter(entry: Entry, ms: Long) {
        delay(ms)
        val token = entry.lock.withLock {
            if (entry.leases > 0) return
            entry.jobToken.also {
                entry.jobToken = null
                entry.timer = null
            }
        }
        token?.let { letGo(it) }
    }

    /** The oldest songs beyond [songsKept] that nobody holds; their jobs are returned to be let go. Call with [tableLock] held. */
    private fun evictOldIdle(): List<String> {
        val gone = mutableListOf<String>()
        val it = entries.entries.iterator()
        while (entries.size > songsKept && it.hasNext()) {
            val (_, entry) = it.next()
            if (entry.leases > 0) continue
            entry.timer?.cancel()
            entry.jobToken?.let(gone::add)
            it.remove()
        }
        return gone
    }

    /** Lets an engine job go whatever the state of the caller: never throws, never skipped by a cancellation. */
    private suspend fun letGo(token: String) {
        withContext(NonCancellable) { runCatching { engine.release(token) } }
    }

    /** Lets every job go (the engine is closing, or Mornye was switched off). */
    suspend fun releaseAll() {
        val all = tableLock.withLock { entries.values.toList().also { entries.clear() } }
        for (entry in all) {
            entry.timer?.cancel()
            val token = entry.lock.withLock { entry.jobToken.also { entry.jobToken = null } }
            token?.let { letGo(it) }
        }
    }

    private fun newHandle(): String = java.util.UUID.randomUUID().toString().replace("-", "")

    companion object {
        /** The scheme of a stream URL for the player. */
        const val SCHEME = "stash-mornye"
        const val URI_PREFIX = "$SCHEME://play/"

        /** A stream that is made and not played lets its job go after this. */
        const val PENDING_MS = 2 * 60_000L

        /** After the last lease closes, the job stays this long: a seek closes and opens the source again. */
        const val GRACE_MS = 30_000L

        /** Songs a URL can still name. */
        const val SONGS_KEPT = 128

        /** How long opening a song whose job was let go waits for it to be readable. */
        const val REOPEN_WAIT_MS = 30_000L

        /** The handle in a stream URL of ours, or null. */
        fun handleOf(uri: String): String? = uri.takeIf { it.startsWith(URI_PREFIX) }?.removePrefix(URI_PREFIX)?.substringBefore('?')?.takeIf { it.isNotEmpty() }
    }
}

/**
 * A claim on a song being played: the engine job to read from ([token]) and how the download stood. Closing it (idempotent,
 * any thread) is how the player says it is done: every way out of a data source must do so, or the song stays pinned.
 */
class MornyeLease internal constructor(
    val handle: String,
    /** The engine job to [MornyeEngine.readAt] from. */
    val token: String,
    val download: MornyeDownload,
    private val onClose: () -> Unit,
) {
    @Volatile
    var closed: Boolean = false
        private set

    fun close() {
        if (closed) return
        synchronized(this) {
            if (closed) return
            closed = true
        }
        onClose()
    }
}
