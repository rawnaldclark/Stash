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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether Stash Bot is on. **Off until someone turns it on** (owner 2026-12-24): opening it asks, with what it sends, and until
 * the yes nothing goes to a server for it ([com.stash.core.data.madeforyou.MadeForYouClient] refuses to). Settings › Library &
 * Storage turns it off again. The playlists it made stay, and open and play either way.
 *
 * The "Got it" of the note before this one is not a yes to it: that note left out part of what is sent, so everyone is asked
 * once. A backup doesn't carry the answer, so a new phone asks too. The DataStore-backed implementation is
 * [StashBotPreferencesManager].
 */
interface StashBotPreference {
    val enabled: Flow<Boolean>

    /** Turned off by the listener, unlike never turned on: Home doesn't offer it to them again. */
    val turnedOff: Flow<Boolean>

    suspend fun setEnabled(value: Boolean)

    suspend fun current(): Boolean = enabled.first()

    /** In memory, for tests: off unless told otherwise, as the real one. */
    class Fixed(on: Boolean = false) : StashBotPreference {
        private val state = MutableStateFlow(on)
        private val off = MutableStateFlow(false)
        override val enabled: Flow<Boolean> = state
        override val turnedOff: Flow<Boolean> = off
        override suspend fun setEnabled(value: Boolean) {
            state.value = value
            off.value = !value
        }
    }
}

private val Context.stashBotDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "stash_bot_preference",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** DataStore-backed [StashBotPreference]; one boolean, off until a tap stores one. Tests hand in a store of their own. */
@Singleton
class StashBotPreferencesManager internal constructor(private val store: DataStore<Preferences>) : StashBotPreference {
    @Inject constructor(@ApplicationContext context: Context) : this(context.stashBotDataStore)

    private val enabledKey = booleanPreferencesKey("stash_bot_enabled")

    override val enabled: Flow<Boolean> = store.data.map { it[enabledKey] ?: false }

    override val turnedOff: Flow<Boolean> = store.data.map { it[enabledKey] == false }

    override suspend fun setEnabled(value: Boolean) {
        store.edit { it[enabledKey] = value }
    }
}
