package com.stash.core.data.library

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.data.db.LibraryBoundStore
import com.stash.core.data.db.chunkedForBind
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.dao.getByIdOrMerged
import com.stash.core.data.db.entity.TrackAliasEntity
import com.stash.core.model.isScannedTrackId
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.songVolumesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = SongVolumeStore.DATASTORE_NAME,
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The volume the listener gave single songs ("This song" in the Sound sheet): whole dB by track id, a song without one
 * absent. By the song's row, so it stays through a new download, another source or a restart.
 *
 * **Two copies merged into one** ([com.stash.core.data.library.duplicates.TrackMerger]): the copy that stays keeps its own
 * volume; where it has none it takes the other's, so what the listener set on either is still heard.
 *
 * Its own small DataStore rather than a table: no schema change. It is about this library's row numbers, so it is bound to it
 * ([LibraryBoundStore]) and never part of a backup: a restored library starts without volumes.
 */
@Singleton
class SongVolumeStore @VisibleForTesting constructor(
    private val store: DataStore<Preferences>,
    private val trackDao: TrackDao,
) {
    @Inject constructor(@ApplicationContext context: Context, trackDao: TrackDao) :
        this(LibraryBoundStore(context.songVolumesDataStore, context), trackDao)

    /** Nothing where the file can't be read: every song then plays as it is. */
    private val kept: Flow<Map<Long, Int>> = store.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { p -> p.asMap().entries.mapNotNull { (key, db) -> idOf(key.name)?.let { it to db as Int } }.toMap() }

    /**
     * Every song with a volume, by each number a player may hold for it: its row's, the rows merged into it (a queue made
     * before the merge still has theirs), and the made-up one a stream of its video has where it was queued without a row.
     */
    val all: Flow<Map<Long, Int>> = combine(kept, trackDao.mergedAwayCount()) { volumes, _ -> volumes }
        .map(::byEveryNumber)
        .distinctUntilChanged()

    /** Song [trackId], a library row or an All Songs file, plays [db] louder (below 0: quieter) from now on; 0: as it is. */
    suspend fun set(trackId: Long, db: Int) {
        val id = if (isScannedTrackId(trackId)) trackId else trackDao.getByIdOrMerged(trackId)?.id ?: return
        store.edit { if (db == 0) it.remove(key(id)) else it[key(id)] = db }
    }

    /** Forgets songs the library no longer has. Once per start: a song that is gone for a moment comes back with its own. */
    suspend fun forgetGone() {
        val known = kept.first().keys.filterNot(::isScannedTrackId)
        if (known.isEmpty()) return
        val gone = known - trackDao.getByIds(known).mapTo(HashSet()) { it.id } - trackDao.mergedIntoAll(known).keys
        if (gone.isNotEmpty()) store.edit { p -> gone.forEach { p.remove(key(it)) } }
    }

    private suspend fun byEveryNumber(volumes: Map<Long, Int>): Map<Long, Int> {
        if (volumes.isEmpty()) return volumes
        val all = HashMap(volumes)
        val ids = volumes.keys.filterNot(::isScannedTrackId)
        val rows = trackDao.getByIds(ids).associateBy { it.id }.toMutableMap()

        val merged = trackDao.mergedIntoAll(ids - rows.keys).toSortedMap()
        if (merged.isNotEmpty()) {
            for ((gone, into) in merged) {
                all.putIfAbsent(into.id, volumes.getValue(gone))
                rows[into.id] = into
            }
            store.edit { p ->
                for ((gone, into) in merged) {
                    val db = p[key(gone)] ?: continue
                    if (p[key(into.id)] == null) p[key(into.id)] = db
                    p.remove(key(gone))
                }
            }
        }

        // A number that is some other song's row stays that song's.
        val streams = rows.values.mapNotNull { row -> row.youtubeId?.takeIf { it.isNotBlank() }?.let { it.hashCode().toLong() to row.id } }
        val taken = trackDao.getByIds(streams.map { it.first }).mapTo(HashSet()) { it.id }
        for ((number, id) in streams) if (number !in taken) all.putIfAbsent(number, all.getValue(id))
        for (away in rows.keys.toList().chunkedForBind { trackDao.aliasRowsOf(TrackAliasEntity.KIND_TRACK_ID, it) }) {
            away.value.toLongOrNull()?.let { all[it] = all.getValue(away.trackId) }
        }
        return all
    }

    companion object {
        const val DATASTORE_NAME = "song_volumes"
        private const val SONG = "song_"

        private fun key(trackId: Long) = intPreferencesKey("$SONG$trackId")
        private fun idOf(key: String): Long? = if (key.startsWith(SONG)) key.removePrefix(SONG).toLongOrNull() else null
    }
}
