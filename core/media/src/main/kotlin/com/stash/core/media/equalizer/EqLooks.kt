package com.stash.core.media.equalizer

/**
 * The built-in looks (the shared spec §2): their ids are stable (they are what [EqState.look] keeps, in every app),
 * their names are the copy. A look sets the ten bands only; Bass and Treble stay as they are.
 */
object EqLooks {
    const val FLAT_ID = "flat"

    /** The most looks a listener can save, and the longest name one can have. */
    const val MAX_SAVED = 12
    const val NAME_MAX = 24

    val builtIn: List<Look> = listOf(
        Look(FLAT_ID, "Flat", listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)),
        Look("bass", "Bass", listOf(4.5, 4.5, 3.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)),
        Look("warm", "Warm", listOf(2.0, 2.0, 2.0, 1.5, 0.5, 0.0, -0.5, -1.0, -1.5, -2.0)),
        Look("bright", "Bright", listOf(-0.5, -0.5, 0.0, 0.0, 0.0, 0.0, 1.0, 2.0, 3.0, 3.5)),
        Look("vocal", "Vocal", listOf(-2.0, -2.0, -1.5, -0.5, 1.0, 2.5, 3.0, 2.0, 0.5, 0.0)),
        Look("quiet", "Quiet listening", listOf(4.0, 3.5, 2.0, 0.5, 0.0, 0.0, 0.0, 1.0, 2.0, 2.5)),
    )

    /** A built-in look by id. */
    fun builtIn(id: String): Look? = builtIn.firstOrNull { it.id == id }

    /** A look by id: built in, or one of [saved]. */
    fun find(id: String, saved: List<Look>): Look? = builtIn(id) ?: saved.firstOrNull { it.id == id }

    /** The built-in look whose bands are exactly [bands], or null (the migration's rule: an old Flat is Flat). */
    fun matching(bands: List<Double>): String? = builtIn.firstOrNull { sameBands(it.bands, bands) }?.id

    /**
     * The look shown for [bands] (eq-vectors `looks.shown`): [chosen], the one chosen last, while its bands are still
     * exactly these; else the first built-in, then saved, look with exactly these bands; else null (custom).
     */
    fun shown(bands: List<Double>, chosen: String?, saved: List<Look>): String? {
        chosen?.let { id -> find(id, saved)?.takeIf { sameBands(it.bands, bands) }?.let { return id } }
        return (builtIn + saved).firstOrNull { sameBands(it.bands, bands) }?.id
    }

    /** Equal band for band, as numbers (0 and −0 alike, which a list's own equals tells apart). */
    fun sameBands(a: List<Double>, b: List<Double>): Boolean = a.size == b.size && a.indices.all { a[it] == b[it] }

    /** Whether [id] is one of the listener's own (not built in). */
    fun isSaved(id: String?): Boolean = id != null && builtIn(id) == null
}
