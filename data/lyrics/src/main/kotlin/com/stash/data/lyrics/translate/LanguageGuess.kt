package com.stash.data.lyrics.translate

import java.lang.Character.UnicodeScript
import java.util.Locale

/**
 * Tells which language lyrics are in, on the phone. The letters settle most of the world's languages by themselves; the
 * ones that share letters are told apart by their words and by which letters stand together
 * (assets/translate/languages.txt, made by tools/lyrics-translation/languages.py: 99% right on four lines it had not seen).
 *
 * Null where it can't tell: too little text, or words of no language it knows. A song in Hindi or Japanese written in our
 * letters is the common one, and a guess there would fetch a model for nothing.
 */
internal class LanguageGuess(table: String) {
    /** What is known of one language: how unlikely each word, letter pair and triple is, and anything else. */
    private class Language(val code: String, val other: Int, val grams: Map<String, Int>)

    private val byScript: Map<String, List<Language>> = table.lineSequence()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { row ->
            val cells = row.split('\t')
            val grams = HashMap<String, Int>(cells.size * 2)
            for (cell in cells.subList(3, cells.size)) {
                val number = cell.indexOfFirst { it in '0'..'9' }
                grams[cell.substring(0, number)] = cell.substring(number).toInt()
            }
            cells[0] to Language(cells[1], cells[2].toInt(), grams)
        }
        .groupBy({ it.first }) { it.second }

    fun guess(lines: List<String>): String? {
        val text = lines.joinToString("\n")
        val letters = HashMap<UnicodeScript, Int>()
        text.codePoints().filter(Character::isLetter).forEach { letters.merge(UnicodeScript.of(it), 1, Int::plus) }
        val latin = letters.remove(UnicodeScript.LATIN) ?: 0
        letters.remove(UnicodeScript.COMMON)
        val others = letters.values.sum()
        // A chorus in English doesn't make a Korean or Japanese song English: a sixth of its letters is enough to say.
        if (others * 6 >= latin + others && others >= MIN_LETTERS / 2) {
            val kana = (letters[UnicodeScript.HIRAGANA] ?: 0) + (letters[UnicodeScript.KATAKANA] ?: 0)
            if (kana > 0 && kana * 10 >= (letters[UnicodeScript.HAN] ?: 0)) return "ja"
            return when (val script = letters.maxByOrNull { it.value }?.key) {
                UnicodeScript.CYRILLIC -> likeliest("cyrillic", text, script)
                UnicodeScript.ARABIC -> likeliest("arabic", text, script)
                UnicodeScript.DEVANAGARI -> likeliest("devanagari", text, script)
                // Written without spaces, so there is no share of known words to go by.
                UnicodeScript.HAN -> likeliest("han", text, script, atLeast = 0.0)
                else -> ALONE[script]
            }
        }
        return if (latin < MIN_LETTERS) null else likeliest("latin", text, UnicodeScript.LATIN)
    }

    /** Whether [line] has anything in [language] to translate: a Korean song's English lines have not. */
    fun couldBe(language: String, line: String): Boolean {
        val scripts = SCRIPTS[language] ?: LATIN
        return line.codePoints().anyMatch { Character.isLetter(it) && UnicodeScript.of(it) in scripts }
    }

    private fun likeliest(group: String, text: String, script: UnicodeScript, atLeast: Double = KNOWN_SHARE): String? {
        val asked = grams(text, script)
        val total = asked.values.sum()
        if (total == 0) return null
        val best = byScript.getValue(group).minBy { language ->
            asked.entries.sumOf { (gram, times) -> times.toLong() * (language.grams[gram] ?: language.other) }
        }
        val known = asked.entries.sumOf { (gram, times) -> if (gram in best.grams) times else 0 }
        return best.code.takeIf { known >= atLeast * total }
    }

    companion object {
        /** Fewer letters than this ("Oh oh oh") say nothing. */
        private const val MIN_LETTERS = 18

        /**
         * How much of a text a language's list has to know. Texts in a language it is for came out at 0.62 and up, and texts
         * in others (Welsh, Swahili, Hindi and Japanese in our letters) at 0.56 and down.
         */
        private const val KNOWN_SHARE = 0.59

        private val LATIN = setOf(UnicodeScript.LATIN)

        private val ALONE = mapOf(
            UnicodeScript.HANGUL to "ko", UnicodeScript.THAI to "th", UnicodeScript.GREEK to "el", UnicodeScript.HEBREW to "he",
            UnicodeScript.GUJARATI to "gu", UnicodeScript.BENGALI to "bn", UnicodeScript.TAMIL to "ta", UnicodeScript.TELUGU to "te",
            UnicodeScript.KANNADA to "kn", UnicodeScript.MALAYALAM to "ml",
        )

        private val SCRIPTS: Map<String, Set<UnicodeScript>> =
            ALONE.entries.associate { (script, language) -> language to setOf(script) } +
                listOf("be", "bg", "ru", "sr", "uk").associateWith { setOf(UnicodeScript.CYRILLIC) } +
                listOf("ar", "fa", "ug", "ur").associateWith { setOf(UnicodeScript.ARABIC) } +
                listOf("hi", "mr").associateWith { setOf(UnicodeScript.DEVANAGARI) } +
                listOf("zh", "zh_hant").associateWith { setOf(UnicodeScript.HAN) } +
                ("ja" to setOf(UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HAN))

        /** The words of [text] in [script], each twice, and their letter pairs and triples. languages.py's grams() is its twin. */
        fun grams(text: String, script: UnicodeScript): Map<String, Int> {
            val out = HashMap<String, Int>()
            for (word in text.lowercase(Locale.ROOT).split(NOT_LETTERS)) {
                if (word.isEmpty() || UnicodeScript.of(word.codePointAt(0)) != script) continue
                val edged = " $word "
                for (n in 2..3) for (i in 0..edged.length - n) out.merge(edged.substring(i, i + n), 1, Int::plus)
                out.merge("=$word", 2, Int::plus)
            }
            return out
        }

        private val NOT_LETTERS = Regex("[^\\p{L}]+")
    }
}
