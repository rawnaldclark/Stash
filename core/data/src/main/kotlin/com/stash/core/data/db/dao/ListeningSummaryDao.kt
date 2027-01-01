package com.stash.core.data.db.dao

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Query

/**
 * Read-only counts and lists behind "Made for you" ([com.stash.core.data.madeforyou.ListeningSummary]): what the
 * listener plays, likes, skips and has left alone. A like means what it means everywhere else in the app
 * ([MirrorDao.likes]): liked in Stash, or in a liked-songs playlist.
 *
 * What these give is sent to an AI service, so no query counts or names a song that plays from the listener's own
 * cloud storage ([SENT]; Dropbox, OneDrive, Google Drive): not its artist, not its plays. A song they also have from
 * somewhere else is a row of its own, and only that row's plays and likes count. A download with a copy saved to
 * Google Drive is not a cloud song: its source says where it is from.
 */
@Dao
interface ListeningSummaryDao {

    data class Named(@ColumnInfo(name = "name") val name: String, @ColumnInfo(name = "n") val n: Int)

    data class Song(
        @ColumnInfo(name = "id") val id: Long,
        @ColumnInfo(name = "title") val title: String,
        @ColumnInfo(name = "artist") val artist: String,
        @ColumnInfo(name = "n") val n: Int,
        @ColumnInfo(name = "last_at") val last: Long?,
        @ColumnInfo(name = "art_path") val artPath: String?,
        @ColumnInfo(name = "art_url") val artUrl: String?,
    )

    data class Totals(
        @ColumnInfo(name = "songs") val songs: Int,
        @ColumnInfo(name = "liked") val liked: Int,
        @ColumnInfo(name = "plays") val plays: Int,
        @ColumnInfo(name = "first_play") val firstPlay: Long?,
        @ColumnInfo(name = "skips") val skips: Int,
    )

    @Query(
        """
        SELECT (SELECT COUNT(*) FROM tracks t WHERE (t.is_downloaded = 1 OR $LIKED) AND $SENT) AS songs,
               (SELECT COUNT(*) FROM tracks t WHERE $LIKED AND $SENT) AS liked,
               (SELECT COUNT(*) FROM listening_events e JOIN tracks t ON t.id = e.track_id WHERE $SENT) AS plays,
               (SELECT MIN(e.started_at) FROM listening_events e JOIN tracks t ON t.id = e.track_id WHERE $SENT) AS first_play,
               (SELECT COUNT(*) FROM track_skip_events s JOIN tracks t ON t.id = s.track_id WHERE $SENT) AS skips
        """,
    )
    suspend fun totals(): Totals

    /** Artists by plays since [since], most played first. */
    @Query(
        """
        SELECT t.artist AS name, COUNT(*) AS n FROM listening_events e JOIN tracks t ON t.id = e.track_id
        WHERE e.started_at >= :since AND $SENT AND t.artist != '' GROUP BY t.artist COLLATE NOCASE ORDER BY n DESC, name LIMIT :limit
        """,
    )
    suspend fun artistsByPlays(since: Long, limit: Int): List<Named>

    /** Artists by liked songs, most first. */
    @Query(
        """
        SELECT t.artist AS name, COUNT(*) AS n FROM tracks t
        WHERE $LIKED AND $SENT AND t.artist != '' GROUP BY t.artist COLLATE NOCASE ORDER BY n DESC, name LIMIT :limit
        """,
    )
    suspend fun artistsByLikes(limit: Int): List<Named>

    /** Songs by plays since [since], most played first; `last` is the latest of those plays. */
    @Query(
        """
        SELECT t.id AS id, t.title AS title, t.artist AS artist, COUNT(*) AS n, MAX(e.started_at) AS last_at,
               t.album_art_path AS art_path, t.album_art_url AS art_url
        FROM listening_events e JOIN tracks t ON t.id = e.track_id
        WHERE e.started_at >= :since AND $SENT GROUP BY t.id HAVING n >= :atLeast ORDER BY n DESC, last_at DESC LIMIT :limit
        """,
    )
    suspend fun songsByPlays(since: Long, atLeast: Int, limit: Int): List<Song>

    /** The last plays, newest first (`n` is 1). */
    @Query(
        """
        SELECT t.id AS id, t.title AS title, t.artist AS artist, 1 AS n, e.started_at AS last_at,
               t.album_art_path AS art_path, t.album_art_url AS art_url
        FROM listening_events e JOIN tracks t ON t.id = e.track_id WHERE $SENT ORDER BY e.started_at DESC LIMIT :limit
        """,
    )
    suspend fun lastPlays(limit: Int): List<Song>

    /** Liked songs with plays, none of them since [before]: most played first. */
    @Query(
        """
        SELECT t.id AS id, t.title AS title, t.artist AS artist, COUNT(e.id) AS n, MAX(e.started_at) AS last_at,
               t.album_art_path AS art_path, t.album_art_url AS art_url
        FROM tracks t JOIN listening_events e ON e.track_id = t.id
        WHERE $LIKED AND $SENT GROUP BY t.id HAVING last_at < :before ORDER BY n DESC, last_at DESC LIMIT :limit
        """,
    )
    suspend fun likedNotPlayedSince(before: Long, limit: Int): List<Song>

    @Query(
        """
        SELECT COUNT(*) FROM tracks t WHERE $LIKED AND $SENT
          AND EXISTS (SELECT 1 FROM listening_events e WHERE e.track_id = t.id)
          AND NOT EXISTS (SELECT 1 FROM listening_events e WHERE e.track_id = t.id AND e.started_at >= :before)
        """,
    )
    suspend fun countLikedNotPlayedSince(before: Long): Int

    /** A spread of liked songs never played here (the same ones each time, in no meaningful order). */
    @Query(
        """
        SELECT t.id AS id, t.title AS title, t.artist AS artist, 0 AS n, NULL AS last_at,
               t.album_art_path AS art_path, t.album_art_url AS art_url
        FROM tracks t WHERE $LIKED AND $SENT AND NOT EXISTS (SELECT 1 FROM listening_events e WHERE e.track_id = t.id)
        ORDER BY (t.id * 7919) % 1009, t.id LIMIT :limit
        """,
    )
    suspend fun likedNeverPlayed(limit: Int): List<Song>

    @Query("SELECT COUNT(*) FROM tracks t WHERE $LIKED AND $SENT AND NOT EXISTS (SELECT 1 FROM listening_events e WHERE e.track_id = t.id)")
    suspend fun countLikedNeverPlayed(): Int

    /** Artists by skips in a song's first [withinMs] since [since]. */
    @Query(
        """
        SELECT t.artist AS name, COUNT(*) AS n FROM track_skip_events s JOIN tracks t ON t.id = s.track_id
        WHERE s.skipped_at >= :since AND s.position_ms < :withinMs AND $SENT AND t.artist != ''
        GROUP BY t.artist COLLATE NOCASE HAVING n >= 2 ORDER BY n DESC, name LIMIT :limit
        """,
    )
    suspend fun artistsBySkips(since: Long, withinMs: Long, limit: Int): List<Named>

    /** Songs skipped in their first [withinMs] at least twice since [since]. */
    @Query(
        """
        SELECT t.id AS id, t.title AS title, t.artist AS artist, COUNT(*) AS n, MAX(s.skipped_at) AS last_at,
               t.album_art_path AS art_path, t.album_art_url AS art_url
        FROM track_skip_events s JOIN tracks t ON t.id = s.track_id
        WHERE s.skipped_at >= :since AND s.position_ms < :withinMs AND $SENT GROUP BY t.id HAVING n >= 2 ORDER BY n DESC, last_at DESC LIMIT :limit
        """,
    )
    suspend fun songsBySkips(since: Long, withinMs: Long, limit: Int): List<Song>

    /** Songs liked in Stash since [since], newest like first; `last` is when it was liked, `n` its plays. */
    @Query(
        """
        SELECT t.id AS id, t.title AS title, t.artist AS artist,
               (SELECT COUNT(*) FROM listening_events e WHERE e.track_id = t.id) AS n, t.stash_liked_at AS last_at,
               t.album_art_path AS art_path, t.album_art_url AS art_url
        FROM tracks t WHERE t.stash_liked_at >= :since AND $SENT ORDER BY t.stash_liked_at DESC LIMIT :limit
        """,
    )
    suspend fun likedSince(since: Long, limit: Int): List<Song>

    /** Artists with at least [atLeast] plays and none since [before], most played first: ones the listener left. */
    @Query(
        """
        SELECT t.artist AS name, COUNT(*) AS n FROM listening_events e JOIN tracks t ON t.id = e.track_id
        WHERE $SENT AND t.artist != '' GROUP BY t.artist COLLATE NOCASE HAVING MAX(e.started_at) < :before AND n >= :atLeast
        ORDER BY n DESC, name LIMIT :limit
        """,
    )
    suspend fun artistsGoneQuiet(before: Long, atLeast: Int, limit: Int): List<Named>

    /** Plays since [since] by the hour of the listener's day they started in (0..23) and artist. */
    @Query(
        """
        SELECT e.local_minute / 60 AS hour, t.artist AS name, COUNT(*) AS n
        FROM listening_events e JOIN tracks t ON t.id = e.track_id
        WHERE e.started_at >= :since AND e.local_minute IS NOT NULL AND $SENT AND t.artist != ''
        GROUP BY hour, t.artist COLLATE NOCASE
        """,
    )
    suspend fun playsByHour(since: Long): List<HourPlays>

    data class HourPlays(@ColumnInfo(name = "hour") val hour: Int, @ColumnInfo(name = "name") val name: String, @ColumnInfo(name = "n") val n: Int)

    /** Songs by plays since [since] that started from [from] o'clock until [until], in the listener's own time: most played first. */
    @Query(
        """
        SELECT t.id AS id, t.title AS title, t.artist AS artist, COUNT(*) AS n, MAX(e.started_at) AS last_at,
               t.album_art_path AS art_path, t.album_art_url AS art_url
        FROM listening_events e JOIN tracks t ON t.id = e.track_id
        WHERE e.started_at >= :since AND e.local_minute >= :from * 60 AND e.local_minute < :until * 60 AND $SENT
        GROUP BY t.id ORDER BY n DESC, last_at DESC LIMIT :limit
        """,
    )
    suspend fun songsPlayedInHours(from: Int, until: Int, since: Long, limit: Int): List<Song>

    /** Artists with at least [atLeast] plays, most played first, each with when they were last played. */
    @Query(
        """
        SELECT t.artist AS name, COUNT(*) AS n, MAX(e.started_at) AS last_at FROM listening_events e JOIN tracks t ON t.id = e.track_id
        WHERE $SENT AND t.artist != '' GROUP BY t.artist COLLATE NOCASE HAVING n >= :atLeast ORDER BY n DESC, name LIMIT :limit
        """,
    )
    suspend fun artistsWithLastPlay(atLeast: Int, limit: Int): List<LastPlayed>

    data class LastPlayed(@ColumnInfo(name = "name") val name: String, @ColumnInfo(name = "n") val n: Int, @ColumnInfo(name = "last_at") val last: Long)

    /** The songs of [artists] that have plays, most played first. */
    @Query(
        """
        SELECT t.id AS id, t.title AS title, t.artist AS artist, COUNT(*) AS n, MAX(e.started_at) AS last_at,
               t.album_art_path AS art_path, t.album_art_url AS art_url
        FROM listening_events e JOIN tracks t ON t.id = e.track_id
        WHERE t.artist IN (:artists) AND $SENT GROUP BY t.id ORDER BY n DESC, last_at DESC LIMIT :limit
        """,
    )
    suspend fun songsOf(artists: List<String>, limit: Int): List<Song>

    /** The stored genres line of each of [artists] that has one. */
    @Query("SELECT artist_name AS name, genres AS genres FROM artist_genres WHERE status = 'TAGGED' AND artist_name IN (:artists)")
    suspend fun genresOf(artists: List<String>): List<ArtistGenres>

    data class ArtistGenres(@ColumnInfo(name = "name") val name: String, @ColumnInfo(name = "genres") val genres: String)

    /** Whether the library has songs that the lists above leave out ([SENT]). */
    @Query("SELECT EXISTS (SELECT 1 FROM tracks WHERE source = 'CLOUD')")
    suspend fun hasCloudSongs(): Boolean

    /** The playlists with cloud songs and no others: nothing of them can be sent, so there is nothing to build around. */
    @Query(
        """
        SELECT pt.playlist_id FROM playlist_tracks pt JOIN tracks t ON t.id = pt.track_id
        WHERE pt.removed_at IS NULL GROUP BY pt.playlist_id HAVING SUM(CASE WHEN $SENT THEN 1 ELSE 0 END) = 0
        """,
    )
    suspend fun cloudOnlyPlaylists(): List<Long>

    companion object {
        /** A song that may be sent: any but one in the listener's own cloud storage. */
        const val SENT = "t.source != 'CLOUD'"

        const val LIKED = "(t.stash_liked_at IS NOT NULL OR EXISTS (SELECT 1 FROM playlist_tracks pt JOIN playlists p ON p.id = pt.playlist_id " +
            "WHERE pt.track_id = t.id AND pt.removed_at IS NULL AND p.type IN ('LIKED_SONGS', 'STASH_LIKED')))"
    }
}
