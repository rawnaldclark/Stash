package com.stash.feature.library.mixbuilder

/** What a feel is called on its tile and its chip. */
fun moodLabel(key: String): String = key.replaceFirstChar { it.uppercase() }

internal fun genreLabel(tag: String): String = SPELLED[tag] ?: tag.replaceFirstChar { it.uppercase() }

/** Genre names that are not written as a capital and small letters. */
private val SPELLED = mapOf("idm" to "IDM", "r&b" to "R&B", "k-pop" to "K-pop")

/** "90s", "70s to 90s" when the years are whole decades; the years themselves otherwise. */
internal fun whenLabel(from: Int, to: Int?): String {
    val end = to ?: from
    fun dec(y: Int) = "%02ds".format(y % 100)
    return when {
        from % 10 == 0 && end % 10 == 9 -> if (end - from == 9) dec(from) else "${dec(from)} to ${dec(end - 9)}"
        from == end -> "$from"
        else -> "$from to $end"
    }
}
