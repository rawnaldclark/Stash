package com.stash.core.data.listenbrainz

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.auth.crypto.LoginSeal
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Dedicated DataStore for the ListenBrainz connection — mirrors `lastfm_session`. */
private val Context.listenBrainzDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "listenbrainz",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Stores the user's ListenBrainz token and, just as importantly, **when they
 * connected**.
 *
 * Kept in its own DataStore with a corruption handler, following
 * [com.stash.core.data.lastfm.LastFmSessionPreference]. The token is sealed, as that
 * session key is ([LoginSeal]).
 *
 * ## Why the connect timestamp is stored at all
 *
 * It is the history-flood guard. Stash keeps every listening event it has ever
 * recorded, so without a cutoff the first drain after connecting would submit the
 * user's entire back catalogue of plays as one flood — thousands of listens they
 * never asked to import, all at once. [connectedAtMs] becomes the sink's
 * `listeningSinceMs`, so a fresh connection means "from now on".
 *
 * Deliberate backfill, if it is ever offered, stays a separate, explicit
 * action.
 */
@Singleton
class ListenBrainzPreference @Inject constructor(
    @ApplicationContext private val context: Context,
    private val seal: LoginSeal,
) {
    private val tokenKey = stringPreferencesKey("user_token")
    private val connectedAtKey = longPreferencesKey("connected_at_ms")
    private val nowPlayingKey = stringPreferencesKey("now_playing_enabled")

    val token: Flow<String?> = context.listenBrainzDataStore.data.map { prefs ->
        seal.openOrNull(prefs[tokenKey])?.takeIf { it.isNotBlank() }
    }

    /** Null when never connected. */
    val connectedAtMs: Flow<Long?> = context.listenBrainzDataStore.data.map { prefs ->
        prefs[connectedAtKey]
    }

    /** Users who want scrobbles but not a live "listening now" status. */
    val nowPlayingEnabled: Flow<Boolean> = context.listenBrainzDataStore.data.map { prefs ->
        prefs[nowPlayingKey] != "false"
    }

    suspend fun tokenNow(): String? = runCatching { token.first() }.getOrNull()

    suspend fun connectedAtNow(): Long? = runCatching { connectedAtMs.first() }.getOrNull()

    suspend fun nowPlayingEnabledNow(): Boolean =
        runCatching { nowPlayingEnabled.first() }.getOrDefault(true)

    /**
     * Saves a validated token. [nowMs] becomes the cutoff, so only listens from
     * this moment forward are ever submitted.
     *
     * Reconnecting with the same token does NOT move the cutoff forward — that
     * would silently drop anything queued during an outage the user was
     * reconnecting to fix.
     */
    suspend fun connect(token: String, nowMs: Long) {
        val sealed = seal.seal(token.trim())
        context.listenBrainzDataStore.edit { prefs ->
            val existing = seal.openOrNull(prefs[tokenKey])
            prefs[tokenKey] = sealed
            if (existing != token.trim() || prefs[connectedAtKey] == null) {
                prefs[connectedAtKey] = nowMs
            }
        }
    }

    suspend fun setNowPlayingEnabled(enabled: Boolean) {
        context.listenBrainzDataStore.edit { prefs ->
            prefs[nowPlayingKey] = enabled.toString()
        }
    }

    /** Seals a token an older version saved readable. Once per start (StashApplication). */
    suspend fun sealSaved() = seal.sealSaved(context.listenBrainzDataStore, tokenKey)

    /** Test-only: the backing store, to seed and read what is on disk. */
    internal val dataStoreForTest: DataStore<Preferences> get() = context.listenBrainzDataStore

    /** Disconnects. The caller should also clear this target's submission rows. */
    suspend fun clear() {
        context.listenBrainzDataStore.edit { prefs ->
            prefs.remove(tokenKey)
            prefs.remove(connectedAtKey)
        }
    }
}
