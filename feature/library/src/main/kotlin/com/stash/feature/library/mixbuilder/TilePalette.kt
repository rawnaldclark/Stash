package com.stash.feature.library.mixbuilder

import androidx.compose.ui.graphics.Color

/**
 * The colours of a feel or decade tile that has no cover of the listener's to show. There is no purple in Stash:
 * no hue falls between [BANNED_FROM] and [BANNED_TO] degrees (violet, indigo-violet, purple, magenta).
 */
internal object TilePalette {
    const val BANNED_FROM = 250f
    const val BANNED_TO = 330f

    /** A tile's colour: its [hue] in degrees and how strong it is ([sat], 0 is grey). */
    data class Tint(val hue: Float, val sat: Float = 0.55f) {
        /** Light at the top, dark at the bottom, so the white label reads. */
        val top: Color get() = Color.hsv(hue, sat, 0.62f)
        val bottom: Color get() = Color.hsv(hue, (sat + 0.1f).coerceAtMost(1f), 0.2f)
    }

    val FEEL: Map<String, Tint> = mapOf(
        "chill" to Tint(205f),
        "energetic" to Tint(38f),
        "focus" to Tint(150f),
        "party" to Tint(6f),
        "melancholy" to Tint(185f, 0.4f),
        "romantic" to Tint(352f, 0.5f),
    )

    /** By the decade's first year. */
    val DECADE: Map<Int, Tint> = mapOf(
        1960 to Tint(100f),
        1970 to Tint(45f),
        1980 to Tint(14f),
        1990 to Tint(200f),
        2000 to Tint(165f),
        2010 to Tint(0f, 0f),
        2020 to Tint(28f),
    )

    /** The first year of each decade tile on the When question. */
    val DECADE_STARTS: List<Int> = listOf(1960, 1970, 1980, 1990, 2000, 2010, 2020)

    /** Any other feel. */
    val OTHER = Tint(0f, 0f)
}
