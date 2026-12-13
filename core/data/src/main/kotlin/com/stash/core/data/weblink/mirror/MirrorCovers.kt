@file:UseSerializers(HlcSerializer::class)

package com.stash.core.data.weblink.mirror

import com.stash.core.model.weblink.Hlc
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/*
 * Playlist covers on the mirror (stash-player `docs/sync-v1.md` §12; the web's `src/lib/sync/mirror-covers.ts`, which this file ports
 * rule for rule): the records this phone keeps of the space's covers, how they merge, what a snapshot and an echo carry, which
 * covers are dead, what one playlist's cover needs on a run, and the JPEG check. Pure: the run (network, keys, library) is in
 * [MirrorEngine]. Pinned by `cover-vectors.json`, the web's file byte for byte.
 */

/** A playlist's cover as the wire has it (§12.2): the sealed picture's id and key, the SHA-256 of its JPEG (all base64url), its size. */
@Serializable
data class CoverRef(val cid: String, val k: String, val sha: String, val w: Int, val h: Int)

/** One playlist's cover as the space holds it: the winning op's [at] and cover (null: removed), and the log position that set it. */
@Serializable
data class CoverRec(val at: Hlc, val cover: CoverRef? = null, val seq: Long = 0)

/** A record as an op or a snapshot carries it. */
data class CoverIn(val id: String, val at: Hlc, val cover: CoverRef?)

/** What this phone last agreed with the space on, for one playlist: the record's `at`, its cover id and picture hash (null: none). */
@Serializable
data class CoverBase(val at: Hlc, val cid: String? = null, val sha: String? = null)

/** What a playlist's cover needs on a run (§12.5). */
enum class CoverDecision { TAKE, SEND, AGREE, NONE }

/**
 * What this phone keeps of the space's playlist covers (§12). Never synced, never in a backup: it is part of [MirrorRecord] (the
 * file in `no_backup/`), and a record saved before covers simply starts these at their defaults, which makes the first run read
 * the log's covers from position 0 ([upto]).
 */
@Serializable
data class CoverState(
    /**
     * The log position the records go to. It trails `seen` only in a record saved before covers: a run then reads the log again
     * from here for `plCover` ops alone ([MirrorEngine]'s catch-up).
     */
    var upto: Long = 0,
    /** The newest snapshot whose covers this phone knows: one it wrote, read with a `covers` list, or found to lack none of its records. */
    var snap: Long = 0,
    /** The newest snapshot found to have no `covers` (written by a device that predates them): not read again to tell. */
    var bare: Long = 0,
    /** This run read a snapshot without `covers`: the space's records may be missing until an echo, so no cover goes (§12.5 "Hold"). */
    var hold: Boolean = false,
    var recs: Map<String, CoverRec> = emptyMap(),
    /** Per mirror id, the cover this phone last agreed on with the space (absent: never yet, the first sync of §12.5). */
    var base: Map<String, CoverBase> = emptyMap(),
    /** Per mirror id, a cover uploaded (or being uploaded) whose op isn't in yet. */
    var pending: Map<String, CoverRef> = emptyMap(),
    /** Covers no record will ever name again: deleted from the service at the end of a run (§12.6). */
    var dead: List<String> = emptyList(),
    /** Pictures (by hash) the service refused, and when (server-corrected): not uploaded again until the totals show room (§12.5). */
    var full: Map<String, Long> = emptyMap(),
)

/** The JPEG's size in pixels, as the first frame header says. */
data class JpegSize(val w: Int, val h: Int)

object MirrorCovers {
    /** Most bytes a cover's JPEG may hold (§12.1). */
    const val MAX_COVER_BYTES = 300_000

    /** How long a deleted playlist's cover is kept (§12.6): an edit made before the delete was read can still bring it back. */
    const val DELETE_GRACE_MS = 30L * 24 * 60 * 60 * 1000

    /** A space holds at most this many covers, and this many bytes of them (§12.7). */
    const val MAX_SPACE_COVERS = 300
    const val MAX_SPACE_COVER_BYTES = 24L * 1024 * 1024

    /** How long a refused picture waits before the space's totals are looked at again (§12.5). */
    const val FULL_RETRY_MS = 60L * 60 * 1000

    /** Dead covers kept to delete at most: the oldest go first (a cover left behind only uses room). */
    const val DEAD_KEPT = 2_000

    private fun cidOf(c: CoverRef?): String = c?.cid ?: ""

    /**
     * The order of two records of one playlist (§12.4): by `at`, then, on an equal `at`, the greater cover id in plain code-unit
     * order, a removal lowest. Equal: the same record.
     */
    fun compareCover(aAt: Hlc, a: CoverRef?, bAt: Hlc, b: CoverRef?): Int {
        val c = aAt.compareTo(bAt)
        if (c != 0) return c
        return cidOf(a).compareTo(cidOf(b)).coerceIn(-1, 1)
    }

    /** The covers still named by a record are not dead; the rest, sorted. */
    private fun alive(out: Map<String, CoverRec>, dead: MutableSet<String>): List<String> {
        for (r in out.values) r.cover?.let { dead.remove(it.cid) }
        return dead.sorted()
    }

    class Merged(val recs: Map<String, CoverRec>, val dead: List<String>)

    /**
     * [incoming] (a batch's `plCover` ops, or a snapshot's `covers`, at log position [seq]) merged into [recs]: the greater record
     * wins. Returns the new records and the covers now dead: one a winning record replaced, one a losing op named (never one a
     * record still names).
     */
    fun applyCovers(recs: Map<String, CoverRec>, seq: Long, incoming: List<CoverIn>): Merged {
        val out = HashMap(recs)
        val dead = HashSet<String>()
        for (x in incoming) {
            val cur = out[x.id]
            val c = if (cur == null) 1 else compareCover(x.at, x.cover, cur.at, cur.cover)
            if (c > 0) {
                if (cur?.cover != null && cur.cover.cid != x.cover?.cid) dead += cur.cover.cid
                out[x.id] = CoverRec(x.at, x.cover, seq)
            } else if (c < 0 && x.cover != null && x.cover.cid != cur!!.cover?.cid) {
                dead += x.cover.cid
            }
        }
        return Merged(out, alive(out, dead))
    }

    /**
     * Deleted playlists' covers (§12.6): a record whose playlist the view holds deleted everywhere ([deletedAt]: the delete's
     * `at`, else null) keeps its cover for [DELETE_GRACE_MS] after the delete's wall time; at [now] (server-corrected) past that,
     * it keeps its `at` and `seq`, loses its cover, and the cover is dead.
     */
    fun expireCovers(recs: Map<String, CoverRec>, deletedAt: (String) -> Hlc?, now: Long): Merged {
        val out = HashMap(recs)
        val dead = HashSet<String>()
        for ((id, r) in recs) {
            val cover = r.cover ?: continue
            val d = deletedAt(id) ?: continue
            if (now - d.wall < DELETE_GRACE_MS) continue
            dead += cover.cid
            out[id] = CoverRec(r.at, null, r.seq)
        }
        return Merged(out, alive(out, dead))
    }

    class ReadBack(val base: CoverBase?, val pending: CoverRef?)

    /**
     * An op or snapshot record read back that this phone stamped itself (its `at`'s device is [me]; §12.5 "Read back"): it was sent
     * from what the library held, so the base moves to it when it is newer, and a pending upload it names went.
     */
    fun readBack(base: CoverBase?, pending: CoverRef?, me: String, x: CoverIn): ReadBack {
        if (x.at.device != me) return ReadBack(base, pending)
        val moved = if (base == null || x.at > base.at) CoverBase(x.at, x.cover?.cid, x.cover?.sha) else base
        val still = if (pending != null && x.cover != null && pending.cid == x.cover.cid) null else pending
        return ReadBack(moved, still)
    }

    /** The `covers` a snapshot written from [recs] carries (§12.3): every record set after [since], removals and deleted playlists' too. */
    fun coversOut(recs: Map<String, CoverRec>, since: Long): List<CoverIn> =
        recs.keys.sorted().filter { recs.getValue(it).seq > since }.map { CoverIn(it, recs.getValue(it).at, recs.getValue(it).cover) }

    /**
     * The echo after a snapshot up to [uptoSeq] this phone didn't write or read whole (§12.4): each record it should hold (set at
     * or before it, after [since]) that the snapshot lacks: every one when it has no `covers` ([inSnapshot] null), else those it
     * holds no record of or an older one. Unchanged, sorted by id.
     */
    fun echoOps(recs: Map<String, CoverRec>, since: Long, uptoSeq: Long, inSnapshot: List<CoverIn>?): List<MirrorOp.PlCover> {
        val there = (inSnapshot ?: emptyList()).associateBy { it.id }
        return coversOut(recs, since)
            .filter { recs.getValue(it.id).seq <= uptoSeq }
            .filter { x ->
                if (inSnapshot == null) return@filter true
                val s = there[x.id]
                s == null || compareCover(s.at, s.cover, x.at, x.cover) < 0
            }
            .map { MirrorOp.PlCover(it.id, it.at, it.cover) }
    }

    /**
     * What one mirrored playlist's cover needs on a run (§12.5). [rec]: the space's record (after `since`, of a playlist not
     * deleted everywhere), or null. [base]: null before the first agreement. [local]: the hash of the cover here, or null (none, or
     * one the mirror doesn't carry when there is no base). [hold]: this run read a snapshot without `covers`: nothing is sent.
     */
    fun decideCover(rec: CoverRec?, base: CoverBase?, local: String?, sends: Boolean, applies: Boolean, hold: Boolean = false): CoverDecision {
        val recCid = rec?.cover?.cid
        // The space's record, unless it is older than what this device already agreed on (its own op not read back yet).
        val fresh = rec != null && (base == null || !(base.at > rec.at))
        if (fresh && rec!!.cover?.sha == local) {
            return if (base != null && base.cid == recCid && base.at == rec.at) CoverDecision.NONE else CoverDecision.AGREE
        }
        val what = when {
            // The first sync: the space's cover wins; with a removal or nothing there, the one here goes.
            base == null -> if (applies && recCid != null) CoverDecision.TAKE else if (sends && local != null) CoverDecision.SEND else CoverDecision.NONE
            // Changed here and not sent yet: it goes, and wins (stamped when it goes).
            sends && local != base.sha -> CoverDecision.SEND
            applies && fresh && recCid != base.cid -> CoverDecision.TAKE
            else -> CoverDecision.NONE
        }
        return if (what == CoverDecision.SEND && hold) CoverDecision.NONE else what
    }

    /**
     * The JPEG check of §12.1, step for step: the size in the first frame header (SOF0-3, 5-7, 9-11, 13-15) met walking the marker
     * segments from the start, or null when the walk meets anything else first (not FF where a marker belongs, the scan, the end,
     * a length running past the bytes, a size of 0) or runs out. Nothing is decoded and nothing after that header is looked at.
     */
    fun jpegSize(b: ByteArray): JpegSize? {
        fun u(i: Int) = b[i].toInt() and 0xff
        if (b.size < 4 || u(0) != 0xff || u(1) != 0xd8) return null
        var i = 2
        while (i + 1 < b.size) {
            if (u(i) != 0xff) return null
            while (i < b.size && u(i) == 0xff) i++ // fill bytes
            if (i >= b.size) return null
            val m = u(i++)
            if (m == 0x01 || m in 0xd0..0xd8) continue // markers without a length
            if (m == 0xd9 || m == 0xda) return null // the end, or the scan, before any frame header
            if (i + 1 >= b.size) return null
            val len = (u(i) shl 8) or u(i + 1)
            if (len < 2 || i + len > b.size) return null
            if (m in 0xc0..0xcf && m != 0xc4 && m != 0xc8 && m != 0xcc) {
                if (len < 7) return null
                val h = (u(i + 3) shl 8) or u(i + 4)
                val w = (u(i + 5) shl 8) or u(i + 6)
                return if (w >= 1 && h >= 1) JpegSize(w, h) else null
            }
            i += len
        }
        return null
    }
}
