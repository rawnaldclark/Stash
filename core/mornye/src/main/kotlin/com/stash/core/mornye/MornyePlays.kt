package com.stash.core.mornye

import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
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
 * - [prepare] starts the download, waits until it can be read, and leaves it *pending*: a stream that is resolved and never
 *   played (a look-ahead the listener skips, an answer held for a lower quality) lets its job go after [pendingMs] — unless
 *   the song is still downloading, then it is let finish into the ready cache first, and let go when it has.
 * - [open] takes a [MornyeLease] on it (the job is started again if it was let go: the song is then in the ready cache and
 *   starts at once). While a lease is out the job stays. Opening one song lets go of the pending jobs of songs that were
 *   never played, all but the newest (a look-ahead for the next song is wanted; a pile of skipped ones is not).
 * - When the last lease is closed the job stays [graceMs] more (the player closes and re-opens at a seek), then it goes: a
 *   download still running is cancelled, and a finished song stays in the cache for the next play.
 * - A song that cannot be read yet when [prepare] gives up waiting (an extension whose service takes its time, a slow
 *   network) goes on coming in for the next ask of it, where [mayFinish] allows it: one song per extension, for [lateMs] at
 *   most. The next ask takes over where it is, or finds the song whole in the ready cache; without this every ask would
 *   start it from nothing and give up at the same point. [prepare] says so with [MornyeNotReadyYet].
 * - A read that fails kills the job for good: the lease reports it ([MornyeLease.failed]) and the next open starts again.
 *
 * What a handle names ([key], [id], quality) is kept for as long as the stream URL may be used, a few hundred songs.
 * Every engine call here is made under the lock of the one song it is about.
 */
class MornyePlays(
    private val engine: MornyeEngine,
    private val scope: CoroutineScope,
    private val pendingMs: Long = PENDING_MS,
    private val graceMs: Long = GRACE_MS,
    private val songsKept: Int = SONGS_KEPT,
    /** How often a look-ahead that is still downloading is looked at, after its pending time. */
    private val runningCheckMs: Long = RUNNING_CHECK_MS,
    /** Whether a song nobody waits for any more may go on downloading (not on mobile data). */
    private val mayFinish: () -> Boolean = { true },
    /** How long such a song may go on. */
    private val lateMs: Long = LATE_MS,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** A song a stream URL names, and the job behind it, if there is one. */
    private class Entry(val key: String, val id: String, val quality: String?, val seq: Long) {
        val lock = Mutex()

        /** The engine job behind the song. Atomic so a failed read can drop it at once, without waiting for [lock]. */
        val job = java.util.concurrent.atomic.AtomicReference<String?>(null)
        var download: MornyeDownload? = null
        var leases = 0

        /** A lease was ever taken: the song was (or is being) played, so it is not a look-ahead any more. */
        var opened = false
        var timer: Job? = null
    }

    /** What [prepare] made: the handle for the URL, and how the download stood when it could be read. */
    class Prepared(val handle: String, val download: MornyeDownload) {
        /** The address the player opens. */
        val uri: String get() = URI_PREFIX + handle
    }

    /** A song that was not readable in time and is still coming in, for the next ask of it. */
    private class Late(val id: String, val quality: String?, val token: String) {
        @Volatile var timer: Job? = null
    }

    /** By extension: one song each, so an extension that hangs holds one engine slot and no more. */
    private val late = java.util.concurrent.ConcurrentHashMap<String, Late>()

    /** Why a song's stream could not be opened, when ([open]), and whether its extension had to be verified again then. */
    private class Lost(val trouble: MornyeTrouble, val atNs: Long, val waited: Boolean)

    /** By extension and song: what [prepare] answers at once for a while, so another source fills in without a second wait. */
    private val lost = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, Lost>()

    /** When a song could last not be opened, null: never. Nothing sounds then, so whatever is asked next has to be quick. */
    @Volatile private var lastLostNs: Long? = null

    private val leasesOut = java.util.concurrent.atomic.AtomicInteger()

    /** Plays being started right now ([prepare], and [open] starting a let-go song again): a play about to need a slot. */
    private val preparing = java.util.concurrent.atomic.AtomicInteger()
    private val lastPreparedNs = AtomicLong(0)

    /**
     * Whether a play is going on or about to (one is being started, a lease is out, or a song was prepared a moment ago):
     * downloads to keep leave the engine's download slots to it ([MornyeKeeper]).
     */
    fun isBusy(): Boolean {
        if (preparing.get() > 0) return true
        if (leasesOut.get() > 0) return true
        val last = lastPreparedNs.get()
        return last != 0L && System.nanoTime() - last < BUSY_AFTER_PREPARE_NS
    }

    /**
     * A finished song of a play ([key], [id], [quality]) whose file is in the song cache and is really that quality, else
     * null. For keeping it: the file is COPIED out of the cache by the keeper (the cache owns it), so the song is not
     * downloaded again. The cache is keyed by song, so the quality of the file is checked here too, never taken from what
     * was asked for. Never throws: any trouble reading the job says "not there".
     *
     * Where a play's job is still held, its state is used. Where it was let go (the file stays in the cache), the song is asked
     * for again as a play: a hit answers at once from the cache; anything else (the cache dropped it) is not wanted, so
     * that job is let go at once.
     */
    suspend fun cachedSong(key: String, id: String, quality: String?): CachedSong? {
        if (quality == null) return null
        val songs = tableLock.withLock { entries.values.filter { it.key == key && it.id == id && it.quality == quality } }
        if (songs.isEmpty()) return null
        for (token in songs.mapNotNull { it.job.get() }) {
            val now = try {
                engine.status(token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                continue
            }
            if (usable(now, quality)) return CachedSong(now)
        }
        val asked = try {
            engine.startDownload(key, id, quality, forPlayback = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        if (usable(asked, quality)) return CachedSong(asked) { letGo(asked.token) }
        letGo(asked.token)
        return null
    }

    private fun usable(now: MornyeDownload, quality: String): Boolean {
        val file = now.file?.let(::File) ?: return false
        return now.finished && now.done && now.failure == null && now.quality == quality && file.isFile && engine.isInReadyCache(file)
    }

    private val tableLock = Mutex()
    private val entries = LinkedHashMap<String, Entry>()
    private val sequence = AtomicLong()

    /**
     * Starts the song [id] of the extension [key] for playing and waits (at most [waitMs]) until it can be read. Throws
     * [MornyeException] when it fails or takes too long (the job is let go first); a cancelled caller lets it go too.
     * [MornyeNotReadyYet]: it takes too long and nothing is wrong. Where it may, it goes on coming in for the next ask of the
     * same song ([leaveLate]); that alone is said once per song. Else it was still moving when the wait ended ([movedOn]): a big
     * file, a slow network, another song of the extension coming in beside it. One that stood still is told it took too long.
     *
     * After a song could not be opened ([open]) nothing sounds, and this is asked for what fills in: that song gets the same
     * answer again at once ([lostTo]), and any other a short wait ([FILL_IN_WAIT_MS]: enough for one that is on the phone).
     */
    suspend fun prepare(key: String, id: String, quality: String?, waitMs: Long): Prepared {
        lostTo(key, id)?.let { throw MornyeException(it) }
        val fillsIn = lastLostNs?.let { nanoTime() - it < FILL_IN_FOR_NS } == true
        return prepareWithin(key, id, quality, if (fillsIn) waitMs.coerceAtMost(FILL_IN_WAIT_MS) else waitMs)
    }

    /**
     * Why the song [id] of [key] could not be opened a while ago ([LOST_FOR_NS]), or null when it may be asked for. An extension
     * that had to be verified again is asked as soon as it is.
     */
    private fun lostTo(key: String, id: String): MornyeTrouble? {
        val was = lost[key to id] ?: return null
        val over = nanoTime() - was.atNs >= LOST_FOR_NS || (was.waited && !waits(key))
        if (over) lost.remove(key to id, was)
        return was.trouble.takeUnless { over }
    }

    /** Whether the extension [key], as last read, needs its page passed (or a sign-in) before it gives songs. */
    private fun waits(key: String): Boolean = engine.installed.value.firstOrNull { it.key == key }?.access?.ready == false

    /**
     * The stream of [entry] could not be opened: noted, and the extensions are read again, so one whose verification ran out
     * leaves the sources, and what the queue holds of it is looked up anew. Whatever the trouble was called: an extension's own
     * words for this ("Verification required", Amazon Music's) are not always what the engine takes for it.
     */
    private suspend fun noteLost(entry: Entry, trouble: MornyeTrouble) {
        try {
            engine.refreshState()
        } catch (e: MornyeException) {
            // Read again at the next change; until then the song's own note answers for it.
        }
        val now = nanoTime()
        lost.entries.removeIf { now - it.value.atNs >= LOST_FOR_NS }
        lost[entry.key to entry.id] = Lost(trouble, now, waited = waits(entry.key))
        lastLostNs = now
    }

    private suspend fun prepareWithin(key: String, id: String, quality: String?, waitMs: Long): Prepared {
        // Counted from before the download is asked for until it is readable, so a keep starting in between sees a play.
        preparing.incrementAndGet()
        val started: MornyeDownload
        val ready: MornyeDownload
        var moving = false
        try {
            val joined = takeLate(key, id, quality)
            started = joined ?: engine.startDownload(key, id, quality, forPlayback = true)
            ready = try {
                val half = engine.awaitPlayable(started.token, waitMs / 2, stopsWithCaller = joined == null)
                if (half.playable || half.finished) {
                    half
                } else {
                    engine.awaitPlayable(started.token, waitMs - waitMs / 2, stopsWithCaller = joined == null).also { moving = it.movedOn(half) }
                }
            } catch (e: CancellationException) {
                // One that was already coming in for the next ask still is.
                if (joined == null || !leaveLate(key, id, quality, started.token)) letGo(started.token)
                throw e
            } catch (e: MornyeException) {
                letGo(started.token)
                throw e
            }
            if (!ready.playable) {
                val goesOn = !ready.finished && leaveLate(key, id, quality, started.token)
                if (!goesOn) letGo(started.token)
                if ((goesOn && joined == null) || moving) throw MornyeNotReadyYet()
                throw MornyeException(MornyeTrouble.Failed("the song took too long to download"))
            }
        } finally {
            preparing.decrementAndGet()
        }
        lastPreparedNs.set(System.nanoTime().let { if (it == 0L) 1L else it })
        val handle = newHandle()
        val entry = Entry(key, id, quality, sequence.incrementAndGet()).apply {
            job.set(started.token)
            download = ready
        }
        entry.timer = scope.launch { expireAfter(entry, pendingMs, keepRunning = true) }
        val evicted = tableLock.withLock {
            entries[handle] = entry
            evictOldIdle()
        }
        evicted.forEach { letGo(it) }
        return Prepared(handle, ready)
    }

    /** More of the song has come in since [before]. A song in pieces says only how far along it is, not how many bytes. */
    private fun MornyeDownload.movedOn(before: MornyeDownload): Boolean =
        written > before.written || (percent ?: 0.0) > (before.percent ?: 0.0)

    /** The song [id] of [key] at [quality] when it is still coming in from an ask before ([leaveLate]), or came whole since. */
    private suspend fun takeLate(key: String, id: String, quality: String?): MornyeDownload? {
        val song = late[key]?.takeIf { it.id == id && it.quality == quality } ?: return null
        if (!late.remove(key, song)) return null
        song.timer?.cancel()
        val now = try {
            engine.status(song.token)
        } catch (e: CancellationException) {
            letGo(song.token)
            throw e
        } catch (e: MornyeException) {
            null
        }
        if (now != null && now.failure == null && (now.playable || !now.finished)) return now
        // It failed meanwhile: a new start may go better.
        letGo(song.token)
        return null
    }

    /**
     * Leaves the job [token] coming in for the next ask of its song, for [lateMs] at most, then lets it go (the file stays in
     * the ready cache when it is whole). False, and nothing done, when it may not go on, or the extension has another such song.
     */
    private fun leaveLate(key: String, id: String, quality: String?, token: String): Boolean {
        if (!mayFinish()) return false
        val song = Late(id, quality, token)
        if (late.putIfAbsent(key, song) != null) return false
        song.timer = scope.launch {
            val end = System.nanoTime() + lateMs * 1_000_000
            while (System.nanoTime() < end && mayFinish()) {
                delay(runningCheckMs.coerceAtMost(lateMs))
                val finished = try {
                    engine.status(token).finished
                } catch (e: MornyeException) {
                    true
                }
                if (finished) break
            }
            // Taken over by an ask meanwhile: its own to let go.
            if (late.remove(key, song)) letGo(token)
        }
        return true
    }

    /**
     * Takes a lease on the song a handle names, starting it again if its job was let go (waiting at most [waitMs]). Throws
     * [IOException] for a handle that is not known (a URL from an earlier run) and [MornyeException] when the song cannot be had:
     * [prepare] knows of that for a while, so the source after it fills in at once.
     */
    suspend fun open(handle: String, waitMs: Long = REOPEN_WAIT_MS): MornyeLease {
        val entry = tableLock.withLock { entries[handle] } ?: throw IOException("This Mornye stream is not known any more")
        return try {
            openEntry(handle, entry, waitMs)
        } catch (e: MornyeException) {
            noteLost(entry, e.trouble)
            throw e
        }
    }

    private suspend fun openEntry(handle: String, entry: Entry, waitMs: Long): MornyeLease {
        val lease = entry.lock.withLock {
            entry.timer?.cancel()
            entry.timer = null
            // Read once: a failed read may drop the job at any moment, and the lease must get the token this open decided on.
            val existing = entry.job.get()
            val token = if (existing != null) {
                existing
            } else {
                // Let go earlier (or died): the song is in the ready cache, or is fetched again. Counted as a play being
                // started, so a keep starting meanwhile leaves it the slots.
                preparing.incrementAndGet()
                try {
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
                    entry.job.set(started.token)
                    entry.download = ready
                    started.token
                } finally {
                    preparing.decrementAndGet()
                }
            }
            entry.leases++
            leasesOut.incrementAndGet()
            entry.opened = true
            MornyeLease(handle, token, entry.download!!, { returned(entry) }, { died(entry, it) })
        }
        letGoStalePending(except = entry)
        return lease
    }

    /** A lease was closed: the last one starts the grace period. */
    private fun returned(entry: Entry) {
        leasesOut.decrementAndGet()
        scope.launch {
            entry.lock.withLock {
                entry.leases = (entry.leases - 1).coerceAtLeast(0)
                if (entry.leases == 0) {
                    entry.timer?.cancel()
                    entry.timer = scope.launch { expireAfter(entry, graceMs, keepRunning = false) }
                }
            }
        }
    }

    /**
     * A read of the job [token] failed for good. The job is dropped from the song AT ONCE (a compare-and-set, no lock to
     * wait for), so an open that comes next starts the song again and is never handed the dead job; the engine's release
     * of it follows.
     */
    private fun died(entry: Entry, token: String) {
        if (!entry.job.compareAndSet(token, null)) return
        scope.launch { letGo(token) }
    }

    /**
     * After [ms], if no lease is out, lets the job go (a running download is cancelled; the song stays cached). With
     * [keepRunning] a download that is still coming in is left to finish into the cache first, and let go when it has
     * (or has failed).
     */
    private suspend fun expireAfter(entry: Entry, ms: Long, keepRunning: Boolean) {
        delay(ms)
        while (true) {
            val token = entry.lock.withLock {
                if (entry.leases > 0) return
                entry.job.get() ?: return
            }
            if (keepRunning) {
                val running = try {
                    !engine.status(token).finished
                } catch (e: CancellationException) {
                    throw e
                } catch (e: MornyeException) {
                    false
                }
                if (running) {
                    delay(runningCheckMs)
                    continue
                }
            }
            val gone = entry.lock.withLock {
                if (entry.leases > 0 || !entry.job.compareAndSet(token, null)) return
                entry.timer = null
                token
            }
            letGo(gone)
            return
        }
    }

    /**
     * Songs prepared and never played, but the newest one: a look-ahead for the next song is wanted, a pile of skipped ones
     * is not. Their jobs are let go (a running download is cancelled).
     */
    private suspend fun letGoStalePending(except: Entry) {
        val pending = tableLock.withLock { entries.values.filter { it !== except && !it.opened } }
        if (pending.size <= 1) return
        val newest = pending.maxByOrNull { it.seq }
        for (entry in pending) {
            if (entry === newest) continue
            val token = entry.lock.withLock {
                if (entry.opened || entry.leases > 0) return@withLock null
                entry.timer?.cancel()
                entry.timer = null
                entry.job.getAndSet(null)
            }
            token?.let { letGo(it) }
        }
    }

    /** The oldest songs beyond [songsKept] that nobody holds; their jobs are returned to be let go. Call with [tableLock] held. */
    private suspend fun evictOldIdle(): List<String> {
        val gone = mutableListOf<String>()
        val it = entries.entries.iterator()
        while (entries.size > songsKept && it.hasNext()) {
            val (_, entry) = it.next()
            // Under the song's own lock (table, then song: the one order used anywhere), but never waiting for it: a song
            // an open is busy with (it may wait 20 s for its job) is skipped, so eviction never holds an open up.
            if (!entry.lock.tryLock()) continue
            val taken = try {
                if (entry.leases > 0) {
                    false
                } else {
                    entry.timer?.cancel()
                    entry.job.getAndSet(null)?.let(gone::add)
                    true
                }
            } finally {
                entry.lock.unlock()
            }
            if (taken) it.remove()
        }
        return gone
    }

    /** Lets an engine job go whatever the state of the caller: never throws, never skipped by a cancellation. */
    private suspend fun letGo(token: String) {
        withContext(NonCancellable) { runCatching { engine.release(token) } }
    }

    /** Lets every job go (the engine is closing, or Mornye was switched off). */
    suspend fun releaseAll() {
        for (key in late.keys.toList()) {
            val song = late.remove(key) ?: continue
            song.timer?.cancel()
            letGo(song.token)
        }
        val all = tableLock.withLock { entries.values.toList().also { entries.clear() } }
        for (entry in all) {
            val token = entry.lock.withLock {
                entry.timer?.cancel()
                entry.job.getAndSet(null)
            }
            token?.let { letGo(it) }
        }
    }

    private fun newHandle(): String = java.util.UUID.randomUUID().toString().replace("-", "")

    companion object {
        /** The scheme of a stream URL for the player. */
        const val SCHEME = "stash-mornye"
        const val URI_PREFIX = "$SCHEME://play/"

        /** A stream that is made and not played lets its job go after this (a download still running first finishes). */
        const val PENDING_MS = 2 * 60_000L

        /** After the last lease closes, the job stays this long: a seek closes and opens the source again. */
        const val GRACE_MS = 5_000L

        /** How often a look-ahead still downloading is looked at, once its pending time is over. */
        const val RUNNING_CHECK_MS = 10_000L

        /** How long a song that was not readable in time may go on coming in: a hi-res song on a slow line, not a hung one. */
        const val LATE_MS = 3 * 60_000L

        /** A song prepared this recently still counts as a play about to start. */
        private const val BUSY_AFTER_PREPARE_NS = 30_000_000_000L

        /** Songs a URL can still name. */
        const val SONGS_KEPT = 128

        /** How long opening a song whose job was let go waits for it to be readable: as long as a first play does. */
        const val REOPEN_WAIT_MS = 20_000L

        /** How long a song that could not be opened is not asked for again: longer than most songs, as it may be the next one. */
        const val LOST_FOR_NS = 5 * 60_000_000_000L

        /** After a song could not be opened, what is asked for within this time is there to fill in for it... */
        const val FILL_IN_FOR_NS = 15_000_000_000L

        /** ...and waits no longer than this, as nothing sounds meanwhile. */
        const val FILL_IN_WAIT_MS = 4_000L

        /** The handle in a stream URL of ours, or null. */
        fun handleOf(uri: String): String? =
            uri.takeIf { it.startsWith(URI_PREFIX) }?.removePrefix(URI_PREFIX)?.substringBefore('?')?.takeIf { it.isNotEmpty() }
    }
}

/** [MornyePlays.prepare]: the song cannot be read yet, and is or was still coming in. Nothing is wrong with it: ask again in a while. */
class MornyeNotReadyYet : Exception("not ready yet")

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
    private val onFailed: (token: String) -> Unit = {},
) {
    @Volatile
    var closed: Boolean = false
        private set

    /** A read of this song failed for good: its job is let go, and the next open of the URL starts the song again. */
    fun failed() {
        onFailed(token)
    }

    fun close() {
        if (closed) return
        synchronized(this) {
            if (closed) return
            closed = true
        }
        onClose()
    }
}
