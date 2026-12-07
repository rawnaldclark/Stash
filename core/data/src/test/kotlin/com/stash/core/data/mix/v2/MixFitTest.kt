package com.stash.core.data.mix.v2

import com.stash.core.data.lastfm.LastFmTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MixFitTest {

    private fun tags(vararg t: Pair<String, Float>) = t.map { LastFmTag(it.first, it.second) }
    private fun genre(name: String) = Word(name, listOf(name))

    @Test
    fun `a tag says a word spelled another way, or holding it as whole words`() {
        assertTrue(MixFit.says("Hip-Hop", "hip hop"))
        assertTrue(MixFit.says("lofi", "lo-fi"))
        assertTrue(MixFit.says("indie rock", "rock"))
        assertTrue(MixFit.says("lofi hip hop", "hip-hop"))
        assertTrue(MixFit.says("R&B", "r&b"))
        assertTrue(MixFit.says("rnb", "r&b"))
        assertTrue(MixFit.says("r'n'b", "r&b"))
        assertTrue(MixFit.says("liquid dnb", "drum and bass"))
        assertTrue(MixFit.says("drum n bass", "drum and bass"))
    }

    @Test
    fun `a tag that only starts with the word does not say it`() {
        assertFalse(MixFit.says("dubstep", "dub"))
        assertFalse(MixFit.says("popular", "pop"))
        assertFalse(MixFit.says("", "pop"))
    }

    @Test
    fun `a song strong in one pick and missing the other fits nothing`() {
        val words = listOf(genre("shoegaze"), genre("dream pop"))
        assertEquals(0f, MixFit.fit(tags("shoegaze" to 1f, "noise pop" to 0.6f, "indie" to 0.4f), words))
        val both = MixFit.fit(tags("shoegaze" to 1f, "dream pop" to 0.64f, "indie" to 0.4f), words)
        assertEquals(0.8f, both, 0.001f)
    }

    @Test
    fun `a stray tag does not carry a pick`() {
        val song = tags("hip-hop" to 1f, "rap" to 0.8f, "underground" to 0.3f, "shoegaze" to 0.02f)
        assertEquals(0f, MixFit.carry(song, genre("shoegaze")))
    }

    @Test
    fun `a tag beyond the leading twelve does not carry a pick`() {
        val own = (1..12).map { LastFmTag("tag$it", 1f - it * 0.04f) } + LastFmTag("jazz", 0.45f)
        assertEquals(0f, MixFit.carry(MixFit.tagsOf(own, emptyList()), genre("jazz")))
    }

    @Test
    fun `a mood is carried by any tag its menu entry lists`() {
        val melancholy = MixPicks(moods = listOf("melancholy")).words.single()
        assertEquals(0.5f, MixFit.carry(tags("house" to 1f, "sad" to 0.5f, "deep house" to 0.4f), melancholy))
        assertEquals(0f, MixFit.carry(tags("house" to 1f, "happy" to 0.5f, "deep house" to 0.4f), melancholy))
    }

    @Test
    fun `a song with few tags of its own is also read by its artist's, for less`() {
        val read = MixFit.tagsOf(tags("seen live" to 1f), tags("doom metal" to 1f, "sludge" to 0.5f))
        assertEquals(0.6f, MixFit.carry(read, genre("doom metal")), 0.001f)
        val enough = MixFit.tagsOf(tags("a" to 1f, "b" to 0.5f, "c" to 0.4f), tags("doom metal" to 1f))
        assertEquals(0f, MixFit.carry(enough, genre("doom metal")))
    }

    @Test
    fun `a mix has at most two songs an artist and never one artist within five`() {
        val ranked = listOf("a1", "a2", "a3", "b1", "c1", "d1", "e1", "f1", "g1")
        val mix = MixFit.spread(ranked, { it.take(1) }, limit = 9)
        assertEquals(listOf("a1", "b1", "c1", "d1", "e1", "f1", "a2", "g1"), mix)
    }

    @Test
    fun `the same picks in another order are the same recipe`() {
        assertEquals(
            MixPicks(genres = listOf("dub", "reggae"), moods = listOf("chill")).key,
            MixPicks(genres = listOf("reggae", "dub"), moods = listOf("chill")).key,
        )
    }

    @Test
    fun `a tag names the years when it is a year or a whole decade inside them`() {
        val nineties = 1990..1999
        assertTrue(MixFit.saysYears("1994", nineties))
        assertTrue(MixFit.saysYears("90s", nineties))
        assertTrue(MixFit.saysYears("1990s", nineties))
        assertTrue(MixFit.saysYears("90's", nineties))
        assertFalse(MixFit.saysYears("80s", nineties))
        assertFalse(MixFit.saysYears("2004", nineties))
        assertFalse(MixFit.saysYears("90s rock", nineties))
        // A decade tag says nothing about a few years of it.
        assertFalse(MixFit.saysYears("90s", 1994..1997))
        assertTrue(MixFit.saysYears("1995", 1994..1997))
        assertTrue(MixFit.saysYears("00s", 2000..2009))
        assertTrue(MixFit.saysYears("10s", 2000..2029))
        assertEquals(listOf("90s"), MixFit.decadesIn(nineties))
        assertEquals(listOf("00s", "10s"), MixFit.decadesIn(1995..2019))
        assertEquals(emptyList<String>(), MixFit.decadesIn(1994..1997))
    }

    @Test
    fun `a song is dated by the date tag it carries most`() {
        fun t(vararg p: Pair<String, Float>) = p.map { LastFmTag(it.first, it.second) }
        assertTrue(MixFit.datedIn(t("rock" to 1f, "80s" to 0.6f, "classic rock" to 0.5f), 1980..1989))
        // Played all through the 80s, and tagged so, but a 70s song first.
        assertFalse(MixFit.datedIn(t("classic rock" to 1f, "70s" to 0.5f, "80s" to 0.2f), 1980..1989))
        assertFalse(MixFit.datedIn(t("rock" to 1f, "classic rock" to 0.5f), 1980..1989))
    }
}
