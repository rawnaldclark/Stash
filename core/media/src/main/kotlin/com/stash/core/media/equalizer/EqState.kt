package com.stash.core.media.equalizer

import kotlinx.serialization.Serializable

/**
 * The equalizer's settings (stash-eq v2, the shared spec §6): the same record in all three apps,
 * `{ v: 2, on, bands: [10], bass, treble, look: id | null, looks: [{ id, name, bands: [10] }] }`.
 *
 * - [bands]: the ten graphic sliders (31 Hz to 16 kHz), −12 to +12 dB by 0.5. What each says is what you hear at its
 *   centre: the filters' own gains are solved from them ([EqMath.solve]).
 * - [bass], [treble]: the two shelves, −6 to +6 dB by 0.5.
 * - [look]: the look the bands are ([EqLooks]: built in, or one of [looks]); null once a band moved away from it.
 * - [looks]: the looks the listener saved, at most [EqLooks.MAX_SAVED].
 *
 * Held by [EqController], kept by [EqStore]. Defaults are "everything off": a missing or broken record can never turn
 * the equalizer on. There is no manual preamp any more, and nothing makes the music quieter for the boosts: the
 * limiter behind the curve takes what would go over (the shared spec of 12-17).
 */
@Serializable
data class EqState(
    val v: Int = 2,
    val on: Boolean = false,
    val bands: List<Double> = FLAT,
    val bass: Double = 0.0,
    val treble: Double = 0.0,
    val look: String? = EqLooks.FLAT_ID,
    val looks: List<Look> = emptyList(),
) {
    /**
     * Within the rules whatever was read: ten bands (missing ones 0), each on the 0.5 dB grid and in range, Bass and
     * Treble too, at most [EqLooks.MAX_SAVED] saved looks with names of at most [EqLooks.NAME_MAX] characters, and a
     * [look] that exists (else none). What a store or a sync hands over goes through this first.
     */
    fun sanitized(): EqState {
        val saved = looks.filter { it.id.isNotBlank() }.distinctBy { it.id }.take(EqLooks.MAX_SAVED)
            .map { it.copy(name = it.name.take(EqLooks.NAME_MAX), bands = bandsWithin(it.bands)) }
        val clean = copy(
            v = 2,
            bands = bandsWithin(bands),
            bass = toneWithin(bass),
            treble = toneWithin(treble),
            looks = saved,
        )
        return clean.copy(look = look?.takeIf { id -> EqLooks.find(id, saved) != null })
    }

    companion object {
        val FLAT: List<Double> = List(EqMath.BAND_HZ.size) { 0.0 }

        /** Ten bands on the grid, each −12 to +12 dB (a number that isn't one is 0). */
        fun bandsWithin(values: List<Double>): List<Double> = List(EqMath.BAND_HZ.size) { i ->
            stepWithin(values.getOrElse(i) { 0.0 }, EqMath.BAND_RANGE_DB)
        }

        /** Bass or Treble on the grid, −6 to +6 dB. */
        fun toneWithin(value: Double): Double = stepWithin(value, EqMath.TONE_RANGE_DB)

        private fun stepWithin(value: Double, range: Double): Double =
            if (value.isNaN()) 0.0 else EqMath.toStep(value.coerceIn(-range, range))
    }
}

/** A look: ten band values under a name. The built-in ones are [EqLooks.builtIn]; the listener's are in [EqState.looks]. */
@Serializable
data class Look(
    val id: String,
    val name: String,
    val bands: List<Double>,
)

/**
 * The equalizer's settings as phase 1 kept them (`eq_state_v1_json`): five peaking bands at 60, 230, 910, 3,600 and
 * 14,000 Hz (Q 1), a 100 Hz bass shelf (0 to +15 dB), a manual preamp and saved presets. Only read now, once, to
 * migrate ([EqMigration.toV2]); left where it is so an older build still finds it.
 */
@Serializable
data class EqStateV1(
    val schemaVersion: Int = 1,
    val enabled: Boolean = false,
    val presetId: String = "flat",
    val gainsDb: FloatArray = floatArrayOf(0f, 0f, 0f, 0f, 0f),
    val preampDb: Float = 0f,
    val bassBoostDb: Float = 0f,
    val customPresets: List<NamedPreset> = emptyList(),
) {
    // FloatArray needs explicit equals/hashCode for data-class semantics.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EqStateV1) return false
        return schemaVersion == other.schemaVersion &&
            enabled == other.enabled &&
            presetId == other.presetId &&
            gainsDb.contentEquals(other.gainsDb) &&
            preampDb == other.preampDb &&
            bassBoostDb == other.bassBoostDb &&
            customPresets == other.customPresets
    }

    override fun hashCode(): Int {
        var r = schemaVersion
        r = 31 * r + enabled.hashCode()
        r = 31 * r + presetId.hashCode()
        r = 31 * r + gainsDb.contentHashCode()
        r = 31 * r + preampDb.hashCode()
        r = 31 * r + bassBoostDb.hashCode()
        r = 31 * r + customPresets.hashCode()
        return r
    }
}

/** A v1 saved preset (five band gains and a preamp). */
@Serializable
data class NamedPreset(
    val id: String,
    val name: String,
    val gainsDb: FloatArray,
    val preampDb: Float,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NamedPreset) return false
        return id == other.id && name == other.name &&
            gainsDb.contentEquals(other.gainsDb) && preampDb == other.preampDb
    }

    override fun hashCode(): Int {
        var r = id.hashCode()
        r = 31 * r + name.hashCode()
        r = 31 * r + gainsDb.contentHashCode()
        r = 31 * r + preampDb.hashCode()
        return r
    }
}
