package com.stash.core.media.streaming

import com.stash.core.addons.AddonRegistry
import com.stash.core.addons.InstalledAddon
import com.stash.core.data.prefs.DataSaver
import com.stash.data.download.lossless.LosslessSourceHealthGate
import com.stash.data.download.lossless.addon.AddonRefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * How long a URL with [ttlMs] left may still be handed out: its lifetime minus a
 * margin of a tenth of it, at most [MAX_EXPIRY_MARGIN_MS].
 *
 * The URL is opened now but re-opened at every seek outside the buffer and every
 * dropped connection for the rest of the song. Served up to its exact expiry, one
 * that ran out seconds after the first open 403'd on the first reconnect, and a
 * placeholder item has no refresh layer: the error went to the cascade guard as an
 * audible retry. A URL this close to its end is re-resolved instead.
 */
internal fun usableLifetimeMs(ttlMs: Long): Long = ttlMs - minOf(MAX_EXPIRY_MARGIN_MS, ttlMs / 10)

/** Longest margin [usableLifetimeMs] keeps: about the length of a song. */
private const val MAX_EXPIRY_MARGIN_MS = 5 * 60_000L

/**
 * A lossless link: FLAC or ALAC from a relay (a Tidal hi-res manifest included), or the user's own
 * cloud file. What Data saver keeps off a metered network ([StreamUrlCache.get]). Tidal's AAC,
 * JioSaavn, YouTube, SoundCloud and a Qobuz MP3 are lossy.
 */
internal fun StreamUrl.isLosslessLink(): Boolean =
    codec.equals("flac", ignoreCase = true) || codec.equals("alac", ignoreCase = true) ||
        (bitsPerSample ?: 0) > 0 || origin == CloudCopyFinder.ORIGIN

/**
 * Bounded, monotonic-TTL cache for resolved stream URLs, keyed by track id.
 *
 * Two design properties matter, both learned the hard way:
 *
 * 1. **Bounded (LRU).** A long shuffle session streams hundreds of distinct
 *    tracks; an unbounded map would accumulate one entry per track id for
 *    the life of the process and never release them (signed URLs are only
 *    ~1 h-lived, so the entries are pure waste once stale). The cache is
 *    capped at [MAX_ENTRIES] and evicts least-recently-used entries — the
 *    working set (current queue + prefetch window) is tens of tracks, so
 *    the cap is never a functional limit, only a memory ceiling.
 *
 * 2. **Monotonic expiry.** Each [StreamUrl.expiresAtMs] is an ABSOLUTE
 *    wall-clock instant baked into the CDN signature (`etsp`). Deciding
 *    validity by comparing that against `System.currentTimeMillis()` makes
 *    the cache hostage to the device wall clock: an NTP correction, a
 *    timezone change, or a manual clock change could make a dead URL look
 *    valid (→ a 403 the user sees as "won't play") or evict a good one
 *    early. Instead we convert the server's absolute expiry into a
 *    DURATION once at insert (using the wall clock that one time) and then
 *    count it down against a MONOTONIC clock ([elapsedMsProvider],
 *    `System.nanoTime()`), which no clock change can perturb. The returned
 *    [StreamUrl] still carries the original absolute `expiresAtMs` for
 *    downstream callers (e.g. the prefetch freshness check) — only the
 *    cache's own serve/evict decision is monotonic.
 *
 * Concurrency: Media3 reads URLs on a player thread while UI/ViewModel
 * code writes on main; tests drive the clocks on the calling thread. All
 * access goes through `synchronized(lock)` over a single access-ordered
 * [LinkedHashMap], which gives both the LRU recency update on read and
 * atomic per-key reads/writes.
 *
 * 3. **No lossless link under Data saver.** [get] won't hand out a lossless
 *    link ([isLosslessLink]) while Data saver is in effect (the switch is on
 *    and the network is metered, [DataSaver.appliesNow]); it drops it and the
 *    caller resolves again, under the Data saver chain. Every reader comes
 *    through here (a tap, the look-ahead, the placeholder's resolve at play,
 *    the DASH routing), so a FLAC link saved on Wi-Fi, or by a resolve that
 *    started on Wi-Fi and finished after the phone moved to mobile data,
 *    never plays on mobile data. [StreamQualityPolicy] also clears the whole
 *    cache the moment the network or the switch changes the decision.
 *
 * The [nowMsProvider] / [elapsedMsProvider] seams exist so tests can drive
 * both clocks deterministically without `Thread.sleep`. They're
 * `internal var` so test code can swap them without going through the
 * constructor. Tests build it with no Data saver through the internal
 * no-argument constructor.
 */
/**
 * Stands for "no add-on registry" in [StreamUrlCache]: hand-built graphs and tests, where every
 * add-on's link is served. The app's cache is given the real registry.
 */
internal object NoAddonGate : AddonRegistry {
    override val addons: StateFlow<List<InstalledAddon>> = MutableStateFlow(emptyList())
}

@Singleton
class StreamUrlCache @Inject constructor(
    private val dataSaver: DataSaver,
    /** The add-ons that are on: an add-on's link is served only while its add-on is among them ([addonIsOn]). */
    private val addons: AddonRegistry = NoAddonGate,
    /**
     * The content-health gate: an add-on set aside there (the player refused its stream, or a
     * download its file) has none of its links served until its cooldown ends ([addonIsOn]).
     */
    private val health: LosslessSourceHealthGate? = null,
) {
    /** No Data saver: for tests and hand-built graphs. */
    internal constructor() : this(DataSaver.Off)

    /** Wall clock — used ONCE per entry, at insert, to derive its TTL. */
    internal var nowMsProvider: () -> Long = System::currentTimeMillis

    /**
     * Monotonic clock for the cache's own validity window. `System.nanoTime()`
     * is monotonic on both the JVM and Android (CLOCK_MONOTONIC) and, unlike
     * `SystemClock.elapsedRealtime()`, carries no Android-framework dependency
     * so this stays a plain-JVM-testable class.
     */
    internal var elapsedMsProvider: () -> Long = { System.nanoTime() / 1_000_000L }

    private class Entry(val url: StreamUrl, val expiryElapsedMs: Long)

    private val lock = Any()

    private val cache = object : LinkedHashMap<Long, Entry>(
        /* initialCapacity = */ 16,
        /* loadFactor = */ 0.75f,
        /* accessOrder = */ true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Entry>): Boolean =
            size > MAX_ENTRIES
    }

    /**
     * The entry, until its usable lifetime ([usableLifetimeMs]) runs out. Stale entries are evicted.
     */
    fun get(trackId: Long): StreamUrl? {
        val url = synchronized(lock) {
            val entry = cache[trackId] ?: return null
            if (elapsedMsProvider() < entry.expiryElapsedMs) {
                entry.url
            } else {
                cache.remove(trackId)
                return null
            }
        }
        // An add-on's link is served only while that add-on is on.
        if (!addonIsOn(url)) {
            synchronized(lock) { if (cache[trackId]?.url === url) cache.remove(trackId) }
            return null
        }
        // Outside the lock: appliesNow asks the system for the network. Only a lossless entry
        // pays for that question, and it is dropped only if a newer put hasn't replaced it.
        if (url.isLosslessLink() && dataSaver.appliesNow()) {
            synchronized(lock) { if (cache[trackId]?.url === url) cache.remove(trackId) }
            return null
        }
        return url
    }

    /**
     * Whether [url] may still be handed out: always, unless it came from an add-on that is no longer
     * on. Removed, switched off, turned off by Stash or held for any other reason, an add-on is not
     * asked again. What it handed out before must not be played again either, for the hour a link
     * can live here: that fetch goes to a host the add-on chose, after the user (or Stash) said
     * stop. The entry is dropped and the next reader resolves afresh, without that add-on. A song
     * that is already playing has its link in the player and plays to its end. The same while the
     * add-on is set aside ([health]): a link it handed out before its stream was refused is not
     * played either, nor one a resolve already under way puts here after.
     */
    private fun addonIsOn(url: StreamUrl): Boolean = isServable(url)

    /**
     * Whether [url] may be played now: true unless an add-on answered it and that add-on is no longer
     * on or is set aside ([addonIsOn]). For a link fresh from a resolve, which never passed through
     * [get]: an add-on removed while it was answering (an unofficial one may take 6 s) must not be
     * played either (review-888 m1). Any thread.
     */
    fun isServable(url: StreamUrl): Boolean = isServableOrigin(url.origin)

    /**
     * [isServable] by the source alone: false for an add-on's origin (`addon:<id>`) whose add-on is
     * not on or is set aside. For a link the player already holds, whose stream is known only by its
     * origin (review-888 R2-m3). Any thread.
     */
    fun isServableOrigin(origin: String?): Boolean {
        if (origin == null) return true
        if (!origin.startsWith(AddonStreamRung.ORIGIN_PREFIX)) return true
        if (health?.isDegraded(origin) == true) return false
        if (addons === NoAddonGate) return true
        val id = origin.removePrefix(AddonStreamRung.ORIGIN_PREFIX)
        return addons.generic().any { it.id == id }
    }

    /**
     * Drops every link [origin] handed out (an add-on that left, or was set aside), now rather than
     * when each is next read. Returns the songs whose link it was.
     */
    fun invalidateOrigin(origin: String): Set<Long> = synchronized(lock) {
        val gone = cache.entries.filter { it.value.url.origin == origin }.mapTo(HashSet()) { it.key }
        gone.forEach(cache::remove)
        gone
    }

    /**
     * Every link of a source that only ever stands in for a lossless one (YouTube, JioSaavn) is for the play it has now only
     * ([forThisPlayOnly]): a source that could have the songs in lossless is here again (a Mornye extension that passed its
     * page), so their next play asks. Marked, not dropped: the song playing, and the next one read ahead, may still open
     * theirs again (a seek), and have to get the same file. The mark's time is as long as an extension's that gave no answer
     * ([AddonRefs.UNANSWERED_AGAIN_MS]): a stall in the song playing does not swap it.
     */
    fun standInsForThisPlayOnly() = synchronized(lock) {
        val until = nowMsProvider() + AddonRefs.UNANSWERED_AGAIN_MS
        for (entry in cache.entries) {
            val url = entry.value.url
            if (url.forThisPlayOnly || (url.origin != YouTubeStreamResolver.ORIGIN && url.origin != JioSaavnStreamResolver.ORIGIN)) continue
            entry.setValue(Entry(url.copy(losslessBusyUntilMs = until), entry.value.expiryElapsedMs))
        }
    }

    fun put(trackId: Long, url: StreamUrl) {
        // Convert the server's absolute expiry into a remaining-lifetime
        // duration using the wall clock this once, then anchor it to the
        // monotonic clock. A non-positive TTL means the URL is already
        // expired by the wall clock at insert — don't cache a dead entry.
        val ttlMs = usableLifetimeMs(url.expiresAtMs - nowMsProvider())
        if (ttlMs <= 0L) {
            synchronized(lock) { cache.remove(trackId) }
            return
        }
        val entry = Entry(url, expiryElapsedMs = elapsedMsProvider() + ttlMs)
        synchronized(lock) { cache[trackId] = entry }
        _found.tryEmit(trackId)
    }

    private val _found = kotlinx.coroutines.flow.MutableSharedFlow<Long>(
        extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    /**
     * Each track a link was just stored for: Tuning measures a piece of a stream once the player's own resolve
     * (or its look-ahead) has found it, and never asks for a link itself ([com.stash.core.media.tuning.SongPieces]).
     */
    val found: kotlinx.coroutines.flow.SharedFlow<Long> get() = _found

    fun invalidate(trackId: Long) {
        synchronized(lock) { cache.remove(trackId) }
    }

    /**
     * Drop every entry. Entries are keyed by track id alone, so a URL minted for one
     * streaming tier would otherwise be served for up to its TTL after the effective
     * tier changed. [StreamQualityPolicy], the one caller, clears it when its decision changes.
     */
    fun clear() {
        synchronized(lock) { cache.clear() }
    }

    private companion object {
        /**
         * LRU ceiling. The functional working set (active queue + prefetch
         * window) is tens of entries; this is a memory bound, not a
         * behavioural one. Each entry is a small [StreamUrl] (~hundreds of
         * bytes), so 512 caps the cache well under ~200 KB.
         */
        private const val MAX_ENTRIES = 512
    }
}
