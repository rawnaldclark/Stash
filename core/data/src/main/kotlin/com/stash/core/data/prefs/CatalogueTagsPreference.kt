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

/** Dedicated DataStore for the "fill in missing tags" switch (a settings backup carries it; it holds no login). */
private val Context.catalogueTagsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "catalogue_tags_preference",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Whether a saved file's missing album, year, track number and genre may be looked up in Apple's
 * public music catalogue. On by default. Turning it off means Stash sends nothing to Apple: the
 * lookup sends the song's first artist and title to Apple's public search, and nothing else.
 */
@Singleton
class CatalogueTagsPreference @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val enabledKey = booleanPreferencesKey("enabled")

    val enabled: Flow<Boolean> = context.catalogueTagsDataStore.data.map { prefs ->
        prefs[enabledKey] ?: DEFAULT_ENABLED
    }

    /** The switch right now. Read before every lookup, so turning it off takes effect on the next song. */
    suspend fun current(): Boolean = enabled.first()

    suspend fun setEnabled(value: Boolean) {
        context.catalogueTagsDataStore.edit { it[enabledKey] = value }
    }

    companion object {
        const val DEFAULT_ENABLED = true
    }
}
