package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Singleton DataStore for carátulas transition preferences, separate from other preference stores. */
private val Context.caratulasDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "caratulas_preferences",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** The master switch's stored key. Internal so the module's own tests hold the very same key. */
internal val caratulasMasterKey = booleanPreferencesKey("caratulas_master_enabled")

/** The selected transition's stored key. */
internal val caratulasSelectedKey = stringPreferencesKey("caratulas_selected_transition")

/**
 * v0.9.130's one-time migration flag (rama «Transiciones de carátulas 2») — the rule's own
 * name: `cover_animations_migrated_v0_9_130`. Written exactly once, in the same edit that
 * applies the master switch's initial OFF state; present forever after, so no later version
 * ever writes the listener's choice again.
 */
internal val caratulasMasterMigrationFlagKey = booleanPreferencesKey("cover_animations_migrated_v0_9_130")

/**
 * The single edit of the v0.9.130 migration: while the flag is unset, the master switch is
 * written OFF — an update from 0.9.129 lands with Cover animations off whatever it carried,
 * and a clean install of 0.9.130 starts off — and the flag is marked in the SAME edit, so the
 * initial state and its "never again" mark can never be torn apart. Once the flag is there,
 * nothing is written: whichever way the listener left the switch — on or off — is preserved
 * across every session and every future update, with no reset in sight.
 *
 * @return true when this call applied the initial state; false when the flag was already set
 *   and the stored choice stood untouched.
 */
internal fun MutablePreferences.applyCaratulasMasterDefaultMigration(): Boolean {
    if (this[caratulasMasterMigrationFlagKey] == true) return false
    this[caratulasMasterKey] = false
    this[caratulasMasterMigrationFlagKey] = true
    return true
}

/**
 * Persists the carátulas master switch and the selected transition via DataStore. Every write
 * is free — animations are never mandatory, so nothing is refused: the master switch alone
 * turns them all off, on every surface at once. The in-app and widgets-and-system switches are
 * GONE from this store's interface (rama «Transiciones de carátulas 2»): the in-app toggle was
 * redundant — every in-app surface always runs the one unified system — and the widgets side
 * takes each new cover directly, so neither has a preference left to hold. A value an older
 * build wrote under those keys survives in the file, harmlessly unread; the
 * keep-without-crossfade option went with the decoupling the same way.
 *
 * The master switch reads OFF by default since v0.9.130: [migrateMasterDefaultOnce] applies
 * that initial state once per install (the flag's mark travels in the same write), and from
 * then on only the listener's own flip ever writes the key again.
 */
@Singleton
class CaratulasTransitionPreferencesManager @Inject constructor(
    @ApplicationContext private val context: Context,
) : CaratulasTransitionPreference {

    /**
     * Emits the master switch, defaulting to `false` — off, since v0.9.130's one-time
     * migration. A value the listener set always wins over the default.
     */
    override val masterEnabled: Flow<Boolean> = context.caratulasDataStore.data.map { prefs ->
        prefs[caratulasMasterKey] ?: false
    }

    /** Emits the selected transition id, defaulting to [CaratulasTransitions.DEFAULT_ID]. */
    override val selectedTransitionId: Flow<String> = context.caratulasDataStore.data.map { prefs ->
        prefs[caratulasSelectedKey] ?: CaratulasTransitions.DEFAULT_ID
    }

    /** Persists the master switch — always: off is a real state, not a refused one. */
    override suspend fun setMasterEnabled(value: Boolean) {
        context.caratulasDataStore.edit { prefs ->
            prefs[caratulasMasterKey] = value
        }
    }

    override suspend fun setSelectedTransitionId(id: String) {
        context.caratulasDataStore.edit { prefs ->
            prefs[caratulasSelectedKey] = id.trim().lowercase().ifBlank { CaratulasTransitions.DEFAULT_ID }
        }
    }

    /**
     * v0.9.130's one-time initial state (the rule's flag: `cover_animations_migrated_v0_9_130`).
     * One read tells whether the pass already ran; the edit re-checks the flag before writing,
     * so a second call — or a race between two — can never re-apply the initial state over the
     * listener's choice. With the flag set this is a single quiet read.
     */
    override suspend fun migrateMasterDefaultOnce() {
        if (context.caratulasDataStore.data.first()[caratulasMasterMigrationFlagKey] == true) return
        context.caratulasDataStore.edit { prefs -> prefs.applyCaratulasMasterDefaultMigration() }
    }
}
