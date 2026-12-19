package com.stash.core.data.repository

import com.stash.core.data.db.dao.LibraryTrackRow
import com.stash.core.data.mapper.toDomain
import com.stash.core.model.Track
import java.lang.ref.WeakReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen

/**
 * The Library's Songs list, read so that a very large library never needs room for a second copy.
 *
 * The list is re-read after every write to `tracks`, and a counted listen is one. Built from
 * scratch each time, a 66,000-song library had its old list, its new list and the rows it was
 * read into in memory together, which is more than some phones allow an app. Here a read:
 *  - takes the songs' [ids] first and their [rows] [PAGE] at a time, so the rows of one page at
 *    most are held;
 *  - keeps the [Track] already on screen when the song hasn't changed, so a listen makes one new
 *    song and not 66,000;
 *  - holds the words many songs share (artist, album, cover) once.
 *
 * A song written while the pages are being read shows its old or its new self, never both: the
 * write itself starts another read.
 */
internal class LibrarySongs(
    private val ids: () -> Flow<List<Long>>,
    private val rows: suspend (List<Long>) -> List<LibraryTrackRow>,
) {
    /** The last list read, while someone still shows it. Weak: this class must not keep a closed library. */
    @Volatile private var last = WeakReference<List<Track>>(null)

    fun songs(): Flow<List<Track>> = ids()
        // The ids are read in one transaction, which is what fixed #380. This stays as the last
        // resort for a vendor SQLite's CursorWindow surprises; 3 attempts, so that another failure
        // doesn't loop forever.
        .retryWhen { cause, attempt ->
            cause is IllegalStateException && cause.message?.contains("CursorWindow") == true && attempt < 3
        }
        .map(::read)
        // A reader slower than the writes wants the newest list, not a queue of them.
        .conflate()
        .flowOn(Dispatchers.Default)

    private suspend fun read(ids: List<Long>): List<Track> {
        val before = last.get().orEmpty()
        val known = HashMap<Long, Track>(before.size * 2)
        before.forEach { known[it.id] = it }
        val shared = HashMap<String, String>()
        fun share(text: String): String = shared.getOrPut(text) { text }

        val songs = ArrayList<Track>(ids.size)
        for (page in ids.chunked(PAGE)) {
            val byId = rows(page).associateBy { it.id }
            for (id in page) {
                val song = byId[id]?.toDomain() ?: continue // deleted since the ids were read
                val old = known[id]
                songs += if (old == song) old else song.copy(
                    artist = share(song.artist),
                    album = share(song.album),
                    albumArtist = share(song.albumArtist),
                    fileFormat = share(song.fileFormat),
                    albumArtUrl = song.albumArtUrl?.let(::share),
                    albumArtPath = song.albumArtPath?.let(::share),
                )
            }
        }
        last = WeakReference(songs)
        return songs
    }

    private companion object {
        /** Well under SQLite's 999 values per statement, and small enough for one CursorWindow. */
        const val PAGE = 500
    }
}
