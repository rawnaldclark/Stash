package com.stash.core.data.db.dao

import androidx.room.Dao
import androidx.room.Query

/** A song played or skipped since some time, by its canonical words (`TrackCanonical`), with the last time it was. */
data class HeardSong(val artist: String, val title: String, val lastAt: Long)

/** A skip, with how far into the song it came. */
data class SkipRow(val artist: String, val title: String, val at: Long, val positionMs: Long)

/**
 * What the listener actually heard, for recommendations v2: its freshness (no repeats) and what skips teach a
 * station. Reads the existing `listening_events` (plays) and `track_skip_events` (skips, radio songs included:
 * the recorder saves a row for them first), so a song that was queued but never reached doesn't count.
 */
@Dao
interface RecsHistoryDao {

    @Query(
        """
        SELECT t.canonical_artist AS artist, t.canonical_title AS title, MAX(e.at) AS lastAt FROM (
            SELECT track_id, started_at AS at FROM listening_events WHERE started_at >= :sinceMs
            UNION ALL
            SELECT track_id, skipped_at AS at FROM track_skip_events WHERE skipped_at >= :sinceMs
        ) e JOIN tracks t ON t.id = e.track_id
        GROUP BY t.canonical_artist, t.canonical_title
        """,
    )
    suspend fun heardSince(sinceMs: Long): List<HeardSong>

    @Query(
        """
        SELECT t.artist AS artist, t.title AS title, s.skipped_at AS at, s.position_ms AS positionMs
        FROM track_skip_events s JOIN tracks t ON t.id = s.track_id
        WHERE s.skipped_at >= :sinceMs AND s.position_ms <= :maxPositionMs
        ORDER BY s.skipped_at
        """,
    )
    suspend fun earlySkipsSince(sinceMs: Long, maxPositionMs: Long): List<SkipRow>
}
