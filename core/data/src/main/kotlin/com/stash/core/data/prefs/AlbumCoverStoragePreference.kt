package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.model.AlbumCoverStorageMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Dedicated DataStore for the album-cover storage mode (Library & Storage picks it). */
private val Context.albumCoverStorageDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "album_cover_storage_preference",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Where downloaded tracks' covers are kept (#928): durable copies in
 * `filesDir/downloaded_art/`, the picture embedded in each audio file, or
 * the embedded picture with a durable copy only as backup. Read by
 * [com.stash.data.download.files.DownloadedCoverPolicy], the
 * downloaded-art backfill, and Library & Storage's picker.
 *
 * Default [AlbumCoverStorageMode.PERMANENT] — the behaviour the cover fix
 * shipped with, so an update changes nothing until the user chooses
 * otherwise. A stored name this build doesn't know (an older install's
 * future) reads back as that default rather than crashing the reader.
 */
@Singleton
class AlbumCoverStoragePreference @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val modeKey = stringPreferencesKey("mode")

    val mode: Flow<AlbumCoverStorageMode> = context.albumCoverStorageDataStore.data.map { prefs ->
        prefs[modeKey]
            ?.let { stored -> AlbumCoverStorageMode.entries.firstOrNull { it.name == stored } }
            ?: AlbumCoverStorageMode.PERMANENT
    }

    suspend fun current(): AlbumCoverStorageMode = mode.first()

    suspend fun setMode(value: AlbumCoverStorageMode) {
        context.albumCoverStorageDataStore.edit { it[modeKey] = value.name }
    }
}
