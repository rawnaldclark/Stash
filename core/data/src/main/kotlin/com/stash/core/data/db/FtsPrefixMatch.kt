package com.stash.core.data.db

/**
 * A `tracks_fts MATCH` for text someone is still typing: every word must be in the song (its title, artist or
 * album), the last one only as the start of a word, so "frank nigh" finds "Nights" by Frank Ocean before
 * "nights" is typed out. Null when the text holds no word to look for.
 *
 * The typed text never reaches the query syntax. It is cut into words of letters and digits (any script, with
 * their accents), much as the index's unicode61 tokenizer cuts the songs, and each word goes inside double
 * quotes, where full-text search reads it as a plain word. Quotes, asterisks, hyphens (NOT), colons (column
 * filters), parentheses and carets are separators like spaces, and AND, OR, NOT and NEAR are ordinary words.
 * The only operator in the result is the prefix star this function adds itself.
 */
internal fun ftsPrefixMatch(text: String): String? {
    val words = mutableListOf<String>()
    val word = StringBuilder()
    var i = 0
    while (i < text.length) {
        val c = text.codePointAt(i)
        if (isWordPart(c)) {
            word.appendCodePoint(c)
        } else if (word.isNotEmpty()) {
            words += word.toString()
            word.setLength(0)
        }
        i += Character.charCount(c)
    }
    if (word.isNotEmpty()) words += word.toString()
    if (words.isEmpty()) return null
    return words.withIndex().joinToString(" ") { (index, w) ->
        if (index == words.lastIndex) "\"$w*\"" else "\"$w\""
    }
}

/** Letters and digits of any script, and the accents that combine with them. */
private fun isWordPart(codePoint: Int): Boolean =
    Character.isLetterOrDigit(codePoint) || when (Character.getType(codePoint)) {
        Character.NON_SPACING_MARK.toInt(),
        Character.COMBINING_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt(),
        -> true
        else -> false
    }
