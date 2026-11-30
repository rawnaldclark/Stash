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
class OwedTagLookups internal constructor(private val store: DataStore<Preferences>) {
    @Inject constructor(@ApplicationContext context: Context) : this(context.owedTagLookupsDataStore)

    suspend fun add(trackId: Long) {
        store.edit { it[KEY] = it[KEY].orEmpty() + trackId.toString() }
    }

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
        private val KEY = stringSetPreferencesKey("ids")
    }
}
