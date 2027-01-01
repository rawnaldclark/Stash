package com.stash.core.data.recs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which titles are one song in a mix. On a phone, a House mix held Stardust's song and its radio edit. */
class OneSongTest {

    private fun one(a: Pair<String, String>, b: Pair<String, String>): Boolean {
        val (there, back) = listOf(a to b, b to a).map { (first, second) ->
            OneSong.Once().run { add(first.first, first.second); !add(second.first, second.second) }
        }
        assertEquals("the same either way round: $a, $b", there, back)
        return there
    }

    private fun titles(a: String, b: String) = one("Stardust" to a, "Stardust" to b)

    @Test
    fun `an edit, a remaster and a single version are the song`() {
        val song = "Music Sounds Better With You"
        for (version in listOf(
            "$song - Radio Edit", "$song (Radio Edit)", "$song [radio edit]", "$song Radio Edit", "$song \u2013 Radio Edit", "$song - Edit",
            "$song - Remastered 2011", "$song - 2011 Remaster", "$song - 2011 Remastered Version", "$song 2011 Remaster", "$song (2018 Digital Remaster)",
            "$song - Single Version", "$song - Album Version", "$song - 7\" Edit", "$song - 12\" Mix", "$song - Extended Mix", "$song - Original Mix",
            "$song - 2009 Mix", "$song (Club Mix)", "$song - Stereo", "$song - Live at Wembley", "$song - Acoustic", "$song (feat. Benjamin Diamond) - Radio Edit",
            "$song feat. Benjamin Diamond", "$song - Radio Edit - 2019 Remaster", "Stardust - $song (Official Video)",
        )) assertTrue(version, titles(song, version))
        assertTrue(titles("$song - Radio Edit", "$song - 2011 Remaster"))
    }

    @Test
    fun `a remix is another track, and so is another's remix`() {
        val song = "Music Sounds Better With You"
        for (remix in listOf(
            "$song - Bob Sinclar Remix", "$song (Bob Sinclar Remix)", "$song - Bob Sinclar's Extended Remix", "$song - Remix", "$song (Todd Terje Edit)", "$song - DJ Sneak Mix",
            "$song (Mochakk Rework)", "$song (Bob Sinclar Remix) [Radio Edit]",
        )) {
            assertFalse(remix, titles(song, remix))
            assertFalse(remix, titles("$song - Radio Edit", remix))
        }
        assertFalse(titles("$song - Bob Sinclar Remix", "$song - DJ Falcon Remix"))
        assertTrue(titles("$song - Bob Sinclar Remix", "$song (Bob Sinclar Extended Mix)"))
        assertTrue(titles("$song - Bob Sinclar Remix", "$song (Bob Sinclar Remix) - Radio Edit"))
        assertTrue(titles("$song - Bob Sinclar Remix - 2011 Remaster", "$song (feat. Benjamin Diamond) [Bob Sinclar Remix]"))
    }

    @Test
    fun `a title keeps what is no version`() {
        assertFalse(titles("Shine On You Crazy Diamond - Pts. 1-5", "Shine On You Crazy Diamond - Pts. 6-9"))
        assertFalse(titles("Concerto - I. Allegro", "Concerto - II. Largo"))
        assertFalse(titles("Live Forever", "Forever"))
        assertFalse(titles("Remix Culture", "Culture"))
        assertFalse(titles("Edit", "Radio Edit"))
        // A song named after its artist, and an upload that starts with the artist's name.
        assertFalse(titles("Stardust - 2009 Remaster", "2009 Remaster"))
        assertTrue(titles("Stardust - 2009 Remaster", "Stardust"))
        assertFalse(titles("Stardust - Radio Edit", "Radio Edit"))
        assertFalse(titles("Stardust - Live Forever", "Stardust - Music Sounds Better With You"))
    }

    @Test
    fun `an artist credited alone or with others is the same one`() {
        assertTrue(one("Stardust" to "Music Sounds Better With You", "Stardust, Alan Braxe, Benjamin Diamond" to "Music Sounds Better with You - Radio Edit"))
        assertTrue(one("MF DOOM feat. Ghostface Killah" to "Angelz", "MF DOOM" to "Angelz"))
        assertFalse(one("Stardust" to "Intro", "The xx" to "Intro"))
    }

    @Test
    fun `without a name nothing is the same song`() {
        assertFalse(one("" to "Track 01", "" to "Track 01"))
        assertFalse(one("Someone" to "", "Someone" to ""))
        assertTrue(one("Someone" to "(Untitled)", "Someone" to "(untitled)"))
        assertFalse(one("Someone" to "(Untitled)", "Someone" to "(Intro)"))
    }

    @Test
    fun `a plain song has the library's own key`() {
        assertEquals(listOf(SongKey.of("Ride", "Vapour Trail")), OneSong.keys("Ride", "Vapour Trail (2001 Remaster)"))
        assertEquals(listOf("ride|vapour trail"), OneSong.keysOfStored("ride|vapour trail"))
    }

    @Test
    fun `the library's songs are known in every version`() {
        val library = listOf(
            "Stardust, Alan Braxe" to "Music Sounds Better With You - Radio Edit", "Modjo" to "Lady (Hear Me Tonight)", "Daft Punk" to "Around the World - Kenlou Mix",
        ).map { SongKey.of(it.first, it.second) }
        val known = library.toSet() + library.flatMap { OneSong.keysOfStored(it) }

        assertTrue(OneSong.isKnown(known, "Stardust", "Music Sounds Better With You"))
        assertTrue(OneSong.isKnown(known, "Stardust", "Music Sounds Better With You - 2018 Remaster"))
        assertFalse(OneSong.isKnown(known, "Stardust", "Music Sounds Better With You - Bob Sinclar Remix"))
        assertTrue(OneSong.isKnown(known, "Modjo", "Lady - Radio Edit"))
        assertTrue(OneSong.isKnown(known, "Daft Punk", "Around the World (Kenlou Mix)"))
        assertFalse("only its remix is there", OneSong.isKnown(known, "Daft Punk", "Around the World"))
    }

    @Test
    fun `a song let go of may come again`() {
        val once = OneSong.Once()
        assertTrue(once.add("Stardust", "Music Sounds Better With You - Radio Edit"))
        assertTrue(once.has("Stardust", "Music Sounds Better With You"))
        once.forget("Stardust", "Music Sounds Better With You - Radio Edit")
        assertTrue(once.add("Stardust", "Music Sounds Better With You"))
    }
}
