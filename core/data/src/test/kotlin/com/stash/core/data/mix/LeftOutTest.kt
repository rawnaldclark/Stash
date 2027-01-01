package com.stash.core.data.mix

import com.stash.core.data.mix.v2.MixPicks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LeftOutTest {

    @Test fun `any spelling, and any name in a credit`() {
        val out = LeftOut(listOf("Drake", " "))
        assertTrue("drake" in out)
        assertTrue("Drake & Future" in out)
        assertTrue("Future feat. Drake" in out)
        assertFalse("Drakeo" in out)
        assertFalse("Future" in out)
        assertFalse("" in out)
    }

    @Test fun `nobody left out hands the songs back as they are`() {
        val songs = listOf("Drake", "Future")
        assertSame(songs, LeftOut(emptyList()).keep(songs) { it })
        assertEquals(listOf("Future"), LeftOut(listOf("drake")).keep(songs) { it })
    }

    @Test fun `a recipe keeps them, and one made before has none`() {
        assertEquals(listOf("Drake", "Kanye West"), MixPicks.leaveOutOf(MixPicks.leaveOutJson(listOf("Drake", "Kanye West"))))
        assertEquals(emptyList<String>(), MixPicks.leaveOutOf(""))
        assertEquals(emptyList<String>(), MixPicks.leaveOutOf("not json"))
    }
}
