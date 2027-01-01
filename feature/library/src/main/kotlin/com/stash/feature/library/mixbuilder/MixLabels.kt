package com.stash.feature.library.mixbuilder

import android.content.res.Resources
import com.stash.feature.library.R

/** What a feel is called on its tile and its chip. */
fun moodLabel(key: String): String = key.replaceFirstChar { it.uppercase() }

internal fun genreLabel(tag: String): String = SPELLED[tag] ?: tag.replaceFirstChar { it.uppercase() }

/** Genre names that are not written as a capital and small letters. */
private val SPELLED = mapOf("idm" to "IDM", "r&b" to "R&B", "k-pop" to "K-pop")

/** "90s", "70s to 90s" when the years are whole decades; the years themselves otherwise. */
internal fun whenLabel(from: Int, to: Int?, resources: Resources): String {
    val end = to ?: from
    fun range(a: String, b: String) = resources.getString(R.string.mix_builder_years_range, a, b)
    return when {
        from % 10 == 0 && end % 10 == 9 -> if (end - from == 9) decade(from, resources) else range(decade(from, resources), decade(end - 9, resources))
        from == end -> "$from"
        else -> range("$from", "$end")
    }
}

/** What the decade that starts in [year] is called: "90s", "00s". */
internal fun decade(year: Int, resources: Resources): String = resources.getString(R.string.mix_builder_decade, year % 100)
