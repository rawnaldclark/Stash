package com.stash.core.data.weblink.merge

import com.stash.core.model.weblink.Hlc
import com.stash.core.model.weblink.SongIdentity
import com.stash.core.model.weblink.SongIndex
import com.stash.core.model.weblink.SongKey
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/*
 * Mirror merge rules of sync-v1 for likes and plays (stash-player `docs/sync-v1.md` "Merge rules"; spec §7.1, §7.2). Pure, a port
 * of the web's `src/lib/sync/merge.ts`; both pass `merge-vectors.json` (a byte-for-byte copy in src/test/resources/sync/).
 */

/**
 * Where a like was made (sync-v1 §7.1 "Where a like was made"): a Stash like (the heart, on any device) or a like a phone syncs from
 * a service's Liked Songs list, in [ORDER]. A port of the web's `src/lib/sync/like-origins.ts`. `null` is unknown (a record written
 * before the rule), which counts as a Stash like wherever origins are compared or shown ([countsAs]); an empty list is known: liked,
 * but neither in Stash nor on a known service.
 */
object LikeOrigins {
    const val STASH = "stash"
    const val SPOTIFY = "spotify"
    const val YOUTUBE = "youtube"
    const val SOUNDCLOUD = "soundcloud"

    /** The names, in the order they are written. The same strings as the Send to computer file's `liked_on`. */
    val ORDER: List<String> = listOf(STASH, SPOTIFY, YOUTUBE, SOUNDCLOUD)

    private val STASH_ONLY = listOf(STASH)

    private val SERVICES: List<String> = ORDER - STASH

    /** Every set of services there is. [services] answers with one of these, so a note on each of 66,000 likes holds no list of its own. */
    private val SERVICE_SETS: List<List<String>> = List(1 shl SERVICES.size) { bits -> SERVICES.filterIndexed { i, _ -> (bits shr i) and 1 == 1 } }

    /** The origins among [xs] (anything else is passed over), each once, in [ORDER]. */
    fun originsIn(xs: Iterable<Any?>): List<String> {
        val s = xs.toHashSet()
        return ORDER.filter { it in s }
    }

    /** The services among [xs] (every origin but `stash`), each once, in [ORDER]. */
    fun services(xs: Iterable<String>?): List<String> {
        var bits = 0
        xs?.forEach { x -> SERVICES.indexOf(x).takeIf { it >= 0 }?.let { bits = bits or (1 shl it) } }
        return SERVICE_SETS[bits]
    }

    /** `likedOn` as the wire has it (§7.1 rule 2): an array keeps the exact names it knows, each once, in order; anything else is unknown. */
    fun read(v: JsonElement?): List<String>? =
        (v as? JsonArray)?.let { a -> originsIn(a.mapNotNull { e -> (e as? JsonPrimitive)?.takeIf { it.isString }?.content }) }

    /** The origins a like counts as: unknown is a Stash like. */
    fun countsAs(o: List<String>?): List<String> = o ?: STASH_ONLY

    /** A Stash like (the heart), which unknown origins count as. */
    fun hearted(o: List<String>?): Boolean = STASH in countsAs(o)
}

/** What a like record holds, wherever it is kept (a merge record, the view, the base, an op). */
interface LikeState {
    val on: Boolean
    val at: Hlc

    /** Where the like was made (§7.1), only ever on `on = true`; `null`: unknown. */
    val likedOn: List<String>?
}

/**
 * A like's state, and the `like` op's body: `on = false` is a tombstone. [likedOn]: see [LikeState]; never set on a tombstone.
 *
 * [listed]: a phone's own note beside a like of its base, never part of what goes to another device: the services whose Liked Songs
 * list there has held the song (§7.1 rule 7); `null`: not noted.
 */
data class LikeRec<S : SongIdentity>(
    val s: S,
    override val on: Boolean,
    override val at: Hlc,
    override val likedOn: List<String>? = null,
    val listed: List<String>? = null,
) : LikeState {
    companion object {
        /** A record of [s] that says what [o] says: `likedOn` only on a like that has one. */
        fun <S : SongIdentity> of(s: S, o: LikeState): LikeRec<S> = of(s, o.on, o.at, o.likedOn)

        /** `likedOn` and the note only on a like. */
        fun <S : SongIdentity> of(s: S, on: Boolean, at: Hlc, likedOn: List<String>?, listed: List<String>? = null): LikeRec<S> =
            LikeRec(s, on, at, likedOn?.takeIf { on }, listed?.takeIf { on })
    }
}

/**
 * A song liked on this device. [external]: liked only through a service's Liked Songs playlist (no Stash like). [likedOn]: where
 * (§7.1), `null` unknown.
 */
data class LikedSong<S : SongIdentity>(val s: S, val external: Boolean = false, val likedOn: List<String>? = null)

object LikesMerge {
    /** What a record read over the one held does ([over]). */
    enum class Over { REPLACE, FILL }

    /**
     * What a like record [read] over the one [held] does (§7.1 rule 4): a newer one replaces it (`on` and `likedOn` together); the
     * same record (the same `at`), both liked, fills a missing `likedOn` and never changes one held; anything else changes nothing.
     */
    fun over(held: LikeState, read: LikeState): Over? {
        val c = read.at.compareTo(held.at)
        if (c > 0) return Over.REPLACE
        return if (c == 0 && held.on && read.on && held.likedOn == null && read.likedOn != null) Over.FILL else null
    }

    /**
     * Applies remote like ops in order. An op changes the record it matches ([SongIndex]: own key first, then the words with a
     * compatible ISRC) only when its `at` is newer, `on` and `likedOn` together; the same record read again only fills a missing
     * `likedOn` ([over]). The record keeps its own song. An op that matches nothing is added, tombstones too (so an older like
     * arriving later can't bring the song back). Records keep their order; new ones follow in op order. An op that enters brings its
     * note ([LikeRec.listed]) with it.
     */
    fun <S : SongIdentity> apply(state: List<LikeRec<S>>, ops: List<LikeRec<S>>): List<LikeRec<S>> {
        val out = state.toMutableList()
        val index = SongIndex.of(out.mapIndexed { i, r -> r.s to i })
        fun taken(s: S, op: LikeRec<S>) = LikeRec.of(s, op.on, op.at, op.likedOn, op.listed)
        for (op in ops) {
            val i = index.find(op.s)
            if (i == null) {
                index.add(op.s, out.size)
                out += taken(op.s, op)
                continue
            }
            when (over(out[i], op)) {
                Over.REPLACE -> out[i] = taken(out[i].s, op)
                Over.FILL -> out[i] = out[i].copy(likedOn = op.likedOn)
                null -> Unit
            }
        }
        return out
    }

    /** [fill]'s result: the records, and the indexes of those that took a `likedOn`. */
    data class Filled<R>(val recs: List<R>, val filled: List<Int>)

    /**
     * The fill of §7.1 rule 4 alone (the catch-up, rule 10; a view rebuilt from a snapshot, rule 9): each of [reads] in order finds
     * its record (the index lookup) and fills a missing `likedOn` when it is the same record (the same `at`, both liked). Never a
     * newer or older record, never a song [state] lacks, never a `likedOn` held. [songOf] and [take] read a record's song and make
     * the record with a `likedOn`.
     */
    fun <R : LikeState> fill(
        state: List<R>,
        reads: List<LikeRec<out SongIdentity>>,
        songOf: (R) -> SongIdentity,
        take: (R, List<String>) -> R,
    ): Filled<R> {
        val out = state.toMutableList()
        val filled = mutableListOf<Int>()
        val index = SongIndex.of(out.mapIndexed { i, r -> songOf(r) to i })
        for (r in reads) {
            val o = r.likedOn
            if (!r.on || o == null) continue
            val i = index.find(r.s) ?: continue
            if (over(out[i], r) != Over.FILL) continue
            out[i] = take(out[i], o)
            filled += i
        }
        return Filled(out, filled)
    }

    /** [fill] over merge records. */
    fun <S : SongIdentity> fill(state: List<LikeRec<S>>, reads: List<LikeRec<out SongIdentity>>): Filled<LikeRec<S>> =
        fill(state, reads, { it.s }, { r, o -> r.copy(likedOn = o) })

    /**
     * Whether this device decides origin [o] of its base record [b] ([diff]'s [owns]; `null`: all of them): `stash`, and a service only
     * when its own list has held the song ([LikeRec.listed]; a record without that note: every service in [owns]).
     */
    private fun decides(b: LikeRec<*>, o: String, owns: Set<String>?): Boolean =
        owns == null || (o in owns && (o == LikeOrigins.STASH || b.listed == null || o in b.listed))

    /** How many of [base]'s likes this device could take back, in whole or in part ([decides]). */
    fun <S : SongIdentity> decided(base: List<LikeRec<S>>, owns: Set<String>?): Int =
        base.count { b -> b.on && LikeOrigins.countsAs(b.likedOn).any { decides(b, it, owns) } }

    /**
     * This device's like changes since [base] (the records it last agreed on), all stamped [at] (sync-v1 §7.1, and its rule 6 for
     * origins). A liked song with no base record, or a base `on = false`, becomes `on = true` with its origins; a base `on = true`
     * song no longer liked becomes `on = false`. A liked song whose known origins aren't the base record's (unknown read as `stash`)
     * goes again, `on = true` with them; unknown origins never send on their own. An [LikedSong.external] like whose base says
     * `on = false` (a mirrored unlike the phone can't carry out on Spotify / YouTube Music) is not sent back as a like.
     * [resend] names the external likes this phone itself took back out of the account ("Include likes from Spotify and
     * YouTube" turned off): once it is on again they are sent as likes though the base says `on = false`.
     *
     * [owns] (the phone, §7.1 rule 7): the origins this device may decide; `null`, it decides them all. Which of them it decides of one
     * base record: [decides]. The record's other origins are kept (another device's word): a liked song's origins take them in, and a
     * base `on = true` song not liked here goes `on = true` with them, `on = false` when there are none, and not at all when this
     * device decides none of the record's origins, also when it has none (liked on a service this version doesn't know).
     * [index]: [base]'s songs, each with its place, for a caller that has it. An op's note: the services this device says itself, not
     * those it passes on.
     * Ops: those of [liked] in its order, then those of [base] in its order.
     */
    fun <S : SongIdentity> diff(
        base: List<LikeRec<S>>,
        liked: List<LikedSong<S>>,
        at: Hlc,
        owns: Set<String>? = null,
        index: SongIndex<Int> = SongIndex.of(base.mapIndexed { i, r -> r.s to i }),
        resend: (S) -> Boolean = { false },
    ): List<LikeRec<S>> {
        val seen = BooleanArray(base.size)
        val ops = mutableListOf<LikeRec<S>>()
        fun kept(b: LikeRec<S>): List<String> = LikeOrigins.countsAs(b.likedOn).filter { !decides(b, it, owns) }
        fun like(s: S, o: List<String>?, own: List<String>?) = LikeRec.of(s, true, at, o, if (owns == null) null else LikeOrigins.services(own))
        for (l in liked) {
            val i = index.find(l.s)
            if (i == null) {
                ops += like(l.s, l.likedOn, l.likedOn)
                continue
            }
            seen[i] = true
            val b = base[i]
            if (!b.on) {
                if (!l.external || resend(l.s)) ops += like(l.s, l.likedOn, l.likedOn)
                continue
            }
            val here = l.likedOn ?: continue // unknown here: never a change of its own
            val o = LikeOrigins.originsIn(here + kept(b))
            if (o != LikeOrigins.countsAs(b.likedOn)) ops += like(l.s, o, here)
        }
        base.forEachIndexed { i, r ->
            if (!r.on || seen[i]) return@forEachIndexed
            val k = kept(r)
            when {
                owns != null && k == LikeOrigins.countsAs(r.likedOn) -> Unit // nothing of it is this device's to take back
                k.isEmpty() -> ops += LikeRec(r.s, false, at)
                else -> ops += like(r.s, k, null)
            }
        }
        return ops
    }
}

/** A play. [origin] is set on plays that came from another device: they never go back, and never feed mixes. */
data class PlayRec<S : SongIdentity>(val s: S, val playedAt: Long, val origin: String? = null)

data class PlaysState<S : SongIdentity>(val plays: List<PlayRec<S>>, val clearedBefore: Long)

sealed interface PlayOp<out S : SongIdentity> {
    data class Play<S : SongIdentity>(val s: S, val playedAt: Long) : PlayOp<S>
    /** Without [all] it clears only the sender's own plays; with it ("Clear on all your devices") every play before [before]. */
    data class ClearPlays(val before: Long, val at: Hlc, val all: Boolean = false) : PlayOp<Nothing>
}

object PlaysMerge {
    /** A play's identity: the song's words and when it started, so the ISRC and words keys of one song dedupe. */
    fun playId(s: SongIdentity, playedAt: Long): String = "${SongKey.textKey(s)}|$playedAt"

    /**
     * Applies remote play ops in order, from device [origin]. A `clearPlays` drops the plays that came from [origin] with
     * `playedAt < before`; with `all` it drops every play before `before` and raises `clearedBefore`. A play older than
     * `clearedBefore` or already present ([playId]) is skipped. The result is sorted newest
     * `playedAt` first (stable: existing plays before new ones on a tie).
     */
    fun <S : SongIdentity> apply(state: PlaysState<S>, ops: List<PlayOp<S>>, origin: String): PlaysState<S> {
        var plays = state.plays.toMutableList()
        var clearedBefore = state.clearedBefore
        val ids = plays.mapTo(HashSet()) { playId(it.s, it.playedAt) }
        for (op in ops) {
            when (op) {
                is PlayOp.ClearPlays -> if (op.all) {
                    if (op.before > clearedBefore) {
                        clearedBefore = op.before
                        plays = plays.filterTo(mutableListOf()) { it.playedAt >= clearedBefore }
                    }
                } else {
                    plays = plays.filterTo(mutableListOf()) { it.origin != origin || it.playedAt >= op.before }
                }
                is PlayOp.Play -> if (op.playedAt >= clearedBefore && ids.add(playId(op.s, op.playedAt))) {
                    plays += PlayRec(op.s, op.playedAt, origin)
                }
            }
        }
        return PlaysState(plays.sortedByDescending { it.playedAt }, clearedBefore)
    }

    /**
     * This device's play changes since the base (the play ids it last agreed on, [baseIds], and the clear mark): a `clearPlays`
     * first when its own mark moved (with `all` only when the user chose "Clear on all your devices", [clearAll]), then its own plays (no origin, not cleared) not in the base, in [local] order.
     */
    fun <S : SongIdentity> diff(baseIds: Set<String>, baseClearedBefore: Long, local: PlaysState<S>, at: Hlc, clearAll: Boolean = false): List<PlayOp<S>> {
        val ops = mutableListOf<PlayOp<S>>()
        if (local.clearedBefore > baseClearedBefore) ops += PlayOp.ClearPlays(local.clearedBefore, at, clearAll)
        for (p in local.plays) {
            if (p.origin != null || p.playedAt < local.clearedBefore || playId(p.s, p.playedAt) in baseIds) continue
            ops += PlayOp.Play(p.s, p.playedAt)
        }
        return ops
    }
}
