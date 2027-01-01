package com.stash.core.data.db.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.stash.core.common.TrackCanonical
import com.stash.core.data.db.SQLITE_BIND_LIMIT
import com.stash.core.data.db.chunkedForBind
import com.stash.core.data.db.chunkedForBindWrite
import com.stash.core.data.db.entity.TrackAliasEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.MusicSource
import kotlinx.coroutines.flow.Flow

/**
 * Max IN() keys per dimension in one [TrackDao.findExistingForBatchRaw] call.
 * Shares the app-wide [SQLITE_BIND_LIMIT] (800, under Android <= 11's 999-var
 * statement cap) plus two sentinel pads.
 */
private const val BATCH_BIND_LIMIT = SQLITE_BIND_LIMIT

/** Never-match pad for unused dimensions in a chunked batch query. */
private const val BATCH_NEVER_MATCH = "\u0000__stash_never_match__"

/**
 * Summary projection for artist browsing: one row per (artist, album artist) credit pair.
 *
 * @property artist  Artist credit, as stored (may name several acts).
 * @property trackCount  Number of tracks with this credit pair.
 * @property totalDurationMs  Combined duration of those tracks.
 * @property artUrl  A stable non-null album art URL among them (MAX), or null.
 * @property albumArtist  Album-artist credit, as stored ("" when untagged).
 * @property downloadedCount  How many of [trackCount] are downloaded.
 * @property latestDateAdded  The newest of those tracks' `date_added` (epoch millis).
 * @property totalPlays  Their `play_count`s added up.
 * @property lastPlayed  The latest of their `last_played`, null when none was ever played.
 */
data class ArtistSummary(
    val artist: String,
    val trackCount: Int,
    val totalDurationMs: Long,
    val artUrl: String?,
    val albumArtist: String = "",
    val downloadedCount: Int = 0,
    val latestDateAdded: Long = 0L,
    val totalPlays: Int = 0,
    val lastPlayed: Long? = null,
)

/**
 * v0.9.13: Projection of just the three Like-state timestamp columns.
 * Subscribed by Now Playing so the heart icon stays in sync with Room
 * across screen open/close cycles — the player's cached Track is a
 * snapshot taken at track-load time and doesn't refresh from the
 * `tracks` table after `markStashLiked`/`markSpotifySaved`/etc. fire.
 *
 * Forward-only semantics make any non-null value the canonical answer
 * for "is this destination saved?".
 */
data class TrackLikeState(
    val id: Long,
    @androidx.room.ColumnInfo(name = "stash_liked_at") val stashLikedAt: Long?,
    @androidx.room.ColumnInfo(name = "spotify_saved_at") val spotifySavedAt: Long?,
    @androidx.room.ColumnInfo(name = "ytmusic_saved_at") val ytMusicSavedAt: Long?,
)

/**
 * v0.9.13: Tiny projection used by the one-shot codec-backfill at app
 * startup. Just id + path; we don't need the full TrackEntity.
 */
data class TrackPathRow(
    val id: Long,
    @androidx.room.ColumnInfo(name = "file_path") val filePath: String,
)

/**
 * A downloaded song's file and its two covers, for the pass that keeps a copy of every downloaded
 * song's cover on the phone ([TrackDao.downloadedArtAfter]).
 */
data class DownloadedArtRow(
    val id: Long,
    @androidx.room.ColumnInfo(name = "file_path") val filePath: String,
    @androidx.room.ColumnInfo(name = "album_art_url") val albumArtUrl: String?,
    @androidx.room.ColumnInfo(name = "album_art_path") val albumArtPath: String?,
)

/** One write of [TrackDao.setAlbumArtPaths]: [trackId]'s cover becomes [path] if it is still [checkedPath]. */
data class AlbumArtPathChange(
    val trackId: Long,
    val checkedPath: String?,
    val path: String?,
)

/**
 * A song as a picker's card shows it ([TrackDao.searchSongCards]): its words and its two covers, nothing else, so
 * a search over a very large library reads a handful of short rows.
 */
data class SongCardRow(
    val artist: String,
    val title: String,
    @androidx.room.ColumnInfo(name = "album_art_path") val albumArtPath: String?,
    @androidx.room.ColumnInfo(name = "album_art_url") val albumArtUrl: String?,
)

/** A downloaded FLAC and the song's known length, for the one-time check for clips ([TrackDao.downloadedFlacsAfter]). */
data class DownloadedFlacRow(
    val id: Long,
    @androidx.room.ColumnInfo(name = "file_path") val filePath: String,
    @androidx.room.ColumnInfo(name = "duration_ms") val durationMs: Long,
)

/**
 * #380 — the Library Songs feed projection: exactly the columns
 * `LibraryTrackRow.toDomain()` consumes, nothing else.
 *
 * `SELECT *` here was ~40 columns, a dozen of them TEXT (SAF file paths,
 * URIs, art URLs, canonical duplicates); at 6 000 rows the result spans
 * multiple ~2 MB CursorWindows and every extra window refill re-executes
 * the statement — the re-execution races concurrent deletes and threw
 * `IllegalStateException: Couldn't read row N from CursorWindow` when a
 * large playlist was deleted mid-collection. Narrow rows keep realistic
 * libraries inside one window; the `@Transaction` on the query closes the
 * race outright for libraries that still span.
 */
data class LibraryTrackRow(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    @androidx.room.ColumnInfo(name = "album_artist") val albumArtist: String,
    @androidx.room.ColumnInfo(name = "duration_ms") val durationMs: Long,
    @androidx.room.ColumnInfo(name = "file_path") val filePath: String?,
    @androidx.room.ColumnInfo(name = "file_format") val fileFormat: String,
    @androidx.room.ColumnInfo(name = "quality_kbps") val qualityKbps: Int,
    @androidx.room.ColumnInfo(name = "file_size_bytes") val fileSizeBytes: Long,
    val source: com.stash.core.model.MusicSource,
    @androidx.room.ColumnInfo(name = "spotify_uri") val spotifyUri: String?,
    @androidx.room.ColumnInfo(name = "youtube_id") val youtubeId: String?,
    @androidx.room.ColumnInfo(name = "soundcloud_id") val soundCloudId: String? = null,
    @androidx.room.ColumnInfo(name = "soundcloud_permalink") val soundCloudPermalink: String? = null,
    @androidx.room.ColumnInfo(name = "soundcloud_preview") val soundCloudPreview: Boolean = false,
    @androidx.room.ColumnInfo(name = "album_art_url") val albumArtUrl: String?,
    @androidx.room.ColumnInfo(name = "album_art_path") val albumArtPath: String?,
    @androidx.room.ColumnInfo(name = "date_added") val dateAdded: java.time.Instant,
    @androidx.room.ColumnInfo(name = "last_played") val lastPlayed: java.time.Instant?,
    @androidx.room.ColumnInfo(name = "play_count") val playCount: Int,
    @androidx.room.ColumnInfo(name = "is_downloaded") val isDownloaded: Boolean,
    @androidx.room.ColumnInfo(name = "match_confidence") val matchConfidence: Float,
    @androidx.room.ColumnInfo(name = "match_dismissed") val matchDismissed: Boolean,
    val isrc: String?,
    val explicit: Boolean?,
    @androidx.room.ColumnInfo(name = "bits_per_sample") val bitsPerSample: Int?,
    @androidx.room.ColumnInfo(name = "sample_rate_hz") val sampleRateHz: Int?,
    @androidx.room.ColumnInfo(name = "spotify_saved_at") val spotifySavedAt: Long?,
    @androidx.room.ColumnInfo(name = "ytmusic_saved_at") val ytMusicSavedAt: Long?,
    @androidx.room.ColumnInfo(name = "lastfm_loved_at") val lastFmLovedAt: Long?,
    @androidx.room.ColumnInfo(name = "stash_liked_at") val stashLikedAt: Long?,
    @androidx.room.ColumnInfo(name = "is_streamable") val isStreamable: Boolean,
    @androidx.room.ColumnInfo(name = "is_streamable_checked_at") val isStreamableCheckedAt: Long?,
    @androidx.room.ColumnInfo(name = "metadata_embedded_at") val metadataEmbeddedAt: Long?,
    @androidx.room.ColumnInfo(name = "lyrics_fetched_at") val lyricsFetchedAt: Long?,
    @androidx.room.ColumnInfo(name = "cloud_uri") val cloudUri: String?,
)

/**
 * Projection for the reconciliation disk-existence check: everything
 * [FileOrganizer.checkExists] needs to verify a track, including for
 * SAF-stored files where [filePath] alone isn't reliable across a
 * reinstall (see FileExistenceChecker's KDoc).
 */
data class TrackExistenceRef(
    val id: Long,
    val artist: String,
    val album: String,
    val title: String,
    @androidx.room.ColumnInfo(name = "file_path") val filePath: String,
)

/**
 * One row of [TrackDao.getFirstPlaylistNamesForTracks]: a track id and the
 * name of the first sync-enabled playlist it belongs to.
 */
data class TrackPlaylistNameRow(
    @androidx.room.ColumnInfo(name = "trackId") val trackId: Long,
    @androidx.room.ColumnInfo(name = "playlistName") val playlistName: String,
)

/** Candidate projection for [AdoptExistingFilesUseCase] — everything
 *  needed to probe for a matching on-disk file via
 *  [FileOrganizer.resolveExistingSafFile]. */
data class TrackAdoptionCandidate(
    val id: Long,
    val artist: String,
    val album: String,
    val title: String,
)

/**
 * Summary projection for album browsing.
 *
 * @property album  Album name.
 * @property artist  Primary artist on the album.
 * @property trackCount  Number of tracks in the album.
 * @property artPath  Local path to album artwork, if available.
 */
data class AlbumSummary(
    val album: String,
    val artist: String,
    val trackCount: Int,
    val artPath: String?,
    val artUrl: String?,
)

/**
 * One row of the Library Health histogram. [format] is the codec tag
 * (`aac` / `opus` / `flac` / `unknown`); [kbpsBucket] is a coarse-grained
 * label for the bitrate band. [trackCount] is the number of downloaded
 * tracks falling into this (format, bucket) pair; [avgKbps] is the actual
 * average bitrate within the bucket so the UI can show "~127 kbps" instead
 * of just "~128" when relevant.
 */
data class LibraryHealthBucket(
    val format: String,
    val kbpsBucket: String,
    val trackCount: Int,
    val avgKbps: Double,
)

/**
 * Minimal projection used by the Library Health backfill: just enough to
 * hand each row off to `AudioDurationExtractor.extract` and write the
 * results back via [TrackDao.setFormatAndQuality]. Used by the one-time
 * fixup that populates `file_format` / `quality_kbps` for tracks
 * downloaded before the v0.8.1 fix taught the sync writer to record
 * those columns.
 */
data class TrackBackfillRow(
    val id: Long,
    val filePath: String,
)

/** What Shrink my library needs to know of a song ([TrackDao.getShrinkable]). */
data class ShrinkableTrack(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    @androidx.room.ColumnInfo(name = "album_art_url")
    val albumArtUrl: String?,
    @androidx.room.ColumnInfo(name = "album_art_path")
    val albumArtPath: String?,
    @androidx.room.ColumnInfo(name = "file_path")
    val filePath: String,
    @androidx.room.ColumnInfo(name = "file_size_bytes")
    val fileSizeBytes: Long,
    @androidx.room.ColumnInfo(name = "duration_ms")
    val durationMs: Long,
    @androidx.room.ColumnInfo(name = "sample_rate_hz")
    val sampleRateHz: Int?,
    @androidx.room.ColumnInfo(name = "bits_per_sample")
    val bitsPerSample: Int?,
    @androidx.room.ColumnInfo(name = "shrunk_to")
    val shrunkTo: String?,
)

/**
 * Minimal row projection for the art-backfill pipeline. Returned by
 * [TrackDao.findArtBackfillCandidates] — only the fields needed to
 * attempt a backfill without dragging in the full [TrackEntity] shape.
 */
data class ArtBackfillRow(
    val id: Long,
    val artist: String,
    val title: String,
    @androidx.room.ColumnInfo(name = "youtube_id")
    val youtubeId: String?,
)

/**
 * A row's words and its stored canonical words, for the one-time recompute
 * that re-keys rows a stricter rule wrote before schema 55
 * ([com.stash.core.data.library.CanonicalRecompute]).
 */
data class CanonicalWordsRow(
    val id: Long,
    val title: String,
    val artist: String,
    @androidx.room.ColumnInfo(name = "canonical_title")
    val canonicalTitle: String,
    @androidx.room.ColumnInfo(name = "canonical_artist")
    val canonicalArtist: String,
)

/**
 * Minimal row projection for the duration-backfill pass. File path is all
 * we need — `AudioDurationExtractor.extractMs` reads ground-truth duration
 * directly from the container.
 */
data class DurationBackfillRow(
    val id: Long,
    @androidx.room.ColumnInfo(name = "file_path")
    val filePath: String,
)

/**
 * Minimal row projection for the v0.9.38 stream-only metadata backfill —
 * stubs that StashDiscoveryWorker created with bare title+artist, no art
 * URL and no duration. A single Last.fm `track.getInfo` lookup yields
 * both fields so this row carries just the identity needed to make the
 * call.
 */
data class StreamableBackfillRow(
    val id: Long,
    val artist: String,
    val title: String,
)

/**
 * Minimal projection for the startup file-integrity sweep — only needs id
 * and the stored path so we can verify the file actually exists on disk.
 * `file_path` is nullable in the schema; rows with `is_downloaded=1` and
 * `file_path IS NULL` are themselves a corrupt state we want to repair.
 */
data class DownloadedFileRef(
    val id: Long,
    @androidx.room.ColumnInfo(name = "file_path")
    val filePath: String?,
)

/**
 * What one [TrackDao.deleteOrphanedDownloadedTracks] pass swept. Both lists
 * hold the rows as they were BEFORE the sweep (file paths intact), so the
 * caller can remove their audio files afterward.
 *
 * @property deleted orphans with no listening history — their rows are gone.
 * @property undownloaded orphans that carry plays or skips — the row stays
 *   (un-marked as downloaded, so it leaves the Library and only streams) and
 *   only the file goes, because deleting the row would CASCADE away the
 *   listening history, any unsent scrobbles under it, and the skip signal.
 */
data class OrphanSweep(
    val deleted: List<TrackEntity>,
    val undownloaded: List<TrackEntity>,
)

/**
 * A download this device lost and that is not already on its way back.
 *
 * Without the queue check, "Download N again" queued tracks the sync's requeue
 * had already queued, and the worker's pickup takes every PENDING row, so
 * those tracks downloaded twice. The count also stayed on screen after the
 * tap, and a second tap queued the whole library again.
 *
 * "On its way" = running, or a row the worker will pick up: user-requested or
 * sync-queued, and pending, waiting for lossless, or failed with retries left.
 * A legacy manual row (neither flag) is never picked up, so it must not hide
 * the track.
 */
// ponytail: a stale sync row for a track that left its synced playlist hides that track until the next download run's orphan sweep deletes the row.
private const val RESTORABLE_DOWNLOAD = """
    download_missing_at IS NOT NULL AND is_downloaded = 0
    AND id NOT IN (
        SELECT track_id FROM download_queue
        WHERE status = 'IN_PROGRESS'
           OR ((user_requested = 1 OR sync_id IS NOT NULL)
               AND (status IN ('PENDING', 'WAITING_FOR_LOSSLESS')
                    OR (status = 'FAILED' AND retry_count < 3)))
    )
"""

/** One source's song count, a row of [TrackDao.observeSongCountsBySource]. */
data class TrackSourceCount(
    val source: MusicSource,
    val songs: Int,
)

/** Column list shared by the Library feeds (see [LibraryTrackRow]). */
private const val LIBRARY_ROW_COLUMNS = """
    t.id, t.title, t.artist, t.album, t.album_artist, t.duration_ms,
    t.file_path, t.file_format, t.quality_kbps, t.file_size_bytes,
    t.source, t.spotify_uri, t.youtube_id, t.soundcloud_id, t.soundcloud_permalink, t.soundcloud_preview, t.album_art_url,
    t.album_art_path, t.date_added, t.last_played, t.play_count,
    (t.is_downloaded = 1 OR t.file_path IS NOT NULL) AS is_downloaded,
    t.match_confidence, t.match_dismissed, t.isrc,
    t.explicit, t.bits_per_sample, t.sample_rate_hz,
    t.spotify_saved_at, t.ytmusic_saved_at, t.lastfm_loved_at,
    t.stash_liked_at, t.is_streamable, t.is_streamable_checked_at,
    t.metadata_embedded_at, t.lyrics_fetched_at, t.cloud_uri
"""

/**
 * "In your library", over a `tracks` row aliased `t`: exactly the songs Library's Songs tab lists
 * in Stream only ([TrackDao.getLibraryWithOnlineIdsByDateAdded]). Every downloaded song, plus a song
 * that isn't downloaded when its match wasn't dismissed and it sits in an active playlist that
 * is not a Stash or Daily mix and not a share link. Never a blocked song.
 *
 * Any active playlist, switched on or not (2026-10-29): a new install's playlists are all
 * switched off, so requiring the switch left Songs empty after a full sync while Playlists
 * listed everything. A playlist the user takes out of the library is inactive
 * ([com.stash.core.data.db.entity.PlaylistEntity.userHidden]), which is how one leaves.
 *
 * The Artists and Albums tabs' "In your library" filter, their artist and album pages and the
 * artist-photo backfill read this same text ([IN_LIBRARY_IDS] where `t` is taken), so they can't
 * drift from Songs: change what Songs lists here and they all follow.
 */
internal const val IN_LIBRARY = """
    NOT EXISTS (
        SELECT 1 FROM track_blocklist bl
        WHERE bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
           OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
           OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
    )
    AND (
        (t.is_downloaded = 1 OR t.file_path IS NOT NULL OR t.source = 'CLOUD')
        OR (
            t.match_dismissed = 0
            AND EXISTS (
                SELECT 1 FROM playlist_tracks pt
                INNER JOIN playlists p ON p.id = pt.playlist_id
                WHERE pt.track_id = t.id
                  AND pt.removed_at IS NULL
                  AND p.is_active = 1
                  AND p.type NOT IN ('STASH_MIX', 'DAILY_MIX')
                  AND (p.source_id IS NULL OR p.source_id NOT LIKE 'share:%')
            )
        )
    )
"""

/**
 * The ids of the [IN_LIBRARY] songs, for a query whose own `t` alias is taken (the album
 * card's display-artist subquery reads the outer `t`). Uncorrelated, so SQLite builds it once
 * per statement.
 */
internal const val IN_LIBRARY_IDS = "SELECT t.id FROM tracks t WHERE " + IN_LIBRARY

/**
 * A cloud song as "Play my cloud copies first" matches a streamed song against it: its words
 * as tagged (cloud rows keep blank canonical words, so they're compared here, not in SQL),
 * length, address and format.
 */
data class CloudCopyCandidate(
    val id: Long,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val cloudUri: String,
    val fileFormat: String,
    val bitsPerSample: Int?,
    val sampleRateHz: Int?,
)

/** What a set of downloads takes up, and the lossless part of it ([TrackDao.getSizeOutside]). */
data class DownloadsSize(
    val totalBytes: Long = 0,
    val losslessBytes: Long = 0,
    val losslessCount: Int = 0,
)

/**
 * Data-access object for [TrackEntity].
 *
 * Provides CRUD operations, various sorted/filtered queries, full-text
 * search via FTS4, and play-tracking helpers.
 */
@Dao
interface TrackDao {

    /** Every playable cloud song, for CloudCopyFinder's index. */
    @Query(
        """
        SELECT id, title, artist, duration_ms AS durationMs, cloud_uri AS cloudUri, file_format AS fileFormat,
               bits_per_sample AS bitsPerSample, sample_rate_hz AS sampleRateHz
        FROM tracks WHERE source = 'CLOUD' AND cloud_uri IS NOT NULL
        """
    )
    suspend fun cloudCopyCandidates(): List<CloudCopyCandidate>

    /**
     * A cheap fingerprint of the cloud songs (how many, the newest id, their total length, and
     * the addresses' total length, which moves when a file is re-filed): CloudCopyFinder rebuilds
     * its index only when it changes.
     */
    @Query(
        """
        SELECT COUNT(*) || ':' || IFNULL(MAX(id), 0) || ':' || IFNULL(SUM(duration_ms), 0) || ':' ||
               IFNULL(SUM(LENGTH(cloud_uri)), 0)
        FROM tracks WHERE source = 'CLOUD' AND cloud_uri IS NOT NULL
        """
    )
    suspend fun cloudCopySignature(): String

    // ── Inserts ─────────────────────────────────────────────────────────

    /**
     * Insert a single NEW track. ABORT (not REPLACE) on conflict: `tracks` is a
     * cascade PARENT (playlist_tracks, lyrics, listening_events, track_tags,
     * download_queue, …), and REPLACE = DELETE-then-INSERT would cascade-wipe
     * all of a track's relationships on a spotify_uri/youtube_id collision.
     * Callers dedup by natural key first (see `ensureTrackPersisted`); a
     * surviving conflict is a bug and now fails loudly instead of eating data.
     */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(track: TrackEntity): Long

    /** Insert multiple NEW tracks; ABORT on conflict — see [insert]. */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(tracks: List<TrackEntity>): List<Long>

    // ── Update / Delete ─────────────────────────────────────────────────

    /**
    * Downloaded tracks not currently in FLAC. Candidate pool for the FLAC-upgrade
    * sweep (after a sync when the user opted in, or Library Health's "Check for
    * upgrades"), regardless of REFRESH/ACCUMULATE — the mode governs library
    * membership, not audio quality. Only 'flac' is checked
    * against (not the full lossless codec set used by getFlacCount/-StorageBytes)
    * because Stash's lossless sources (Qobuz) only ever deliver FLAC;
    * ALAC/WAV/APE/etc. never appear from any source Stash downloads through.
    *
    * Leaves out songs whose audio the user picked themselves (#531,
    * `match_picked_at`): the upgrade re-runs the lossless lookup, which is
    * most likely what chose the wrong recording in the first place, and
    * would write that FLAC over the user's pick.
    *
    * Leaves out songs the listener shrank (`shrunk_to`): the small file is
    * what they asked for, and the upgrade would fetch the big one again.
    *
    * Leaves out tracks whose last lookup found no lossless version after
    * [retryBefore] ([TrackEntity.flacNoMatchAt]), and lists never-tried tracks
    * first, then the oldest misses. Within each, the newest songs (highest id)
    * come first: what was just added is what the listener is playing now.
    */
    @Query(
        """
        SELECT t.* FROM tracks t
        LEFT JOIN track_blocklist bl
            ON bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
            OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
            OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
        WHERE t.is_downloaded = 1
        AND t.file_path IS NOT NULL
        AND LOWER(t.file_format) != 'flac'
        AND t.match_picked_at IS NULL
        AND t.shrunk_to IS NULL
        -- A cloud song's audio is the user's own file: never looked up or replaced online.
        AND t.source NOT IN ('CLOUD', 'SOUNDCLOUD', 'DEVICE')
        AND t.soundcloud_id IS NULL
        AND bl.canonical_key IS NULL
        AND (t.flac_no_match_at IS NULL OR t.flac_no_match_at < :retryBefore)
        ORDER BY t.flac_no_match_at IS NOT NULL, t.flac_no_match_at ASC, t.id DESC
        """
    )
    suspend fun getLosslessUpgradeCandidates(retryBefore: Long): List<TrackEntity>

    // ── Shrink my library ───────────────────────────────────────────────

    /**
     * The FLACs Stash downloaded: what Shrink my library may make smaller. Never the listener's own music (imported
     * files, device folders, cloud storage), which stays as it is.
     */
    @Query(
        """
        SELECT id, title, artist, album, album_art_url, album_art_path, file_path, file_size_bytes, duration_ms,
               sample_rate_hz, bits_per_sample, shrunk_to
        FROM tracks
        WHERE is_downloaded = 1
          AND file_path IS NOT NULL AND file_path != ''
          AND LOWER(file_format) = 'flac'
          AND source NOT IN ('LOCAL', 'CLOUD', 'DEVICE')
        ORDER BY id
        """
    )
    suspend fun getShrinkable(): List<ShrinkableTrack>

    /** The covers of the library's [limit] biggest songs, whatever their format, one to a cover. */
    @Query(
        """
        SELECT COALESCE(NULLIF(album_art_path, ''), album_art_url) AS cover FROM tracks
        WHERE is_downloaded = 1 AND COALESCE(NULLIF(album_art_path, ''), album_art_url, '') != ''
        GROUP BY cover
        ORDER BY MAX(file_size_bytes) DESC, cover
        LIMIT :limit
        """
    )
    suspend fun biggestCovers(limit: Int): List<String>

    /** [getShrinkable]'s songs that came in at or after [since] and that nothing has shrunk, or been told to leave, yet. */
    @Query(
        """
        SELECT id FROM tracks
        WHERE is_downloaded = 1
          AND file_path IS NOT NULL AND file_path != ''
          AND LOWER(file_format) = 'flac'
          AND source NOT IN ('LOCAL', 'CLOUD', 'DEVICE')
          AND shrunk_to IS NULL
          AND date_added >= :since
        ORDER BY id
        """
    )
    suspend fun getNewToShrink(since: Long): List<Long>

    /** Every song that plays from [filePath]: usually one, but two rows can share a file. */
    @Query("SELECT id FROM tracks WHERE file_path = :filePath")
    suspend fun idsWithFilePath(filePath: String): List<Long>

    /**
     * Records the smaller file that took [oldPath]'s place, for every song that played from it, in one write. The
     * quality columns are set outright, NULL too: an Opus file has no bit depth. The song is the same recording at the
     * same loudness and length, so those stay, and so does the day it was added.
     */
    @Query(
        """
        UPDATE tracks
        SET file_path = :newPath,
            file_size_bytes = :sizeBytes,
            file_format = :fileFormat,
            quality_kbps = :qualityKbps,
            sample_rate_hz = :sampleRateHz,
            bits_per_sample = :bitsPerSample,
            shrunk_to = :shrunkTo
        WHERE file_path = :oldPath
        """
    )
    suspend fun recordShrunkFile(
        oldPath: String,
        newPath: String,
        sizeBytes: Long,
        fileFormat: String,
        qualityKbps: Int,
        sampleRateHz: Int?,
        bitsPerSample: Int?,
        shrunkTo: String?,
    ): Int

    /** Sets [TrackEntity.shrunkTo] alone. */
    @Query("UPDATE tracks SET shrunk_to = :shrunkTo WHERE id = :trackId")
    suspend fun setShrunkTo(trackId: Long, shrunkTo: String?)

    /** Stamps (or clears with null) the last time a lossless lookup found no match for this track. */
    @Query("UPDATE tracks SET flac_no_match_at = :ts WHERE id = :trackId")
    suspend fun setFlacNoMatchAt(trackId: Long, ts: Long?)

    /**
     * Undownloaded tracks in a currently sync-enabled, non-mix playlist —
     * the same playlist-eligibility predicate as
     * [com.stash.core.data.db.dao.DownloadQueueDao.getUnqueuedTrackIds],
     * deliberately WITHOUT that query's `t.source IN (:sources)` gate.
     * This is a local-only disk scan — no network call, no auth needed —
     * so it must not be limited to currently-connected services the way
     * a real network requeue is. This is Verify's candidate pool: tracks
     * the DB doesn't think are downloaded yet, that the user has actually
     * asked for by leaving their playlist enabled.
     */
    @Query("""
        SELECT t.id, t.artist, t.album, t.title
        FROM tracks t
        LEFT JOIN track_blocklist bl
            ON bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
            OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
            OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
        WHERE t.is_downloaded = 0
          AND t.match_dismissed = 0
          AND bl.canonical_key IS NULL
          AND EXISTS (
              SELECT 1 FROM playlist_tracks pt
              INNER JOIN playlists p ON p.id = pt.playlist_id
              WHERE pt.track_id = t.id
                AND pt.removed_at IS NULL
                AND p.sync_enabled = 1
                AND p.is_active = 1
                AND p.type NOT IN ('STASH_MIX', 'DAILY_MIX')
          )
    """)
    suspend fun getAdoptionCandidates(): List<TrackAdoptionCandidate>

    /** One-shot read of every track currently marked downloaded, for the
    *  library-verification disk-existence check. Not a Flow — this is a
    *  batch background pass, not something the UI observes. */
    @Query("SELECT id, file_path FROM tracks WHERE is_downloaded = 1 AND file_path IS NOT NULL")
    suspend fun getDownloadedTrackPaths(): List<TrackPathRow>

    /** [TrackExistenceRef] variant of [getDownloadedTrackPaths] — used by
     *  library reconciliation, which needs artist/album/title to verify
     *  SAF-stored files without trusting a possibly-stale cached URI. */
    @Query(
        """
        SELECT id, artist, album, title, file_path FROM tracks
        WHERE is_downloaded = 1 AND file_path IS NOT NULL
          -- The user's own files: never verified against, or moved into, the download folder.
          AND source != 'DEVICE'
        """
    )
    suspend fun getDownloadedTrackRefs(): List<TrackExistenceRef>

    /** Heals a stale SAF `file_path` after [FileOrganizer.resolveExistingSafFile]
     *  finds the real file under a fresh document URI. Companion to
     *  [resetMissingFiles] — this is the "found it, just needed re-pointing"
     *  branch instead of the "genuinely gone" branch. */
    @Query("UPDATE tracks SET file_path = :filePath WHERE id = :trackId")
    suspend fun healFilePath(trackId: Long, filePath: String)

    /**
     * Name of the playlist a track is filed under for the PLAYLIST library
     * layout (issue #198): the first SYNC-ENABLED playlist containing the
     * track, lowest playlist row id as tie-break. Null when no sync-enabled
     * playlist owns it — callers fall back to the Artist/Album location.
     *
     * Deliberately NOT the same rule as [DownloadQueueDao]'s "from
     * <playlist>" subquery, which merely ORDERs by `sync_enabled` so it can
     * still show *some* name for a track whose only memberships are
     * disabled. That is right for a label and wrong for a directory: filing
     * audio under a playlist the user has switched off contradicts the
     * documented fallback and puts files where they are not expected. A
     * display name and a storage location are different questions, so this
     * FILTERS where the viewer only sorts.
     *
     * A track in several enabled playlists is filed under the LOWEST
     * playlist id, i.e. the one it was added to first. Ids never change,
     * so the answer is stable: do NOT "fix" this to alphabetical name
     * order — that would reshuffle files on disk every time a playlist is
     * renamed.
     */
    @Query("""
        SELECT p.name FROM playlists p
        INNER JOIN playlist_tracks pt ON pt.playlist_id = p.id
        WHERE pt.track_id = :trackId AND pt.removed_at IS NULL
          AND p.sync_enabled = 1
        ORDER BY p.id ASC LIMIT 1
    """)
    suspend fun getFirstPlaylistNameForTrack(trackId: Long): String?

    @Query("""
        SELECT pt.track_id AS trackId, p.name AS playlistName
        FROM playlist_tracks pt
        INNER JOIN playlists p ON pt.playlist_id = p.id
        WHERE pt.track_id IN (:trackIds)
          AND pt.removed_at IS NULL
          AND p.sync_enabled = 1
        ORDER BY p.id ASC
    """)
    suspend fun getFirstPlaylistNamesForTracksRaw(trackIds: Collection<Long>): List<TrackPlaylistNameRow>

    /**
     * The batched form of [getFirstPlaylistNameForTrack]: the owning playlist
     * name for every id in [trackIds], one query (per bind chunk) instead of
     * one per track. Same selection rules (SYNC-ENABLED, lowest playlist id
     * first, no removed memberships), so a track absent from the map means
     * what a null from the single-track query means. The reorganize plan used
     * to call the single-track form once per downloaded track when the layout
     * is Per-playlist, an N+1 that dominated the Settings › Library &
     * Storage entry cost on a big library.
     *
     * The raw query returns every enabled membership ordered by playlist id;
     * keeping the FIRST row per track reproduces the single-track query's
     * `LIMIT 1` pick. Chunked for SQLite's bind-variable cap (#337).
     */
    suspend fun getFirstPlaylistNamesForTracks(trackIds: Collection<Long>): Map<Long, String> {
        if (trackIds.isEmpty()) return emptyMap()
        // Rows arrive ordered by playlist id ascending, so the FIRST row a
        // track id shows up in is its lowest-id playlist — associate() would
        // keep the last; putIfAbsent keeps the first.
        val byFirst = LinkedHashMap<Long, String>(trackIds.size)
        trackIds.distinct()
            .chunkedForBind { getFirstPlaylistNamesForTracksRaw(it) }
            .forEach { byFirst.putIfAbsent(it.trackId, it.playlistName) }
        return byFirst
    }

    /** Reverts a track whose file no longer exists on disk back to
    *  "needs download" — clears is_downloaded, file_path, and the stale
    *  size so LibrarySizeHolder's next walk doesn't count phantom bytes —
    *  but only while it still points at [checkedPath], the path found
    *  missing. A swap or download can record a new file between the check
    *  and this write (#531 review), and resetting by id alone wiped it. */
    @Query("""
        UPDATE tracks
        SET is_downloaded = 0, file_path = NULL, file_size_bytes = 0,
            download_missing_at = :now
        WHERE id = :trackId AND file_path = :checkedPath
    """)
    suspend fun resetMissingFile(trackId: Long, checkedPath: String, now: Long): Int

    /**
     * [resetMissingFile] for every checked track (id to the path found
     * missing), in one transaction. Returns how many rows it reset: a track
     * that moved to a new file meanwhile is skipped and not counted.
     */
    @Transaction
    suspend fun resetMissingFiles(checked: Map<Long, String>, now: Long = System.currentTimeMillis()): Int {
        var reset = 0
        for ((trackId, checkedPath) in checked) reset += resetMissingFile(trackId, checkedPath, now)
        return reset
    }

    /**
     * Forgets that the user picked this track's audio in Failed Matches
     * (#531): a FLAC upgrade they asked for replaced the pick, and a later
     * re-download should get the FLAC again, not the picked video.
     */
    @Query("UPDATE tracks SET match_picked_at = NULL WHERE id = :trackId AND match_picked_at IS NOT NULL")
    suspend fun clearMatchPick(trackId: Long)

    /**
     * Records that the user picked this track's video themselves in Failed
     * Matches ("find it yourself", #19), as [completeSwap] does for a swap:
     * the FLAC sweep then leaves it out and a re-download gets exactly that
     * video (#531).
     */
    @Query("UPDATE tracks SET match_picked_at = :pickedAt WHERE id = :trackId")
    suspend fun markMatchPicked(trackId: Long, pickedAt: Long)

    /**
     * How many tracks the library had downloaded and no longer has on disk.
     * On a restored backup this is the whole download collection: the rows
     * survive in the database, the audio does not.
     */
    @Query("SELECT COUNT(*) FROM tracks WHERE " + RESTORABLE_DOWNLOAD)
    suspend fun countRestorableDownloads(): Int

    /** Live count for the Library & Storage card. */
    @Query("SELECT COUNT(*) FROM tracks WHERE " + RESTORABLE_DOWNLOAD)
    fun observeRestorableDownloads(): kotlinx.coroutines.flow.Flow<Int>

    /** The tracks behind [countRestorableDownloads], oldest loss first. */
    @Query("SELECT id FROM tracks WHERE " + RESTORABLE_DOWNLOAD + " ORDER BY download_missing_at ASC, id ASC")
    suspend fun restorableDownloadIds(): List<Long>

    /** Update an existing track entity. */
    @Update
    suspend fun update(track: TrackEntity)

    /** Delete a track entity. */
    @Delete
    suspend fun delete(track: TrackEntity)

    /** Delete a track row by id. Used by BlocklistGuard's atomic block transaction. */
    @Query("DELETE FROM tracks WHERE id = :trackId")
    suspend fun deleteById(trackId: Long)

    /**
     * Top artists in the library ranked by track count. Used by the
     * Stash Discover seeding fallback — when a fresh-install user has no
     * listening_events yet, their library's most-present artists are the
     * best proxy for "what they care about" to feed Last.fm's
     * `artist.getSimilar`. Only considers downloaded, non-blacklisted
     * tracks so pending-download stubs don't skew the ranking.
     */
    @Query(
        """
        SELECT t.artist
        FROM tracks t
        LEFT JOIN track_blocklist bl
            ON bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
            OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
            OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
        WHERE t.is_downloaded = 1
          AND t.artist != ''
          AND bl.canonical_key IS NULL
        GROUP BY LOWER(t.artist)
        ORDER BY COUNT(*) DESC
        LIMIT :limit
        """
    )
    suspend fun getTopArtistsByTrackCount(limit: Int): List<String>

    /**
     * Top downloaded tracks by Last.fm scrobble count, returned as
     * (artist, title) pairs ready for [com.stash.core.data.mix.MixSeedGenerator]'s
     * TRACK_SIMILAR seed source. Used as the third tier (final fallback)
     * of the seedTracks fallback chain — for users with no recent listening
     * events but who have been scrobbling to Last.fm for a while, the LFM
     * playcount carries meaningful taste signal.
     *
     * Filters to is_downloaded = 1 because the seed needs to actually be a
     * library track (not a stub); and lastfm_user_playcount > 0 to ensure
     * meaningful signal (NULL or 0 means "never scrobbled / no LFM data").
     */
    @Query(
        """
        SELECT artist AS artist, title AS title
        FROM tracks
        WHERE is_downloaded = 1
          AND lastfm_user_playcount IS NOT NULL
          AND lastfm_user_playcount > 0
        ORDER BY lastfm_user_playcount DESC
        LIMIT :limit
        """
    )
    suspend fun getTopTracksByLfmPlaycount(limit: Int): List<TrackArtistTitle>

    // ── List queries (all reactive) ─────────────────────────────────────

    /**
     * The Library's Songs list in Download mode, as ids: every downloaded song that isn't blocked,
     * newest first. Their rows come from [getLibraryRows], a few hundred at a time
     * ([com.stash.core.data.repository.LibrarySongs]): reading 66,000 whole rows in one go took
     * more memory than some phones allow, again after every counted listen.
     *
     * `@Transaction` pins each emission to one snapshot, so a concurrent playlist delete can't
     * change the table between CursorWindow refills (#380).
     */
    @Transaction
    @Query(
        """
        SELECT t.id
        FROM tracks t
        LEFT JOIN track_blocklist bl
            ON bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
            OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
            OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
        WHERE bl.canonical_key IS NULL
          -- A cloud song is the user's own library even before it's downloaded (spec 2026-10-19).
          AND (t.is_downloaded = 1 OR t.source = 'CLOUD')
        -- Songs added together (one sync) share a date: the later row first, the same on every read.
        ORDER BY t.date_added DESC, t.id DESC
        """
    )
    fun getLibraryIdsByDateAdded(): Flow<List<Long>>

    /**
     * [getLibraryIdsByDateAdded] with online tracks: everything downloaded, plus not-downloaded
     * tracks that sit in an active, non-mix playlist ([IN_LIBRARY], which the
     * Artists and Albums "In your library" filter shares).
     */
    @Transaction
    @Query(
        "SELECT t.id FROM tracks t WHERE " + IN_LIBRARY + """
        ORDER BY t.date_added DESC, t.id DESC
        """
    )
    fun getLibraryWithOnlineIdsByDateAdded(): Flow<List<Long>>

    /** The Songs list's rows of [ids], in no particular order; an id that is gone has none. At most 900 ids. */
    @Query("SELECT " + LIBRARY_ROW_COLUMNS + " FROM tracks t WHERE t.id IN (:ids)")
    suspend fun getLibraryRows(ids: List<Long>): List<LibraryTrackRow>

    /**
     * Candidate tracks for a "by artist" query.
     *
     * v0.9.x — the exact `artist = :artist` predicate could not see
     * collaboration rows whose credit is a superset of the query
     * ("Metro Boomin, Travis Scott" for query "Metro Boomin"), and a
     * whole-library scan in the repository to catch them is wasteful.
     * This query keeps the *narrowing* in SQL: equal-or-LIKE against
     * both `artist` and `album_artist` returns a small superset, then
     * [com.stash.core.common.matchesArtistCredits] in the repository
     * filters it to the exact credit match. LIKE's `%`-wrapping is
     * deliberately loose here — the repository filter is the authority,
     * SQL only avoids pulling the whole table.
     *
     * [includeNotDownloaded] is the Download switch's Library rule: false
     * (Download) keeps downloaded rows only, true (Stream only) keeps every
     * row. Callers MUST pass it explicitly — see [getByPlaylist].
     *
     * [libraryOnly] is Stream only's "In your library" filter: true keeps only the songs Songs
     * lists ([IN_LIBRARY]). The repository passes false in Download.
     */
    @Query(
        """
        SELECT * FROM tracks t
        WHERE (is_downloaded = 1 OR source = 'CLOUD' OR :includeNotDownloaded)
          AND (:libraryOnly = 0 OR (""" + IN_LIBRARY + """))
          AND (artist = :artist
           OR album_artist = :artist
           OR artist LIKE '%' || :artist || '%'
           OR album_artist LIKE '%' || :artist || '%')
        ORDER BY album ASC, title ASC, id ASC
        """,
    )
    fun getByArtist(artist: String, includeNotDownloaded: Boolean, libraryOnly: Boolean): Flow<List<TrackEntity>>

    /**
     * Candidate tracks for an album page and an album card's Play / Add to queue: every row whose
     * `album` equals [album] ignoring case. The repository narrows them to the card's artist with
     * [com.stash.core.common.matchesArtistCredits].
     *
     * `COLLATE NOCASE` folds ASCII case only, the same fold as the `LIKE` in [getByArtist]; the
     * Albums grid merges cards by a full Unicode lower-case, so an album whose title differs from
     * itself only in a non-ASCII letter's case ("Été" / "été") lists the spelling it was opened
     * with. Ordered newest first, as the page was when it read the Songs feed.
     *
     * [includeNotDownloaded] and [libraryOnly] follow the same rules as [getByArtist].
     */
    @Query(
        """
        SELECT * FROM tracks t
        WHERE album = :album COLLATE NOCASE
          AND album != ''
          AND (is_downloaded = 1 OR source = 'CLOUD' OR :includeNotDownloaded)
          AND (:libraryOnly = 0 OR (""" + IN_LIBRARY + """))
        ORDER BY date_added DESC, id DESC
        """,
    )
    fun getByAlbum(album: String, includeNotDownloaded: Boolean, libraryOnly: Boolean): Flow<List<TrackEntity>>

    /**
     * All tracks belonging to a playlist, resolved through the
     * [playlist_tracks] join table. Only includes non-removed entries.
     *
     * v0.9.27 — `includeStreamable` widens the predicate to also surface
     * stream-only tracks (`is_downloaded = 0 AND is_streamable = 1`) so
     * Online streaming mode can render playlists whose tracks aren't on
     * disk yet. Callers MUST pass the flag explicitly — Room's kapt
     * processor doesn't reliably honour Kotlin default values on @Query.
     * Checked-but-unavailable rows (checked_at != null AND is_streamable = 0)
     * are always excluded; unchecked rows (checked_at IS NULL) are also
     * excluded so they don't pop in/out as the worker drains.
     *
     * STASH_MIX exemption — Stash Mixes are an inherently online discovery
     * surface (recipe-driven, Last.fm-seeded, stream-only by design; see the
     * v0.9.37 stream-only design doc). Their streamable tracks stay visible
     * even when [includeStreamable] is false (Offline mode), so the full mix
     * renders instead of collapsing to the handful of manually-downloaded
     * tracks. The per-tap connectivity guard in PlaylistDetailViewModel still
     * governs whether a stream-only track can actually play. Other playlist
     * types remain downloaded-only in Offline mode (Library = your saved music).
     *
     * `@Transaction`: a large playlist's detail feed spans CursorWindows the
     * same way the Library feed does (#380) — one snapshot per emission so a
     * concurrent delete can't race the window refills.
     *
     * The trailing `pt.added_at, t.id` make the order total. Positions can
     * tie — in REFRESH a kept `locally_added` row keeps its old position while
     * the sync renumbers its own rows from 0 — and tied rows otherwise came
     * back in whatever order SQLite chose, so they could swap between
     * emissions.
     *
     * A playlist the listener put into their own order (Edit order, [PlaylistOrderDao]) follows its ranks first;
     * a song with no rank yet (arrived after the last move) comes after them, in the service's order. A saved album
     * ([SAVED_ALBUM]) always plays in album order, even one reordered before albums lost Edit order (2026-11-02).
     * Keep this ORDER BY in step with [PlaylistOrderDao.memberIdsInOrder].
     */
    @Transaction
    @Query(
        """
        SELECT t.* FROM tracks t
        INNER JOIN playlist_tracks pt ON t.id = pt.track_id
        INNER JOIN playlists p ON pt.playlist_id = p.id
        LEFT JOIN playlist_order o ON o.playlist_id = pt.playlist_id AND NOT """ + SAVED_ALBUM + """
        LEFT JOIN playlist_order_entries e ON e.playlist_id = pt.playlist_id AND e.track_id = pt.track_id
        LEFT JOIN track_blocklist bl
            ON bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
            OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
            OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
        WHERE pt.playlist_id = :playlistId
          AND pt.removed_at IS NULL
          AND bl.canonical_key IS NULL
          AND (
              t.is_downloaded = 1
              OR t.source = 'CLOUD'
              OR :includeStreamable
              OR (p.type = 'STASH_MIX' AND t.is_streamable = 1)
          )
        ORDER BY
            CASE WHEN o.playlist_id IS NOT NULL THEN e.rank IS NULL END ASC,
            CASE WHEN o.playlist_id IS NOT NULL THEN e.rank END ASC,
            CASE WHEN p.type = 'DAILY_MIX' AND o.playlist_id IS NULL THEN pt.added_at END DESC,
            pt.position ASC,
            pt.added_at ASC,
            t.id ASC
        """
    )
    fun getByPlaylist(playlistId: Long, includeStreamable: Boolean): Flow<List<TrackEntity>>

    /**
     * How many rows [getByPlaylist] would emit — same joins, same filters —
     * without materialising them, for the cached `track_count` badge.
     *
     * Recounting via `getByPlaylist(...).first().size` loads every member's
     * full row; done after each add of a multi-select batch, that made adding
     * 1,000 songs ~500k row loads. Each (playlist, track) pair is one
     * `playlist_tracks` row (primary key) and the blocklist LEFT JOIN keeps only
     * unmatched tracks, which join to exactly one NULL row, so COUNT(*) equals
     * the list size.
     */
    @Query(
        """
        SELECT COUNT(*) FROM tracks t
        INNER JOIN playlist_tracks pt ON t.id = pt.track_id
        INNER JOIN playlists p ON pt.playlist_id = p.id
        LEFT JOIN track_blocklist bl
            ON bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
            OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
            OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
        WHERE pt.playlist_id = :playlistId
          AND pt.removed_at IS NULL
          AND bl.canonical_key IS NULL
          AND (
              t.is_downloaded = 1
              OR t.source = 'CLOUD'
              OR :includeStreamable
              OR (p.type = 'STASH_MIX' AND t.is_streamable = 1)
          )
        """
    )
    suspend fun countByPlaylist(playlistId: Long, includeStreamable: Boolean): Int

    /** Most-recently-added downloaded tracks, limited to [limit] results. */
    /**
     * Returns every downloaded track whose `file_path` starts with [pathPrefix].
     * Used by the library-migration flow to enumerate tracks still stored in
     * internal app-private storage when the user picks an external SAF target.
     */
    @Query("""
        SELECT * FROM tracks
        WHERE is_downloaded = 1
          AND file_path IS NOT NULL
          AND file_path LIKE :pathPrefix || '%'
    """)
    suspend fun getDownloadedTracksWithPathPrefix(pathPrefix: String): List<TrackEntity>

    /**
     * How many rows [getDownloadedTracksWithPathPrefix] would return — the
     * Settings gate for the "Move library" button. The full SELECT loads and
     * deserialises every entity just to count them, which on a few-thousand-
     * track library took most of the visible latency opening
     * Settings › Library & Storage (the count runs there on every entry).
     */
    @Query("""
        SELECT COUNT(*) FROM tracks
        WHERE is_downloaded = 1
          AND file_path IS NOT NULL
          AND file_path LIKE :pathPrefix || '%'
    """)
    suspend fun countDownloadedTracksWithPathPrefix(pathPrefix: String): Int

    @Query("SELECT * FROM tracks WHERE is_downloaded = 1 ORDER BY date_added DESC LIMIT :limit")
    fun getRecentlyAdded(limit: Int): Flow<List<TrackEntity>>

    /** Most-played tracks, limited to [limit] results. */
    @Query("SELECT * FROM tracks WHERE play_count > 0 ORDER BY play_count DESC LIMIT :limit")
    fun getMostPlayed(limit: Int): Flow<List<TrackEntity>>

    // ── Single-item lookups ─────────────────────────────────────────────

    /** Find a track by its Spotify URI, or null if not found. */
    @Query("SELECT * FROM tracks WHERE spotify_uri = :spotifyUri LIMIT 1")
    suspend fun findBySpotifyUri(spotifyUri: String): TrackEntity?

    /** Find a track by its YouTube video ID, or null if not found. */
    @Query("SELECT * FROM tracks WHERE youtube_id = :youtubeId LIMIT 1")
    suspend fun findByYoutubeId(youtubeId: String): TrackEntity?

    /**
     * The row a merge pointed the merged-away id [value] of [kind] at (`track_aliases`, schema 76),
     * or null. Look the id up in its own column first: an alias only stands in for an id no row
     * holds any more. See [findByYoutubeIdOrAlias] and its siblings.
     */
    @Query(
        """
        SELECT t.* FROM tracks t INNER JOIN track_aliases a ON a.track_id = t.id
        WHERE a.kind = :kind AND a.value = :value
        LIMIT 1
        """,
    )
    suspend fun findByAlias(kind: String, value: String): TrackEntity?

    /**
     * Of [youtubeIds], the videos whose song is downloaded, again whenever a song changes. Each stands for the row
     * [findByYoutubeIdOrAlias] finds: the one holding it, or the one a merge pointed it at when no row does. Bound
     * twice, so at most half of [com.stash.core.data.db.SQLITE_BIND_LIMIT] at a time.
     */
    @Query(
        """
        SELECT t.youtube_id FROM tracks t
        WHERE t.youtube_id IN (:youtubeIds) AND t.is_downloaded = 1
        UNION
        SELECT a.value FROM track_aliases a INNER JOIN tracks t ON t.id = a.track_id
        WHERE a.kind = 'youtube_id' AND a.value IN (:youtubeIds) AND t.is_downloaded = 1
          AND NOT EXISTS (SELECT 1 FROM tracks own WHERE own.youtube_id = a.value)
        """,
    )
    fun observeDownloadedYoutubeIds(youtubeIds: List<String>): Flow<List<String>>

    /** Of [trackIds] (at most [com.stash.core.data.db.SQLITE_BIND_LIMIT]), the downloaded songs, again whenever a song changes. */
    @Query("SELECT id FROM tracks WHERE id IN (:trackIds) AND is_downloaded = 1")
    fun observeDownloadedIds(trackIds: List<Long>): Flow<List<Long>>

    @Query("SELECT * FROM track_aliases WHERE kind = :kind AND value IN (:values)")
    suspend fun aliasRowsRaw(kind: String, values: List<String>): List<TrackAliasEntity>

    /**
     * For each of [trackIds] that a duplicate merge took away, the row it went into (schema 76,
     * `track_aliases` kind `track_id`): two batched reads, chunked for the bind cap. Ids that were
     * never merged away are absent from the map. What a saved queue's ids go through on a cold start.
     */
    suspend fun mergedIntoAll(trackIds: Collection<Long>): Map<Long, TrackEntity> {
        if (trackIds.isEmpty()) return emptyMap()
        val aliases = trackIds.map(Long::toString).distinct()
            .chunkedForBind { aliasRowsRaw(TrackAliasEntity.KIND_TRACK_ID, it) }
        if (aliases.isEmpty()) return emptyMap()
        val rows = getByIds(aliases.map { it.trackId }.distinct()).associateBy { it.id }
        return aliases.mapNotNull { alias -> rows[alias.trackId]?.let { alias.value.toLong() to it } }.toMap()
    }

    /** The merged-away ids of [kind] that now stand for one of [trackIds]: [aliasRowsRaw] the other way round. */
    @Query("SELECT * FROM track_aliases WHERE kind = :kind AND track_id IN (:trackIds)")
    suspend fun aliasRowsOf(kind: String, trackIds: List<Long>): List<TrackAliasEntity>

    /** How many rows merges have taken away, said again after each merge: for what is kept outside the database by row id. */
    @Query("SELECT COUNT(*) FROM track_aliases WHERE kind = 'track_id'")
    fun mergedAwayCount(): Flow<Int>

    @Query("SELECT * FROM tracks WHERE soundcloud_id = :soundCloudId LIMIT 1")
    suspend fun findBySoundCloudId(soundCloudId: String): TrackEntity?

    @Query("SELECT * FROM tracks WHERE soundcloud_id IN (:ids)")
    suspend fun findBySoundCloudIds(ids: List<String>): List<TrackEntity>

    @Query("UPDATE tracks SET soundcloud_preview = :preview WHERE id = :id")
    suspend fun updateSoundCloudPreview(id: Long, preview: Boolean)

    @Query("SELECT * FROM tracks WHERE isrc IN (:ids) ORDER BY is_downloaded DESC, id ASC")
    suspend fun findByIsrcs(ids: List<String>): List<TrackEntity>

    /** Find a track by exact ISRC, preferring a downloaded row (Listen Together's exact match, spec 2026-09-24 §4). */
    @Query("SELECT * FROM tracks WHERE isrc = :isrc ORDER BY is_downloaded DESC, id ASC LIMIT 1")
    suspend fun findByIsrc(isrc: String): TrackEntity?

    /**
     * Find a track by its canonical title + artist combination.
     * Used for cross-source deduplication.
     */
    @Query(
        """
        SELECT * FROM tracks
        WHERE canonical_title = :title AND canonical_artist = :artist
        LIMIT 1
        """
    )
    suspend fun findByCanonicalIdentity(title: String, artist: String): TrackEntity?

    /**
     * The listener's songs by [artist] as written that YouTube has, the most played first: where a radio starts for
     * an artist the catalogues don't know (recommendations v2).
     */
    @Query(
        """
        SELECT title, youtube_id AS videoId FROM tracks
        WHERE artist = :artist COLLATE NOCASE AND youtube_id IS NOT NULL AND youtube_id != ''
        ORDER BY play_count DESC, id ASC LIMIT :limit
        """
    )
    suspend fun youtubeVideosByArtist(artist: String, limit: Int): List<TitledVideo>

    /** Every row with these canonical words, oldest first (the mirror skips one that already stands for another song). */
    @Query("SELECT * FROM tracks WHERE canonical_title = :title AND canonical_artist = :artist ORDER BY id ASC")
    suspend fun findAllByCanonicalIdentity(title: String, artist: String): List<TrackEntity>

    /**
     * Every row with exactly these words as written, oldest first: how a song whose canonical words are blank (a title that is
     * only brackets, "(Intro)") is found again, since every lookup by canonical words skips a blank pair. Rare, so no index.
     */
    @Query("SELECT * FROM tracks WHERE title = :title AND artist = :artist ORDER BY id ASC")
    suspend fun findAllByExactWords(title: String, artist: String): List<TrackEntity>

    /**
     * The next [limit] rows after [afterId], in id order, with just the columns the canonical
     * recompute reads. Keyset paging on the primary key: each page is an index seek, however far
     * into a ~19k-row library a resumed run starts.
     */
    @Query(
        """
        SELECT id, title, artist, canonical_title, canonical_artist FROM tracks
        WHERE id > :afterId
        ORDER BY id ASC
        LIMIT :limit
        """
    )
    suspend fun canonicalWordsAfter(afterId: Long, limit: Int): List<CanonicalWordsRow>

    /**
     * Re-keys one row's canonical words, only while they are still [oldTitle] / [oldArtist]: a
     * writer that changed them since the recompute read the row (the YouTube canonicalizer, a
     * concurrent sync) wins, and this write is skipped. Touches no other column and no other row.
     *
     * @return 1 when the row was re-keyed, 0 when it had changed (or is gone).
     */
    @Query(
        """
        UPDATE tracks
        SET canonical_title = :newTitle, canonical_artist = :newArtist
        WHERE id = :id AND canonical_title = :oldTitle AND canonical_artist = :oldArtist
        """
    )
    suspend fun recomputeCanonicalIfUnchanged(
        id: Long,
        oldTitle: String,
        oldArtist: String,
        newTitle: String,
        newArtist: String,
    ): Int

    /**
     * Consolidated lookup used by the sync diff pass: matches by Spotify
     * URI first, then YouTube ID, then canonical identity — in the same
     * priority order as the three separate calls it replaces. Folds the
     * old 3-query N+1 into a single DB round-trip per remote track.
     *
     * Pass `null` for any identifier you don't have; the `:xIsNull` flag
     * lets us skip that branch cheaply (SQLite short-circuits the OR).
     * Canonical fallback is always required — callers normalise the
     * remote title/artist before calling.
     */
    @Query(
        """
        SELECT * FROM tracks
        WHERE (:spotifyUriIsNull = 0 AND spotify_uri = :spotifyUri)
           OR (:youtubeIdIsNull = 0 AND youtube_id = :youtubeId)
           OR (canonical_title = :canonicalTitle AND canonical_artist = :canonicalArtist)
        ORDER BY
            CASE
                WHEN :spotifyUriIsNull = 0 AND spotify_uri = :spotifyUri THEN 0
                WHEN :youtubeIdIsNull = 0 AND youtube_id = :youtubeId THEN 1
                ELSE 2
            END
        LIMIT 1
        """
    )
    suspend fun findByAnyIdentity(
        spotifyUri: String?,
        spotifyUriIsNull: Int,
        youtubeId: String?,
        youtubeIdIsNull: Int,
        canonicalTitle: String,
        canonicalArtist: String,
    ): TrackEntity?

    /**
     * Batched counterpart to [findByAnyIdentity] used by DiffWorker's bulk
     * sync-diff pass. Returns every track matching ANY of the given
     * identifiers in one round-trip instead of one SELECT per remote
     * snapshot (a 9,000-track sync previously issued 9,000 individual
     * lookups here). Callers reconstruct the per-snapshot priority match
     * (spotifyUri > youtubeId > canonical identity) in memory from the
     * returned candidate set.
     *
     * Callers MUST NOT pass an empty list for any parameter — an empty
     * SQLite `IN ()` clause is a syntax error. Pass a sentinel value
     * (e.g. a value guaranteed not to appear in real data) instead of an
     * empty list when a caller has no identifiers of that kind.
     *
     * Do not call this directly — use [findExistingForBatch], which chunks
     * the key lists so no single query exceeds SQLite's bind-variable cap
     * (999 on Android <= 11; a ~500-track playlist blows it and the whole
     * sync fails with "too many SQL variables" — issue #337), and narrows the
     * canonical branch from title to (title, artist).
     *
     * Every branch is a bare indexed column, so SQLite answers the OR as a
     * union of three index searches: spotify_uri and youtube_id by their
     * unique indexes, canonical_title by the (canonical_title,
     * canonical_artist) index (schema 55). It used to match
     * `canonical_title || '|' || canonical_artist`, which no index can serve:
     * every sync of every playlist scanned the whole table. Pinned by
     * TrackDaoCanonicalIndexTest.
     */
    @Query(
        """
        SELECT * FROM tracks
        WHERE spotify_uri IN (:spotifyUris)
           OR youtube_id IN (:youtubeIds)
           OR canonical_title IN (:canonicalTitles)
        """
    )
    suspend fun findExistingForBatchRaw(
        spotifyUris: List<String>,
        youtubeIds: List<String>,
        canonicalTitles: List<String>,
    ): List<TrackEntity>

    /**
     * Every track whose Spotify URI is in [spotifyUris], whose video id is in
     * [youtubeIds], or whose (canonical_title, canonical_artist) is one of
     * [canonicalIdentities]. Bind-safe: when the combined key count fits one
     * query it is one query; otherwise each dimension is queried in chunks
     * (other dimensions padded with a never-match sentinel) and the results
     * are unioned by id.
     *
     * The query matches the canonical branch by title alone (so it can use
     * the index); a row that shares only the title with a wanted identity is
     * dropped here, so callers get exactly the rows they asked for. A blank
     * identity ([TrackCanonical.isBlankKey]: "(Intro)", no artist) is skipped:
     * `canonical_title IN ('')` loaded every local import, per playlist,
     * every sync, inside the diff's write transaction.
     */
    suspend fun findExistingForBatch(
        spotifyUris: List<String>,
        youtubeIds: List<String>,
        canonicalIdentities: List<Pair<String, String>>,
    ): List<TrackEntity> {
        val wantedIdentities = canonicalIdentities.filterNot { (t, a) -> TrackCanonical.isBlankKey(t, a) }
        // Never an empty IN (): that is a syntax error.
        val titles = wantedIdentities.map { it.first }.distinct().ifEmpty { listOf(BATCH_NEVER_MATCH) }
        val rows = if (spotifyUris.size + youtubeIds.size + titles.size <= BATCH_BIND_LIMIT) {
            findExistingForBatchRaw(spotifyUris, youtubeIds, titles)
        } else {
            val pad = listOf(BATCH_NEVER_MATCH)
            val byId = LinkedHashMap<Long, TrackEntity>()
            spotifyUris.chunked(BATCH_BIND_LIMIT).forEach { chunk ->
                findExistingForBatchRaw(chunk, pad, pad).forEach { byId[it.id] = it }
            }
            youtubeIds.chunked(BATCH_BIND_LIMIT).forEach { chunk ->
                findExistingForBatchRaw(pad, chunk, pad).forEach { byId[it.id] = it }
            }
            titles.chunked(BATCH_BIND_LIMIT).forEach { chunk ->
                findExistingForBatchRaw(pad, pad, chunk).forEach { byId[it.id] = it }
            }
            byId.values.toList()
        }
        val uris = spotifyUris.toHashSet()
        val videoIds = youtubeIds.toHashSet()
        val identities = wantedIdentities.toHashSet()
        return rows.filter {
            it.spotifyUri in uris || it.youtubeId in videoIds ||
                (it.canonicalTitle to it.canonicalArtist) in identities
        }
    }

    /** Find a track by primary key. */
    @Query("SELECT * FROM tracks WHERE id = :trackId LIMIT 1")
    suspend fun getById(trackId: Long): TrackEntity?

    /**
     * The [limit] songs liked most recently, newest first: liked in Stash, or saved on Spotify, YouTube Music or
     * Last.fm (each like's own time). Home's "Because you like" seeds from them.
     */
    @Query(
        """
        SELECT id FROM tracks
        WHERE stash_liked_at IS NOT NULL OR spotify_saved_at IS NOT NULL
           OR ytmusic_saved_at IS NOT NULL OR lastfm_loved_at IS NOT NULL
        ORDER BY MAX(COALESCE(stash_liked_at, 0), COALESCE(spotify_saved_at, 0),
                     COALESCE(ytmusic_saved_at, 0), COALESCE(lastfm_loved_at, 0)) DESC, id DESC
        LIMIT :limit
        """
    )
    suspend fun recentlyLikedIds(limit: Int): List<Long>

    @Query("SELECT * FROM tracks WHERE id IN (:trackIds)")
    suspend fun getByIdsRaw(trackIds: List<Long>): List<TrackEntity>

    /**
     * Batch lookup by primary key, chunked so a library-sized id list (e.g. a
     * >999-track persisted playback queue) can't blow SQLite's bind cap and
     * crash resume (#337). SQLite's `IN` does not preserve the order of
     * [trackIds]; callers that need the original order must re-sort the result.
     */
    suspend fun getByIds(trackIds: List<Long>): List<TrackEntity> =
        trackIds.chunkedForBind { getByIdsRaw(it) }

    @Query("SELECT id, title, artist, lastfm_user_playcount, lastfm_user_loved FROM tracks WHERE id IN (:trackIds)")
    suspend fun getMixSongsRaw(trackIds: List<Long>): List<MixPoolTrack>

    /** [trackIds] as a mix reads them ([MixPoolTrack]), without the whole rows. In no set order, as [getByIds]. */
    suspend fun getMixSongs(trackIds: List<Long>): List<MixPoolTrack> = trackIds.chunkedForBind { getMixSongsRaw(it) }

    // ── Download tracking ────────────────────────────────────────────────

    /**
     * Atomically marks a track as downloaded and records its file path,
     * size, and (optionally) its delivered audio-quality columns.
     *
     * `sampleRateHz` and `bitsPerSample` are nullable for backward compat
     * with non-lossless callers (yt-dlp path doesn't surface them) and use
     * `COALESCE` so passing null preserves any value populated by an
     * earlier download — important when the lossy fallback runs after a
     * lossless attempt completed.
     *
     * @param trackId       Primary key of the track.
     * @param filePath      Absolute path to the downloaded audio file on disk.
     * @param fileSizeBytes Size of the downloaded file in bytes.
     * @param downloadedAt  Wall-clock millis the row was marked complete.
     * @param sampleRateHz  Audio sample rate in Hz, or null to preserve existing.
     * @param bitsPerSample Audio bit-depth, or null to preserve existing.
     * @param keepShrunk    True when the file is the one the track had, moved or found again: what Shrink my library
     *                      made of it still holds ([TrackEntity.shrunkTo]). A new download clears that.
     * @return Number of rows updated (expected to be exactly one).
     */
    @Query(
        """
        UPDATE tracks
        SET is_downloaded = 1,
            file_path = :filePath,
            file_size_bytes = :fileSizeBytes,
            date_added = :downloadedAt,
            download_missing_at = NULL,
            sample_rate_hz = COALESCE(:sampleRateHz, sample_rate_hz),
            bits_per_sample = COALESCE(:bitsPerSample, bits_per_sample),
            shrunk_to = CASE WHEN :keepShrunk THEN shrunk_to ELSE NULL END
        WHERE id = :trackId
        """
    )
    suspend fun markAsDownloaded(
        trackId: Long,
        filePath: String,
        fileSizeBytes: Long,
        downloadedAt: Long = System.currentTimeMillis(),
        sampleRateHz: Int? = null,
        bitsPerSample: Int? = null,
        keepShrunk: Boolean = false,
    ): Int

    /**
     * The one write that finishes a wrong-match swap (#531): nothing about the
     * track changes before it, so a failure or the app dying mid-swap leaves
     * the track as it was. It sets the new video id, guarded like
     * [updateYoutubeIdIfUnclaimed] so it can't take a video another track got
     * meanwhile, and the replacement file with its format, bitrate, length
     * (null [durationMs] keeps the row's) and quality columns written
     * outright, nulls included: [markAsDownloaded]'s COALESCE would keep a
     * replaced FLAC's 24-bit depth on lossy audio. Loudness and tuning are cleared so the
     * background passes measure the new recording, [metadataEmbeddedAt] says
     * whether Stash's tags were written, the wrong-match flag is cleared, and
     * [TrackEntity.matchPickedAt] records that the user picked this audio.
     *
     * @return rows updated: 1, or 0 when another track has the video or the
     *   track is gone (and nothing was written).
     */
    @Query(
        """
        UPDATE tracks
        SET is_downloaded = 1,
            file_path = :filePath,
            file_size_bytes = :fileSizeBytes,
            date_added = :downloadedAt,
            download_missing_at = NULL,
            sample_rate_hz = :sampleRateHz,
            bits_per_sample = :bitsPerSample,
            loudness_lufs = NULL,
            true_peak_dbfs = NULL,
            loudness_measured_at = NULL,
            tuning_cents = NULL,
            tuning_confidence = NULL,
            tuning_measured_at = NULL,
            match_flagged = 0,
            match_picked_at = :pickedAt,
            shrunk_to = NULL,
            youtube_id = :youtubeId,
            file_format = :fileFormat,
            quality_kbps = :qualityKbps,
            duration_ms = COALESCE(:durationMs, duration_ms),
            metadata_embedded_at = :metadataEmbeddedAt
        WHERE id = :trackId
          AND NOT EXISTS (
              SELECT 1 FROM tracks WHERE youtube_id = :youtubeId AND id != :trackId
          )
        """
    )
    suspend fun completeSwap(
        trackId: Long,
        youtubeId: String,
        filePath: String,
        fileSizeBytes: Long,
        fileFormat: String,
        qualityKbps: Int,
        sampleRateHz: Int?,
        bitsPerSample: Int?,
        durationMs: Long?,
        metadataEmbeddedAt: Long?,
        pickedAt: Long,
        downloadedAt: Long,
    ): Int

    /**
     * v0.9.26 — fill `album` on a row that previously had no album recorded,
     * using the value the user provided via album-context download (Album
     * Discovery's "Download all" or per-row download from the album page).
     * No-op when the column already has a value, so prior cross-identity
     * matches don't get clobbered.
     *
     * Without this, an existing tracks row matched by canonical identity
     * (same artist+title from a Spotify sync, no album recorded) stays
     * with album = "" and the Library Albums tab still doesn't see it
     * even though the user just downloaded it from a specific album page.
     */
    @Query("UPDATE tracks SET album = :album WHERE id = :trackId AND album = ''")
    suspend fun updateAlbumIfEmpty(trackId: Long, album: String)

    /** v0.9.26 — see [updateAlbumIfEmpty]; same shape for the new column. */
    @Query("UPDATE tracks SET album_artist = :albumArtist WHERE id = :trackId AND album_artist = ''")
    suspend fun updateAlbumArtistIfEmpty(trackId: Long, albumArtist: String)

    /**
     * v0.9.26 — rows the album-metadata backfill should attempt to fill in.
     * Only `is_downloaded = 1 AND album = ''` rows with a non-null file path
     * are candidates (we need the file on disk to read its embedded tag).
     */
    @Query(
        """
        SELECT id, file_path AS filePath
        FROM tracks
        WHERE is_downloaded = 1
          AND (album = '' OR album_artist = '')
          AND file_path IS NOT NULL
        """
    )
    suspend fun tracksNeedingAlbumBackfill(): List<TrackBackfillRow>

    /**
     * Records the codec and bitrate of a downloaded file. Called immediately
     * after [markAsDownloaded] from the sync path, with values read from the
     * file's own container via `AudioDurationExtractor.extract`. Historically
     * these columns sat at their defaults (`"opus"` / `0`) for every
     * sync-downloaded row even though the file on disk was AAC 128 — Library
     * Health relies on these being truthful to compute format-141 yield etc.
     */
    @Query(
        """
        UPDATE tracks
        SET file_format = :fileFormat,
            quality_kbps = :qualityKbps
        WHERE id = :trackId
        """
    )
    suspend fun setFormatAndQuality(trackId: Long, fileFormat: String, qualityKbps: Int)

    /**
     * Unconditionally overwrites `duration_ms`. Distinct from the older
     * [fillMissingDuration] which guards on `duration_ms = 0`. Used by the
     * download path to reconcile cases where Spotify's track length and
     * the YouTube match's actual length disagree (live cuts, extended
     * versions). Don't call this for stub tracks pre-download — use
     * [fillMissingDuration] if you only want to fill on absence.
     */
    @Query("UPDATE tracks SET duration_ms = :durationMs WHERE id = :trackId")
    suspend fun setDuration(trackId: Long, durationMs: Long)

    // ── Library Health ──────────────────────────────────────────────────

    /**
     * Returns the format/bitrate breakdown of every downloaded track.
     * Bitrates are bucketed in SQL into the standard music-codec bands so
     * the UI doesn't have to render a histogram with one column per
     * literal kbps value (Opus VBR alone produces dozens of distinct
     * numbers). Used by the Library Health screen.
     */
    @Query(
        """
        SELECT
            file_format AS format,
            CASE
                WHEN quality_kbps = 0 THEN 'unknown'
                WHEN quality_kbps < 100 THEN '<100'
                WHEN quality_kbps BETWEEN 100 AND 144 THEN '~128'
                WHEN quality_kbps BETWEEN 145 AND 192 THEN '~160'
                WHEN quality_kbps BETWEEN 193 AND 244 THEN '~192-224'
                WHEN quality_kbps BETWEEN 245 AND 288 THEN '~256'
                WHEN quality_kbps BETWEEN 289 AND 360 THEN '~320'
                ELSE '>320'
            END AS kbpsBucket,
            COUNT(*) AS trackCount,
            AVG(quality_kbps) AS avgKbps
        FROM tracks
        WHERE is_downloaded = 1
        GROUP BY format, kbpsBucket
        ORDER BY trackCount DESC
        """
    )
    suspend fun getLibraryHealthBuckets(): List<LibraryHealthBucket>

    /**
     * Returns id + filePath for every downloaded track that's still
     * sitting at the historical defaults (`file_format = "opus"` AND
     * `quality_kbps = 0`). Used by the Library Health backfill — after
     * the v0.8.1 download path started writing real metadata, anything
     * left at defaults is a row that pre-dates the fix and can be
     * populated by reading the file once.
     */
    @Query(
        """
        SELECT id, file_path AS filePath
        FROM tracks
        WHERE is_downloaded = 1
          AND file_path IS NOT NULL
          AND file_format = 'opus'
          AND quality_kbps = 0
        """
    )
    suspend fun getRowsNeedingFormatBackfill(): List<TrackBackfillRow>

    /**
     * Returns id + filePath for every downloaded track whose file_size_bytes
     * is still 0 — typically rows from legacy download paths that never
     * populated the column. Used by the Library Health backfill: read the
     * actual size from disk and write it back so the Home Storage stat is
     * accurate. Mirror of [getRowsNeedingFormatBackfill].
     */
    @Query(
        """
        SELECT id, file_path AS filePath
        FROM tracks
        WHERE is_downloaded = 1
          AND file_path IS NOT NULL
          AND file_size_bytes = 0
        """
    )
    suspend fun getRowsNeedingSizeBackfill(): List<TrackBackfillRow>

    /**
     * Updates a single row's file_size_bytes. Companion to [markAsDownloaded]
     * for the backfill path that reads sizes from disk after the fact.
     */
    @Query(
        """
        UPDATE tracks
        SET file_size_bytes = :sizeBytes
        WHERE id = :trackId
        """
    )
    suspend fun setFileSize(trackId: Long, sizeBytes: Long)

    /** [setFileSize] for many songs at once (id to size), so what shows the library hears of it once. */
    @Transaction
    suspend fun setFileSizes(sizes: Map<Long, Long>) {
        for ((trackId, sizeBytes) in sizes) setFileSize(trackId, sizeBytes)
    }

    /**
     * Returns up to [limit] downloaded lossless tracks after row [afterId], in
     * row order, whose `bits_per_sample` or `sample_rate_hz` is still NULL.
     * Used by [QualityInfoBackfillWorker] to fill in quality metadata for
     * tracks downloaded before v0.9.11, and for files recognised on disk.
     *
     * Codec set mirrors the Library lossless filter so we don't pointlessly
     * probe Opus/MP3/AAC files where bit-depth has no meaning.
     */
    @Query(
        """
        SELECT * FROM tracks
        WHERE is_downloaded = 1
          AND file_path IS NOT NULL
          AND LOWER(file_format) IN ('flac', 'alac', 'wav', 'ape', 'tta', 'wv', 'aiff')
          AND (bits_per_sample IS NULL OR sample_rate_hz IS NULL)
          AND id > :afterId
        ORDER BY id
        LIMIT :limit
        """
    )
    suspend fun getMissingQualityInfo(afterId: Long, limit: Int): List<TrackEntity>

    /**
     * Writes a single track's quality metadata. Called per-row by the
     * backfill worker after `AudioDurationExtractor.extract` reads the
     * file. Pass nulls to leave columns untouched (no COALESCE here —
     * the worker only calls this when at least one value is non-null).
     */
    @Query(
        """
        UPDATE tracks
        SET sample_rate_hz = COALESCE(:sampleRateHz, sample_rate_hz),
            bits_per_sample = COALESCE(:bitsPerSample, bits_per_sample)
        WHERE id = :trackId
        """
    )
    suspend fun updateQualityInfo(trackId: Long, sampleRateHz: Int?, bitsPerSample: Int?)

    // ── Loudness normalization (v0.9.25) ────────────────────────────────

    /**
     * Returns up to [limit] downloaded tracks whose loudness has not yet
     * been measured. The `loudness_measured_at IS NULL` filter skips both
     * successfully-measured rows AND failed-sentinel rows (NaN-marked) —
     * any measurement attempt, success or failure, writes the timestamp.
     *
     * `file_path IS NOT NULL` excludes stub rows (queued for download but
     * not yet on disk); the backfill worker can only measure files we have.
     *
     * A separate weekly resurrection query (added later in the plan) picks
     * up the failed-sentinel rows after a cooldown for a single retry pass.
     *
     * Paged by id ([afterId], ascending). Rows the worker cannot measure —
     * a missing file, or a SAF `content://` path the measurer cannot open —
     * stay unstamped on purpose (a re-download must still get measured), so
     * a plain `LIMIT` kept returning the same unmeasurable rows first: with
     * 250 of them, every run measured nothing. The worker now walks past
     * them page by page instead.
     */
    @Query(
        """
        SELECT * FROM tracks
        WHERE loudness_measured_at IS NULL
          AND file_path IS NOT NULL
          AND id > :afterId
        ORDER BY id
        LIMIT :limit
        """
    )
    suspend fun tracksNeedingLoudness(afterId: Long, limit: Int): List<TrackEntity>

    /**
     * Writes a successful loudness measurement: integrated loudness in
     * LUFS, true-peak in dBFS, and the wall-clock timestamp of the
     * measurement. Called by the backfill worker / TrackFinalizer after
     * FFmpeg ebur128 returns valid numbers.
     */
    @Query(
        """
        UPDATE tracks
        SET loudness_lufs = :lufs,
            true_peak_dbfs = :peak,
            loudness_measured_at = :now
        WHERE id = :id
        """
    )
    suspend fun updateLoudness(id: Long, lufs: Float, peak: Float, now: Long)

    /**
     * Marks a track's measurement as attempted-and-failed. Writes
     * `Float.NaN` (intent-level sentinel) to `loudness_lufs` and the
     * wall-clock timestamp to `loudness_measured_at`; `true_peak_dbfs`
     * is left untouched (no UPDATE clause for it).
     *
     * **Round-trip note:** Android/Room's `bindDouble` + SQLite normalise
     * NaN to NULL on storage — readback of `loudness_lufs` after this
     * call comes back as `null`, not NaN. The actual failure-vs-pristine
     * discriminator is `loudness_measured_at`: pristine rows have it null,
     * any attempt (success OR failure) sets it. [tracksNeedingLoudness]
     * is built around this physical discriminator, so failed rows are
     * correctly excluded. The downstream gain computer reads null LUFS
     * as "no gain to apply" — semantically identical to the
     * never-measured branch from the user's perspective.
     *
     * A separate weekly resurrection query (added later in the plan)
     * picks up the failed-sentinel rows after a cooldown for a single
     * retry attempt in case the failure was transient (decode error,
     * file moved during scan, etc).
     */
    @Query(
        """
        UPDATE tracks
        SET loudness_lufs = :nanSentinel,
            loudness_measured_at = :now
        WHERE id = :id
        """
    )
    suspend fun markLoudnessFailed(id: Long, now: Long, nanSentinel: Float = Float.NaN)

    /**
     * Songs in a picked folder (`content://`) whose measurement was marked as failed count as never measured again.
     * Every one of them failed while Stash couldn't read such a file; [tracksNeedingLoudness] then takes them.
     */
    @Query(
        """
        UPDATE tracks
        SET loudness_measured_at = NULL
        WHERE loudness_lufs IS NULL
          AND loudness_measured_at IS NOT NULL
          AND file_path LIKE 'content:%'
        """
    )
    suspend fun forgetFailedPickedFolderLoudness()

    // ── True tuning (v81) ───────────────────────────────────────────────

    /**
     * Up to [limit] downloaded tracks whose tuning has never been measured, paged by id as
     * [tracksNeedingLoudness] is and for the same reason: rows the worker can't open stay unstamped.
     */
    @Query(
        """
        SELECT * FROM tracks
        WHERE tuning_measured_at IS NULL
          AND file_path IS NOT NULL
          AND id > :afterId
        ORDER BY id
        LIMIT :limit
        """
    )
    suspend fun tracksNeedingTuning(afterId: Long, limit: Int): List<TrackEntity>

    /** One track's tuning columns, and each change to them; null while there is no such track. */
    @Query(
        """
        SELECT tuning_cents AS cents, tuning_confidence AS confidence, tuning_measured_at AS measuredAt
        FROM tracks WHERE id = :id
        """
    )
    fun observeTuning(id: Long): Flow<TrackTuningRow?>

    /** A tuning measurement: the offset from the 440 grid in cents, and how sure it is. */
    @Query(
        """
        UPDATE tracks
        SET tuning_cents = :cents,
            tuning_confidence = :confidence,
            tuning_measured_at = :now
        WHERE id = :id
        """
    )
    suspend fun updateTuning(id: Long, cents: Float, confidence: Float, now: Long)

    /** The file couldn't be decoded: stamped with no reading, so it isn't tried again. */
    @Query(
        """
        UPDATE tracks
        SET tuning_cents = NULL,
            tuning_confidence = NULL,
            tuning_measured_at = :now
        WHERE id = :id
        """
    )
    suspend fun markTuningFailed(id: Long, now: Long)

    /**
     * [updateTuning], only while the track has no measurement at all: a reading taken as the song played must not
     * replace one of the whole file that landed first. The number of rows written (0 or 1).
     */
    @Query(
        """
        UPDATE tracks
        SET tuning_cents = :cents,
            tuning_confidence = :confidence,
            tuning_measured_at = :now
        WHERE id = :id AND tuning_measured_at IS NULL
        """
    )
    suspend fun updateTuningIfUnmeasured(id: Long, cents: Float, confidence: Float, now: Long): Int

    /** Forgets a track's tuning, so it is measured again ("Measure again", or a replaced file). */
    @Query(
        """
        UPDATE tracks
        SET tuning_cents = NULL,
            tuning_confidence = NULL,
            tuning_measured_at = NULL
        WHERE id = :id
        """
    )
    suspend fun clearTuning(id: Long)

    // ── Stream availability (v0.9.27) ───────────────────────────────────

    /**
     * Returns up to [limit] tracks whose stream availability has never
     * been checked AND that aren't already on disk. Drives
     * [com.stash.core.data.sync.workers.AvailabilityCheckWorker]'s batch
     * loop.
     *
     * `is_streamable_checked_at IS NULL` is the canonical "needs work"
     * sentinel (mirrors `loudness_measured_at IS NULL` from v0.9.25) —
     * the worker stamps this column after every check, success or failure,
     * so a row is only re-picked by Task 10's recheck worker after the
     * 30-day staleness window.
     *
     * `file_path IS NULL` excludes already-downloaded rows: the streaming
     * resolver isn't consulted for tracks the user has locally, and
     * polluting their `is_streamable` flag would just waste Kennyy quota.
     */
    @Query(
        """
        SELECT * FROM tracks
        WHERE is_streamable_checked_at IS NULL
          AND file_path IS NULL
        LIMIT :limit
        """
    )
    suspend fun tracksNeedingStreamableCheck(limit: Int): List<TrackEntity>

    /**
     * Count of rows still awaiting an initial streamable check. The
     * worker calls this after draining a batch to decide whether to
     * re-enqueue itself for another pass before WorkManager's 10-minute
     * per-run cap forces an exit.
     */
    @Query(
        """
        SELECT COUNT(*) FROM tracks
        WHERE is_streamable_checked_at IS NULL
          AND file_path IS NULL
        """
    )
    suspend fun tracksNeedingStreamableCheckCount(): Int

    /**
     * Writes the result of a single availability check: the boolean
     * `is_streamable` flag and the wall-clock timestamp of the attempt.
     * Always pairs both columns — even a `false` result needs the
     * timestamp set so the row doesn't get re-picked on the next worker
     * invocation.
     */
    @Query(
        """
        UPDATE tracks
        SET is_streamable = :available,
            is_streamable_checked_at = :now
        WHERE id = :id
        """
    )
    suspend fun setStreamable(id: Long, available: Boolean, now: Long)

    /**
     * Resets `is_streamable_checked_at` to NULL on every row whose stamp
     * sits before [cutoff], returning the row count touched. Drives
     * [com.stash.core.data.sync.workers.AvailabilityRecheckWorker]'s
     * weekly catalog-churn pass — the worker passes `now - 30 days` so
     * checks older than the staleness window get re-queued for the
     * one-shot [com.stash.core.data.sync.workers.AvailabilityCheckWorker]
     * to drain.
     *
     * The `IS NOT NULL` guard is paranoia against an edge case where the
     * cutoff math wraps to a positive value before any row has been
     * checked (e.g. clock skew on a fresh install) — without it, a
     * `NULL < cutoff` comparison evaluates to NULL in SQLite, so the
     * UPDATE is a no-op anyway, but explicit is faster than implicit.
     */
    @Query(
        """
        UPDATE tracks
        SET is_streamable_checked_at = NULL
        WHERE is_streamable_checked_at IS NOT NULL
          AND is_streamable_checked_at < :cutoff
        """
    )
    suspend fun invalidateOldStreamableChecks(cutoff: Long): Int

    // ── Metadata embedding backfill (v0.9.35) ───────────────────────────

    /** Every file path a library row records. */
    @Query("SELECT file_path FROM tracks WHERE file_path IS NOT NULL")
    suspend fun getAllFilePaths(): List<String>

    /** DEVICE rows whose path starts with [prefix] (substr, not LIKE: URIs are full of `%` and `_`). */
    @Query("SELECT * FROM tracks WHERE source = 'DEVICE' AND substr(file_path, 1, length(:prefix)) = :prefix")
    suspend fun getDeviceTracksUnder(prefix: String): List<TrackEntity>

    /** Scanned songs an earlier build filed as LOCAL imports. */
    @Query("UPDATE tracks SET source = 'DEVICE' WHERE source = 'LOCAL' AND file_path IN (SELECT uri FROM scanned_songs)")
    suspend fun markScannedRowsAsDevice()

    /**
     * Stamps a single row's `metadata_embedded_at` column. The
     * [MetadataBackfillWorker] passes the current wall clock on success
     * and `0L` on irrecoverable failure (file missing, ffmpeg error, SAF
     * row we can't operate on in place). Both values remove the row
     * from [getTracksNeedingEmbed]'s result set so the worker
     * terminates.
     */
    @Query("SELECT * FROM tracks WHERE file_path = :filePath LIMIT 1")
    suspend fun getByFilePath(filePath: String): TrackEntity?

    @Query("UPDATE tracks SET metadata_embedded_at = :timestamp WHERE id = :trackId")
    suspend fun setMetadataEmbeddedAt(trackId: Long, timestamp: Long)

    /**
     * Paginated scan of downloaded tracks whose on-disk file has never
     * had the v0.9.35 tag-set written. Drives the
     * [MetadataBackfillWorker]'s resumable batch loop — pass `(limit,
     * offset)` and stamp each returned row so the next call advances
     * past it. `file_path IS NOT NULL` excludes streaming-only rows
     * (nothing to tag).
     */
    @Query(
        """
        SELECT * FROM tracks
        WHERE is_downloaded = 1
          AND file_path IS NOT NULL
          AND metadata_embedded_at IS NULL
          AND source != 'DEVICE'
        ORDER BY id ASC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getTracksNeedingEmbed(limit: Int, offset: Int): List<TrackEntity>

    /**
     * Reactive count of rows still awaiting an embed pass. Subscribed
     * by the Home banner's `MetadataBackfillBannerState` so the
     * "Tagging N files…" affordance counts down as the worker drains
     * the backlog and disappears when the count hits zero.
     */
    @Query(
        """
        SELECT COUNT(*) FROM tracks
        WHERE is_downloaded = 1
          AND file_path IS NOT NULL
          AND metadata_embedded_at IS NULL
          AND source != 'DEVICE'
        """
    )
    fun observeTracksNeedingEmbedCount(): Flow<Int>

    // ── Lyrics fetch (v0.9.36) ──────────────────────────────────────────

    /**
     * Stamps a single row's `lyrics_fetched_at` column. The lyrics fetch
     * paths pass the current wall clock on success (paired with
     * [LyricsDao.upsert]) and `0L` when every source returned a definitive
     * "no lyrics" answer (the confirmed-miss sentinel). `null` clears the
     * stamp back to never-tried — the Retry path uses this so the sheet
     * visibly returns to Loading while the re-fetch runs. Mirror of
     * [setMetadataEmbeddedAt] semantics from v0.9.35.
     */
    @Query("UPDATE tracks SET lyrics_fetched_at = :ts WHERE id = :trackId")
    suspend fun setLyricsFetchedAt(trackId: Long, ts: Long?)

    /**
     * One-shot repair for miss-stamps written before v0.9.73: transient
     * failures (timeouts, 429s, DNS drops during bulk post-download bursts)
     * were conflated with genuine misses and stamped `0L` permanently —
     * on-device forensics found ~72% of stamped misses had lyrics available.
     * Resets every miss-stamp to NULL so each track re-fetches on its next
     * sheet open; genuine misses simply re-stamp `0L` then. Gated to run
     * once from [com.stash.app.StashApplication] — post-fix `0L` stamps are
     * trustworthy and must not be wiped again.
     */
    @Query("UPDATE tracks SET lyrics_fetched_at = NULL WHERE lyrics_fetched_at = 0")
    suspend fun resetMissedLyricsStamps(): Int

    /**
     * Observe a single row's `lyrics_fetched_at` stamp. The Now Playing lyrics
     * sheet pairs this with [LyricsDao.observe] so it reflects a fetch completing
     * live — null = never tried, 0L = tried+missed, non-zero = hit. Without this,
     * the sheet derives Loading/None from a stale captured value and sticks on
     * Loading until a close+reopen.
     */
    @Query("SELECT lyrics_fetched_at FROM tracks WHERE id = :trackId")
    fun observeLyricsFetchedAt(trackId: Long): kotlinx.coroutines.flow.Flow<Long?>

    // ── Release-downloads worker (Off→On "release space" path) ──────────

    /**
     * Paginated `is_downloaded = 1` scan ordered by id ASC. Drives
     * [com.stash.core.data.sync.workers.ReleaseDownloadsWorker]'s
     * resumable batch loop — the worker persists the last-processed id
     * in its own DataStore and feeds it back as [lastId] on the next
     * run, so a mid-batch cancellation picks up exactly where it left
     * off instead of re-scanning the whole library.
     *
     * Ordered ASC on the primary key for a deterministic cursor; that's
     * cheaper than any other sort and the order doesn't matter to the
     * caller (every matching row will eventually be processed).
     */
    @Query(
        """
        SELECT * FROM tracks
        WHERE is_downloaded = 1
          AND id > :lastId
        ORDER BY id ASC
        LIMIT :limit
        """
    )
    suspend fun downloadedAfter(lastId: Long, limit: Int): List<TrackEntity>

    /**
     * Single-row clear of the download bookkeeping columns. Paired with
     * a file-delete in [com.stash.core.data.sync.workers.ReleaseDownloadsWorker]:
     * the DB write runs **first** so a mid-op crash leaves an orphaned
     * file (cleaned up by the existing orphan sweeper) rather than a
     * row whose `file_path` points at a deleted file. Mirrors the column
     * set cleared by [resetForReDownload] / [bulkResetPathlessDownloads].
     */
    @Query(
        """
        UPDATE tracks
        SET is_downloaded = 0,
            file_path = NULL,
            file_size_bytes = 0
        WHERE id = :id
        """
    )
    suspend fun markAsNotDownloaded(id: Long)

    /**
     * One-shot count of `is_downloaded = 1` rows. Used by the release
     * worker to decide whether it can safely clear its resume cursor —
     * if any rows remain, the next run must keep paging instead of
     * starting over from id 0.
     *
     * Distinct from the existing [getCount] alias only by name + intent:
     * keeping a dedicated function makes the worker's call sites self-
     * documenting and decouples it from any future refactor of
     * [getCount]'s contract.
     */
    @Query("SELECT COUNT(*) FROM tracks WHERE is_downloaded = 1")
    suspend fun downloadedCount(): Int

    /**
     * One-shot snapshot of every "stream-only" row: tracks Stash has the
     * metadata for and has confirmed are streamable, but doesn't yet have
     * on disk. Drives the Online→Offline "download all streamable now"
     * branch of [com.stash.core.data.repository.MusicRepository.applyStreamingMode]
     * — when the user turns streaming off and asks Stash to grab everything
     * locally, each returned row gets a fresh [DownloadQueueEntity] and
     * the existing download worker chain takes over.
     *
     * Unordered; the bulk-download path doesn't care about sequence.
     */
    @Query("SELECT * FROM tracks WHERE is_downloaded = 0 AND is_streamable = 1")
    suspend fun streamableOnlyTracks(): List<TrackEntity>

    /**
     * The songs a mix calls the listener's own in Stream only: the downloaded ones, and the ones the Songs tab
     * lists ([IN_LIBRARY]) that can be streamed. A song a mix or Daily Discover found is not in the library until
     * the listener keeps it, so it is not one of these.
     */
    @Query(
        "SELECT t.id, t.title, t.artist, t.lastfm_user_playcount, t.lastfm_user_loved FROM tracks t " +
            "WHERE t.is_downloaded = 1 OR (t.is_streamable = 1 AND " + IN_LIBRARY + ")",
    )
    suspend fun getMixPoolStreamLibrary(): List<MixPoolTrack>

    /**
     * One-shot count of rows that are stream-only — present in the catalog
     * and confirmed streamable by [com.stash.core.data.sync.workers.AvailabilityCheckWorker]
     * but not yet downloaded. Drives the On→Off `StreamingModePrompt` dialog's
     * "download all (~N MB)" estimate so we don't pay the cost of materializing
     * the full [streamableOnlyTracks] list just to count it.
     */
    @Query("SELECT COUNT(*) FROM tracks WHERE is_downloaded = 0 AND is_streamable = 1")
    suspend fun streamableOnlyCount(): Int

    /**
     * One-shot sum of `file_size_bytes` across every downloaded row. Used by
     * the Off→On `StreamingModePrompt` to tell the user how much space they'd
     * reclaim by releasing local copies. Suspending counterpart to
     * [getTotalStorageBytes] which is reactive — the prompt only needs a single
     * read at toggle time, not a Flow.
     */
    @Query("SELECT COALESCE(SUM(file_size_bytes), 0) FROM tracks WHERE is_downloaded = 1")
    suspend fun downloadedBytesTotal(): Long

    // ── Play tracking ───────────────────────────────────────────────────

    /** Atomically increment [play_count] for the given track. */
    @Query("UPDATE tracks SET play_count = play_count + 1 WHERE id = :trackId")
    suspend fun incrementPlayCount(trackId: Long)

    /** Update the [last_played] timestamp for the given track. */
    @Query("UPDATE tracks SET last_played = :timestamp WHERE id = :trackId")
    suspend fun updateLastPlayed(trackId: Long, timestamp: Long)

    /**
     * v0.9.27: Returns the most recently played track that is actually
     * downloaded. Used by the playback service to fulfill the Android Auto
     * Media Resumption contract (onPlaybackResumption).
     */
    @Query("SELECT * FROM tracks WHERE is_downloaded = 1 AND last_played IS NOT NULL ORDER BY last_played DESC LIMIT 1")
    suspend fun getLastPlayedTrack(): TrackEntity?

    /**
     * The Community picker's recent songs (spec 2026-09-26 §3): every played row, newest first, downloaded
     * or stream-only, since it's what the person actually played. [getLastPlayedTrack] is downloaded-only.
     * Blocked songs are left out: a later listen can re-create a blocked song's row. The filter is in SQL
     * so the limit counts after it.
     */
    @Query(
        """
        SELECT t.* FROM tracks t
        LEFT JOIN track_blocklist bl
            ON bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
            OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
            OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
        WHERE t.last_played IS NOT NULL
          AND bl.canonical_key IS NULL
        ORDER BY t.last_played DESC
        LIMIT :limit
        """
    )
    suspend fun getRecentlyPlayed(limit: Int): List<TrackEntity>

    /**
     * v0.9.13: Mark a track as saved to Spotify Liked Songs.
     * Called by [LikeDestinationDispatcher] after a successful
     * `PUT /v1/me/tracks` call. Forward-only; once set, never cleared
     * by Stash (user can clear externally via Spotify Web).
     */
    @Query("UPDATE tracks SET spotify_saved_at = :ts WHERE id = :trackId")
    suspend fun markSpotifySaved(trackId: Long, ts: Long)

    /**
     * v0.9.13: Mark a track as liked on YouTube Music.
     * Called after a successful InnerTube `like/like` call.
     */
    @Query("UPDATE tracks SET ytmusic_saved_at = :ts WHERE id = :trackId")
    suspend fun markYtMusicSaved(trackId: Long, ts: Long)

    /**
     * v0.9.52 like-mirroring: clears the Spotify dedup timestamp after a
     * successful symmetric un-like (`DELETE /v1/me/tracks`), so a future
     * re-heart re-fires the external save.
     */
    @Query("UPDATE tracks SET spotify_saved_at = NULL WHERE id = :trackId")
    suspend fun clearSpotifySaved(trackId: Long)

    /**
     * v0.9.52 like-mirroring: clears the YT Music dedup timestamp after a
     * successful InnerTube `like/removelike`.
     */
    @Query("UPDATE tracks SET ytmusic_saved_at = NULL WHERE id = :trackId")
    suspend fun clearYtMusicSaved(trackId: Long)

    /**
     * Records that Stash loved this track on Last.fm, so a later un-heart knows
     * the love is ours to remove. See [com.stash.core.data.db.entity.TrackEntity.lastFmLovedAt].
     */
    @Query("UPDATE tracks SET lastfm_loved_at = :ts WHERE id = :trackId")
    suspend fun markLastFmLoved(trackId: Long, ts: Long)

    /** Clears the marker after a successful un-love so a re-heart re-fires it. */
    @Query("UPDATE tracks SET lastfm_loved_at = NULL WHERE id = :trackId")
    suspend fun clearLastFmLoved(trackId: Long)

    /**
     * v0.9.13: Mark a track as added to the local Stash "Liked Songs"
     * playlist. Called by [StashLikedPlaylistRepository.add] after the
     * cross-ref is in place.
     */
    /**
     * Sets the like only on a row that has none — used when merging a backup,
     * where a like is additive: it may arrive from the archive, but an import
     * must never quietly un-like something the live library already has.
     */
    @Query("UPDATE tracks SET stash_liked_at = :ts WHERE id = :trackId AND stash_liked_at IS NULL")
    suspend fun likeIfNotAlreadyLiked(trackId: Long, ts: Long): Int

    @Query("UPDATE tracks SET stash_liked_at = :ts WHERE id = :trackId")
    suspend fun markStashLiked(trackId: Long, ts: Long)

    /**
     * v0.9.13: Clear the Stash-liked timestamp. Paired with
     * [StashLikedPlaylistRepository.remove] when the user un-likes a
     * track via the heart toggle. Spotify/YT timestamps are NOT
     * cleared by Stash unlike — those remain forward-only by design
     * (see auto-save scrobbler one-way contract).
     */
    @Query("UPDATE tracks SET stash_liked_at = NULL WHERE id = :trackId")
    suspend fun clearStashLiked(trackId: Long)

    /**
     * v0.9.13: One-shot startup backfill. Returns id + filePath for
     * every downloaded track stuck at the legacy `file_format = 'opus'`
     * default. The caller derives the real codec from the path
     * extension and writes it back via [updateFileFormat].
     */
    @Query(
        """
        SELECT id, file_path FROM tracks
        WHERE is_downloaded = 1
          AND LOWER(file_format) = 'opus'
          AND file_path IS NOT NULL
          AND file_path != ''
        """
    )
    suspend fun getOpusDefaultedTracks(): List<TrackPathRow>

    /** v0.9.13: Pair with [getOpusDefaultedTracks] to write the corrected codec. */
    @Query("UPDATE tracks SET file_format = :format WHERE id = :id")
    suspend fun updateFileFormat(id: Long, format: String)

    /**
     * v0.9.13: Live-observe a track's three Like-state timestamps.
     * Now Playing subscribes to this so the heart icon reflects the
     * persisted state on every screen open, not the stale snapshot
     * cached in the player's in-memory Track.
     */
    @Query("SELECT id, stash_liked_at, spotify_saved_at, ytmusic_saved_at FROM tracks WHERE id = :trackId")
    fun observeLikeState(trackId: Long): Flow<TrackLikeState?>

    /**
     * v0.9.37: youtube_id-keyed equivalent of [observeLikeState]. The
     * notification mini-player and Now Playing both fall back to this
     * when the active MediaItem's mediaId is a streaming-engine
     * synthetic `videoId.hashCode().toLong()` that doesn't match any
     * `tracks.id` (issue #105 follow-up).
     */
    @Query("SELECT id, stash_liked_at, spotify_saved_at, ytmusic_saved_at FROM tracks WHERE youtube_id = :youtubeId LIMIT 1")
    fun observeLikeStateByYoutubeId(youtubeId: String): Flow<TrackLikeState?>

    /**
     * v0.9.13: Live-observe a full track row by id. Now Playing uses
     * this as the canonical source for currentTrack — the Player only
     * provides id+title+artist+album+art via MediaItem extras, but
     * every other field (filePath, fileFormat, like timestamps,
     * bit-depth, sample rate, quality, youtubeId, spotifyUri, etc.)
     * has to come from the database. Without this, the codec badge
     * shows "OPUS" for every track and the heart icon fails to
     * persist across screen open/close.
     */
    @Query("SELECT * FROM tracks WHERE id = :trackId")
    fun observeById(trackId: Long): Flow<TrackEntity?>

    /**
     * Live-observe a track by its `youtube_id`. Needed by Now Playing so
     * streaming-engine tracks (whose `currentTrack.id` is a synthetic
     * `videoId.hashCode().toLong()`) can find the real Room row that
     * `MusicRepository.ensureTrackPersisted` writes under a fresh autogen
     * PK. Without this fallback the heart icon never reflects the post-
     * persist `stashLikedAt` because `observeById(syntheticId)` returns
     * null forever (issue #105 follow-up).
     */
    @Query("SELECT * FROM tracks WHERE youtube_id = :youtubeId LIMIT 1")
    fun observeByYoutubeId(youtubeId: String): Flow<TrackEntity?>

    /**
     * Backfill: set date_added to now for all downloaded Spotify tracks.
     * These tracks had date_added set at sync time (when discovered), not
     * download time. This one-time fix makes them appear in Recently Added.
     */
    @Query("UPDATE tracks SET date_added = :now WHERE is_downloaded = 1 AND source = 'SPOTIFY'")
    suspend fun backfillSpotifyDateAdded(now: Long = System.currentTimeMillis())

    /**
     * One-time cleanup: removes all seeder-inserted "filler" tracks.
     *
     * The original DatabaseSeeder populated the library with 25 fake tracks
     * (Blinding Lights, Levitating, Peaches, etc.) marked as downloaded with
     * fake file paths under `/storage/emulated/0/Stash/`. Real downloads are
     * always stored under the app's internal files directory, so this LIKE
     * clause uniquely identifies seeder rows without touching user data.
     *
     * @return The number of rows deleted.
     */
    @Query("DELETE FROM tracks WHERE file_path LIKE '/storage/emulated/0/Stash/%'")
    suspend fun deleteSeederTracks(): Int

    // ── Orphan detection ───────────────────────────────────────────────

    /**
     * Downloaded tracks safe to auto-delete: no active playlist membership AND
     * not owned by an in-flight/just-completed discovery row.
     *
     * A track is "orphaned" when it was part of a daily mix that refreshed
     * (its playlist_tracks rows were cleared) and it does not belong to any
     * other playlist (liked songs, custom, or another mix). Tracks with
     * source = 'BOTH' (custom / shared / web-library adds) or 'LOCAL'
     * ("Import from device" — LocalImportCoordinator writes LOCAL, with no
     * playlist membership at all) are never swept: they were never a sync's
     * to take back, and an imported file may exist nowhere else.
     *
     * The discovery-queue exclusion mirrors [com.stash.core.data.db.dao.DiscoveryQueueDao.getActiveTrackIds]
     * (status PENDING/DONE): a discovery download completes, then the weekly
     * mix refresh clears the playlist_tracks row before re-linking, and in
     * that gap the track looks orphaned. Folding it into this query keeps the
     * whole orphan check + delete atomic (see [deleteOrphanedDownloadedTracks]).
     *
     * A song the user asked to download (a download_queue row with user_requested: Now
     * Playing, library, album, artist, multi-select and radio downloads, Library & Storage's
     * Re-download) is never swept either. Erring on the kept side: a Re-download or a Retry of
     * a mix song that later rotates out is kept too. That mark goes with Downloads › "Clear
     * history", so it is the second guard: the durable one is Your Downloads, which every
     * download the user chooses joins (#761: a tap, a Search download, Re-download's songs no
     * playlist holds, and once [ownDownloadsOutsideYourDownloads]'s hand downloads from before).
     *
     * Not public API on its own — call [deleteOrphanedDownloadedTracks], which
     * evaluates this predicate and deletes inside one transaction so a
     * concurrent re-link can't be raced.
     */
    @Query(
        """
        SELECT t.* FROM tracks t
        WHERE t.is_downloaded = 1
          AND t.source NOT IN ('BOTH', 'LOCAL', 'CLOUD', 'SOUNDCLOUD', 'DEVICE')
          AND t.soundcloud_id IS NULL
          AND t.id NOT IN (
              SELECT pt.track_id FROM playlist_tracks pt
              WHERE pt.removed_at IS NULL
          )
          AND t.id NOT IN (
              SELECT dq.track_id FROM discovery_queue dq
              WHERE dq.track_id IS NOT NULL AND dq.status IN ('PENDING', 'DONE')
          )
          AND t.id NOT IN (
              SELECT q.track_id FROM download_queue q
              WHERE q.track_id IS NOT NULL AND q.user_requested = 1
          )
        """
    )
    suspend fun selectDeletableOrphans(): List<TrackEntity>

    /**
     * The downloaded songs [playlistId] is the last active playlist for, among those the
     * orphan sweep could take ([selectDeletableOrphans]'s sources). Removing the playlist
     * would leave them in none, and the sweep would delete them; see
     * [com.stash.core.data.repository.MusicRepositoryImpl.removePlaylist].
     */
    @Query(
        """
        SELECT t.id FROM tracks t
        JOIN playlist_tracks pt ON pt.track_id = t.id
        WHERE pt.playlist_id = :playlistId AND pt.removed_at IS NULL
          AND t.is_downloaded = 1
          AND t.source NOT IN ('BOTH', 'LOCAL', 'CLOUD', 'SOUNDCLOUD', 'DEVICE')
          AND t.soundcloud_id IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM playlist_tracks o
              WHERE o.track_id = t.id AND o.playlist_id != :playlistId AND o.removed_at IS NULL
          )
        """
    )
    suspend fun downloadedSongsOnlyIn(playlistId: Long): List<Long>

    /**
     * The ids among [ids] that no playlist holds (no live membership anywhere): what
     * [com.stash.core.data.repository.MusicRepository.keepUnlistedInYourDownloads] links.
     * Route through [chunkedForBind]: Library & Storage's "Download N again" can pass a library.
     */
    @Query(
        """
        SELECT t.id FROM tracks t
        WHERE t.id IN (:ids)
          AND t.id NOT IN (SELECT pt.track_id FROM playlist_tracks pt WHERE pt.removed_at IS NULL)
        """
    )
    suspend fun idsInNoPlaylistRaw(ids: List<Long>): List<Long>

    /**
     * The songs [com.stash.core.data.db.OwnDownloadsBackfill] puts in Your Downloads, once
     * (#761): hand downloads from before every download the user chose joined it. Leaves out a
     * song with any link to [yourDownloadsId], so it is idempotent and never brings back one the
     * user took out (-1 when there is no Your Downloads yet). Two kinds:
     *
     * - A download the user asked for: a queue row with `user_requested`, which every tap has
     *   written since v0.9.110 and a Search download that waited for lossless writes, never a
     *   sync. On the phone, or still to land (waiting, running, failed: retries take it); a
     *   cancel (SKIPPED) of a song not on the phone has nothing to keep. A Retry and Library &
     *   Storage's Re-download mark a sync's rows the same way, and nothing tells those apart:
     *   they are kept too, as the sweep already keeps them ([selectDeletableOrphans]).
     * - Unclear, kept: a downloaded song the sweep could take (sweepable source, no live
     *   membership, not a Stash Mix discovery) whose queue row no sync filed (`sync_id` NULL)
     *   and is unmarked, from before [unmarkedBefore] (v0.9.110): a tap from before taps were
     *   marked, or a "download this playlist" whose playlist is gone. After it, an unmarked
     *   such row is a playlist's or a followed mix's own download, theirs to drop.
     *
     * A downloaded song in no playlist with no queue row left (Downloads › Clear history), or
     * only a sync's, can't be told from a song a mix rotated out, which is what Refresh removes
     * (#273): left as it is.
     *
     * One pass over tracks with indexed lookups ([DownloadQueueEntity] is indexed on track_id;
     * the NOT IN subqueries run once).
     */
    @Query(
        """
        SELECT t.id FROM tracks t
        WHERE t.id NOT IN (
                SELECT yd.track_id FROM playlist_tracks yd WHERE yd.playlist_id = :yourDownloadsId
              )
          AND (
              EXISTS (
                  SELECT 1 FROM download_queue q
                  WHERE q.track_id = t.id
                    AND q.user_requested = 1
                    AND (t.is_downloaded = 1 OR q.status != 'SKIPPED')
              )
              OR (
                  t.is_downloaded = 1
                  AND t.source NOT IN ('BOTH', 'LOCAL', 'CLOUD', 'SOUNDCLOUD', 'DEVICE')
                  AND t.soundcloud_id IS NULL
                  AND t.id NOT IN (SELECT pt.track_id FROM playlist_tracks pt WHERE pt.removed_at IS NULL)
                  AND t.id NOT IN (SELECT dq.track_id FROM discovery_queue dq WHERE dq.track_id IS NOT NULL)
                  AND EXISTS (
                      SELECT 1 FROM download_queue q
                      WHERE q.track_id = t.id
                        AND q.sync_id IS NULL
                        AND q.user_requested = 0
                        AND q.created_at < :unmarkedBefore
                  )
              )
          )
        ORDER BY t.id
        """
    )
    suspend fun ownDownloadsOutsideYourDownloads(yourDownloadsId: Long, unmarkedBefore: Long): List<Long>

    /**
     * Atomically re-evaluates the orphan predicate and deletes the matching
     * rows in ONE transaction, returning the deleted entities so the caller can
     * remove their files afterward.
     *
     * Fixes the data-loss race the old read-then-delete had: it read an orphan
     * snapshot, then (after file I/O) deleted from it — so a track re-linked by
     * DiffWorker / the mix materializer in that gap was still deleted, taking
     * its fresh cross-ref (CASCADE) and its irrecoverable FLAC with it
     * (2026-04-21 audit: 9/10 DONE discovery rows lost this way). Selecting and
     * deleting in one transaction closes the window.
     *
     * An orphan with listening history (a play or a skip) keeps its row and
     * only loses its download ([clearDownloadState]): every FK to tracks is
     * CASCADE, so deleting a played REFRESH-mode mix track used to delete its
     * plays from History, the unsent Last.fm / ListenBrainz scrobbles queued
     * under them (listen_submissions), and the mix-affinity skip signal. The
     * file is still freed, which is what the sweep is for.
     */
    @Transaction
    suspend fun deleteOrphanedDownloadedTracks(): OrphanSweep {
        val orphans = selectDeletableOrphans()
        if (orphans.isEmpty()) return OrphanSweep(emptyList(), emptyList())
        val withHistory = orphans.map { it.id }.chunkedForBind { idsWithListeningHistory(it) }.toSet()
        val (keep, drop) = orphans.partition { it.id in withHistory }
        drop.forEach { delete(it) }
        keep.forEach { clearDownloadState(it.id) }
        return OrphanSweep(deleted = drop, undownloaded = keep)
    }

    /**
     * The ids among [ids] that have listening history — a listening_events
     * row (which listen_submissions hangs off) or a track_skip_events row —
     * i.e. the tracks whose row a delete would take that history with.
     * Route through [chunkedForBind]: the orphan set can be library-sized.
     */
    @Query(
        """
        SELECT t.id FROM tracks t
        WHERE t.id IN (:ids)
          AND (EXISTS (SELECT 1 FROM listening_events le WHERE le.track_id = t.id)
               OR EXISTS (SELECT 1 FROM track_skip_events se WHERE se.track_id = t.id))
        """
    )
    suspend fun idsWithListeningHistory(ids: List<Long>): List<Long>

    /**
     * Shared mixes: after an unfollow, delete the tracks among [ids] that nothing else claims.
     * Kept: downloaded, liked (Stash/Spotify/YouTube), in any other active playlist, or referenced
     * by history or pending work. Every FK to tracks is CASCADE, so each table whose rows matter is
     * excluded here: listening_events (and listen_submissions under it), track_skip_events,
     * in-flight download_queue / flac_upgrade_queue rows, plus the FK-less discovery_queue.
     * sync_undo_memberships is deliberately NOT a claim: every sync snapshots every membership, so it
     * would keep every song forever, and SyncUndoDao.restoreMemberships already skips deleted tracks.
     * lyrics and track_tags are re-fetchable caches and cascade with the track.
     */
    @Query(
        """
        DELETE FROM tracks
        WHERE id IN (:ids)
          AND is_downloaded = 0
          AND stash_liked_at IS NULL AND spotify_saved_at IS NULL AND ytmusic_saved_at IS NULL
          AND id NOT IN (SELECT track_id FROM playlist_tracks WHERE removed_at IS NULL)
          AND id NOT IN (SELECT track_id FROM listening_events)
          AND id NOT IN (SELECT track_id FROM track_skip_events)
          AND id NOT IN (SELECT track_id FROM download_queue WHERE status IN ('PENDING', 'IN_PROGRESS', 'WAITING_FOR_LOSSLESS'))
          AND id NOT IN (SELECT track_id FROM flac_upgrade_queue)
          AND id NOT IN (SELECT track_id FROM discovery_queue WHERE track_id IS NOT NULL)
        """
    )
    suspend fun deleteUnclaimedAmong(ids: List<Long>): Int

    /** [deleteUnclaimedAmong] in bind-limit-safe chunks, in one transaction. */
    @Transaction
    suspend fun deleteUnclaimedTracks(ids: List<Long>): Int =
        ids.chunked(500).sumOf { deleteUnclaimedAmong(it) }

    // ── Full-text search ────────────────────────────────────────────────

    /**
     * Search tracks by title, artist, or album using FTS4.
     *
     * The query string supports SQLite FTS match syntax (e.g. prefix
     * searches with `*`).
     *
     * v0.9.27 — `includeStreamable` widens the predicate so Online
     * streaming mode finds stream-only library rows too. The filter
     * is applied to the `tracks` JOIN side; `tracks_fts` itself doesn't
     * carry the columns.
     */
    @Query(
        """
        SELECT tracks.* FROM tracks
        JOIN tracks_fts ON tracks.rowid = tracks_fts.rowid
        LEFT JOIN track_blocklist bl
            ON bl.canonical_key = (tracks.canonical_artist || '|' || tracks.canonical_title)
            OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = tracks.spotify_uri)
            OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = tracks.youtube_id)
        WHERE tracks_fts MATCH :query
          AND bl.canonical_key IS NULL
          AND (tracks.is_downloaded = 1 OR (:includeStreamable AND tracks.is_streamable = 1))
        """
    )
    fun search(query: String, includeStreamable: Boolean): Flow<List<TrackEntity>>

    /**
     * Search only downloaded tracks by title, artist, or album using FTS4.
     */
    @Query(
        """
        SELECT tracks.* FROM tracks
        JOIN tracks_fts ON tracks.rowid = tracks_fts.rowid
        LEFT JOIN track_blocklist bl
            ON bl.canonical_key = (tracks.canonical_artist || '|' || tracks.canonical_title)
            OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = tracks.spotify_uri)
            OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = tracks.youtube_id)
        WHERE tracks_fts MATCH :query
          AND bl.canonical_key IS NULL
          AND tracks.is_downloaded = 1
        """
    )
    fun searchDownloaded(query: String): Flow<List<TrackEntity>>

    /**
     * Songs for a picker that searches while the listener types: the same songs [search] finds for [query] (the
     * blocklist and the Download switch's rule, via [includeStreamable], are the same), without the rows whose
     * artist or title is blank, most played first, at most [limit] of them, and only the columns a card shows.
     * Bounded in the query itself, so a common word in a library of tens of thousands of songs still reads
     * [limit] short rows. [query] must be a safe MATCH ([com.stash.core.data.db.ftsPrefixMatch]).
     */
    @Query(
        """
        SELECT tracks.artist AS artist, tracks.title AS title,
               tracks.album_art_path AS album_art_path, tracks.album_art_url AS album_art_url
        FROM tracks
        JOIN tracks_fts ON tracks.rowid = tracks_fts.rowid
        LEFT JOIN track_blocklist bl
            ON bl.canonical_key = (tracks.canonical_artist || '|' || tracks.canonical_title)
            OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = tracks.spotify_uri)
            OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = tracks.youtube_id)
        WHERE tracks_fts MATCH :query
          AND bl.canonical_key IS NULL
          AND (tracks.is_downloaded = 1 OR (:includeStreamable AND tracks.is_streamable = 1))
          AND TRIM(tracks.artist) != '' AND TRIM(tracks.title) != ''
        ORDER BY tracks.play_count DESC, tracks.title COLLATE NOCASE, tracks.id
        LIMIT :limit
        """
    )
    fun searchSongCards(query: String, includeStreamable: Boolean, limit: Int): Flow<List<SongCardRow>>

    // ── Count / storage queries ─────────────────────────────────────────

    /**
     * Total number of library tracks (reactive).
     *
     * v0.9.27 — `includeStreamable = false` mirrors the legacy
     * "downloaded only" count; `true` adds stream-only library rows
     * so the Home/Library "X tracks" line agrees with the visible row
     * count when Online streaming mode is on. Callers MUST pass the
     * flag explicitly — see [getByPlaylist] for rationale.
     */
    @Query(
        """
        SELECT COUNT(*) FROM tracks
        WHERE is_downloaded = 1 OR (:includeStreamable AND is_streamable = 1)
        """
    )
    fun getTotalCount(includeStreamable: Boolean): Flow<Int>

    /** Total number of downloaded tracks (one-shot). */
    @Query("SELECT COUNT(*) FROM tracks WHERE is_downloaded = 1")
    suspend fun getCount(): Int

    /**
     * The downloaded songs whose file is in neither of the two places that are measured on the phone itself: Stash's own music
     * folder, and the picked folder ([treeDocuments] and [folderDocuments] start and hold its files' addresses). Another folder
     * picked before, or a song imported from where it was. Sizes as the rows have them.
     */
    @Query(
        """
        SELECT COALESCE(SUM(file_size_bytes), 0) AS totalBytes,
               COALESCE(SUM(CASE WHEN LOWER(file_format) IN ('flac', 'alac', 'wav', 'ape', 'tta', 'wv', 'aiff') THEN file_size_bytes ELSE 0 END), 0) AS losslessBytes,
               COALESCE(SUM(CASE WHEN LOWER(file_format) IN ('flac', 'alac', 'wav', 'ape', 'tta', 'wv', 'aiff') THEN 1 ELSE 0 END), 0) AS losslessCount
        FROM tracks
        WHERE is_downloaded = 1 AND file_path IS NOT NULL AND file_path != ''
          AND INSTR(file_path, '/files/music/') = 0
          AND (:treeDocuments IS NULL OR INSTR(file_path, :treeDocuments) != 1)
          AND (:folderDocuments IS NULL OR INSTR(file_path, :folderDocuments) = 0)
        """
    )
    suspend fun getSizeOutside(treeDocuments: String?, folderDocuments: String?): DownloadsSize

    /** The songs [getSizeOutside] counts whose size was never saved: they add nothing to it until it is ([setFileSizes]). */
    @Query(
        """
        SELECT id, file_path AS filePath FROM tracks
        WHERE is_downloaded = 1 AND file_path IS NOT NULL AND file_path != '' AND file_size_bytes <= 0
          AND INSTR(file_path, '/files/music/') = 0
          AND (:treeDocuments IS NULL OR INSTR(file_path, :treeDocuments) != 1)
          AND (:folderDocuments IS NULL OR INSTR(file_path, :folderDocuments) = 0)
        """
    )
    suspend fun getUnsizedOutside(treeDocuments: String?, folderDocuments: String?): List<TrackBackfillRow>

    /** Sum of all downloaded track file sizes in bytes (reactive). */
    @Query("SELECT COALESCE(SUM(file_size_bytes), 0) FROM tracks WHERE is_downloaded = 1")
    fun getTotalStorageBytes(): Flow<Long>

    /**
     * Count of downloaded lossless tracks (reactive). Mirrors the codec
     * set used by the Library screen's "FLAC" filter (see
     * `LibraryViewModel.LOSSLESS_CODECS` and `core/ui/.../FlacBadge.kt`)
     * so Home and Library agree on what counts as lossless. Case-
     * insensitive because some writers (e.g. `LocalImportCoordinator`
     * which writes the raw file extension) can produce uppercase or
     * mixed-case format strings — this query catches them all.
     */
    @Query(
        """
        SELECT COUNT(*)
        FROM tracks
        WHERE is_downloaded = 1
          AND LOWER(file_format) IN ('flac', 'alac', 'wav', 'ape', 'tta', 'wv', 'aiff')
        """
    )
    fun getFlacCount(): Flow<Int>

    /**
     * Sum of file sizes (bytes) for downloaded lossless tracks (reactive).
     * Codec set + case-insensitivity mirror [getFlacCount] — see KDoc there.
     */
    @Query(
        """
        SELECT COALESCE(SUM(file_size_bytes), 0)
        FROM tracks
        WHERE is_downloaded = 1
          AND LOWER(file_format) IN ('flac', 'alac', 'wav', 'ape', 'tta', 'wv', 'aiff')
        """
    )
    fun getFlacStorageBytes(): Flow<Long>

    /**
     * The Sync tab's song count, one row per source (2026-11-04). [inLibrary] true counts the songs
     * Library's Songs tab lists in Online ([IN_LIBRARY]: downloaded or not); false counts downloaded
     * songs only, the old card's number, which Offline plays. Sources with no songs have no row.
     *
     * Before this, the card and the Online hero read downloaded-only counts in both modes, so
     * someone who streams saw "0 songs" (and 0 per account) with a full library.
     */
    @Query(
        """
        SELECT t.source AS source, COUNT(*) AS songs
        FROM tracks t
        WHERE (:inLibrary = 0 AND t.is_downloaded = 1)
           OR (:inLibrary = 1 AND (""" + IN_LIBRARY + """))
        GROUP BY t.source
        """,
    )
    fun observeSongCountsBySource(inLibrary: Boolean): Flow<List<TrackSourceCount>>

    // ── Aggregate queries ───────────────────────────────────────────────

    /**
     * Every distinct (artist, album artist) credit pair with its track count, downloaded count,
     * total duration and art. Ordered by track count, then artist.
     *
     * The Library builds the Artists tab from this (`buildArtistCards` in :feature:library): a
     * card's count must equal what its artist page lists, and that page takes every row
     * crediting the artist in `artist` OR `album_artist` ([getByArtist]), so the pair is the
     * grain the card needs. [ArtistSummary.downloadedCount] is what the card's "Delete All by
     * Artist" can remove.
     *
     * [includeNotDownloaded] is the Download switch's Library rule: false (Download) counts
     * downloaded rows only, true (Stream only) counts every row. It replaced
     * `includeStreamable`, whose `is_streamable = 1` arm admitted nothing: no code path sets
     * `is_streamable`. Callers MUST pass it explicitly — see [getByPlaylist] for rationale.
     * [libraryOnly] narrows the rows to Stream only's "In your library" ([IN_LIBRARY]), the same
     * rows [getByArtist] keeps under it.
     *
     * `@Transaction`: thousands of artist groups span CursorWindows; one
     * snapshot per emission so a mass delete can't race the refills (#380 —
     * the device repro's fatal collector was actually [getAllAlbums], the
     * same class of unbounded reactive read as this one).
     *
     * `MAX(album_art_url)`, as [getAllAlbums] does: a bare column beside an
     * aggregate takes whichever row SQLite visits last, so the artist card's
     * art changed as songs were added and went blank whenever that row had
     * none. MAX skips NULLs and is stable.
     *
     * The Artists tab's sorts read the newest song, the plays and the latest play from the same
     * pass (Recently added, Most played, Recently played). The plays change on every listen; the
     * Library skips such an emission unless its Artists sort reads them.
     */
    @Transaction
    @Query(
        """
        SELECT artist,
               album_artist AS albumArtist,
               COUNT(*) AS trackCount,
               SUM(is_downloaded) AS downloadedCount,
               SUM(duration_ms) AS totalDurationMs,
               MAX(album_art_url) AS artUrl,
               MAX(date_added) AS latestDateAdded,
               SUM(play_count) AS totalPlays,
               MAX(last_played) AS lastPlayed
        FROM tracks t
        WHERE (is_downloaded = 1 OR source = 'CLOUD' OR :includeNotDownloaded)
          AND (:libraryOnly = 0 OR (""" + IN_LIBRARY + """))
        GROUP BY artist, album_artist
        ORDER BY COUNT(*) DESC, artist ASC, album_artist ASC
        """
    )
    fun getAllArtists(includeNotDownloaded: Boolean, libraryOnly: Boolean): Flow<List<ArtistSummary>>

    /**
     * All distinct albums with their primary artist, track count, and
     * local art path. Ordered by track count then album name.
     *
     * v0.9.26 — grouped by album only (not `album, artist`). Multi-artist
     * albums like Drake & 21 Savage's "Her Loss" or Drake & PartyNextDoor's
     * "Some Sexy Songs 4 U" have per-track artist credits that vary
     * ("Drake", "Drake, 21 Savage", "21 Savage", "Drake, PARTYNEXTDOOR",
     * etc.), which under the old GROUP BY produced one fragment per
     * artist-string permutation. The display artist is picked as the
     * most-frequent artist value within the album — for SSS4U that's
     * "Drake, PARTYNEXTDOOR" since both feature on most tracks.
     * MAX(art) is a deterministic tie-break; album art is consistent
     * across an album's tracks in practice.
     *
     * `@Transaction`: this was the query that actually took the process down
     * in the #380 device repro (`Couldn't read row 2430 from CursorWindow`
     * while a 8 000-track playlist delete ran) — thousands of album groups
     * span windows and each refill re-executed the statement against a
     * table mid-delete. One snapshot per emission closes it.
     *
     * [includeNotDownloaded] follows [getAllArtists]: false (Download) counts downloaded rows
     * only, true (Stream only) every row. The display-artist subquery reads the same rows, so
     * an album with no album-artist tag is named after the act most of its COUNTED songs credit
     * (the album page lists that act's songs; picking from rows the card doesn't count could
     * open an empty page). [libraryOnly] narrows both to "In your library" ([IN_LIBRARY]), as
     * [getByAlbum] does.
     */
    @Transaction
    @Query(
        """
        SELECT t.album AS album,
               COALESCE(
                   CASE
                       WHEN t.album_artist != '' THEN t.album_artist
                       ELSE (
                           SELECT artist FROM tracks
                           WHERE album = t.album AND artist != ''
                             AND COALESCE(album_artist, '') = COALESCE(t.album_artist, '')
                             AND (is_downloaded = 1 OR source = 'CLOUD' OR :includeNotDownloaded)
                             AND (:libraryOnly = 0 OR id IN (""" + IN_LIBRARY_IDS + """))
                           GROUP BY artist
                           ORDER BY COUNT(*) DESC
                           LIMIT 1
                       )
                   END,
                   'Unknown Artist'
               ) AS artist,
               COUNT(*) AS trackCount,
               MAX(t.album_art_path) AS artPath,
               MAX(t.album_art_url) AS artUrl
        FROM tracks t
        WHERE t.album != ''
          AND (t.is_downloaded = 1 OR t.source = 'CLOUD' OR :includeNotDownloaded)
          AND (:libraryOnly = 0 OR (""" + IN_LIBRARY + """))
        GROUP BY t.album, t.album_artist
        ORDER BY COUNT(*) DESC, t.album ASC
        """
    )
    fun getAllAlbums(includeNotDownloaded: Boolean, libraryOnly: Boolean): Flow<List<AlbumSummary>>

    // ── Match dismissal & reconciliation ────────────────────────────────

    /** Mark a track as permanently dismissed from matching. */
    @Query("UPDATE tracks SET match_dismissed = 1 WHERE id = :trackId")
    suspend fun dismissMatch(trackId: Long)

    /** Set the YouTube video ID for a track so future syncs don't re-queue it. */
    /**
     * youtube_id backfill that silently no-ops when ANOTHER track already
     * owns the id (tracks.youtube_id is UNIQUE — an unguarded UPDATE throws
     * SQLiteConstraintException and, in DiffWorker, failed the whole sync
     * diff). Returns 1 when the backfill applied, 0 when skipped.
     */
    @Query(
        """
        UPDATE tracks SET youtube_id = :youtubeId
        WHERE id = :trackId
          AND NOT EXISTS (
              SELECT 1 FROM tracks WHERE youtube_id = :youtubeId AND id != :trackId
          )
        """
    )
    suspend fun updateYoutubeIdIfUnclaimed(trackId: Long, youtubeId: String): Int

    /**
     * How many OTHER tracks record [filePath] as their file. Two recordings of
     * one song can share a file (Single-folder and Per-playlist layouts name
     * files `<artist>-<title>`, and same or blank albums collide under
     * Artist/Album), and a swap must never write over or delete a file another
     * track still plays from (#531).
     */
    @Query("SELECT COUNT(*) FROM tracks WHERE file_path = :filePath AND id != :trackId")
    suspend fun countOtherTracksWithFilePath(filePath: String, trackId: Long): Int

    /**
     * How many OTHER tracks record [path] as their cover file. The songs of one album share one
     * cover file (cloud songs' and downloaded songs' covers are named by their content), so a
     * song's cover is deleted only with the last song that shows it (#928).
     */
    @Query("SELECT COUNT(*) FROM tracks WHERE album_art_path = :path AND id != :trackId")
    suspend fun countOtherTracksWithArtPath(path: String, trackId: Long): Int

    /**
     * Downloaded songs after [afterId] (by id, at most [limit]) with their covers, for
     * the pass that keeps a copy of each one's cover on the phone (#928). [everyRow] false reads only
     * the songs with no cover file recorded; true reads every downloaded song, to find covers
     * that have gone missing or live where Android may delete them.
     */
    @Query(
        """
        SELECT id, file_path, album_art_url, album_art_path FROM tracks
        WHERE id > :afterId
          AND is_downloaded = 1
          AND file_path IS NOT NULL
          AND file_path != ''
          AND (:everyRow OR album_art_path IS NULL OR album_art_path = '')
        ORDER BY id
        LIMIT :limit
        """
    )
    suspend fun downloadedArtAfter(afterId: Long, limit: Int, everyRow: Boolean): List<DownloadedArtRow>

    /**
     * Downloaded songs after [afterId] (by id, at most [limit]) that keep a cover in a folder named
     * [dirName] and whose cover address is not a YouTube video's thumbnail: the songs whose kept
     * cover may still be the video's frame though the row has an album cover since (a lossless match,
     * a sync). The cover pass checks each kept picture's shape and keeps the album cover instead.
     */
    @Query(
        """
        SELECT id, file_path, album_art_url, album_art_path FROM tracks
        WHERE id > :afterId
          AND is_downloaded = 1
          AND file_path IS NOT NULL
          AND file_path != ''
          AND album_art_path LIKE '%/' || :dirName || '/%'
          AND album_art_url IS NOT NULL
          AND album_art_url != ''
          AND album_art_url NOT LIKE '%i.ytimg.com%'
        ORDER BY id
        LIMIT :limit
        """
    )
    suspend fun downloadedArtToRepairAfter(afterId: Long, limit: Int, dirName: String): List<DownloadedArtRow>

    /**
     * How many downloaded songs record no cover file. It changes when a download of any kind
     * lands, so the cover pass watches it to run after each one (#928).
     */
    @Query(
        """
        SELECT COUNT(*) FROM tracks
        WHERE is_downloaded = 1
          AND file_path IS NOT NULL
          AND file_path != ''
          AND (album_art_path IS NULL OR album_art_path = '')
        """
    )
    fun observeDownloadedWithoutArtCount(): Flow<Int>

    /**
     * Records [path] (null: none) as [trackId]'s cover file, but only while the row still
     * records [checkedPath], the cover the pass looked at: anything else that wrote it meanwhile
     * wins. Returns the rows written, 0 or 1.
     */
    @Query("UPDATE tracks SET album_art_path = :path WHERE id = :trackId AND album_art_path IS :checkedPath")
    suspend fun setAlbumArtPathIf(trackId: Long, checkedPath: String?, path: String?): Int

    /**
     * [setAlbumArtPathIf] for each change, in one transaction: the library's lists read the
     * table again once, not once per song. Returns the rows written.
     */
    @Transaction
    suspend fun setAlbumArtPaths(changes: List<AlbumArtPathChange>): Int {
        var written = 0
        for (c in changes) written += setAlbumArtPathIf(c.trackId, c.checkedPath, c.path)
        return written
    }

    /**
     * Every cover file in a folder named [dirName] that a song or a playlist records, for the
     * sweep that deletes the kept covers nothing records any more (#928): a song deleted by a
     * sweep that doesn't look at covers leaves its cover behind.
     */
    @Query(
        """
        SELECT album_art_path FROM tracks WHERE album_art_path LIKE '%/' || :dirName || '/%'
        UNION
        SELECT art_url FROM playlists WHERE art_url LIKE '%/' || :dirName || '/%'
        """
    )
    suspend fun artPathsIn(dirName: String): List<String>

    /**
     * The cover files in a folder named [dirName] that downloaded songs record, each once: the cover
     * pass's start checks they are all still there before it decides to read every song (#928).
     */
    @Query(
        """
        SELECT DISTINCT album_art_path FROM tracks
        WHERE is_downloaded = 1
          AND file_path IS NOT NULL
          AND file_path != ''
          AND album_art_path LIKE '%/' || :dirName || '/%'
        """
    )
    suspend fun downloadedArtPathsIn(dirName: String): List<String>

    /**
     * How many downloaded songs record a cover file outside a folder named [dirName] (an older
     * import's in `cacheDir`, a cloud song's): the songs only a pass that reads every song looks at (#928).
     */
    @Query(
        """
        SELECT COUNT(*) FROM tracks
        WHERE is_downloaded = 1
          AND file_path IS NOT NULL
          AND file_path != ''
          AND album_art_path LIKE '/%'
          AND album_art_path NOT LIKE '%/' || :dirName || '/%'
        """
    )
    suspend fun countDownloadedArtOutside(dirName: String): Int

    /**
     * Records [path] as [trackId]'s cover file: the cover its download just embedded, kept on the
     * phone with the file (DownloadedArtRecorder). It replaces whatever was recorded: the kept copy
     * is the cover of the file now on the phone. Returns the rows written, 0 or 1.
     */
    @Query("UPDATE tracks SET album_art_path = :path WHERE id = :trackId")
    suspend fun setAlbumArtPath(trackId: Long, path: String): Int

    /**
     * The words and the cover the listener gave a song, or its first ones put back
     * ([com.stash.core.data.library.SongEdits]). `canonical_title` and `canonical_artist` are left as they are: a sync still
     * finds the song by them.
     */
    @Query(
        "UPDATE tracks SET title = :title, artist = :artist, album = :album, album_artist = :albumArtist, " +
            "album_art_path = :albumArtPath WHERE id = :trackId",
    )
    suspend fun setSongDetails(trackId: Long, title: String, artist: String, album: String, albumArtist: String, albumArtPath: String?): Int

    /** Those of [ids] (at most 900) that are still songs of the library. */
    @Query("SELECT id FROM tracks WHERE id IN (:ids)")
    suspend fun idsAmong(ids: List<Long>): List<Long>

    @Query("UPDATE tracks SET youtube_id = :youtubeId WHERE id = :trackId")
    suspend fun updateYoutubeId(trackId: Long, youtubeId: String)

    /**
     * Set the Spotify URI for a track — used by the cross-platform like
     * resolver to persist a match it found for a previously YouTube-only
     * track, so the next heart dedups and the URI is cached. Can throw on the
     * `spotify_uri` UNIQUE index if another row already owns it; callers wrap
     * this best-effort (the resolved URI is still used for the like in-memory).
     */
    @Query("UPDATE tracks SET spotify_uri = :spotifyUri WHERE id = :trackId")
    suspend fun updateSpotifyUri(trackId: Long, spotifyUri: String)

    /**
     * Backfill duration_ms when the existing row has 0 (no duration yet —
     * usually because the row was inserted by `ensureTrackPersisted` from
     * a streaming-engine Track whose `durationMs` wasn't yet known at
     * insert time). Issue #105 follow-up.
     */
    @Query("UPDATE tracks SET duration_ms = :durationMs WHERE id = :trackId AND duration_ms <= 0")
    suspend fun backfillDurationIfMissing(trackId: Long, durationMs: Long)

    /** Shared-mix descriptors carry ISRC; a matched library row without one gains it (lossless matches by ISRC). */
    @Query("UPDATE tracks SET isrc = :isrc WHERE id = :trackId AND (isrc IS NULL OR isrc = '')")
    suspend fun backfillIsrcIfMissing(trackId: Long, isrc: String)

    /**
     * Set the cached canonical ATV/OMV video id for this track. Called once
     * per track by [com.stash.core.data.youtube.YtCanonicalResolver] when it
     * resolves a non-ATV/OMV track via InnerTube search. Never re-runs —
     * the resolver only fills when `yt_canonical_video_id IS NULL`.
     */
    @Query(
        """
        UPDATE tracks
        SET yt_canonical_video_id = :videoId
        WHERE id = :trackId
          AND yt_canonical_video_id IS NULL
        """
    )
    suspend fun updateYtCanonicalVideoId(trackId: Long, videoId: String)

    /**
     * Atomically refresh the display + lookup metadata for a track after
     * [com.stash.data.download.matching.YtLibraryCanonicalizer] swaps its
     * videoId. The title/canonical fields drive playlist display, search,
     * and dedup; album + album_art_url drive the playlist mosaic; duration
     * keeps playback scrubbing accurate.
     *
     * [album], [albumArtUrl] are COALESCE'd so a null/blank source
     * (yt-dlp fallback results don't carry album metadata) doesn't wipe
     * out an existing value. [durationMs] uses CASE so zero/unknown
     * durations don't overwrite a known one.
     */
    @Query(
        """
        UPDATE tracks
        SET title = :title,
            canonical_title = :canonicalTitle,
            canonical_artist = :canonicalArtist,
            album = CASE WHEN :album IS NULL OR :album = '' THEN album ELSE :album END,
            album_art_url = COALESCE(:albumArtUrl, album_art_url),
            duration_ms = CASE WHEN :durationMs > 0 THEN :durationMs ELSE duration_ms END
        WHERE id = :trackId
        """
    )
    suspend fun updateCanonicalMetadata(
        trackId: Long,
        title: String,
        canonicalTitle: String,
        canonicalArtist: String,
        album: String?,
        albumArtUrl: String?,
        durationMs: Long,
    )

    /**
     * Fill-only-if-blank variant for use by [DownloadManager.resolveUrl]
     * when a plain YouTube search finds a matched track for a stub. The
     * prototypical caller is the Stash-Discover pipeline: it creates
     * tracks with null album art, blank album, zero duration, null
     * youtube_id — every field we could pull from the match. Unlike
     * [updateCanonicalMetadata], this never overwrites a populated
     * field, so Spotify-sourced tracks (where album/art came from the
     * Spotify API on sync) don't get their metadata rewritten to
     * whatever YouTube thinks it should be.
     */
    @Query(
        """
        UPDATE tracks
        SET album = CASE
                WHEN (album IS NULL OR album = '') AND :album IS NOT NULL THEN :album
                ELSE album
            END,
            album_art_url = CASE
                WHEN album_art_url IS NULL OR album_art_url = '' THEN :albumArtUrl
                ELSE album_art_url
            END,
            duration_ms = CASE WHEN duration_ms = 0 THEN :durationMs ELSE duration_ms END,
            youtube_id = CASE
                WHEN youtube_id IS NULL OR youtube_id = '' THEN :youtubeId
                ELSE youtube_id
            END
        WHERE id = :trackId
        """
    )
    suspend fun fillMissingMetadata(
        trackId: Long,
        album: String?,
        albumArtUrl: String?,
        durationMs: Long,
        youtubeId: String?,
    )

    /**
     * Art-only sibling of [fillMissingMetadata]. Used by the art-backfill
     * worker and as a narrow fallback from the match pipeline when the
     * only field we have is an album-art URL (e.g. Last.fm `track.getInfo`
     * returned art but no other canonical metadata we'd want to write).
     *
     * Kept separate from [fillMissingMetadata] because that query also
     * touches `youtube_id`, which has a UNIQUE index — if two Discovery
     * candidates resolve to the same YouTube video, the second fillMissing
     * fails the whole row via SQLiteConstraintException and the art write
     * is lost collaterally. This single-column update side-steps that.
     */
    @Query(
        """
        UPDATE tracks
        SET album_art_url = :albumArtUrl
        WHERE id = :trackId
          AND (album_art_url IS NULL OR album_art_url = '')
        """
    )
    suspend fun fillMissingAlbumArtUrl(trackId: Long, albumArtUrl: String)

    /**
     * Unconditional album-art URL overwrite for the existing-track branch
     * in DiffWorker. Used when a re-sync brings a snapshot whose
     * `albumArtUrl` differs from what's stored — typically because the
     * upgrader gained new CDN support and stale rows still hold the
     * pre-upgrade URL. Companion to [fillMissingAlbumArtUrl] but without
     * the "only-if-blank" guard. Caller is responsible for not passing
     * a downgrade (e.g. only call when the incoming URL has flowed
     * through [com.stash.core.common.ArtUrlUpgrader]).
     */
    @Query("UPDATE tracks SET album_art_url = :albumArtUrl WHERE id = :trackId")
    suspend fun updateAlbumArtUrl(trackId: Long, albumArtUrl: String)

    /**
     * Clears the download state for a track without removing the row.
     * Used by the streaming-mode "Remove download" action: file deleted
     * from disk, flags cleared, row stays so the track is still streamable.
     *
     * Sets `is_downloaded = 0`, nulls `file_path`. Preserves loudness,
     * format, art and every other field — re-downloading just rewrites
     * the file path on success.
     */
    @Query(
        """
        UPDATE tracks
        SET is_downloaded = 0,
            file_path = NULL,
            file_size_bytes = 0,
            download_missing_at = NULL
        WHERE id = :trackId
        """
    )
    suspend fun clearDownloadState(trackId: Long)

    /**
     * Duration-only sibling of [fillMissingMetadata]. Used by the primary
     * download path post-markAsDownloaded and by [ArtBackfillWorker]'s
     * duration pass. Guarded by `duration_ms = 0` so known-good durations
     * from Spotify / match pipelines aren't overwritten.
     */
    @Query(
        """
        UPDATE tracks
        SET duration_ms = :durationMs
        WHERE id = :trackId
          AND duration_ms = 0
        """
    )
    suspend fun fillMissingDuration(trackId: Long, durationMs: Long)

    /**
     * Candidate projection for [ArtBackfillWorker]'s duration pass:
     * downloaded tracks whose duration is still zero but whose file is
     * on disk (so `MediaMetadataRetriever` can extract the real value).
     *
     * Cheaper than [findArtBackfillCandidates] because this only needs
     * the file path — no network round-trips are implied by a hit in
     * this result set. Same `LIMIT` safety cap so a huge backlog can't
     * take down the worker.
     *
     * `ORDER BY id DESC`: a row no source can fill stays a candidate forever,
     * and with no order SQLite returned rowid order, so once [limit] such
     * rows existed every run retried the same oldest ones and newer tracks
     * were never reached. Newest-first means fresh rows are always tried
     * next; rows that already failed sink below them.
     */
    @Query(
        """
        SELECT id, file_path
        FROM tracks
        WHERE is_downloaded = 1
          AND duration_ms = 0
          AND file_path IS NOT NULL
          AND file_path != ''
        ORDER BY id DESC
        LIMIT :limit
        """
    )
    suspend fun findDurationBackfillCandidates(limit: Int): List<DurationBackfillRow>

    /**
     * Candidate projection for [ArtBackfillWorker]: downloaded tracks whose
     * art is still missing. Returns the minimum fields needed to attempt
     * a backfill: the track id for the final UPDATE, artist + title for
     * the Last.fm `track.getInfo` lookup, and `youtube_id` as the last-
     * resort fallback (synthetic `https://i.ytimg.com/vi/<id>/maxresdefault.jpg`).
     * Only rows where the backfill has any chance of succeeding are
     * returned — tracks with a blank artist or title can't match anything
     * upstream, so we skip them entirely.
     *
     * `ORDER BY id DESC`: a row no source can fill stays a candidate forever,
     * and with no order SQLite returned rowid order, so once [limit] such
     * rows existed every run retried the same oldest ones and newer tracks
     * were never reached. Newest-first means fresh rows are always tried
     * next; rows that already failed sink below them.
     */
    @Query(
        """
        SELECT id, artist, title, youtube_id
        FROM tracks
        WHERE is_downloaded = 1
          AND (album_art_url IS NULL OR album_art_url = '')
          AND artist != ''
          AND title != ''
        ORDER BY id DESC
        LIMIT :limit
        """
    )
    suspend fun findArtBackfillCandidates(limit: Int): List<ArtBackfillRow>

    /**
     * Candidate projection for the v0.9.38 stream-only metadata backfill —
     * tracks that StashDiscoveryWorker filed as `is_streamable = 1,
     * is_downloaded = 0` stubs with no art and no duration. Returns rows
     * where at least one of (art, duration) is still missing so a single
     * Last.fm `track.getInfo` round-trip can fill both in one pass.
     *
     * Pre-fix: stream-only mix tracks rendered with empty thumbnails and
     * "0:00" durations on first paint; metadata only filled in
     * incidentally when the player resolved a queue window at play time
     * (conversation 2026-05-28).
     *
     * Newest first. Unordered, SQLite handed back the same oldest rows every
     * run, and stubs Last.fm can't fill (no duration is common) never leave
     * the set, so once 500 of them piled up the stubs a mix refresh had just
     * created never got art or a duration. Newest-first keeps the stubs that
     * triggered this pass at the front; the stuck ones sink behind them.
     */
    @Query(
        """
        SELECT id, artist, title
        FROM tracks
        WHERE is_streamable = 1
          AND is_downloaded = 0
          AND (album_art_url IS NULL OR album_art_url = '' OR duration_ms = 0)
          AND artist != ''
          AND title != ''
        ORDER BY id DESC
        LIMIT :limit
        """
    )
    suspend fun findStreamableMetadataBackfillCandidates(limit: Int): List<StreamableBackfillRow>

    /** The track's parental advisory, as its source's sync reports it ([DiffWorker]). */
    @Query("UPDATE tracks SET explicit = :explicit WHERE id = :trackId")
    suspend fun updateExplicit(trackId: Long, explicit: Boolean)

    /**
     * Atomically reverts a track to an undownloaded state so the download
     * pipeline will re-resolve + re-fetch it. Used by the YT-library
     * backfill worker to force canonicalization on tracks whose videoId
     * currently points at an OMV / UGC / PODCAST_EPISODE upload. The
     * file_path + file_size are cleared so playback fallbacks can't try
     * to hit a file we're about to delete.
     */
    @Query(
        """
        UPDATE tracks
        SET is_downloaded = 0,
            file_path = NULL,
            file_size_bytes = 0
        WHERE id = :trackId
        """
    )
    suspend fun resetForReDownload(trackId: Long)

    /**
     * Hands a downloaded track back to the download pipeline for a better
     * copy while KEEPING its file: `is_downloaded = 0` lets the download
     * worker pick it up, and file_path / file_size stay. That file is the
     * user's only copy until a replacement is committed and validated; the
     * download worker deletes it once the row records the new file (a
     * same-name download replaces it in place), and [restoreKeptFile] makes
     * it the download again when no replacement comes. [resetForReDownload]
     * cleared the path while its caller
     * deleted the file, so a download that deferred or failed (no lossless
     * copy with the YouTube fallback off, a video taken down) left the track
     * with nothing.
     */
    @Query("UPDATE tracks SET is_downloaded = 0 WHERE id = :trackId")
    suspend fun markForReplacement(trackId: Long)

    /**
     * Undoes [markForReplacement] when the better copy isn't coming: the
     * download deferred (no lossless copy, YouTube fallback off) or failed for
     * good. The kept file goes back to being the track's download, or the song
     * stays out of the Library and downloaded views with its file unseen on
     * disk. Only while the row still records [keptPath] and is not downloaded:
     * every other un-marking clears file_path, so that pair is what
     * [markForReplacement] leaves, and a download that recorded a new file
     * meanwhile is not touched. The caller checks that the file is still there.
     *
     * @return rows updated: 1, or 0 when the row moved on.
     */
    @Query(
        """
        UPDATE tracks
        SET is_downloaded = 1
        WHERE id = :trackId
          AND is_downloaded = 0
          AND file_path = :keptPath
        """
    )
    suspend fun restoreKeptFile(trackId: Long, keptPath: String): Int

    /**
     * The next [limit] songs Stash downloaded as FLAC, by id after [afterId]: the pages the one-time
     * check for clips reads (0.9.125, `ExistingClipCheck` in `:data:download`). By id, so a run the
     * system stopped carries on after the last page it finished.
     *
     * Not the person's own files: an imported file ('LOCAL') or a song from their cloud ('CLOUD')
     * is what they gave Stash, never fetched again. All Songs scans have no row here. A FLAC is
     * known by the format the download recorded or by the file's name; the check reads the file's
     * first bytes as well, so a name that lies is passed over there.
     */
    @Query(
        """
        SELECT id, file_path, duration_ms FROM tracks
        WHERE id > :afterId
          AND is_downloaded = 1
          AND file_path IS NOT NULL
          AND file_path != ''
          AND source NOT IN ('LOCAL', 'CLOUD', 'DEVICE')
          AND (LOWER(file_format) = 'flac' OR LOWER(file_path) LIKE '%.flac')
        ORDER BY id
        LIMIT :limit
        """
    )
    suspend fun downloadedFlacsAfter(afterId: Long, limit: Int): List<DownloadedFlacRow>

    /**
     * All `is_downloaded=1` rows with their stored `file_path`. Drives the
     * startup file-integrity sweep that verifies every "downloaded" track
     * actually has a readable file on disk. A track whose file vanished
     * (user file-manager delete, SAF grant revoked, external storage
     * unmounted at the wrong moment) keeps `is_downloaded=1` until something
     * notices the file is gone — this query produces the candidate set.
     */
    @Query(
        """
        SELECT id, file_path FROM tracks
        WHERE is_downloaded = 1
          AND source != 'DEVICE'
        """
    )
    suspend fun getDownloadedFileRefs(): List<DownloadedFileRef>

    /**
     * Bulk-reset `is_downloaded = 1` rows that have NO file path back to
     * undownloaded. The startup integrity sweep's counterpart to
     * [resetMissingFiles] (which is guarded on the path found missing): a row
     * with no path has none to guard on, so the reset applies only while the
     * path is still blank — a download that lands a file meanwhile is kept.
     * `quality_kbps`/`file_format` deliberately untouched: the row may still
     * hold useful metadata for a future re-download attempt.
     */
    @Query(
        """
        UPDATE tracks
        SET is_downloaded = 0,
            file_path = NULL,
            file_size_bytes = 0,
            download_missing_at = :now
        WHERE id IN (:trackIds)
          AND (file_path IS NULL OR file_path = '')
        """
    )
    suspend fun bulkResetPathlessDownloadsRaw(trackIds: List<Long>, now: Long)

    /**
     * Chunked wrapper for [bulkResetPathlessDownloadsRaw]: the id list can be
     * library-sized, so the reset must chunk under the bind cap (#337).
     */
    suspend fun bulkResetPathlessDownloads(trackIds: List<Long>, now: Long = System.currentTimeMillis()) =
        trackIds.chunkedForBindWrite { bulkResetPathlessDownloadsRaw(it, now) }

    /**
     * v0.9.16: Track ids whose Last.fm enrichment hasn't run yet
     * (mbid + lastfm_user_playcount columns are both NULL). Used by
     * [com.stash.core.data.sync.workers.TrackInfoEnrichmentWorker]
     * to drive its batched per-day enrichment loop.
     */
    @Query(
        """
        SELECT id FROM tracks
        WHERE is_downloaded = 1
          AND mbid IS NULL
          AND lastfm_user_playcount IS NULL
        ORDER BY date_added DESC
        LIMIT :limit
        """
    )
    suspend fun findTracksNeedingLastfmEnrichment(limit: Int): List<Long>

    /**
     * v0.9.16: Persist the Last.fm `track.getInfo` payload for a single
     * track. Sentinels (mbid = "", userPlaycount = 0) are written when
     * Last.fm has no data so [findTracksNeedingLastfmEnrichment]
     * doesn't re-pick the row on subsequent passes.
     */
    @Query(
        """
        UPDATE tracks SET
            mbid = :mbid,
            lastfm_user_playcount = :userPlaycount,
            lastfm_listeners = :listeners,
            lastfm_user_loved = :userLoved
        WHERE id = :trackId
        """
    )
    suspend fun setLastfmEnrichment(
        trackId: Long,
        mbid: String?,
        userPlaycount: Int?,
        listeners: Long?,
        userLoved: Boolean,
    )

    /**
     * Every downloaded track with this canonical identity, oldest first. Discovery's library
     * dedup takes the first of the same version (SameSongRule): the canonical words are loose, so
     * one key can hold "Song" and "Song (Live)".
     *
     * Bare column equality, so the (canonical_title, canonical_artist) index serves it. It used
     * to compare `LOWER(canonical_title) = LOWER(:canonicalTitle)`, which forced a table scan for
     * nothing: every writer of these columns has always stored them lowercased, and callers pass
     * lowercased words, so the plain comparison matches the same rows.
     */
    @Query("""
        SELECT * FROM tracks
        WHERE canonical_title = :canonicalTitle
          AND canonical_artist = :canonicalArtist
          AND is_downloaded = 1
        ORDER BY id ASC
    """)
    suspend fun findAllDownloadedByCanonical(canonicalTitle: String, canonicalArtist: String): List<TrackEntity>

    /**
     * Raw form of [findDownloadedByCanonicalIdentities]: every downloaded track whose
     * canonical_title is in [canonicalTitles]. By title alone so the (canonical_title,
     * canonical_artist) index serves it; the wrapper narrows to the wanted (title, artist) pairs.
     */
    @Query("""
        SELECT * FROM tracks
        WHERE canonical_title IN (:canonicalTitles)
          AND is_downloaded = 1
    """)
    suspend fun findDownloadedByCanonicalTitlesRaw(canonicalTitles: List<String>): List<TrackEntity>

    /**
     * Batched [findAllDownloadedByCanonical] for DiffWorker's auto-reconciliation: every
     * downloaded track whose (canonical_title, canonical_artist) is one of [canonicalIdentities],
     * looked up once per playlist instead of once per undownloaded member. Index-backed (schema 55);
     * it used to match `LOWER(canonical_title) || '|' || LOWER(canonical_artist)`, a full table
     * scan per playlist inside the diff's write transactions, and a `|`-joined key that could
     * collide ("a|b" + "c" vs "a" + "b|c"). Pairs can't collide. Chunks for the bind cap; empty
     * input runs no query. A blank identity ([TrackCanonical.isBlankKey]) is skipped: it would load
     * every local import.
     */
    suspend fun findDownloadedByCanonicalIdentities(canonicalIdentities: List<Pair<String, String>>): List<TrackEntity> {
        val wanted = canonicalIdentities.filterNot { (t, a) -> TrackCanonical.isBlankKey(t, a) }.toHashSet()
        return wanted.map { it.first }.distinct()
            .chunkedForBind { findDownloadedByCanonicalTitlesRaw(it) }
            .filter { (it.canonicalTitle to it.canonicalArtist) in wanted }
    }

    /**
     * Data fix for the green-dot lie ([com.stash.core.data.library.TrackSourceRule]): rows saved
     * from a YouTube stream as Spotify songs become YouTube songs. Only a row that says SPOTIFY, has
     * **no** Spotify id and **has** a YouTube video id; a row with a Spotify id is never touched.
     *
     * A row in a Spotify playlist is left alone too, even one with no Spotify id: the Spotify sync's
     * download step picks its playlists' rows by source, so relabelling one would stop its download
     * for someone with only Spotify connected. A row in Stash's own Liked Songs (or any switched-on
     * Stash playlist, source BOTH) is relabelled: the download step takes a YouTube song there with
     * any service connected ([DownloadQueueDao]'s connected-source rule), so it still downloads.
     * Idempotent and cheap, so it runs at every launch: a backup from before the fix, restored later,
     * is fixed too.
     *
     * @return the number of rows relabelled.
     */
    @Query("""
        UPDATE tracks SET source = 'YOUTUBE'
        WHERE source = 'SPOTIFY'
          AND (spotify_uri IS NULL OR TRIM(spotify_uri) = '')
          AND youtube_id IS NOT NULL AND TRIM(youtube_id) != ''
          AND soundcloud_id IS NULL
          AND id NOT IN (
              SELECT pt.track_id FROM playlist_tracks pt
              INNER JOIN playlists p ON p.id = pt.playlist_id
              WHERE p.source = 'SPOTIFY'
          )
    """)
    suspend fun relabelYouTubeRowsClaimingSpotify(): Int

    /** Every row with one of [canonicalTitles] that records a file: raw half of [findHoldingFileByCanonicalIdentities]. */
    @Query("""
        SELECT * FROM tracks
        WHERE canonical_title IN (:canonicalTitles)
          AND (is_downloaded = 1 OR file_path IS NOT NULL)
    """)
    suspend fun findHoldingFileByCanonicalTitlesRaw(canonicalTitles: List<String>): List<TrackEntity>

    /**
     * Every row that records a file (downloaded, or a kept file being replaced) whose
     * (canonical_title, canonical_artist) is one of [canonicalIdentities]: the candidates
     * [com.stash.core.data.library.SameSongRule.isLibraryCopy] picks a sync's new songs' copies on
     * the phone from, looked up once per playlist (the [findDownloadedByCanonicalIdentities]
     * pattern: index-backed, chunked for the bind cap, blank identities skipped, none for an empty
     * input).
     */
    suspend fun findHoldingFileByCanonicalIdentities(canonicalIdentities: List<Pair<String, String>>): List<TrackEntity> {
        val wanted = canonicalIdentities.filterNot { (t, a) -> TrackCanonical.isBlankKey(t, a) }.toHashSet()
        return wanted.map { it.first }.distinct()
            .chunkedForBind { findHoldingFileByCanonicalTitlesRaw(it) }
            .filter { (it.canonicalTitle to it.canonicalArtist) in wanted }
    }

    /**
     * Returns the canonical-key set ("$canonicalArtist|$canonicalTitle")
     * for every downloaded track. Used by [com.stash.core.data.sync.workers.StashMixRefreshWorker]'s
     * discovery pre-filter to drop Last.fm candidates that would dedup
     * to library content downstream — keeping discovery_queue PENDING
     * rows representative of genuinely-new music instead of "rediscovery"
     * hits.
     *
     * `is_downloaded = 1` restricts to playable content. Stub TrackEntities
     * (created by StashDiscoveryWorker before their files land) are excluded
     * so we don't double-filter against in-flight discoveries.
     */
    @Query(
        """
        SELECT DISTINCT (canonical_artist || '|' || canonical_title) AS k
        FROM tracks
        WHERE is_downloaded = 1
        """
    )
    suspend fun getLibraryCanonicalKeys(): List<String>

    // ── Wrong-match flagging (user-initiated) ───────────────────────────

    /**
     * Flag a track as wrongly-matched, or unflag it. Used from the Now
     * Playing overflow menu when the user realises the downloaded audio
     * doesn't match the Spotify metadata. Flagged tracks surface in the
     * Failed Matches screen so the resync flow can offer alternatives.
     *
     * Flagging also forgets that the user picked the audio
     * ([TrackEntity.matchPickedAt], #531): they are saying the pick is wrong
     * too, so resync treats its video as the wrong one again instead of
     * offering it back. Unflagging keeps the pick.
     */
    @Query(
        """
        UPDATE tracks
        SET match_flagged = :flagged,
            match_picked_at = CASE WHEN :flagged THEN NULL ELSE match_picked_at END
        WHERE id = :trackId
        """
    )
    suspend fun updateMatchFlagged(trackId: Long, flagged: Boolean)

    /**
     * All currently-flagged tracks. Used by the Failed Matches screen to
     * render flagged rows alongside unmatched ones. Ordered by title so
     * the list is stable across flagged-flag toggles.
     */
    @Query("SELECT * FROM tracks WHERE match_flagged = 1 ORDER BY title ASC")
    fun getFlaggedTracks(): Flow<List<TrackEntity>>

    /** Count of flagged tracks. Drives the Sync-tab warning card. */
    @Query("SELECT COUNT(*) FROM tracks WHERE match_flagged = 1")
    fun getFlaggedCount(): Flow<Int>

    /**
     * v0.9.15: Snapshot every tracks row (with its stored canonicals) for
     * the [com.stash.core.data.sync.workers.BlocklistIntegrityWorker]
     * one-shot cleanup. The worker iterates this list, checks each row's
     * canonical_artist|canonical_title against `track_blocklist`, and
     * tears down the rows whose identity matches — i.e. the v0.9.13/14-
     * era tracks that leaked back during the broken-flag-era. Returns the
     * full list (no LIMIT) because we need a stable snapshot to iterate
     * while the worker mutates the table.
     */
    @Query("SELECT * FROM tracks")
    suspend fun getAllForIntegrityScan(): List<TrackEntity>

    // ── Library candidate pool ──────────────────────────────────────────

    /**
     * v0.9.15: All downloaded tracks, as whole rows (a Stash Mix reads its
     * candidate pool with [getMixPoolDownloaded] instead). The blocklist is now its own identity-keyed table
     * (`track_blocklist`); blocked tracks have their tracks-row hard
     * deleted by [com.stash.core.data.blocklist.BlocklistGuard.block], so
     * this query needs no AND clause to exclude them. (Renamed from
     * `getAllDownloadedNonBlacklisted` after the column drop in v20.)
     */
    @Query("SELECT * FROM tracks WHERE is_downloaded = 1")
    suspend fun getAllDownloaded(): List<TrackEntity>

    /**
     * Every downloaded song as a mix reads it ([MixPoolTrack]): the candidate pool for Stash Mix recipes.
     * The same rows as [getAllDownloaded], five columns of them. A mix must not use [getAllDownloaded]:
     * whole rows of a large library do not fit in memory several times over.
     */
    @Query("SELECT id, title, artist, lastfm_user_playcount, lastfm_user_loved FROM tracks WHERE is_downloaded = 1")
    suspend fun getMixPoolDownloaded(): List<MixPoolTrack>

    // ── Protected-playlist cascade helpers ───────────────────────────────

    /**
     * Returns `true` if [trackId] belongs to at least one playlist that
     * counts as "protected" — Liked Songs (either source) or an in-app
     * Stash custom playlist (type=CUSTOM AND source=BOTH). Used by the
     * cascade-delete algorithm to decide whether deleting another playlist
     * is allowed to also delete the audio file.
     */
    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM playlist_tracks pt
            INNER JOIN playlists p ON p.id = pt.playlist_id
            WHERE pt.track_id = :trackId
              AND pt.removed_at IS NULL
              AND (
                  p.type = 'LIKED_SONGS'
                  OR p.type = 'STASH_LIKED'
                  OR (p.type = 'CUSTOM' AND p.source = 'BOTH')
              )
        )
        """
    )
    suspend fun isTrackInProtectedPlaylist(trackId: Long): Boolean

    /**
     * Same as [isTrackInProtectedPlaylist] but excludes [excludePlaylistId]
     * from the search. Used for delete-preview: when the user asks to
     * delete a playlist, we need to know whether each track would still
     * have a protected home *after* that playlist is gone.
     */
    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM playlist_tracks pt
            INNER JOIN playlists p ON p.id = pt.playlist_id
            WHERE pt.track_id = :trackId
              AND pt.playlist_id != :excludePlaylistId
              AND pt.removed_at IS NULL
              AND (
                  p.type = 'LIKED_SONGS'
                  OR p.type = 'STASH_LIKED'
                  OR (p.type = 'CUSTOM' AND p.source = 'BOTH')
              )
        )
        """
    )
    suspend fun isTrackInProtectedPlaylistExcluding(
        trackId: Long,
        excludePlaylistId: Long,
    ): Boolean

    /**
     * Returns the count of *other* playlists (any type, any source) that
     * still claim [trackId] after excluding [excludePlaylistId]. Used as
     * the second step of the cascade algorithm — if this is zero, no
     * playlist references the track any more and its file can be removed.
     */
    @Query(
        """
        SELECT COUNT(*) FROM playlist_tracks pt
        WHERE pt.track_id = :trackId
          AND pt.playlist_id != :excludePlaylistId
          AND pt.removed_at IS NULL
        """
    )
    suspend fun countOtherPlaylistsClaimingTrack(trackId: Long, excludePlaylistId: Long): Int

    /** Diagnostics: one line of library totals. */
    @Query(
        """
        SELECT COUNT(*) AS total,
               COALESCE(SUM(is_downloaded), 0) AS downloaded,
               COALESCE(SUM(download_missing_at IS NOT NULL), 0) AS missingFiles
        FROM tracks
        """
    )
    suspend fun diagnosticsTotals(): TrackDiagnosticsTotals
}

/** Library totals for the diagnostics bundle. [missingFiles] = downloaded rows whose file is gone. */
data class TrackDiagnosticsTotals(val total: Int, val downloaded: Int, val missingFiles: Int)

/** [TrackDao.observeTuning]'s row: a track's three tuning columns. */
data class TrackTuningRow(
    val cents: Float?,
    val confidence: Float?,
    val measuredAt: Long?,
)
