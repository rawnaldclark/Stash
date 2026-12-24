package com.stash.core.data.weblibrary

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.room.withTransaction
import com.stash.core.common.TrackCanonical
import com.stash.core.data.blocklist.BlocklistKey
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.listening.ListeningDay
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.share.ShareResult
import com.stash.core.data.share.SharedMixRepository
import com.stash.core.data.social.stash.StashLikedPlaylistRepository
import com.stash.core.data.weblink.handoff.HandoffSongMatcher
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import com.stash.core.model.weblink.SongKey
import com.stash.core.model.weblink.SongRef
import com.stash.core.data.weblink.merge.matchOccurrences
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One playlist of a file or a send as the import picker lists it. */
data class ImportPlaylistChoice(val id: String, val name: String, val songs: Int, val sharedMix: Boolean)

/** What the import picker shows ("This file has 1,204 likes, 5,000 plays and 14 playlists"). */
data class ImportSummary(val likes: Int, val plays: Int, val playlists: List<ImportPlaylistChoice>) {
    companion object {
        fun of(c: WebLibraryContent) = ImportSummary(
            likes = c.likes.size,
            plays = c.history.size,
            playlists = c.playlists.map { ImportPlaylistChoice(it.id, it.name, it.items.size, it.follow != null) },
        )
    }
}

/** What an import added, and what was already here ("skipped"). */
data class WebLibraryImportResult(
    val likesAdded: Int = 0,
    val likesSkipped: Int = 0,
    val playlistsAdded: Int = 0,
    /** Playlists already here that gained songs. */
    val playlistsUpdated: Int = 0,
    /** Playlists already here (or followed mixes) left as they were. */
    val playlistsSkipped: Int = 0,
    val songsAdded: Int = 0,
    val playsAdded: Int = 0,
    val playsSkipped: Int = 0,
)

/**
 * "Import from Stash on the web" and a received send (link-sync spec §2.3, §9): merges a `stash-web-library` v1 file into this
 * library, adding and never removing or reordering ([WebLibraryMergePlanner] decides, this writes):
 * - songs are matched by identity (ISRC, then the YouTube and Spotify ids, then the same words with `sameSong`, else a new
 *   stream-only row: [HandoffSongMatcher], as a handoff does); songs this phone blocked are left out;
 * - likes become Stash likes at their own time, never sent on to Spotify or YouTube Music;
 * - a playlist is merged by its id: an `app-<n>` id (this phone's own export coming back) into playlist n when it is still
 *   called the same, else into the `custom_web_<id>` playlist an earlier import made; a new one becomes `custom_web_<id>`;
 *   a followed shared mix is followed here too (copied when the share service can't be reached);
 * - plays go into History marked as from another device ([ListeningEventEntity.originDevice]), already "scrobbled", so they
 *   never feed Stash Mixes, play counts, auto-save or a scrobble destination (spec §7.2).
 * Settings in the file are never read.
 */
@Singleton
class WebLibraryImporter internal constructor(
    private val context: Context,
    private val database: StashDatabase,
    private val matcher: HandoffSongMatcher,
    private val liked: StashLikedPlaylistRepository,
    private val musicRepository: MusicRepository,
    /** Follows the shared mix with that id here; false when it can't be fetched. */
    private val followMix: suspend (String) -> Boolean,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        database: StashDatabase,
        matcher: HandoffSongMatcher,
        liked: StashLikedPlaylistRepository,
        musicRepository: MusicRepository,
        sharedMixes: SharedMixRepository,
    ) : this(context, database, matcher, liked, musicRepository, { id ->
        when (val r = sharedMixes.fetch(id)) {
            is ShareResult.Ok -> {
                sharedMixes.follow(r.value)
                true
            }
            else -> false
        }
    })

    /** One import at a time: two at once would both see a playlist as new and make it twice. */
    private val lock = Mutex()

    /** Reads the file at [uri] (the system file picker's document). */
    suspend fun read(uri: Uri): Result<WebLibraryContent> = withContext(Dispatchers.IO) {
        try {
            val stream = context.contentResolver.openInputStream(uri) ?: throw WebLibraryReadException(WebLibraryReader.NOT_A_BACKUP)
            Result.success(stream.use { WebLibraryReader.read(it, System.currentTimeMillis()) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: WebLibraryReadException) {
            Result.failure(e)
        } catch (e: Exception) {
            Log.w(TAG, "can't read the file: ${e.javaClass.simpleName}")
            Result.failure(WebLibraryReadException(WebLibraryReader.NOT_A_BACKUP))
        } catch (e: OutOfMemoryError) {
            // A huge or hostile file the listener picked: one failed import, never a crash (review B1).
            Log.w(TAG, "the file is too big to read here")
            Result.failure(WebLibraryReadException(WebLibraryReader.TOO_BIG))
        } catch (e: StackOverflowError) {
            Result.failure(WebLibraryReadException(WebLibraryReader.TOO_BIG))
        }
    }

    /**
     * Merges the [selection] of [content] into the library. [origin] marks the plays: the sending device's id for a send, or
     * [ORIGIN_FILE] for a file.
     */
    suspend fun import(content: WebLibraryContent, selection: ImportSelection, origin: String): WebLibraryImportResult =
        import(content, selection, origin, { sourceIdOf(it) }) { _, _ -> }

    /**
     * [import] with each new playlist's `source_id` from [idOf] (a Spotify export's playlists are `custom_spotify_…`, never
     * `custom_web_…`: [com.stash.core.data.record.SpotifyLibraryImport]), and [progress] told the songs matched so far of all
     * (the likes and the playlists' songs), a batch at a time. [progress] may throw to stop the import where it is (a
     * [CancellationException]: what was written stays, and importing again finishes it without doubling anything).
     */
    suspend fun import(
        content: WebLibraryContent,
        selection: ImportSelection,
        origin: String,
        idOf: (ImportedPlaylist) -> String,
        progress: (done: Int, total: Int) -> Unit,
    ): WebLibraryImportResult = withContext(Dispatchers.IO) {
        lock.withLock {
            val plan = WebLibraryMergePlanner.plan(content, selection, local(content, selection, idOf))
            val ticks = Ticks(plan.likes.size + plan.playlists.sumOf { songsToMatch(it) }, progress)
            ticks.add(0)
            var result = WebLibraryImportResult(likesSkipped = plan.likesSkipped, playsSkipped = plan.playsSkipped)
            result = importLikes(plan, result, ticks)
            for (action in plan.playlists) {
                val from = ticks.done
                result = importPlaylist(action, result, idOf, ticks)
                ticks.reach(from + songsToMatch(action))
            }
            result = importPlays(plan, origin, result)
            Log.i(TAG, "imported: $result")
            result
        }
    }

    /** How far an import is: the songs matched so far of all, told on as each batch lands (never past [total]). */
    private class Ticks(val total: Int, private val report: (Int, Int) -> Unit) {
        var done = 0
            private set

        fun add(n: Int) {
            done = minOf(total, done + n)
            report(done, total)
        }

        /** At least [mark] done (a playlist over, however many of its songs were matched). */
        fun reach(mark: Int) {
            if (mark > done) add(mark - done)
        }
    }

    /** The songs [action] matches: a new playlist's every song, one already here only those it lacks. */
    private fun songsToMatch(action: PlaylistAction): Int = when (action) {
        is PlaylistAction.Append -> action.songs.size
        is PlaylistAction.Skip -> 0
        is PlaylistAction.Create, is PlaylistAction.Follow -> action.playlist.items.size
    }

    // -------------------------------------------------------------------------------------------- what is here

    private suspend fun local(content: WebLibraryContent, selection: ImportSelection, idOf: (ImportedPlaylist) -> String): LocalLibrary {
        val dao = database.webLibraryExportDao()
        val likes = if (selection.likes && content.likes.isNotEmpty()) {
            dao.likes().map { SongRef(it.track.title, it.track.artist, it.track.isrc) }
        } else {
            emptyList()
        }
        val playKeys = if (selection.plays && content.history.isNotEmpty()) {
            dao.playKeysBetween(content.history.minOf { it.playedAt }, content.history.maxOf { it.playedAt })
                .mapTo(HashSet()) { WebLibraryMergePlanner.playKey(SongRef(it.title, it.artist, it.isrc), it.startedAt) }
        } else {
            emptySet()
        }
        val targets = HashMap<String, LocalPlaylist>()
        val followed = HashSet<String>()
        for (p in content.playlists) {
            if (!selection.includes(p.id)) continue
            val follow = p.follow
            if (follow != null) {
                if (database.sharedMixDao().byShareId(follow.id) != null) followed += follow.id
                continue
            }
            val id = targetOf(p, idOf) ?: continue
            targets[p.id] = LocalPlaylist(id, dao.playlistItems(id, WebLibraryFile.MAX_PLAYLIST_ITEMS).map { SongRef(it.track.title, it.track.artist, it.track.isrc) })
        }
        return LocalLibrary(likes, playKeys, targets, followed)
    }

    /** This phone's playlist an incoming one merges into, or null for a new one. */
    private suspend fun targetOf(p: ImportedPlaylist, idOf: (ImportedPlaylist) -> String): Long? {
        val playlists = database.playlistDao()
        // This phone's own export coming back: the same playlist when it still exists here under the same name. Another
        // phone's `app-42` is a different playlist that happens to share the number, so the name must agree too.
        // A playlist renamed here since the export is still that playlist (review S2): the name agrees, or at least half of the
        // incoming songs are already in it (by identity), so another phone's `app-42` with other songs isn't merged in.
        // The web player and the computer tell two phones' playlists with one number apart by when the second was made, as its
        // phone's file said (`app-42-1760000000000`). That says for sure whose it is, whatever it is called and holds by now.
        APP_ID.matchEntire(p.id)?.destructured?.let { (number, made) ->
            val own = number.toLongOrNull()?.let { playlists.getById(it) }?.takeIf { it.type == PlaylistType.CUSTOM && it.isActive }
            when {
                own == null -> Unit
                made.isNotEmpty() -> if (own.dateAdded.toEpochMilli().toString() == made) return own.id
                SongKey.fold(own.name) == SongKey.fold(p.name) -> return own.id
                p.items.isNotEmpty() -> {
                    val here = database.webLibraryExportDao().playlistItems(own.id, WebLibraryFile.MAX_PLAYLIST_ITEMS)
                        .map { SongRef(it.track.title, it.track.artist, it.track.isrc) }
                    val shared = matchOccurrences(here, p.items).count { it >= 0 }
                    if (shared * 2 >= p.items.size) return own.id
                }
            }
        }
        return playlists.findBySourceId(idOf(p))?.takeIf { it.isActive }?.id
    }

    // -------------------------------------------------------------------------------------------- writing

    /** The matched rows of [songs], null for one that can't be held here or that this phone blocked. [ticks]: told each batch. */
    private suspend fun rows(songs: List<WireSong>, ticks: Ticks? = null): List<TrackEntity?> {
        val blocklist = database.trackBlocklistDao()
        // A song this phone blocked is left out before it is matched. Blocking deleted its row, so matching it would make a new
        // one, stored under its strict words because its usual key is blocked (canonicalWordsForSave), and the check on the
        // row below would then miss it (`queen|don t stop me now` is not `queen|don't stop me now`), and leave a row behind
        // A song whose loose words are blank ("(Intro)") is checked by its ids alone: its words' key ("x|") would name every
        // title by that artist that is only brackets, so blocking one "(Intro)" would drop every "[Outro]" too
        val wanted = songs.map { s ->
            val title = TrackCanonical.title(s.title)
            val artist = TrackCanonical.artist(s.artist)
            val spotifyUri = s.spotifyId?.let { id -> "spotify:track:$id" }
            val blocked = if (TrackCanonical.isBlankKey(title, artist)) {
                blocklist.isIdBlocked(spotifyUri, s.youtubeId)
            } else {
                blocklist.isBlocked(BlocklistKey.fromStoredCanonicals(artist, title), spotifyUri, s.youtubeId)
            }
            s.takeUnless { blocked }
        }
        return matcher.matchAll(wanted, onBatch = { ticks?.add(it) }).map { t ->
            // The row it matched may be blocked under its own words or ids
            t?.takeUnless { blocklist.isBlocked("${it.canonicalArtist}|${it.canonicalTitle}", it.spotifyUri, it.youtubeId) }
        }
    }

    private suspend fun importLikes(plan: MergePlan, r: WebLibraryImportResult, ticks: Ticks): WebLibraryImportResult {
        if (plan.likes.isEmpty()) return r
        val rows = rows(plan.likes.map { it.song }, ticks)
        val pairs = plan.likes.indices.mapNotNull { i -> rows[i]?.let { it.id to plan.likes[i].likedAt } }
        // In transactions of [LIKES_BATCH]: one commit (and one library invalidation) per batch, not two writes per like (review S1).
        var added = 0
        try {
            for (chunk in pairs.chunked(LIKES_BATCH)) added += database.withTransaction { liked.addAllFrom(chunk, recount = false) }
        } finally {
            liked.recount() // also after a batch that failed: the batches before it are in (review N20)
        }
        return r.copy(likesAdded = added, likesSkipped = r.likesSkipped + plan.likes.size - added)
    }

    private suspend fun importPlaylist(action: PlaylistAction, r: WebLibraryImportResult, idOf: (ImportedPlaylist) -> String, ticks: Ticks): WebLibraryImportResult = try {
        when (action) {
            is PlaylistAction.Skip -> r.copy(playlistsSkipped = r.playlistsSkipped + 1)
            is PlaylistAction.Append -> {
                val n = append(action.localId, action.songs, ticks)
                if (n == 0) r.copy(playlistsSkipped = r.playlistsSkipped + 1) else r.copy(playlistsUpdated = r.playlistsUpdated + 1, songsAdded = r.songsAdded + n)
            }
            is PlaylistAction.Create -> create(action.playlist, r, idOf, ticks)
            is PlaylistAction.Follow -> {
                val follow = action.playlist.follow!!
                if (followMix(follow.id)) r.copy(playlistsAdded = r.playlistsAdded + 1) else create(action.playlist, r, idOf, ticks)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // One playlist that can't be written doesn't stop the others.
        Log.w(TAG, "playlist not imported: ${e.javaClass.simpleName}")
        r
    }

    /**
     * A new CUSTOM playlist ([idOf]: `custom_web_<id>` for a web library) with [p]'s songs (or, when one was made meanwhile, the
     * songs it lacks).
     */
    private suspend fun create(p: ImportedPlaylist, r: WebLibraryImportResult, idOf: (ImportedPlaylist) -> String, ticks: Ticks): WebLibraryImportResult {
        val sourceId = idOf(p)
        val existing = database.playlistDao().findBySourceId(sourceId)
        if (existing != null) {
            val n = append(existing.id, p.items, ticks)
            return r.copy(playlistsUpdated = r.playlistsUpdated + (if (n > 0) 1 else 0), playlistsSkipped = r.playlistsSkipped + (if (n > 0) 0 else 1), songsAdded = r.songsAdded + n)
        }
        val ids = rows(p.items, ticks).mapNotNull { it?.id }.distinct()
        val playlists = database.playlistDao()
        val playlistId = database.withTransaction {
            val id = playlists.ensurePlaylist(
                PlaylistEntity(
                    name = p.name,
                    source = MusicSource.BOTH,
                    sourceId = sourceId,
                    type = PlaylistType.CUSTOM,
                    isActive = true,
                    syncEnabled = true,
                ),
            )
            val now = Instant.now()
            ids.forEachIndexed { i, trackId ->
                playlists.insertCrossRef(PlaylistTrackCrossRef(playlistId = id, trackId = trackId, position = i, addedAt = now, locallyAdded = true))
            }
            id
        }
        playlists.updateTrackCount(playlistId, database.trackDao().getByPlaylist(playlistId, includeStreamable = true).first().size)
        return r.copy(playlistsAdded = r.playlistsAdded + 1, songsAdded = r.songsAdded + ids.size)
    }

    /** Adds the songs of [songs] that [playlistId] doesn't already hold (by row), at the end. Returns how many. */
    private suspend fun append(playlistId: Long, songs: List<WireSong>, ticks: Ticks? = null): Int {
        if (songs.isEmpty()) return 0
        val have = database.playlistDao().getCrossRefsForPlaylist(playlistId).filter { it.removedAt == null }.mapTo(HashSet()) { it.trackId }
        val ids = rows(songs, ticks).mapNotNull { it?.id }.filter { have.add(it) }
        if (ids.isNotEmpty()) musicRepository.addTracksToPlaylist(ids, playlistId)
        return ids.size
    }

    private suspend fun importPlays(plan: MergePlan, origin: String, r: WebLibraryImportResult): WebLibraryImportResult {
        if (plan.plays.isEmpty()) return r
        val rows = rows(plan.plays.map { it.song })
        val events = database.listeningEventDao()
        var added = 0
        database.withTransaction {
            plan.plays.forEachIndexed { i, play ->
                val t = rows[i] ?: return@forEachIndexed
                // Already counted ("scrobbled") everywhere: a play from another device is never submitted from here.
                // Its day is read in this phone's zone: the file doesn't say where it was heard.
                val stamp = ListeningDay.localStamp(play.playedAt)
                events.insert(
                    ListeningEventEntity(
                        trackId = t.id, startedAt = play.playedAt, scrobbled = true, ytScrobbled = true, originDevice = origin,
                        localDay = stamp.day, localMinute = stamp.minute,
                    ),
                )
                added++
            }
        }
        return r.copy(playsAdded = added, playsSkipped = r.playsSkipped + plan.plays.size - added)
    }

    companion object {
        private const val TAG = "WebLibraryImport"
        private const val LIKES_BATCH = 500

        /** The `origin_device` of plays imported from a file. */
        const val ORIGIN_FILE = "file"

        private val APP_ID = Regex("^app-(\\d{1,18})(?:-(\\d+))?$")

        /** The playlist an imported one becomes: CUSTOM, shown by Library like every `custom_%` playlist. */
        fun sourceIdOf(p: ImportedPlaylist) = WEB_SOURCE_PREFIX + p.id

        /** The `source_id` prefix of a playlist made from a web library file or send. */
        const val WEB_SOURCE_PREFIX = "custom_web_"
    }
}
