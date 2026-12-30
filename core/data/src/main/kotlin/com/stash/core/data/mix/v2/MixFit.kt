package com.stash.core.data.mix.v2

import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.lastfm.LastFmTag
import com.stash.core.data.mix.MoodTagMap
import com.stash.core.data.recs.SongKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.pow

/**
 * One thing a mix was asked for. [says] are the Last.fm tags that say it: a genre says itself; a mood says the tags
 * its menu entry lists ([MoodTagMap]).
 */
data class Word(val label: String, val says: List<String>, val isMood: Boolean = false)

/** One of the listener's songs a mix should sound like. */
data class Seed(val artist: String, val title: String)

/** What a v2 mix was asked for. [seeds]: the mix also draws on the songs played alongside these. With [blend], two genres take turns; without, a song has to be every genre at once. */
data class MixPicks(
    val genres: List<String> = emptyList(),
    val moods: List<String> = emptyList(),
    val years: IntRange? = null,
    val blend: Boolean = false,
    val seeds: List<Seed> = emptyList(),
) {
    val words: List<Word>
        get() = genres.map { Word(it, MixFit.spellings(it)) } +
            moods.mapNotNull { m -> MoodTagMap.MAP[m]?.let { Word(m, it, isMood = true) } }

    /** Names the recipe for the daily shuffle: the same picks give the same key in any order. */
    val key: String
        get() = (
            genres.sorted() + moods.sorted().map { "~$it" } + listOfNotNull(years?.let { "${it.first}-${it.last}" }) +
                seeds.map { "=" + SongKey.of(it.artist, it.title) }.sorted()
            ).joinToString("+") + if (blend) "/blend" else ""

    companion object {
        /** A recipe's "sounds like" songs, stored as a JSON list of {artist, title}; none when it can't be read. */
        fun seedsOf(json: String): List<Seed> = runCatching {
            Json.parseToJsonElement(json).jsonArray.mapNotNull { e ->
                val o = e.jsonObject
                val artist = o["artist"]?.jsonPrimitive?.content.orEmpty()
                val title = o["title"]?.jsonPrimitive?.content.orEmpty()
                if (artist.isBlank() || title.isBlank()) null else Seed(artist, title)
            }
        }.getOrDefault(emptyList())

        /** [seeds] as a recipe stores them. */
        fun seedsJson(seeds: List<Seed>): String = if (seeds.isEmpty()) "" else buildJsonArray {
            seeds.forEach { s -> add(buildJsonObject { put("artist", s.artist); put("title", s.title) }) }
        }.toString()

        /** The artists a recipe leaves out, as they were picked; none when it can't be read. */
        fun leaveOutOf(json: String): List<String> = runCatching {
            Json.parseToJsonElement(json).jsonArray.mapNotNull { it.jsonPrimitive.content.trim().ifEmpty { null } }
        }.getOrDefault(emptyList())

        /** [artists] as a recipe stores them. */
        fun leaveOutJson(artists: List<String>): String =
            if (artists.isEmpty()) "" else buildJsonArray { artists.forEach { add(it) } }.toString()

        /** What a stored recipe asks for. */
        fun of(recipe: StashMixRecipeEntity): MixPicks {
            fun list(csv: String) = csv.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val from = recipe.eraStartYear ?: recipe.eraEndYear
            return MixPicks(
                genres = list(recipe.includeTagsCsv),
                moods = list(recipe.moodKeysCsv),
                years = from?.let { it..(recipe.eraEndYear ?: it) },
                blend = recipe.blend,
                seeds = seedsOf(recipe.seedTracksJson),
            )
        }
    }
}

/**
 * Whether a song is what a mix asked for, read from the song's own Last.fm tags.
 *
 * v1 never asked: a song was in a mix because it was on one pick's top list, so a mix of two things played one and
 * then the other. Here every pick has to be carried by the song itself, and a song strong in one pick and missing
 * another scores nothing.
 */
object MixFit {

    /** Only a song's leading tags count: far down the list is where the stray ones are. */
    const val LEADING = 12

    /** A leading tag still has to be used this much, against the song's most used tag, to count. */
    const val MIN_WEIGHT = 0.1f

    /**
     * A mood is rarely among a song's most used tags (people tag the genre first), so a leading tag that says the
     * mood counts from far less use than a genre's has to have.
     */
    const val MOOD_MIN_WEIGHT = 0.02f

    /** A song with fewer tags of its own than this is also read by its artist's tags. */
    const val OWN_TAGS = 3

    /** An artist's tag says less about one song than the song's own tag does. */
    const val ARTIST_SHARE = 0.6f

    /** Lower case, "&" as "and", everything else that isn't a letter or a digit as a space. */
    fun spoken(tag: String): String {
        // The same few thousand tags are read over and over (every song against every pick), so answers are kept.
        if (kept.size > KEEP) kept.clear()
        return kept.getOrPut(tag) {
            tag.lowercase().replace("&", " and ").map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("")
                .trim().split(SPACES)
                // "rock n roll", "r n b": a lone n is "and". And the two run-together spellings Last.fm mostly uses.
                .joinToString(" ") { if (it == "n") "and" else SHORT[it] ?: it }
        }
    }

    private val kept = java.util.concurrent.ConcurrentHashMap<String, String>()
    private const val KEEP = 20_000
    private val SPACES = Regex(" +")

    private val SHORT = mapOf("rnb" to "r and b", "dnb" to "drum and bass")

    /** The tags to ask Last.fm for a genre's lists by: its name, and its run-together spelling when it has one. */
    fun spellings(genre: String): List<String> =
        listOf(genre) + SHORT.filterValues { it == spoken(genre) }.keys

    /**
     * True when [tag] names [word]: the same words ("hip hop" and "hip-hop", "lofi" and "lo-fi"), or [word] as whole
     * words inside it ("indie rock" says "rock"; "dubstep" does not say "dub").
     */
    fun says(tag: String, word: String): Boolean {
        val t = spoken(tag)
        val w = spoken(word)
        if (w.isEmpty() || t.isEmpty()) return false
        if (t.replace(" ", "") == w.replace(" ", "")) return true
        return " $t ".contains(" $w ")
    }

    private val YEAR = Regex("(19|20)[0-9][0-9]")
    private val DECADE = Regex("((19|20)?[0-9]0)'?s")

    /**
     * True when [tag] names a year inside [span], or a decade that lies wholly inside it ("1994", "90s", "1990s",
     * "00s"). A two-digit decade from the 30s on is the 1900s'; "00s", "10s" and "20s" are the 2000s'.
     */
    fun saysYears(tag: String, span: IntRange): Boolean {
        val t = tag.trim().lowercase()
        if (YEAR.matches(t)) return t.toInt() in span
        val m = DECADE.matchEntire(t) ?: return false
        val digits = m.groupValues[1]
        val start = if (digits.length == 4) digits.toInt() else digits.toInt().let { if (it >= 30) 1900 + it else 2000 + it }
        return start >= span.first && start + 9 <= span.last
    }

    /**
     * True when the year or decade [tags] name most is inside [span]. People tag loosely (a 1975 song played all
     * through the 80s carries "80s" too, under its "70s"), so only the most used of a song's date tags is read.
     */
    fun datedIn(tags: List<LastFmTag>, span: IntRange): Boolean = dateOf(tags)?.let { saysYears(it.name, span) } == true

    /** True when [tags] name a year or decade and the one they name most is not inside [span]. */
    fun datedOutside(tags: List<LastFmTag>, span: IntRange): Boolean = dateOf(tags)?.let { !saysYears(it.name, span) } == true

    private fun dateOf(tags: List<LastFmTag>): LastFmTag? =
        tags.filter { t -> t.name.trim().lowercase().let { YEAR.matches(it) || DECADE.matches(it) } }.maxByOrNull { it.weight }

    /** The decade tags Last.fm lists songs under for the decades wholly inside [span]: "90s" for 1990 to 1999. */
    fun decadesIn(span: IntRange): List<String> =
        ((span.first + 9) / 10 * 10..span.last - 9 step 10).map { (it % 100).toString().padStart(2, '0') + "s" }

    /** The tags a song is read by: its own, and its artist's (counting for less) when it has too few of its own. */
    fun tagsOf(own: List<LastFmTag>, artist: List<LastFmTag>): List<LastFmTag> {
        val mine = own.sortedByDescending { it.weight }.take(LEADING)
        if (mine.size >= OWN_TAGS) return mine
        val theirs = artist.sortedByDescending { it.weight }.take(LEADING).map { it.copy(weight = it.weight * ARTIST_SHARE) }
        return mine + theirs
    }

    /** How strongly [tags] carry [word], 0 to 1; 0 when no tag that counts says it. */
    fun carry(
        tags: List<LastFmTag>,
        word: Word,
        minWeight: Float = if (word.isMood) MOOD_MIN_WEIGHT else MIN_WEIGHT,
    ): Float =
        tags.filter { it.weight >= minWeight && word.says.any { w -> says(it.name, w) } }.maxOfOrNull { it.weight } ?: 0f

    /**
     * How well [tags] fit every word at once: the geometric mean of what each carries, so one missing pick is 0. A
     * mood the song carries at all counts for at least half: how much it is used says little.
     */
    fun fit(tags: List<LastFmTag>, words: List<Word>): Float {
        if (words.isEmpty()) return 0f
        var product = 1.0
        for (w in words) {
            val c = carry(tags, w)
            if (c <= 0f) return 0f
            product *= if (w.isMood) 0.5 + 0.5 * c else c.toDouble()
        }
        return product.pow(1.0 / words.size).toFloat()
    }

    /**
     * The order a mix plays in: best first, at most [perArtist] songs an artist, and an artist never again within
     * [gap] songs. A song that can't be placed yet waits for a later place; one that never can is left out.
     */
    fun <T> spread(ranked: List<T>, artistOf: (T) -> String, limit: Int, perArtist: Int = 2, gap: Int = 5): List<T> {
        val left = ranked.toMutableList()
        val out = ArrayList<T>()
        val count = HashMap<String, Int>()
        while (out.size < limit && left.isNotEmpty()) {
            val recent = out.takeLast(gap).map(artistOf).toSet()
            val i = left.indexOfFirst { artistOf(it) !in recent && (count[artistOf(it)] ?: 0) < perArtist }
            if (i < 0) break
            val next = left.removeAt(i)
            count.merge(artistOf(next), 1, Int::plus)
            out += next
        }
        return out
    }
}
