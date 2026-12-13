package com.stash.core.data.recs

import com.stash.core.common.TrackCanonical
import com.stash.core.data.db.dao.RecsHistoryDao
import java.time.LocalDate
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One song for comparing, as the library keys it: `TrackCanonical`'s words, "artist|title". The same key as
 * `tracks.canonical_*` and the early-skip ban, so "heard" and "banned" agree on what one song is. Loose on
 * purpose: "Song (Remastered 2011)" and "Song (Live)" are both "song", so hearing one counts as hearing the other.
 */
object SongKey {
    fun of(artist: String, title: String): String = TrackCanonical.artist(artist) + "|" + TrackCanonical.title(title)
}

/**
 * A shuffle that changes once a day: the same station gives the same opening all day (a restart doesn't
 * reshuffle under you) and a new one tomorrow. v1's stations were identical on every start (7 of 9, measured).
 */
object DailyShuffle {
    /** A station's key: its seeds, in any order, as one stable string. */
    fun stationKey(seedNames: Collection<String>): String =
        seedNames.map { it.trim().lowercase(Locale.ROOT) }.sorted().joinToString("\u0001")

    fun seed(stationKey: String, day: LocalDate): Long = fnv1a64("$stationKey@$day")

    /** FNV-1a: stable across devices and runs, unlike a random seed or [String.hashCode]'s 32 bits. */
    private fun fnv1a64(s: String): Long {
        var h = -0x340d631b7bdddcdbL
        for (b in s.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and 0xff)
            h *= 0x100000001b3L
        }
        return h
    }
}

/** What the listener heard recently, as song keys, for "no repeats". */
@Singleton
class Freshness @Inject constructor(private val history: RecsHistoryDao) {

    /** Test seam: the clock. */
    internal var now: () -> Long = System::currentTimeMillis

    /** Song keys ([SongKey]) heard or skipped in the last [days] days, with the last time each was. */
    suspend fun heard(days: Int = NO_REPEAT_DAYS): Map<String, Long> =
        history.heardSince(now() - days * DAY_MS)
            .groupingBy { it.artist + "|" + it.title } // already canonical: the columns hold TrackCanonical's words
            .fold(0L) { acc, h -> maxOf(acc, h.lastAt) }

    /**
     * Artists skipped early since [sinceMs] (a station's start), as [ArtistKey]s with how many times. A station
     * lowers an artist after one and drops it after [DROP_AFTER_SKIPS].
     */
    suspend fun earlySkippedArtists(sinceMs: Long): Map<String, Int> =
        history.earlySkipsSince(sinceMs, EARLY_SKIP_MS)
            .groupingBy { ArtistKey.of(it.artist) }
            .eachCount()

    companion object {
        const val NO_REPEAT_DAYS = 14
        const val EARLY_SKIP_MS = 30_000L
        const val DROP_AFTER_SKIPS = 2
        private const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
