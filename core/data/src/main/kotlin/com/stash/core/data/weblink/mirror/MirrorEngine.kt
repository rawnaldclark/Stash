package com.stash.core.data.weblink.mirror

import android.util.Log
import com.stash.core.data.weblink.Base64Url
import com.stash.core.data.weblink.DeviceAuth
import com.stash.core.data.weblink.LogEntry
import com.stash.core.data.weblink.SnapshotMeta
import com.stash.core.data.weblink.SpaceInfo
import com.stash.core.data.weblink.SyncApi
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.SyncCryptoException
import com.stash.core.data.weblink.SyncEnvelope
import com.stash.core.data.weblink.SyncErrorCode
import com.stash.core.data.weblink.SyncResult
import com.stash.core.data.weblink.WebLinkCopy
import com.stash.core.data.weblink.WebLinkRepository
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.data.weblink.merge.FirstMerge
import com.stash.core.data.weblink.merge.LikeOrigins
import com.stash.core.data.weblink.merge.LikeRec
import com.stash.core.data.weblink.merge.LikeState
import com.stash.core.data.prefs.MirrorLikesPreference
import com.stash.core.data.weblink.merge.LikesMerge
import com.stash.core.data.weblink.merge.LikedSong
import com.stash.core.data.weblink.merge.PlVersion
import com.stash.core.data.weblink.merge.PlayOp
import com.stash.core.data.weblink.merge.PlayRec
import com.stash.core.data.weblink.merge.PlaylistMerge
import com.stash.core.data.weblink.merge.PlaysMerge
import com.stash.core.data.weblink.merge.PlaysState
import com.stash.core.data.weblink.merge.SyncHashes
import com.stash.core.data.weblink.merge.matchOccurrences
import com.stash.core.data.weblink.store.LinkIdentity
import com.stash.core.data.weblink.store.LinkedSpace
import com.stash.core.data.weblink.store.WebLinkStore
import com.stash.core.model.weblink.ClockOffset
import com.stash.core.model.weblink.Hlc
import com.stash.core.model.weblink.SongIdentity
import com.stash.core.model.weblink.SongIndex
import com.stash.core.model.weblink.SongKey
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** How a mirror run ended. */
sealed interface MirrorRun {
    /** Reached the service and did everything there was to do. */
    data object Done : MirrorRun

    /** This phone isn't linked (or was just unlinked). */
    data object NotLinked : MirrorRun

    /** Couldn't reach the service (or it asked to slow down): worth retrying later. Nothing is lost: the diff waits. */
    data class Retry(val message: String) : MirrorRun

    /** Stopped for a reason a retry soon won't fix (a newer format, a full space, a log only another device can compact). */
    data class Failed(val message: String) : MirrorRun
}

/** What Settings › Link Stash on the web › Mirror shows. */
data class MirrorStatus(
    val linked: Boolean = false,
    val config: MirrorConfig? = null,
    /** The first-merge question for likes, when it waits for an answer. */
    val question: LikesQuestion? = null,
    /** Likes are on, but this phone waits for a browser to share its own first. */
    val waiting: Boolean = false,
    val joined: Set<Kind> = emptySet(),
    val busy: Boolean = false,
    val problem: String? = null,
    /** Local time of the last run that reached the service. */
    val syncedAt: Long = 0,
    /** "Chrome on Windows", or "your browsers". */
    val otherName: String = OTHERS,
    /** Mirror id → this phone's playlist id, for the chooser. */
    val mirrored: Map<String, Long> = emptyMap(),
    /** Unlikes held back because one run would remove too many (N7): the listener sends or keeps them. */
    val heldRemovals: Int = 0,
    /** Of [heldRemovals], the unlikes that take imported (Spotify / YouTube-only) likes back out of the account. */
    val heldExternalRemovals: Int = 0,
    /** The change signal's digest of the library when the last push read it (S6); null when the last run didn't finish. */
    val pushDigest: String? = null,
    /** The last run reached the service and did everything there was to do (R-B1: only then is "changed meanwhile" asked). */
    val lastRunOk: Boolean = false,
    /** This phone's mirrored playlists that are read-only elsewhere (synced from Spotify / YouTube Music). */
    val readOnly: Set<Long> = emptySet(),
    /** The space is a Stash account's (sync-v1 §11.6), as last read: a mirrored playlist deleted here goes on every device. */
    val account: Boolean = false,
) {
    companion object {
        const val OTHERS = "your browsers"
    }
}

/** A change to the mirror settings (spec §2.4): a kind's direction, playlists chosen or let go, "Mirror new playlists too". */
data class MirrorChange(
    val dirs: Map<Kind, Dir> = emptyMap(),
    /** This phone's playlists (library ids) to mirror. */
    val add: List<Long> = emptyList(),
    /** This phone's playlists to stop mirroring (every copy stays where it is). */
    val remove: List<Long> = emptyList(),
    /** Mirror ids to take out of the shared choice (playlists let go here). */
    val removeIds: List<String> = emptyList(),
    val newOnes: Boolean? = null,
)

/**
 * Mirroring on this phone (spec §2.4, §7, §12; sync-v1 §5.2–5.4, §7): likes, plays and chosen playlists between the devices of the
 * link, each kind only when the listener turned it on and only in the direction they chose. The rules are in `merge/` and
 * [MirrorView]; this is the run, the network, the keys and the library. The web's `src/lib/sync/mirror.ts` is the same run.
 *
 * A run (one at a time: a [Mutex]):
 *   1. reads the space; a key change due or missed goes through [WebLinkRepository.refresh] (it rotates, or walks the key
 *      envelopes), and the run starts again;
 *   2. reads the shared settings, never going back to an older one;
 *   3. pulls what the others wrote (the snapshot when this phone is behind it, then the log), keeps the view of the space, and
 *      applies what this phone receives; saved;
 *   4. joins a kind that was just turned on (the first merge, sync-v1 §7.4); saved;
 *   5. diffs the library against the base and pushes; the base moves only once a batch is in, so the diff *is* the outbox; saved
 *      after each batch;
 *   6. compacts the log into a snapshot when it is long or after a key change, never over log entries it couldn't read.
 *
 * The phone sends a kind on `both` / `toWeb` and applies it on `both` / `toPhone`; Spotify / YouTube Music-synced playlists go
 * phone → web whatever the direction (`ro`), and the phone never applies an op for one.
 */
@Singleton
class MirrorEngine internal constructor(
    private val api: SyncApi,
    private val store: WebLinkStore,
    private val repo: WebLinkRepository,
    private val records: MirrorStore,
    lib: MirrorLibrary,
    private val clock: () -> Long,
    private val mintId: () -> String,
    /**
     * The most one pushed batch may seal to: [SyncCrypto.PART_BYTES] in the app (the [Inject] constructor never passes it). A
     * test seam, as [com.stash.core.data.weblink.inbox.WebLinkInbox] has: a test that needs a push cut into batches can use a
     * smaller part and a fraction of the songs, rather than the 20,000 it takes to fill a real one.
     */
    private val partBytes: Int = SyncCrypto.PART_BYTES,
    /**
     * How many songs of a playlist the mirror carries: [MirrorWire.MAX_PL_ITEMS] in the app. A test seam, as
     * [RoomMirrorLibrary]'s `cap`: a test of a version past it needs a few songs, not 10,000.
     */
    private val plCap: Int = MirrorWire.MAX_PL_ITEMS,
    /**
     * "Include likes from Spotify and YouTube" (a per-phone choice, default on): whether an account's likes carry the songs liked
     * only through a service's Liked Songs playlist. Read once per run; a test seam. A space with no account ignores it.
     */
    private val includeExternalLikes: suspend () -> Boolean? = { true },
) {
    @Inject constructor(
        api: SyncApi, store: WebLinkStore, repo: WebLinkRepository, records: MirrorStore, lib: MirrorLibrary, likesPref: MirrorLikesPreference,
    ) : this(
        api, store, repo, records, lib, System::currentTimeMillis, ::mintMirrorId,
        includeExternalLikes = {
            // Never set reads as on. A read that FAILS is null: the run sends no likes at all (never a guess either way).
            try { likesPref.current() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
        },
    )

    private val mutex = Mutex()

    /** Every write to the library, a run's or not, is refused once a restore has put another one here ([sameLibrary]). */
    private val lib: MirrorLibrary = CheckedLibrary(lib) { sameLibrary() }

    /** Covers that couldn't be had (gone, or not what their record says): not asked for again until the app restarts (§12.1). */
    private val missing = HashSet<String>()
    private val _status = MutableStateFlow(MirrorStatus())
    val status: StateFlow<MirrorStatus> = _status.asStateFlow()

    private class Ctx(
        val id: LinkIdentity,
        var sp: LinkedSpace,
        val r: MirrorRecord,
        var info: SpaceInfo,
        var cfg: MirrorConfig,
        val roster: Map<String, String>,
        /** The switch as read once at the start of this run: true/false, or null when it could not be read. */
        val includeExternal: Boolean? = true,
    ) {
        val me: String get() = id.deviceId
        val auth: DeviceAuth get() = DeviceAuth(id.deviceId, id.token)
        var pendingLikes: SongIndex<Boolean>? = null
        var pushDigest: String? = null

        /** What the file holds ([savePoint]); null: nothing of this space yet. */
        var stored: MirrorRecord? = null

        /** [MirrorConfig.from] as last looked up in the library, with what [copiesHere] made of it. */
        var copies: Pair<Map<String, String>, Map<String, Boolean>>? = null

        /** A browser's live like changes this run, combined per row: sent on when the run ends ([sendLive]). */
        val liveLikes = LinkedHashMap<Long, LiveLike>()

        /** How many like ops each browser push stamp carried this run, and the stamps of batches too big to be hearts. */
        val pushSizes = HashMap<Hlc, Int>()
        val bulkStamps = HashSet<Hlc>()
    }

    /** A row whose like a browser changed live this run: liked here before the first change, liked now, the latest stamp. */
    private data class LiveLike(val trackId: Long, val wasLiked: Boolean, val liked: Boolean, val at: Hlc)

    /** The service said no: [error] is its answer. */
    private class ApiError(val error: SyncResult.Error) : Exception(error.code)

    private class Offline(message: String = WebLinkCopy.OFFLINE) : Exception(message)

    /** The key must be settled first (a rotation due, or one this phone missed). */
    private class Settle : Exception()

    /** The log needs a snapshot this phone can't write (part of it is under a key it never had): a browser writes it. */
    private class CantCompact : Exception(CANT_COMPACT)

    private fun <T> SyncResult<T>.get(): T = when (this) {
        is SyncResult.Ok -> value
        is SyncResult.Error -> throw ApiError(this)
        is SyncResult.Unreachable -> throw Offline()
    }

    // -------------------------------------------------------------------------------------------- what the listener does

    /** One run now. */
    suspend fun sync(): MirrorRun = attempt(null)

    /** Settings › Mirror: a direction, playlists chosen or let go, "Mirror new playlists too". */
    suspend fun configure(change: MirrorChange): MirrorRun = attempt { c -> writeConfig(c, change) }

    /** The first-merge answer for likes. */
    suspend fun answer(choice: FirstMergeChoice, shown: LikesQuestion? = null): MirrorRun = attempt { c ->
        // Bound to the counts on the listener's screen, not to whatever question a background run saved since (R-N1).
        (shown ?: c.r.question)?.let { q -> c.r.answer = LikesAnswer(q.since, choice, q.here, q.there, q.both) }
    }

    /** Hook for the change signal's digest (S6): read when a push reads the library. */
    @Volatile var digester: (suspend (MirrorStatus) -> String)? = null

    /** [localId] is a playlist this phone mirrors now (from the last state read: [load] or a run). */
    fun isMirrored(localId: Long): Boolean {
        val s = _status.value
        val cfg = s.config ?: return false
        return cfg.playlists.dir != Dir.OFF && s.mirrored.any { (mid, id) -> id == localId && mid in cfg.ids }
    }

    /**
     * A delete of [localId] here can go "Everywhere" (sync-v1 §7.3, as the web's `deleteChoices`; review R-S4): only when this
     * phone sends playlists and has joined them, or the playlist is read-only (only the phone writes those). Otherwise only
     * "Only here".
     */
    fun canDeleteEverywhere(localId: Long): Boolean {
        if (!isMirrored(localId)) return false
        val s = _status.value
        val cfg = s.config ?: return false
        return (cfg.playlists.dir.phoneSends && Kind.PLAYLISTS in s.joined) || localId in s.readOnly
    }

    /**
     * A delete (or Remove) of [localId] here goes to every device with no choice to make: the space is an account's (sync-v1
     * §11.6, where "only here" means nothing, since every device adds its own playlists back to the chosen ones) and the
     * delete can go everywhere ([canDeleteEverywhere]). [beforeDelete] then deletes it everywhere whatever it is told, so
     * the dialogs say so instead of asking. False in a space with no account, and with no link: their dialogs stay as they were.
     */
    fun deleteGoesEverywhere(localId: Long): Boolean = _status.value.account && canDeleteEverywhere(localId)

    /**
     * Before [localId] is deleted or removed here (spec §2.4; review B5, S2, S5). [everywhere]: the listener chose "Everywhere",
     * so the next run sends it as deleted on every device. Otherwise ("Only here", the default, and every delete that asks
     * nothing) it is let go: kept on the other devices, taken out of the shared choice by the next run that reaches the service
     * (retried until it lands), and never brought back here by a later edit elsewhere meanwhile. Reads the saved state itself,
     * so it holds even before anything was loaded.
     */
    suspend fun beforeDelete(localId: Long, everywhere: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val r = guard(null) { records.load() } ?: return@withLock
            val mid = r.map.entries.firstOrNull { it.value.localId == localId }?.key ?: return@withLock
            // An account's space (sync-v1 §11.6): "only here" has no meaning when every device adds its own playlists back
            // to the chosen ones, so a delete the listener asked for is on every device.
            val allowed = (everywhere || r.account) && canDeleteEverywhere(localId)
            if (allowed) {
                // Stamped now: a delete chosen offline still beats an older edit elsewhere when it goes, and loses to a newer one.
                val wall = clock() + ClockOffset.of(r.samples.map { ClockOffset.Sample(it.sent, it.received, it.serverTime) })
                val stamp = Hlc.tick(r.last, wall, store.identity()?.deviceId ?: "d_00000000")
                r.last = stamp
                r.everywhere = r.everywhere + (mid to stamp)
            } else {
                letGo(r, setOf(mid))
            }
            guard(Unit) { records.save(r) }
            _status.update { it.copy(mirrored = r.map.mapValues { e -> e.value.localId }) }
        }
    }

    /** Sends the unlikes held back (N7), or keeps the likes: they are liked here again, so nothing goes. */
    suspend fun releaseRemovals(send: Boolean): MirrorRun = attempt { c ->
        if (send) {
            c.r.allowRemovals = true
        } else {
            val all = lib.likes()
            // Liked here only through a service's list counts as liked: keeping it never makes it a Stash like (a heart).
            val liked = SongIndex.of(all.map { it.s to true })
            val keep = c.r.baseLikes.filter { it.on && !liked.has(it.s) }
            // A Stash like in the space (its origins have `stash`, unknown counts) is kept as one here. One liked there only on a
            // service (sync-v1 §7.1) never becomes a Stash like: it is kept in the space as it is ([MirrorRecord.keptLikes]).
            val hearts = keep.filter { LikeOrigins.hearted(it.likedOn) }.map { it.s }
            if (hearts.isNotEmpty()) lib.setLikes(hearts, emptyList(), wall(c))
            c.r.keptLikes = unionSongs(c.r.keptLikes, keep.filter { !LikeOrigins.hearted(it.likedOn) }.map { it.s })
            // The imported likes whose unlikes were held stay in the account while the switch is off.
            val carried = SongIndex.of(carriedLikes(c, all).map { it.s to true })
            val base = baseIndex(c)
            val stay = all.filter { it.external && !carried.has(it.s) && base.find(it.s)?.let { b -> b.on && b.at.device == c.me } == true }.map { it.s }
            c.r.externalKept = unionSongs(c.r.externalKept, stay)
        }
        c.r.heldRemovals = 0
        c.r.heldExternal = 0
    }

    /** Lets [mids] go here: no mapping, no base, no ghosts; the shared choice drops them on the next run. */
    private fun letGo(r: MirrorRecord, mids: Set<String>) {
        r.letGo = r.letGo + mids
        r.map = r.map - mids
        r.basePlaylists = r.basePlaylists - mids
        r.covers.base = r.covers.base - mids
        r.pastPlaylists = r.pastPlaylists - mids
        r.ghosts = r.ghosts - mids
        r.everywhere = r.everywhere - mids
    }

    /** Writes the shared choice without the playlists let go here (S2): before anything is applied, so none comes back. */
    private suspend fun settleLetGo(c: Ctx) {
        val r = c.r
        // Gone here with no recorded choice (an unfollow, a mix deleted from Home, a dialog shown before anything loaded): Only
        // here, decided before the pull applies anything, so a remote edit read in this run can't bring it back (R-S2).
        // An Everywhere recorded but its playlist is still here long after: the delete never happened (a crash): forget it (R-N6).
        // A delete that started is never "still here", however long its cascade takes: the playlist is hidden first (F-N3).
        val w = wall(c)
        r.everywhere = r.everywhere.filter { (mid, at) ->
            val m = r.map[mid]
            m == null || w - at.wall < STALE_INTENT_MS || lib.playlist(m.localId) == null
        }
        val gone = r.map.filter { (mid, m) -> mid in c.cfg.ids && mid !in r.everywhere && lib.playlist(m.localId) == null }.keys
        if (gone.isNotEmpty()) letGo(r, gone)
        val pending = r.letGo.filter { it in c.cfg.ids }
        if (pending.isEmpty()) {
            r.letGo = emptySet()
            return
        }
        writeConfig(c, MirrorChange(removeIds = pending))
        r.letGo = r.letGo.filterTo(HashSet()) { it in c.cfg.ids }
    }

    /** Unlinked (here, or another device removed this phone): the mirror's state goes at once; the library stays as it is. */
    suspend fun forget() = withContext(Dispatchers.IO) {
        mutex.withLock {
            guard(Unit) { records.clear() }
            guard(Unit) { lib.forget() }
            _status.value = MirrorStatus(linked = false)
        }
    }

    /** Reads the saved state for the settings screen (no network). */
    suspend fun load() {
        val sp = guard(null) { store.space() }
        val r = guard(null) { records.summary() }?.takeIf { sp != null && it.spaceId == sp.spaceId }
        val cfg = r?.configJson?.let { runCatching { MirrorWire.readConfig(it) }.getOrNull() }
        _status.update {
            it.copy(
                linked = sp != null, config = cfg, question = r?.question, waiting = r?.waiting ?: false,
                joined = if (r != null && cfg != null) Kind.entries.filter { k -> cfg.of(k).dir != Dir.OFF && r.joined[k] == cfg.of(k).since }.toSet() else emptySet(),
                mirrored = r?.map?.mapValues { e -> e.value.localId } ?: emptyMap(),
                readOnly = r?.let { rec -> rec.map.filter { (mid, _) -> rec.basePlaylists[mid]?.ro == true }.values.map { m -> m.localId }.toSet() } ?: emptySet(),
                heldRemovals = r?.heldRemovals ?: 0,
                heldExternalRemovals = r?.heldExternal ?: 0,
                syncedAt = r?.lastRunAt?.takeIf { r.lastResult == RESULT_OK } ?: it.syncedAt,
                account = r?.account ?: false,
            )
        }
    }

    /** For the diagnostics bundle (never ids, keys or labels). */
    suspend fun summary(): MirrorSummary? = guard(null) { records.summary() }

    private suspend inline fun <T> guard(fallback: T, block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        fallback
    }

    // -------------------------------------------------------------------------------------------- the run

    private suspend fun attempt(op: (suspend (Ctx) -> Unit)?): MirrorRun = withContext(Dispatchers.IO) { mutex.withLock { attemptLocked(op) } }

    /** Sealing, gzip, JSON and the library work run on IO, never on the caller's (often the main) thread. */
    private suspend fun attemptLocked(op: (suspend (Ctx) -> Unit)?): MirrorRun {
        _status.update { it.copy(busy = true) }
        try {
            val result = run(op)
            _status.update {
                it.copy(
                    problem = (result as? MirrorRun.Failed)?.message ?: (result as? MirrorRun.Retry)?.message,
                    syncedAt = if (result == MirrorRun.Done) clock() else it.syncedAt,
                    linked = result != MirrorRun.NotLinked,
                    lastRunOk = result == MirrorRun.Done,
                    // A run that didn't finish leaves nothing to compare with: its retry is WorkManager's backoff (R-B1).
                    pushDigest = if (result == MirrorRun.Done) it.pushDigest else null,
                )
            }
            return result
        } finally {
            _status.update { it.copy(busy = false) }
        }
    }

    private suspend fun run(op: (suspend (Ctx) -> Unit)?): MirrorRun {
        // Its space alone: a record kept here would be a second one in memory while the next try reads the file.
        var space: String? = null
        for (i in 0..2) {
            try {
                val c = context() ?: return notLinked()
                space = c.r.spaceId
                once(c, op)
                return done(c.r).also {
                    // This phone's own sign-out or deletion whose answer was lost: looked at again under the link's lock (M3).
                    guard(Unit) { repo.settleOwnEnding() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Settle) {
                if (i == 2) return stopped(space, MirrorRun.Retry(WebLinkCopy.OFFLINE))
                repo.refresh()
            } catch (e: ApiError) {
                val err = e.error
                when {
                    err.revoked -> {
                        repo.refresh() // forgets the link; the mirror goes with it
                        return notLinked()
                    }
                    (err.code == SyncErrorCode.ROTATION_DUE || err.code == SyncErrorCode.EPOCH) && i < 2 -> repo.refresh()
                    err.status == 429 || err.status >= 500 -> return stopped(space, MirrorRun.Retry(SLOW))
                    err.code == SyncErrorCode.SPACE_FULL -> return stopped(space, MirrorRun.Failed(FULL))
                    else -> return stopped(space, MirrorRun.Failed(UNFINISHED)).also { Log.w(TAG, "run stopped: ${err.status} ${err.code}") }
                }
            } catch (e: Offline) {
                return stopped(space, MirrorRun.Retry(e.message ?: WebLinkCopy.OFFLINE))
            } catch (e: CantCompact) {
                return stopped(space, MirrorRun.Failed(CANT_COMPACT))
            } catch (e: MirrorTooBig) {
                return stopped(space, MirrorRun.Failed(TOO_BIG)) // trying again at once would only fill the memory again
            } catch (e: MirrorWireException) {
                // A newer format: nothing is applied, nothing is lost (the log keeps it).
                return stopped(space, MirrorRun.Failed(WebLinkCopy.UPDATE_APP))
            } catch (e: Exception) {
                Log.w(TAG, "run failed: ${e.javaClass.simpleName}")
                return stopped(space, MirrorRun.Retry(UNFINISHED))
            }
        }
        return stopped(space, MirrorRun.Retry(UNFINISHED))
    }

    private suspend fun notLinked(): MirrorRun {
        guard(Unit) { records.clear() }
        _status.value = MirrorStatus(linked = false)
        return MirrorRun.NotLinked
    }

    /** Notes that the run did everything (diagnostics), and saves what it got to. */
    private suspend fun done(r: MirrorRecord): MirrorRun {
        r.lastRunAt = clock()
        r.lastResult = RESULT_OK
        guard(null) { records.save(r); r }?.let { dropOldKeys(it.spaceId, it.snapEpoch) }
        return MirrorRun.Done
    }

    /**
     * Notes when and how a run that stopped ended. It keeps the record its last save point wrote: what it changed since may
     * not be in the library (a write that failed), and a base that says a change was applied when it wasn't sends the opposite
     * to every device (review M1). Reading the log again from that save point applies nothing twice.
     */
    private suspend fun stopped(spaceId: String?, result: MirrorRun): MirrorRun {
        val how = if (result is MirrorRun.Retry) "retry" else "failed"
        if (spaceId != null) guard(null) { records.noteEnd(spaceId, clock(), how) }?.let { dropOldKeys(it.spaceId, it.snapEpoch) }
        return result
    }

    /** A snapshot read or written under a newer key (and saved): the older keys have nothing left to open (review C1). */
    private suspend fun dropOldKeys(spaceId: String, snapEpoch: Int) {
        if (snapEpoch > 0) repo.dropKeysBefore(spaceId, snapEpoch)
    }

    private suspend fun context(): Ctx? {
        val id = store.identity() ?: return null
        val sp = store.space() ?: return null
        sameLibrary()
        var r = records.load()
        var stored: MirrorRecord? = null
        var firstMerge = false
        if (r == null || r.v != 1 || r.spaceId != sp.spaceId) {
            // A record that couldn't be read back keeps which playlists mirror which id (N1): a rejoin then merges, not copies.
            val map = records.savedMap(sp.spaceId)
            firstMerge = map.isEmpty()
            r = MirrorRecord(spaceId = sp.spaceId, map = map)
        } else {
            stored = r.savePoint()
        }
        val roster = store.roster().filter { it.deviceId != id.deviceId }.associate { it.deviceId to it.type }
        val sent = clock()
        val info = api.space(DeviceAuth(id.deviceId, id.token), sp.spaceId).get()
        val received = clock()
        if (info.serverTime > 0) {
            // A clock set since the last samples starts them again (A5): else `wall` stays off by the jump for three more runs.
            val kept = r.samples.map { ClockOffset.Sample(it.sent, it.received, it.serverTime) }
            r.samples = ClockOffset.keep(kept, ClockOffset.Sample(sent, received, info.serverTime)).map { ClockSample(it.sent, it.received, it.serverTime) }
            // Stamps taken while this phone's clock ran ahead left the HLC in the future, and `tick` never goes below it: every
            // op it sends would be skipped by every reader as from the future, while its base moves past them. Back to now.
            r.last?.let { if (it.wall > info.serverTime + Hlc.MAX_FUTURE_MS) r.last = Hlc(info.serverTime, 0, id.deviceId) }
        }
        r.account = info.account != null
        // A hold lasts the run that read a snapshot without covers, no more (sync-v1 §12.5).
        r.covers.hold = false
        // Said at once: the delete dialogs read it ([deleteGoesEverywhere]), and [beforeDelete] acts on the record's copy.
        _status.update { it.copy(account = r.account) }
        if (info.rotationDue || info.epoch > sp.epoch) throw Settle()
        val names = store.roster().filter { it.type == TYPE_WEB }.map { it.displayName }
        _status.update { it.copy(linked = true, otherName = names.singleOrNull() ?: MirrorStatus.OTHERS) }
        // A first merge, after a sign-in or a restored backup: a copy of the account's that the backup brought back is this phone's
        // own playlist again, as after a sign-out, never one the account's version is written over. Before the record is first saved
        // (from then on it says which they are), and only once the service answers: offline, they keep the ids the rest of the app
        // knows them by until this can go on and give them back ([keysBack]).
        if (firstMerge) lib.release()
        return Ctx(id, sp, r, info, configOf(r), roster, includeExternal = includeExternalLikes()).also { it.stored = stored }
    }

    /**
     * Before anything of the library is sent, and before anything is written to it ([CheckedLibrary]): a run stops once a restore has
     * put another library here ([MirrorStore.swapped]), and its retry after the restart is a first merge. What it read since would be
     * another playlist's or song's under the same number, and so would what it writes.
     */
    private fun sameLibrary() {
        if (records.swapped()) throw LibrarySwapped()
    }

    /**
     * A save point: the record as it is now is written, unless the file says the same already. One write is the whole record, and
     * most runs change nothing at most of their save points.
     */
    private suspend fun save(c: Ctx) {
        val now = c.r.savePoint()
        if (now == c.stored) return
        records.save(c.r)
        c.stored = now
    }

    /**
     * What the record says now, to compare a later state with: its lists and maps are replaced, never changed in place, so this
     * holds no copy of them. Without what every run moves (the clock samples, how the last run ended): [done] writes those.
     */
    private fun MirrorRecord.savePoint() = copy(covers = covers.copy(hold = false), samples = emptyList(), lastRunAt = 0, lastResult = null)

    private fun configOf(r: MirrorRecord): MirrorConfig =
        r.configJson?.let { runCatching { MirrorWire.readConfig(it) }.getOrNull() } ?: MirrorConfig.off(Hlc(0, 0, "d_00000000"))

    private suspend fun once(c: Ctx, op: (suspend (Ctx) -> Unit)?) {
        try {
            onceInner(c, op)
        } finally {
            // What the library here took from a browser goes on even when the run stops later (offline, a failed push): it
            // is applied, and the next run won't see it as new. Short, and never cut by a cancellation.
            withContext(NonCancellable) { sendLive(c) }
        }
    }

    private suspend fun onceInner(c: Ctx, op: (suspend (Ctx) -> Unit)?) {
        val r = c.r
        finishDeletes(c)
        readConfig(c)
        settleLetGo(c)
        // A base from before the notes ([BaseLike.listed]) gets them first: nothing is compared with it without them.
        if (joinedNow(c, Kind.LIKES) && r.baseLikes.any { it.on && it.listed == null }) noteLists(c, lib.likes(), owns(), places(c))
        c.pendingLikes = pendingLikes(c)
        pull(c)
        save(c)
        if (op != null) {
            op(c)
            // The listener's answer (or choice) is kept even if the run stops later: a stopped run keeps only its last save.
            save(c)
        }
        tidyServiceCopies(c)
        if (c.info.account != null) accountDefaults(c)
        join(c)
        keysBack(c)
        mirrorNewOnes(c)
        reconcileCovers(c)
        save(c)
        // After a key change the service takes no batch before a snapshot under the new key: that first, then the push.
        if (c.info.compactDue) compact(c, wholeLog = true)
        push(c)
        save(c)
        compactIfDue(c)
        deleteDeadCovers(c)
        val cfg = c.cfg
        _status.update {
            it.copy(
                config = cfg, question = r.question, waiting = r.waiting,
                joined = Kind.entries.filter { k -> joinedNow(c, k) }.toSet(), mirrored = r.map.mapValues { e -> e.value.localId },
                heldRemovals = r.heldRemovals, heldExternalRemovals = r.heldExternal, pushDigest = c.pushDigest,
                readOnly = r.map.filter { (mid, _) -> r.basePlaylists[mid]?.ro == true }.values.map { it.localId }.toSet(),
            )
        }
        Log.i(TAG, "run: seen ${r.seen}, ${r.view.likes.size} likes, ${r.view.plays.size} plays, ${r.view.playlists.size} playlists in the space")
    }

    /**
     * The copies of playlists deleted everywhere by another device that a run before couldn't delete here ([MirrorRecord.deleting]):
     * deleted now, before anything reads the library's playlists. One that still can't go stays marked (never this phone's own
     * meanwhile) for the next run.
     */
    private suspend fun finishDeletes(c: Ctx) {
        val r = c.r
        if (r.deleting.isEmpty()) return
        for ((mid, localId) in r.deleting) {
            try {
                lib.deletePlaylist(localId)
                r.deleting = r.deleting - mid
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (stopsTheRun(e)) throw e
                Log.w(TAG, "a playlist deleted elsewhere is still here: ${e.javaClass.simpleName}")
            }
        }
        save(c)
    }

    /** This phone's playlists that are no playlist of its own to add: mirrored ones, and copies of deleted ones not gone yet. */
    private fun notOwn(r: MirrorRecord): Set<Long> = r.map.values.mapTo(HashSet()) { it.localId } + r.deleting.values

    /** Server-corrected time (the HLC's wall clock, sync-v1 §4). */
    private fun wall(c: Ctx): Long = clock() + ClockOffset.of(c.r.samples.map { ClockOffset.Sample(it.sent, it.received, it.serverTime) })

    private fun joinedNow(c: Ctx, k: Kind): Boolean = c.cfg.of(k).dir != Dir.OFF && c.r.joined[k] == c.cfg.of(k).since

    private fun dataKey(c: Ctx, epoch: Int): ByteArray? = c.sp.keyFor(epoch)?.let { SyncCrypto.dataKey(it, c.sp.spaceId) }

    /** The data key of an envelope's epoch; a newer epoch than this phone holds means a rotation it hasn't caught up with. */
    private fun keyOrSettle(c: Ctx, epoch: Int): ByteArray? {
        val k = dataKey(c, epoch)
        if (k == null && epoch > c.sp.epoch) throw Settle()
        return k
    }

    // -------------------------------------------------------------------------------------------- settings

    private suspend fun readConfig(c: Ctx) {
        val r = c.r
        val slot = api.config(c.auth, c.sp.spaceId).get()
        if (slot == null) {
            r.configServerAt = 0
            return
        }
        r.configServerAt = slot.serverAt
        val key = keyOrSettle(c, slot.env.e) ?: return
        val read = try {
            MirrorWire.readConfig(SyncCrypto.open(key, c.sp.spaceId, SyncCrypto.Place.CONFIG, slot.env))
        } catch (e: MirrorWireException) {
            if (e.newer) throw e
            return // unreadable: keep what this phone had
        } catch (e: SyncCryptoException) {
            return
        }
        if (Hlc.fromTheFuture(read.at, slot.serverAt)) return
        r.last = Hlc.recv(r.last, read.at, wall(c), c.me)
        val cur = r.configJson?.let { runCatching { MirrorWire.readConfig(it) }.getOrNull() }
        if (cur != null && cur.at > read.at) return // never back to an older one (sync-v1 §5.2)
        val cfg = read.keepingFrom(cur)
        if (cfg.newOnes && cur?.newOnes != true) r.newOnesFrom = r.newOnesFrom ?: clock()
        if (!cfg.newOnes) r.newOnesFrom = null
        // A playlist no longer mirrored: its base goes; every copy stays where it is.
        r.basePlaylists = r.basePlaylists.filterKeys { it in cfg.ids }
        r.covers.base = r.covers.base.filterKeys { it in cfg.ids }
        r.pastPlaylists = r.pastPlaylists.filterKeys { it in cfg.ids }
        r.shadowed = r.shadowed.filterKeys { it in cfg.ids }
        r.configJson = MirrorWire.configJson(cfg)
        c.cfg = cfg
    }

    /** Writes the settings with [change] (`If-Match` the slot as read; `412 changed` reads it again and makes the change on top). */
    private suspend fun writeConfig(c: Ctx, change: MirrorChange, since: Long? = null) {
        val r = c.r
        repeat(3) { attempt ->
            val cur = c.cfg
            var next = cur
            for ((k, dir) in change.dirs) {
                val kc = cur.of(k)
                // Turned on: what the space held of it from before is stale (since = the log's head, which this run pulled to).
                next = next.with(k, if (kc.dir == Dir.OFF && dir != Dir.OFF) KindConfig(dir, since ?: r.seen, c.me) else kc.copy(dir = dir))
            }
            change.newOnes?.let { next = next.copy(newOnes = it) }
            val ids = next.ids.toMutableList()
            // "Same songs = one" (sync-v1 §7.4): a playlist the space already holds song for song becomes that one, before any id
            // is minted for it; made so only once the settings are in. Only where this phone takes the space's playlists in.
            val adopt = ArrayList<Adoption>()
            if (change.add.isNotEmpty()) {
                val local = lib.playlists().associateBy { it.id }
                if (next.playlists.dir.phoneApplies) {
                    val mapped = notOwn(r)
                    val adding = change.add.mapNotNull { local[it] }.filter { it.id !in mapped && !it.ro }
                    val view = MirrorView.sinceFilter(r.view, next)
                    adopt += adoption(c, adding, next.ids.mapNotNull { id -> view.playlists[id]?.let { vp -> id to BasePl(vp.name, vp.items, vp.follow, vp.ro, vp.at, vp.hash) } })
                }
                for (pid in change.add) {
                    val p = local[pid] ?: continue
                    if (adopt.any { it.localId == pid } || pid in r.deleting.values) continue
                    val mid = r.map.entries.firstOrNull { it.value.localId == pid }?.key ?: mintId()
                    if (mid !in ids) ids += mid
                    r.map = r.map + (mid to MappedPl(pid, FollowRec.of(p.follow)))
                }
            }
            if (change.remove.isNotEmpty() || change.removeIds.isNotEmpty()) {
                val gone = r.map.filterValues { it.localId in change.remove }.keys + change.removeIds
                ids.removeAll(gone)
                r.basePlaylists = r.basePlaylists - gone
                r.covers.base = r.covers.base - gone
                r.pastPlaylists = r.pastPlaylists - gone
                r.ghosts = r.ghosts - gone
            }
            next = next.copy(ids = ids.distinct()).tidyFrom()
            val stamp = Hlc.tick(maxOf(r.last ?: cur.at, cur.at), wall(c), c.me)
            next = next.copy(at = stamp)
            r.last = stamp
            val key = dataKey(c, c.sp.epoch) ?: throw Settle()
            val env = SyncCrypto.seal(key, c.sp.spaceId, c.sp.epoch, SyncCrypto.Place.CONFIG, MirrorWire.configJson(next))
            sameLibrary()
            when (val res = api.putConfig(c.auth, c.sp.spaceId, env, r.configServerAt)) {
                is SyncResult.Ok -> {
                    r.configServerAt = res.value.serverAt
                    if (next.newOnes && !cur.newOnes) r.newOnesFrom = clock()
                    r.configJson = MirrorWire.configJson(next)
                    c.cfg = next
                    // The settings are in: the mirror ids they name here are kept before the library work that follows (a
                    // run that stops keeps only its last save point, and the settings would name ids nothing here maps).
                    save(c)
                    // Each kept at once for a linked browser: a run that stops later keeps only its last save point, and a playlist
                    // chosen here would then map to nothing (review M1). With an account all of them at the end: whatever this phone
                    // has that maps to nothing is taken up again by its next run ([accountDefaults]), and one write is the whole
                    // record, which with a big library and many playlists took most of the first merge.
                    for (a in adopt) {
                        adoptOne(c, a)
                        if (c.info.account == null) save(c)
                    }
                    save(c)
                    return
                }
                is SyncResult.Error -> {
                    if (res.code != SyncErrorCode.CHANGED || attempt == 2) throw ApiError(res)
                    readConfig(c) // someone else wrote meanwhile: apply theirs, then make the change again on top
                }
                is SyncResult.Unreachable -> throw Offline()
            }
        }
    }

    // -------------------------------------------------------------------------------------------- pull

    /** The base as merge records, and back: with their notes, which stay on this phone ([BaseLike.listed]). */
    private fun likeRecs(r: MirrorRecord) = r.baseLikes.map { LikeRec(it.s, it.on, it.at, it.likedOn, it.listed) }

    private fun baseLikes(recs: List<LikeRec<WireSong>>) = recs.map { BaseLike(it.s, it.on, it.at, it.likedOn, it.listed) }

    /** A base record that says what [o] says, noted [listed]: `likedOn` only on a like that has one, the note only on a like. */
    private fun baseLike(s: WireSong, o: LikeState, listed: List<String>) = BaseLike(s, o.on, o.at, o.likedOn?.takeIf { o.on }, listed.takeIf { o.on })

    /**
     * The origins this phone may decide (sync-v1 §7.1 rule 7, `owns`): `stash`, and each service whose Liked Songs list it syncs, of
     * which it decides only the likes that list has held ([BaseLike.listed]). A base record's other origins are another device's
     * word, which this phone's diff keeps.
     */
    private suspend fun owns(): Set<String> = setOf(LikeOrigins.STASH) + lib.likeServices()

    private fun baseIndex(c: Ctx): SongIndex<BaseLike> = SongIndex.of(c.r.baseLikes.map { it.s to it })

    /** The base's songs, each with its place in it. */
    private fun places(c: Ctx): SongIndex<Int> = SongIndex.of(c.r.baseLikes.mapIndexed { i, b -> b.s to i })

    /**
     * Brings the base's notes ([BaseLike.listed]) up to date with [all], every like here. A like's note is what it was, as far as the
     * record still names the service and this phone still has a list of it ([owns]), and every service whose list here holds the song
     * now. A like without a note (saved by 0.9.128) starts from the services it names when this phone wrote it last: that version named
     * a service only while the list here held the song. [places]: [places] of the base as it is.
     *
     * With "Include likes from Spotify and YouTube" off the lists here add nothing. This phone says nothing for them then: what it said
     * before, it takes out once, by the note it has; a service the account names after that is another phone's word, whatever the list
     * here holds. Noted all the same, that phone's word would be taken out again at every sync, and with a heart taken off here.
     */
    private fun noteLists(c: Ctx, all: List<LikedSong<WireSong>>, owns: Set<String>, places: SongIndex<Int>) {
        val base = c.r.baseLikes
        val here = arrayOfNulls<List<String>>(base.size)
        if (!ownLikesOnly(c)) for (l in all) {
            val on = LikeOrigins.services(l.likedOn)
            if (on.isEmpty()) continue
            val i = places.find(l.s) ?: continue
            here[i] = here[i]?.let { LikeOrigins.services(it + on) } ?: on
        }
        val noted = base.mapIndexed { i, b ->
            val was = b.listed ?: if (b.at.device == c.me) LikeOrigins.services(b.likedOn) else emptyList()
            val still = was.filter { it in owns && it in b.likedOn.orEmpty() }
            val now = if (b.on) LikeOrigins.services(still + here[i].orEmpty()) else null
            if (now == b.listed) b else b.copy(listed = now)
        }
        // The same list when nothing changed: a run that changed nothing then has nothing to save.
        if (noted.indices.any { noted[it] !== base[it] }) c.r.baseLikes = noted
    }

    /**
     * The note of a like read from the space, over the record it replaces ([was]; null: the base had none): the services it still
     * names that were noted. One it names anew is another device's word, whatever the list here held before. Unless this phone wrote
     * the like itself (sent, but the answer never came, and now read back through a snapshot): only a list here adds a service.
     */
    private fun listedOf(c: Ctx, op: MirrorOp.Like, was: BaseLike?): List<String> {
        val listed = was?.listed.orEmpty()
        val named = was?.likedOn.orEmpty()
        return LikeOrigins.services(op.likedOn?.filter { if (it in named) it in listed else op.at.device == c.me })
    }

    /** [a] then those of [b] not in it, by song: no song twice. */
    private fun unionSongs(a: List<WireSong>, b: List<WireSong>): List<WireSong> {
        if (b.isEmpty()) return a
        val seen = SongIndex.of(a.map { it to true })
        val out = a.toMutableList()
        for (s in b) if (!seen.has(s)) {
            seen.add(s, true)
            out += s
        }
        return out
    }

    /**
     * An imported like this phone took back out of the account ([MirrorRecord.externalWithdrawn]) stays one only while the
     * account's record says not liked AND was written by this phone: a record written by another device (it was liked, or
     * unliked, there) ends the entry for good.
     */
    private fun pruneWithdrawn(c: Ctx) {
        if (c.r.externalWithdrawn.isEmpty()) return
        val base = baseIndex(c)
        c.r.externalWithdrawn = c.r.externalWithdrawn.filter { s -> base.find(s)?.let { !it.on && it.at.device == c.me } == true }
    }

    /** The songs sendable again over an account unlike: withdrawn here, and the unlike is still this phone's own record. */
    private fun resendFn(c: Ctx): (WireSong) -> Boolean {
        if (c.r.externalWithdrawn.isEmpty()) return { false }
        val w = SongIndex.of(c.r.externalWithdrawn.map { it to true })
        val base = baseIndex(c)
        return { s -> w.has(s) && base.find(s)?.let { !it.on && it.at.device == c.me } == true }
    }

    /** The account carries this phone's imported (Spotify / YouTube-only) likes only while "Include likes from Spotify and YouTube" is on. */
    private fun ownLikesOnly(c: Ctx): Boolean = c.info.account != null && c.includeExternal == false

    /**
     * The likes this phone carries to the space ([MirrorLibrary.likes], today's rule while the switch is on). With an account's
     * "Include likes from Spotify and YouTube" off, the songs liked only through a service's list are left out, except those the
     * account holds as liked by another device (the listener liked them there too: this phone must neither send nor unlike
     * them) and those the listener chose to keep ([MirrorRecord.externalKept]).
     *
     * Origins (sync-v1 §7.1 rule 7): while the switch is off, the services' names are left out of the songs carried (a Stash like
     * goes as `stash` alone); a song carried only because another device liked it, or kept by the listener, keeps its base
     * record's origins, so nothing is sent for it.
     *
     * Known limit: "last written by this phone" is not "liked only on this phone". A second phone's own heart on a song the
     * account already holds never re-stamps the record, so turning the switch off here can clear that heart on the other phone.
     */
    private fun mirrorLikes(c: Ctx, all: List<LikedSong<WireSong>>): List<LikedSong<WireSong>> {
        if (!ownLikesOnly(c)) return all
        val base = baseIndex(c)
        val kept = SongIndex.of(c.r.externalKept.map { it to true })
        return all.mapNotNull { l ->
            when {
                !l.external -> l.copy(likedOn = l.likedOn?.filter { it == LikeOrigins.STASH })
                kept.has(l.s) -> l.copy(likedOn = base.find(l.s)?.takeIf { it.on }?.likedOn)
                else -> base.find(l.s)?.takeIf { it.on && it.at.device != c.me }?.let { b -> l.copy(likedOn = b.likedOn) }
            }
        }
    }

    /**
     * What this phone's diff carries: [mirrorLikes], and the songs the listener kept in the space when their unlikes were held
     * ([MirrorRecord.keptLikes]) while nothing here holds them, as liked with their base record's origins (nothing goes for them).
     */
    private fun carriedLikes(c: Ctx, all: List<LikedSong<WireSong>>): List<LikedSong<WireSong>> {
        val carried = mirrorLikes(c, all)
        if (c.r.keptLikes.isEmpty()) return carried
        val here = SongIndex.of(all.map { it.s to true })
        val base = baseIndex(c)
        val kept = c.r.keptLikes.mapNotNull { s ->
            if (here.has(s)) null else base.find(s)?.takeIf { it.on }?.let { b -> LikedSong(s, external = true, likedOn = b.likedOn) }
        }
        return carried + kept
    }

    /**
     * Songs this phone changed (likes) since the base and hasn't sent: a remote op read in the same run doesn't undo them. What the
     * library here holds of a song is its Stash like, so a change is one of the heart alone: a song whose service origins moved
     * (a Spotify sync added it to its list or took it off, new to the base or not) still takes a remote heart or unlike in the
     * same run.
     */
    private suspend fun pendingLikes(c: Ctx): SongIndex<Boolean>? {
        if (!joinedNow(c, Kind.LIKES) || !c.cfg.likes.dir.phoneSends) return null
        val places = places(c)
        val diff = LikesMerge.diff(likeRecs(c.r), carriedLikes(c, lib.likes()), Hlc(0, 0, c.me), owns(), places, resendFn(c))
        val changed = diff.filter { op ->
            val b = places.find(op.s)?.let { c.r.baseLikes[it] }
            (b != null && b.on && LikeOrigins.hearted(b.likedOn)) != (op.on && LikeOrigins.hearted(op.likedOn))
        }
        return SongIndex.of(changed.map { it.s to true })
    }

    /**
     * Reads what the others wrote (the snapshot when this phone is behind it, then the log, page by page) and applies it.
     *
     * Saved after the snapshot and after each page applied whole, and when an entry stops its page before anything of it is
     * applied (a key to settle, a newer format), with what the page applied before it (review M-a, sync-v1 §5.4 "Saving a run").
     * A later page that fails must not make the next run read again what this one applied: read again over an edit made here
     * in between, an unlike would take away the like the listener gave the song again (and a browser's live op would go on to
     * the services a second time). Never ahead of the library: every library write of what was applied is in by then. Per
     * page, not per entry: the record is one gzip file of the whole view.
     */
    private suspend fun pull(c: Ctx) {
        val r = c.r
        val snap = c.info.snapshot?.takeIf { it.parts > 0 }
        // A snapshot now covers what this phone couldn't read, written by a device that could: the view starts from it again.
        val closes = snap != null && r.gaps.isNotEmpty() && r.gaps.max() <= snap.uptoSeq && c.sp.keyFor(snap.epoch) != null
        if (snap != null && (r.seen < snap.uptoSeq || closes)) {
            readSnapshot(c, snap)
            save(c)
        }
        if (r.covers.upto < r.seen) {
            catchUpCovers(c)
            save(c)
        }
        if (r.likesUpto < r.seen) {
            catchUpLikes(c)
            save(c)
        }
        for (page in 0 until 1_000) {
            val res = api.logAfter(c.auth, c.sp.spaceId, r.seen)
            if (res is SyncResult.Error && res.code == SyncErrorCode.SNAPSHOT) {
                c.info = api.space(c.auth, c.sp.spaceId).get()
                val again = c.info.snapshot?.takeIf { it.parts > 0 } ?: throw ApiError(res)
                readSnapshot(c, again)
                save(c)
                continue
            }
            val pageBody = res.get()
            val from = r.seen
            try {
                for (e in pageBody.entries) {
                    if (e.seq <= r.seen) continue
                    applyEntry(c, e)
                }
            } catch (x: Settle) {
                // Stopped before anything of that entry was applied ([keyOrSettle] is its first step): the ones before it are.
                if (r.seen > from) save(c)
                throw x
            } catch (x: MirrorWireException) {
                if (x.newer && r.seen > from) save(c)
                throw x
            }
            if (r.seen > from) save(c)
            if (!pageBody.more || pageBody.entries.isEmpty()) break
        }
    }

    private suspend fun applyEntry(c: Ctx, e: LogEntry) {
        val r = c.r
        val key = keyOrSettle(c, e.env.e)
        if (key == null && e.seq !in r.gaps) r.gaps = r.gaps + e.seq // sealed under a key this phone never had: a gap
        var batch: MirrorBatch? = null
        if (key != null) {
            try {
                batch = MirrorWire.readOps(SyncCrypto.open(key, c.sp.spaceId, SyncCrypto.Place.LOG, e.env))
            } catch (x: MirrorWireException) {
                if (x.newer) throw x // stop here: nothing is applied, nothing is lost (the log keeps it)
            } catch (x: SyncCryptoException) {
                Log.w(TAG, "log entry ${e.seq} didn't open")
            }
        }
        r.logBytes += e.env.c.length
        if (batch != null && batch.device == e.device) {
            val w = wall(c)
            val ops = batch.ops.filter { op ->
                when {
                    op is MirrorOp.Play -> op.playedAt <= e.serverAt + Hlc.MAX_FUTURE_MS // a play from the future is skipped (N16)
                    else -> op.stamp?.let { !Hlc.fromTheFuture(it, e.serverAt) } ?: true
                }
            }
            for (op in ops) op.stamp?.let { r.last = Hlc.recv(r.last, it, w, c.me) }
            val fromPhone = e.device == c.me
            // A browser's changes are live (sent on through this phone's switches) only after its own first merge of that kind:
            // its `joined` mark already in the view before this batch. What a first merge sends (its likes from before the link,
            // perhaps split over several batches with the mark in the last) arrives as ordinary ops and never goes on.
            val joinedBefore = { k: Kind -> MirrorView.joinMark(k, c.cfg.of(k).since, e.device) in r.view.joined }
            val likesLive = joinedBefore(Kind.LIKES)
            val playsLive = joinedBefore(Kind.PLAYS)
            val wasDeleted = ops.filterIsInstance<MirrorOp.Pl>().filter { r.view.playlists[it.id]?.let { v -> v.items == null } == true }.map { it.id }
            r.view = MirrorView.applyBatch(r.view, e.device, e.seq, ops, fromPhone)
            comeBack(c, wasDeleted)
            coverOps(c, e.seq, ops)
            if (e.device != c.me) applyToLibrary(c, e.device, ops, likesLive, playsLive)
        }
        // Covers kept up to here only when they were up to the entry before: a catch-up cut short reads on from where it got to.
        if (r.covers.upto >= r.seen) r.covers.upto = maxOf(r.covers.upto, e.seq)
        // Likes' origins too (sync-v1 §7.1 rule 10): kept up to here only when they were up to the entry before.
        if (r.likesUpto >= r.seen) r.likesUpto = maxOf(r.likesUpto, e.seq)
        r.seen = e.seq
    }

    /** A snapshot (this phone is behind it): the view starts from it, and what this phone receives is applied. */
    private suspend fun readSnapshot(c: Ctx, meta: SnapshotMeta) {
        val r = c.r
        val envs = ArrayList<SyncEnvelope>(meta.parts)
        for (i in 0 until meta.parts) {
            val part = api.snapshotPart(c.auth, c.sp.spaceId, i).get()
            if (part.uptoSeq != meta.uptoSeq) throw Offline(UNFINISHED) // replaced while reading: the next run reads the new one
            envs += part.env
        }
        val key = keyOrSettle(c, meta.epoch)
        if (key == null) {
            // Under a key from before this phone had it: it goes on from after it, with a gap there.
            if (meta.uptoSeq !in r.gaps) r.gaps = r.gaps + meta.uptoSeq
            // Nothing of it can be read again for its likes' origins either: the catch-up, if it was done, stays done.
            if (r.likesUpto >= r.seen) r.likesUpto = maxOf(r.seen, meta.uptoSeq)
            r.seen = maxOf(r.seen, meta.uptoSeq)
            r.snapUpto = meta.uptoSeq
            return
        }
        val st = MirrorWire.readState(SyncCrypto.openParts(key, c.sp.spaceId, { i, n -> SyncCrypto.Place.snapshot(meta.uptoSeq, i, n) }, envs))
        if (st.uptoSeq != meta.uptoSeq) throw Offline(UNFINISHED)
        val wasDeleted = deletedIn(r.view)
        // The view it had fills the origins a snapshot from a device that predates them left out (sync-v1 §7.1 rule 9).
        r.view = MirrorView.fromState(st, r.view)
        comeBack(c, wasDeleted)
        snapshotCovers(c, st)
        r.covers.upto = st.uptoSeq
        r.likesUpto = st.uptoSeq
        val cfg = c.cfg
        if (joinedNow(c, Kind.LIKES) && cfg.likes.dir.phoneApplies && st.uptoSeq > cfg.likes.since) {
            // The likes as the view now holds them: the snapshot's, with the origins the view kept.
            applyLikeOps(c, r.view.likes.map { MirrorOp.Like(it.s, it.on, it.at, it.likedOn) })
        }
        if (joinedNow(c, Kind.PLAYS) && cfg.plays.dir.phoneApplies && st.uptoSeq > cfg.plays.since) {
            if (st.playsClearedBefore > r.clearMark) {
                // A clear for every device this phone didn't see happen: plays from other devices before it go; its own stay.
                // Every other device's, also one the snapshot no longer lists because all its plays were cleared (sync-v1 §7.2).
                // The library first, then the marks that say it happened (review M1).
                lib.dropOthersBefore(st.playsClearedBefore)
                r.clearMark = st.playsClearedBefore
                r.basePlays = r.basePlays.copy(clearedBefore = maxOf(r.basePlays.clearedBefore, st.playsClearedBefore))
            }
            lib.addPlays(st.plays.filter { it.device != c.me && it.playedAt >= r.clearMark }.map { PlayRec(it.s, it.playedAt, it.device) })
        }
        if (joinedNow(c, Kind.PLAYLISTS) && st.uptoSeq > cfg.playlists.since && cfg.playlists.dir.phoneApplies) {
            val arriving = st.playlists.filter { it.id in cfg.ids && !it.ro }.map { p -> Arrival(MirrorOp.Pl(p.id, p.at, p.hash, p.name, p.items, p.follow, p.ro), p.hash) }
            val adopted = adoptArriving(c, arriving)
            for (a in arriving) if (a !in adopted) applyPl(c, a.op, a.hash)
        }
        r.seen = st.uptoSeq
        r.snapUpto = st.uptoSeq
        r.snapEpoch = maxOf(r.snapEpoch, meta.epoch)
        r.logBytes = 0
        r.gaps = r.gaps.filter { it > st.uptoSeq }
    }

    /**
     * [likesLive], [playsLive]: [device] had joined that kind before this batch ([applyEntry]). Only a browser's live changes go
     * on through the phone's own switches (likes to the services, plays to YouTube Music history); another phone's never do: it
     * sends its own.
     */
    private suspend fun applyToLibrary(c: Ctx, device: String, ops: List<MirrorOp>, likesLive: Boolean, playsLive: Boolean) {
        val r = c.r
        val cfg = c.cfg
        val browser = c.roster[device] == TYPE_WEB
        if (joinedNow(c, Kind.LIKES) && cfg.likes.dir.phoneApplies) {
            val likes = ops.filterIsInstance<MirrorOp.Like>()
            if (likes.isNotEmpty()) applyLikeOps(c, likes, live = browser && likesLive)
        }
        if (joinedNow(c, Kind.PLAYS) && cfg.plays.dir.phoneApplies) {
            val adds = mutableListOf<PlayRec<WireSong>>()
            suspend fun flush() {
                if (adds.isNotEmpty()) lib.addPlays(adds.toList(), live = browser && playsLive)
                adds.clear()
            }
            for (o in ops) {
                when (o) {
                    is MirrorOp.Play -> if (o.playedAt >= r.clearMark) adds += PlayRec(o.s, o.playedAt, device)
                    is MirrorOp.ClearPlays -> {
                        flush()
                        if (o.all) {
                            // "Also on Pixel 6": the listener chose to clear this phone's History too, up to that moment.
                            if (o.before > r.clearMark) {
                                lib.dropPlaysBefore(o.before, r.basePlays.coveredFrom)
                                r.clearMark = o.before
                            }
                            r.basePlays = r.basePlays.copy(clearedBefore = maxOf(r.basePlays.clearedBefore, minOf(o.before, r.clearMark)))
                        } else {
                            lib.dropPlaysFrom(device, o.before)
                        }
                    }
                    else -> Unit
                }
            }
            flush()
        }
        if (cfg.playlists.dir != Dir.OFF && joinedNow(c, Kind.PLAYLISTS) && cfg.playlists.dir.phoneApplies) {
            val arriving = ops.filterIsInstance<MirrorOp.Pl>().filter { it.id in cfg.ids }.map { Arrival(it, MirrorView.hashOf(it)) }
            // "Same songs = one" first; the version a playlist here became is not applied again (later ones of its id are).
            val adopted = adoptArriving(c, arriving)
            for (a in arriving) if (a !in adopted) applyPl(c, a.op, a.hash)
        }
    }

    /**
     * Remote like ops: the base takes the newer stamp (`on` and the origins together); the same record read again only fills
     * origins it lacks (sync-v1 §7.1 rule 4). The library follows, except songs changed here and not sent yet (rule 7): a like with
     * `stash` (unknown counts as `stash`) is a Stash like here; a like without `stash`, and an unlike, clear the Stash like here only
     * (a service's list is never touched); a fill without `stash` clears it too (it was taken as a Stash like while its origins
     * were unknown). [live]: a browser's ops read from the log after its own first merge: what the library took from them is
     * noted for [sendLive]. A first merge, a snapshot or a release of held unlikes never is.
     */
    private suspend fun applyLikeOps(c: Ctx, ops: List<MirrorOp.Like>, live: Boolean = false) {
        val recs = c.r.baseLikes.toMutableList()
        val idx = SongIndex.of(recs.mapIndexed { i, x -> x.s to i })
        val touched = LinkedHashMap<Int, WireSong>()
        val filled = LinkedHashMap<Int, WireSong>()
        for (op in ops) {
            var i = idx.find(op.s)
            if (i == null) {
                i = recs.size
                idx.add(op.s, i)
                recs += baseLike(op.s, op, listedOf(c, op, null))
            } else {
                when (LikesMerge.over(recs[i], op)) {
                    LikesMerge.Over.REPLACE -> recs[i] = baseLike(recs[i].s, op, listedOf(c, op, recs[i]))
                    LikesMerge.Over.FILL -> {
                        recs[i] = recs[i].copy(likedOn = op.likedOn)
                        if (c.pendingLikes?.has(op.s) != true) filled[i] = op.s
                        continue
                    }
                    null -> continue
                }
            }
            if (c.pendingLikes?.has(op.s) != true) touched[i] = op.s
        }
        val on = touched.filterKeys { recs[it].on && LikeOrigins.hearted(recs[it].likedOn) }.values.toList()
        val off = touched.filterKeys { !recs[it].on || !LikeOrigins.hearted(recs[it].likedOn) }.values +
            filled.filterKeys { it !in touched && !LikeOrigins.hearted(recs[it].likedOn) }.values
        // The library first: the base says these are applied only once they are. A base moved before a write that failed
        // reads, on the next run, as this phone having undone them, and sends the opposite to every device (review M1).
        val wrote = if (on.isNotEmpty() || off.isNotEmpty()) lib.setLikes(on, off, wall(c)) else LikeWrite()
        c.r.baseLikes = recs
        if (live) noteLive(c, ops, wrote, touched.entries.associate { (i, s) -> s to recs[i].at })
        // Only a Stash like can be one this phone couldn't hold: a service-only like here is liked (or not) on its service.
        settleUnheld(c, on)
    }

    /** Notes a live batch: its push's size, and per row what the library here took from it (a new like, a Stash like cleared). */
    private fun noteLive(c: Ctx, ops: List<MirrorOp.Like>, wrote: LikeWrite, stampOf: Map<WireSong, Hlc>) {
        if (ops.size > MAX_LIKES_PER_PUSH) c.bulkStamps += ops.map { it.at }
        for (op in ops) c.pushSizes.merge(op.at, 1) { a, b -> a + b }
        fun note(s: WireSong, id: Long, liked: Boolean) {
            val at = stampOf[s] ?: return
            val was = c.liveLikes[id]
            c.liveLikes[id] = was?.copy(liked = liked, at = maxOf(was.at, at)) ?: LiveLike(id, wasLiked = !liked, liked = liked, at = at)
        }
        for ((s, id) in wrote.liked) note(s, id, liked = true)
        for ((s, id) in wrote.unliked) note(s, id, liked = false)
    }

    /**
     * Sends on what a browser changed live this run, on the run's final state (owner's decision 3): per row only a real change
     * (liked then unliked again is nothing), never from a push that changed more than [MAX_LIKES_PER_PUSH] likes at once (a
     * Spotify-export import on the web, likes made there offline for a while: not hearts, and the bulk write the services flag
     * most), and only the newest [MAX_LIKES_ONWARD]. Everything else stays a Stash like here; a heart made on this phone still
     * goes as always.
     */
    private suspend fun sendLive(c: Ctx) {
        val changes = c.liveLikes.values.filter { it.liked != it.wasLiked }
        c.liveLikes.clear()
        if (changes.isEmpty()) return
        val hearts = changes.filter { it.at !in c.bulkStamps && (c.pushSizes[it.at] ?: 0) <= MAX_LIKES_PER_PUSH }
        val newest = hearts.sortedByDescending { it.at }.take(MAX_LIKES_ONWARD).sortedBy { it.at }
        if (newest.size < changes.size) {
            Log.i(TAG, "${changes.size - newest.size} like change(s) from the web not sent on (bulk, or over $MAX_LIKES_ONWARD a run)")
        }
        if (newest.isEmpty()) return
        try {
            lib.sendOn(newest.map { it.trackId to it.liked })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "couldn't send web likes on: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Likes this phone couldn't take (no row could hold the song here) must not look like unlikes made here: their base records
     * say `on: false`, so the next diff doesn't send them back as removed.
     */
    private suspend fun settleUnheld(c: Ctx, on: List<WireSong>) {
        if (on.isEmpty()) return
        val held = SongIndex.of(lib.likes().map { it.s to true })
        val missing = on.filter { !held.has(it) }
        if (missing.isEmpty()) return
        val miss = SongIndex.of(missing.map { it to true })
        c.r.baseLikes = c.r.baseLikes.map { if (it.on && miss.has(it.s)) it.copy(on = false, likedOn = null, listed = null) else it }
        Log.w(TAG, "${missing.size} mirrored like(s) couldn't be held here")
    }

    private fun BasePl.version() = PlVersion(name, items, at, follow?.follow(), ro)

    /** This phone's version of mirrored playlist [mid], or null when it has none. */
    private suspend fun localVersion(c: Ctx, mid: String): PlVersion<WireSong>? {
        val m = c.r.map[mid] ?: return null
        return localVersionOf(c, mid, lib.playlist(m.localId) ?: return null)
    }

    /** [v] (mirrored playlist [mid] as read here) as this phone's version of it. */
    private fun localVersionOf(c: Ctx, mid: String, v: LocalVersion): PlVersion<WireSong> {
        val m = c.r.map.getValue(mid)
        val base = c.r.basePlaylists[mid]?.version()
        val pv = PlVersion(v.name, withGhosts(c.r.ghosts[mid], v.items), Hlc(0, 0, c.me), v.follow ?: m.follow?.follow(), v.ro)
        val at = if (base != null && PlaylistMerge.sameVersion(pv, base)) base.at else PlaylistMerge.localVersionAt(base?.at, null, c.r.last, wall(c), c.me)
        return pv.copy(at = at)
    }

    /** The songs of [items] this phone doesn't hold, each with where it sits among the held ones ([heldNow], as listed here). */
    private fun ghostsOf(items: List<WireSong>, held: List<Boolean>, heldNow: List<WireSong>): List<Ghost> {
        val out = mutableListOf<Ghost>()
        var k = 0
        items.forEachIndexed { i, s ->
            if (held.getOrElse(i) { false }) {
                k++
            } else {
                out += Ghost(s, k, heldNow.getOrNull(k - 1), heldOf = heldNow.count { SongKey.sameSong(it, s) })
            }
        }
        return out
    }

    /**
     * [items] (this phone's list) with the songs it couldn't hold put back in place (B2): each group right after the held song it
     * followed, else where the previous group went, else at the start. So the phone never sends them as removed.
     */
    private fun withGhosts(ghosts: List<Ghost>?, items: List<WireSong>): List<WireSong> {
        if (ghosts.isNullOrEmpty()) return items
        val out = items.toMutableList()
        var cursor = 0
        // A ghost of a song the phone added or removed since (its count here moved) is the listener's edit: not put back (R-N5).
        val live = ghosts.filter { g -> items.count { SongKey.sameSong(it, g.s) } == g.heldOf }
        for ((_, group) in live.groupBy { it.heldBefore }.toSortedMap()) {
            val after = group.first().after
            if (after != null) {
                val i = (cursor until out.size).firstOrNull { SongKey.sameSong(out[it], after) }
                if (i != null) cursor = i + 1
            }
            out.addAll(cursor.coerceAtMost(out.size), group.map { it.s })
            cursor = (cursor + group.size).coerceAtMost(out.size)
        }
        return out
    }

    private suspend fun applyPl(c: Ctx, op: MirrorOp.Pl, hash: String) {
        val r = c.r
        if (op.id in r.letGo) return // let go here: the shared choice drops it on this run; nothing brings it back
        // A copy of a list here (#1110): the list here is the one, also while Library doesn't show it (one left off in Download
        // mode is in the Sync tab). Let in only for that time, the copy would come and go with the mode, a switch or a download,
        // and a phone in Download mode would get a playlist for every mix and album it holds nothing of. A copy already here is
        // mapped and goes on with its changes: until [tidyServiceCopies] takes it, or for good when the listener changed it here.
        if (op.id in r.shadowed || (op.id !in r.map && op.id in copiesHere(c))) return
        r.everywhere[op.id]?.let { chosen ->
            // Deleted here with "Everywhere", not sent yet: an older remote edit loses (the delete goes); a newer one wins.
            if (op.at <= chosen) return
            r.everywhere = r.everywhere - op.id
        }
        // Read once: the version merged and the order it was read in, so a move made here meanwhile is never reset (M-g).
        val read = r.map[op.id]?.let { lib.playlist(it.localId) }
        val local = read?.let { localVersionOf(c, op.id, it) }
        val localHash = local?.let { SyncHashes.playlistHash(it.name, it.items, it.follow) }
        val baseRec = r.basePlaylists[op.id]
        val base = baseRec?.version()
        // An op that didn't start from this base ran concurrently with it: merged against the version it did start from (A5).
        val ancestor = op.parent?.takeIf { baseRec != null && it != baseRec.hash }
            ?.let { p -> r.pastPlaylists[op.id]?.lastOrNull { it.hash == p }?.version() }
        val remote = PlVersion(op.name, op.items, op.at, op.follow, op.ro)
        val res = PlaylistMerge.merge(
            phone = true, base = base, local = local, localHash = localHash, remote = remote, parent = op.parent, fromPhone = false,
            baseHash = baseRec?.hash, ancestor = ancestor,
        )
        if (res.action == PlaylistMerge.Action.TAKE || res.action == PlaylistMerge.Action.MERGE) {
            val v = res.local
            val mapped = r.map[op.id]
            if (v?.items == null) {
                if (mapped != null) {
                    // Unmapped and saved before the library forgets it, so a crash between the two can't read as "gone here".
                    // Until the copy is gone it stays recognisable as this mirror id ([MirrorRecord.deleting]): a run that stops
                    // between the two deletes it at its start, never taking it for a playlist of this phone's own (review I1).
                    r.map = r.map - op.id
                    r.ghosts = r.ghosts - op.id
                    r.deleting = r.deleting + (op.id to mapped.localId)
                    save(c)
                    lib.deletePlaylist(mapped.localId)
                    r.deleting = r.deleting - op.id
                }
                r.ghosts = r.ghosts - op.id
            } else if (mapped != null && local != null && op.id !in r.ghosts && PlaylistMerge.sameVersion(v, local)) {
                // That version here already, every song of it (a first merge finds each playlist so when nothing changed):
                // nothing of it is written, as in [adoptOne].
            } else {
                // Wanted again (an edit elsewhere newer than the delete): a copy not deleted yet is the one written.
                val leftover = r.deleting[op.id]
                r.deleting = r.deleting - op.id
                val put = lib.putPlaylist(mapped?.localId ?: leftover, op.id, v.name, v.items, shown = read?.order)
                r.map = r.map + (op.id to MappedPl(put.id, FollowRec.of(v.follow), sent = mapped?.sent == true))
                r.ghosts = ghostsOf(v.items, put.held, lib.playlist(put.id)?.items.orEmpty()).let { g ->
                    if (g.isEmpty()) r.ghosts - op.id else r.ghosts + (op.id to g)
                }
            }
        }
        if (res.base === base) return // an ignored read-only op keeps the old base
        val nb = res.base
        if (nb == null) {
            r.basePlaylists = r.basePlaylists - op.id
            r.covers.base = r.covers.base - op.id
            r.pastPlaylists = r.pastPlaylists - op.id
        } else {
            moveBase(r, op.id, BasePl(nb.name, nb.items, FollowRec.of(nb.follow), nb.ro, nb.at, hash))
        }
    }

    /** A playlist here that becomes one of the space's ([adoption]): its library id, the mirror id, and that version. */
    private class Adoption(val localId: Long, val mid: String, val v: BasePl)

    /** A chosen playlist's version arriving here (joined, pulled, or read from a snapshot), with its hash. */
    private class Arrival(val op: MirrorOp.Pl, val hash: String)

    /**
     * "Same songs = one" (sync-v1 §7.4): which of [here] (this phone's playlists with no mirror id, in the library's order) become
     * one of the space's chosen playlists [there] (in `playlists.ids` order), by [FirstMerge.adopt]. Offered are only versions
     * this phone never agreed on: none of its playlists maps to it, no base, no delete of its own waiting, not let go (so a
     * playlist it held and lost is never filled again from a copy here). Only a playlist with the name and follow of an offered
     * one is read whole (the rule needs its songs; the others can't match).
     */
    private suspend fun adoption(c: Ctx, here: List<LocalPlaylist>, there: List<Pair<String, BasePl>>): List<Adoption> {
        val r = c.r
        var offered = there.filter { (id, v) -> v.items != null && !v.ro && id !in r.map && id !in r.basePlaylists && id !in r.everywhere && id !in r.letGo && id !in r.shadowed }
        if (here.isEmpty() || offered.isEmpty()) return emptyList()
        // Two of one name and songs, one of them a computer's copy of a list a service syncs here (#1110): this phone's own
        // playlist is the other one.
        val copies = copiesHere(c)
        if (copies.isNotEmpty()) offered = offered.sortedBy { (id, _) -> id in copies }
        val named = offered.groupBy { (_, v) -> SongKey.fold(v.name) to v.follow?.id }
        val mapped = notOwn(r)
        // One that also holds songs the mirror doesn't carry (no artist, or past the cap) goes by the songs it does: they stay
        // where they are when the space's version is written here ([RoomMirrorLibrary.keepHeld]). Kept apart, it would be one
        // more playlist on every device after every restored backup.
        val cands = here.filter { it.id !in mapped && !it.ro }.mapNotNull { p ->
            val there = named[SongKey.fold(p.name) to p.follow?.id] ?: return@mapNotNull null
            lib.playlist(p.id)?.let { Triple(p, it, there) }
        }
        // An older backup's version of this phone's own playlist can have the very songs of such a copy, and the own one there has
        // one more by now: a copy is never taken for its songs alone. Where the settings don't name the copies, one with exactly
        // the songs of a service's list of its name here counts as one.
        val lists = if (c.cfg.from.isNotEmpty() || named.values.none { it.size > 1 }) emptyList() else lib.playlists()
            .filter { it.ro && it.follow == null && (SongKey.fold(it.name) to null) in named }.mapNotNull { lib.playlist(it.id) }
        fun isCopy(id: String, o: BasePl) = id in copies || lists.any { l ->
            SongKey.fold(l.name) == SongKey.fold(o.name) && l.items.size == o.items?.size && matchOccurrences(o.items, l.items).none { it < 0 }
        }
        // First the one it was made here for ([own], [keysBack]): two with one name could each become the other, and the computer
        // would get both a second time. And one with the very same songs before one it holds part of ([same]), whose place it
        // could take, so that the other came in once more.
        val found = LinkedHashMap<String, Adoption>()
        val done = HashSet<Long>()
        for (own in listOf(true, false)) for (same in listOf(true, false)) for ((p, v, there) in cands) {
            val made = p.copyOf ?: p.was
            if (p.id in done || (own && made == null)) continue
            // With no song the mirror carries there is nothing to go by: it is only ever one that has none there either, and only at
            // a first merge. Any other time that is a new playlist of that name, and deleting it would take this one along.
            if (v.held > 0 && v.items.isEmpty() && (!same || joinedNow(c, Kind.PLAYLISTS))) continue
            val fits = there.filter { (id, o) ->
                id !in found && (!own || id == made) && (!same || (o.items?.size == v.items.size && (own || !isCopy(id, o))))
            }
            val mid = FirstMerge.adopt(
                listOf(FirstMerge.AdoptHere(v.name, v.items, v.follow?.id, ro = v.ro)),
                fits.map { (id, o) -> FirstMerge.AdoptThere(id, o.name, o.items, o.follow?.id) },
            ).single() ?: continue
            found[mid] = Adoption(p.id, mid, fits.first { it.first == mid }.second)
            done += p.id
        }
        return found.values.toList()
    }

    /**
     * The playlists a restored backup brought back that are mirrored again as what they were go by their lasting ids again
     * ([MirrorLibrary.takeKeyBack]), however they were found: by the same songs, by name, written here or left as they are. Only
     * once the record says which they are: with its id back but no mapping, a playlist would be written over by the next version of
     * that id ([MirrorLibrary.putPlaylist] finds it by it), also after the listener changed it. Looked at in every run, so one that
     * stops in between loses nothing.
     */
    private suspend fun keysBack(c: Ctx) {
        if (c.r.map.isEmpty()) return
        val back = lib.playlists().filter { p -> p.was != null && c.r.map[p.was]?.localId == p.id }
        if (back.isEmpty()) return
        save(c)
        for (p in back) lib.takeKeyBack(p.id, p.was!!)
    }

    /**
     * Playlist [Adoption.localId] becomes the space's playlist [Adoption.mid] at version [Adoption.v]: the space's name and songs
     * (in its order) written here first, and only then the mapping, the songs it can't hold (ghosts) and that version as the
     * base. So the next diff finds it equal to its base and sends nothing; a base moved while the old songs were still here
     * would read the space's extra songs as removed here. The caller saves: everything of it is in the library by then.
     */
    private suspend fun adoptOne(c: Ctx, a: Adoption) {
        val r = c.r
        val items = a.v.items ?: return
        // Those songs in that order already, as every playlist is after a restore of the library it was: left as it is. Written
        // again, a song this library has twice could become its other row (the listener's own file a stream), and each song
        // would count as added today.
        val here = lib.playlist(a.localId)
        val same = here != null && PlaylistMerge.sameVersion(PlVersion(here.name, here.items, a.v.at, here.follow, here.ro), a.v.version())
        val put = if (same) PutPlaylist(a.localId, items.map { true }) else lib.putPlaylist(a.localId, a.mid, a.v.name, items)
        // Counted as changed here ([MappedPl.sent]): after a restored backup nothing says any more whether the listener did, and
        // [tidyServiceCopies] would delete it here if they hadn't.
        r.map = r.map + (a.mid to MappedPl(put.id, a.v.follow, sent = true))
        r.ghosts = ghostsOf(items, put.held, lib.playlist(put.id)?.items.orEmpty()).let { g ->
            if (g.isEmpty()) r.ghosts - a.mid else r.ghosts + (a.mid to g)
        }
        moveBase(r, a.mid, a.v)
    }

    /**
     * "Same songs = one" as the space's playlists arrive: each arriving one (the first version of its id) is offered, in
     * `playlists.ids` order, to this phone's playlists with no mirror id. The arrivals a playlist here became: that version is
     * here with it as the base, so it is not applied again.
     */
    private suspend fun adoptArriving(c: Ctx, arriving: List<Arrival>): Set<Arrival> {
        if (arriving.isEmpty() || !c.cfg.playlists.dir.phoneApplies) return emptySet()
        val first = LinkedHashMap<String, Arrival>()
        for (a in arriving) first.putIfAbsent(a.op.id, a)
        val there = c.cfg.ids.mapNotNull { id ->
            first[id]?.let { a -> id to BasePl(a.op.name, a.op.items, FollowRec.of(a.op.follow), a.op.ro, a.op.at, a.hash) }
        }
        // Most runs only bring edits of playlists mapped here already, or of a computer's copies: then the library isn't read.
        fun isNew(id: String) = id !in c.r.map && id !in c.r.basePlaylists && id !in c.r.shadowed
        if (there.none { (id, _) -> isNew(id) }) return emptySet()
        val done = HashSet<Arrival>()
        val here = lib.playlists()
        // Saved once, below: a run that stops in between reads the same arrivals again, and finds a playlist it wrote as it is.
        for (a in adoption(c, here, there)) {
            adoptOne(c, a)
            done += first.getValue(a.mid)
        }
        // Then a copy of a list a service syncs here (#1110): never written here as a second playlist beside it. One the
        // settings name ([copiesHere]) is passed over as it is applied; this finds those an older computer sent unnamed.
        val copies = copiesHere(c)
        val left = there.filter { (id, _) -> isNew(id) && id !in copies }
        val shadows = shadowing(c, here, left)
        for ((mid, localId) in shadows) {
            c.r.shadowed = c.r.shadowed + (mid to localId)
            done += first.getValue(mid)
        }
        if (done.isNotEmpty()) save(c)
        return done
    }

    /**
     * Playlists of the space kept out until now ([MirrorRecord.shadowed]) come in at the version the view holds: the log was read
     * past it, and another edit may never come. One the settings name as a copy of a list here stays out ([applyPl]).
     */
    private suspend fun bringIn(c: Ctx, mids: Set<String>) {
        if (mids.isEmpty() || !c.cfg.playlists.dir.phoneApplies) return
        val arriving = mids.mapNotNull { id ->
            c.r.view.playlists[id]?.takeIf { it.seq > c.cfg.playlists.since && !it.ro }
                ?.let { v -> Arrival(MirrorOp.Pl(id, v.at, v.hash, v.name, v.items, v.follow?.follow(), v.ro), v.hash) }
        }
        val adopted = adoptArriving(c, arriving)
        for (a in arriving) if (a !in adopted) applyPl(c, a.op, a.hash)
    }

    /**
     * The chosen playlists that are a computer's copies of lists this phone has itself (#1110), each with whether that list is
     * shown here now: the settings say which list each was taken from ([MirrorConfig.from]), and it is one a service syncs here,
     * a mix, a saved album or a Stash Mix ([MirrorLibrary.listsHere]). Exact, whatever became of the names and songs on either
     * side since: a mix changes its songs every day. Read once a run, and again only when the settings changed under it.
     */
    private suspend fun copiesHere(c: Ctx): Map<String, Boolean> {
        val from = c.cfg.from
        c.copies?.let { (of, copies) -> if (of == from) return copies }
        val lists = if (from.isEmpty()) emptyMap() else lib.listsHere(from.values.toSet())
        val copies = from.mapNotNull { (mid, list) -> lists[list]?.let { mid to it } }.toMap()
        c.copies = from to copies
        return copies
    }

    /**
     * Which of [there] (the space's chosen playlists, in `playlists.ids` order) are plain copies of a read-only playlist [here]
     * that a service syncs (#1110), by [FirstMerge.copyOfServiceList]: a computer that took this phone's library holds Spotify's
     * and YouTube Music's lists as plain playlists and sends them so. For the copies of a computer that doesn't say which list
     * each was taken from ([copiesHere] tells the others), so only while the settings name none. Per match, the mirror id and the
     * list here; each list here stands for one at most, and none mirrored or standing for one already, nor one the listener
     * doesn't see now ([MirrorLibrary.shownNow]). Only lists here with an offered one's name are read whole.
     */
    private suspend fun shadowing(c: Ctx, here: List<LocalPlaylist>, there: List<Pair<String, BasePl>>): List<Pair<String, Long>> {
        val r = c.r
        // Once copies are named, one that isn't is the listener's own playlist, whatever list here has its name and songs: they may
        // have added it to YouTube Music themselves, and the next sync brought it here.
        if (c.cfg.from.isNotEmpty()) return emptyList()
        val offered = there.filter { (id, v) -> v.items != null && !v.ro && v.follow == null && id !in r.everywhere && id !in r.letGo }
        if (offered.isEmpty()) return emptyList()
        val taken = r.shadowed.values.toHashSet()
        val mapped = notOwn(r)
        val names = offered.mapTo(HashSet()) { (_, v) -> SongKey.fold(v.name) }
        val cands = here.filter { it.ro && it.follow == null && it.id !in mapped && it.id !in taken && SongKey.fold(it.name) in names }
        if (cands.isEmpty()) return emptyList()
        val shown = lib.shownNow()
        val read = HashMap<Long, LocalVersion?>()
        val out = ArrayList<Pair<String, Long>>()
        for ((mid, v) in offered) {
            val name = SongKey.fold(v.name)
            for (p in cands) {
                if (p.id in taken || p.id !in shown || SongKey.fold(p.name) != name) continue
                val local = read.getOrPut(p.id) { lib.playlist(p.id) } ?: continue
                if (!local.ro || !FirstMerge.copyOfServiceList(local.name, local.items, v.name, v.items!!)) continue
                out += mid to p.id
                taken += p.id
                break
            }
        }
        return out
    }

    /**
     * The copies this phone already made of a list it has itself (#1110: Spotify playlists twice after a computer signed in to
     * the account): a playlist the mirror wrote here as new for the space's plain copy of one of them ([copiesHere], or
     * [shadowing] for one the settings don't name), unchanged here since, whose list is shown here. Each such copy goes from this
     * phone only: nothing is sent, it stays as it is on the other devices, and it isn't written here again (one the settings
     * don't name: its mirror id stands for the list here from now on, [MirrorRecord.shadowed]). Never touched: a copy the
     * listener changed here ([MappedPl.sent]) or has Download on for ([LocalPlaylist.keepOffline]: the songs still waiting would
     * never come, and nothing would say so; it goes once Download is off), one whose list isn't shown here (removed because of the
     * double, say, or left off in Download mode: the copy is the only one the listener sees), and this phone's own playlists. Also
     * ends the shadows whose list here is gone or no longer synced, and all of them once the settings name copies.
     */
    private suspend fun tidyServiceCopies(c: Ctx) {
        val r = c.r
        val cfg = c.cfg
        if (cfg.playlists.dir == Dir.OFF || !joinedNow(c, Kind.PLAYLISTS)) return
        if (r.map.isEmpty() && r.shadowed.isEmpty()) return
        val here = lib.playlists()
        val byId = here.associateBy { it.id }
        // Named copies need no shadow, and what the settings don't name was kept out for its name alone: that comes in now.
        val ended = r.shadowed.filterValues { id -> cfg.from.isNotEmpty() || byId[id]?.ro != true }.keys
        if (ended.isNotEmpty()) r.shadowed = r.shadowed - ended
        if (cfg.from.isNotEmpty()) bringIn(c, ended)
        val named = copiesHere(c).filterValues { shown -> shown }.keys
        // Only a copy the settings name, or one with the name of a list here that could stand for it, is read whole: most runs
        // read none.
        val mapped = notOwn(r)
        val standing = r.shadowed.values.toHashSet()
        val names = if (cfg.from.isNotEmpty()) emptySet<String>() else
            here.filter { it.ro && it.follow == null && it.id !in mapped && it.id !in standing }.mapTo(HashSet()) { SongKey.fold(it.name) }
        val copies = if (names.isEmpty() && named.isEmpty()) emptyMap() else r.map.filter { (mid, m) ->
            mid in cfg.ids && mid !in r.everywhere && mid !in r.letGo && !m.sent &&
                byId[m.localId]?.let { !it.ro && it.copyOf == mid && it.follow == null && !it.keepOffline && (mid in named || SongKey.fold(it.name) in names) } == true
        }
        val there = copies.mapNotNull { (mid, m) ->
            // Only a version another device wrote: once this phone sent one of its own, the playlist is the listener's here too.
            val base = r.basePlaylists[mid]?.takeIf { it.items != null && !it.ro && it.at.device != c.me } ?: return@mapNotNull null
            val v = lib.playlist(m.localId)?.takeIf { it.held == 0 } ?: return@mapNotNull null
            // Changed here since the space's version: the listener's edit is never lost, so it stays a playlist of its own.
            if (!PlaylistMerge.sameVersion(localVersionOf(c, mid, v), base.version())) return@mapNotNull null
            mid to base
        }
        // Each with the list here it stands for from now on; null for one the settings name.
        val gone: List<Pair<String, Long?>> = there.mapNotNull { (mid, _) -> if (mid in named) mid to null else null } +
            there.filter { (mid, _) -> mid !in named }.let { if (it.isEmpty()) emptyList() else shadowing(c, here, it) }
        for ((mid, localId) in gone) {
            val copy = r.map.getValue(mid).localId
            // Unmapped and saved before the copy goes, as a delete from elsewhere is (review I1): a run that stops between the
            // two deletes it at its start ([finishDeletes]), never taking it for a playlist of this phone's own.
            r.map = r.map - mid
            r.ghosts = r.ghosts - mid
            r.basePlaylists = r.basePlaylists - mid
            r.pastPlaylists = r.pastPlaylists - mid
            r.covers.base = r.covers.base - mid
            if (localId != null) r.shadowed = r.shadowed + (mid to localId)
            r.deleting = r.deleting + (mid to copy)
            save(c)
            try {
                lib.deletePlaylist(copy)
                r.deleting = r.deleting - mid
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (stopsTheRun(e)) throw e
                Log.w(TAG, "a copy of a service's list is still here: ${e.javaClass.simpleName}")
            }
        }
        if (gone.isNotEmpty() || ended.isNotEmpty()) {
            Log.i(TAG, "service lists: ${gone.size} copies gone from here, ${ended.size} no longer stand for one")
            save(c)
        }
    }

    /**
     * [mid]'s base becomes [next]; the one it replaces joins the last [PAST_BASES] kept, which a concurrent op can name as its
     * `parent`. Without them, this phone's own pushed edit was the base when the other side's concurrent edit arrived, and
     * each side took the other's version for good (audit A5).
     */
    private fun moveBase(r: MirrorRecord, mid: String, next: BasePl) {
        val old = r.basePlaylists[mid]
        if (old != null && old.hash != next.hash) {
            val past = r.pastPlaylists[mid].orEmpty().filter { it.hash != old.hash } + old
            r.pastPlaylists = r.pastPlaylists + (mid to past.takeLast(PAST_BASES))
        }
        r.basePlaylists = r.basePlaylists + (mid to next)
    }

    // -------------------------------------------------------------------------------------------- first merge

    private suspend fun join(c: Ctx) {
        val r = c.r
        val cfg = c.cfg
        for (k in Kind.entries) {
            val kc = cfg.of(k)
            if (kc.dir == Dir.OFF) {
                r.joined = r.joined - k
                if (k == Kind.LIKES) {
                    r.question = null
                    r.answer = null
                    r.waiting = false
                }
                continue
            }
            if (r.joined[k] == kc.since) continue
            val view = MirrorView.sinceFilter(r.view, cfg)
            when (k) {
                Kind.LIKES -> joinLikes(c, kc, view)
                Kind.PLAYS -> {
                    // Plays are a grow-only set: the first merge always combines (sync-v1 §7.2, §7.4).
                    if (kc.dir.phoneApplies) {
                        if (view.clearedBefore > r.clearMark) {
                            // Older plays from other devices don't come in, and the ones already here go; this phone's own stay
                            // (sync-v1 §7.2, final check F-N1). The library first, then the mark (review M1).
                            lib.dropOthersBefore(view.clearedBefore)
                            r.clearMark = view.clearedBefore
                        }
                        lib.addPlays(view.plays.filter { it.device != c.me && it.playedAt >= r.clearMark }.map { PlayRec(it.s, it.playedAt, it.device) })
                    }
                    // Only the newest 5,000 of this phone's own plays go on a first merge; older ones count as in the base.
                    val floor = lib.ownPlayAt(FIRST_PLAYS)
                    val own = lib.ownPlays(floor).mapTo(HashSet()) { PlaysMerge.playId(it.s, it.playedAt) }
                    val ids = view.plays.filter { it.device == c.me && it.playedAt >= floor }.map { PlaysMerge.playId(it.s, it.playedAt) }.filter { it in own }
                    r.basePlays = BasePlays(floor, ids.toSet(), r.clearMark, coveredFrom = floor)
                    joinedKind(c, k)
                }
                Kind.PLAYLISTS -> {
                    // Joined again (turned off and on): the old base describes another time, so it goes (sync-v1 §7.4).
                    r.basePlaylists = emptyMap()
                    r.pastPlaylists = emptyMap()
                    r.covers.base = emptyMap() // and covers: the first sync's rule again (sync-v1 §12.5)
                    val arriving = ArrayList<Arrival>()
                    for ((id, vp) in view.playlists) {
                        if (id !in cfg.ids || id in r.letGo) continue
                        val op = MirrorOp.Pl(id, vp.at, vp.hash, vp.name, vp.items, vp.follow?.follow(), vp.ro)
                        if (kc.dir.phoneApplies && !vp.ro) {
                            arriving += Arrival(op, vp.hash)
                        } else if (r.basePlaylists[id] == null) {
                            r.basePlaylists = r.basePlaylists + (id to BasePl(vp.name, vp.items, vp.follow, vp.ro, vp.at, vp.hash))
                        }
                    }
                    // "Same songs = one" first: a playlist here that one of these holds song for song becomes it, not a second copy.
                    val adopted = adoptArriving(c, arriving)
                    for (a in arriving) if (a !in adopted) applyPl(c, a.op, a.hash)
                    takeUpSent(c, view)
                    joinedKind(c, k)
                }
            }
        }
    }

    /**
     * The chosen playlists nothing comes in for, because only this phone writes them (a service's list, and every one while
     * Playlists goes phone → web only), find their playlist here again: after a restored backup nothing else says which it is,
     * and they would stay on the web as they were for good. First the one made here for it ([LocalPlaylist.was]), if it still is
     * that very version, whoever wrote it. Else by name, one this phone wrote last, and only where there is no doubt: one of that
     * name here and one there. Nothing is written here; the next push sends what differs.
     */
    private suspend fun takeUpSent(c: Ctx, view: SpaceView) {
        val r = c.r
        val there = c.cfg.ids.filter { it !in r.map && it !in r.letGo && it !in r.everywhere }
            .mapNotNull { id -> view.playlists[id]?.let { id to it } }
            .filter { (_, v) -> v.items != null && (v.ro || !c.cfg.playlists.dir.phoneApplies) }
        if (there.isEmpty()) return
        val mapped = notOwn(r)
        val here = lib.playlists().filter { it.id !in mapped }
        val versions = there.associate { (id, v) -> id to BasePl(v.name, v.items, v.follow, v.ro, v.at, v.hash).version() }
        val found = LinkedHashMap<String, LocalPlaylist>()
        for (p in here) {
            val id = (p.copyOf ?: p.was)?.takeIf { it !in found } ?: continue
            val v = versions[id] ?: continue
            val now = lib.playlist(p.id) ?: continue
            if (PlaylistMerge.sameVersion(PlVersion(now.name, now.items, v.at, now.follow, now.ro), v)) found[id] = p
        }
        val left = (here - found.values.toSet()).groupBy { Triple(SongKey.fold(it.name), it.follow?.id, it.ro) }
        val sent = there.filter { (id, v) -> id !in found && v.at.device == c.me }
        for ((key, those) in sent.groupBy { (_, v) -> Triple(SongKey.fold(v.name), v.follow?.id, v.ro) }) {
            val mine = left[key]?.singleOrNull() ?: continue
            val (id, _) = those.singleOrNull() ?: continue
            found[id] = mine
        }
        r.map = r.map + found.mapValues { (_, p) -> MappedPl(p.id, FollowRec.of(p.follow), sent = true) }
    }

    private suspend fun joinLikes(c: Ctx, kc: KindConfig, view: SpaceView) {
        val r = c.r
        if (!kc.dir.phoneApplies) {
            // Phone → web only: everything here goes; the browser decides how to combine it (it receives).
            r.baseLikes = emptyList()
            joinedKind(c, Kind.LIKES)
            return
        }
        // Who waits for whose `joined` mark (sync-v1 §7.4, pinned by mirror-vectors.json "wait").
        val browsers = c.roster.filterValues { it == TYPE_WEB }.keys
        val markOf = { d: String -> MirrorView.joinMark(Kind.LIKES, kc.since, d) in view.joined }
        r.waiting = if (c.info.account != null) {
            // An account's space (sync-v1 §11.6): one rule for every device. It waits for the mark of whoever turned likes
            // on, unless that is this phone, or is unknown or no longer one of the devices.
            val by = kc.by
            by != null && by != c.me && c.info.devices.any { it.id == by } && !markOf(by)
        } else {
            when (val w = MirrorView.likesJoinWait("phone", c.me, kc.dir, kc.by, c.me, browsers)) {
                null -> false
                MirrorView.ANY_BROWSER -> browsers.none(markOf)
                else -> !markOf(w)
            }
        }
        if (r.waiting) {
            r.question = null
            return
        }
        val there = view.likes.filter { it.on }.map { it.s }
        // What is sent and counted is the filtered set; what this phone HOLDS (for what to take) is everything liked here.
        val hereAll = lib.likes()
        val here = mirrorLikes(c, hereAll)
        val n = FirstMerge.counts(here.map { it.s }, there)
        // An answer applies only while the counts the listener saw still hold; else ask again with the new ones (S11, sync-v1 §7.4).
        val answer = r.answer?.takeIf { it.since == kc.since && it.here == n.a && it.there == n.b && it.both == n.both }
        val reasked = r.answer != null && answer == null && r.answer!!.since == kc.since
        if (r.answer != null && answer == null) r.answer = null
        val choice = when {
            // Not asked (sync-v1 §7.4) when nothing is there, or nothing here is missing there (the same songs on both sides,
            // or none here): Combine then only adds the space's extras here, where "Use theirs" would end too, and nothing of
            // this phone's is left out. "0 of yours aren't in it yet" is no question.
            there.isEmpty() || n.onlyA == 0 -> FirstMergeChoice.COMBINE
            answer != null -> answer.choice
            // Nor a second time: this phone joined these likes before (its mark from since they were last turned on is in the space),
            // and only a restored backup makes this a first merge again. The question is on a page deep in Settings, and until it is
            // answered no like goes out or comes in, without a word. Both sides stay; nothing is taken out, here or there.
            markOf(c.me) -> FirstMergeChoice.COMBINE
            else -> null
        }
        val hereIdx = SongIndex.of(hereAll.map { it.s to it })
        val thereIdx = SongIndex.of(there.map { it to true })
        if (choice == null || (choice == FirstMergeChoice.MINE && !kc.dir.phoneSends)) {
            r.question = LikesQuestion(
                oneWay = !kc.dir.phoneSends, here = n.a, there = n.b, both = n.both, combined = n.combined,
                thereName = _status.value.otherName, since = kc.since,
                externalHere = here.count { it.external && !thereIdx.has(it.s) },
                changedSinceAnswer = reasked || (r.question?.changedSinceAnswer == true && r.question?.since == kc.since),
            )
            return
        }
        val at = wall(c)
        // The space's likes are written as they are received (sync-v1 §7.1 rule 7): one with `stash` (unknown counts) is a Stash
        // like here; one without makes nothing of a song this phone doesn't hold. Of a song held on both sides, Combine makes a
        // Stash like when the space's origins are known and have `stash` and here has none (the union; an unknown record keeps
        // this phone's own, so its own service likes sent before origins never come back to it as hearts); Use theirs takes the
        // space's: a Stash like when they have `stash`, the Stash like cleared when they don't. A service's list is never touched.
        // An unknown record this phone wrote is a heart too while it keeps its service likes out of the account: of those only the
        // hearts are in there, and one the restored backup holds on a service's list alone would go out as an unlike.
        val thereOn = view.likes.filter { it.on }
        val taken = thereOn.filter { !hereIdx.has(it.s) && LikeOrigins.hearted(it.likedOn) }.map { it.s }
        val both = thereOn.mapNotNull { v -> hereIdx.find(v.s)?.let { h -> v to h } }
        when (choice) {
            FirstMergeChoice.COMBINE -> {
                val unknownIsHeart = { v: ViewLike -> ownLikesOnly(c) && v.at.device == c.me }
                val hearts = both.filter { (v, h) -> h.external && v.likedOn?.contains(LikeOrigins.STASH) ?: unknownIsHeart(v) }.map { it.first.s }
                lib.setLikes(taken + hearts, emptyList(), at)
            }
            FirstMergeChoice.THEIRS -> {
                val hearts = both.filter { (v, h) -> h.external && LikeOrigins.hearted(v.likedOn) }.map { it.first.s }
                val cleared = both.filter { (v, h) -> !h.external && !LikeOrigins.hearted(v.likedOn) }.map { it.first.s }
                lib.setLikes(taken + hearts, here.filter { !thereIdx.has(it.s) }.map { it.s } + cleared, at)
            }
            // The library stays; the diff sends this phone's likes and an unlike for each extra there. Confirmed with red counts
            // and a second tap: the mass-removal hold must not catch it (R-N3).
            FirstMergeChoice.MINE -> r.allowRemovals = true
        }
        // A service like there that no list here holds (liked on Spotify since the backup that was restored, or on another phone's
        // list) is noted as none of this phone's: nobody unliked it, so the push of this run doesn't either. With Use mine every
        // service there counts as this phone's own, so the extras do go, also when a later run finishes the push.
        r.baseLikes = view.likes.map { baseLike(it.s, it, if (choice == FirstMergeChoice.MINE) LikeOrigins.services(it.likedOn) else emptyList()) }
        noteLists(c, hereAll, owns(), places(c))
        r.keptLikes = emptyList()
        if (choice != FirstMergeChoice.MINE) settleUnheld(c, taken)
        if (choice == FirstMergeChoice.THEIRS) {
            // Liked here through a service's list (Spotify, YouTube Music, SoundCloud), also once its Stash like is cleared: a
            // mirror can't un-like there, so they stay liked here, and the base says `on: false` so they aren't sent back as likes
            // (sync-v1 §7.1).
            val stamp = Hlc.tick(c.r.last, at, c.me).also { c.r.last = it }
            val stays = hereAll.filter { l -> !thereIdx.has(l.s) && (l.external || l.likedOn.orEmpty().any { it != LikeOrigins.STASH }) }
            r.baseLikes = r.baseLikes + stays.map { BaseLike(it.s, false, stamp) }
        }
        joinedKind(c, Kind.LIKES)
        r.question = null
        r.answer = null
        c.pendingLikes = null
    }

    /** This phone joined [k]: the next batch says so (`joined`), so a side waiting for it can compare. */
    private fun joinedKind(c: Ctx, k: Kind) {
        val since = c.cfg.of(k).since
        c.r.joined = c.r.joined + (k to since)
        c.r.marks = c.r.marks.filter { it.kind != k } + PendingMark(k, since)
    }

    /**
     * An account's space (design 2026-11-28 §3, §5.2): everything mirrors, both ways, with nothing to choose. Whatever the
     * shared settings say, a device makes them say so: every kind `both`, "new playlists too" on, and every playlist made in
     * Stash on this phone among the chosen ones. Written as the ordinary shared settings, so the first merge is today's
     * (the device that turns a kind on joins at once; the next one compares, and asks about likes only when both sides
     * differ). Playlists that come from a service stay out until they are matched by the service's own id (phase A5): two
     * phones syncing one Spotify account would otherwise double them. A space with no account never comes here.
     */
    private suspend fun accountDefaults(c: Ctx) {
        val cfg = c.cfg
        val dirs = Kind.entries.filter { cfg.of(it).dir != Dir.BOTH }.associateWith { Dir.BOTH }
        val mapped = notOwn(c.r)
        val fresh = lib.playlists().filter { it.id !in mapped && !it.ro }.map { it.id }
        if (dirs.isEmpty() && cfg.newOnes && fresh.isEmpty()) return
        // With no settings in the space at all (nothing ever mirrored there) `since` is 0 (sync-v1 §11.6); a kind that was
        // off gets the log position this run pulled to, as any device turning it on does.
        val never = c.r.configServerAt == 0L
        writeConfig(c, MirrorChange(dirs = dirs, add = fresh, newOnes = if (cfg.newOnes) null else true), since = if (never) 0L else null)
    }

    /** "Mirror new playlists too": playlists made here since it was turned on join the chosen ones. */
    private suspend fun mirrorNewOnes(c: Ctx) {
        val cfg = c.cfg
        if (!cfg.newOnes || !cfg.playlists.dir.phoneSends || !joinedNow(c, Kind.PLAYLISTS)) return
        val from = c.r.newOnesFrom ?: clock()
        c.r.newOnesFrom = from
        val mapped = notOwn(c.r)
        val fresh = lib.playlists().filter { it.id !in mapped && !it.ro && it.createdAt >= from }
        if (fresh.isNotEmpty()) writeConfig(c, MirrorChange(add = fresh.map { it.id }))
    }

    // -------------------------------------------------------------------------------------------- covers (sync-v1 §12)

    /**
     * A failure that stops the run wherever it comes from: a key to settle, a sign-out, or a restore that put another library here.
     * Every other failure of a cover (the network, a refusal, a file that can't be read or written) is the cover's own and never
     * stops or stalls the rest of the run (sync-v1 §12.4): covers never stop likes, plays and playlists.
     */
    private fun stopsTheRun(e: Exception): Boolean =
        e is Settle || e is LibrarySwapped ||
            (e is ApiError && (e.error.revoked || e.error.code == SyncErrorCode.ROTATION_DUE || e.error.code == SyncErrorCode.EPOCH))

    /** Runs [block], a step of the cover work: a failure that isn't [stopsTheRun] is logged and the run goes on. */
    private suspend fun coverWork(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (stopsTheRun(e)) throw e
            Log.w(TAG, "covers: $what didn't finish: ${e.javaClass.simpleName}")
        }
    }

    /** Covers to delete from the service, once each (and never one a record or an upload waiting for its op still names). */
    private fun addDead(cv: CoverState, cids: List<String>) {
        if (cids.isEmpty()) return
        cv.dead = (cv.dead + cids).distinct().takeLast(MirrorCovers.DEAD_KEPT)
    }

    /**
     * Playlist [id]'s pending upload is done with: it went ([keep] is its id), or it never will (another cover or a removal was
     * said or agreed on, or its picture isn't here any more). Then it is dead: it may have landed, and nobody else knows its id.
     */
    private fun dropPending(cv: CoverState, id: String, keep: String?) {
        val p = cv.pending[id] ?: return
        if (p.cid != keep) addDead(cv, listOf(p.cid))
        cv.pending = cv.pending - id
    }

    /** Covers read (a batch's ops, a snapshot's records) at log position [seq]: own ones read back, then merged (§12.4, §12.5). */
    private fun takeInCovers(c: Ctx, seq: Long, incoming: List<CoverIn>) {
        val cv = c.r.covers
        val base = cv.base.toMutableMap()
        val pending = cv.pending.toMutableMap()
        for (x in incoming) {
            val rb = MirrorCovers.readBack(base[x.id], pending[x.id], c.me, x)
            rb.base?.let { base[x.id] = it }
            if (rb.pending != null) pending[x.id] = rb.pending else pending.remove(x.id)
        }
        val merged = MirrorCovers.applyCovers(cv.recs, seq, incoming)
        cv.recs = merged.recs
        cv.base = base
        cv.pending = pending
        addDead(cv, merged.dead)
    }

    /** A batch's covers, at [seq]: its `plCover` ops merged into the records. The library follows in [reconcileCovers]. */
    private fun coverOps(c: Ctx, seq: Long, ops: List<MirrorOp>) {
        val incoming = ops.filterIsInstance<MirrorOp.PlCover>().map { CoverIn(it.id, it.at, it.cover) }
        if (incoming.isNotEmpty()) takeInCovers(c, seq, incoming)
    }

    /**
     * A snapshot's covers: merged into the records, never replacing them. One without `covers` says nothing (§12.4): the records
     * it may have dropped come back only with an echo, so this run sends no cover (the hold).
     */
    private fun snapshotCovers(c: Ctx, st: MirrorState) {
        val cv = c.r.covers
        val list = st.covers
        if (list != null) {
            takeInCovers(c, st.uptoSeq, list)
            cv.snap = maxOf(cv.snap, st.uptoSeq)
        } else {
            cv.bare = maxOf(cv.bare, st.uptoSeq)
            cv.hold = true
        }
    }

    /**
     * Playlists that were deleted everywhere in the view before and are not any more (an edit newer than the delete won, §7.3):
     * their cover base goes, so the run decides as on a first sync (§12.6): the record kept through the delete is taken, or the
     * device that holds the picture sends it again.
     */
    private fun comeBack(c: Ctx, wasDeleted: Collection<String>) {
        val cv = c.r.covers
        for (id in wasDeleted) if (c.r.view.playlists[id]?.items != null) cv.base = cv.base - id
    }

    /** Mirror ids whose view record is a delete (everywhere) now. */
    private fun deletedIn(view: SpaceView): Set<String> = view.playlists.filterValues { it.items == null }.keys

    /**
     * The covers of the log this phone read without keeping them (a record saved before covers): the log from `covers.upto` to
     * `seen` again, for `plCover` ops alone, through the snapshot when the log was compacted meanwhile. What can't be read again
     * (a key this phone no longer holds, a batch or snapshot that won't open or read) stays unknown: that never makes a cover dead.
     * Saved after each page. It never stops the run (§12.4): on a failure other than a key to settle or a sign-out the catch-up
     * waits for the next run where it got to, and this run sends no cover (the hold).
     */
    private suspend fun catchUpCovers(c: Ctx) {
        val r = c.r
        val cv = r.covers
        try {
            var pages = 0
            while (pages++ < MAX_PAGES && cv.upto < r.seen) {
                val res = api.logAfter(c.auth, c.sp.spaceId, cv.upto)
                if (res is SyncResult.Error && res.code == SyncErrorCode.SNAPSHOT) {
                    c.info = api.space(c.auth, c.sp.spaceId).get()
                    val meta = c.info.snapshot?.takeIf { it.parts > 0 } ?: throw ApiError(res)
                    catchUpSnapshot(c, meta)
                    save(c)
                    continue
                }
                val page = res.get()
                for (e in page.entries) {
                    if (e.seq <= cv.upto) continue
                    if (e.seq > r.seen) break
                    val key = dataKey(c, e.env.e)
                    if (key == null) {
                        cv.hold = true // passed over: what it holds stays unknown
                    } else {
                        try {
                            val batch = MirrorWire.readOps(SyncCrypto.open(key, c.sp.spaceId, SyncCrypto.Place.LOG, e.env))
                            if (batch.device == e.device) {
                                coverOps(c, e.seq, batch.ops.filter { op -> op.stamp?.let { !Hlc.fromTheFuture(it, e.serverAt) } ?: true })
                            }
                        } catch (x: MirrorWireException) {
                            cv.hold = true
                        } catch (x: SyncCryptoException) {
                            cv.hold = true
                        }
                    }
                    cv.upto = e.seq
                }
                save(c)
                if (!page.more || page.entries.isEmpty()) break
            }
            cv.upto = maxOf(cv.upto, r.seen)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (stopsTheRun(e)) throw e
            cv.hold = true // records may be missing here: no cover goes this run
        }
    }

    /**
     * A snapshot read for its covers alone ([catchUpCovers]). One that won't open or read (a changed byte, a newer format), or is
     * under a key this phone never held, is passed over: what it holds stays unknown, so this run sends no cover; one that won't
     * open or read is nothing for the echo to tell from either.
     */
    private suspend fun catchUpSnapshot(c: Ctx, meta: SnapshotMeta) {
        val cv = c.r.covers
        var st: MirrorState? = null
        try {
            st = fetchSnapshot(c, meta)
        } catch (e: MirrorWireException) {
            cv.snap = maxOf(cv.snap, meta.uptoSeq)
        } catch (e: SyncCryptoException) {
            cv.snap = maxOf(cv.snap, meta.uptoSeq)
        }
        if (st != null) snapshotCovers(c, st) else cv.hold = true
        cv.upto = maxOf(cv.upto, meta.uptoSeq)
    }

    /**
     * Where the likes came from, for what this phone read without keeping it (sync-v1 §7.1 rule 10: a record saved before likes
     * kept their origins): the log from `likesUpto` to `seen` again, for `like` ops alone, through the snapshot when the log was
     * compacted meanwhile, each page a fill ([fillLikesFrom]: never a newer or older record, never a song not held) of the base,
     * the library and the view. What can't be read again (a key this phone no longer holds, a batch or a snapshot that won't open
     * or read) is passed over: its likes stay as they are. Saved after each page. It never stops the run: on a failure other than
     * a key to settle or a sign-out, it waits for the next run where it got to.
     */
    private suspend fun catchUpLikes(c: Ctx) {
        val r = c.r
        try {
            var pages = 0
            while (pages++ < MAX_PAGES && r.likesUpto < r.seen) {
                val before = r.likesUpto
                val res = api.logAfter(c.auth, c.sp.spaceId, r.likesUpto)
                if (res is SyncResult.Error && res.code == SyncErrorCode.SNAPSHOT) {
                    c.info = api.space(c.auth, c.sp.spaceId).get()
                    val meta = c.info.snapshot?.takeIf { it.parts > 0 } ?: throw ApiError(res)
                    catchUpLikesSnapshot(c, meta)
                    save(c)
                    if (r.likesUpto == before) break // the service and the snapshot disagree: the next run
                    continue
                }
                val page = res.get()
                val reads = ArrayList<MirrorOp.Like>()
                var upto = r.likesUpto
                for (e in page.entries) {
                    if (e.seq <= upto) continue
                    if (e.seq > r.seen) {
                        upto = r.seen // everything up to `seen` is read
                        break
                    }
                    val key = dataKey(c, e.env.e)
                    if (key != null) {
                        try {
                            val batch = MirrorWire.readOps(SyncCrypto.open(key, c.sp.spaceId, SyncCrypto.Place.LOG, e.env))
                            if (batch.device == e.device) {
                                batch.ops.filterIsInstance<MirrorOp.Like>().filterTo(reads) { !Hlc.fromTheFuture(it.at, e.serverAt) }
                            }
                        } catch (x: MirrorWireException) {
                            // passed over: its likes stay as they are
                        } catch (x: SyncCryptoException) {
                            // passed over
                        }
                    }
                    upto = e.seq
                }
                fillLikesFrom(c, reads)
                r.likesUpto = maxOf(r.likesUpto, upto)
                if (!page.more || page.entries.isEmpty()) r.likesUpto = maxOf(r.likesUpto, r.seen) // the log has no more
                save(c)
                if (r.likesUpto == before) break // a page that moved nothing: the next run, not the same page again
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (stopsTheRun(e)) throw e
            Log.w(TAG, "likes' origins catch-up stopped at ${r.likesUpto}: ${e.javaClass.simpleName}")
        }
    }

    /** A snapshot read for its likes' origins alone ([catchUpLikes]). One that won't open or read is passed over. */
    private suspend fun catchUpLikesSnapshot(c: Ctx, meta: SnapshotMeta) {
        val st = try {
            fetchSnapshot(c, meta)
        } catch (e: MirrorWireException) {
            null
        } catch (e: SyncCryptoException) {
            null
        }
        if (st != null) fillLikesFrom(c, st.likes.map { MirrorOp.Like(it.s, it.on, it.at, it.likedOn) })
        c.r.likesUpto = maxOf(c.r.likesUpto, minOf(meta.uptoSeq, c.r.seen))
    }

    /**
     * The fill of sync-v1 §7.1 rules 4 and 10 from like records read again: the base, then the library (those the base filled, when
     * likes come here, except songs changed here and not sent: a filled record without `stash` clears the Stash like it was taken
     * as while its origins were unknown; one with `stash` already is one), then the view. The library first, so the base never
     * holds origins the library missed.
     */
    private suspend fun fillLikesFrom(c: Ctx, reads: List<MirrorOp.Like>) {
        if (reads.none { it.on && it.likedOn != null }) return
        val r = c.r
        val recs = reads.map { LikeRec.of(it.s, it) }
        val base = LikesMerge.fill(likeRecs(r), recs)
        if (base.filled.isNotEmpty() && joinedNow(c, Kind.LIKES) && c.cfg.likes.dir.phoneApplies) {
            val off = base.filled.map { base.recs[it] }
                .filter { c.pendingLikes?.has(it.s) != true && !LikeOrigins.hearted(it.likedOn) }
                .map { it.s }
            if (off.isNotEmpty()) lib.setLikes(emptyList(), off, wall(c))
        }
        r.baseLikes = baseLikes(base.recs)
        val view = MirrorView.fillViewLikes(r.view.likes, recs)
        if (view.filled.isNotEmpty()) r.view = r.view.copy(likes = view.recs)
    }

    /** The space's snapshot, read and opened; null when it is under a key this phone never held. */
    private suspend fun fetchSnapshot(c: Ctx, meta: SnapshotMeta): MirrorState? {
        val envs = ArrayList<SyncEnvelope>(meta.parts)
        for (i in 0 until meta.parts) {
            val part = api.snapshotPart(c.auth, c.sp.spaceId, i).get()
            if (part.uptoSeq != meta.uptoSeq) throw Offline(UNFINISHED) // replaced while reading: the next run reads the new one
            envs += part.env
        }
        val key = keyOrSettle(c, meta.epoch) ?: return null
        val st = MirrorWire.readState(SyncCrypto.openParts(key, c.sp.spaceId, { i, n -> SyncCrypto.Place.snapshot(meta.uptoSeq, i, n) }, envs))
        if (st.uptoSeq != meta.uptoSeq) throw Offline(UNFINISHED)
        return st
    }

    /** The space's cover record of [mid] as it counts here: after playlists' `since`, and none for a playlist deleted everywhere. */
    private fun coverRec(c: Ctx, mid: String): CoverRec? {
        val x = c.r.covers.recs[mid] ?: return null
        val vp = c.r.view.playlists[mid]
        return x.takeIf { it.seq > c.cfg.playlists.since && (vp == null || vp.items != null) }
    }

    /** The chosen playlists held here whose covers mirror: playlists on and joined (read-only ones too: a cover isn't their songs). */
    private fun coverPlaylists(c: Ctx): List<Pair<String, Long>> {
        val cfg = c.cfg
        if (cfg.playlists.dir == Dir.OFF || !joinedNow(c, Kind.PLAYLISTS)) return emptyList()
        return c.r.map.filter { (mid, _) -> mid in cfg.ids && mid !in c.r.letGo && mid !in c.r.deleting }.map { (mid, m) -> mid to m.localId }
    }

    private class Decision(val what: CoverDecision, val rec: CoverRec?, val local: LocalCover)

    /** [MirrorCovers.decideCover] for one held mirrored playlist, or null when it isn't here. A cover the mirror doesn't carry is "as the base". */
    private suspend fun coverDecision(c: Ctx, mid: String, localId: Long): Decision? {
        val cv = c.r.covers
        val local = lib.cover(localId) ?: return null
        val rec = coverRec(c, mid)
        val base = cv.base[mid]
        val sha = when (local) {
            LocalCover.None -> null
            LocalCover.Other -> base?.sha
            is LocalCover.Jpeg -> local.sha
        }
        val dir = c.cfg.playlists.dir
        return Decision(MirrorCovers.decideCover(rec, base, sha, dir.phoneSends, dir.phoneApplies, cv.hold), rec, local)
    }

    private fun baseOf(r: CoverRec) = CoverBase(r.at, r.cover?.cid, r.cover?.sha)

    /**
     * The space's covers written here where they are newer (or this is the first sync and the space has one), and agreed on where
     * they are already here; first, deleted playlists' covers past their grace are dropped (§12.6). Each base moves only once the
     * library holds the cover. A cover that can't be had (gone, offline, a file that won't write) stays as it was and the run goes on.
     */
    private suspend fun reconcileCovers(c: Ctx) {
        val cv = c.r.covers
        val view = c.r.view.playlists
        val expired = MirrorCovers.expireCovers(cv.recs, { id -> view[id]?.takeIf { it.items == null }?.at }, wall(c))
        cv.recs = expired.recs
        addDead(cv, expired.dead)
        for ((mid, localId) in coverPlaylists(c)) {
            coverWork("reconcile") {
                val d = coverDecision(c, mid, localId) ?: return@coverWork
                val rec = d.rec
                if (rec != null && (d.what == CoverDecision.AGREE || (d.what == CoverDecision.TAKE && takeCover(c, localId, rec, d.local)))) {
                    cv.base = cv.base + (mid to baseOf(rec))
                    dropPending(cv, mid, rec.cover?.cid) // in step with the space: nothing of this phone's waits to go
                }
                // An upload whose picture isn't here any more (changed, removed, or replaced by the space's) never goes.
                val pending = cv.pending[mid]
                if (pending != null) {
                    val local = lib.cover(localId)
                    if (local !is LocalCover.Jpeg || local.sha != pending.sha) dropPending(cv, mid, null)
                }
            }
        }
    }

    /**
     * Writes the record's cover here: fetched, opened with its key, checked against its hash and size, and set; or removed. False
     * when it can't be had: gone from the service, or not the picture its record names (not asked for again this session), or any
     * other failure (asked again next run). The base stays; the rest of the run goes on.
     */
    private suspend fun takeCover(c: Ctx, localId: Long, rec: CoverRec, expect: LocalCover): Boolean {
        val ref = rec.cover
        if (ref == null) {
            return lib.setCover(localId, null, expect)
        }
        if (ref.cid in missing) return false
        val jpeg: ByteArray
        try {
            val got = when (val res = api.getCover(c.auth, c.sp.spaceId, ref.cid)) {
                is SyncResult.Ok -> res.value
                is SyncResult.Error -> {
                    if (res.revoked) throw ApiError(res)
                    if (res.code == SyncErrorCode.NOT_FOUND) missing += ref.cid
                    return false
                }
                is SyncResult.Unreachable -> return false
            }
            // A 2xx with no picture in it: as one gone, not fetched again each run.
            val env = got.env
            if (env == null) {
                missing += ref.cid
                return false
            }
            jpeg = SyncCrypto.openCover(Base64Url.decode(ref.k), c.sp.spaceId, ref.cid, env)
            if (jpeg.size > MirrorCovers.MAX_COVER_BYTES || Base64Url.encode(SyncCrypto.sha256(jpeg)) != ref.sha || MirrorCovers.jpegSize(jpeg) == null) {
                throw SyncCryptoException("not that cover")
            }
        } catch (e: SyncCryptoException) {
            missing += ref.cid // not the picture its record names: not asked for again until the app restarts
            return false
        } catch (e: IllegalArgumentException) {
            missing += ref.cid
            return false
        }
        return lib.setCover(localId, jpeg, expect) // false: the picture here changed since the decision; the next run decides again
    }

    /** How an upload ended: [Sent] (with the cover to name), [Wait] (refused: waits an hour and for room), [Skip] (next run). */
    private sealed interface Upload {
        class Sent(val ref: CoverRef) : Upload
        data object Wait : Upload
        data object Skip : Upload
    }

    /**
     * Uploads the cover here for mirrored playlist [mid] (§12.5), first under a new id and key kept in `pending` (saved before the
     * upload, so a run cut short after it still knows it). The same picture again takes the pending one: its upload landed when the
     * service answers `409 exists` (only this phone had its id). Refused (a full space, a size refused, a route this service doesn't
     * have, any other `4xx`): [Upload.Wait]; the pending upload stays unless the space is full (then nothing was stored under it).
     * Any other failure (a `5xx`, the network): [Upload.Skip]. Either way the run goes on without it; only a sign-out stops it.
     */
    private suspend fun uploadCover(c: Ctx, mid: String, localId: Long, local: LocalCover.Jpeg): Upload {
        val cv = c.r.covers
        val jpeg = lib.coverBytes(localId) ?: return Upload.Skip
        if (Base64Url.encode(SyncCrypto.sha256(jpeg)) != local.sha) return Upload.Skip // changed since it was read: next run
        var ref = cv.pending[mid]
        if (ref != null && ref.sha != local.sha) {
            addDead(cv, listOf(ref.cid)) // a picture that never went: nobody names it
            cv.pending = cv.pending - mid
            ref = null
        }
        if (ref == null) {
            ref = CoverRef(SyncCrypto.mintCoverId(), Base64Url.encode(SyncCrypto.randomBytes(SyncCrypto.KEY_BYTES)), local.sha, local.w, local.h)
            cv.pending = cv.pending + (mid to ref)
            save(c)
        }
        val env = SyncCrypto.sealCover(Base64Url.decode(ref.k), c.sp.spaceId, ref.cid, jpeg)
        return when (val res = api.putCover(c.auth, c.sp.spaceId, ref.cid, env)) {
            is SyncResult.Ok -> Upload.Sent(ref)
            is SyncResult.Unreachable -> Upload.Skip
            is SyncResult.Error -> when {
                res.code == SyncErrorCode.EXISTS -> Upload.Sent(ref)
                res.revoked -> throw ApiError(res)
                res.code == SyncErrorCode.COVERS_FULL || res.code == SyncErrorCode.TOO_LARGE -> {
                    cv.pending = cv.pending - mid // checked after its id: nothing is stored under it
                    Upload.Wait
                }
                // Kept pending: an earlier try of it may have landed (its answer lost); a later one says so with `409 exists`.
                res.status in 400..499 -> Upload.Wait
                else -> Upload.Skip
            }
        }
    }

    /** The space's totals, asked at most once a run ([coverRoom]). */
    private class CoverRoom {
        var asked = false
        var known = false
        var count = 0
        var bytes = 0L
    }

    /** Whether the space has room for a cover of [jpegBytes] (§12.7), from its totals (`GET …/covers`, a read). False when it can't tell. */
    private suspend fun coverRoom(c: Ctx, room: CoverRoom, jpegBytes: Int): Boolean {
        if (!room.asked) {
            room.asked = true
            when (val res = api.coverList(c.auth, c.sp.spaceId)) {
                is SyncResult.Ok -> {
                    // A 200 without totals says nothing of room: unknown, and nothing is uploaded on unknown.
                    val count = res.value.count
                    val bytes = res.value.bytes
                    if (count != null && bytes != null) {
                        room.known = true
                        room.count = count
                        room.bytes = bytes
                    }
                }
                is SyncResult.Error -> if (res.revoked) throw ApiError(res)
                is SyncResult.Unreachable -> Unit
            }
        }
        // The envelope as stored: `{"e":0,"n":…,"c":…}` with the 16-byte tag, in base64url.
        val size = ((jpegBytes + 16L) * 4 + 2) / 3 + 40
        return room.known && room.count < MirrorCovers.MAX_SPACE_COVERS && room.bytes + size <= MirrorCovers.MAX_SPACE_COVER_BYTES
    }

    /**
     * What one held mirrored playlist's cover sends this run: the `plCover` op (the cover uploaded first, or a removal), or null.
     * A refused picture waits an hour and for room; a failed upload waits for the next run.
     */
    private suspend fun coverSend(c: Ctx, mid: String, localId: Long, at: Hlc, room: CoverRoom, shas: MutableSet<String>): MirrorOp.PlCover? {
        val cv = c.r.covers
        val d = coverDecision(c, mid, localId) ?: return null
        val local = d.local
        if (local is LocalCover.Jpeg) shas += local.sha
        if (d.what != CoverDecision.SEND) return null
        var ref: CoverRef? = null
        if (local is LocalCover.Jpeg) {
            val refusedAt = cv.full[local.sha]
            if (refusedAt != null) {
                val now = wall(c)
                if (now - refusedAt < MirrorCovers.FULL_RETRY_MS) return null
                if (!coverRoom(c, room, local.size)) {
                    cv.full = cv.full + (local.sha to now)
                    return null
                }
            }
            when (val up = uploadCover(c, mid, localId, local)) {
                Upload.Wait -> {
                    cv.full = cv.full + (local.sha to wall(c))
                    return null
                }
                Upload.Skip -> return null // it stays here only for now
                is Upload.Sent -> ref = up.ref
            }
            cv.full = cv.full - local.sha
        } else if (local != LocalCover.None) {
            return null
        }
        return MirrorOp.PlCover(mid, at, ref)
    }

    private class EchoDue(val ops: List<MirrorOp.PlCover>, val upto: Long)

    /**
     * The echo due after the space's snapshot (§12.4), when it is newer than any this phone wrote or read with `covers`: the
     * records this phone holds that it lacks. The snapshot is read once to tell (its `covers` merged in like any); one known to
     * have none isn't read again; with nothing to echo it isn't read at all. Empty, and `snap` moved, when nothing is due.
     */
    private suspend fun echoDue(c: Ctx): EchoDue {
        val cv = c.r.covers
        val since = c.cfg.playlists.since
        val none = EchoDue(emptyList(), 0)
        val meta = c.info.snapshot?.takeIf { it.parts > 0 }
        if (meta == null || meta.uptoSeq <= cv.snap) return none
        var inSnapshot: List<CoverIn>? = null
        if (MirrorCovers.echoOps(cv.recs, since, meta.uptoSeq, null).isNotEmpty() && cv.bare != meta.uptoSeq) {
            val st: MirrorState? = try {
                fetchSnapshot(c, meta)
            } catch (e: CancellationException) {
                throw e
            } catch (e: MirrorWireException) {
                null // it won't read here
            } catch (e: SyncCryptoException) {
                null // it won't open here
            } catch (e: Exception) {
                // Offline, a 5xx, replaced while reading: no echo this run, the next one looks again. The push goes on.
                if (stopsTheRun(e)) throw e
                return none
            }
            if (st == null) {
                cv.snap = meta.uptoSeq // it can't be read here: nothing to tell from it
                return none
            }
            val list = st.covers
            if (list != null) takeInCovers(c, st.uptoSeq, list) else cv.bare = st.uptoSeq
            inSnapshot = list
        }
        val ops = MirrorCovers.echoOps(cv.recs, since, meta.uptoSeq, inSnapshot)
        if (ops.isEmpty()) cv.snap = meta.uptoSeq
        return EchoDue(ops, meta.uptoSeq)
    }

    /**
     * Deletes the dead covers from the service (§12.6), never one a record or a pending upload still names. One that is already
     * gone is done; a failure keeps the rest for the next run (the run itself goes on).
     */
    private suspend fun deleteDeadCovers(c: Ctx) = coverWork("delete") {
        val cv = c.r.covers
        if (cv.dead.isEmpty()) return@coverWork
        val named = HashSet<String>()
        cv.recs.values.forEach { x -> x.cover?.let { named += it.cid } }
        cv.pending.values.forEach { named += it.cid }
        val left = ArrayDeque(cv.dead.filter { it !in named })
        while (left.isNotEmpty()) {
            when (val res = api.deleteCover(c.auth, c.sp.spaceId, left.first())) {
                is SyncResult.Ok -> Unit
                is SyncResult.Error -> {
                    if (res.revoked) throw ApiError(res)
                    if (res.code != SyncErrorCode.NOT_FOUND) break
                }
                is SyncResult.Unreachable -> break
            }
            left.removeFirst()
        }
        cv.dead = left.toList()
        save(c)
    }

    // -------------------------------------------------------------------------------------------- push

    private suspend fun push(c: Ctx) {
        val r = c.r
        val cfg = c.cfg
        c.pushDigest = digester?.let { d ->
            guard(null) { d(_status.value.copy(config = cfg, mirrored = r.map.mapValues { e -> e.value.localId })) }
        }
        val at = Hlc.tick(r.last, wall(c), c.me)
        val ops = mutableListOf<MirrorOp>()
        // The like ops as they enter the base, each with its note, in the order the batches carry them.
        var landing = emptyList<LikeRec<WireSong>>()
        var withdrawnNow: SongIndex<Boolean>? = null
        // The switch could not be read: no like goes this run, either way (the next run reads it again).
        val likesUnknown = c.info.account != null && c.includeExternal == null
        if (joinedNow(c, Kind.LIKES) && cfg.likes.dir.phoneSends && !likesUnknown) {
            val all = lib.likes()
            val owns = owns()
            val places = places(c)
            noteLists(c, all, owns, places)
            // Kept in the space by the listener while nothing here holds them: only while that is still so, and the space likes them.
            if (r.keptLikes.isNotEmpty()) {
                val here = SongIndex.of(all.map { it.s to true })
                val base = baseIndex(c)
                r.keptLikes = r.keptLikes.filter { !here.has(it) && base.find(it)?.on == true }
            }
            val liked = carriedLikes(c, all)
            pruneWithdrawn(c)
            // Imported likes left out because the switch is off: the unlikes among the ops take them out of the account.
            val withdrawn = if (!ownLikesOnly(c)) null else {
                val carried = SongIndex.of(liked.map { it.s to true })
                SongIndex.of(all.filter { it.external && !carried.has(it.s) }.map { it.s to true })
            }
            if (withdrawn == null) {
                // The switch is on: nothing is kept apart any more, and a withdrawn like no longer liked here is forgotten.
                if (r.externalKept.isNotEmpty()) r.externalKept = emptyList()
                if (r.externalWithdrawn.isNotEmpty()) {
                    val still = SongIndex.of(all.map { it.s to true })
                    r.externalWithdrawn = r.externalWithdrawn.filter { still.has(it) }
                }
            }
            // With origins (sync-v1 §7.1 rule 6): a song whose origins here aren't its base record's goes again, still liked. The
            // first run after origins came sends this phone's earlier service-only likes once more with them (the relabel): likes,
            // never counted by the hold below, cut into batches by [send] as any push is, and in the base once each batch lands.
            val base = likeRecs(r)
            var likeOps = LikesMerge.diff(base, liked, at, owns, places, resendFn(c))
            // One run that would remove a big part of the likes is held for the listener to confirm (N7). A part of those this phone
            // could take back at all: beside the many likes of another phone's list its own whole list would look like a small one.
            val offs = likeOps.count { !it.on }
            val offsExternal = if (withdrawn == null) 0 else likeOps.count { !it.on && withdrawn.has(it.s) }
            if (!r.allowRemovals && (offs >= MASS_REMOVALS || (offs >= MASS_REMOVALS_MIN && offs * 4 > LikesMerge.decided(base, owns)))) {
                likeOps = likeOps.filter { it.on }
                r.heldRemovals = offs
                r.heldExternal = offsExternal
                Log.w(TAG, "holding $offs unlikes for the listener to confirm")
            } else {
                r.heldRemovals = 0
                r.heldExternal = 0
                withdrawnNow = withdrawn
            }
            landing = likeOps
            ops += likeOps.map { MirrorOp.Like(it.s, it.on, it.at, it.likedOn) }
        }
        var ownHere: Set<String>? = null
        if (joinedNow(c, Kind.PLAYS) && cfg.plays.dir.phoneSends) {
            val own = lib.ownPlays(r.basePlays.floor)
            val local = PlaysState(own, r.clearMark)
            for (o in PlaysMerge.diff(r.basePlays.ids, r.basePlays.clearedBefore, local, at)) {
                ops += when (o) {
                    is PlayOp.Play -> MirrorOp.Play(o.s, o.playedAt)
                    is PlayOp.ClearPlays -> MirrorOp.ClearPlays(o.before, o.at, o.all)
                }
            }
            ownHere = own.mapTo(HashSet()) { PlaysMerge.playId(it.s, it.playedAt) }
        }
        val plBases = HashMap<String, BasePl>()
        val gone = HashSet<String>()
        if (joinedNow(c, Kind.PLAYLISTS) && cfg.playlists.dir != Dir.OFF) {
            for ((mid, m) in r.map) {
                if (mid !in cfg.ids || mid in r.letGo) continue
                val base = r.basePlaylists[mid]
                val v = lib.playlist(m.localId)
                if (v == null) {
                    if (mid !in r.everywhere) {
                        // Gone here without the listener choosing "Everywhere" (an unfollow, a mix deleted from Home, a delete
                        // that asked nothing): Only here. It stays on the other devices (review B5, S5).
                        gone += mid
                    } else if (base != null && base.items != null && (cfg.playlists.dir.phoneSends || base.ro)) {
                        val chosenAt = r.everywhere.getValue(mid)
                        ops += MirrorOp.Pl(mid, chosenAt, base.hash, base.name, null, null, base.ro)
                        plBases[mid] = BasePl(base.name, null, null, base.ro, chosenAt, SyncHashes.playlistHash(base.name, null, null))
                    }
                    continue
                }
                if (!cfg.playlists.dir.phoneSends && !v.ro) continue // only the read-only ones go phone → web whatever the direction
                val follow = v.follow ?: m.follow?.follow()
                val carried = withGhosts(r.ghosts[mid], v.items)
                // Longer than the mirror carries, once sent: a song an insert pushes past the cap would go out as removed. Not
                // sent while it is that long; other devices' edits still come in. Rows here past the cap count, and so do the
                // songs this phone can't hold that it carries in their places (review M-c): readers skip a version over the
                // cap, so one sent would never arrive while the base moved on. One never sent goes once, its first [plCap]
                // (review M4). A read-only one is this phone's alone to write (the service's list): no other device's edit can
                // lose a song to the cap, so it goes each time it changes, its first [plCap] (review M-b).
                if ((v.overCap || carried.size > plCap) && !v.ro && base?.items != null) continue
                val items = if (carried.size > plCap) carried.take(plCap) else carried
                val pv = PlVersion(v.name, items, at, follow, v.ro)
                if (base != null && base.items != null && PlaylistMerge.sameVersion(pv, base.version()) && base.ro == v.ro) continue
                ops += MirrorOp.Pl(mid, at, base?.hash, v.name, items, follow, v.ro)
                plBases[mid] = BasePl(v.name, items, FollowRec.of(follow), v.ro, at, SyncHashes.playlistHash(v.name, items, follow))
            }
        }
        // Covers (sync-v1 §12.5): one changed here goes, uploaded first (a batch that fails leaves an upload the next run sends). A
        // refused picture waits until the space's totals show room; a failed upload waits for the next run. Nothing here stops the run.
        val coverBases = HashMap<String, CoverBase>()
        val cv = r.covers
        if (cfg.playlists.dir.phoneSends) {
            val room = CoverRoom()
            val shas = HashSet<String>()
            for ((mid, localId) in coverPlaylists(c)) {
                coverWork("send") {
                    coverSend(c, mid, localId, at, room, shas)?.let { op ->
                        ops += op
                        coverBases[mid] = CoverBase(at, op.cover?.cid, op.cover?.sha)
                    }
                }
            }
            cv.full = cv.full.filterKeys { it in shas }
        }
        // The echo (§12.4): the records a newer snapshot lacks. An exception to §5.2's directions: it says again what the space
        // holds, not a change made here, so it goes whatever playlists' direction, while they are on and joined here.
        var echoed = 0L
        if (cfg.playlists.dir != Dir.OFF && joinedNow(c, Kind.PLAYLISTS)) {
            coverWork("echo") {
                val due = echoDue(c)
                val echo = due.ops.filter { it.id !in coverBases }
                if (echo.isNotEmpty()) {
                    ops += echo
                    echoed = due.upto
                } else if (due.upto != 0L) {
                    cv.snap = maxOf(cv.snap, due.upto)
                }
            }
        }
        val marks = r.marks.filter { cfg.of(it.kind).dir != Dir.OFF && cfg.of(it.kind).since == it.since }
        ops += marks.map { MirrorOp.Joined(it.kind, it.since) }
        if (gone.isNotEmpty()) letGo(r, gone)
        if (ops.isNotEmpty()) {
            for (o in ops) o.stamp?.let { if (r.last == null || it > r.last!!) r.last = it }
            // The base moves batch by batch as each lands (review S1): a run cut short never re-sends what is in.
            send(c, ops) { batch ->
                val likes = batch.filterIsInstance<MirrorOp.Like>()
                if (likes.isNotEmpty()) {
                    r.baseLikes = baseLikes(LikesMerge.apply(likeRecs(r), landing.take(likes.size)))
                    landing = landing.drop(likes.size)
                    // An imported like sent as an unlike is remembered, so switching back on sends it as a like again.
                    withdrawnNow?.let { w ->
                        val gone = likes.filter { !it.on && w.has(it.s) }.map { it.s }
                        r.externalWithdrawn = unionSongs(r.externalWithdrawn, gone)
                    }
                    if (r.externalWithdrawn.isNotEmpty()) {
                        val sentOn = SongIndex.of(likes.filter { it.on }.map { it.s to true })
                        r.externalWithdrawn = r.externalWithdrawn.filter { !sentOn.has(it) }
                    }
                }
                val played = batch.filterIsInstance<MirrorOp.Play>().map { PlaysMerge.playId(it.s, it.playedAt) }
                val cleared = batch.any { it is MirrorOp.ClearPlays }
                if (played.isNotEmpty() || cleared) {
                    r.basePlays = r.basePlays.copy(
                        ids = r.basePlays.ids + played,
                        clearedBefore = if (cleared) maxOf(r.basePlays.clearedBefore, r.clearMark) else r.basePlays.clearedBefore,
                    )
                }
                for (o in batch.filterIsInstance<MirrorOp.Pl>()) {
                    plBases[o.id]?.let { moveBase(r, o.id, it) }
                    r.map[o.id]?.takeIf { !it.sent }?.let { r.map = r.map + (o.id to it.copy(sent = true)) }
                    if (o.items == null) {
                        // Deleted everywhere and sent: nothing here maps to it any more, and its id stays chosen, so every
                        // device that reads the delete applies it (letting it go now would make them skip the delete).
                        r.everywhere = r.everywhere - o.id
                        r.map = r.map - o.id
                        r.ghosts = r.ghosts - o.id
                    }
                }
                val sentMarks = batch.filterIsInstance<MirrorOp.Joined>().map { PendingMark(it.kind, it.since) }
                if (sentMarks.isNotEmpty()) r.marks = r.marks.filter { it !in sentMarks }
                for (o in batch.filterIsInstance<MirrorOp.PlCover>()) {
                    val cb = coverBases[o.id] ?: continue
                    cv.base = cv.base + (o.id to cb)
                    dropPending(cv, o.id, cb.cid) // a removal, or another cover, said over an earlier upload: that one is dead
                }
            }
            if (echoed != 0L) cv.snap = maxOf(cv.snap, echoed)
            r.lastPushAt = clock()
            Log.i(TAG, "pushed ${ops.size} op(s)")
        } else {
            r.marks = emptyList()
        }
        // A confirmed "Use this phone's" covers this push only, whether it held unlikes or not (final check F-N4). A push that
        // fails for good keeps it until one completes, so it could carry one later mass removal (last look L-N4, accepted).
        r.allowRemovals = false
        // The plays base keeps only own plays still here, then its floor moves up (the oldest fall off it).
        ownHere?.let { here -> r.basePlays = movedFloor(c, r.basePlays.copy(ids = r.basePlays.ids.filterTo(HashSet()) { it in here })) }
        if (gone.isNotEmpty()) settleLetGo(c)
    }

    /** Every own play is in the base now: the floor moves up to two days ago, and the ids before it go (sync-v1 §7.2). */
    private fun movedFloor(c: Ctx, b: BasePlays): BasePlays {
        val floor = maxOf(b.floor, wall(c) - FLOOR_LAG_MS)
        // Keyed `textKey|playedAt`: an id's time is after its last `|`.
        return b.copy(floor = floor, ids = b.ids.filterTo(HashSet()) { (it.substringAfterLast('|').toLongOrNull() ?: Long.MAX_VALUE) >= floor })
    }

    /**
     * Seals and posts [ops], in as many batches as one part each needs ([partBytes]: 768,000 bytes of gzip). After each batch
     * lands, [landed] moves the base by that batch and the state is saved (review S1).
     */
    private suspend fun send(c: Ctx, ops: List<MirrorOp>, landed: (List<MirrorOp>) -> Unit) {
        val key = dataKey(c, c.sp.epoch) ?: throw Settle()
        val batches = mutableListOf<Pair<List<MirrorOp>, SyncEnvelope>>()
        fun cut(part: List<MirrorOp>) {
            val env = SyncCrypto.seal(key, c.sp.spaceId, c.sp.epoch, SyncCrypto.Place.LOG, MirrorWire.opsJson(c.me, part))
            if (env.c.length.toLong() * 3 / 4 - 16 <= partBytes || part.size < 2) {
                batches += part to env
                return
            }
            cut(part.subList(0, part.size / 2))
            cut(part.subList(part.size / 2, part.size))
        }
        cut(ops)
        for ((part, env) in batches) {
            sameLibrary()
            var res = api.postLog(c.auth, c.sp.spaceId, env)
            if (res is SyncResult.Error && res.code == SyncErrorCode.COMPACT) {
                compact(c, wholeLog = true)
                res = api.postLog(c.auth, c.sp.spaceId, env)
            }
            val posted = res.get()
            // The batch is next in the log: the view takes it now (else the next pull reads it back, as anyone's).
            if (posted.seq == c.r.seen + 1) applyEntry(c, LogEntry(posted.seq, c.me, posted.serverAt.takeIf { it > 0 } ?: wall(c), env))
            landed(part)
            save(c)
        }
    }

    // -------------------------------------------------------------------------------------------- compaction

    private suspend fun compactIfDue(c: Ctx) {
        val r = c.r
        if (r.gaps.isNotEmpty()) return // it can't read all of the log: a browser compacts
        val snapUpto = maxOf(r.snapUpto, c.info.snapshot?.uptoSeq ?: 0)
        if (c.info.compactDue || r.seen - snapUpto >= COMPACT_BATCHES || r.logBytes >= COMPACT_BYTES) compact(c, c.info.compactDue)
    }

    /**
     * Writes the view as the snapshot after everything this phone has read (`uptoSeq` = the head after a key change), in parts.
     * Never over log entries this phone couldn't read: that would erase them for everyone (sync-v1 §5.4).
     */
    private suspend fun compact(c: Ctx, wholeLog: Boolean) {
        for (i in 0 until 2) {
            if (wholeLog || i > 0) {
                c.info = api.space(c.auth, c.sp.spaceId).get()
                if (c.info.rotationDue || c.info.epoch > c.sp.epoch) throw Settle()
                pull(c)
                save(c) // what the pull applied stays applied, whatever the snapshot does (review S1)
            }
            val r = c.r
            val uptoSeq = r.seen
            if (uptoSeq == 0L) return
            if (r.gaps.isNotEmpty()) throw CantCompact()
            val key = dataKey(c, c.sp.epoch) ?: throw Settle()
            // Always the list, even empty: a snapshot without one says "written before covers" (sync-v1 §12.3).
            val st = MirrorView.stateOf(MirrorView.sinceFilter(r.view, c.cfg), uptoSeq)
                .copy(covers = MirrorCovers.coversOut(r.covers.recs, c.cfg.playlists.since))
            val envs = try {
                SyncCrypto.sealParts(key, c.sp.spaceId, c.sp.epoch, { p, n -> SyncCrypto.Place.snapshot(uptoSeq, p, n) }, MirrorWire.stateJson(st))
            } catch (e: SyncCryptoException) {
                throw ApiError(SyncResult.Error(413, SyncErrorCode.SPACE_FULL))
            }
            var stale = false
            var landed = false
            for ((p, env) in envs.withIndex()) {
                when (val res = api.putSnapshot(c.auth, c.sp.spaceId, uptoSeq, p, envs.size, env)) {
                    is SyncResult.Ok -> landed = res.value.complete
                    is SyncResult.Error -> if (res.code == SyncErrorCode.STALE && i == 0) {
                        stale = true
                        break
                    } else {
                        throw ApiError(res)
                    }
                    is SyncResult.Unreachable -> throw Offline()
                }
            }
            if (stale) continue
            // The last part answered `complete: false`: another device took the staging over (or a key change cleared it), so
            // this snapshot replaced nothing. Nothing moves and no key goes for it (review M1, sync-v1 §3.5): a later run
            // uploads again. (Asked for the whole log, the batch then meets `409 compact` again and the run stops there.)
            if (!landed) return
            r.snapUpto = uptoSeq
            r.covers.snap = maxOf(r.covers.snap, uptoSeq)
            r.snapEpoch = maxOf(r.snapEpoch, c.sp.epoch)
            r.logBytes = 0
            c.info = c.info.copy(compactDue = false, snapshot = SnapshotMeta(uptoSeq, envs.size, c.sp.epoch))
            Log.i(TAG, "compacted the log up to $uptoSeq in ${envs.size} part(s)")
            return
        }
    }

    companion object {
        private const val TAG = "WebLinkMirror"
        private const val TYPE_WEB = "web"
        const val RESULT_OK = "ok"

        /** After this many log batches since the snapshot, a device compacts (sync-v1 §5.4; the server refuses past 2,000). */
        const val COMPACT_BATCHES = 500
        const val COMPACT_BYTES = 4L * 1024 * 1024

        /** Plays a first merge sends at most (spec §7.2). */
        const val FIRST_PLAYS = 5_000

        /** A browser's live likes and unlikes one run sends on to Spotify, YouTube Music and Last.fm at most (owner's decision 3). */
        const val MAX_LIKES_ONWARD = 20

        /**
         * More like changes than this in one browser push is a bulk change, not hearts: none of it goes on. The web pushes 5 s
         * after a change, every op of a push under one stamp (also across the parts of a split push).
         */
        const val MAX_LIKES_PER_PUSH = 5

        /** Pages of the log one catch-up reads at most (a runaway guard, as the pull's). */
        private const val MAX_PAGES = 1_000

        /** How far behind now the plays base's floor stays (a play is recorded when it ends, with when it started). */
        const val FLOOR_LAG_MS = 2L * 86_400_000

        const val UNFINISHED = "Mirroring didn't finish. It tries again shortly."
        const val SLOW = "Mirroring waits a little: too many changes at once."
        const val FULL = "Your linked devices hold too much to mirror more."
        const val TOO_BIG = "There's too much here for this phone to mirror. Choose fewer playlists, or turn Playlists off."
        const val CANT_COMPACT = "Mirroring waits for your browser to catch up."

        /**
         * This many unlikes or more in one run are held for the listener (N7); so are [MASS_REMOVALS_MIN] or more when over a quarter of
         * the likes this phone could take back.
         */
        const val MASS_REMOVALS = 200
        const val MASS_REMOVALS_MIN = 50

        /** How many earlier bases per playlist are kept for a concurrent op to name as its `parent` (audit A5). */
        const val PAST_BASES = 4

        /** An Everywhere intent whose playlist is still here after this long is stale (a crash before the delete: R-N6). */
        const val STALE_INTENT_MS = 2L * 60 * 1000


        private const val ID_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

        /** `m_` + 16 of A–Z a–z 0–9 (sync-v1 §1), unbiased. */
        fun mintMirrorId(): String {
            val sb = StringBuilder("m_")
            while (sb.length < 18) {
                val b = SyncCrypto.randomBytes(1)[0].toInt() and 0xff
                if (b < 248) sb.append(ID_CHARS[b % 62])
            }
            return sb.toString()
        }
    }
}
