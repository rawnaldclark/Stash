package com.stash.core.data.radio.v2

import com.stash.core.data.recs.ArtistFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StationPlanTest {

    private fun ns(vararg names: String) = names.mapIndexed { i, n -> Neighbour(n, 1f - i * 0.02f) }

    // MF DOOM's real Last.fm order (12-04): his own other names come first.
    private val doom = SeedNeighbours(
        "MF DOOM", 2.0,
        ns("Viktor Vaughn", "King Geedorah", "Madvillain", "DANGERDOOM", "Madlib", "JJ DOOM", "Ghostface Killah",
            "NehruvianDOOM", "Quasimoto", "Czarface", "Jneiro Jarel", "Aesop Rock", "MF Grimm", "Edan", "Del the Funky Homosapien",
            "Cannibal Ox", "Company Flow", "Lootpack", "Blu & Exile", "Roc Marciano",
            *Array(80) { "Further $it" }), // Last.fm gives 100; the bands are for a full list
    )
    private val doomFamily = setOf("Viktor Vaughn", "King Geedorah", "Madvillain", "DANGERDOOM", "JJ DOOM", "NehruvianDOOM")
    private val isDoomFamily: (String) -> Boolean = { it in doomFamily || it in ArtistFamily.byName("MF DOOM") }

    @Test fun `a seed's family is taken out before ranks are counted`() {
        val ranked = StationPlan.rank(listOf(doom), isDoomFamily, RadioDepth.CLOSE, shuffleSeed = 1)
        val names = ranked.map { it.name }
        assertTrue(doomFamily.none { it in names })
        // Close is ranks 1-12 of what is left: Madlib is rank 1 once the six aliases are out.
        assertTrue("Madlib" in names)
        assertTrue("Roc Marciano" !in names) // rank 14 of what is left
    }

    @Test fun `mixed starts after the closest few`() {
        val ranked = StationPlan.rank(listOf(doom), isDoomFamily, RadioDepth.MIXED, shuffleSeed = 1).map { it.name }
        assertFalse("rank 1 is past Mixed's band", "Madlib" in ranked)
        assertTrue("Czarface" in ranked)
        assertTrue("Roc Marciano" in ranked)
    }

    @Test fun `an artist near several seeds leads`() {
        val a = SeedNeighbours("Slowdive", 1.0, ns("Ride", "Lush", "Chapterhouse", "Pale Saints", "Galaxie 500", "Swervedriver"))
        val b = SeedNeighbours("Mazzy Star", 1.0, ns("Hope Sandoval", "Cowboy Junkies", "Galaxie 500", "Low", "Opal", "Beach House"))
        val ranked = StationPlan.rank(listOf(a, b), { false }, RadioDepth.CLOSE, shuffleSeed = 7)
        assertEquals("Galaxie 500", ranked.first().name)
        assertEquals(setOf("Slowdive", "Mazzy Star"), ranked.first().near)
    }

    @Test fun `the order changes with the day's seed but not within it`() {
        val many = SeedNeighbours("Seed", 1.0, ns(*Array(30) { "Artist $it" }))
        val today = StationPlan.rank(listOf(many), { false }, RadioDepth.MIXED, shuffleSeed = 100).map { it.name }
        assertEquals(today, StationPlan.rank(listOf(many), { false }, RadioDepth.MIXED, shuffleSeed = 100).map { it.name })
        assertNotEquals(today, StationPlan.rank(listOf(many), { false }, RadioDepth.MIXED, shuffleSeed = 101).map { it.name })
    }

    @Test fun `a short list is used whole at any depth`() {
        // A lesser-known artist: Last.fm's few neighbours, or YouTube's "Fans might also like".
        val few = SeedNeighbours("bsd.u", 1.0, ns("Kudasai", "Jinsang", "potsu", "Idealism", "eevee"))
        for (depth in RadioDepth.entries) {
            assertEquals(5, StationPlan.rank(listOf(few), { false }, depth, shuffleSeed = 1).size)
        }
    }

    @Test fun `a penalty of zero takes an artist out`() {
        val ranked = StationPlan.rank(listOf(doom), isDoomFamily, RadioDepth.CLOSE, 1) { if (it == "madlib") 0.0 else 1.0 }
        assertTrue(ranked.none { it.name == "Madlib" })
    }

    @Test fun `widening reaches past the band`() {
        val before = StationPlan.rank(listOf(doom), isDoomFamily, RadioDepth.CLOSE, 1).size
        val after = StationPlan.rank(listOf(doom), isDoomFamily, RadioDepth.CLOSE, 1, widenedBy = 15).size
        assertTrue(after > before)
    }

    @Test fun `the seeds get the first place, then 1 in 6, then 1 in 10`() {
        val opening = (0 until 12).filter(StationPlan::isSeedSlot)
        assertEquals(listOf(0, 6), opening)
        val next30 = (12 until 42).count(StationPlan::isSeedSlot)
        assertEquals(3, next30)
    }

    @Test fun `pick follows the weights and skips zeros`() {
        val r = kotlin.random.Random(3)
        repeat(50) { assertEquals(2, StationPlan.pick(listOf(0.0, 0.0, 1.0), r)) }
        assertEquals(-1, StationPlan.pick(listOf(0.0, 0.0), r))
    }
}
