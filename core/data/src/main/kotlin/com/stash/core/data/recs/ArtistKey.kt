package com.stash.core.data.recs

import java.text.Normalizer
import java.util.Locale

/**
 * One spelling of an artist's name for comparing: "bsd.u", "[bsd.u]" and "BSD.U" are one artist.
 *
 * Letters, digits and symbols are kept (in any script), so "坂本龍一" and "✝✝✝" stay themselves. Spaces and
 * punctuation go, and a leading "the" goes. A name made only of punctuation ("†††" is punctuation to Unicode)
 * keeps its characters instead of becoming empty, because an empty key would equal every other empty key.
 */
object ArtistKey {

    fun of(name: String): String {
        val n = Normalizer.normalize(name, Normalizer.Form.NFKC).lowercase(Locale.ROOT).trim()
            .replace("&", " and ")
            .removePrefix("the ")
        val kept = n.filter { it.isLetterOrDigit() || isSymbol(it) }
        return kept.ifEmpty { n.filterNot { it.isWhitespace() } }
    }

    /**
     * The names inside a credit, each as a key: "MF DOOM feat. Ghostface Killah", "Bicep, Lauren Duffus & Soarr",
     * "✝✝✝ (Crosses)". The whole credit's own key is always first.
     *
     * "&" and "and" split only a credit that also has a comma or a "feat.": on their own they are as often a band's
     * name ("Kool & The Gang", "Simon & Garfunkel") as two credits, and a band split in two would be family with any
     * artist sharing half its name.
     */
    fun creditKeys(credit: String): List<String> {
        val out = linkedSetOf(of(credit))
        val brackets = BRACKET.findAll(credit).map { it.groupValues[1] }.toList()
        val bare = BRACKET.replace(credit, " ").trim()
        if (brackets.isNotEmpty()) {
            out += of(bare)
            brackets.forEach { out += of(it) }
        }
        val hasFeat = FEAT.containsMatchIn(bare) || bare.contains(',')
        val parts = FEAT.split(bare).flatMap { it.split(',') }
            .flatMap { if (hasFeat) AMP.split(it) else listOf(it) }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (parts.size > 1) parts.forEach { out += of(it) }
        return out.filter { it.isNotEmpty() }
    }

    private fun isSymbol(c: Char): Boolean = when (Character.getType(c).toByte()) {
        Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL, Character.OTHER_SYMBOL, Character.MODIFIER_SYMBOL -> true
        else -> false
    }

    private val BRACKET = Regex("""[(\[]([^)\]]+)[)\]]""")
    private val FEAT = Regex("""\s+(?:feat\.?|ft\.?|featuring|with|x|vs\.?)\s+""", RegexOption.IGNORE_CASE)
    private val AMP = Regex("""\s+(?:&|and)\s+""", RegexOption.IGNORE_CASE)
}
