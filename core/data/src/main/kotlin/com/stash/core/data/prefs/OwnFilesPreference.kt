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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.ownFilesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "own_files",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * "Play my own files first": a playlist's song that is also among the listener's own files (the folders of On this
 * device, and files they imported) plays from their file. Off until turned on, in Settings > Audio & Quality or in the
 * folders list. What it does is [com.stash.core.data.library.OwnFiles].
 */
@Singleton
class OwnFilesPreference @Inject constructor(@ApplicationContext private val context: Context) {
    private val playFirstKey = booleanPreferencesKey("play_own_files_first")

    val playFirst: Flow<Boolean> = context.ownFilesDataStore.data.map { it[playFirstKey] ?: false }.distinctUntilChanged()

    suspend fun setPlayFirst(value: Boolean) {
        context.ownFilesDataStore.edit { it[playFirstKey] = value }
    }
}
