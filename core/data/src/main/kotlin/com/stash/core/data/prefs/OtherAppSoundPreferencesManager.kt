package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

// A corrupt file (a crash mid-write) comes back as the defaults instead of throwing on every read.
private val Context.otherAppSoundDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "other_app_sound_preferences",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** DataStore-backed [OtherAppSoundPreference]; the choice is stored by name, and a name this build doesn't know reads as the default. */
@Singleton
class OtherAppSoundPreferencesManager @Inject constructor(
    @ApplicationContext private val context: Context,
) : OtherAppSoundPreference {

    private val choiceKey = stringPreferencesKey("choice")

    override val choice: Flow<OtherAppSound> = context.otherAppSoundDataStore.data
        .map { prefs -> OtherAppSound.entries.firstOrNull { it.name == prefs[choiceKey] } ?: OtherAppSound.LOWER }
        .distinctUntilChanged()

    override suspend fun setChoice(choice: OtherAppSound) {
        context.otherAppSoundDataStore.edit { prefs -> prefs[choiceKey] = choice.name }
    }
}
