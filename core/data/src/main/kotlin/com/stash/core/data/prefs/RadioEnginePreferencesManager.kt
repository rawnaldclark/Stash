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
import com.stash.core.data.radio.RadioEngineId
import com.stash.core.data.radio.v2.RadioDepth
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Dedicated DataStore for the radio engine choice. Internal so tests can write a stale key. */
internal val Context.radioEngineDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "radio_engine_preference",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * DataStore-backed [RadioEnginePreference]; one string key holding a
 * [RadioEngineId.key] (never the enum name, which would rename on a refactor).
 * The reach ([RadioDepthPreference]) and "Start radio right away" ([RadioStartPreference])
 * are kept beside it, in the same store.
 *
 * Both an unknown stored key and an unreadable store read as [DEFAULT] rather than
 * failing: this preference sits in front of every station the player builds, and a
 * broken store must not be able to wedge playback.
 */
@Singleton
class RadioEnginePreferencesManager @Inject constructor(
    @ApplicationContext private val context: Context,
) : RadioEnginePreference, RadioDepthPreference, RadioStartPreference {

    private val engineKey = stringPreferencesKey("radio_engine")
    private val depthKey = stringPreferencesKey("radio_depth")
    private val atOnceKey = booleanPreferencesKey("radio_start_at_once")

    /** An unknown or unreadable value is the default depth, for the same reason as the engine's. */
    override suspend fun depth(): RadioDepth = context.radioEngineDataStore.data
        .map { RadioDepth.fromKey(it[depthKey]) }
        .catch { emit(RadioDepth.DEFAULT) }
        .first()

    override suspend fun setDepth(depth: RadioDepth) {
        context.radioEngineDataStore.edit { it[depthKey] = depth.key }
    }

    override val depths: Flow<RadioDepth> = context.radioEngineDataStore.data
        .map { RadioDepth.fromKey(it[depthKey]) }
        .distinctUntilChanged()
        .catch { emit(RadioDepth.DEFAULT) }

    /** Off when nothing is stored and when the store can't be read: a radio button then opens the sheet, as it always has. */
    override val atOnce: Flow<Boolean> = context.radioEngineDataStore.data
        .map { it[atOnceKey] ?: false }
        .distinctUntilChanged()
        .catch { emit(false) }

    override suspend fun setAtOnce(on: Boolean) {
        context.radioEngineDataStore.edit { it[atOnceKey] = on }
    }

    override val engine: Flow<RadioEngineId> = context.radioEngineDataStore.data.map { prefs ->
        RadioEngineId.fromKey(prefs[engineKey]) ?: DEFAULT
    }.distinctUntilChanged().catch { emit(DEFAULT) }

    override suspend fun current(): RadioEngineId = engine.first()

    override suspend fun setEngine(id: RadioEngineId) {
        context.radioEngineDataStore.edit { it[engineKey] = id.key }
    }

    companion object {
        /**
         * The Stash engine, so the second one ships opt-in.
         *
         * The built-in engine is the default on purpose: a station is the app's own promise,
         * and a listener who never opens Settings should get the behaviour the release notes
         * describe rather than a different recommender. Reaching for YouTube Music is one tap
         * away in Settings ▸ Playback.
         */
        val DEFAULT: RadioEngineId = RadioEngineId.STASH
    }
}
