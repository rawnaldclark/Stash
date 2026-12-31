package com.stash.core.data.madeforyou

import android.content.Context
import com.stash.core.common.TrackCanonical
import com.stash.core.data.db.LibrarySwaps
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.model.Track
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One song of a saved playlist, with the line that says why it is there. */
@Serializable
data class SavedPick(
    val title: String,
    val artist: String,
    val why: String = "",
    val isNew: Boolean = false,
    val trackId: Long? = null,
    val art: String? = null,
)

/**
 * What a playlist saved from "Made for you" was made from, kept so it can be opened and changed again: the note on
 * why, each song's reason, and what was asked for. The playlist itself (its songs, its cover) is an ordinary row in
 * the library; this is only what the library has no column for.
 */
@Serializable
data class SavedPlaylist(
    val playlistId: Long,
    val name: String,
    val note: String = "",
    val ask: String = "",
    val lean: List<String> = emptyList(),
    /** The artists left out of it; a change leaves them out too. */
    val avoid: List<String> = emptyList(),
    val count: Int = Brief.DEFAULT_COUNT,
    val balance: String = "blend",
    val picks: List<SavedPick> = emptyList(),
    /** One of the free playlists, made by the smaller model. */
    val free: Boolean = false,
    /**
     * Made since the listener's cloud songs are left out of what is sent. An older one's songs and note may come from
     * them, so with cloud songs in the library it is not sent along with the next request.
     */
    val withoutCloud: Boolean = false,
    /** Songs already looked up for it and not in it: what a song is swapped for, without asking anyone. */
    val spares: List<SavedPick> = emptyList(),
)

/**
 * This playlist with the songs that are in it now: [tracks], as the library has them, in its order. Each keeps what is
 * known of it (its reason, whether it was new); one put in from elsewhere (Save to Playlist, another device) comes in as
 * the listener's own, and one taken out elsewhere is gone. With nothing read from the library, as it was kept.
 */
fun SavedPlaylist.withSongsOf(tracks: List<Track>): SavedPlaylist {
    if (tracks.isEmpty()) return this
    val ids = tracks.mapTo(HashSet()) { it.id }
    val byId = picks.filter { it.trackId in ids }.associateBy { it.trackId }
    // A song that was new had no row yet when it was kept, and a row can have been merged into another since.
    val rest = picks.filterTo(mutableListOf()) { it.trackId !in ids }
    return copy(
        picks = tracks.map { t ->
            val kept = byId[t.id] ?: rest.firstOrNull { sameWords(it.title, it.artist, t) }?.also(rest::remove)
            kept?.copy(trackId = t.id) ?: SavedPick(t.title, t.artist, trackId = t.id, art = t.cover())
        }.distinctBy { it.title.lowercase() + "|" + it.artist.lowercase() },
    )
}

/** Whether [track] is the song [title] by [artist], the same take of it: a live one is another song. */
internal fun sameWords(title: String, artist: String, track: Track): Boolean {
    if (title.equals(track.title, ignoreCase = true) && artist.equals(track.artist, ignoreCase = true)) return true
    val (t, a) = TrackCanonical.title(title) to TrackCanonical.artist(artist)
    return !TrackCanonical.isBlankKey(t, a) && t == TrackCanonical.title(track.title) && a == TrackCanonical.artist(track.artist) && TrackCanonical.sameTake(title, track.title)
}

internal fun Track.cover(): String? = albumArtPath?.takeIf(String::isNotBlank) ?: albumArtUrl

/**
 * Saved playlists' extras, one small JSON file each under the app's files. Losing a file loses nothing but the
 * reasons: the playlist still opens as a playlist.
 *
 * A file goes by its playlist's row id and holds its songs' row ids, and a restore gives both to others. So each library
 * has a folder of its own ([LibrarySwaps.nameFor]): from the old one's, another playlist would open under the wrong name and with
 * the wrong songs, and a change to it would put those in its place, here and on the account's other devices. [former] are the
 * folders of the libraries before this one.
 *
 * What is kept of a playlist goes when the playlist does ([forgetDeleted]). [playlists] are the ids of all there are.
 */
@Singleton
class SavedPlaylists(private val dir: File, private val playlists: Flow<List<Long>>, private val former: List<File> = emptyList()) {
    @Inject constructor(@ApplicationContext context: Context, library: PlaylistDao) : this(
        File(context.filesDir, LibrarySwaps.nameFor(context, DIR)),
        library.observeIds(),
        LibrarySwaps.formerNames(context, DIR).map { File(context.filesDir, it) },
    )

    private val json = Json { ignoreUnknownKeys = true }

    private companion object {
        const val DIR = "made_for_you"
        const val RECENT_PLAYLISTS = 6
        const val RECENT_SONGS = 150
    }

    suspend fun put(saved: SavedPlaylist) = withContext(Dispatchers.IO) {
        runCatching {
            former.forEach { it.deleteRecursively() }
            dir.mkdirs()
            val tmp = File(dir, "${saved.playlistId}.tmp")
            tmp.writeText(json.encodeToString(SavedPlaylist.serializer(), saved))
            if (!tmp.renameTo(file(saved.playlistId))) {
                file(saved.playlistId).delete()
                tmp.renameTo(file(saved.playlistId))
            }
        }
        Unit
    }

    suspend fun get(playlistId: Long): SavedPlaylist? = withContext(Dispatchers.IO) {
        runCatching { json.decodeFromString(SavedPlaylist.serializer(), file(playlistId).readText()) }.getOrNull()
    }

    /**
     * Deletes what is kept of playlists that are not in the library any more, whichever way they went: from their page or
     * Home, with Library's Remove or Delete, on another device, or before Stash looked. A file is written after its playlist
     * is in the library, and a playlist's number is never given to another, so a file without its playlist is of a deleted one.
     * Returns the playlists something is still kept of, or null when the library can't be read (nothing is deleted then).
     */
    suspend fun forgetDeleted(): Set<Long>? = withContext(Dispatchers.IO) {
        runCatching {
            // Listed before the library is read: what is saved from here on is left alone.
            val files = dir.listFiles().orEmpty().groupBy { it.name.substringBefore('.').toLongOrNull() }
            if (files.isEmpty()) return@runCatching emptySet<Long>()
            val there = playlists.first().toHashSet()
            files.filterKeys { it != null && it !in there }.values.flatten().forEach { it.delete() }
            files.keys.filterNotNullTo(HashSet()).apply { retainAll(there) }
        }.getOrNull()
    }

    /** [forgetDeleted] now, and each time a playlist comes or goes. Runs for as long as the app does. */
    suspend fun followLibrary() = playlists.distinctUntilChanged().collect { forgetDeleted() }

    /**
     * The songs of the playlists saved most lately, newest playlist first, without [except]: what a new playlist
     * should not be made of again. With [withoutCloud], only of playlists that are ([SavedPlaylist.withoutCloud]).
     */
    suspend fun recentSongs(except: Long? = null, playlists: Int = RECENT_PLAYLISTS, limit: Int = RECENT_SONGS, withoutCloud: Boolean = false): List<SavedPick> = withContext(Dispatchers.IO) {
        runCatching {
            recent(except, playlists, withoutCloud).flatMap { it.picks }.distinctBy { it.title.lowercase() + "|" + it.artist.lowercase() }.take(limit)
        }.getOrDefault(emptyList())
    }

    /** The notes on the playlists saved most lately, each after its playlist's name, newest first. */
    suspend fun recentNotes(playlists: Int = RECENT_PLAYLISTS, withoutCloud: Boolean = false): List<String> = withContext(Dispatchers.IO) {
        runCatching { recent(null, playlists, withoutCloud).filter { it.note.isNotBlank() }.map { "${it.name}: ${it.note}" } }.getOrDefault(emptyList())
    }

    /** Never of a deleted playlist: this is sent with the next request. */
    private suspend fun recent(except: Long?, count: Int, withoutCloud: Boolean): List<SavedPlaylist> {
        val there = forgetDeleted() ?: return emptyList()
        return dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().sortedByDescending { it.lastModified() }
            .mapNotNull { f -> runCatching { json.decodeFromString(SavedPlaylist.serializer(), f.readText()) }.getOrNull() }
            .filter { it.playlistId in there && it.playlistId != except && (it.withoutCloud || !withoutCloud) }.take(count)
    }

    private fun file(playlistId: Long) = File(dir, "$playlistId.json")
}
