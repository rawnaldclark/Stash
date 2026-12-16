// EqMigration.kt
package com.stash.core.media.equalizer

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Brings the equalizer's older settings to stash-eq v2, once, on the first read ([EqController] runs it before it
 * reads anything):
 *
 * - **v1** (phase 1's five bands, `eq_state_v1_json`): [toV2]. The v1 key is read and left in place.
 * - **The legacy store** (before v1, the old platform equalizer's `equalizer_prefs`): to v1 as phase 1 did (written
 *   under v1, off whatever it said: the legacy code's stuck-on bug means a true value can't be trusted, and the legacy
 *   store cleared), then to v2 the same way.
 * - Nothing at all: the default (off, flat), written so the migration never runs again.
 */
@Singleton
class EqMigration @Inject constructor(
    private val store: EqStore,
    private val legacyStore: LegacyEqualizerStore,
) {
    suspend fun migrateIfNeeded() {
        if (store.hasV2()) return
        val v1 = store.readV1() ?: legacyToV1()
        store.write(v1?.let(::toV2) ?: EqState())
    }

    /** The legacy store as v1 (written under v1, the legacy store cleared), or null when there is none. */
    private suspend fun legacyToV1(): EqStateV1? {
        if (!legacyStore.exists()) return null
        val legacy = legacyStore.readLegacy()
        val v1 = EqStateV1(
            enabled = false,
            presetId = mapLegacyPresetName(legacy.presetName),
            gainsDb = adaptGains(legacy.gains),
            bassBoostDb = legacy.bassBoostStrength.coerceIn(0, 1000) / 1000f * 15f,
        )
        store.writeV1(v1)
        legacyStore.deleteLegacy()
        return v1
    }

    private fun mapLegacyPresetName(name: String): String = when (name.uppercase()) {
        "FLAT" -> "flat"
        "BASS_BOOST" -> "bass"
        "TREBLE_BOOST" -> "treble"
        "VOCAL" -> "vocal"
        "ROCK" -> "rock"
        "POP" -> "pop"
        "JAZZ" -> "jazz"
        "CLASSICAL" -> "classical"
        else -> "flat"
    }

    private fun adaptGains(legacy: List<Int>): FloatArray {
        // Empty legacy gains crashed v0.8.0 in the wild — `coerceIn(0, -1)`
        // throws because lastIndex is -1 for an empty list. Reproduces when
        // the legacy DataStore had `eq_custom_gains = "[]"` (empty JSON
        // array), which parses to an empty list and slips past the
        // `?: listOf(0,0,0,0,0)` null fallback in LegacyEqualizerStoreImpl.
        // Any empty / missing legacy gains is interpreted as flat (zeros).
        if (legacy.isEmpty()) return FloatArray(5)
        val mb = if (legacy.size == 5) legacy
        else List(5) { i ->
            val ratio = i.toFloat() * (legacy.size - 1) / 4f
            val lo = legacy[ratio.toInt().coerceIn(0, legacy.lastIndex)]
            val hi = legacy[(ratio.toInt() + 1).coerceIn(0, legacy.lastIndex)]
            val frac = ratio - ratio.toInt()
            (lo + (hi - lo) * frac).toInt()
        }
        return mb.map { (it / 100f).coerceIn(-12f, 12f) }.toFloatArray()
    }

    companion object {
        /**
         * v1 to v2 (the shared spec §5): the old full curve (the five bands and the bass shelf) is read at the ten new
         * centres at 48 kHz, and each band takes that value to the nearest 0.5 dB, within ±12. Bass and Treble start
         * at 0; the look is the built-in one those bands are exactly (an old Flat is Flat), else none. On or off as it
         * was; the manual preamp is dropped (the room is automatic now).
         *
         * Not in the spec, so as not to lose them: the listener's saved v1 presets become saved looks the same way (at
         * most [EqLooks.MAX_SAVED], names cut to [EqLooks.NAME_MAX]), and one of them that was in use and still is
         * exactly the bands stays chosen.
         */
        fun toV2(v1: EqStateV1): EqState {
            val bands = bandsFrom(v1.gainsDb, v1.bassBoostDb)
            val looks = v1.customPresets.filter { it.id.isNotBlank() }.distinctBy { it.id }.take(EqLooks.MAX_SAVED).map {
                Look(it.id, it.name.take(EqLooks.NAME_MAX), bandsFrom(it.gainsDb, 0f))
            }
            val saved = looks.firstOrNull { it.id == v1.presetId && EqLooks.sameBands(it.bands, bands) }
            return EqState(
                on = v1.enabled,
                bands = bands,
                look = EqLooks.matching(bands) ?: saved?.id,
                looks = looks,
            )
        }

        /** v1's curve (five bands and its bass shelf) at the ten centres at 48 kHz, to the nearest 0.5 dB, within ±12. */
        fun bandsFrom(gainsDb: FloatArray, bassDb: Float): List<Double> {
            val old = EqMath.v1BandsOf(gainsDb, bassDb)
            return EqMath.BAND_HZ.map { hz ->
                EqMath.toStep(EqMath.responseDb(old, hz, EqMath.SOLVE_RATE)).coerceIn(-EqMath.BAND_RANGE_DB, EqMath.BAND_RANGE_DB)
            }
        }
    }
}

interface LegacyEqualizerStore {
    suspend fun exists(): Boolean
    suspend fun readLegacy(): LegacySettings
    suspend fun deleteLegacy()
}

data class LegacySettings(
    val enabled: Boolean,
    val presetName: String,
    val gains: List<Int>, // millibels
    val bassBoostStrength: Int, // 0..1000
)
