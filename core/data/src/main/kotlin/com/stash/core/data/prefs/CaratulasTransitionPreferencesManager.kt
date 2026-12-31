package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Singleton DataStore for carátulas transition preferences, separate from other preference stores. */
private val Context.caratulasDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "caratulas_preferences",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Persists the carátulas master switch and the selected transition via DataStore. Every write
 * is free — animations are never mandatory, so nothing is refused: the master switch alone
 * turns them all off, on every surface at once. The in-app and widgets-and-system switches are
 * GONE from this store's interface (rama «Transiciones de carátulas 2»): the in-app toggle was
 * redundant — every in-app surface always runs the one unified system — and the widgets side
 * takes each new cover directly, so neither has a preference left to hold. A value an older
 * build wrote under those keys survives in the file, harmlessly unread; the
 * keep-without-crossfade option went with the decoupling the same way.
 */
@Singleton
class CaratulasTransitionPreferencesManager @Inject constructor(
    @ApplicationContext private val context: Context,
) : CaratulasTransitionPreference {
    private val masterKey = booleanPreferencesKey("caratulas_master_enabled")
    private val selectedKey = stringPreferencesKey("caratulas_selected_transition")

    /** Emits the master switch, defaulting to `true`. */
    override val masterEnabled: Flow<Boolean> = context.caratulasDataStore.data.map { prefs ->
        prefs[masterKey] ?: true
    }

    /** Emits the selected transition id, defaulting to [CaratulasTransitions.DEFAULT_ID]. */
    override val selectedTransitionId: Flow<String> = context.caratulasDataStore.data.map { prefs ->
        prefs[selectedKey] ?: CaratulasTransitions.DEFAULT_ID
    }

    /** Persists the master switch — always: off is a real state, not a refused one. */
    override suspend fun setMasterEnabled(value: Boolean) {
        context.caratulasDataStore.edit { prefs ->
            prefs[masterKey] = value
        }
    }

    override suspend fun setSelectedTransitionId(id: String) {
        context.caratulasDataStore.edit { prefs ->
            prefs[selectedKey] = id.trim().lowercase().ifBlank { CaratulasTransitions.DEFAULT_ID }
        }
    }
}
