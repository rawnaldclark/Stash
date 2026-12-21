package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * The volume the listener last had on each USB DAC while Stash's own USB driver played on it ([HiResOutputMode.EXCLUSIVE]).
 * A DAC that isn't here has never been turned up by the listener, and starts quiet: never write a level nobody chose.
 */
interface DacLevelPreference {
    /** The level last chosen on [dac] (its model, and the volume scale the level is on), or null. */
    suspend fun level(dac: String): Int?

    suspend fun setLevel(dac: String, level: Int)
}

private val Context.dacLevelDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "dac_level_preferences",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

@Singleton
class DacLevelPreferencesManager @Inject constructor(
    @ApplicationContext private val context: Context,
) : DacLevelPreference {
    override suspend fun level(dac: String): Int? = context.dacLevelDataStore.data.first()[intPreferencesKey(dac)]

    override suspend fun setLevel(dac: String, level: Int) {
        context.dacLevelDataStore.edit { it[intPreferencesKey(dac)] = level }
    }
}
