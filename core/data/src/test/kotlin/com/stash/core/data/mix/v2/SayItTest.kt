package com.stash.core.data.mix.v2

import com.stash.core.data.mix.v2.SayIt.Chip
import org.junit.Assert.assertEquals
import org.junit.Test

class SayItTest {

    @Test
    fun `genres the menu has no room for are understood too, by their other spellings as well`() {
        assertEquals(listOf(Chip.Genre("disco"), Chip.Years(1970, 1979)), SayIt.read("disco from the 70s").chips)
        assertEquals(listOf(Chip.Genre("new wave")), SayIt.read("new wave").chips)
        assertEquals(listOf(Chip.Genre("drum and bass")), SayIt.read("dnb").chips)
        assertEquals(listOf(Chip.Genre("trip-hop")), SayIt.read("trip hop").chips)
        assertEquals(listOf(Chip.Genre("rap")), SayIt.read("rap").chips)
        assertEquals(listOf(Chip.Mood("chill")), SayIt.read("chillout").chips)
        assertEquals(emptyList<String>(), SayIt.read("grunge and post-punk and psychedelic rock").unknown)
    }

    @Test
    fun `a genre and a decade are read`() {
        val read = SayIt.read("shoegaze from the 80s")
        assertEquals(listOf(Chip.Genre("shoegaze"), Chip.Years(1980, 1989)), read.chips)
        assertEquals(emptyList<String>(), read.unknown)
    }

    @Test
    fun `a genre is read however it is spelled`() {
        assertEquals(listOf(Chip.Genre("lo-fi"), Chip.Genre("hip-hop")), SayIt.read("lofi hip hop").chips)
        assertEquals(listOf(Chip.Genre("drum and bass")), SayIt.read("Drum & Bass").chips)
        assertEquals(listOf(Chip.Genre("r&b")), SayIt.read("some R&B please").chips)
    }

    @Test
    fun `the longer genre wins over the shorter one inside it`() {
        assertEquals(listOf(Chip.Genre("indie rock")), SayIt.read("indie rock").chips)
        assertEquals(listOf(Chip.Genre("dream pop"), Chip.Genre("pop")), SayIt.read("dream pop and pop").chips)
    }

    @Test
    fun `a mood is read by its name or by a word its menu entry lists`() {
        assertEquals(listOf(Chip.Mood("melancholy"), Chip.Genre("hip-hop")), SayIt.read("sad hip-hop").chips)
        assertEquals(listOf(Chip.Mood("chill"), Chip.Genre("house")), SayIt.read("chill house").chips)
    }

    @Test
    fun `a word that is both a genre and a mood's word is the genre`() {
        assertEquals(listOf(Chip.Genre("ambient")), SayIt.read("ambient").chips)
        assertEquals(listOf(Chip.Genre("soul")), SayIt.read("soul").chips)
    }

    @Test
    fun `years are read as a span, a decade, a word or one year`() {
        assertEquals(listOf(Chip.Years(1994, 2003)), SayIt.read("1994-2003").chips)
        assertEquals(listOf(Chip.Years(1994, 2003)), SayIt.read("2003 to 1994").chips)
        assertEquals(listOf(Chip.Years(1990, 1999)), SayIt.read("1990s").chips)
        assertEquals(listOf(Chip.Years(2010, 2019)), SayIt.read("'10s").chips)
        assertEquals(listOf(Chip.Years(1990, 1999)), SayIt.read("nineties").chips)
        assertEquals(listOf(Chip.Years(1977, 1977)), SayIt.read("1977").chips)
    }

    @Test
    fun `two decades make one span`() {
        assertEquals(listOf(Chip.Genre("punk"), Chip.Years(1970, 1989)), SayIt.read("70s and 80s punk").chips)
    }

    @Test
    fun `one of the listener's artists is read by name`() {
        val read = SayIt.read("jazz like MF DOOM", artists = listOf("MF DOOM", "Slowdive"))
        assertEquals(listOf(Chip.Genre("jazz"), Chip.Artist("MF DOOM")), read.chips)
    }

    @Test
    fun `a word it can't place is handed back, not guessed`() {
        val read = SayIt.read("shoegaze for rainy bicycles")
        assertEquals(listOf(Chip.Genre("shoegaze")), read.chips)
        assertEquals(listOf("rainy", "bicycles"), read.unknown)
    }

    @Test
    fun `nothing typed is nothing read`() {
        assertEquals(SayIt.Read(emptyList(), emptyList()), SayIt.read("   "))
    }

    @Test fun `the newer feels are understood`() {
        assertEquals(listOf(Chip.Mood("drive")), SayIt.read("drive").chips)
        assertEquals(listOf(Chip.Mood("workout")), SayIt.read("workout").chips)
        assertEquals(listOf(Chip.Mood("sleep")), SayIt.read("sleep").chips)
    }
}
