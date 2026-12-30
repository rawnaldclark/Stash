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
 * Persists the carátulas master switch, the where-switches, the keep-without-crossfade option
 * and the selected transition via DataStore. Every write is free — animations are never
 * mandatory, so nothing is refused: the master switch alone turns them all off, wherever they
 * play, and the two where-switches may both sit off with the master on.
 */
@Singleton
class CaratulasTransitionPreferencesManager @Inject constructor(
    @ApplicationContext private val context: Context,
) : CaratulasTransitionPreference {
    private val masterKey = booleanPreferencesKey("caratulas_master_enabled")
    private val inAppKey = booleanPreferencesKey("caratulas_in_app_enabled")
    private val widgetsSystemKey = booleanPreferencesKey("caratulas_widgets_system_enabled")
    private val keepWithoutKey = booleanPreferencesKey("caratulas_keep_without_crossfade")
    private val selectedKey = stringPreferencesKey("caratulas_selected_transition")

    /** Emits the master switch, defaulting to `true`. */
    override val masterEnabled: Flow<Boolean> = context.caratulasDataStore.data.map { prefs ->
        prefs[masterKey] ?: true
    }

    /** Emits whether in-app cover transitions are on, defaulting to `true`. */
    override val enabledInApp: Flow<Boolean> = context.caratulasDataStore.data.map { prefs ->
        prefs[inAppKey] ?: true
    }

    /** Emits whether the widget and system surfaces follow the hand-over, defaulting to `true`. */
    override val enabledWidgetsSystem: Flow<Boolean> = context.caratulasDataStore.data.map { prefs ->
        prefs[widgetsSystemKey] ?: true
    }

    /** Emits the selected transition id, defaulting to [CaratulasTransitions.DEFAULT_ID]. */
    override val selectedTransitionId: Flow<String> = context.caratulasDataStore.data.map { prefs ->
        prefs[selectedKey] ?: CaratulasTransitions.DEFAULT_ID
    }

    /** Emits whether the transitions keep running (at 2 s) while crossfade is off, defaulting to `false`. */
    override val keepWithoutCrossfade: Flow<Boolean> = context.caratulasDataStore.data.map { prefs ->
        prefs[keepWithoutKey] ?: false
    }

    /** Persists the master switch — always: off is a real state, not a refused one. */
    override suspend fun setMasterEnabled(value: Boolean) {
        context.caratulasDataStore.edit { prefs ->
            prefs[masterKey] = value
        }
    }

    /** Persists the in-app switch — freely. */
    override suspend fun setEnabledInApp(value: Boolean) {
        context.caratulasDataStore.edit { prefs ->
            prefs[inAppKey] = value
        }
    }

    /** Persists the widgets-and-system switch — freely. */
    override suspend fun setEnabledWidgetsSystem(value: Boolean) {
        context.caratulasDataStore.edit { prefs ->
            prefs[widgetsSystemKey] = value
        }
    }

    /** Persists the keep-without-crossfade option. Free to flip: the crossfade governs timing, not this. */
    override suspend fun setKeepWithoutCrossfade(value: Boolean) {
        context.caratulasDataStore.edit { prefs ->
            prefs[keepWithoutKey] = value
        }
    }

    override suspend fun setSelectedTransitionId(id: String) {
        context.caratulasDataStore.edit { prefs ->
            prefs[selectedKey] = id.trim().lowercase().ifBlank { CaratulasTransitions.DEFAULT_ID }
        }
    }
}
