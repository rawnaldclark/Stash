package com.stash.core.data.mix.v2

import com.stash.core.data.genre.GenreNormalizer
import com.stash.core.data.mix.GenreCatalog
import com.stash.core.data.mix.MoodTagMap
import com.stash.core.data.recs.ArtistKey

/**
 * The mix builder's "Say it" line: reads typed words against what Stash knows (the genre menu, moods, years and the
 * listener's own artists) and says what it understood. Plain matching on the phone; nothing is sent anywhere.
 *
 * A word it can't place is handed back as not understood. It is never guessed at.
 */
object SayIt {

    sealed interface Chip {
        data class Genre(val tag: String) : Chip
        data class Mood(val key: String) : Chip
        data class Years(val from: Int, val to: Int) : Chip
        data class Artist(val name: String) : Chip
    }

    data class Read(val chips: List<Chip>, val unknown: List<String>)

    /** Words that ask for nothing by themselves. */
    private val FILLER = setOf(
        "a", "an", "and", "the", "of", "in", "from", "with", "some", "music", "songs", "song", "mix", "playlist", "like",
        "but", "please", "me", "play", "i", "want", "make", "give", "to", "for", "stuff", "tracks", "or", "plus", "era",
        "years", "year", "early", "late", "mid", "vibes", "vibe", "feel", "mood", "that", "is", "s",
    )

    private val RANGE = Regex("""\b((?:19|20)\d{2})\s*(?:-|–|—|to|until|through)\s*((?:19|20)\d{2})\b""")
    private val DECADE = Regex("""(?<![\d])(?:((?:19|20)\d)0|'?(\d)0)'?s\b""")
    private val YEAR = Regex("""\b((?:19|20)\d{2})\b""")
    private val DECADE_WORDS = mapOf(
        "fifties" to 1950, "sixties" to 1960, "seventies" to 1970, "eighties" to 1980, "nineties" to 1990,
        "noughties" to 2000, "aughts" to 2000,
    )

    /** The longest thing looked for in one go ("drum and bass", an artist's name of a few words). */
    private const val LONGEST = 5

    private fun squash(s: String) = MixFit.spoken(s).replace(" ", "")

    /** The genres on the builder's menu. */
    private val menu: Map<String, String> = GenreCatalog.allGenres().associateBy { squash(it) }

    /** A mood's own name, and the words its menu entry lists, when they aren't also a genre on the menu. */
    private val moods: Map<String, String> =
        MoodTagMap.MAP.flatMap { (key, says) -> (says + key).map { squash(it) to key } }
            .filter { it.first !in menu }.reversed().toMap() + MoodTagMap.MAP.keys.associateBy { squash(it) } +
            mapOf("melancholic" to "melancholy", "chilled" to "chill", "relaxed" to "chill", "relaxing" to "chill")
                .filterValues { it in MoodTagMap.MAP }

    /**
     * Every genre that can be typed: the menu's, and the wider list Stash already reads Last.fm tags by ("disco",
     * "grunge", "new wave" and their other spellings), which the menu has no room for. A word that is a mood stays
     * a mood; a menu genre stays itself ("rap" is not folded into hip-hop here).
     */
    private val genres: Map<String, String> = run {
        val named = GenreNormalizer.genres.associateBy { squash(it) }.filterKeys { it.isNotEmpty() && it !in moods } + menu
        // Another spelling is only needed when its words are not genres already: "lofi hip hop" stays two picks.
        fun alreadyRead(words: List<String>): Boolean {
            if (words.isEmpty()) return true
            if (words[0] in FILLER) return alreadyRead(words.drop(1))
            return (1..words.size).any { n -> words.take(n).joinToString("") in named && alreadyRead(words.drop(n)) }
        }
        val spelled = GenreNormalizer.SYNONYMS
            .filterKeys { !alreadyRead(MixFit.spoken(it).split(' ').filter { w -> w.isNotEmpty() }) }
            .mapKeys { squash(it.key) }.filterKeys { it.isNotEmpty() && it !in moods }
        spelled + named
    }

    fun read(text: String, artists: Collection<String> = emptyList()): Read {
        val chips = ArrayList<Chip>()
        var rest = " " + text.lowercase() + " "

        // Years first: their digits and dashes mean nothing to the word matching below.
        RANGE.findAll(rest).forEach { m ->
            val a = m.groupValues[1].toInt()
            val b = m.groupValues[2].toInt()
            chips += Chip.Years(minOf(a, b), maxOf(a, b))
        }
        rest = RANGE.replace(rest, " ")
        DECADE.findAll(rest).forEach { m ->
            val start = m.groupValues[1].takeIf { it.isNotEmpty() }?.let { it.toInt() * 10 }
                ?: m.groupValues[2].toInt().let { d -> if (d <= 2) 2000 + d * 10 else 1900 + d * 10 }
            chips += Chip.Years(start, start + 9)
        }
        rest = DECADE.replace(rest, " ")
        YEAR.findAll(rest).forEach { m -> chips += Chip.Years(m.groupValues[1].toInt(), m.groupValues[1].toInt()) }
        rest = YEAR.replace(rest, " ")

        val byKey = artists.associateBy { ArtistKey.of(it) }.filterKeys { it.length >= 2 }
        val words = MixFit.spoken(rest).split(' ').filter { it.isNotEmpty() }
        val unknown = ArrayList<String>()
        var i = 0
        while (i < words.size) {
            var took = 0
            for (n in minOf(LONGEST, words.size - i) downTo 1) {
                val run = words.subList(i, i + n)
                val key = run.joinToString("")
                val chip: Chip? = genres[key]?.let { Chip.Genre(it) }
                    ?: moods[key]?.let { Chip.Mood(it) }
                    ?: DECADE_WORDS[key]?.let { Chip.Years(it, it + 9) }
                    ?: byKey[ArtistKey.of(run.joinToString(" "))]?.let { Chip.Artist(it) }
                if (chip != null) {
                    chips += chip
                    took = n
                    break
                }
            }
            if (took == 0) {
                if (words[i] !in FILLER) unknown += words[i]
                took = 1
            }
            i += took
        }
        // Several spans of years make one: the mix has one slider.
        val years = chips.filterIsInstance<Chip.Years>()
        val one = if (years.size > 1) listOf(Chip.Years(years.minOf { it.from }, years.maxOf { it.to })) else years
        return Read((chips.filter { it !is Chip.Years } + one).distinct(), unknown.distinct())
    }
}
