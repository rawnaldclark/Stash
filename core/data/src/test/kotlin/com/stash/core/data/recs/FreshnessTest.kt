package com.stash.core.data.recs

import com.stash.core.data.db.dao.HeardSong
import com.stash.core.data.db.dao.RecsHistoryDao
import com.stash.core.data.db.dao.SkipRow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.time.LocalDate

class FreshnessTest {

    @Test fun `a station's key ignores the order of its seeds`() {
        assertEquals(DailyShuffle.stationKey(listOf("Slowdive", "Mazzy Star")), DailyShuffle.stationKey(listOf("mazzy star", "Slowdive")))
    }

    @Test fun `the shuffle is the same all day and new the next day`() {
        val key = DailyShuffle.stationKey(listOf("Slowdive"))
        val day = LocalDate.of(2026, 12, 5)
        assertEquals(DailyShuffle.seed(key, day), DailyShuffle.seed(key, day))
        assertNotEquals(DailyShuffle.seed(key, day), DailyShuffle.seed(key, day.plusDays(1)))
        assertNotEquals(DailyShuffle.seed(key, day), DailyShuffle.seed(DailyShuffle.stationKey(listOf("Mazzy Star")), day))
    }

    @Test fun `a song's key is the library's canonical words`() {
        assertEquals(SongKey.of("Mazzy Star", "Fade Into You"), SongKey.of("MAZZY STAR", "Fade Into You (Remastered 2015)"))
    }

    @Test fun `heard keeps each song's last time, from plays and skips alike`() = runTest {
        val dao = object : RecsHistoryDao {
            override suspend fun heardSince(sinceMs: Long) = listOf(
                HeardSong("mazzy star", "fade into you", 5),
                HeardSong("slowdive", "alison", 9),
            )
            override suspend fun earlySkipsSince(sinceMs: Long, maxPositionMs: Long) = emptyList<SkipRow>()
        }
        val heard = Freshness(dao).heard()
        assertEquals(5L, heard[SongKey.of("Mazzy Star", "Fade Into You")])
        assertEquals(9L, heard[SongKey.of("Slowdive", "Alison")])
    }

    @Test fun `early skips count per artist, whatever the spelling`() = runTest {
        var asked = -1L
        val dao = object : RecsHistoryDao {
            override suspend fun heardSince(sinceMs: Long) = emptyList<HeardSong>()
            override suspend fun earlySkipsSince(sinceMs: Long, maxPositionMs: Long): List<SkipRow> {
                asked = maxPositionMs
                return listOf(SkipRow("bsd.u", "a", 1, 1000), SkipRow("[bsd.u]", "b", 2, 2000), SkipRow("Nujabes", "c", 3, 0))
            }
        }
        val skipped = Freshness(dao).earlySkippedArtists(0)
        assertEquals(Freshness.EARLY_SKIP_MS, asked)
        assertEquals(2, skipped[ArtistKey.of("bsd.u")])
        assertEquals(1, skipped[ArtistKey.of("Nujabes")])
    }
}
