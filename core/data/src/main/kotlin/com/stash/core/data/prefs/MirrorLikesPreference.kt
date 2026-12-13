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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Dedicated DataStore for the account-likes choice. Per phone: never synced. */
internal val Context.mirrorLikesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "mirror_likes_preference",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Whether likes that come only from a Spotify / YouTube Music / SoundCloud Liked Songs playlist are part of a Stash
 * account's likes (Settings > Your Stash). Default ON, which is how the mirror has always behaved; OFF carries only the
 * songs the listener liked in Stash. A corrupt file reads as the default.
 */
@Singleton
class MirrorLikesPreference @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val includeExternalKey = booleanPreferencesKey("include_external_likes")

    val includeExternal: Flow<Boolean> = context.mirrorLikesDataStore.data.map { it[includeExternalKey] ?: true }

    suspend fun current(): Boolean = includeExternal.first()

    suspend fun setIncludeExternal(value: Boolean) {
        context.mirrorLikesDataStore.edit { it[includeExternalKey] = value }
    }
}
