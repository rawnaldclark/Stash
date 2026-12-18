package com.stash.core.data.weblink.mirror

import com.stash.core.data.weblink.merge.LikeRec
import com.stash.core.data.weblink.merge.LikeState
import com.stash.core.data.weblink.merge.LikesMerge
import com.stash.core.data.weblink.merge.PlaysMerge
import com.stash.core.data.weblink.merge.SyncHashes
import com.stash.core.model.weblink.SongIndex

/**
 * The view of the space, kept as the log is read (sync-v1 §5.4, §7): a port of the web's `src/lib/sync/mirror-view.ts`. Pure.
 */
object MirrorView {
    fun joinMark(kind: Kind, since: Long, device: String) = "${kind.wire}|$since|$device"

    /**
     * Whose `joined` mark a device waits for before its first merge of likes (sync-v1 §7.4): null (none), a device id, or
     * [ANY_BROWSER] (the first browser's). [self] is "phone" or "web"; [phone] the link's phone (null: none).
     */
    fun likesJoinWait(self: String, me: String, dir: Dir, by: String?, phone: String?, browsers: Collection<String>): String? = when {
        dir == Dir.OFF -> null
        self == "web" -> when (dir) {
            Dir.TO_PHONE -> null
            Dir.TO_WEB -> phone
            else -> if (phone == null || by == me) null else phone
        }
        else -> when (dir) {
            Dir.TO_WEB -> null
            Dir.TO_PHONE -> if (by != null && by in browsers) by else ANY_BROWSER
            else -> if (by == null || by == me || by !in browsers) null else by
        }
    }

    const val ANY_BROWSER = "anyBrowser"

    /** A `pl` op's version hash (sync-v1 §6). */
    fun hashOf(op: MirrorOp.Pl): String = SyncHashes.playlistHash(op.name, op.items, op.follow)

    /**
     * One batch from [device] at log position [seq]. Likes: last writer wins by `at` (a like the view lacks is added, tombstones
     * too); the same record read again only fills a missing `likedOn`, and keeps its `seq` (sync-v1 §7.1 rule 4). Plays: grow-only; `clearPlays` drops the sender's plays before `before`, or with `all` every play and raises the mark.
     * Playlists: the last version in log order; a read-only one only from the phone ([fromPhone]).
     */
    fun applyBatch(view: SpaceView, device: String, seq: Long, ops: List<MirrorOp>, fromPhone: Boolean): SpaceView {
        val likes = view.likes.toMutableList()
        var plays = view.plays
        var clearedBefore = view.clearedBefore
        var clearedSeq = view.clearedSeq
        val playlists = view.playlists.toMutableMap()
        var joined = view.joined
        var likeIdx: SongIndex<Int>? = null
        var playIds: HashSet<String>? = null
        val newPlays = mutableListOf<ViewPlay>()
        for (op in ops) {
            when (op) {
                is MirrorOp.Like -> {
                    val idx = likeIdx ?: SongIndex.of(likes.mapIndexed { i, r -> r.s to i }).also { likeIdx = it }
                    val i = idx.find(op.s)
                    if (i == null) {
                        idx.add(op.s, likes.size)
                        likes += viewLike(op.s, op, seq)
                    } else {
                        when (LikesMerge.over(likes[i], op)) {
                            LikesMerge.Over.REPLACE -> likes[i] = viewLike(likes[i].s, op, seq)
                            LikesMerge.Over.FILL -> likes[i] = likes[i].copy(likedOn = op.likedOn)
                            null -> Unit
                        }
                    }
                }
                is MirrorOp.Play -> {
                    val ids = playIds ?: plays.mapTo(HashSet()) { PlaysMerge.playId(it.s, it.playedAt) }.also { playIds = it }
                    if (op.playedAt < clearedBefore) continue
                    if (!ids.add(PlaysMerge.playId(op.s, op.playedAt))) continue
                    newPlays += ViewPlay(op.s, op.playedAt, device, seq)
                }
                is MirrorOp.ClearPlays -> {
                    val all = plays + newPlays
                    newPlays.clear()
                    plays = if (op.all) {
                        if (op.before > clearedBefore) {
                            clearedBefore = op.before
                            clearedSeq = seq
                        }
                        all.filter { it.playedAt >= clearedBefore }
                    } else {
                        all.filter { it.device != device || it.playedAt >= op.before }
                    }
                    playIds = null
                }
                is MirrorOp.Joined -> {
                    val m = joinMark(op.kind, op.since, device)
                    if (m !in joined) joined = joined + m
                }
                is MirrorOp.Pl -> {
                    val cur = playlists[op.id]
                    if ((cur?.ro == true || op.ro) && !fromPhone) continue
                    playlists[op.id] = ViewPl(op.name, op.items, FollowRec.of(op.follow), op.ro, op.at, hashOf(op), seq)
                }
                // Covers are not part of the view: [MirrorCovers] keeps their records beside it (sync-v1 §12.4).
                is MirrorOp.PlCover -> Unit
            }
        }
        if (newPlays.isNotEmpty()) plays = plays + newPlays
        val sorted = if (plays === view.plays) plays else plays.sortedByDescending { it.playedAt }
        return SpaceView(likes, sorted, clearedBefore, playlists, joined, clearedSeq)
    }

    /** A view record of [s] that says what [o] says: `likedOn` only on a like that has one. */
    fun viewLike(s: com.stash.core.data.weblink.handoff.WireSong, o: LikeState, seq: Long) = ViewLike(s, o.on, o.at, seq, o.likedOn?.takeIf { o.on })

    /**
     * The view a snapshot gives: every record as written at its `uptoSeq`. [prev]: the view this device had, whose likes fill the
     * new view's missing `likedOn` (the fill alone: the same record only; sync-v1 §7.1 rule 9), so a snapshot written by a device
     * that predates `likedOn` loses nothing this device holds.
     */
    fun fromState(st: MirrorState, prev: SpaceView? = null): SpaceView = SpaceView(
        likes = st.likes.map { viewLike(it.s, it, st.uptoSeq) }.let { likes ->
            if (prev == null || prev.likes.isEmpty()) likes else fillViewLikes(likes, prev.likes.map { LikeRec.of(it.s, it) }).recs
        },
        plays = st.plays.map { ViewPlay(it.s, it.playedAt, it.device, st.uptoSeq) }.sortedByDescending { it.playedAt },
        clearedBefore = st.playsClearedBefore,
        playlists = st.playlists.associate { it.id to ViewPl(it.name, it.items, FollowRec.of(it.follow), it.ro, it.at, it.hash, st.uptoSeq) },
        joined = st.joined.map { it.key },
        clearedSeq = if (st.playsClearedBefore != 0L) st.uptoSeq else 0,
    )

    /** [LikesMerge.fill] over view records: a record that takes a `likedOn` keeps its `seq`. */
    fun fillViewLikes(likes: List<ViewLike>, reads: List<LikeRec<out com.stash.core.model.weblink.SongIdentity>>): LikesMerge.Filled<ViewLike> =
        LikesMerge.fill(likes, reads, { it.s }, { r, o -> r.copy(likedOn = o) })

    /** Leaves out what the space held of each kind from before it was last turned on (`since`). */
    fun sinceFilter(view: SpaceView, c: MirrorConfig): SpaceView = SpaceView(
        likes = view.likes.filter { it.seq > c.likes.since },
        plays = view.plays.filter { it.seq > c.plays.since },
        // A clear of everyone's plays from before plays were last turned on belongs to that earlier time (review S8).
        clearedBefore = if (view.clearedSeq > c.plays.since) view.clearedBefore else 0,
        clearedSeq = if (view.clearedSeq > c.plays.since) view.clearedSeq else 0,
        playlists = view.playlists.filterValues { it.seq > c.playlists.since },
        joined = view.joined.filter { m ->
            val parts = m.split('|')
            val k = Kind.of(parts.getOrNull(0)) ?: return@filter false
            (parts.getOrNull(1)?.toLongOrNull() ?: -1) >= c.of(k).since
        },
    )

    /**
     * The snapshot of [view] after log entry [uptoSeq], tombstones (an unlike, a deleted playlist) included however old.
     *
     * They used to be left out after 90 days (sync-v1 §5.4), on the strength of "a device unseen for 90 days is removed". But
     * "seen" is any request, so a device whose pull stalls stays linked: once the tombstone was gone, that device's older copy
     * (a like, the playlist) won its last-writer-wins comparison against nothing and came back for everyone. A tombstone is a
     * few dozen bytes; the web player writes them the same way. A snapshot written before this, with the old ones already
     * gone, still reads ([fromState]): it just has nothing to say about those songs and playlists.
     */
    fun stateOf(view: SpaceView, uptoSeq: Long): MirrorState =
        MirrorState(
            uptoSeq = uptoSeq,
            likes = view.likes.map { MirrorState.StateLike(it.s, it.on, it.at, it.likedOn?.takeIf { _ -> it.on }) },
            plays = view.plays.map { MirrorState.StatePlay(it.s, it.playedAt, it.device) },
            playsClearedBefore = view.clearedBefore,
            playlists = view.playlists
                .map { (id, p) -> MirrorState.StatePl(id, p.name, p.items, p.follow?.follow(), p.ro, p.at, p.hash) },
            joined = view.joined.mapNotNull { m ->
                val parts = m.split('|')
                val k = Kind.of(parts.getOrNull(0)) ?: return@mapNotNull null
                val since = parts.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
                JoinMark(k, since, parts.getOrNull(2) ?: return@mapNotNull null)
            },
        )
}
