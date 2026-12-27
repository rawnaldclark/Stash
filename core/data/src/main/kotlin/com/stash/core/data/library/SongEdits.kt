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
    /** An edit went into the song's file as well, so putting the original back writes the file again. */
    val inFile: Boolean = false,
)

/**
 * The songs whose title, artist, album or cover the listener changed (Edit details), by track id.
 *
 * The new words are in the song's row, where every screen reads them. What the row can't say is kept here: that they are the
 * listener's own (so nothing Stash finds goes over them: [com.stash.data.download.files.SongEditor] names who asks), and
 * what was there before (so it can be put back). `canonical_title` and `canonical_artist` stay the song's first ones: they are
 * how a sync, a search or a like finds it.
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
    val ids: Flow<Set<Long>> = prefs.map { p -> p.asMap().keys.mapNotNullTo(HashSet()) { it.name.idAfter(EDIT) } }.distinctUntilChanged()

    suspend fun of(trackId: Long): SongEdit? = prefs.first()[editKey(trackId)]?.let(::decoded)

    suspend fun put(trackId: Long, edit: SongEdit) {
        store.edit { it[editKey(trackId)] = Json.encodeToString(edit) }
    }

    suspend fun remove(trackId: Long) {
        store.edit { it.remove(editKey(trackId)) }
    }

    /** The covers edited songs had before: kept on the phone though no row records them. */
    suspend fun firstCovers(): Set<String> = prefs.first().asMap().entries
        .mapNotNullTo(HashSet()) { (key, value) -> key.name.idAfter(EDIT)?.let { decoded(value as String)?.artPath } }

    /** Forgets songs the library no longer has. */
    suspend fun forgetGone(trackDao: TrackDao) {
        val known = prefs.first().asMap().keys.mapNotNullTo(HashSet()) { it.name.idAfter(EDIT) ?: it.name.idAfter(FILE) }
        if (known.isEmpty()) return
        val here = known.chunked(500).flatMapTo(HashSet()) { trackDao.idsAmong(it) }
        val gone = known - here
        if (gone.isNotEmpty()) store.edit { p -> gone.forEach { p.remove(editKey(it)); p.remove(fileKey(it)) } }
    }

    // ── Files still to be written ──

    /** Song [trackId]'s file is to say what its row says; [cover]: and carry its cover. */
    suspend fun oweFile(trackId: Long, cover: Boolean) {
        store.edit { p -> if (cover || p[fileKey(trackId)] == null) p[fileKey(trackId)] = if (cover) WITH_COVER else WORDS }
    }

    suspend fun filePaid(trackId: Long) {
        store.edit { it.remove(fileKey(trackId)) }
    }

    /** The songs whose files are still to be written, and whether their cover goes in too. */
    suspend fun owedFiles(): Map<Long, Boolean> = prefs.first().asMap().entries
        .mapNotNull { (key, value) -> key.name.idAfter(FILE)?.let { it to (value == WITH_COVER) } }.sortedBy { it.first }.toMap()

    private fun decoded(json: String): SongEdit? = runCatching { READ.decodeFromString<SongEdit>(json) }.getOrNull()

    companion object {
        const val DATASTORE_NAME = "song_edits"
        private const val EDIT = "song_"
        private const val FILE = "file_"
        private const val WITH_COVER = "cover"
        private const val WORDS = "words"
        private val READ = Json { ignoreUnknownKeys = true }

        private fun editKey(trackId: Long) = stringPreferencesKey("$EDIT$trackId")
        private fun fileKey(trackId: Long) = stringPreferencesKey("$FILE$trackId")
        private fun String.idAfter(prefix: String): Long? = if (startsWith(prefix)) removePrefix(prefix).toLongOrNull() else null
    }
}
