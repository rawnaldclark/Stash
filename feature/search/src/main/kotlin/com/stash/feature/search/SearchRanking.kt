package com.stash.feature.search

import java.text.Normalizer

/**
 * How well a search result answers what was typed, for putting the Search tab's Songs, Albums
 * and Artists in order. Pure Kotlin (no Android), so every rule is pinned by plain unit tests.
 * Kept in step with the desktop app's `nameMatch` (stash-desktop `ui/src/lib/sources/rank.ts`):
 * the same folding, every typed word as a whole word of the name, and the last word allowed
 * to be the start of one from three letters on (it may still be being typed).
 *
 * What it reads as the same:
 *  - case, accents and a few letters with no accent to strip ("Björk" is "bjork", "Mø" is
 *    "mo", "Straße" is "strasse"), curly and straight apostrophes ("Don't" is "dont");
 *  - punctuation, as a space ("Love, Poetry and Revolution"), except a dot between letters
 *    ("R.E.M." is "rem"); a hyphenated or slashed name also counts joined up ("AC/DC" is
 *    "ac dc" and "acdc", "Jay-Z" is "jay z" and "jayz");
 *  - "&" as "and"; and "the", "a", "an", "and", "of" are never required, so "beatles" finds
 *    "The Beatles" and "simon and garfunkel" finds "Simon & Garfunkel". A query of nothing but
 *    those ("The The") keeps them all.
 *
 * What it does NOT handle (a result is then only kept in the order its source gave it):
 * misspellings ("radiohed"), numbers against words ("2" vs "two"), words run together that
 * the name spells apart ("acdc" does work, "pinkfloyd" doesn't), and a script written without
 * spaces (Japanese, Chinese): there a name's words are its space-separated chunks.
 */
internal object SearchRanking {

    /** The last typed word counts as the start of a word from this many letters on (rank.ts PREFIX_FROM). */
    private const val PREFIX_FROM = 3

    /** Words a query never needs to find; "&" is folded to "and" first. */
    private val STOP_WORDS = setOf("the", "a", "an", "and", "of")

    /** What was typed, as ranking reads it. */
    class Query internal constructor(
        /** The words a result has to have: every folded word typed but the stop-words. */
        val words: List<String>,
        /** Whether [words]' last may match as the start of a word: it is the last typed, from [PREFIX_FROM] letters. */
        internal val lastIsPrefix: Boolean,
    ) {
        val isEmpty: Boolean get() = words.isEmpty()
    }

    /**
     * How one result answers a [Query]: [found] of its [wanted] words. Ordered best first by
     * [tier], then by how many words were found:
     *  3  the name is what was typed, alone or with its artist either way round, and before any
     *     bracket, " - " or colon ("hey jude" for "Hey Jude - Remastered 2015", "blinding lights
     *     the weeknd" for "Blinding Lights" by The Weeknd);
     *  2  every typed word is a word of it (its title, artist or album);
     *  1  as 2, but the last typed word only starts one of its words ("radioh");
     *  0  some typed words are missing; more found ranks higher, none found ranks last.
     */
    data class Match(val found: Int, val wanted: Int, val exact: Boolean, val byPrefix: Boolean) : Comparable<Match> {
        val complete: Boolean get() = wanted > 0 && found == wanted
        val tier: Int get() = when {
            !complete -> 0
            exact -> 3
            !byPrefix -> 2
            else -> 1
        }

        override fun compareTo(other: Match): Int = compareValuesBy(this, other, { it.tier }, { it.found })
    }

    /** [typed] as a [Query]. */
    fun query(typed: String): Query {
        val all = words(typed)
        val wanted = meaningful(all)
        val last = all.lastOrNull()
        return Query(wanted, lastIsPrefix = last != null && last.length >= PREFIX_FROM && wanted.lastOrNull() == last)
    }

    /**
     * How [name] (a title, an artist's name), with [others] (the artist, the album), answers
     * [query]. Every field's words count toward the typed words ("beatles yesterday" is found in
     * "Yesterday" by The Beatles); exact means the name alone, or the name and the first of
     * [others] either way round, is what was typed.
     */
    fun match(query: Query, name: String, others: List<String> = emptyList()): Match {
        if (query.isEmpty) return Match(found = 0, wanted = 0, exact = false, byPrefix = false)
        val pool = (matchable(name) + others.flatMap(::matchable)).toMutableList()
        var found = 0
        var byPrefix = false
        query.words.forEachIndexed { i, word ->
            var at = pool.indexOf(word)
            if (at < 0 && query.lastIsPrefix && i == query.words.lastIndex) {
                at = pool.indexOfFirst { it.startsWith(word) }
                if (at >= 0) byPrefix = true
            }
            if (at >= 0) {
                found++
                pool.removeAt(at)
            }
        }
        val first = others.firstOrNull()
        val exact = found == query.words.size && !byPrefix && titleForms(name).any { title ->
            sameWords(title, query) ||
                (first != null && (sameWords("$title $first", query) || sameWords("$first $title", query)))
        }
        return Match(found, query.words.size, exact, byPrefix)
    }

    /**
     * [name], and [name] before its first bracket, " - " or colon: "Hey Jude - Remastered 2015"
     * is "Hey Jude" as typed, as a cover titled "Hey Jude" is, and the two then keep their
     * source's order; "Love, Poetry And Revolution: A Journey Through..." is what was typed.
     */
    private fun titleForms(name: String): List<String> {
        val cut = TITLE_TAIL.find(name)?.range?.first ?: return listOf(name)
        val base = name.substring(0, cut)
        return if (base.isBlank()) listOf(name) else listOf(name, base)
    }

    private fun sameWords(text: String, query: Query) = meaningful(words(text)) == query.words

    /** [items] best first by [matchOf]; results that answer alike keep the order they came in. */
    fun <T> rank(items: List<T>, matchOf: (T) -> Match): List<T> =
        items.map { it to matchOf(it) }
            .withIndex()
            .sortedWith(compareByDescending<IndexedValue<Pair<T, Match>>> { it.value.second }.thenBy { it.index })
            .map { it.value.first }

    /** [text]'s words: folded ([fold]) and split at anything that is not a letter or a digit. */
    internal fun words(text: String): List<String> = fold(text).split(NON_WORD).filter { it.isNotEmpty() }

    /** [words] without the stop-words, or all of them when that is all there is. */
    private fun meaningful(words: List<String>): List<String> = words.filterNot { it in STOP_WORDS }.ifEmpty { words }

    /**
     * [text]'s words for finding typed ones in: each chunk between spaces split at punctuation,
     * plus the chunk joined up, so "AC/DC" holds "ac", "dc" and "acdc", and "Dr.Dre" holds "dr",
     * "dre" and "drdre".
     */
    private fun matchable(text: String): List<String> = fold(text, joinDots = false).split(WHITESPACE).flatMap { chunk ->
        val parts = chunk.split(NON_WORD).filter { it.isNotEmpty() }
        if (parts.size > 1) parts + parts.joinToString("") else parts
    }

    private fun fold(text: String, joinDots: Boolean = true): String {
        var s = Normalizer.normalize(text, Normalizer.Form.NFKD).replace(MARKS, "").lowercase()
        for ((from, to) in LETTER_FOLDS) s = s.replace(from, to)
        s = s.replace(APOSTROPHES, "")
        if (joinDots) s = s.replace(INNER_DOT, "")
        return s.replace("&", " and ")
    }

    private val MARKS = Regex("\\p{M}+")
    private val APOSTROPHES = Regex("['‘’`´]")
    private val INNER_DOT = Regex("(?<=\\p{L})\\.(?=\\p{L})")
    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
    private val WHITESPACE = Regex("\\s+")
    private val TITLE_TAIL = Regex("\\s[-\u2013\u2014]\\s|[(\\[:]")

    /** Letters NFKD leaves whole: no accent to strip, but read as these. */
    private val LETTER_FOLDS = listOf(
        "ø" to "o", "æ" to "ae", "œ" to "oe", "ß" to "ss",
        "ł" to "l", "đ" to "d", "ð" to "d", "þ" to "th", "ı" to "i",
    )
}
