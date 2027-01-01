package com.stash.core.data.mix

import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.mix.v2.MixPicks
import com.stash.core.data.mix.v2.Seed

/** UI-agnostic builder form state + mapping to a custom TAG_GRAPH recipe. */
data class MixRecipeForm(
    val name: String = "",
    val genreTags: Set<String> = emptySet(),
    val moodKeys: Set<String> = emptySet(),
    val eraStartYear: Int? = null,
    val eraEndYear: Int? = null,
    val discoveryRatio: Float = 0.85f,
    val targetLength: Int = DEFAULT_LENGTH,
    /** Two genres: true = a blend that takes turns; false = songs that are both. */
    val blend: Boolean = false,
    /** True keeps the mix on the first engine (a mix made before v2 stays as it was until this is switched off). */
    val classic: Boolean = false,
    /** "Sounds like these songs": up to [MAX_SEEDS] of the listener's songs. */
    val seeds: List<Seed> = emptyList(),
    /** Artists the mix never plays, up to [MAX_LEAVE_OUT]. */
    val leaveOut: List<String> = emptyList(),
) {
    /**
     * A mix is saveable as soon as it has at least one genre or mood. The name
     * is OPTIONAL — if left blank we auto-generate one from the picks (see
     * [displayName]). This keeps "create from my preferences" friction-free.
     */
    val isValid: Boolean
        get() = genreTags.isNotEmpty() || moodKeys.isNotEmpty() || (seeds.isNotEmpty() && !classic)

    /** The effective name: the user's trimmed input, or an auto-name from the picks. */
    val displayName: String
        get() = name.trim().ifBlank { autoName() }

    private fun autoName(): String {
        val parts = (genreTags + moodKeys).take(2).map { it.replaceFirstChar(Char::uppercase) }
        if (parts.isEmpty() && seeds.isNotEmpty()) {
            return "Like " + seeds.first().title + if (seeds.size > 1) " + ${seeds.size - 1} more" else ""
        }
        return if (parts.isEmpty()) "New Mix" else parts.joinToString(" · ") + " Mix"
    }

    fun toRecipe(existingId: Long?): StashMixRecipeEntity = StashMixRecipeEntity(
        id = existingId ?: 0L,
        name = displayName,
        includeTagsCsv = genreTags.joinToString(","),
        moodKeysCsv = moodKeys.joinToString(","),
        eraStartYear = eraStartYear,
        eraEndYear = eraEndYear,
        discoveryRatio = discoveryRatio,
        targetLength = targetLength,
        seedStrategy = "TAG_GRAPH",
        isBuiltin = false,
        isActive = true,
        algo = if (classic) 1 else 2,
        blend = blend && genreTags.size > 1,
        seedTracksJson = if (classic) "" else MixPicks.seedsJson(seeds.take(MAX_SEEDS)),
        leaveOutJson = MixPicks.leaveOutJson(leaveOut.take(MAX_LEAVE_OUT)),
    )

    companion object {
        const val MAX_SEEDS = 5
        const val MAX_LEAVE_OUT = 24

        /** How long a mix may be, in songs: the same as a Stash Bot playlist. */
        const val DEFAULT_LENGTH = 40
        const val MIN_LENGTH = 10
        const val MAX_LENGTH = 50
        const val LENGTH_STEP = 5

        /** Rebuild form state from an existing recipe (for edit). */
        fun fromRecipe(r: StashMixRecipeEntity): MixRecipeForm = MixRecipeForm(
            name = r.name,
            genreTags = r.includeTagsCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            moodKeys = r.feels().toSet(),
            eraStartYear = r.eraStartYear, eraEndYear = r.eraEndYear,
            discoveryRatio = r.discoveryRatio, targetLength = r.targetLength,
            blend = r.blend, classic = r.algo < 2, seeds = MixPicks.seedsOf(r.seedTracksJson),
            leaveOut = MixPicks.leaveOutOf(r.leaveOutJson),
        )
    }
}

/** The feels this mix was made with ([MoodTagMap]'s keys), in the order they were picked. */
fun StashMixRecipeEntity.feels(): List<String> = moodKeysCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
