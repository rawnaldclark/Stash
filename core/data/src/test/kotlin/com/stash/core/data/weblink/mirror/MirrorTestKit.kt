package com.stash.core.data.weblink.mirror

import com.stash.core.data.weblink.FakeBrowser
import com.stash.core.data.weblink.FakeSyncServer
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.SyncResult
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.data.weblink.merge.Follow
import com.stash.core.data.weblink.merge.LikeOrigins
import com.stash.core.data.weblink.merge.LikedSong
import com.stash.core.data.weblink.merge.PlayRec
import com.stash.core.data.weblink.merge.PlaysMerge
import com.stash.core.model.weblink.Hlc
import com.stash.core.model.weblink.SongIndex
import com.stash.core.model.weblink.SongKey

fun song(title: String, artist: String = "Artist", isrc: String? = null) = WireSong(title, artist, isrc = isrc)

/** The phone's library in memory, with the same rules as [RoomMirrorLibrary] (only a Stash like can be cleared). */
class FakeMirrorLibrary : MirrorLibrary {
    /**
     * [held]: rows here the mirror doesn't carry (a file with no tags, songs past the cap), kept apart from [items] as the
     * real library reads them; [overCap]: some of them are past the cap.
     */
    class Pl(
        var name: String,
        var items: List<WireSong>,
        val ro: Boolean = false,
        val follow: Follow? = null,
        val createdAt: Long = 0,
        var held: Int = 0,
        var overCap: Boolean = false,
        /** This phone's own cover (a JPEG the mirror carries), or null; [otherArt]: a picture the mirror doesn't carry (a service's). */
        var cover: ByteArray? = null,
        var otherArt: Boolean = false,
        /** The mirror id it was written here as a new playlist for (as the real library's `custom_sync_` source id), or null. */
        var copyOf: String? = null,
        /** Its page's Download switch. */
        var keepOffline: Boolean = false,
        /** What [copyOf] was before [release]. */
        var was: String? = null,
    )

    /**
     * Liked songs, newest first, each with where it is liked ([LikedSong.likedOn]); [LikedSong.external]: only through a
     * service's Liked Songs list.
     */
    val liked = mutableListOf<LikedSong<WireSong>>()

    /** The services whose Liked Songs list this phone syncs ([likeServices]): all three unless a test says otherwise. */
    val services = mutableSetOf(LikeOrigins.SPOTIFY, LikeOrigins.YOUTUBE, LikeOrigins.SOUNDCLOUD)
    val plays = mutableListOf<PlayRec<WireSong>>()
    val playlists = linkedMapOf<Long, Pl>()
    private var nextId = 100L

    /** This phone's lists the mirror never sends, as Send to computer's file names them, with whether each is shown ([listsHere]). */
    val lists = mutableMapOf<String, Boolean>()

    /** The playlists here the listener doesn't see ([shownNow]): a service's list switched off in Download mode, say. */
    val hidden = mutableSetOf<Long>()

    /** Titles this library can't hold (no row could be made for them here). */
    val unholdable = mutableSetOf<String>()

    /** Title → liked, for every like change the engine sent on to the services, in order. */
    val sentOn = mutableListOf<Pair<String, Boolean>>()

    /** A row id per title, as the library here would hold the song. */
    private val ids = LinkedHashMap<String, Long>()
    private fun idOf(title: String) = ids.getOrPut(title) { 1_000L + ids.size }

    /** The row id this library holds [title] as. */
    fun rowId(title: String) = idOf(title)

    /** Titles of the plays the engine marked live (a browser's, read from the log). */
    val livePlays = mutableListOf<String>()

    /** A Stash like (the heart), or with [external] a like only on [service]'s Liked Songs list. */
    fun like(s: WireSong, external: Boolean = false, service: String = LikeOrigins.SPOTIFY) {
        liked.add(0, LikedSong(s, external, if (external) listOf(service) else listOf(LikeOrigins.STASH)))
    }

    /** A like with these origins (`stash` for a heart, and the services whose lists hold it). */
    fun likeOn(s: WireSong, vararg origins: String) {
        val o = LikeOrigins.originsIn(origins.toList())
        liked.removeAll { SongKey.sameSong(it.s, s) }
        liked.add(0, LikedSong(s, external = LikeOrigins.STASH !in o, likedOn = o))
    }

    /** Where [title] is liked here, or null when it isn't. */
    fun originsOf(title: String) = liked.firstOrNull { it.s.title == title }?.likedOn

    fun unlike(s: WireSong) {
        liked.removeAll { SongKey.sameSong(it.s, s) }
    }

    fun likedTitles() = liked.map { it.s.title }.toSet()

    fun addPlaylist(name: String, items: List<WireSong>, ro: Boolean = false, createdAt: Long = 0, copyOf: String? = null): Long {
        val id = nextId++
        playlists[id] = Pl(name, items, ro, createdAt = createdAt, copyOf = copyOf)
        return id
    }

    /** Reads likes as an app from before origins did (sync-v1 §7.1): no `likedOn` (unknown). */
    var unknownOrigins = false

    override suspend fun likes() = if (unknownOrigins) liked.map { it.copy(likedOn = null) } else liked.toList()

    override suspend fun likeServices(): Set<String> = services.toSet()

    /** That many more like writes throw before writing anything, as a library write that failed (a full disk, a lock). */
    var failLikes = 0

    /** That many more drops of other devices' plays ([dropOthersBefore]) throw before dropping anything. */
    var failDrops = 0

    override suspend fun setLikes(on: List<WireSong>, off: List<WireSong>, at: Long): LikeWrite {
        if (failLikes > 0) {
            failLikes--
            throw IllegalStateException("like write failed")
        }
        val idx = SongIndex.of(liked.map { it.s to true })
        val newLikes = mutableListOf<Pair<WireSong, Long>>()
        // As the real library: a song liked only through a service's list becomes a Stash like (a heart) when it is taken, and
        // stays on its list.
        val ext = liked.filter { it.external }
        for (s in on) if (s.title !in unholdable) {
            val was = ext.firstOrNull { SongKey.sameSong(it.s, s) }
            if (was != null) {
                liked.removeAll { it.external && SongKey.sameSong(it.s, s) }
                liked.add(0, LikedSong(s, likedOn = LikeOrigins.originsIn(was.likedOn.orEmpty() + LikeOrigins.STASH)))
                newLikes += s to idOf(s.title)
            } else if (!idx.has(s)) {
                liked.add(0, LikedSong(s, likedOn = listOf(LikeOrigins.STASH)))
                idx.add(s, true)
                newLikes += s to idOf(s.title)
            }
        }
        // Only the Stash like is cleared: a song still on a service's list stays liked there.
        val cleared = mutableListOf<Pair<WireSong, Long>>()
        for (s in off) {
            val i = liked.indexOfFirst { !it.external && SongKey.sameSong(it.s, s) }
            if (i < 0) continue
            val rest = liked[i].likedOn.orEmpty().filter { it != LikeOrigins.STASH }
            if (rest.isEmpty()) liked.removeAt(i) else liked[i] = liked[i].copy(external = true, likedOn = rest)
            cleared += s to idOf(s.title)
        }
        return LikeWrite(newLikes, cleared)
    }

    override suspend fun sendOn(likes: List<Pair<Long, Boolean>>) {
        val titles = ids.entries.associate { (title, id) -> id to title }
        for ((id, isLiked) in likes) sentOn += titles.getValue(id) to isLiked
    }

    override suspend fun ownPlays(since: Long, limit: Int) =
        plays.filter { it.origin == null && it.playedAt >= since }.sortedByDescending { it.playedAt }.take(limit)

    override suspend fun ownPlayAt(n: Int): Long = plays.filter { it.origin == null }.sortedByDescending { it.playedAt }.getOrNull(n - 1)?.playedAt ?: 0

    override suspend fun addPlays(plays: List<PlayRec<WireSong>>, live: Boolean) {
        if (live) livePlays += plays.map { it.s.title }
        val here = this.plays.mapTo(HashSet()) { PlaysMerge.playId(it.s, it.playedAt) }
        for (p in plays) if (here.add(PlaysMerge.playId(p.s, p.playedAt))) this.plays += p
    }

    override suspend fun dropPlaysFrom(origin: String, before: Long) {
        plays.removeAll { it.origin == origin && it.playedAt < before }
    }

    override suspend fun dropOthersBefore(before: Long) {
        if (failDrops > 0) {
            failDrops--
            throw IllegalStateException("drop failed")
        }
        plays.removeAll { it.origin != null && it.playedAt < before }
    }

    override suspend fun dropPlaysBefore(before: Long, floor: Long) {
        plays.removeAll { it.playedAt < before && (it.origin != null || it.playedAt >= floor) }
    }

    override suspend fun playlists() = playlists.map { (id, p) -> LocalPlaylist(id, p.name, p.createdAt, p.ro, p.follow, p.items.size, p.copyOf, p.keepOffline, p.was) }

    override suspend fun listsHere(ids: Set<String>) = lists.filterKeys { it in ids }

    override suspend fun shownNow() = playlists.keys - hidden

    override suspend fun playlist(localId: Long) =
        playlists[localId]?.let { LocalVersion(it.name, it.items, it.follow, it.ro, it.held, it.overCap, order = it.items.map { s -> idOf(s.title) }) }

    /** The order each putPlaylist was told the run had read (null: none read), in order. */
    val putShown = mutableListOf<List<Long>?>()

    /** That many more deletes throw before deleting anything, as a library write that failed (a full disk). */
    var failDeletes = 0

    /** The next putPlaylist throws, as a matcher batch that failed (nothing written). */
    var failPut = false

    /** Runs before each playlist is written, with its name: a run stopped there leaves what a killed app does. */
    var beforePut: ((String) -> Unit)? = null

    override suspend fun putPlaylist(localId: Long?, mirrorId: String, name: String, items: List<WireSong>, shown: List<Long>?): PutPlaylist {
        if (failPut) throw com.stash.core.data.weblink.handoff.MirrorMatchException(IllegalStateException("db"))
        beforePut?.invoke(name)
        putShown += shown
        // A song this library can't hold, and a repeat (one row per song, as the real library keeps it), aren't held.
        val seen = HashSet<String>()
        val held = items.map { it.title !in unholdable && seen.add(it.title) }
        val kept = items.filterIndexed { i, _ -> held[i] }
        // As the real library: one it made for that id before is found by it when no number is given.
        val id = localId?.takeIf { it in playlists } ?: playlists.entries.firstOrNull { it.value.copyOf == mirrorId }?.key
        if (id != null) {
            val p = playlists.getValue(id)
            p.name = name
            p.items = kept
            return PutPlaylist(id, held)
        }
        return PutPlaylist(addPlaylist(name, kept, copyOf = mirrorId), held)
    }

    override suspend fun forget() = playlists.values.forEach { it.copyOf = null }

    override suspend fun release() = playlists.values.forEach { p ->
        p.was = p.copyOf ?: p.was
        p.copyOf = null
    }

    /** Runs before a playlist gets its lasting id back, with its number and that id. */
    var beforeKeyBack: ((Long, String) -> Unit)? = null

    override suspend fun takeKeyBack(localId: Long, mirrorId: String) {
        beforeKeyBack?.invoke(localId, mirrorId)
        val p = playlists[localId]?.takeIf { it.was == mirrorId } ?: return
        if (playlists.values.any { it.copyOf == mirrorId }) return // one key, one playlist
        p.copyOf = mirrorId
        p.was = null
    }

    /** The playlists as they are now, as a backup made now holds them ([restore]). */
    fun backup(): Map<Long, Pl> = playlists.mapValues { (_, p) ->
        Pl(p.name, p.items, p.ro, p.follow, p.createdAt, p.held, p.overCap, p.cover, p.otherArt, p.copyOf, p.keepOffline, p.was)
    }

    /** A restore with Replace: [backup]'s playlists, under the numbers they have there. */
    fun restore(backup: Map<Long, Pl>) {
        playlists.clear()
        playlists += backup
    }

    /** Every cover write the engine made, by playlist: the JPEG, or null for a removal. */
    val coverWrites = mutableListOf<Pair<Long, ByteArray?>>()

    /** That many more cover writes throw, as a file that wouldn't write (a full disk). */
    var failCoverWrites = 0

    override suspend fun cover(localId: Long): LocalCover? {
        val p = playlists[localId] ?: return null
        val bytes = p.cover
        if (bytes != null) {
            val size = MirrorCovers.jpegSize(bytes) ?: return LocalCover.Other
            return LocalCover.Jpeg(com.stash.core.data.weblink.Base64Url.encode(SyncCrypto.sha256(bytes)), size.w, size.h, bytes.size)
        }
        return if (p.otherArt) LocalCover.Other else LocalCover.None
    }

    override suspend fun coverBytes(localId: Long): ByteArray? = playlists[localId]?.cover

    /** Runs just before a cover write (a listener picking a photo while the cover downloads). */
    var beforeCoverWrite: (() -> Unit)? = null

    override suspend fun setCover(localId: Long, jpeg: ByteArray?, expect: LocalCover): Boolean {
        beforeCoverWrite?.let {
            beforeCoverWrite = null
            it()
        }
        if (failCoverWrites > 0) {
            failCoverWrites--
            throw IllegalStateException("cover write failed")
        }
        val p = playlists[localId] ?: return false
        if (cover(localId) != expect) return false // changed since the decision
        coverWrites += localId to jpeg
        if (jpeg != null) {
            p.cover = jpeg
            p.otherArt = false
        } else {
            p.cover = null
        }
        return true
    }

    override suspend fun deletePlaylist(localId: Long) {
        if (failDeletes > 0) {
            failDeletes--
            throw IllegalStateException("delete failed")
        }
        playlists.remove(localId)
    }
}

/**
 * Stash on the web's mirror, scripted against [FakeSyncServer]: writes settings and batches as the browser does (sealed with the
 * space key it got in the pairing), and reads back what the phone wrote.
 */
class WebSide(private val server: FakeSyncServer, private val browser: FakeBrowser) {
    private val grant get() = browser.answer!!.space!!
    val spaceId: String get() = grant.id
    val id: String get() = browser.deviceId
    private var k: ByteArray = grant.k
    private var epoch: Int = grant.epoch
    private var counter = 0
    /** The browser's corrected clock: at least the server's (a test moves it ahead to make an edit newer). */
    var wall = 0L

    private fun key() = SyncCrypto.dataKey(k, spaceId)

    fun at(): Hlc = Hlc(maxOf(wall, server.serverNow), counter++, id)

    /** After the phone rotated: the browser reads its key envelope. */
    fun catchUp() {
        val space = server.spaces.getValue(spaceId)
        while (epoch < space.epoch) {
            val next = browser.openKey(spaceId, epoch + 1, k)
            k = next.k
            epoch = next.epoch
        }
    }

    val head: Long get() = server.spaces.getValue(spaceId).head

    /** Writes the settings as the browser (a kind turned on here gets `since` = head and `by` = this browser). */
    suspend fun configure(
        likes: Dir? = null, plays: Dir? = null, playlists: Dir? = null, ids: List<String>? = null, by: String? = null,
        from: Map<String, String>? = null,
    ) {
        val cur = config() ?: MirrorConfig.off(Hlc(0, 0, id))
        fun turn(k: KindConfig, d: Dir?) = when {
            d == null -> k
            k.dir == Dir.OFF && d != Dir.OFF -> KindConfig(d, head, by ?: id)
            else -> k.copy(dir = d)
        }
        val next = cur.copy(
            at = Hlc(maxOf(wall, server.serverNow, cur.at.wall + 1), 0, id),
            likes = turn(cur.likes, likes), plays = turn(cur.plays, plays), playlists = turn(cur.playlists, playlists),
            ids = ids ?: cur.ids,
            from = from ?: cur.from,
        )
        wall = next.at.wall + 1
        val env = SyncCrypto.seal(key(), spaceId, epoch, SyncCrypto.Place.CONFIG, MirrorWire.configJson(next))
        val r = server.putConfig(browser.auth, spaceId, env, server.spaces.getValue(spaceId).config?.serverAt ?: 0)
        check(r is SyncResult.Ok) { "config: $r" }
    }

    fun config(): MirrorConfig? {
        val slot = server.spaces.getValue(spaceId).config ?: return null
        return MirrorWire.readConfig(SyncCrypto.open(SyncCrypto.dataKey(keyFor(slot.env.e), spaceId), spaceId, SyncCrypto.Place.CONFIG, slot.env))
    }

    private fun keyFor(e: Int): ByteArray = if (e == epoch) k else grant.k

    suspend fun post(vararg ops: MirrorOp) = postText(MirrorWire.opsJson(id, ops.toList()))

    /** A batch of exactly [text] (a newer format, say). */
    suspend fun postText(text: String) {
        val env = SyncCrypto.seal(key(), spaceId, epoch, SyncCrypto.Place.LOG, text)
        val r = server.postLog(browser.auth, spaceId, env)
        check(r is SyncResult.Ok) { "post: $r" }
    }

    /** Every batch in the log (after the snapshot) written by [device], opened. */
    fun batches(device: String): List<MirrorBatch> = server.spaces.getValue(spaceId).log.filter { it.device == device }.map {
        MirrorWire.readOps(SyncCrypto.open(SyncCrypto.dataKey(keyFor(it.env.e), spaceId), spaceId, SyncCrypto.Place.LOG, it.env))
    }

    fun ops(device: String): List<MirrorOp> = batches(device).flatMap { it.ops }

    /** The snapshot as the browser would read it. */
    fun snapshot(): MirrorState? {
        val parts = server.spaces.getValue(spaceId).snapshot.takeIf { it.isNotEmpty() } ?: return null
        val upto = parts[0].uptoSeq
        return MirrorWire.readState(SyncCrypto.openParts(SyncCrypto.dataKey(keyFor(parts[0].epoch), spaceId), spaceId, { i, n -> SyncCrypto.Place.snapshot(upto, i, n) }, parts.map { it.env }))
    }
}
