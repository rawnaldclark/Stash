package com.stash.core.data.db.dao

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Query
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.model.MusicSource
import com.stash.core.model.Track

/**
 * The library as Link Stash on the web's mirror reads it (link-sync spec §7, §9): likes with whether each is a Stash like, this
 * phone's own plays, and the playlists one can choose to mirror with their songs. Read-only; the mirror writes through the
 * library's usual paths. Songs are read as [MirrorSong] (the columns a wire song is made from, plus what tells a phone-only file).
 */
@Dao
interface MirrorDao {
    data class MirrorSong(
        val id: Long,
        val title: String,
        val artist: String,
        val album: String,
        @ColumnInfo(name = "duration_ms") val durationMs: Long,
        val isrc: String?,
        @ColumnInfo(name = "spotify_uri") val spotifyUri: String?,
        @ColumnInfo(name = "youtube_id") val youtubeId: String?,
        @ColumnInfo(name = "album_art_url") val albumArtUrl: String?,
        @ColumnInfo(name = "date_added") val dateAdded: Long,
        val source: MusicSource,
        @ColumnInfo(name = "is_downloaded") val isDownloaded: Boolean,
    ) {
        fun toTrack(): Track = Track(
            id = id, title = title, artist = artist, album = album, durationMs = durationMs, isrc = isrc, spotifyUri = spotifyUri,
            youtubeId = youtubeId, albumArtUrl = albumArtUrl, dateAdded = dateAdded, source = source, isDownloaded = isDownloaded,
        )
    }

    /** A liked song. [stash]: a Stash like (the heart, or Stash's own Liked Songs); else liked only through Spotify / YouTube Music. */
    data class LikedRow(@Embedded val song: MirrorSong, val stash: Boolean, @ColumnInfo(name = "liked_at") val likedAt: Long?)

    data class PlayRow(@Embedded val song: MirrorSong, @ColumnInfo(name = "played_at") val playedAt: Long)

    data class ItemRow(@Embedded val song: MirrorSong)

    /** Every liked song, newest like first: the same two meanings of a like as the export ([WebLibraryExportDao.likes]). */
    @Query(
        """
        SELECT $COLUMNS,
          (t.stash_liked_at IS NOT NULL OR EXISTS (
              SELECT 1 FROM playlist_tracks pt JOIN playlists p ON p.id = pt.playlist_id
              WHERE pt.track_id = t.id AND pt.removed_at IS NULL AND p.type = 'STASH_LIKED'
          )) AS stash,
          COALESCE(t.stash_liked_at, (
              SELECT MIN(pt.added_at) FROM playlist_tracks pt JOIN playlists p ON p.id = pt.playlist_id
              WHERE pt.track_id = t.id AND pt.removed_at IS NULL AND p.type IN ('LIKED_SONGS', 'STASH_LIKED')
          )) AS liked_at
        FROM tracks t
        WHERE t.stash_liked_at IS NOT NULL OR EXISTS (
            SELECT 1 FROM playlist_tracks pt JOIN playlists p ON p.id = pt.playlist_id
            WHERE pt.track_id = t.id AND pt.removed_at IS NULL AND p.type IN ('LIKED_SONGS', 'STASH_LIKED')
        )
        ORDER BY liked_at DESC, t.id ASC
        """,
    )
    suspend fun likes(): List<LikedRow>

    /**
     * The services whose Liked Songs list this phone syncs (sync-v1 §7.1 rule 7, `owns`): one row per Spotify, YouTube Music or
     * SoundCloud Liked Songs playlist here, as `spotify`, `youtube`, `soundcloud` (another source is left out). The same lists, read
     * the same way, as [likes] and [WebLibraryExportDao.likePlaces] read: a list here, active or not, is one this phone speaks for.
     */
    @Query(
        """
        SELECT DISTINCT CASE
            WHEN p.source = 'SPOTIFY' THEN 'spotify'
            WHEN p.source = 'YOUTUBE' THEN 'youtube'
            ELSE 'soundcloud'
        END AS place
        FROM playlists p WHERE p.type = 'LIKED_SONGS' AND p.source IN ('SPOTIFY', 'YOUTUBE', 'SOUNDCLOUD')
        """,
    )
    suspend fun likeServices(): List<String>

    /** This phone's own plays (never one from another device) that started at or after [since], newest first. */
    @Query(
        """
        SELECT $COLUMNS, le.started_at AS played_at FROM listening_events le JOIN tracks t ON t.id = le.track_id
        WHERE le.origin_device IS NULL AND le.started_at >= :since AND le.started_at > 0
        ORDER BY le.started_at DESC, le.id DESC
        LIMIT :limit
        """,
    )
    suspend fun ownPlays(since: Long, limit: Int): List<PlayRow>

    /** When the [offset]-th newest own play started (0-based), or null when there are fewer. */
    @Query(
        """
        SELECT started_at FROM listening_events WHERE origin_device IS NULL AND started_at > 0
        ORDER BY started_at DESC, id DESC LIMIT 1 OFFSET :offset
        """,
    )
    suspend fun ownPlayAt(offset: Int): Long?

    /** Every play's words and start between [fromMs] and [toMs], to skip a play that is already here. */
    @Query(
        """
        SELECT t.title, t.artist, t.isrc, le.started_at FROM listening_events le JOIN tracks t ON t.id = le.track_id
        WHERE le.started_at BETWEEN :fromMs AND :toMs
        """,
    )
    suspend fun playKeysBetween(fromMs: Long, toMs: Long): List<WebLibraryExportDao.PlayKeyRow>

    /** Which song's row was played when, between [fromMs] and [toMs]: one row at one moment is one play, whatever its words. */
    @Query("SELECT track_id AS trackId, started_at AS startedAt FROM listening_events WHERE started_at BETWEEN :fromMs AND :toMs")
    suspend fun playedRowsBetween(fromMs: Long, toMs: Long): List<PlayedRow>

    data class PlayedRow(val trackId: Long, val startedAt: Long)

    @Query("DELETE FROM listening_events WHERE origin_device = :origin AND started_at < :before")
    suspend fun dropPlaysFrom(origin: String, before: Long): Int

    @Query("DELETE FROM listening_events WHERE origin_device IS NOT NULL AND started_at < :before")
    suspend fun dropOthersBefore(before: Long): Int

    /**
     * "Clear on all your devices" from another device: every play from another device before [before], and this phone's own
     * plays before it that the mirror ever covered (from [floor] on): not the older History the mirror never sent.
     */
    @Query("DELETE FROM listening_events WHERE started_at < :before AND (origin_device IS NOT NULL OR started_at >= :floor)")
    suspend fun dropPlaysBefore(before: Long, floor: Long): Int

    /**
     * The playlists one can choose to mirror: your own and the ones synced from Spotify or YouTube Music, as Library shows them
     * ([WebLibraryExportDao.playlists]), oldest first. A saved album ([SAVED_ALBUM]) is not a playlist (Library lists it under
     * Albums), and the web has no albums yet, so it is never offered, nor sent by "Mirror new playlists too": a Spotify sync
     * of 300 saved albums would otherwise land on the web as 300 playlists. One mirrored before stays mirrored (by its id).
     */
    @Query(
        """
        SELECT p.* FROM playlists p
        WHERE p.type = 'CUSTOM'
          AND p.is_active = 1
          AND NOT """ + SAVED_ALBUM + """
          AND (
              p.sync_enabled = 1
              OR p.pinned_to_home_at IS NOT NULL
              OR p.source_id LIKE 'share:%'
              OR p.source_id LIKE 'custom_%'
              OR EXISTS (
                  SELECT 1 FROM playlist_tracks pt JOIN tracks t ON pt.track_id = t.id
                  WHERE pt.playlist_id = p.id AND pt.removed_at IS NULL
                    AND (t.is_downloaded = 1 OR t.is_streamable = 1 OR t.is_streamable_checked_at IS NULL)
              )
          )
        ORDER BY p.date_added ASC, p.id ASC
        """,
    )
    suspend fun playlists(): List<PlaylistEntity>

    /**
     * The lists here that aren't the listener's own to mirror: what a service syncs (playlists and mixes) and the saved albums
     * ([SAVED_ALBUM]), hidden ones too (a mix its service stopped offering, a list no longer followed). With them come the rows
     * of a service's songs made here (`custom_…`), which the caller tells apart by [PlaylistEntity.sourceId].
     */
    @Query(
        """
        SELECT p.* FROM playlists p
        WHERE (p.type IN ('CUSTOM', 'DAILY_MIX') AND p.source IN ('SPOTIFY', 'YOUTUBE', 'SOUNDCLOUD')) OR """ + SAVED_ALBUM,
    )
    suspend fun serviceLists(): List<PlaylistEntity>

    /** [trackId] has a like, a play (any device's) or a place in a playlist: the mirror may know it by its own words. */
    @Query(
        """
        SELECT EXISTS (SELECT 1 FROM tracks WHERE id = :trackId AND stash_liked_at IS NOT NULL)
          OR EXISTS (SELECT 1 FROM listening_events WHERE track_id = :trackId)
          OR EXISTS (SELECT 1 FROM playlist_tracks WHERE track_id = :trackId AND removed_at IS NULL)
        """,
    )
    suspend fun hasHistory(trackId: Long): Boolean

    /** Which of [ids] are still rows. */
    @Query("SELECT id FROM tracks WHERE id IN (:ids)")
    suspend fun existingTracks(ids: List<Long>): List<Long>

    /**
     * A playlist's songs in the order the screen shows them (removed ones left out): the listener's own order (Edit order,
     * [PlaylistOrderDao]) when the playlist has one, else `position`, as [PlaylistOrderDao.memberIdsInOrder] orders a playlist
     * that isn't a daily mix. A move in Edit order is a change the mirror sends.
     */
    @Query(
        """
        SELECT $COLUMNS FROM playlist_tracks pt JOIN tracks t ON t.id = pt.track_id
        JOIN playlists p ON p.id = pt.playlist_id
        LEFT JOIN playlist_order o ON o.playlist_id = pt.playlist_id AND NOT """ + SAVED_ALBUM + """
        LEFT JOIN playlist_order_entries e ON e.playlist_id = pt.playlist_id AND e.track_id = pt.track_id
        WHERE pt.playlist_id = :playlistId AND pt.removed_at IS NULL
        ORDER BY
            CASE WHEN o.playlist_id IS NOT NULL THEN e.rank IS NULL END ASC,
            CASE WHEN o.playlist_id IS NOT NULL THEN e.rank END ASC,
            pt.position ASC, pt.added_at ASC, t.id ASC
        LIMIT :limit
        """,
    )
    suspend fun playlistItems(playlistId: Long, limit: Int): List<ItemRow>

    /** How many songs each playlist holds, for the chooser. */
    @Query("SELECT COUNT(*) FROM playlist_tracks WHERE playlist_id = :playlistId AND removed_at IS NULL")
    suspend fun playlistCount(playlistId: Long): Int

    @Query("DELETE FROM playlist_tracks WHERE playlist_id = :playlistId")
    suspend fun clearPlaylist(playlistId: Long)

    /**
     * Unlinked or signed out ([com.stash.core.data.weblink.mirror.RoomMirrorLibrary.forget]): every playlist the mirror made
     * (`custom_sync_<mirror id>`) becomes this phone's own, keyed `custom_<random>` like a playlist made here. A key left behind
     * let the next sign-in's arrival of that mirror id take the row over after the first merge had kept it as a playlist of its
     * own (A4 three-way proof: two mirror ids on one row, the phone's extra song overwritten everywhere). Source ids are unique:
     * 16 random bytes make each key new.
     */
    @Query(
        "UPDATE playlists SET source_id = 'custom_' || lower(hex(randomblob(16))) " +
            "WHERE substr(source_id, 1, 12) = 'custom_sync_'",
    )
    suspend fun disownMirrored(): Int

    /**
     * The same as a first merge begins, but the new key keeps the mirror id (`custom_<16 random hex digits>_<mirror id>`): nothing
     * finds the playlist by it, and one that turns out to be the space's of that id again takes its old key back ([rekey]).
     */
    @Query(
        "UPDATE playlists SET source_id = 'custom_' || lower(hex(randomblob(8))) || '_' || substr(source_id, 13) " +
            "WHERE substr(source_id, 1, 12) = 'custom_sync_'",
    )
    suspend fun releaseMirrored(): Int

    /** Playlist [playlistId] goes by [key] from here on, if it still goes by [now]. Source ids are unique: one another playlist has stays its. */
    @Query("UPDATE OR IGNORE playlists SET source_id = :key WHERE id = :playlistId AND source_id = :now")
    suspend fun rekey(playlistId: Long, now: String, key: String): Int

    // ------------------------------------------------------------------------------------- the change signal's cheap digests

    /**
     * Likes: how many and the newest like time (a like or an unlike moves one of them), and where they are liked (sync-v1 §7.1,
     * `likedOn`): how many are Stash likes, and the songs on each Liked Songs list. A heart taken off a song still on Spotify, or a
     * hearted song a Spotify sync adds to its list, changes no like but changes what the mirror sends.
     */
    @Query(
        """
        SELECT COUNT(*) || ':' || COALESCE(SUM(t.id), 0) || ':' || COALESCE(MAX(t.stash_liked_at), 0) || ':' || COUNT(t.stash_liked_at)
          || ':' || (
            SELECT COUNT(*) || '/' || COALESCE(SUM(pt.track_id), 0) FROM playlist_tracks pt JOIN playlists p ON p.id = pt.playlist_id
            WHERE pt.removed_at IS NULL AND p.type IN ('LIKED_SONGS', 'STASH_LIKED')
          )
        FROM tracks t
        WHERE t.stash_liked_at IS NOT NULL OR EXISTS (
            SELECT 1 FROM playlist_tracks pt JOIN playlists p ON p.id = pt.playlist_id
            WHERE pt.track_id = t.id AND pt.removed_at IS NULL AND p.type IN ('LIKED_SONGS', 'STASH_LIKED')
        )
        """,
    )
    suspend fun likesDigest(): String

    /** Own plays: the newest one. */
    @Query("SELECT COALESCE(MAX(id), 0) FROM listening_events WHERE origin_device IS NULL")
    suspend fun playsDigest(): Long

    /**
     * Playlists [ids]: names, songs and order, the listener's own order (Edit order) too, and the cover the listener set (a file
     * of this phone's own: a service's picture changing is not a change to send, sync-v1 §12). A rank is folded modulo a prime so the
     * sum can't overflow; a move that changes no folded rank (its new rank a multiple of that prime away) waits for the next run.
     */
    @Query(
        """
        SELECT COALESCE(GROUP_CONCAT(d, ';'), '') FROM (
            SELECT p.id || ':' || p.name || ':' || p.is_active || ':' || (
                SELECT COUNT(*) || '/' || COALESCE(SUM(pt.track_id * (pt.position + 1)), 0) FROM playlist_tracks pt
                WHERE pt.playlist_id = p.id AND pt.removed_at IS NULL
            ) || ':' || (
                SELECT COUNT(*) || '/' || COALESCE(SUM(e.track_id * (e.rank % 1000003)), 0) FROM playlist_order_entries e
                WHERE e.playlist_id = p.id
            ) || ':' || (
                CASE WHEN p.art_url LIKE 'file:%' THEN p.art_url ELSE '' END
            ) AS d FROM playlists p WHERE p.id IN (:ids) ORDER BY p.id
        )
        """,
    )
    suspend fun playlistsDigest(ids: List<Long>): String

    /** How many playlists exist at all (a new one matters to "Mirror new playlists too"); saved albums aren't playlists ([playlists]). */
    @Query("SELECT COUNT(*) || ':' || COALESCE(MAX(p.id), 0) FROM playlists p WHERE p.type = 'CUSTOM' AND p.is_active = 1 AND NOT " + SAVED_ALBUM)
    suspend fun playlistSetDigest(): String

    companion object {
        const val COLUMNS =
            "t.id, t.title, t.artist, t.album, t.duration_ms, t.isrc, t.spotify_uri, t.youtube_id, t.album_art_url, t.date_added, t.source, t.is_downloaded"
    }
}
