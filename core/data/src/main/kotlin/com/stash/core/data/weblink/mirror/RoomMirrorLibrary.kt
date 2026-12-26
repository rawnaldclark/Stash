package com.stash.core.data.weblink.mirror

import android.util.Log
import androidx.room.withTransaction
import com.stash.core.data.album.SavedAlbums
import com.stash.core.data.album.toSavedAlbum
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.dao.MirrorDao
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.listening.ListeningDay
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.social.stash.StashLikedPlaylistRepository
import com.stash.core.data.weblink.Base64Url
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.WebSongs
import com.stash.core.data.weblink.handoff.HandoffSongMatcher
import com.stash.core.data.weblink.handoff.MirrorIdentities
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.data.weblink.merge.Follow
import com.stash.core.data.weblink.merge.LikeOrigins
import com.stash.core.data.weblink.merge.LikedSong
import com.stash.core.data.weblink.merge.PlayRec
import com.stash.core.data.weblink.merge.PlaysMerge
import com.stash.core.data.weblibrary.WebLibraryFile
import com.stash.core.data.weblibrary.albumFromOf
import com.stash.core.data.weblibrary.computerIdOf
import com.stash.core.data.weblibrary.fromOf
import com.stash.core.data.weblibrary.isBuiltInMixId
import com.stash.core.data.weblibrary.stashMixIdOf
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import com.stash.core.model.weblink.SongIndex
import com.stash.core.model.weblink.SongKey
import com.stash.core.model.weblink.SongRef
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * [MirrorLibrary] over the app's Room library. Incoming songs are matched as a handoff matches them ([HandoffSongMatcher]: ISRC,
 * YouTube and Spotify ids, the same words, else a stream-only row); a `phoneOnly` song is found by its words only.
 *
 * What a browser does live also goes on through [onward], on this phone's switches: the like changes the mirror picks ([sendOn],
 * from what [setLikes] says it changed) to Spotify, YouTube Music and Last.fm, and a play under [HISTORY_WINDOW_MS] old to
 * YouTube Music history.
 */
@Singleton
class RoomMirrorLibrary internal constructor(
    private val database: StashDatabase,
    private val matcher: HandoffSongMatcher,
    private val liked: StashLikedPlaylistRepository,
    private val aliases: AliasStore,
    private val onward: PhoneOnward = PhoneOnward.None,
    /**
     * How many songs of a playlist the mirror carries: [MirrorWire.MAX_PL_ITEMS] in the app. A test seam, as the engine's
     * part size is: a playlist past the cap needs 10,000 rows otherwise.
     */
    private val cap: Int = MirrorWire.MAX_PL_ITEMS,
    /**
     * Where this phone's playlist covers live: `playlist_covers/<playlist id>.jpg`, as the cover picker writes them
     * (`PlaylistImageHelper`), with `art_url` = `file://<path>?v=<time>`. Null: no covers (a test that has none).
     */
    private val coverDir: java.io.File? = null,
    /** Whether the phone is in Stream only now, else in Download mode, where Library shows fewer lists ([shownNow]). */
    private val streamOnly: suspend () -> Boolean = { false },
    /** Last, so a test can pass the clock as a trailing lambda. */
    private val now: () -> Long = System::currentTimeMillis,
) : MirrorLibrary {
    @Inject constructor(
        database: StashDatabase,
        matcher: HandoffSongMatcher,
        liked: StashLikedPlaylistRepository,
        @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context,
        onward: PhoneSwitchesOnward,
        streaming: StreamingPreference,
    ) : this(
        database, matcher, liked,
        PrefsAliasStore(context.getSharedPreferences(FileMirrorStore.MAP_PREFS, android.content.Context.MODE_PRIVATE)),
        onward,
        coverDir = java.io.File(context.filesDir, COVER_DIR),
        streamOnly = streaming::current,
    )

    /** Tests: the aliases in memory. */
    internal constructor(database: StashDatabase, matcher: HandoffSongMatcher, liked: StashLikedPlaylistRepository) :
        this(database, matcher, liked, MemoryAliasStore())

    private val dao: MirrorDao get() = database.mirrorDao()

    /**
     * A row matched to a song whose words differ a little (an id match, review S4) stands for that song in the mirror: it is
     * read back under the song's identity, so the next diff sees the same song, unlikes find it both ways, and the phone's own
     * words never replace the other side's (review R-S3). The matcher allows that only for a row with no mirror history, so no
     * identity the mirror already sent is ever rewritten (final check F-B1).
     */
    private suspend fun remember(songs: List<WireSong>, rows: List<TrackEntity?>) {
        val add = HashMap<Long, WireSong>()
        songs.forEachIndexed { i, s ->
            val row = rows.getOrNull(i) ?: return@forEachIndexed
            if (!SongKey.sameSong(SongRef(row.title, row.artist, row.isrc), s)) add[row.id] = s
        }
        if (add.isNotEmpty()) aliases.put(add)
        // Rows deleted since are let go (final check F-N9).
        val keys = aliases.keys()
        if (keys.isNotEmpty()) {
            val alive = keys.chunked(BATCH).flatMapTo(HashSet()) { dao.existingTracks(it) }
            aliases.remove(keys.filterNot { it in alive })
        }
    }

    /** A row's alias, unless its words were changed to another recording since (final check F-N9). */
    private fun aliasOf(id: Long, title: String, artist: String, isrc: String?): WireSong? {
        val a = aliases.get(id) ?: return null
        val row = TrackEntity(id = id, title = title, artist = artist, isrc = isrc)
        if (HandoffSongMatcher.sameRecording(row, a)) return a
        aliases.remove(listOf(id))
        return null
    }

    private val identities = object : MirrorIdentities {
        override fun aliasOf(row: TrackEntity): WireSong? = aliasOf(row.id, row.title, row.artist, row.isrc)
        override suspend fun hasHistory(trackId: Long): Boolean = dao.hasHistory(trackId)
    }

    private fun wire(row: MirrorDao.MirrorSong): WireSong? = aliasOf(row.id, row.title, row.artist, row.isrc) ?: songOf(row)

    override suspend fun forget() = io {
        aliases.clear()
        // The playlists the mirror made stay, as this phone's own: none keeps the key an arrival would find it by
        // ([putPlaylist]), so a sign-in's first merge decides about each (same songs = one, else two), as for any device.
        dao.disownMirrored()
        Unit
    }

    override suspend fun release() = io {
        // As in [forget], but each new key says which mirror id it was ([releasedFrom]).
        dao.releaseMirrored()
        // The aliases stay, but for those that say nothing any more ([aliasOf]: another library's song has that number now). They go
        // here in one write: with thousands of them, one write for each as it is met takes many seconds.
        val keys = aliases.keys()
        val right = keys.chunked(BATCH).flatMapTo(HashSet()) { ids ->
            database.trackDao().getByIdsRaw(ids).filter { row -> aliases.get(row.id)?.let { HandoffSongMatcher.sameRecording(row, it) } == true }.map { it.id }
        }
        aliases.remove(keys.filterNot { it in right })
        Unit
    }

    override suspend fun takeKeyBack(localId: Long, mirrorId: String) = io {
        val now = database.playlistDao().getById(localId)?.sourceId
        if (now != null && releasedFrom(now) == mirrorId) dao.rekey(localId, now, SOURCE_PREFIX + mirrorId)
        Unit
    }

    override suspend fun likes(): List<LikedSong<WireSong>> = io {
        val seen = HashSet<Long>()
        val rows = dao.likes()
        // Where each is liked (sync-v1 §7.1 rule 7): the export's reading of the same lists (Send to computer's `liked_on`).
        val places = HashMap<Long, MutableList<String>>()
        for (p in database.webLibraryExportDao().likePlaces()) {
            val place = p.place ?: continue
            places.getOrPut(p.trackId) { ArrayList(2) }.add(place)
        }
        rows.mapNotNull { r ->
            if (!seen.add(r.song.id)) return@mapNotNull null
            val here = places[r.song.id].orEmpty()
            val origins = LikeOrigins.originsIn(if (r.stash) here + LikeOrigins.STASH else here.filter { it != LikeOrigins.STASH })
            wire(r.song)?.let { LikedSong(it, external = !r.stash, likedOn = origins) }
        }
    }

    override suspend fun likeServices(): Set<String> = io { LikeOrigins.originsIn(dao.likeServices()).toSet() }

    override suspend fun setLikes(on: List<WireSong>, off: List<WireSong>, at: Long): LikeWrite = io {
        val newLikes = ArrayList<Pair<WireSong, Long>>()
        val cleared = ArrayList<Pair<WireSong, Long>>()
        if (on.isNotEmpty()) {
            // A song already a Stash like here isn't a new like (its heart went on when it was made here)
            val likedHere = dao.likes().filter { it.stash }.mapTo(HashSet()) { it.song.id }
            val rows = matcher.matchAll(on, mirror = true, identities = identities)
            remember(on, rows)
            val ids = rows.mapNotNull { it?.id }
            for (chunk in ids.chunked(BATCH)) database.withTransaction { liked.addAllFrom(chunk.map { it to at }, recount = false) }
            liked.recount()
            on.forEachIndexed { i, s ->
                val id = rows.getOrNull(i)?.id ?: return@forEachIndexed // not held here (settleUnheld)
                if (likedHere.add(id)) newLikes += s to id
            }
        }
        if (off.isNotEmpty()) {
            // Only a Stash like can be cleared from a mirror: a song liked through Spotify / YouTube Music stays liked there.
            val stash = dao.likes().filter { it.stash }
            val index = SongIndex.of(stash.mapNotNull { r -> wire(r.song)?.let { it to r.song.id } })
            val seen = HashSet<Long>()
            off.forEach { s -> index.find(s)?.let { if (seen.add(it)) cleared += s to it } }
            database.withTransaction { cleared.forEach { (_, id) -> liked.remove(id) } }
        }
        LikeWrite(newLikes, cleared)
    }

    /** One at a time: [PhoneOnward] only queues (the coordinator's outbox and pacing), and a queue that fails is logged there. */
    override suspend fun sendOn(likes: List<Pair<Long, Boolean>>) = io {
        for ((id, isLiked) in likes) onward.like(id, isLiked)
    }

    override suspend fun ownPlays(since: Long, limit: Int): List<PlayRec<WireSong>> = io {
        dao.ownPlays(since, limit).mapNotNull { r -> wire(r.song)?.let { PlayRec(it, r.playedAt) } }
    }

    override suspend fun ownPlayAt(n: Int): Long = io { if (n < 1) 0 else dao.ownPlayAt(n - 1) ?: 0 }

    override suspend fun addPlays(plays: List<PlayRec<WireSong>>, live: Boolean) = io {
        if (plays.isEmpty()) return@io
        val here = dao.playKeysBetween(plays.minOf { it.playedAt }, plays.maxOf { it.playedAt })
            .mapTo(HashSet()) { PlaysMerge.playId(SongRef(it.title, it.artist, it.isrc), it.startedAt) }
        val fresh = plays.filter { here.add(PlaysMerge.playId(it.s, it.playedAt)) }
        if (fresh.isEmpty()) return@io
        // A browser's live play goes on to YouTube Music history when that switch is on here and the play is under an hour
        // old (the ping is stamped "now", so an older one would land at the wrong time). Never one from before the switch.
        val historyFrom = if (live) onward.youTubeHistorySince()?.let { maxOf(it, now() - HISTORY_WINDOW_MS) } else null
        val rows = matcher.matchAll(fresh.map { it.s }, mirror = true, identities = identities)
        remember(fresh.map { it.s }, rows)
        // A song held here under other words was let through above, also when its play is here already: a first merge after a
        // restored backup reads every play of the account again.
        val played = dao.playedRowsBetween(fresh.minOf { it.playedAt }, fresh.maxOf { it.playedAt }).mapTo(HashSet()) { it.trackId to it.startedAt }
        val events = database.listeningEventDao()
        database.withTransaction {
            fresh.forEachIndexed { i, p ->
                val t = rows[i] ?: return@forEachIndexed
                if (!played.add(t.id to p.playedAt)) return@forEachIndexed
                // Already scrobbled to Last.fm (the web does that itself) and marked with its device: never fed to mixes. Sent
                // to YouTube history only when owed (`yt_scrobbled = 0` with `scrobbled = 1`: ListeningEventDao.pendingYtScrobbles).
                // Its day is read in this phone's zone: the mirror doesn't carry the other device's zone.
                val owed = historyFrom != null && p.playedAt >= historyFrom
                val stamp = ListeningDay.localStamp(p.playedAt)
                events.insert(
                    ListeningEventEntity(
                        trackId = t.id, startedAt = p.playedAt, scrobbled = true, ytScrobbled = !owed, originDevice = p.origin,
                        localDay = stamp.day, localMinute = stamp.minute,
                    ),
                )
            }
        }
    }

    override suspend fun dropPlaysFrom(origin: String, before: Long) = io { dao.dropPlaysFrom(origin, before); Unit }

    override suspend fun dropOthersBefore(before: Long) = io { dao.dropOthersBefore(before); Unit }

    override suspend fun dropPlaysBefore(before: Long, floor: Long) = io { dao.dropPlaysBefore(before, floor); Unit }

    override suspend fun playlists(): List<LocalPlaylist> = io {
        val follows = database.webLibraryExportDao().followedMixes().associateBy { it.playlistId }
        dao.playlists().map { p ->
            LocalPlaylist(
                id = p.id,
                name = nameOf(p.name),
                createdAt = p.dateAdded.toEpochMilli(),
                ro = isSynced(p),
                follow = follows[p.id]?.let { Follow(it.shareId, it.version) },
                songs = dao.playlistCount(p.id),
                copyOf = p.sourceId.takeIf { it.startsWith(SOURCE_PREFIX) }?.removePrefix(SOURCE_PREFIX),
                keepOffline = p.keepOffline,
                was = releasedFrom(p.sourceId),
            )
        }
    }

    override suspend fun listsHere(ids: Set<String>): Map<String, Boolean> = if (ids.isEmpty()) emptyMap() else io {
        // The built-in Stash Mixes every phone makes itself, whichever it has now; one from Mix Builder by its recipe, below.
        val here = ids.filter(::isBuiltInMixId).associateWithTo(HashMap<String, Boolean>()) { false }
        val shown = shownNow()
        suspend fun found(id: String, playlistId: Long) {
            // One just switched on in Download mode shows at once, but has no songs until the next sync: not shown yet, or the
            // copy would leave an empty list in its place.
            if (id in ids) here[id] = here[id] == true || (playlistId in shown && dao.playlistCount(playlistId) > 0)
        }
        for (p in dao.serviceLists()) {
            val album = SavedAlbums.isSavedAlbum(p.type, p.source, p.sourceId)
            val from = if (album) albumFromOf(p) else fromOf(p)
            if (!album && from == null) continue // this phone's own: the mirror sends it itself
            found(computerIdOf(p, from, if (album) WebLibraryFile.KIND_ALBUM else WebLibraryFile.KIND_PLAYLIST, fallback = ""), p.id)
        }
        for (mix in database.webLibraryExportDao().stashMixKeys()) found(stashMixIdOf(mix), mix.playlistId)
        here
    }

    /** By the app's own rules, in the mode the phone is in now: what Library and Home read, and the Albums tab's for an album. */
    override suspend fun shownNow(): Set<Long> = io {
        val lists = database.playlistDao()
        val streamOnly = streamOnly()
        val shown = HashSet<Long>()
        for (p in lists.getAllVisible(includeStreamable = streamOnly).first()) {
            if (SavedAlbums.isSavedAlbum(p.type, p.source, p.sourceId)) continue // on the Albums tab, below
            if (p.type != PlaylistType.CUSTOM && p.hideFromHome) continue // a mix is on Home alone, and this one was hidden there
            shown += p.id
        }
        // In Download mode an album is there once it is whole on the phone. A card stands for every saved copy of its album.
        SavedAlbums.forLibrary(lists.observeSavedAlbums().first().map { it.toSavedAlbum() }, streamOnly).forEach { shown += it.copyIds }
        shown
    }

    override suspend fun playlist(localId: Long): LocalVersion? = io {
        val p = database.playlistDao().getById(localId)?.takeIf { it.isActive } ?: return@io null
        val follow = database.webLibraryExportDao().followedMixes().firstOrNull { it.playlistId == localId }?.let { Follow(it.shareId, it.version) }
        val rows = rowsOf(localId)
        LocalVersion(
            nameOf(p.name), rows.rows.mapNotNull { it.second }, follow, isSynced(p),
            held = rows.rows.count { it.second == null }, overCap = rows.overCap, order = rows.rows.map { it.first },
        )
    }

    /**
     * A playlist's rows in the order the screen shows them: each row's track id and the song as the mirror carries it, null
     * for a row it doesn't (a song it can't describe, and every one past the first [cap] it can). [overCap]: a song it could
     * describe is past that cap.
     */
    private class Rows(val rows: List<Pair<Long, WireSong?>>, val overCap: Boolean)

    private suspend fun rowsOf(playlistId: Long): Rows {
        var carried = 0
        var overCap = false
        val rows = dao.playlistItems(playlistId, Int.MAX_VALUE).map { r ->
            val s = wire(r.song)
            r.song.id to when {
                s == null -> null
                carried < cap -> s.also { carried++ }
                else -> null.also { overCap = true }
            }
        }
        return Rows(rows, overCap)
    }

    override suspend fun putPlaylist(localId: Long?, mirrorId: String, name: String, items: List<WireSong>, shown: List<Long>?): PutPlaylist = io {
        val playlists = database.playlistDao()
        // Throws (MirrorMatchException) when a batch couldn't be matched: nothing is written then (review B2).
        val rows = matcher.matchAll(items, mirror = true, identities = identities)
        remember(items, rows)
        val seen = HashSet<Long>()
        // A repeat of one row is kept once here (one cross-ref per song); the engine carries the others (review B2).
        val held = rows.map { row -> row != null && seen.add(row.id) }
        val ids = rows.filterIndexed { i, _ -> held[i] }.map { it!!.id }
        if (ids.size < items.size) Log.i(TAG, "${items.size - ids.size} song(s) of a mirrored playlist aren't held here")
        database.withTransaction {
            val existing = localId?.let { playlists.getById(it) }?.takeIf { it.isActive }
                ?: playlists.findBySourceId(SOURCE_PREFIX + mirrorId)
            val id = existing?.id ?: playlists.insert(
                // Not set to sync: a mirrored playlist never starts downloads by itself (#532).
                PlaylistEntity(name = name, source = MusicSource.BOTH, sourceId = SOURCE_PREFIX + mirrorId, type = PlaylistType.CUSTOM, isActive = true, syncEnabled = false),
            )
            if (existing != null) {
                if (!existing.isActive) playlists.setActiveById(id, true)
                if (existing.name != name) playlists.updateName(id, name)
            }
            // The rows the mirror doesn't carry stay where they were (review M4): a file with no tags is never another
            // device's to remove, and neither is a song past the cap the version couldn't name.
            val now = if (existing != null) rowsOf(id).rows.map { (t, s) -> t to (s != null) } else emptyList()
            // Changed here since the run read it ([shown]: a move in Edit order, say): the listener's order stays, and the next
            // run reads it and sends it. Reset over it, the move would be lost for good (review M-g).
            val changedSinceRead = shown != null && existing != null && now.map { it.first } != shown
            val tracks = keepHeld(ids, now)
            if (playlists.getOrderedTrackIdsForPlaylist(id) != tracks) {
                dao.clearPlaylist(id)
                val added = Instant.now()
                tracks.forEachIndexed { i, t -> playlists.insertCrossRef(PlaylistTrackCrossRef(playlistId = id, trackId = t, position = i, addedAt = added, locallyAdded = true)) }
                playlists.updateTrackCount(id, tracks.size)
            }
            // The order written is the merged one, this phone's own Edit order already in it ([playlist] reads that order).
            // The listener's order left on top would show the order from before the merge, and the next run would send it back.
            val order = database.playlistOrderDao()
            if (!changedSinceRead && order.memberIdsInOrder(id) != tracks) order.reset(id)
            PutPlaylist(id, held)
        }
    }

    override suspend fun deletePlaylist(localId: Long) = io {
        // Only the playlist goes (deleted everywhere from another device); its songs and their files stay in the library.
        database.withTransaction {
            dao.clearPlaylist(localId)
            database.playlistDao().deleteById(localId)
        }
        // Its cover picture goes with it (the space keeps the record for 30 days: a playlist that comes back takes it again).
        coverDir?.let { dir -> runCatching { dir.listFiles { f -> coverNames(localId).matches(f.name) }?.forEach { it.delete() } } }
        coverCache.remove(localId)
        Unit
    }

    // -------------------------------------------------------------------------------------------- covers (sync-v1 §12)

    /** The hash read from each playlist's cover file, once per `art_url` (it carries the time it was written). */
    private val coverCache = java.util.concurrent.ConcurrentHashMap<Long, Pair<String, LocalCover>>()

    /** This phone's cover files for playlist [id]: `<id>.jpg` (the picker's) or `<id>-<stamp>.jpg` (the mirror's, one per write). */
    private fun coverNames(id: Long) = com.stash.core.data.db.PlaylistCoverFiles.namesOf(id)

    /** The cover file [url] (a playlist's `art_url`) names when it is one of this phone's own for playlist [id], else null. */
    private fun ownFile(dir: java.io.File, id: Long, url: String?): java.io.File? {
        if (url == null || !url.startsWith("file://")) return null
        val f = java.io.File(url.substringBefore('?').removePrefix("file://"))
        return f.takeIf { it.parentFile?.absolutePath == dir.absolutePath && coverNames(id).matches(it.name) }
    }

    override suspend fun cover(localId: Long): LocalCover? = io {
        val p = database.playlistDao().getById(localId)?.takeIf { it.isActive } ?: return@io null
        coverOf(localId, p.artUrl)
    }

    private fun coverOf(id: Long, url: String?): LocalCover {
        if (url.isNullOrBlank()) return LocalCover.None
        coverCache[id]?.takeIf { it.first == url }?.let { return it.second }
        val v = readCover(id, url)
        if (coverCache.size >= CACHE_MAX) coverCache.clear()
        coverCache[id] = url to v
        return v
    }

    /** Only this phone's own cover file counts (a service's picture is [LocalCover.Other]); a file that can't be read counts as one too. */
    private fun readCover(id: Long, url: String): LocalCover {
        val dir = coverDir ?: return LocalCover.Other
        val file = ownFile(dir, id, url) ?: return LocalCover.Other
        val bytes = try {
            file.takeIf { it.isFile && it.length() <= MirrorCovers.MAX_COVER_BYTES }?.readBytes()
        } catch (e: java.io.IOException) {
            null
        } ?: return LocalCover.Other
        val size = MirrorCovers.jpegSize(bytes) ?: return LocalCover.Other
        return LocalCover.Jpeg(Base64Url.encode(SyncCrypto.sha256(bytes)), size.w, size.h, bytes.size)
    }

    override suspend fun coverBytes(localId: Long): ByteArray? = io {
        val dir = coverDir ?: return@io null
        val url = database.playlistDao().getById(localId)?.artUrl
        val file = ownFile(dir, localId, url) ?: return@io null
        try {
            file.takeIf { it.isFile && it.length() <= MirrorCovers.MAX_COVER_BYTES }?.readBytes()
        } catch (e: java.io.IOException) {
            null
        }
    }

    /**
     * Writes the cover to a file of its own (never over the one the picker writes in place, nor one a run is reading), then swaps
     * `art_url` to it in one transaction only if the playlist's cover is still [expect], what the run decided on. Otherwise the new
     * file is dropped and false answered: the next run decides again.
     */
    override suspend fun setCover(localId: Long, jpeg: ByteArray?, expect: LocalCover): Boolean = io {
        val dir = coverDir ?: return@io false
        val playlists = database.playlistDao()
        var staged: java.io.File? = null
        if (jpeg != null) {
            dir.mkdirs()
            val name = com.stash.core.data.db.PlaylistCoverFiles.uniqueName(localId)
            val file = java.io.File(dir, name)
            val tmp = java.io.File(dir, "$name.tmp")
            try {
                // Flushed to disk before the rename: a power cut leaves the old file or the whole new one, never half of it.
                java.io.FileOutputStream(tmp).use { out ->
                    out.write(jpeg)
                    out.fd.sync()
                }
                java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                runCatching { tmp.delete() }
                runCatching { file.delete() }
                throw e
            }
            staged = file
        }
        val newFile = staged
        var replaced: java.io.File? = null
        val done = try {
            database.withTransaction {
                val p = playlists.getById(localId)?.takeIf { it.isActive } ?: return@withTransaction false
                if (coverOf(localId, p.artUrl) != expect) return@withTransaction false
                val old = ownFile(dir, localId, p.artUrl)
                if (newFile != null) {
                    playlists.updateArtUrl(localId, "file://${newFile.absolutePath}?v=${now()}")
                    replaced = old
                } else if (old != null) {
                    // Only a cover of this phone's own making goes: a service's picture stays whatever the space says.
                    playlists.updateArtUrl(localId, null)
                    replaced = old
                }
                true
            }
        } catch (e: Exception) {
            runCatching { staged?.delete() }
            throw e
        }
        if (!done) runCatching { staged?.delete() }
        else replaced?.let { runCatching { it.delete() } } // nobody names the old file now
        coverCache.remove(localId)
        done
    }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

    companion object {
        private const val TAG = "WebLinkMirror"
        private const val BATCH = 500

        /** How old a browser's play may be and still go to YouTube Music history (owner's decision 3, 2026-11-01). */
        const val HISTORY_WINDOW_MS = 60 * 60 * 1_000L

        /** A playlist made from the mirror (spec §4.3); Library shows every `custom_%` playlist. */
        const val SOURCE_PREFIX = "custom_sync_"

        /** What [MirrorDao.releaseMirrored] makes of such a key. No other key has 16 hex digits and a mirror id. */
        private val RELEASED = Regex("^custom_[0-9a-f]{16}_(m_[A-Za-z0-9]{16})$")

        /** The mirror id the playlist with this source id was made here for before a first merge began, else null. */
        internal fun releasedFrom(sourceId: String): String? = RELEASED.find(sourceId)?.groupValues?.get(1)

        /** Under `filesDir`: where the cover picker keeps a playlist's cover (`PlaylistImageHelper`). */
        const val COVER_DIR = "playlist_covers"

        private const val CACHE_MAX = 2_000

        /** Service-synced playlists mirror phone → web only and are read-only on the web (spec §2.4). */
        fun isSynced(p: PlaylistEntity): Boolean =
            (p.source == MusicSource.SPOTIFY || p.source == MusicSource.YOUTUBE || p.source == MusicSource.SOUNDCLOUD) &&
                !p.sourceId.startsWith("custom_") && !p.sourceId.startsWith("share:")

        fun nameOf(name: String) = name.trim().ifEmpty { "Playlist" }.let { com.stash.core.data.weblink.merge.FirstMerge.cutUnits(it, MirrorWire.NAME_MAX) }

        /**
         * The rows a version from elsewhere names ([tracks]: this library's rows, in its order) with the rows here the mirror
         * doesn't carry kept ([rows]: the playlist now, in the order shown, each row and whether the mirror carries it). Each
         * kept row goes right after the row it followed when that row is still in, else after the nearest one before it that
         * is, else first. A row the version names itself goes where the version puts it. No row twice (one per song here).
         */
        internal fun keepHeld(tracks: List<Long>, rows: List<Pair<Long, Boolean>>): List<Long> {
            if (rows.all { it.second }) return tracks
            val firstAt = HashMap<Long, Int>()
            tracks.forEachIndexed { i, t -> firstAt.putIfAbsent(t, i) }
            // after[0]: first; after[i + 1]: right after tracks[i].
            val after = List(tracks.size + 1) { ArrayList<Long>() }
            var slot = 0
            for ((t, carried) in rows) {
                val at = firstAt[t]
                when {
                    at != null -> slot = at + 1
                    !carried -> after[slot] += t
                }
            }
            val out = ArrayList<Long>(tracks.size + rows.size)
            out += after[0]
            tracks.forEachIndexed { i, t ->
                out += t
                out += after[i + 1]
            }
            return out
        }

        /**
         * A library row as a wire song, by the one rule the handoff and a browser playing this phone's queue use too
         * ([WebSongs.songOf]): `phoneOnly` when the web can't play it (SoundCloud, a cloud song, a file with no ids). Null without a
         * title or an artist.
         */
        fun songOf(row: MirrorDao.MirrorSong): WireSong? = WebSongs.songOf(row.toTrack())
    }
}

/** Track id → the song a loosely matched row stands for in the mirror (review R-S3). */
interface AliasStore {
    fun get(trackId: Long): WireSong?
    fun put(entries: Map<Long, WireSong>)
    fun keys(): List<Long>
    fun remove(ids: Collection<Long>)
    fun clear()
}

internal class MemoryAliasStore : AliasStore {
    private val map = HashMap<Long, WireSong>()
    override fun get(trackId: Long) = map[trackId]
    override fun put(entries: Map<Long, WireSong>) = map.putAll(entries)
    override fun keys() = map.keys.toList()
    override fun remove(ids: Collection<Long>) { ids.forEach { map.remove(it) } }
    override fun clear() = map.clear()
}

/** Kept with the mirror's other small state (excluded from backups and transfers), as one JSON object of wire songs. */
internal class PrefsAliasStore(private val prefs: android.content.SharedPreferences) : AliasStore {
    private val lock = Any()
    private var cache: HashMap<Long, WireSong>? = null

    private fun all(): HashMap<Long, WireSong> = cache ?: HashMap<Long, WireSong>().also { m ->
        val text = prefs.getString(KEY, null)
        if (text != null) {
            runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject }.getOrNull()?.forEach { (k, v) ->
                val id = k.toLongOrNull() ?: return@forEach
                com.stash.core.data.weblink.handoff.HandoffWire.readSong(v)?.let { m[id] = it }
            }
        }
        cache = m
    }

    override fun get(trackId: Long): WireSong? = synchronized(lock) { all()[trackId] }

    override fun put(entries: Map<Long, WireSong>) = synchronized(lock) {
        all().putAll(entries)
        write()
    }

    override fun keys(): List<Long> = synchronized(lock) { all().keys.toList() }

    override fun remove(ids: Collection<Long>) = synchronized(lock) {
        val m = all()
        if (ids.count { m.remove(it) != null } > 0) write()
    }

    private fun write() {
        val m = all()
        val json = kotlinx.serialization.json.JsonObject(m.entries.associate { (k, v) -> k.toString() to com.stash.core.data.weblink.handoff.HandoffWire.songJson(v) })
        // Written through before the run saves its record: a process death in between must not leave a record that reads an
        // aliased row under its own words (last look L-N3). Every caller runs on IO.
        prefs.edit().putString(KEY, json.toString()).commit()
    }

    override fun clear() = synchronized(lock) {
        cache = HashMap()
        prefs.edit().remove(KEY).commit()
        Unit
    }

    private companion object {
        const val KEY = "aliases"
    }
}
