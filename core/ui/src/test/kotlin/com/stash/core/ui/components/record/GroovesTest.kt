package com.stash.core.ui.components.record

import androidx.compose.ui.graphics.Color
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroovesTest {

    @Test fun `focus and no feel leave the grooves round`() {
        assertTrue(GrooveFeel.of("focus").isEmpty())
        assertTrue(GrooveFeel.of(emptyList<String>()).isEmpty())
        assertTrue(GrooveFeel.of("something new").isEmpty())
        assertEquals(0, pointsFor(GrooveFeel.of("focus"), 200f))
    }

    @Test fun `every other feel bends them its own way, the last picked wins`() {
        val feels = listOf("chill", "energetic", "party", "melancholy", "romantic", "drive", "workout", "sleep")
        assertEquals(feels.size, feels.map { GrooveFeel.of(it) }.toSet().size)
        assertEquals(GrooveFeel.of("party"), GrooveFeel.of(listOf("chill", "party")))
    }

    @Test fun `a groove closes on itself`() {
        for (feel in listOf("chill", "energetic", "party", "melancholy", "romantic", "drive", "workout", "sleep")) {
            val waves = GrooveFeel.of(feel)
            val turn = (2 * Math.PI).toFloat()
            for (i in 0..39 step 13) assertEquals(feel, bend(waves, 0f, i), bend(waves, turn, i), .02f)
        }
    }

    @Test fun `the first and last grooves stay nearly round, so none leaves the record`() {
        assertTrue(edge(0, 40f) < .2f)
        assertTrue(edge(39, 40f) < .2f)
        assertTrue(edge(20, 40f) > .95f)
    }

    @Test fun `a small record keeps an even share of every color`() {
        val grooves = List(20) { "red" } + List(20) { "blue" }
        val shown = fitGrooves(grooves, spanPx = 30f, minGapPx = 3f)
        assertEquals(10, shown.size)
        assertEquals(5, shown.count { it == "red" })
        assertEquals(grooves, fitGrooves(grooves, spanPx = 400f, minGapPx = 3f))
    }

    @Test fun `bands put like colors side by side`() {
        val red = Color(0xFFE05050)
        val blue = Color(0xFF5080E0)
        val bands = grooveBands(listOf(red, blue, red, blue), 12)
        assertEquals(12, bands.size)
        // Each band is a shade or two of one color: only one place where red meets blue.
        val isRed = bands.map { it.red > it.blue }
        assertEquals(1, isRed.zipWithNext().count { (a, b) -> a != b })
        assertEquals(6, isRed.count { it })
    }

    @Test fun `neighbors in a band differ a little, so they read as grooves`() {
        val c = Color(0xFF5080E0)
        assertNotEquals(shade(c, 0), shade(c, 1))
        assertTrue(abs(shade(c, 0).blue - shade(c, 1).blue) < .2f)
    }
}
