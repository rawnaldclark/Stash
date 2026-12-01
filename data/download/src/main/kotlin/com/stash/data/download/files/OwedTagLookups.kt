package com.stash.data.download.files

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import com.stash.data.download.backfill.TagLookupPass
import javax.inject.Inject
import javax.inject.Singleton

private val Context.owedTagLookupsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = OwedTagLookups.DATASTORE_NAME,
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The songs saved without their catalogue lookup because the catalogue was busy (a bulk sync), by track id.
 * [com.stash.data.download.backfill.TagLookupPassWorker] works through them when downloads are quiet and takes
 * each out once it has been dealt with.
 *
 * Its own small DataStore rather than a Room column: no schema change, and `metadata_embedded_at` (which every
 * download path stamps on its own, after tagging) keeps its meaning. It survives restarts, and it is left out of
 * settings backups and Android's transfer (the ids belong to this phone's library).
 */
@Singleton
class OwedTagLookups internal constructor(
    private val store: DataStore<Preferences>,
    /** Asks for the pass to run (WorkManager); a test seam. */
    private val schedulePass: () -> Unit = {},
) {
    @Inject constructor(@ApplicationContext context: Context) :
        this(context.owedTagLookupsDataStore, { TagLookupPass.schedule(context) })

    suspend fun add(trackId: Long) {
        store.edit { it[KEY] = it[KEY].orEmpty() + trackId.toString() }
    }

    /**
     * A song with no library row yet (a search or single download is tagged before its row is written): the debt
     * is keyed by the file's path, which the pass turns into the row's id when it runs, a minute or more later.
     * Asks for the pass too.
     */
    suspend fun addPath(filePath: String) {
        store.edit { it[KEY] = it[KEY].orEmpty() + (PATH_PREFIX + filePath) }
        runCatching { schedulePass() }
    }

    suspend fun removeEntry(entry: String) {
        store.edit { p ->
            val now = p[KEY].orEmpty() - entry
            if (now.isEmpty()) p.remove(KEY) else p[KEY] = now
        }
    }

    /** Every debt as stored: a track id as digits, or [PATH_PREFIX] and a file path. Ids first, in order. */
    suspend fun entries(): List<String> =
        store.data.first()[KEY].orEmpty().sortedWith(compareBy({ it.startsWith(PATH_PREFIX) }, { it.toLongOrNull() ?: Long.MAX_VALUE }, { it }))

    suspend fun remove(trackId: Long) {
        store.edit { p ->
            val now = p[KEY].orEmpty() - trackId.toString()
            if (now.isEmpty()) p.remove(KEY) else p[KEY] = now
        }
    }

    /** The owed track ids, lowest first (the order they were saved in, for a sync). */
    suspend fun ids(): List<Long> = store.data.first()[KEY].orEmpty().mapNotNull { it.toLongOrNull() }.sorted()

    suspend fun isEmpty(): Boolean = store.data.first()[KEY].isNullOrEmpty()

    companion object {
        const val DATASTORE_NAME = "owed_tag_lookups"
        const val PATH_PREFIX = "path:"
        private val KEY = stringSetPreferencesKey("ids")
    }
}
