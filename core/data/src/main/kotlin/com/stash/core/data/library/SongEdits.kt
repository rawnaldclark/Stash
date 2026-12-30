package com.stash.core.data.library

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.data.db.LibraryBoundStore
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.lastfm.LastFmLookupRules
import com.stash.core.model.Track
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private val Context.songEditsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = SongEdits.DATASTORE_NAME,
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** The names a song's file carries in its tags; blank where it has none. */
@Serializable
data class FileWords(val title: String = "", val artist: String = "", val album: String = "", val albumArtist: String = "")

/** What a song the listener edited was before its first edit, and what else the edit changed. */
@Serializable
data class SongEdit(
    val title: String,
    val artist: String,
    val album: String,
    val albumArtist: String,
    /** The cover file its row recorded then, null for none. */
    val artPath: String? = null,
    /** The cover file the listener chose; null while the cover is the song's own. */
    val cover: String? = null,
    /** The song's file is to say what the listener chose, too: the one it has, and one downloaded later. */
    val inFile: Boolean = false,
    /** Its title, artist or album is another than the first; false when only the cover was chosen. */
    val named: Boolean = true,
    /** What the file itself said before an edit went into it: a catalog's names, or an album the library doesn't know. */
    val fileWords: FileWords? = null,
    /** What it said right after; null while no edit has gone into it. A file that says something else is another one by now. */
    val written: FileWords? = null,
    /** The chosen cover is in the file. */
    val coverInFile: Boolean = false,
) {
    /** Its first names say which song it is: not a file's name, and not "Unknown Artist". */
    private val sayWhichSong: Boolean get() = named && !LastFmLookupRules.isUnlookable(artist, title)

    /**
     * [row] with the names it came with. As it is when only its cover was chosen, and when it came with none worth the name (a
     * recording from the phone): the listener's are the only ones that say which song it is.
     */
    internal fun firstNamesOn(row: TrackEntity): TrackEntity =
        if (sayWhichSong) row.copy(title = title, artist = artist, album = album, albumArtist = albumArtist) else row

    internal fun firstNamesOn(track: Track): Track =
        if (sayWhichSong) track.copy(title = title, artist = artist, album = album, albumArtist = albumArtist) else track
}

/**
 * The names edited songs had at first, for the rules that tell songs apart by their names and get only a row
 * ([SameSongRule], [com.stash.core.data.library.duplicates.DuplicateRules]). A row's canonical words are its first ones, so
 * the title read beside them has to be the first one too: a sync that brings "Song (Live)" finds the row the listener
 * renamed. The app keeps it from [SongEdits] ([SongEdits.keepFirstNames]).
 */
object FirstNames {
    @Volatile
    private var edits: Map<Long, SongEdit> = emptyMap()

    /** What song [trackId] was called before the listener edited it; null when they didn't. */
    fun of(trackId: Long): SongEdit? = edits[trackId]

    /** [SongEdits.asItCame], for who can't wait for the store. */
    fun asItCame(track: Track): Track = edits[track.id]?.firstNamesOn(track) ?: track

    /** [row]'s title as it came. */
    fun titleOf(row: TrackEntity): String = edits[row.id]?.title ?: row.title

    /** [row]'s artist as it came. */
    fun artistOf(row: TrackEntity): String = edits[row.id]?.artist ?: row.artist

    @VisibleForTesting
    fun keep(edits: Map<Long, SongEdit>) {
        this.edits = edits
    }
}

/**
 * The songs whose title, artist, album or cover the listener changed (Edit details), by track id.
 *
 * The new words are in the song's row, where every screen reads them. What the row can't say is kept here: that they are the
 * listener's own (so nothing Stash finds goes over them: [com.stash.data.download.files.SongEditor] names who asks), and
 * what was there before (so it can be put back). `canonical_title` and `canonical_artist` stay the song's first ones: they are
 * how a sync, a search or a like finds it. Whoever looks the song itself up by its names, to play it, download it or like it
 * somewhere else, asks with the first ones too ([asItCame]), and so does what asks what is like it (radio, mixes) or what it
 * is (genres, a missing cover): an edit changes what a song is called, never which one it is. Who knows a song only by its
 * names finds it in [RenamedSongs]. What Stash tells others about a play stays in the listener's words: scrobbles, shared links.
 *
 * Its own small DataStore rather than a table: no schema change. It is about this library's row numbers, so it is bound to
 * it ([LibraryBoundStore]) and never part of a backup: after a restore the new names are there, the first ones aren't.
 */
@Singleton
class SongEdits @VisibleForTesting constructor(private val store: DataStore<Preferences>) {

    @Inject constructor(@ApplicationContext context: Context) : this(LibraryBoundStore(context.songEditsDataStore, context))

    /** Nothing edited where the file can't be read: a song then keeps its row's words, as any other. */
    private val prefs: Flow<Preferences> = store.data.catch { if (it is IOException) emit(emptyPreferences()) else throw it }

    /** Every edited song. */
    val all: Flow<Map<Long, SongEdit>> = prefs.map { p ->
        p.asMap().entries.mapNotNull { (key, value) -> key.name.idAfter(EDIT)?.let { id -> decoded(value as String)?.let { id to it } } }.toMap()
    }.distinctUntilChanged()

    /** Keeps [FirstNames], for as long as the app runs. */
    suspend fun keepFirstNames() = all.collect(FirstNames::keep)

    suspend fun of(trackId: Long): SongEdit? = prefs.first()[editKey(trackId)]?.let(::decoded)

    /** [row] with the names it had before the listener's: what a service knows the song by. */
    suspend fun asItCame(row: TrackEntity): TrackEntity = of(row.id)?.firstNamesOn(row) ?: row

    suspend fun asItCame(track: Track): Track = of(track.id)?.firstNamesOn(track) ?: track

    /**
     * What to call [row] when asking Last.fm or YouTube about it, the best first: the names it came with, then, for when those
     * find nothing, the listener's ("Song (Official Video)" by a channel, put right). Only [row] for a song nobody renamed.
     */
    suspend fun lookUpAs(row: TrackEntity): List<TrackEntity> = listOf(asItCame(row), row).distinctBy { it.artist to it.title }

    /** Song [trackId]'s edit becomes what [to] makes of it; the sheet and the file's writer each change their own part. */
    suspend fun change(trackId: Long, to: (SongEdit?) -> SongEdit?) {
        store.edit { p ->
            val was = p[editKey(trackId)]?.let(::decoded)
            val now = to(was)
            if (now == null) p.remove(editKey(trackId)) else if (now != was) p[editKey(trackId)] = Json.encodeToString(now)
        }
    }

    suspend fun put(trackId: Long, edit: SongEdit) = change(trackId) { edit }

    /**
     * Song [trackId] isn't an edited one any more. True when its file has to follow: what an edit put into it is kept
     * ([backOf]) until the file has its own names again ([filePaid]). An edit still waiting to go into the file never does.
     */
    suspend fun putBack(trackId: Long): Boolean {
        var owes = false
        store.edit { p ->
            val edit = p[editKey(trackId)]?.let(::decoded)
            p.remove(editKey(trackId))
            if (edit?.written != null) {
                p[backKey(trackId)] = Json.encodeToString(edit)
                p[fileKey(trackId)] = if (edit.coverInFile) WITH_COVER else WORDS
            } else if (p[backKey(trackId)] == null) {
                p.remove(fileKey(trackId))
            }
            owes = p[fileKey(trackId)] != null
        }
        return owes
    }

    /** The edit that was put back in the library while song [trackId]'s file still has it. */
    suspend fun backOf(trackId: Long): SongEdit? = prefs.first()[backKey(trackId)]?.let(::decoded)

    /** The covers edited songs had before: kept on the phone though no row records them. */
    suspend fun firstCovers(): Set<String> = prefs.first().asMap().entries
        .mapNotNullTo(HashSet()) { (key, value) -> key.name.idAfter(EDIT)?.let { decoded(value as String)?.artPath } }

    /** Forgets songs the library no longer has. */
    suspend fun forgetGone(trackDao: TrackDao) {
        val known = prefs.first().asMap().keys.mapNotNullTo(HashSet()) { it.name.idAfter(EDIT) ?: it.name.idAfter(FILE) ?: it.name.idAfter(BACK) }
        if (known.isEmpty()) return
        val here = known.chunked(500).flatMapTo(HashSet()) { trackDao.idsAmong(it) }
        val gone = known - here
        if (gone.isNotEmpty()) store.edit { p -> gone.forEach { p.remove(editKey(it)); p.remove(fileKey(it)); p.remove(backKey(it)) } }
    }

    // ── Files still to be written ──

    /** Song [trackId]'s file is to say what the listener chose; [cover]: and carry the song's cover. */
    suspend fun oweFile(trackId: Long, cover: Boolean) {
        store.edit { p -> if (cover || p[fileKey(trackId)] == null) p[fileKey(trackId)] = if (cover) WITH_COVER else WORDS }
    }

    suspend fun filePaid(trackId: Long) {
        store.edit { it.remove(fileKey(trackId)); it.remove(backKey(trackId)) }
    }

    /** The songs whose files are still to be written, and whether their cover goes in too. */
    suspend fun owedFiles(): Map<Long, Boolean> = prefs.first().asMap().entries
        .mapNotNull { (key, value) -> key.name.idAfter(FILE)?.let { it to (value == WITH_COVER) } }.sortedBy { it.first }.toMap()

    private fun decoded(json: String): SongEdit? = runCatching { READ.decodeFromString<SongEdit>(json) }.getOrNull()

    companion object {
        const val DATASTORE_NAME = "song_edits"
        private const val EDIT = "song_"
        private const val FILE = "file_"
        private const val BACK = "back_"
        private const val WITH_COVER = "cover"
        private const val WORDS = "words"
        private val READ = Json { ignoreUnknownKeys = true }

        private fun editKey(trackId: Long) = stringPreferencesKey("$EDIT$trackId")
        private fun fileKey(trackId: Long) = stringPreferencesKey("$FILE$trackId")
        private fun backKey(trackId: Long) = stringPreferencesKey("$BACK$trackId")
        private fun String.idAfter(prefix: String): Long? = if (startsWith(prefix)) removePrefix(prefix).toLongOrNull() else null
    }
}
