package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.autoplayRadioDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "autoplay_radio_preferences",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** Stores queue-end autoplay and opt-in song tap radio independently. */
@Singleton
class AutoplayRadioPreferencesManager @Inject constructor(
    @ApplicationContext private val context: Context,
) : AutoplayRadioPreference {

    private val enabledKey = booleanPreferencesKey("autoplay_radio_enabled")
    private val songTapRadioKey = booleanPreferencesKey("song_tap_radio")

    override val enabled: Flow<Boolean> = context.autoplayRadioDataStore.data.map { prefs ->
        prefs[enabledKey] ?: true
    }

    override suspend fun setEnabled(value: Boolean) {
        context.autoplayRadioDataStore.edit { prefs -> prefs[enabledKey] = value }
    }

    override val songTapRadio: Flow<Boolean> = context.autoplayRadioDataStore.data.map { prefs ->
        prefs[songTapRadioKey] ?: false
    }

    override suspend fun setSongTapRadio(value: Boolean) {
        context.autoplayRadioDataStore.edit { prefs -> prefs[songTapRadioKey] = value }
    }
}
