package com.stash.data.download.lossless.qbdlx

import com.stash.data.ytmusic.model.AlbumSummary
import com.stash.data.ytmusic.model.AlbumSource
import org.junit.Assert.assertEquals
import org.junit.Test

/** Gap-fill: YouTube authoritative; Qobuz only adds album titles YT lacks. */
class DiscographyMergerTest {
    private fun yt(t: String, y: String?) = AlbumSummary("yt_$t", t, "MBV", null, y, AlbumSource.YOUTUBE)
    private fun qb(t: String, y: String?) = AlbumSummary("qb_$t", t, "MBV", null, y, AlbumSource.QOBUZ)

    @Test fun `qobuz-only album fills the gap`() {
        val out = DiscographyMerger.gapFill(listOf(yt("m b v", "2013")), listOf(qb("Loveless", "1991")))
        assertEquals(setOf("m b v", "Loveless"), out.map { it.title }.toSet())
        assertEquals(AlbumSource.QOBUZ, out.first { it.title == "Loveless" }.source)
    }

    @Test fun `title collision keeps YouTube and drops the Qobuz duplicate`() {
        val out = DiscographyMerger.gapFill(listOf(yt("Loveless", "1991")), listOf(qb("Loveless", "2021")))
        assertEquals(1, out.size)
        assertEquals(AlbumSource.YOUTUBE, out[0].source) // YT authoritative
        assertEquals("1991", out[0].year)               // YT's original year, not Qobuz's remaster date
    }

    @Test fun `empty supplement returns YT unchanged`() {
        val yt = listOf(yt("m b v", "2013"), yt("Isn't Anything", "1988"))
        assertEquals(yt, DiscographyMerger.gapFill(yt, emptyList()))
    }

    @Test fun `ordering is newest-first by year, nulls last`() {
        val out = DiscographyMerger.gapFill(
            listOf(yt("m b v", "2013"), yt("Unknown", null)),
            listOf(qb("Loveless", "1991-11-04")),
        )
        assertEquals(listOf("m b v", "Loveless", "Unknown"), out.map { it.title })
    }

    @Test fun `a Qobuz title on YouTube's Singles shelf is not added to Albums`() {
        val out = DiscographyMerger.gapFill(
            yt = listOf(yt("m b v", "2013")),
            qobuz = listOf(qb("Loveless", "1991"), qb("Creep", "1992")),
            ytSingles = listOf(yt("Creep", "1992")),
        )
        assertEquals(setOf("m b v", "Loveless"), out.map { it.title }.toSet())
    }

    @Test fun `YouTube's own albums are never removed for being on the Singles shelf too`() {
        val out = DiscographyMerger.gapFill(
            yt = listOf(yt("Creep", "1992")),
            qobuz = listOf(qb("Loveless", "1991")),
            ytSingles = listOf(yt("Creep", "1992")),
        )
        assertEquals(listOf("Creep", "Loveless"), out.map { it.title })
        assertEquals(AlbumSource.YOUTUBE, out.first { it.title == "Creep" }.source)
    }

    private fun qb(t: String, tracks: Int) = qb(t, "1991").copy(trackCount = tracks)

    private fun added(yt: List<String>, vararg qobuz: AlbumSummary, singles: List<String> = emptyList()) =
        DiscographyMerger.gapFill(yt.map { yt(it, "2016") }, qobuz.toList(), singles.map { yt(it, "1991") })
            .filter { it.source == AlbumSource.QOBUZ }.map { it.title }

    @Test fun `an album YouTube only has as a deluxe reissue gets its original`() {
        assertEquals(
            listOf("Homework"),
            added(
                listOf("Homework (25th Anniversary Edition)"),
                qb("Homework (Remixes)", 15), qb("Homework (25th Anniversary Edition)", 31), qb("Homework", 16),
            ),
        )
    }

    @Test fun `a remaster with the original track list stands in for a missing original`() {
        assertEquals(
            listOf("Badmotorfinger (25th Anniversary Remaster)"),
            added(
                listOf("Badmotorfinger (Super Deluxe Edition)"),
                qb("Badmotorfinger (Super Deluxe Edition)", 47), qb("Badmotorfinger (25th Anniversary Remaster)", 12),
            ),
        )
    }

    @Test fun `the plain title wins over a shorter or equal remaster, once`() {
        assertEquals(
            listOf("Core"),
            added(listOf("Core (Super Deluxe Edition)"), qb("Core (2017 Remaster)", 12), qb("Core", 12), qb("Core", 12)),
        )
    }

    @Test fun `no other edition is added when YouTube has the album`() {
        val others = arrayOf(qb("Nevermind (Deluxe Edition)", 40), qb("Nevermind", 13), qb("Nevermind (Remastered)", 12))
        assertEquals(emptyList<String>(), added(listOf("Nevermind"), *others))
        assertEquals(emptyList<String>(), added(listOf("Nevermind", "Nevermind (Super Deluxe Edition)"), *others))
        assertEquals(emptyList<String>(), added(listOf("Nevermind (Remastered 2011)"), *others))
    }

    @Test fun `reissues and other takes never stand in for the original`() {
        assertEquals(
            emptyList<String>(),
            added(
                listOf("Superunknown (20th Anniversary)"),
                qb("Superunknown (20th Anniversary)", 15), qb("Superunknown (Deluxe Edition)", 32), qb("Superunknown (Live)", 12),
            ),
        )
        assertEquals(
            emptyList<String>(),
            added(listOf("Catch A Fire (Deluxe Edition)"), qb("Catch A Fire (50th Anniversary)", 20)),
        )
    }

    @Test fun `a concert only YouTube marks as live is not added again`() {
        assertEquals(emptyList<String>(), added(listOf("Blues Jam in Chicago, Vol. 2 (Live)"), qb("Blues Jam in Chicago, Vol. 2", 18)))
    }

    @Test fun `words in brackets that belong to the name are no edition`() {
        assertEquals(
            emptyList<String>(),
            added(listOf("Scary Monsters (And Super Creeps)"), qb("Scary Monsters (And Super Creeps) (2017 Remaster)", 10)),
        )
    }

    @Test fun `a deluxe single on YouTube's Singles shelf brings no album`() {
        assertEquals(emptyList<String>(), added(listOf("Creep (Deluxe)"), qb("Creep", 6), singles = listOf("Creep")))
    }
}
