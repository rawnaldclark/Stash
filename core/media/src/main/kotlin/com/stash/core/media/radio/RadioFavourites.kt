package com.stash.core.media.radio

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Keep each full station for offline browsing and direct tuning, newest first. */
@Singleton
class RadioFavourites internal constructor(private val data: DataStore<Preferences>) {
    @Inject constructor(@ApplicationContext context: Context) : this(
        PreferenceDataStoreFactory.create(
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        ) {
            // A custom stream's query string may contain a token. Keep it out of device backups.
            context.noBackupFilesDir.resolve("radio_favourites.preferences_pb")
        },
    )

    private val stationsKey = stringPreferencesKey("stations")
    private val json = Json { ignoreUnknownKeys = true }

    val stations: Flow<List<InternetStation>> = data.data
        .map(::read)
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)

    private fun read(prefs: Preferences): List<InternetStation> {
        val raw = prefs[stationsKey] ?: return emptyList()
        return json.decodeFromString<List<InternetStation>>(raw)
    }

    suspend fun setFavourite(station: InternetStation, favourite: Boolean) {
        // The same stream can have different details under Genre and Language.
        // Edit atomically so taps on different rows cannot overwrite one another.
        data.edit { prefs ->
            val current = read(prefs)
            if (current.any { it.url == station.url } == favourite) return@edit
            val updated = if (favourite) listOf(station) + current else current.filterNot { it.url == station.url }
            if (updated.isEmpty()) prefs.remove(stationsKey) else prefs[stationsKey] = json.encodeToString(updated)
        }
    }
}
