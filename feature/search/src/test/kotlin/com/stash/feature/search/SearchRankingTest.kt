package com.stash.feature.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SearchRanking] on a broad set of searches people type: exact and partial album titles,
 * artist names, a song with its artist, compilations, box sets with subtitles, accents and
 * other scripts, "&" against "and", one word, and what it doesn't handle (misspellings).
 * Each case lists results in the order a catalog might send them, the one asked for NOT
 * first, and names the one that must come out on top. Every case is also held to the
 * ranking's properties ([assertRankingProperties]): complete before partial, none-matching
 * last, never a result with fewer typed words above one with more, and ties in the order
 * they came.
 */
class SearchRankingTest {

    /** A result: its name (title, artist's name) and the other fields that count (artist, album). */
    private data class R(val name: String, val others: List<String>) {
        constructor(name: String, vararg others: String) : this(name, others.toList())
        override fun toString() = (listOf(name) + others).joinToString(" / ")
    }

    private data class Case(val kind: String, val query: String, val results: List<R>, val best: String)

    private fun case(kind: String, query: String, best: String, vararg results: R) = Case(kind, query, results.toList(), best)

    private val cases = listOf(
        // ── exact album titles ────────────────────────────────────────────────────────────────
        case(
            "album, box set with a subtitle", "love poetry and revolution",
            "Love, Poetry And Revolution: A Journey Through The British Psychedelic And Underground Scenes 1966 - 1972",
            R("Revolution", "The Beatles"), R("Love", "The Cult"), R("Poetry", "Lights"),
            R("Love, Poetry And Revolution: A Journey Through The British Psychedelic And Underground Scenes 1966 - 1972", "Various Artists"),
        ),
        case(
            "album, exact over editions and lookalikes", "kind of blue", "Kind Of Blue",
            R("What Kind of Blue Are You?", "Winter"), R("Three Of A Kind", "The Stylistics"),
            R("Kind Of Blue", "Miles Davis"), R("Kind Of Blue (Legacy Edition)", "Miles Davis"),
        ),
        case(
            "album", "ok computer", "OK Computer",
            R("Computer World", "Kraftwerk"), R("OK Computer OKNOTOK 1997 2017", "Radiohead"), R("OK Computer", "Radiohead"),
        ),
        case(
            "album, stop-words typed", "the dark side of the moon", "The Dark Side of the Moon",
            R("Dark Side", "Various"), R("Moon Safari", "Air"), R("The Dark Side of the Moon", "Pink Floyd"),
        ),
        case(
            "album with a deluxe twin", "abbey road", "Abbey Road",
            R("Road", "Someone"), R("Abbey Road", "The Beatles"), R("Abbey Road (Super Deluxe Edition)", "The Beatles"),
        ),
        case(
            "album, one word", "rumours", "Rumours",
            R("Rumours of War", "Iron Maiden"), R("Rumours", "Fleetwood Mac"),
        ),
        case(
            "album, one word with a numbered twin", "thriller", "Thriller",
            R("Thriller 25 (Super Deluxe Edition)", "Michael Jackson"), R("Thrill", "Someone"), R("Thriller", "Michael Jackson"),
        ),
        // ── partial album titles ─────────────────────────────────────────────────────────────
        case(
            "album, words left out", "dark side moon", "The Dark Side of the Moon",
            R("Dark Side", "Various"), R("Moon Safari", "Air"), R("The Dark Side of the Moon", "Pink Floyd"),
        ),
        case(
            "album, last word being typed", "blonde on blo", "Blonde on Blonde",
            R("Blonde", "Frank Ocean"), R("Blonde on Blonde", "Bob Dylan"),
        ),
        case(
            "album, last word being typed", "in rainbo", "In Rainbows",
            R("Rainbow", "Kesha"), R("In Rainbows", "Radiohead"),
        ),
        case(
            "album, one word that starts others", "lemon", "Lemon",
            R("Lemonade", "Beyoncé"), R("Lemon Tree", "Fools Garden"), R("Lemon", "U2"),
        ),
        case(
            "album by title and artist", "kind of blue miles", "Kind Of Blue",
            R("What Kind of Blue Are You?", "Winter"), R("Kind Of Blue", "Miles Davis"),
        ),
        case(
            "album by artist then title", "radiohead kid a", "Kid A",
            R("Kid A Mnesia", "Radiohead"), R("A Kid", "Someone"), R("Kid A", "Radiohead"),
        ),
        // ── artist names ─────────────────────────────────────────────────────────────────────
        case("artist", "radiohead", "Radiohead", R("Radiohead Tribute Band"), R("Thom Yorke"), R("Radiohead")),
        case("artist, without its 'The'", "beatles", "The Beatles", R("Beatles Revival"), R("The Beatles")),
        case("artist made of stop-words", "the the", "The The", R("The Who"), R("Theory of a Deadman"), R("The The")),
        case("artist, 'and' for '&'", "simon and garfunkel", "Simon & Garfunkel", R("Paul Simon"), R("Simon & Garfunkel")),
        case("artist, '&' for 'and'", "mumford & sons", "Mumford & Sons", R("Sons of Kemet"), R("Mumford & Sons")),
        case("artist, '&' typed, commas written", "earth wind & fire", "Earth, Wind & Fire", R("Wind"), R("Earth, Wind & Fire")),
        case("artist, accent left off", "bjork", "Björk", R("Bjorn Again"), R("Björk")),
        case("artist, accent left off", "sigur ros", "Sigur Rós", R("Ros Sereno"), R("Sigur Rós")),
        case("artist, a letter with no accent to strip", "mo", "MØ", R("Moby"), R("MØ")),
        case("artist, dots between letters", "rem", "R.E.M.", R("Remy Ma"), R("R.E.M.")),
        case("artist, dots typed", "r.e.m.", "R.E.M.", R("Remy Ma"), R("R.E.M.")),
        case("artist, slash run together", "acdc", "AC/DC", R("Acid Drinkers"), R("AC/DC")),
        case("artist, slash typed as a space", "ac dc", "AC/DC", R("Acid Drinkers"), R("AC/DC")),
        case("artist, hyphen and a diaeresis", "jay z", "JAŸ-Z", R("Jay Sean"), R("JAŸ-Z")),
        case("artist, hyphen run together", "jayz", "JAŸ-Z", R("Jay Sean"), R("JAŸ-Z")),
        case("artist, apostrophe", "guns n roses", "Guns N' Roses", R("Roses"), R("Guns N' Roses")),
        case("artist, one word", "beyonce", "Beyoncé", R("Beyond"), R("Beyoncé")),
        case("artist, being typed", "radioh", "Radiohead", R("Radio Moscow"), R("Radiohead")),
        // ── a song and its artist ────────────────────────────────────────────────────────────
        case(
            "song + artist", "yesterday beatles", "Yesterday - Remastered 2009",
            R("Yesterday", "Leona Lewis", "Yesterday"), R("Here Comes the Sun", "The Beatles", "Abbey Road"),
            R("Yesterday - Remastered 2009", "The Beatles", "Help!"),
        ),
        case(
            "song + artist, artist last", "blinding lights the weeknd", "Blinding Lights",
            R("Blinding Lights (Cover)", "Teddy Swims", "Covers"), R("Lights", "Ellie Goulding", "Lights"),
            R("Blinding Lights", "The Weeknd", "After Hours"),
        ),
        case(
            "song + artist, artist first", "queen bohemian rhapsody", "Bohemian Rhapsody / Queen / A Night at the Opera",
            R("Killer Queen", "Queen", "Sheer Heart Attack"), R("Bohemian Rhapsody", "Pentatonix", "PTX"),
            R("Bohemian Rhapsody", "Queen", "A Night at the Opera"),
        ),
        case(
            "song by its album", "after hours weeknd", "Blinding Lights",
            R("After Hours", "The Velvet Underground", "The Velvet Underground"), R("Blinding Lights", "The Weeknd", "After Hours"),
        ),
        case(
            "song, apostrophe left out", "dont stop me now", "Don't Stop Me Now",
            R("Stop", "Spice Girls", "Spiceworld"), R("Don't Stop Me Now", "Queen", "Jazz"),
        ),
        case(
            "song, curly apostrophe written", "dont stop believin", "Don’t Stop Believin’",
            R("Believe", "Cher", "Believe"), R("Don’t Stop Believin’", "Journey", "Escape"),
        ),
        case(
            "song with a featured credit", "mii channel theme", "Mii Channel Theme (feat. Gabe Nekrutman & Chris Allison)",
            R("Mii Channel Jazz", "The Deku Trio", "Mii Channel Jazz"),
            R("Mii Channel Theme (feat. Gabe Nekrutman & Chris Allison)", "Insaneintherainmusic", "Mii Channel Theme"),
        ),
        // ── compilations and box sets ────────────────────────────────────────────────────────
        case(
            "compilation", "now thats what i call music 100", "NOW That's What I Call Music! 100",
            R("Music", "Madonna"), R("NOW That's What I Call Music! 99", "Various Artists"),
            R("NOW That's What I Call Music! 100", "Various Artists"),
        ),
        case(
            "box set, artist + series", "dylan bootleg series", "The Bootleg Series Vol. 1-3 (Rare & Unreleased) 1961-1991",
            R("Bootleg", "Someone"), R("The Bootleg Series Vol. 1-3 (Rare & Unreleased) 1961-1991", "Bob Dylan"),
        ),
        case(
            "box set by its series", "beatles anthology", "Anthology 1",
            R("Anthology", "Someone Else"), R("Anthology 1", "The Beatles"),
        ),
        // ── other languages and scripts ──────────────────────────────────────────────────────
        case("Icelandic, typed plain", "agaetis byrjun", "Ágætis byrjun", R("Byrjun", "Someone"), R("Ágætis byrjun", "Sigur Rós")),
        case("Icelandic, typed as written", "ágætis byrjun", "Ágætis byrjun", R("Byrjun", "Someone"), R("Ágætis byrjun", "Sigur Rós")),
        case("French", "la vie en rose", "La Vie En Rose", R("Rose", "Someone"), R("La Vie En Rose", "Édith Piaf")),
        case("German ß", "strasse", "Straße", R("Stras", "Someone"), R("Straße", "Herbert Grönemeyer")),
        case("umlauts", "motley crue", "Mötley Crüe", R("Crue Fiction"), R("Mötley Crüe")),
        case("Turkish dotless i", "sila", "Sıla", R("Silas"), R("Sıla")),
        case("Spanish accent + album", "rosalia motomami", "MOTOMAMI", R("El Mal Querer", "Rosalía"), R("MOTOMAMI", "Rosalía")),
        case("Japanese name, spaced", "宇多田ヒカル first love", "First Love", R("Love", "Someone"), R("First Love", "宇多田ヒカル")),
        case("Greek", "ναι", "Ναι", R("Οχι"), R("Ναι")),
    )

    @Test fun `at least forty searches are held to the rules`() {
        assertTrue("only ${cases.size} cases", cases.size >= 40)
    }

    @Test fun `each search puts the asked-for result first`() {
        val wrong = cases.mapNotNull { c ->
            val first = rank(c.query, c.results).first()
            if (c.best == first.name || c.best == first.toString()) null
            else "[${c.kind}] '${c.query}': first was '$first', wanted '${c.best}'"
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test fun `every ranking keeps the properties`() {
        cases.forEach { c -> assertRankingProperties(c.query, c.results) }
        notHandled.forEach { (query, results) -> assertRankingProperties(query, results) }
    }

    @Test fun `the one asked for was not first before ranking`() {
        // Otherwise a case proves nothing about the ranking.
        val idle = cases.filter { it.results.first().name == it.best || it.results.first().toString() == it.best }
        assertTrue(idle.joinToString { "'${it.query}'" }, idle.isEmpty())
    }

    // ── what it does NOT handle: kept in the order they came ─────────────────────────────────

    private val notHandled = listOf(
        "radiohed" to listOf(R("Radio Moscow"), R("Radiohead")),          // a misspelling
        "beatels" to listOf(R("Beat Happening"), R("The Beatles")),       // a misspelling
        "maroon five" to listOf(R("Maroon"), R("Maroon 5")),              // a number written as a word
        "pinkfloyd" to listOf(R("Pink"), R("Pink Floyd")),                // words run together (not hyphenated)
        "pulp fiction soundtrack" to listOf(R("Pulp", "Pulp"), R("Pulp Fiction (Music from the Motion Picture)", "Various Artists")), // "soundtrack" is not in the name
    )

    @Test fun `a misspelling, a number word or words run together find nothing more`() {
        val (typo, typoResults) = notHandled[0]
        assertEquals("a misspelling matches no word", 0, matchOf(typo, typoResults[1]).found)
        assertEquals("so the order is the source's", typoResults, rank(typo, typoResults))
        assertEquals(listOf("Beat Happening", "The Beatles"), rank(notHandled[1].first, notHandled[1].second).map { it.name })
        assertFalse("'five' is not '5'", matchOf("maroon five", R("Maroon 5")).complete)
        assertFalse(matchOf("pinkfloyd", R("Pink Floyd")).complete)
        // Partly handled: two of three words, ahead of one of three.
        assertEquals("Pulp Fiction (Music from the Motion Picture)", rank(notHandled[4].first, notHandled[4].second).first().name)
    }

    // ── the rules, one by one ───────────────────────────────────────────────────────────────

    @Test fun `case, accents, punctuation and apostrophes fold away`() {
        assertEquals(listOf("love", "poetry", "and", "revolution"), SearchRanking.words("Love, Poetry & Revolution"))
        assertEquals(listOf("bjork"), SearchRanking.words("BJÖRK"))
        assertEquals(listOf("dont", "stop"), SearchRanking.words("Don’t Stop"))
        assertEquals(listOf("rem"), SearchRanking.words("R.E.M."))
        assertEquals(listOf("vol", "1"), SearchRanking.words("Vol.1"))
    }

    @Test fun `stop-words are never required, unless they are all there is`() {
        assertEquals(listOf("kind", "blue"), SearchRanking.query("Kind of Blue").words)
        assertEquals(listOf("the", "the"), SearchRanking.query("The The").words)
        assertTrue(matchOf("the beatles", R("Beatles for Sale")).complete)
    }

    @Test fun `the last word counts as a start from three letters only`() {
        assertTrue(matchOf("radioh", R("Radiohead")).complete)
        assertFalse("two letters are too few to guess from", matchOf("ra", R("Radiohead")).complete)
        assertFalse("only the last word may be unfinished", matchOf("radioh kid", R("Radiohead Kid A")).complete)
        assertTrue(matchOf("kid radioh", R("Radiohead Kid A")).complete)
    }

    @Test fun `a word typed twice needs two of it`() {
        assertEquals(1, matchOf("blonde blonde", R("Blonde")).found)
        assertTrue(matchOf("blonde blonde", R("Blonde on Blonde")).complete)
    }

    @Test fun `a whole word ranks above a word only begun`() {
        val ranked = rank("lemon", listOf(R("Lemonade"), R("Lemon Tree")))
        assertEquals("Lemon Tree", ranked.first().name)
    }

    @Test fun `more typed words found ranks higher, none found ranks last`() {
        val ranked = rank(
            "love poetry and revolution",
            listOf(R("Nothing Alike"), R("Revolution"), R("Love Poetry"), R("Love Poetry Revolution Live")),
        )
        assertEquals(listOf("Love Poetry Revolution Live", "Love Poetry", "Revolution", "Nothing Alike"), ranked.map { it.name })
    }

    @Test fun `results that answer alike keep the order they came in`() {
        val same = listOf(R("Yesterday", "Leona Lewis"), R("Yesterday", "The Beatles"), R("Yesterday", "Boyz II Men"))
        assertEquals(same, rank("yesterday", same))
    }

    @Test fun `an empty query leaves the order alone`() {
        val results = listOf(R("B"), R("A"))
        assertEquals(results, rank("  ", results))
        assertEquals(results, rank("!!", results))
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────

    private fun matchOf(query: String, r: R) = SearchRanking.match(SearchRanking.query(query), r.name, r.others)

    private fun rank(query: String, results: List<R>): List<R> {
        val q = SearchRanking.query(query)
        return SearchRanking.rank(results) { SearchRanking.match(q, it.name, it.others) }
    }

    /**
     * The ranking's promises for any list: best first by [SearchRanking.Match], so every
     * complete result before every partial one and every partial one before one with none of
     * the typed words; and results that answer alike in the order they came.
     */
    private fun assertRankingProperties(query: String, results: List<R>) {
        val ranked = rank(query, results)
        val matches = ranked.map { matchOf(query, it) }
        assertEquals("'$query': same results", results.toSet(), ranked.toSet())
        matches.zipWithNext().forEachIndexed { i, (a, b) ->
            assertTrue("'$query': ${ranked[i]} ($a) above ${ranked[i + 1]} ($b)", a >= b)
            if (a.compareTo(b) == 0) {
                assertTrue(
                    "'$query': ${ranked[i]} and ${ranked[i + 1]} answer alike but swapped",
                    results.indexOf(ranked[i]) < results.indexOf(ranked[i + 1]),
                )
            }
        }
        val lastComplete = matches.indexOfLast { it.complete }
        val firstPartial = matches.indexOfFirst { !it.complete }
        if (lastComplete >= 0 && firstPartial >= 0) assertTrue("'$query': a partial above a complete", lastComplete < firstPartial)
        val firstNone = matches.indexOfFirst { it.found == 0 }
        if (firstNone >= 0) assertTrue("'$query': a result with no typed word above one with some", matches.drop(firstNone).all { it.found == 0 })
    }
}
