// EqStore.kt
package com.stash.core.media.equalizer

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Persistence for [EqState] (stash-eq v2).
 *
 * The whole state is one kotlinx.serialization JSON string under one Preferences DataStore key, [KEY_V2]: a write is
 * atomic, so process death can never leave the equalizer half-written.
 *
 * Phase 1 kept its five-band state under [KEY_V1]. That key is only read now, once, by [EqMigration] (and by [read]
 * while nothing has been written under v2 yet, so a reader before the migration sees the same settings), and it is
 * left where it is, so an older build installed over this one still finds its own settings.
 *
 * Missing key → default (off). Corrupted JSON → default. A fresh, partial or broken store can never produce
 * "EQ effectively on" surprise behavior.
 *
 * Also kept here, under a key of its own: each USB DAC's answer to "Use the equalizer on this DAC?" ([readDacAnswers]).
 */
@Singleton
class EqStore @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** The v2 settings; before the migration has written them, v1's migrated on the fly; else the default. */
    suspend fun read(): EqState {
        val prefs = dataStore.data.first()
        prefs[KEY_V2]?.let { raw -> return decodeV2(raw) }
        return prefs[KEY_V1]?.let { raw -> decodeV1(raw)?.let(EqMigration::toV2) } ?: EqState()
    }

    /** Whether the v2 settings have been written (the migration has run, or the listener changed something since). */
    suspend fun hasV2(): Boolean = dataStore.data.first()[KEY_V2] != null

    /** Phase 1's settings, or null when there are none (or they can't be read). Never written any more. */
    suspend fun readV1(): EqStateV1? = dataStore.data.first()[KEY_V1]?.let(::decodeV1)

    suspend fun write(state: EqState) {
        dataStore.edit { it[KEY_V2] = json.encodeToString(EqState.serializer(), state.sanitized()) }
    }

    /** Phase 1's key, written only where phase 1 wrote it: migrating the legacy store, for an older build to read. */
    internal suspend fun writeV1(state: EqStateV1) {
        dataStore.edit { it[KEY_V1] = json.encodeToString(EqStateV1.serializer(), state) }
    }

    /** Each DAC's answer, by its key ([com.stash.core.media.equalizer.BitPerfectDac.key]): true "Use equalizer". */
    suspend fun readDacAnswers(): Map<String, Boolean> {
        val raw = dataStore.data.first()[KEY_DAC_ANSWERS] ?: return emptyMap()
        return try {
            json.decodeFromString(ANSWERS, raw)
        } catch (_: SerializationException) {
            emptyMap()
        } catch (_: IllegalArgumentException) {
            emptyMap()
        }
    }

    suspend fun writeDacAnswers(answers: Map<String, Boolean>) {
        dataStore.edit { it[KEY_DAC_ANSWERS] = json.encodeToString(ANSWERS, answers) }
    }

    /** Test-only: write a raw string to simulate corruption. */
    internal suspend fun writeRaw(raw: String) {
        dataStore.edit { it[KEY_V2] = raw }
    }

    /** Test-only: phase 1's record as it was written. */
    internal suspend fun writeRawV1(raw: String) {
        dataStore.edit { it[KEY_V1] = raw }
    }

    private fun decodeV2(raw: String): EqState = try {
        json.decodeFromString(EqState.serializer(), raw).sanitized()
    } catch (_: SerializationException) {
        EqState()
    } catch (_: IllegalArgumentException) {
        EqState()
    }

    private fun decodeV1(raw: String): EqStateV1? = try {
        json.decodeFromString(EqStateV1.serializer(), raw)
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    companion object {
        private val KEY_V1 = stringPreferencesKey("eq_state_v1_json")
        private val KEY_V2 = stringPreferencesKey("eq_state_v2_json")
        private val KEY_DAC_ANSWERS = stringPreferencesKey("eq_dac_answers_v1_json")
        private val ANSWERS = MapSerializer(String.serializer(), Boolean.serializer())
    }
}
