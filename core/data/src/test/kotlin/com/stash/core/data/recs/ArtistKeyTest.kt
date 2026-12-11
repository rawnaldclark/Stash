package com.stash.core.data.recs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtistKeyTest {

    @Test fun `spellings of one name are one key`() {
        assertEquals(ArtistKey.of("bsd.u"), ArtistKey.of("[bsd.u]"))
        assertEquals(ArtistKey.of("bsd.u"), ArtistKey.of("BSD.U"))
        assertEquals(ArtistKey.of("The Beatles"), ArtistKey.of("Beatles"))
        assertEquals(ArtistKey.of("Simon & Garfunkel"), ArtistKey.of("Simon and Garfunkel"))
    }

    @Test fun `names in other scripts and symbols keep their characters`() {
        assertEquals("坂本龍一", ArtistKey.of("坂本龍一"))
        assertEquals("✝✝✝", ArtistKey.of("✝✝✝"))
    }

    @Test fun `a name made of punctuation is never the empty key`() {
        // "†" is punctuation to Unicode: stripped like a dot, it would leave "", equal to every other such name.
        assertEquals("†††", ArtistKey.of("†††"))
        assertNotEquals(ArtistKey.of("†††"), ArtistKey.of("!!!"))
    }

    @Test fun `a credit's names are each a key, the whole credit first`() {
        val keys = ArtistKey.creditKeys("MF DOOM feat. Ghostface Killah")
        assertEquals(ArtistKey.of("MF DOOM feat. Ghostface Killah"), keys.first())
        assertTrue("mfdoom" in keys)
        assertTrue("ghostfacekillah" in keys)
    }

    @Test fun `a comma credit splits on its ampersand too`() {
        val keys = ArtistKey.creditKeys("Bicep, Lauren Duffus & Soarr")
        assertTrue(keys.containsAll(listOf("bicep", "laurenduffus", "soarr")))
    }

    @Test fun `an ampersand alone is a band's name, not two credits`() {
        assertEquals(listOf(ArtistKey.of("Kool & The Gang")), ArtistKey.creditKeys("Kool & The Gang"))
        assertEquals(listOf(ArtistKey.of("Hope Sandoval & The Warm Inventions")), ArtistKey.creditKeys("Hope Sandoval & The Warm Inventions"))
    }

    @Test fun `a bracketed second name counts as a name`() {
        val keys = ArtistKey.creditKeys("✝✝✝ (Crosses)")
        assertTrue("crosses" in keys)
        assertTrue("✝✝✝" in keys)
    }

    @Test fun `the name rules make a feature credit the artist's own`() {
        val doom = ArtistFamily.byName("MF DOOM")
        assertTrue("MF DOOM feat. Ghostface Killah" in doom)
        assertTrue("mf doom" in doom)
        assertTrue("Ghostface Killah" !in doom)
        assertTrue("Madlib" !in doom)
    }
}
