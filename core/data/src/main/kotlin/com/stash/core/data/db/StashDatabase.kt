package com.stash.core.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.stash.core.data.db.converter.Converters
import com.stash.core.data.db.dao.ArtistGenreDao
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.db.dao.ArtistProfileCacheDao
import com.stash.core.data.db.dao.DiscoveryQueueDao
import com.stash.core.data.db.dao.DownloadQueueDao
import com.stash.core.data.db.dao.FlacUpgradeQueueDao
import com.stash.core.data.db.dao.LastFmCacheDao
import com.stash.core.data.db.dao.ListenSubmissionDao
import com.stash.core.data.db.dao.SyncUndoDao
import com.stash.core.data.db.dao.ListeningEventDao
import com.stash.core.data.db.dao.LyricsDao
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.RemoteSnapshotDao
import com.stash.core.data.db.dao.ScannedSongDao
import com.stash.core.data.db.dao.SharedMixDao
import com.stash.core.data.db.dao.SourceAccountDao
import com.stash.core.data.db.dao.SpotifyResolutionDao
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.db.dao.SyncHistoryDao
import com.stash.core.data.db.dao.TrackBlocklistDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.dao.TrackSkipEventDao
import com.stash.core.data.db.dao.TrackTagDao
import com.stash.core.data.db.dao.WebLibraryExportDao
import com.stash.core.data.db.entity.ArtistGenreEntity
import com.stash.core.data.db.entity.ArtistImageEntity
import com.stash.core.data.db.entity.ArtistProfileCacheEntity
import com.stash.core.data.db.entity.DiscoveryQueueEntity
import com.stash.core.data.db.entity.DownloadQueueEntity
import com.stash.core.data.db.entity.FlacUpgradeQueueEntity
import com.stash.core.data.db.entity.LastFmCacheEntity
import com.stash.core.data.db.entity.ListenSubmissionEntity
import com.stash.core.data.db.entity.SyncUndoMembershipEntity
import com.stash.core.data.db.entity.SyncUndoPlaylistEntity
import com.stash.core.data.db.entity.SyncUndoPointEntity
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.db.entity.LyricsEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.RemotePlaylistSnapshotEntity
import com.stash.core.data.db.entity.RemoteTrackSnapshotEntity
import com.stash.core.data.db.entity.ScanFolderEntity
import com.stash.core.data.db.entity.ScannedSongEntity
import com.stash.core.data.db.entity.SharedMixEntity
import com.stash.core.data.db.entity.SourceAccountEntity
import com.stash.core.data.db.entity.SpotifyResolutionEntity
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.SyncHistoryEntity
import com.stash.core.data.db.entity.TrackBlocklistEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.db.entity.TrackFts
import com.stash.core.data.db.entity.TrackSkipEventEntity
import com.stash.core.data.db.entity.TrackTagEntity
import com.stash.core.data.lastfm.LastFmLookupRules
import com.stash.core.data.lastfm.LastFmTrackInfo
import com.stash.core.data.lastfm.lastFmCacheKey
import kotlinx.serialization.json.Json

/**
 * Central Room database for the Stash application.
 *
 * Version 2 — adds remote playlist/track snapshot entities and
 * a snapshot_id column on the playlists table.
 *
 * **Security note:** This database stores track metadata, playlists, sync
 * diagnostics, and download queue state. It does NOT store authentication
 * credentials (OAuth tokens, sp_dc cookies, etc.) — those live in
 * [com.stash.core.auth.EncryptedTokenStore] backed by EncryptedSharedPreferences.
 * The app manifest disables backups (`allowBackup=false`, `fullBackupContent=false`)
 * to prevent database extraction via `adb backup`. On rooted devices the
 * unencrypted SQLite file is still readable; adding SQLCipher encryption is a
 * future enhancement tracked separately.
 */
@Database(
    entities = [
        TrackEntity::class,
        PlaylistEntity::class,
        PlaylistTrackCrossRef::class,
        SyncHistoryEntity::class,
        DownloadQueueEntity::class,
        SourceAccountEntity::class,
        TrackFts::class,
        RemotePlaylistSnapshotEntity::class,
        RemoteTrackSnapshotEntity::class,
        ArtistProfileCacheEntity::class,
        ListeningEventEntity::class,
        TrackTagEntity::class,
        StashMixRecipeEntity::class,
        DiscoveryQueueEntity::class,
        TrackBlocklistEntity::class,
        TrackSkipEventEntity::class,
        LyricsEntity::class,
        LastFmCacheEntity::class,
        SpotifyResolutionEntity::class,
        FlacUpgradeQueueEntity::class,
        ListenSubmissionEntity::class,
        SyncUndoPointEntity::class,
        SyncUndoPlaylistEntity::class,
        SyncUndoMembershipEntity::class,
        ArtistImageEntity::class,
        SharedMixEntity::class,
        com.stash.core.data.db.entity.AddonRefEntity::class,
        ScanFolderEntity::class,
        ScannedSongEntity::class,
        ArtistGenreEntity::class,
        com.stash.core.data.db.entity.CloudAccountEntity::class,
        com.stash.core.data.db.entity.CloudFolderEntity::class,
        com.stash.core.data.db.entity.CloudItemEntity::class,
        com.stash.core.data.db.entity.CloudUploadEntity::class,
        com.stash.core.data.db.entity.AlbumBackCoverEntity::class,
        com.stash.core.data.db.entity.RecordPlayEntity::class,
        com.stash.core.data.db.entity.RecordLengthEntity::class,
        com.stash.core.data.db.entity.RecordHiddenEntity::class,
        com.stash.core.data.db.entity.RecordTasteSongEntity::class,
        com.stash.core.data.db.entity.RecordTasteEntity::class,
        com.stash.core.data.db.entity.RecordTasteKeepEntity::class,
        com.stash.core.data.db.entity.PlaylistOrderEntity::class,
        com.stash.core.data.db.entity.PlaylistOrderEntryEntity::class,
        com.stash.core.data.db.entity.TrackAliasEntity::class,
        com.stash.core.data.db.entity.TrackMergeLogEntity::class,
        com.stash.core.data.db.entity.DuplicateDismissalEntity::class,
        com.stash.core.data.db.entity.SpotifyAccountEntity::class,
        com.stash.core.data.db.entity.ArtistFamilyEntity::class,
    ],
    version = 85,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class StashDatabase : RoomDatabase() {

    abstract fun trackDao(): TrackDao

    abstract fun listeningSummaryDao(): com.stash.core.data.db.dao.ListeningSummaryDao

    abstract fun cloudDao(): com.stash.core.data.db.dao.CloudDao

    abstract fun playlistDao(): PlaylistDao

    abstract fun syncHistoryDao(): SyncHistoryDao

    abstract fun downloadQueueDao(): DownloadQueueDao

    abstract fun sourceAccountDao(): SourceAccountDao

    abstract fun remoteSnapshotDao(): RemoteSnapshotDao

    abstract fun artistProfileCacheDao(): ArtistProfileCacheDao

    abstract fun artistImageDao(): ArtistImageDao

    abstract fun artistGenreDao(): ArtistGenreDao

    abstract fun albumBackCoverDao(): com.stash.core.data.db.dao.AlbumBackCoverDao

    abstract fun listeningEventDao(): ListeningEventDao

    abstract fun trackTagDao(): TrackTagDao

    abstract fun stashMixRecipeDao(): StashMixRecipeDao

    abstract fun discoveryQueueDao(): DiscoveryQueueDao

    abstract fun trackBlocklistDao(): TrackBlocklistDao

    abstract fun trackSkipEventDao(): TrackSkipEventDao

    abstract fun lyricsDao(): LyricsDao

    abstract fun lastFmCacheDao(): LastFmCacheDao

    abstract fun spotifyResolutionDao(): SpotifyResolutionDao

    abstract fun addonRefDao(): com.stash.core.data.db.dao.AddonRefDao

    abstract fun flacUpgradeQueueDao(): FlacUpgradeQueueDao

    abstract fun listenSubmissionDao(): ListenSubmissionDao

    abstract fun syncUndoDao(): SyncUndoDao

    abstract fun playlistOrderDao(): com.stash.core.data.db.dao.PlaylistOrderDao

    abstract fun sharedMixDao(): SharedMixDao

    abstract fun webLibraryExportDao(): WebLibraryExportDao

    abstract fun mirrorDao(): com.stash.core.data.db.dao.MirrorDao

    abstract fun scannedSongDao(): ScannedSongDao

    abstract fun listeningHistoryDao(): com.stash.core.data.db.dao.ListeningHistoryDao

    abstract fun recordPlayDao(): com.stash.core.data.db.dao.RecordPlayDao

    abstract fun recordLengthDao(): com.stash.core.data.db.dao.RecordLengthDao

    abstract fun recordHiddenDao(): com.stash.core.data.db.dao.RecordHiddenDao

    abstract fun recordTasteDao(): com.stash.core.data.db.dao.RecordTasteDao

    abstract fun libraryArtDao(): com.stash.core.data.db.dao.LibraryArtDao

    abstract fun duplicateDao(): com.stash.core.data.db.dao.DuplicateDao

    abstract fun spotifyAccountDao(): com.stash.core.data.db.dao.SpotifyAccountDao

    abstract fun artistFamilyDao(): com.stash.core.data.db.dao.ArtistFamilyDao

    abstract fun recsHistoryDao(): com.stash.core.data.db.dao.RecsHistoryDao

    companion object {
        const val DATABASE_NAME = "stash.db"

        /** v3 → v4: add sync_enabled column to playlists table. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE playlists ADD COLUMN sync_enabled INTEGER NOT NULL DEFAULT 1"
                )
            }
        }

        /** v4 → v5: add failure_type to download_queue, match_dismissed to tracks. */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE download_queue ADD COLUMN failure_type TEXT NOT NULL DEFAULT 'NONE'")
                db.execSQL("ALTER TABLE tracks ADD COLUMN match_dismissed INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** v5 → v6: add rejected_video_id to download_queue for preview of closest rejected match. */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE download_queue ADD COLUMN rejected_video_id TEXT DEFAULT NULL")
            }
        }

        /** v6 → v7: add artist_profile_cache table for SWR artist pages. */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS artist_profile_cache (
                        artist_id TEXT NOT NULL PRIMARY KEY,
                        json TEXT NOT NULL,
                        fetched_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v7 → v8: add listening_events table for local play history +
         * optional Last.fm scrobbling. ForeignKey(tracks.id) cascades so
         * rows are cleaned up if a track is deleted.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS listening_events (
                        id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
                        track_id INTEGER NOT NULL,
                        started_at INTEGER NOT NULL,
                        scrobbled INTEGER NOT NULL DEFAULT 0,
                        FOREIGN KEY(track_id) REFERENCES tracks(id) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_listening_events_track_id ON listening_events(track_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_listening_events_started_at ON listening_events(started_at)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_listening_events_scrobbled ON listening_events(scrobbled)")
            }
        }

        /**
         * v8 → v9: add match_flagged column to tracks so users can mark a
         * wrongly-matched track from Now Playing and have it surface in the
         * Failed Matches screen for re-match. Defaults to 0 so no existing
         * row is retroactively flagged.
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE tracks ADD COLUMN match_flagged INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        /**
         * v9 → v10: add is_blacklisted column to tracks for the user-level
         * "never download again" list. Defaults to 0. DiffWorker consults
         * this during sync so blacklisted identities survive across sync
         * runs without the track ever being re-queued.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE tracks ADD COLUMN is_blacklisted INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        /**
         * v10 → v11: three new tables backing the Stash Mixes feature —
         * track_tags (Last.fm tag enrichment), stash_mix_recipes
         * (declarative mix definitions), discovery_queue (Last.fm-sourced
         * candidate tracks waiting to be downloaded into a mix).
         *
         * Schema mirrors the Room annotations on [TrackTagEntity],
         * [StashMixRecipeEntity], and [DiscoveryQueueEntity] — if those
         * change, this migration + the schema JSON both need updating.
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // track_tags — composite PK (track_id, tag), FK cascade on track delete.
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS track_tags (
                        track_id INTEGER NOT NULL,
                        tag TEXT NOT NULL,
                        weight REAL NOT NULL,
                        source TEXT NOT NULL,
                        fetched_at INTEGER NOT NULL,
                        PRIMARY KEY (track_id, tag),
                        FOREIGN KEY (track_id) REFERENCES tracks(id) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_track_tags_tag ON track_tags(tag)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_track_tags_track_id ON track_tags(track_id)")

                // stash_mix_recipes — the recipe table, FK to playlists set null on delete.
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS stash_mix_recipes (
                        id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
                        name TEXT NOT NULL,
                        description TEXT,
                        include_tags_csv TEXT NOT NULL DEFAULT '',
                        exclude_tags_csv TEXT NOT NULL DEFAULT '',
                        era_start_year INTEGER,
                        era_end_year INTEGER,
                        affinity_bias REAL NOT NULL DEFAULT 0,
                        discovery_ratio REAL NOT NULL DEFAULT 0,
                        freshness_window_days INTEGER NOT NULL DEFAULT 0,
                        target_length INTEGER NOT NULL DEFAULT 50,
                        is_builtin INTEGER NOT NULL DEFAULT 0,
                        is_active INTEGER NOT NULL DEFAULT 1,
                        playlist_id INTEGER,
                        created_at INTEGER NOT NULL,
                        last_refreshed_at INTEGER,
                        FOREIGN KEY (playlist_id) REFERENCES playlists(id) ON DELETE SET NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_stash_mix_recipes_playlist_id ON stash_mix_recipes(playlist_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_stash_mix_recipes_is_active ON stash_mix_recipes(is_active)")

                // discovery_queue — FK to recipe cascades on delete.
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS discovery_queue (
                        id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
                        recipe_id INTEGER NOT NULL,
                        artist TEXT NOT NULL,
                        title TEXT NOT NULL,
                        seed_artist TEXT NOT NULL,
                        status TEXT NOT NULL DEFAULT 'PENDING',
                        track_id INTEGER,
                        queued_at INTEGER NOT NULL,
                        completed_at INTEGER,
                        error_message TEXT,
                        FOREIGN KEY (recipe_id) REFERENCES stash_mix_recipes(id) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_discovery_queue_status ON discovery_queue(status)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_discovery_queue_recipe_id ON discovery_queue(recipe_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_discovery_queue_queued_at ON discovery_queue(queued_at)")
            }
        }

        /**
         * v11 → v12: add `isrc` + `explicit` columns to both `tracks` and
         * `remote_track_snapshots`. Both nullable because neither field is
         * available for YouTube-sourced tracks. `isrc` holds Spotify's
         * per-master unique identifier; `explicit` is the parental-advisory
         * flag. The matcher uses them to distinguish clean vs. explicit
         * masters and to pin a specific recording when an ISRC is known.
         */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN isrc TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE tracks ADD COLUMN explicit INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE remote_track_snapshots ADD COLUMN isrc TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE remote_track_snapshots ADD COLUMN explicit INTEGER DEFAULT NULL")
            }
        }

        /**
         * v12 → v13: add `date_added` to playlists. Drives the Library
         * tab's "Recently added" sort order (issue #13 on GitHub). Unlike
         * `last_synced` — which resets every sync run and caused
         * playlists to reshuffle in the list — `date_added` is stable:
         * set once when the playlist first enters the library.
         *
         * Existing rows are backfilled from `last_synced` when available
         * (best approximation of "when the user first saw this playlist"
         * for Spotify-imported mixes), otherwise from the migration's
         * wall clock.
         */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN date_added INTEGER NOT NULL DEFAULT 0")
                // last_synced is an Instant stored as epoch-millis INTEGER;
                // NULL when never synced. Use it as the best backfill
                // proxy, fall back to the migration's wall clock in ms.
                db.execSQL(
                    """
                    UPDATE playlists
                    SET date_added = COALESCE(last_synced, strftime('%s','now') * 1000)
                    WHERE date_added = 0
                    """.trimIndent()
                )
            }
        }

        /**
         * v14 — persists the per-track InnerTube `musicVideoType` (ATV /
         * OMV / UGC / OFFICIAL_SOURCE_MUSIC / PODCAST_EPISODE) so the
         * Fix-Wrong-Versions backfill can skip InnerTube verification
         * calls on tracks it's already typed. Nullable — null means
         * "never verified" and the worker will verify on next scan. The
         * column is TEXT (the enum's .name), not an INTEGER code, so
         * migrations reading the DB don't need to know the enum ordering.
         */
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN music_video_type TEXT")
            }
        }

        /**
         * v14 → v15: add YouTube history sync columns.
         * `yt_scrobbled` on listening_events tracks whether a play event
         * was already sent to YouTube Music history. `yt_canonical_video_id`
         * on tracks holds the YouTube Music video ID for canonical matching.
         */
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE listening_events ADD COLUMN yt_scrobbled INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_listening_events_yt_scrobbled " +
                        "ON listening_events(yt_scrobbled)"
                )
                db.execSQL(
                    "ALTER TABLE tracks ADD COLUMN yt_canonical_video_id TEXT"
                )
            }
        }

        /**
         * v15 → v16: add `partial` + `expected_count` columns to
         * remote_playlist_snapshots. Surfaces YouTube continuation-pagination
         * partial results from the new [YTMusicApiClient] paged-result types.
         */
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE remote_playlist_snapshots ADD COLUMN partial INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE remote_playlist_snapshots ADD COLUMN expected_count INTEGER DEFAULT NULL"
                )
            }
        }

        /**
         * v16 → v17: per-track audio quality metadata.
         *
         * Two new nullable columns surface the bit-depth + sample-rate
         * read from each downloaded file — needed for the v0.9.11
         * Library FLAC badge upgrade ("FLAC 24/96") and the Now Playing
         * quality line ("FLAC · 24-bit/96.0 kHz · 4233 kbps").
         *
         * Both columns are nullable. NULL means "unknown": legacy rows
         * pre-backfill, lossy codecs with no meaningful bit-depth, or
         * files whose container won't expose the values via
         * `MediaExtractor`/STREAMINFO. A v0.9.11 first-launch worker
         * (`QualityInfoBackfillWorker`) sweeps lossless rows whose
         * columns are still NULL.
         */
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN bits_per_sample INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE tracks ADD COLUMN sample_rate_hz INTEGER DEFAULT NULL")
            }
        }

        /**
         * v17 → v18: add Like-state timestamps to tracks (spotify /
         * ytmusic / stash) and `completed_at` to listening_events.
         * All nullable INTEGER, default NULL — same shape as v0.9.11's
         * MIGRATION_16_17 quality-info columns. v0.9.13 ships the
         * heart button + auto-save scrobbler that populate these.
         */
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN spotify_saved_at INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE tracks ADD COLUMN ytmusic_saved_at INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE tracks ADD COLUMN stash_liked_at INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE listening_events ADD COLUMN completed_at INTEGER DEFAULT NULL")
            }
        }

        /**
         * v18 -> v19: introduce identity-keyed `track_blocklist` table and
         * seed it from existing `tracks.is_blacklisted = 1` rows. The
         * `is_blacklisted` column is NOT yet dropped (column drop happens
         * in v19->v20 once all read paths have been removed in Phase 3) —
         * this migration is purely additive to keep rollback-on-failure safe.
         *
         * v18 schema confirmed via core/data/schemas/.../18.json:
         *   - canonical_artist TEXT NOT NULL
         *   - canonical_title  TEXT NOT NULL
         *   - spotify_uri      TEXT (nullable)
         *   - youtube_id       TEXT (nullable)
         *   - date_added       INTEGER NOT NULL
         *   - is_blacklisted   INTEGER NOT NULL DEFAULT 0
         *
         * The seed query uses raw SQL string concat over canonical_artist +
         * canonical_title to derive the blocklist key. The runtime path uses
         * BlocklistKey.fromStoredCanonicals() which produces an identical
         * shape, ensuring the integrity worker can match these rows later.
         */
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS track_blocklist (
                        canonical_key TEXT NOT NULL PRIMARY KEY,
                        artist        TEXT NOT NULL,
                        title         TEXT NOT NULL,
                        spotify_uri   TEXT,
                        youtube_id    TEXT,
                        blocked_at    INTEGER NOT NULL,
                        blocked_from  TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_track_blocklist_spotify_uri ON track_blocklist(spotify_uri)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_track_blocklist_youtube_id ON track_blocklist(youtube_id)"
                )

                db.execSQL(
                    """
                    INSERT OR IGNORE INTO track_blocklist
                        (canonical_key, artist, title, spotify_uri, youtube_id, blocked_at, blocked_from)
                    SELECT
                        canonical_artist || '|' || canonical_title AS canonical_key,
                        artist,
                        title,
                        spotify_uri,
                        youtube_id,
                        CASE WHEN date_added > 0 THEN date_added ELSE strftime('%s','now') * 1000 END,
                        'MIGRATION_V19'
                    FROM tracks
                    WHERE is_blacklisted = 1
                    """.trimIndent()
                )
            }
        }

        /**
         * v19 -> v20: drop the now-unused `is_blacklisted` column from
         * tracks. The source of truth moved to `track_blocklist` in v19;
         * after Phase 2 wired the chokepoints and Phase 3 made
         * `BlocklistGuard.block` hard-delete the tracks row, no Kotlin
         * code reads or writes the flag anymore.
         *
         * SQLite's column drop only landed in 3.35 (Android 12+ / API 31)
         * and Room's schema validator wants exact DDL, so we use the
         * recreate-table dance. The CREATE TABLE statement below is the
         * verbatim createSql from core/data/schemas/.../20.json — DO NOT
         * hand-edit. Likewise the index list below mirrors 20.json's
         * indices array exactly.
         */
        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Defensively disable FK enforcement during the dance
                // (no FK targets `tracks.id` directly today, but the
                // pragma is cheap insurance against a future FK addition
                // running during the recreate).
                db.execSQL("PRAGMA foreign_keys=OFF")

                db.execSQL("ALTER TABLE tracks RENAME TO tracks_v19")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `tracks` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`artist` TEXT NOT NULL, " +
                        "`album` TEXT NOT NULL, " +
                        "`duration_ms` INTEGER NOT NULL, " +
                        "`file_path` TEXT, " +
                        "`file_format` TEXT NOT NULL, " +
                        "`quality_kbps` INTEGER NOT NULL, " +
                        "`file_size_bytes` INTEGER NOT NULL, " +
                        "`source` TEXT NOT NULL, " +
                        "`spotify_uri` TEXT, " +
                        "`youtube_id` TEXT, " +
                        "`album_art_url` TEXT, " +
                        "`album_art_path` TEXT, " +
                        "`date_added` INTEGER NOT NULL, " +
                        "`last_played` INTEGER, " +
                        "`play_count` INTEGER NOT NULL, " +
                        "`is_downloaded` INTEGER NOT NULL, " +
                        "`canonical_title` TEXT NOT NULL, " +
                        "`canonical_artist` TEXT NOT NULL, " +
                        "`match_confidence` REAL NOT NULL, " +
                        "`match_dismissed` INTEGER NOT NULL, " +
                        "`match_flagged` INTEGER NOT NULL DEFAULT 0, " +
                        "`isrc` TEXT, " +
                        "`explicit` INTEGER, " +
                        "`music_video_type` TEXT, " +
                        "`yt_canonical_video_id` TEXT, " +
                        "`bits_per_sample` INTEGER, " +
                        "`sample_rate_hz` INTEGER, " +
                        "`spotify_saved_at` INTEGER, " +
                        "`ytmusic_saved_at` INTEGER, " +
                        "`stash_liked_at` INTEGER" +
                        ")"
                )

                // Copy every column EXCEPT is_blacklisted. Enumerated
                // explicitly to avoid SELECT * pulling the dropped column.
                db.execSQL(
                    """
                    INSERT INTO tracks (
                        id, title, artist, album, duration_ms, file_path, file_format,
                        quality_kbps, file_size_bytes, source, spotify_uri, youtube_id,
                        album_art_url, album_art_path, date_added, last_played, play_count,
                        is_downloaded, canonical_title, canonical_artist, match_confidence,
                        match_dismissed, match_flagged, isrc, explicit, music_video_type,
                        yt_canonical_video_id, bits_per_sample, sample_rate_hz,
                        spotify_saved_at, ytmusic_saved_at, stash_liked_at
                    )
                    SELECT
                        id, title, artist, album, duration_ms, file_path, file_format,
                        quality_kbps, file_size_bytes, source, spotify_uri, youtube_id,
                        album_art_url, album_art_path, date_added, last_played, play_count,
                        is_downloaded, canonical_title, canonical_artist, match_confidence,
                        match_dismissed, match_flagged, isrc, explicit, music_video_type,
                        yt_canonical_video_id, bits_per_sample, sample_rate_hz,
                        spotify_saved_at, ytmusic_saved_at, stash_liked_at
                    FROM tracks_v19
                    """.trimIndent()
                )

                db.execSQL("DROP TABLE tracks_v19")

                // Re-create every index from 20.json#indices. Names must
                // match exactly or runMigrationsAndValidate will fail.
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_tracks_spotify_uri` ON `tracks` (`spotify_uri`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_tracks_youtube_id` ON `tracks` (`youtube_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_tracks_artist` ON `tracks` (`artist`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_tracks_album` ON `tracks` (`album`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_tracks_date_added` ON `tracks` (`date_added`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_tracks_last_played` ON `tracks` (`last_played`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_tracks_play_count` ON `tracks` (`play_count`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_tracks_title_artist` ON `tracks` (`title`, `artist`)")

                db.execSQL("PRAGMA foreign_keys=ON")
            }
        }

        /**
         * v20 -> v21: Discover Mix tuning (v0.9.16).
         *
         * Purely additive — no recreate-table dance:
         * 1. Four new track columns for Last.fm enrichment (mbid,
         *    lastfm_user_playcount, lastfm_listeners, lastfm_user_loved).
         *    Populated by TrackInfoEnrichmentWorker; nullable so
         *    pre-enrichment rows stay valid.
         * 2. seed_strategy on stash_mix_recipes — selects the
         *    discovery seed source (ARTIST_SIMILAR / TAG_GRAPH /
         *    TRACK_SIMILAR / NONE). Defaults to ARTIST_SIMILAR which
         *    matches pre-v0.9.16 behavior so existing recipes are
         *    behavior-preserving.
         * 3. New track_skip_events table — captures skip events
         *    separately from listening_events to preserve the
         *    "every listening_event is a real listen" invariant
         *    that the auto-save scrobbler depends on.
         */
        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Track-level columns for Last.fm enrichment.
                db.execSQL("ALTER TABLE tracks ADD COLUMN mbid TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE tracks ADD COLUMN lastfm_user_playcount INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE tracks ADD COLUMN lastfm_listeners INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE tracks ADD COLUMN lastfm_user_loved INTEGER NOT NULL DEFAULT 0")

                // 2. seed_strategy on stash_mix_recipes.
                db.execSQL(
                    "ALTER TABLE stash_mix_recipes ADD COLUMN seed_strategy TEXT NOT NULL DEFAULT 'ARTIST_SIMILAR'"
                )

                // 3. New track_skip_events table.
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS track_skip_events (
                        id          INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        track_id    INTEGER NOT NULL,
                        skipped_at  INTEGER NOT NULL,
                        position_ms INTEGER NOT NULL,
                        FOREIGN KEY(track_id) REFERENCES tracks(id) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_track_skip_events_track_id ON track_skip_events(track_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_track_skip_events_skipped_at ON track_skip_events(skipped_at)")
            }
        }

        /**
         * v21 -> v22 (v0.9.17): introduces DownloadStatus.WAITING_FOR_LOSSLESS.
         *
         * The `download_queue.status` column is TEXT storing the enum
         * `.name`, so the new value parses without an ALTER TABLE — no
         * DDL change is required. This migration is intentionally a
         * no-op on disk; its only job is to advance the schema version
         * so Room is happy that the new enum vocabulary is "expected".
         */
        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // No-op DDL: TEXT columns accept new enum names natively.
            }
        }

        /**
         * v0.9.23 — track which playlist_tracks rows were added by the user
         * (vs. by a sync run). Drives REFRESH-mode survival so a user's
         * manual additions to an imported Spotify/YT Music playlist persist
         * across re-syncs. See issue #42.
         *
         * Default 0 (FALSE) on existing rows is correct: every pre-fix row
         * was either sync-added (CUSTOM playlists never go through REFRESH
         * so the flag is moot for them) or added via the existing
         * MusicRepositoryImpl.addTrackToPlaylist path which only targeted
         * CUSTOM playlists — those don't hit clearPlaylistTracks anyway.
         */
        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE playlist_tracks " +
                        "ADD COLUMN locally_added INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        /**
         * v23 → v24: per-track loudness metadata for BS.1770 normalization.
         *
         * Three nullable columns: `loudness_lufs` (integrated LUFS, null = not
         * measured, NaN = measurement attempted-and-failed sentinel),
         * `true_peak_dbfs` (sample-peak in dBFS, negative),
         * `loudness_measured_at` (epoch-ms timestamp of the measurement
         * attempt; usable for stale-measurement detection if the algorithm
         * ever changes and for the weekly NaN-resurrection query).
         */
        val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN loudness_lufs REAL")
                db.execSQL("ALTER TABLE tracks ADD COLUMN true_peak_dbfs REAL")
                db.execSQL("ALTER TABLE tracks ADD COLUMN loudness_measured_at INTEGER")
            }
        }

        /**
         * v24 → v25: per-track `album_artist` so the Library Albums query
         * can group by (album, album_artist) instead of album alone. Without
         * this, two distinct albums with the same title — e.g. "Singles" by
         * Usher and "Singles" by Drake — collide into one card with mixed
         * track lists and bleeding cover art. Multi-artist collab albums
         * (Drake & 21 Savage's "Her Loss") still group cleanly because all
         * tracks share the same album_artist string even though per-track
         * artist credits vary.
         *
         * NOT NULL default '' so existing rows survive the ALTER. The
         * v0.9.26 startup backfill in [com.stash.app.StashApplication]
         * fills the column from the file's path-encoded artist folder.
         */
        val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN album_artist TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * v25 → v26: per-track streamability metadata.
         *
         * `is_streamable` is the cached result of an `AvailabilityCheckWorker`
         * lookup against Kennyy's Qobuz proxy. `is_streamable_checked_at` is the
         * timestamp of that lookup (NULL = never checked, so the worker can drain
         * the un-checked rows on first run).
         *
         * Both columns are additive; existing rows survive untouched with their
         * default values, and the `AvailabilityCheckWorker` fills them in over
         * the next few minutes after first launch on v0.9.27.
         */
        val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN is_streamable INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE tracks ADD COLUMN is_streamable_checked_at INTEGER")
            }
        }

        /**
         * v26 → v27 (v0.9.35): per-track `metadata_embedded_at` for the
         * tag + art embedding backfill. Nullable INTEGER, no default —
         * NULL is the "needs tagging" sentinel; a non-null non-zero
         * value is the success stamp; 0L is the irrecoverable-failure
         * stamp (file missing, ffmpeg error, SAF row). The
         * MetadataBackfillWorker queries `metadata_embedded_at IS NULL`
         * so both success and failure stamps terminate the work item.
         */
        val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN metadata_embedded_at INTEGER")
            }
        }

        /**
         * v27 → v28 (v0.9.36): per-track `lyrics_fetched_at` for the
         * lyrics-fetch backfill (mirror of v0.9.35's
         * `metadata_embedded_at` sentinel semantics) plus the new
         * `lyrics` table that stores the fetched payload keyed by
         * track id with FK cascade on delete.
         *
         * Sentinel semantics on `tracks.lyrics_fetched_at`: NULL =
         * never tried; 0L = a fetch tried and produced no hit (LRCLIB
         * miss + YT-Music fallback miss); non-null non-zero = success
         * epoch-millis (a `lyrics` row exists for this track). NULL means
         * the on-open priority fetch (or a re-download) may still retry.
         */
        val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN lyrics_fetched_at INTEGER")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS lyrics (
                      track_id INTEGER NOT NULL PRIMARY KEY,
                      plain_text TEXT,
                      synced_lrc TEXT,
                      instrumental INTEGER NOT NULL DEFAULT 0,
                      language TEXT,
                      source TEXT NOT NULL,
                      source_lyrics_id TEXT,
                      fetched_at INTEGER NOT NULL,
                      FOREIGN KEY(track_id) REFERENCES tracks(id) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_lyrics_track_id ON lyrics(track_id)")
            }
        }

        /**
         * v28 → v29 (v0.9.38 / library-health-phase1): rewrite every
         * legacy `download_queue.failure_type = 'DOWNLOAD_ERROR'` row
         * to `'UNKNOWN'`.
         *
         * Phase 1 of the library-health epic deletes the `DOWNLOAD_ERROR`
         * constant from [com.stash.core.model.download.DownloadFailureType]
         * in favour of a richer failure-type vocabulary
         * (UNKNOWN + classifier-emitted variants). Without this migration
         * the converter's `valueOf(it)` call in
         * [com.stash.core.data.db.converter.Converters.fromFailureType]
         * would crash with `IllegalArgumentException` the first time Room
         * read a legacy `'DOWNLOAD_ERROR'` row. Room guarantees migrations
         * run before any DAO read on the upgraded schema, so once this
         * migration ships the converter only ever sees valid enum names.
         *
         * UPDATE-in-place is safe because `failure_type` is a TEXT column
         * (storing the enum `.name`), so swapping one literal for another
         * needs no DDL.
         */
        val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "UPDATE download_queue SET failure_type = 'UNKNOWN' WHERE failure_type = 'DOWNLOAD_ERROR'"
                )
            }
        }

        val MIGRATION_29_30 = object : Migration(29, 30) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE stash_mix_recipes ADD COLUMN mood_keys_csv TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE stash_mix_recipes ADD COLUMN tag_sample_depth INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** v30 → v31: add lastfm_response_cache for generic Last.fm lookups. */
        val MIGRATION_30_31 = object : Migration(30, 31) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS lastfm_response_cache (
                        cache_key TEXT NOT NULL PRIMARY KEY,
                        json TEXT NOT NULL,
                        fetched_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v31 → v32: add the `spotify_resolution` side-table that caches the
         * outcome of resolving a local track to a Spotify URI (positive /
         * negative / transient), so the antra Spotify-URI resolver doesn't
         * re-search Spotify on every play. Purely additive — keyed by trackId.
         */
        val MIGRATION_31_32 = object : Migration(31, 32) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS spotify_resolution (
                        trackId INTEGER NOT NULL PRIMARY KEY,
                        status TEXT NOT NULL,
                        spotifyUri TEXT,
                        matchedIsrc TEXT,
                        titleSim REAL,
                        durDeltaSec INTEGER,
                        resolvedAtMs INTEGER NOT NULL,
                        expiresAtMs INTEGER NOT NULL,
                        attempts INTEGER NOT NULL DEFAULT 1
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v32 → v33: add nullable `streaming_mode` to sync_history so each
         * receipt can show whether the run streamed (Online) or downloaded
         * (Offline). NULL on pre-migration rows — the UI suppresses the
         * label for those since their mode is unknown.
         */
        val MIGRATION_32_33 = object : Migration(32, 33) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sync_history ADD COLUMN streaming_mode INTEGER DEFAULT NULL")
            }
        }

        /**
         * v33 → v34: add `hide_from_home` to playlists so surfaced/synced
         * mixes can be suppressed from the Home rails without disabling sync
         * or deleting them. NOT NULL DEFAULT 0 — existing rows stay visible.
         */
        val MIGRATION_33_34 = object : Migration(33, 34) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN hide_from_home INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * v34 → v35: add the flac_upgrade_queue worklist table for the batch
         * "Upgrade to FLAC" worker (spec 2026-07-22 §3). Purely additive.
         */
        val MIGRATION_34_35 = object : Migration(34, 35) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `flac_upgrade_queue` (
                        `track_id` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `enqueued_at` INTEGER NOT NULL,
                        PRIMARY KEY(`track_id`),
                        FOREIGN KEY(`track_id`) REFERENCES `tracks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_flac_upgrade_queue_status` ON `flac_upgrade_queue` (`status`)"
                )
            }
        }

        /**
         * v35 → v36: add `pinned` to playlists so users can pin favorite
         * playlists to the top of the Library Playlists grid. NOT NULL
         * DEFAULT 0 — existing rows stay unpinned.
         */
        val MIGRATION_35_36 = object : Migration(35, 36) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * v36 → v37: add `listen_submissions`, per-destination scrobble state.
         *
         * Replaces the pattern where each new scrobble destination took its own
         * boolean column plus its own DAO triplet — `scrobbled` for Last.fm, then
         * `yt_scrobbled` for YouTube history. ListenBrainz would have been the
         * third of each; now a destination is a `target` string and needs no
         * schema change.
         *
         * Purely additive. The existing columns are untouched and Last.fm /
         * YouTube history keep using them, so this migration cannot disturb
         * scrobbling that already works. Moving those two onto this table is a
         * separate change, made after the new path has proven itself.
         */
        /**
         * v37 → v38: add `tracks.lastfm_loved_at` so Last.fm joins Spotify and
         * YouTube as a like-mirror destination.
         *
         * Not just deduplication: `track.unlove` destroys data Stash does not own.
         * A user may have loved a track on Last.fm long before installing Stash,
         * and un-hearting it here must not silently delete that. Only a love this
         * column records — one Stash created — is ever un-loved.
         */
        val MIGRATION_37_38 = object : Migration(37, 38) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN lastfm_loved_at INTEGER DEFAULT NULL")
            }
        }

        /**
         * Restore points for "Undo last sync" — a copy of playlist visibility and
         * playlist membership taken before each sync's diff.
         *
         * NO foreign keys on these tables, deliberately: a backup must survive the
         * very deletions it exists to reverse, and `playlist_tracks` cascades from
         * both `playlists` and `tracks`. Referential integrity is re-checked at
         * restore time instead (see SyncUndoDao.restoreMemberships).
         */
        /**
         * One-time cleanup of editorial playlists that were misclassified as
         * personalized "mixes".
         *
         * `isSpotifyMix` used to end in `ownerId == "spotify"`, which cannot tell
         * a Made-For-You mix from an editorial playlist — both are spotify-owned.
         * On a real account that swept in 66 editorial playlists ("Disco Fever",
         * "70s Rock Anthems", "This Is <artist>") out of 130 counted mixes, which
         * is why the Sync tab's mix count bore no relation to what Home showed.
         * The classifier now rejects the editorial id prefix, but rows already
         * written stay forever — nothing prunes Spotify DAILY_MIX rows.
         *
         * SOFT-hide (`is_active = 0`), never a delete: these are reversible in
         * exactly the way [PlaylistDao.reactivateById] intends, downloaded files
         * and track rows are untouched, and a user who actually wants one back
         * loses nothing. Scoped to DAILY_MIX so a playlist the user genuinely
         * SAVED (which syncs as CUSTOM) is never in range.
         */
        val MIGRATION_39_40 = object : Migration(39, 40) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    UPDATE playlists SET is_active = 0
                    WHERE source = 'SPOTIFY'
                      AND type = 'DAILY_MIX'
                      AND is_active = 1
                      AND source_id LIKE '37i9dQZF1D%'
                    """.trimIndent(),
                )
            }
        }

        /**
         * v41 → v42: `playlists` gains nullable `pinned_to_home_at`
         * (epoch-millis the user put the playlist on Home's "Your
         * playlists" rail). NULL = not on Home, so every existing row
         * stays off the rail until the user pins it.
         */
        val MIGRATION_41_42 = object : Migration(41, 42) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN pinned_to_home_at INTEGER")
            }
        }

        /**
         * v42 → v43: every stored YouTube thumbnail that `ArtUrlUpgrader` had
         * rewritten to `sddefault.jpg` becomes `hqdefault.jpg`, on track art and
         * on playlist covers (which are built from track art, `|`-joined for
         * the mosaics). YouTube only generates `sddefault` for some videos —
         * 1 in 12 rows of a real library 404'd when probed on 2026-09-05 —
         * and the loaders draw nothing for a 404: black art at random, on Now
         * Playing, the media notification and every cover. `hqdefault` exists
         * for every video. Other filenames, other hosts and NULLs are untouched;
         * the upgrader writes `hqdefault` from now on. Data-only: the schema at
         * 43 is identical to 42.
         */
        /**
         * v43 -> v44: every stored Last.fm cover is the 300x300 PNG the API
         * advertises. The same hash is served 770 wide, and as a JPEG that is
         * LIGHTER than the 300px PNG (probed over 200 covers of a real library
         * on 2026-09-09: 152 KB -> 91 KB median, for 2.5x the pixels). The
         * upgrader now rewrites them at the parse site, but only for art
         * fetched from here on; a library that already streams thousands of
         * Last.fm-matched tracks would stay soft until each row happened to be
         * re-fetched. This repairs them in place.
         *
         * Blanket-replacing `.png` is scoped by the Last.fm marker in the
         * WHERE, and is safe for the pipe-joined playlist mosaics too: every
         * other art host in the app is extensionless (Spotify, YT Music) or
         * serves .jpg/.webp (ytimg, Qobuz). Verified across 19k tracks and
         * every playlist of a real library — zero non-Last.fm `.png` art URLs.
         *
         * A hash missing the 770 JPEG is caught at fetch time by
         * `LastFmArtFallbackInterceptor`, which walks back down to the PNG and
         * then to this exact 300x300 URL, so no row can render worse than it
         * did before this migration.
         */
        /**
         * v44 -> v45: every stored YouTube thumbnail becomes `maxresdefault`.
         *
         * `hqdefault` (480x360) is not merely small, it is the wrong shape:
         * YouTube pads the 16:9 frame into 4:3, which measured on a real
         * thumbnail is 45 black rows top and bottom — 24% of the square this
         * app crops to. `maxresdefault` is a clean 1280x720 with no bars, and
         * it is never a stock placeholder (150 covers probed 2026-09-10: every
         * hit a real 1280x720 frame, 24 KB at the smallest, no repeats).
         *
         * It is present for 82% of a library's videos and `sddefault` for 89%,
         * which is exactly why MIGRATION_42_43 once forced everything DOWN to
         * `hqdefault` — a 404 draws nothing. `ArtFallbackInterceptor` now walks
         * a miss back down to `sddefault` and then `hqdefault`, so aiming high
         * costs a redirect on the unlucky ones instead of a black tile.
         *
         * Replacing the variant name is safe on the pipe-joined playlist
         * mosaics: the token only appears in i.ytimg.com paths, and the WHERE
         * scopes each UPDATE to rows that contain one.
         */
        /**
         * v45 -> v46: remember downloads the device lost, and let the user ask
         * for them back.
         *
         * Restoring a backup onto a fresh install hands back the whole library
         * with none of the audio, so the integrity sweep resets every
         * downloaded row. Getting the music back then depended on the
         * automatic requeue, which only takes tracks inside a sync-enabled,
         * non-mix playlist — measured on a real 861-track library, that was
         * 36 of them. The rest sat there known and unreachable.
         *
         * `tracks.download_missing_at` records "this was downloaded and the
         * file is gone", set by the sweep and cleared the moment the track is
         * downloaded again. A deliberate delete clears it too, so it never
         * means "discarded". `download_queue.user_requested` marks a row the
         * user asked for by hand; the pickup queries accept it in place of the
         * playlist membership an automatic requeue still requires.
         *
         * Existing rows start unstamped: nothing recorded what was lost before
         * this migration, and inventing it would offer downloads the user may
         * have deleted on purpose.
         */
        val MIGRATION_45_46 = object : Migration(45, 46) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN download_missing_at INTEGER")
                db.execSQL(
                    "ALTER TABLE download_queue ADD COLUMN user_requested INTEGER NOT NULL DEFAULT 0",
                )
            }
        }

        val MIGRATION_44_45 = object : Migration(44, 45) {
            override fun migrate(db: SupportSQLiteDatabase) {
                for (variant in listOf("default", "mqdefault", "hqdefault", "sddefault")) {
                    db.execSQL(
                        "UPDATE tracks SET album_art_url = " +
                            "REPLACE(album_art_url, '/$variant.', '/maxresdefault.') " +
                            "WHERE album_art_url LIKE '%i.ytimg.com/%/$variant.%'",
                    )
                    db.execSQL(
                        "UPDATE playlists SET art_url = " +
                            "REPLACE(art_url, '/$variant.', '/maxresdefault.') " +
                            "WHERE art_url LIKE '%i.ytimg.com/%/$variant.%'",
                    )
                }
            }
        }

        val MIGRATION_43_44 = object : Migration(43, 44) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "UPDATE tracks SET album_art_url = " +
                        "REPLACE(REPLACE(album_art_url, '/i/u/300x300/', '/i/u/770x0/'), '.png', '.jpg') " +
                        "WHERE album_art_url LIKE '%freetls.fastly.net/i/u/300x300/%'",
                )
                db.execSQL(
                    "UPDATE playlists SET art_url = " +
                        "REPLACE(REPLACE(art_url, '/i/u/300x300/', '/i/u/770x0/'), '.png', '.jpg') " +
                        "WHERE art_url LIKE '%freetls.fastly.net/i/u/300x300/%'",
                )
            }
        }

        val MIGRATION_42_43 = object : Migration(42, 43) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "UPDATE tracks SET album_art_url = REPLACE(album_art_url, '/sddefault.', '/hqdefault.') " +
                        "WHERE album_art_url LIKE 'https://i.ytimg.com/%/sddefault.%'",
                )
                db.execSQL(
                    "UPDATE playlists SET art_url = REPLACE(art_url, '/sddefault.', '/hqdefault.') " +
                        "WHERE art_url LIKE '%i.ytimg.com/%/sddefault.%'",
                )
            }
        }

        /**
         * v46 -> v47: `artist_images` cache table for the Library Artists tab.
         *
         * `ArtistImageBackfillWorker` resolves each displayed artist's official
         * photo via the YT Music artists search and stores it here, keyed by
         * the primary artist name ([ArtistImageEntity]). A row with a NULL
         * `image_url` and a non-NULL `attempted_at` is a permanent
         * "unresolvable" sentinel so the worker never re-polls local-only rips.
         *
         * The primary key is COLLATE NOCASE so a case-variant credit collapses
         * onto the same row (one photo per artist, not one per spelling).
         */
        val MIGRATION_46_47 = object : Migration(46, 47) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `artist_images` (
                        `artist_name` TEXT NOT NULL COLLATE NOCASE,
                        `image_url` TEXT,
                        `attempted_at` INTEGER NOT NULL,
                        PRIMARY KEY(`artist_name`)
                    )
                    """.trimIndent(),
                )
            }
        }

        /**
         * v47 -> v48: shared mixes (spec docs/superpowers/specs/2026-09-23-shared-mixes-design.md §5).
         * One row per playlist that this phone shares (OWNER) or follows (FOLLOWER). Additive.
         */
        val MIGRATION_47_48 = object : Migration(47, 48) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `shared_mixes` (
                        `playlist_id` INTEGER NOT NULL,
                        `share_id` TEXT NOT NULL,
                        `role` TEXT NOT NULL,
                        `edit_key` TEXT,
                        `name` TEXT NOT NULL,
                        `version` INTEGER NOT NULL,
                        `content_hash` TEXT NOT NULL,
                        `auto_update` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `shared_by` TEXT,
                        `missing_count` INTEGER NOT NULL,
                        `notice_pending` INTEGER NOT NULL,
                        `last_checked_at` INTEGER,
                        PRIMARY KEY(`playlist_id`),
                        FOREIGN KEY(`playlist_id`) REFERENCES `playlists`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_shared_mixes_share_id` ON `shared_mixes` (`share_id`)")
            }
        }

        /**
         * v40 → v41: un-stamp every loudness measurement that stored the
         * ebur128 gating floor (-70.0 LUFS).
         *
         * LoudnessMeasurer's parser used to first-match `I: ... LUFS` across
         * the WHOLE ffmpeg stderr, and ebur128 prints a progress line per
         * 100ms of audio above the Summary whose first frames always read
         * `I: -70.0 LUFS` — so every track ever measured on device stored
         * exactly -70.0 (true peaks were correct: `Peak:` only occurs in the
         * Summary). 857 of 857 measured rows on the reference device.
         *
         * The parser is fixed alongside this migration; this clears the
         * poisoned rows back to "never measured" (`loudness_measured_at`
         * NULL) so `LoudnessBackfillWorker`'s `tracksNeedingLoudness` query
         * picks them up on the charger. Rows with NULL lufs but a non-NULL
         * stamp are deliberate failure sentinels for broken files — left
         * alone. No real master integrates at or below -69.9 LUFS, so the
         * threshold cannot claw back a legitimate measurement.
         */
        val MIGRATION_40_41 = object : Migration(40, 41) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    UPDATE tracks
                    SET loudness_lufs = NULL,
                        true_peak_dbfs = NULL,
                        loudness_measured_at = NULL
                    WHERE loudness_lufs IS NOT NULL
                      AND loudness_lufs <= -69.9
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_38_39 = object : Migration(38, 39) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_undo_points` (
                        `sync_id` INTEGER NOT NULL,
                        `created_at` INTEGER NOT NULL,
                        `playlist_count` INTEGER NOT NULL,
                        `membership_count` INTEGER NOT NULL,
                        PRIMARY KEY(`sync_id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_undo_playlists` (
                        `sync_id` INTEGER NOT NULL,
                        `playlist_id` INTEGER NOT NULL,
                        `is_active` INTEGER NOT NULL,
                        `sync_enabled` INTEGER NOT NULL,
                        PRIMARY KEY(`sync_id`, `playlist_id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_undo_memberships` (
                        `sync_id` INTEGER NOT NULL,
                        `playlist_id` INTEGER NOT NULL,
                        `track_id` INTEGER NOT NULL,
                        `position` INTEGER NOT NULL,
                        `added_at` INTEGER,
                        `removed_at` INTEGER,
                        `locally_added` INTEGER NOT NULL,
                        PRIMARY KEY(`sync_id`, `playlist_id`, `track_id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_sync_undo_memberships_sync_id` " +
                        "ON `sync_undo_memberships` (`sync_id`)",
                )
            }
        }

        val MIGRATION_36_37 = object : Migration(36, 37) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `listen_submissions` (
                        `event_id` INTEGER NOT NULL,
                        `target` TEXT NOT NULL,
                        `state` TEXT NOT NULL,
                        `attempts` INTEGER NOT NULL,
                        `updated_at` INTEGER NOT NULL,
                        PRIMARY KEY(`event_id`, `target`),
                        FOREIGN KEY(`event_id`) REFERENCES `listening_events`(`id`)
                            ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_listen_submissions_target_state` " +
                        "ON `listen_submissions` (`target`, `state`)",
                )
            }
        }

        /**
         * v48 -> v49: word-synced lyrics. `lyrics.ttml` is the raw Apple-style TTML (source of
         * truth for the syllable renderer; `synced_lrc` is derived from it so every LRC consumer
         * keeps working). `ttml_checked_at` is the upgrade backfill's "asked, Apple has nothing"
         * stamp: NULL = never tried, so the worker terminates instead of re-polling misses.
         * Purely additive.
         */
        val MIGRATION_48_49 = object : Migration(48, 49) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE lyrics ADD COLUMN ttml TEXT")
                db.execSQL("ALTER TABLE lyrics ADD COLUMN ttml_checked_at INTEGER")
            }
        }

        /**
         * v49 -> v50: per-track lyrics sync offset (`lyrics.sync_offset_ms`, signed milliseconds,
         * default 0). Positive delays lyrics, negative shows them earlier. Purely additive.
         */
        val MIGRATION_49_50 = object : Migration(49, 50) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE lyrics ADD COLUMN sync_offset_ms INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * v50 -> v51: `playlists.keep_offline`, the playlist page's Download switch (#474).
         * Default 0, so nothing starts downloading on upgrade.
         *
         * Also clears every mix's sync switch, ONCE. Older releases auto-enabled
         * mixes (#368), so #438 cleared DAILY_MIX sync_enabled on every cold start.
         * Since a44d8c99 that switch is real download consent in Download mode, and
         * the every-launch reset wiped it. A stale flag can only come from an older
         * database, and an old backup passes through this migration when it opens,
         * so clearing here covers the case #438 was guarding.
         *
         * And drops Stash Mixes' own download rows that never started, ONCE. From
         * v0.9.20 until v0.9.37 (2026-05-25) Stash Mixes queued their discoveries
         * for download; for people who later turned Stash Mixes off, only a
         * cold-start cancel of the download worker held those back, and #474
         * removed it. Here, not at startup, so a restored old backup is cleaned
         * too. Narrow on purpose: a single-song tap or "download this playlist"
         * filed the same row shape until 2026-06-29, so only a track discovery
         * brought in counts, and a followed mix with "Download this mix" on keeps
         * its songs (keep_offline, the other download switch, is 0 for everything
         * right after the ALTER above).
         */
        val MIGRATION_50_51 = object : Migration(50, 51) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN keep_offline INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE playlists SET sync_enabled = 0 WHERE type = 'DAILY_MIX'")
                db.execSQL(
                    """
                    DELETE FROM download_queue
                    WHERE sync_id IS NULL
                      AND user_requested = 0
                      AND status IN ('PENDING', 'FAILED', 'WAITING_FOR_LOSSLESS')
                      AND created_at < 1779753600000
                      AND track_id IN (SELECT track_id FROM discovery_queue WHERE track_id IS NOT NULL)
                      AND track_id NOT IN (
                          SELECT pt.track_id FROM playlist_tracks pt
                          INNER JOIN playlists p ON p.id = pt.playlist_id
                          WHERE pt.removed_at IS NULL
                            AND p.is_active = 1
                            AND p.sync_enabled = 1
                            AND p.source_id LIKE 'share:%'
                      )
                    """.trimIndent(),
                )
            }
        }

        /**
         * v51 -> v52: `tracks.match_picked_at`, set when the user picks a
         * track's audio in Failed Matches (#531). NULL on every existing row.
         */
        val MIGRATION_51_52 = object : Migration(51, 52) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN match_picked_at INTEGER")
            }
        }

        /**
        * v52 → v53: adds `tracks.flac_no_match_at`, the last time a FLAC-upgrade lookup
        * found no lossless match for the track.
        *
        * Nullable with no default, so existing rows start as "never came back empty"
        * and stay eligible for the next sweep. Nothing to backfill: the old
        * `flac_upgrade_queue` rows that held per-track results were wiped by every
        * batch, so there is no earlier history to recover. Tracks stamp themselves as
        * sweeps find misses.
        */
        val MIGRATION_52_53 = object : Migration(52, 53) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN flac_no_match_at INTEGER")
            }
        }

        /**
         * v53 → v54: adds `listening_events.origin_device`, the device a play came
         * from when it wasn't played on this phone (link-sync spec §7.2: a Stash on
         * the web library file or send, later the mirror). Nullable, no default:
         * every existing row is this phone's own play.
         */
        val MIGRATION_53_54 = object : Migration(53, 54) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE listening_events ADD COLUMN origin_device TEXT")
            }
        }

        /**
         * v54 -> v55: an index on `tracks (canonical_title, canonical_artist)`, the
         * pair every lookup of a song by its words filters on (the sync's diff,
         * Search downloads, likes, hand-offs, discovery). Without it each lookup
         * scanned the whole table, inside the sync's write transactions, on
         * libraries of ~19k rows. Not unique: one key holds every version of a
         * song, and rows that already share a key must keep existing.
         *
         * Index only; no row changes. Rows that a stricter rule wrote before v55
         * get the one loose rule's values from CanonicalRecomputeWorker after the
         * app starts (Kotlin, in batches): SQL here can't run that rule.
         */
        val MIGRATION_54_55 = object : Migration(54, 55) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_tracks_canonical_title_canonical_artist` " +
                        "ON `tracks` (`canonical_title`, `canonical_artist`)",
                )
            }
        }

        /**
         * v55 -> v56 adds `tidal_match_cache` (since v80 `addon_refs`, [MIGRATION_79_80]):
         * what the shared Tidal relay answered per song, so plays, syncs and upgrade sweeps stop
         * re-asking it. A new, empty table; no existing row changes.
         */
        val MIGRATION_55_56 = object : Migration(55, 56) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `tidal_match_cache` (" +
                        "`key` TEXT NOT NULL, `tidal_id` TEXT, `title` TEXT NOT NULL, " +
                        "`artist` TEXT NOT NULL, `artwork` TEXT, `confidence` REAL NOT NULL, " +
                        "`searched_at` INTEGER NOT NULL, `lossless_miss_at` INTEGER, " +
                        "`aac_miss_at` INTEGER, PRIMARY KEY(`key`))",
                )
            }
        }

        /**
         * v56 -> v57: All Songs, Library's "On this device" chip. `scan_folders` (the SAF trees the
         * user picked) and `scanned_songs` (what the scanner found in them, deleted with their
         * folder). Both live apart from `tracks`: nothing here is a library song.
         *
         * From master's v56 this only adds the two tables. It also converges the All Songs PR's
         * debug builds (the `.debug` app only; never released), which numbered these tables 55
         * and 56 before master shipped its own v55 and v56:
         *  - its first debug v55 (scan tables without `last_modified`, no tracks index) arrives
         *    here through master's 55 -> 56;
         *  - its debug v56 had the scan tables but not master's `tidal_match_cache`.
         * So it creates master's index and table when they're missing, then drops and recreates
         * the two scan tables. They are a cache of what is on disk; the next scan refills them,
         * so dropping loses nothing but those debug builds' folder list.
         */
        val MIGRATION_56_57 = object : Migration(56, 57) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_tracks_canonical_title_canonical_artist` " +
                        "ON `tracks` (`canonical_title`, `canonical_artist`)",
                )
                createTidalMatchCacheIfMissing(db)
                // Child first: scanned_songs holds the FK onto scan_folders.
                db.execSQL("DROP TABLE IF EXISTS `scanned_songs`")
                db.execSQL("DROP TABLE IF EXISTS `scan_folders`")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `scan_folders` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`tree_uri` TEXT NOT NULL, " +
                        "`display_name` TEXT NOT NULL, " +
                        "`added_at` INTEGER NOT NULL)",
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_scan_folders_tree_uri` ON `scan_folders` (`tree_uri`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `scanned_songs` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`folder_id` INTEGER NOT NULL, " +
                        "`uri` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`artist` TEXT NOT NULL, " +
                        "`album` TEXT NOT NULL, " +
                        "`duration_ms` INTEGER NOT NULL, " +
                        "`file_format` TEXT NOT NULL, " +
                        "`file_size_bytes` INTEGER NOT NULL, " +
                        "`last_modified` INTEGER NOT NULL, " +
                        "`date_added` INTEGER NOT NULL, " +
                        "FOREIGN KEY(`folder_id`) REFERENCES `scan_folders`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_scanned_songs_uri` ON `scanned_songs` (`uri`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_scanned_songs_folder_id` ON `scanned_songs` (`folder_id`)")
            }
        }

        /**
         * v57 -> v58: `scanned_songs.album_art_path`, the file name of a scanned song's embedded
         * cover. NULL on every existing row ("not looked at yet"): the next scan fills it in, so
         * nothing is backfilled here.
         *
         * Also converges the All Songs PR's debug v57 (the `.debug` app only), which already had
         * this column but not master's `tidal_match_cache`: the column is added only when it's
         * missing and the table only when it's absent, so that build's folders and songs stay.
         */
        val MIGRATION_57_58 = object : Migration(57, 58) {
            override fun migrate(db: SupportSQLiteDatabase) {
                createTidalMatchCacheIfMissing(db)
                if (!db.hasColumn("scanned_songs", "album_art_path")) {
                    db.execSQL("ALTER TABLE `scanned_songs` ADD COLUMN `album_art_path` TEXT")
                }
            }
        }

        /**
         * v58 -> v59: listening history learns when, in the listener's own day, each listen
         * happened, and how long it really played (History, Top songs, Stats, Your Year).
         *
         *  - `local_day`: days since 1970-01-01 in the phone's zone at listen time;
         *  - `local_minute`: 0..1439 in that zone;
         *  - `listened_ms`: real playing time, NULL = unknown;
         *  - one index over (`local_day`, `track_id`, `started_at`, `listened_ms`, `local_minute`):
         *    day-range reads grouped by song or day, answered from the index alone.
         *
         * Plain column adds, no table rebuild: every existing listen keeps its id, its scrobble
         * flags and its unsent ListenBrainz submissions (which hang off the id). Existing rows get
         * NULL; ListeningDayBackfill stamps their day and minute in Kotlin at the next start (it
         * needs the phone's time zone, which SQL can't do correctly after travel). Their
         * listening time stays unknown for good.
         */
        val MIGRATION_58_59 = object : Migration(58, 59) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `listening_events` ADD COLUMN `local_day` INTEGER")
                db.execSQL("ALTER TABLE `listening_events` ADD COLUMN `local_minute` INTEGER")
                db.execSQL("ALTER TABLE `listening_events` ADD COLUMN `listened_ms` INTEGER")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_listening_events_local_day_track_id_started_at_listened_ms_local_minute` " +
                        "ON `listening_events` (`local_day`, `track_id`, `started_at`, `listened_ms`, `local_minute`)",
                )
            }
        }

        /**
         * v59 -> v60: `artist_genres`, the Last.fm genres of every artist in listening history,
         * behind Top genres in "Your listening". ArtistGenreWorker fills it; see
         * [ArtistGenreEntity] for the columns and the retry rules.
         *
         * A new, empty cache table: nothing existing is touched. The primary key is COLLATE NOCASE
         * like `artist_images`, so case variants of a credit share one row.
         */
        val MIGRATION_59_60 = object : Migration(59, 60) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `artist_genres` (
                        `artist_name` TEXT NOT NULL COLLATE NOCASE,
                        `genres` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `fetched_at` INTEGER NOT NULL,
                        PRIMARY KEY(`artist_name`)
                    )
                    """.trimIndent(),
                )
            }
        }

        /**
         * v60 -> v61: cloud storage libraries (spec 2026-10-19-cloud-storage-design.md; Dropbox and
         * OneDrive).
         *  - `tracks.cloud_uri`: a CLOUD song's `stash-cloud://` stream address. Plain column add;
         *    every existing row gets NULL (no existing song is a cloud song).
         *  - `cloud_accounts`, `cloud_folders`, `cloud_items`: new, empty tables. Tokens are not
         *    here; they live in the encrypted token store.
         * The `source` column is TEXT, so the new `MusicSource.CLOUD` value needs nothing.
         */
        val MIGRATION_60_61 = object : Migration(60, 61) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `tracks` ADD COLUMN `cloud_uri` TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `cloud_accounts` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `provider` TEXT NOT NULL, " +
                        "`remote_id` TEXT NOT NULL, `display_name` TEXT NOT NULL, `email` TEXT, " +
                        "`connected_at` INTEGER NOT NULL)",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_cloud_accounts_provider_remote_id` " +
                        "ON `cloud_accounts` (`provider`, `remote_id`)",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `cloud_folders` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `account_id` INTEGER NOT NULL, " +
                        "`item_id` TEXT NOT NULL, `name` TEXT NOT NULL, `path` TEXT NOT NULL, " +
                        "`added_at` INTEGER NOT NULL, `scan_cursor` TEXT, " +
                        "`cursor_is_delta` INTEGER NOT NULL DEFAULT 0, `full_scan` INTEGER NOT NULL DEFAULT 1, " +
                        "`scan_generation` INTEGER NOT NULL DEFAULT 0, `last_scan_at` INTEGER, " +
                        "`last_scan_status` TEXT, `last_scan_error` TEXT, " +
                        "FOREIGN KEY(`account_id`) REFERENCES `cloud_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_cloud_folders_account_id_item_id` " +
                        "ON `cloud_folders` (`account_id`, `item_id`)",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `cloud_items` (" +
                        "`track_id` INTEGER NOT NULL, `account_id` INTEGER NOT NULL, `folder_id` INTEGER NOT NULL, " +
                        "`item_id` TEXT NOT NULL, `name` TEXT NOT NULL, `relative_path` TEXT NOT NULL, " +
                        "`parent_item_id` TEXT, `c_tag` TEXT, `e_tag` TEXT, `size` INTEGER NOT NULL, " +
                        "`mime_type` TEXT, `seen_generation` INTEGER NOT NULL, `scanned_at` INTEGER NOT NULL, " +
                        "`remote_path` TEXT, PRIMARY KEY(`track_id`), " +
                        "FOREIGN KEY(`track_id`) REFERENCES `tracks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , " +
                        "FOREIGN KEY(`account_id`) REFERENCES `cloud_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , " +
                        "FOREIGN KEY(`folder_id`) REFERENCES `cloud_folders`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_cloud_items_account_id_item_id` " +
                        "ON `cloud_items` (`account_id`, `item_id`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_cloud_items_folder_id_seen_generation` " +
                        "ON `cloud_items` (`folder_id`, `seen_generation`)",
                )
            }
        }

        /**
         * v61 -> v62: Save to Google Drive / Back up my downloads. One new, empty table,
         * `cloud_uploads` (one row per local track on its way to Drive, with its resumable
         * session). Nothing existing changes.
         */
        val MIGRATION_61_62 = object : Migration(61, 62) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `cloud_uploads` (" +
                        "`track_id` INTEGER NOT NULL, `account_id` INTEGER NOT NULL, `state` TEXT NOT NULL, " +
                        "`origin` TEXT NOT NULL, `queued_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, " +
                        "`session_uri` TEXT, `session_size` INTEGER, `session_md5` TEXT, " +
                        "`bytes_sent` INTEGER NOT NULL DEFAULT 0, `drive_file_id` TEXT, " +
                        "`attempts` INTEGER NOT NULL DEFAULT 0, `error` TEXT, PRIMARY KEY(`track_id`), " +
                        "FOREIGN KEY(`track_id`) REFERENCES `tracks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , " +
                        "FOREIGN KEY(`account_id`) REFERENCES `cloud_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_cloud_uploads_account_id` ON `cloud_uploads` (`account_id`)")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_cloud_uploads_state_queued_at` ON `cloud_uploads` (`state`, `queued_at`)",
                )
            }
        }

        /**
         * v62 -> v63: Now Playing's back cover flip. One new, empty cache table,
         * `album_back_covers` (one row per album looked up on the Cover Art Archive). Nothing
         * existing changes.
         */
        val MIGRATION_62_63 = object : Migration(62, 63) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `album_back_covers` (" +
                        "`album_key` TEXT NOT NULL COLLATE NOCASE, `image_url` TEXT, `release_mbid` TEXT, " +
                        "`attempted_at` INTEGER NOT NULL, PRIMARY KEY(`album_key`))",
                )
            }
        }

        /**
         * v63 -> v64: the pages inside an album's cover, beside its back. One nullable column,
         * `album_back_covers.inside_urls`; a v63 row reads as "inside not looked for yet".
         */
        val MIGRATION_63_64 = object : Migration(63, 64) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `album_back_covers` ADD COLUMN `inside_urls` TEXT")
            }
        }

        /**
         * v64 -> v65: Discogs as a second source of backs and inside pages. Two flags,
         * `album_back_covers.back_from_discogs` and `inside_from_discogs` (0 for every v64 row: all
         * of it came from the Cover Art Archive), and `discogs_page`, the discogs.com page the
         * Discogs images come from, which the API terms want linked beside them. A v64 row missing a
         * back or an inside is made due for a lookup again (attempted at the epoch), so Discogs is
         * asked for what the archive lacked now, not once the 30-day miss TTL runs out.
         */
        val MIGRATION_64_65 = object : Migration(64, 65) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE `album_back_covers` SET `attempted_at` = 0 WHERE `image_url` IS NULL OR `inside_urls` = ''")
                db.execSQL("ALTER TABLE `album_back_covers` ADD COLUMN `back_from_discogs` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `album_back_covers` ADD COLUMN `inside_from_discogs` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `album_back_covers` ADD COLUMN `discogs_page` TEXT")
            }
        }

        /**
         * v65 -> v66, data only: the explicit flag Spotify syncs stored is cleared. The web-player
         * parsers every playlist and Liked Songs sync went through never read Spotify's parental
         * advisory, and the model defaulted it to false, so every Spotify song read as clean and the
         * matcher picked clean versions (2026-10-26: 10,548 of 10,548 on the owner's phone). A false
         * can't be told from those, so every one becomes unknown (null), which prefers the explicit
         * original; the next sync writes Spotify's real flag back. A Spotify song's stored YouTube
         * video stays: on the owner's phone 762 of 846 were the owner's own YouTube Music picks.
         */
        val MIGRATION_65_66 = object : Migration(65, 66) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE `tracks` SET `explicit` = NULL WHERE `explicit` = 0")
                db.execSQL("UPDATE `remote_track_snapshots` SET `explicit` = NULL WHERE `explicit` = 0")
            }
        }

        /**
         * v66 -> v67, data only: the albums Last.fm guessed are taken back. From 0.9.120 a song with
         * no album of its own (a mix's, a Last.fm playlist's, a Search play's) got the album
         * `track.getInfo` names, and its album artist. That is Last.fm's most scrobbled release, often
         * a compilation: "Blinding Lights" on "Now 35" by Various Artists, whose page the Now Playing
         * artist tap then opened.
         *
         * A row is cleared when its album AND album artist are exactly the answer Last.fm's cache
         * holds for it (the guess wrote both; the client's key, so the same cleaned names). A row with
         * a file or a cloud copy keeps its album: an album downloaded whole stores its own artist,
         * which Last.fm mostly agrees with, and Recap caches Last.fm's answer for every song it reads.
         * On the owner's phone (2026-10-26) this clears 1,410 rows; checked against the same
         * library's 10-21 copy, 5 of the 7,557 albums it already had go too, each one Last.fm
         * agreed with ("Nude" on "In Rainbows").
         */
        val MIGRATION_66_67 = object : Migration(66, 67) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val guessed = mutableListOf<Long>()
                db.query(
                    "SELECT `id`, `artist`, `title`, `album`, `album_artist` FROM `tracks` " +
                        "WHERE `album` != '' AND `album_artist` != '' " +
                        "AND `file_path` IS NULL AND `cloud_uri` IS NULL",
                ).use { c ->
                    while (c.moveToNext()) {
                        val key = lastFmCacheKey(
                            mapOf(
                                "method" to "track.getInfo",
                                "artist" to LastFmLookupRules.cleanArtist(c.getString(1)),
                                "track" to LastFmLookupRules.cleanTitle(c.getString(2)),
                                "autocorrect" to "1",
                            ),
                        )
                        val json = db.query(
                            "SELECT `json` FROM `lastfm_response_cache` WHERE `cache_key` = ?",
                            arrayOf<Any?>(key),
                        ).use { if (it.moveToFirst()) it.getString(0) else null } ?: continue
                        val info = runCatching { LastFmTrackInfo.parse(Json.parseToJsonElement(json)) }
                            .getOrNull() ?: continue
                        if (info.albumTitle == c.getString(3) && info.albumArtist == c.getString(4)) {
                            guessed += c.getLong(0)
                        }
                    }
                }
                guessed.chunked(500).forEach { ids ->
                    db.execSQL(
                        "UPDATE `tracks` SET `album` = '', `album_artist` = '' " +
                            "WHERE `id` IN (${ids.joinToString(",")})",
                    )
                }
            }
        }

        /**
         * v67 -> v68: Your record's imported plays (a Spotify data export), one new, empty table, `record_plays`, keyed by the
         * play's id (no other index: every read is by id or a whole pass). Kept apart from `listening_events` on purpose: these
         * plays are never scrobbled, mirrored or exported as this phone's own. Nothing existing changes.
         */
        val MIGRATION_67_68 = object : Migration(67, 68) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `record_plays` (" +
                        "`id` TEXT NOT NULL, `t` TEXT NOT NULL, `a` TEXT NOT NULL, `al` TEXT, `sid` TEXT, " +
                        "`s` INTEGER NOT NULL, `ms` INTEGER NOT NULL, `f` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
            }
        }

        /**
         * v68 -> v69: Your record's lengths pass keeps the songs it couldn't time (`record_lengths`, keyed by song key): Last.fm
         * had no length for them, or their ask kept failing, and when. Empty to begin with; nothing else changes.
         */
        val MIGRATION_68_69 = object : Migration(68, 69) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `record_lengths` (" +
                        "`key` TEXT NOT NULL, `kind` INTEGER NOT NULL, `at` INTEGER NOT NULL, PRIMARY KEY(`key`))",
                )
            }
        }

        /**
         * v69 -> v70: Your record's songs hidden on Spotify (`record_hidden`, keyed by song key), from a Spotify export's
         * YourLibrary.json. Empty to begin with; nothing else changes.
         */
        val MIGRATION_69_70 = object : Migration(69, 70) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `record_hidden` (" +
                        "`key` TEXT NOT NULL, `t` TEXT NOT NULL, `a` TEXT NOT NULL, PRIMARY KEY(`key`))",
                )
            }
        }

        /**
         * v70 -> v71: Your record's taste (phase 5b). The taste's songs (`record_taste_songs`, by song key, with an index on the
         * folded primary artist), its one row (`record_taste`: version, when, and the rest as JSON), the songs put back into mixes
         * (`record_taste_keep`), and an index on `record_plays(s)` for the reads by time. All empty: the taste is worked out by the
         * app once it runs. And `record_hidden`'s keys worked out again from the stored `t` and `a`: v70 keyed them with Kotlin's
         * Unicode `IGNORE_CASE` and ICU's `\d`, and the song key now spells out JavaScript's ASCII-only classes, so a key that
         * differs moves to its new one (two that become one keep the first written, rowid order).
         */
        val MIGRATION_70_71 = object : Migration(70, 71) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `record_taste_songs` (`key` TEXT NOT NULL, `rank` INTEGER NOT NULL, " +
                        "`title` TEXT NOT NULL, `artist` TEXT NOT NULL, `album` TEXT, `sid` TEXT, `artist_key` TEXT NOT NULL, " +
                        "`starts` INTEGER NOT NULL, `plays` INTEGER NOT NULL, `full` INTEGER NOT NULL, `chosen` INTEGER NOT NULL, " +
                        "`skips` INTEGER NOT NULL, `years` INTEGER NOT NULL, `listened_ms` INTEGER NOT NULL, `first` INTEGER NOT NULL, " +
                        "`last` INTEGER NOT NULL, `peak` INTEGER NOT NULL, `peak_at` INTEGER NOT NULL, `weight` REAL NOT NULL, " +
                        "`depth` REAL NOT NULL, `avoid` INTEGER NOT NULL, PRIMARY KEY(`key`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_record_taste_songs_artist_key` ON `record_taste_songs` (`artist_key`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `record_taste` (`id` INTEGER NOT NULL, `v` INTEGER NOT NULL, " +
                        "`computed_at` INTEGER NOT NULL, `body` TEXT NOT NULL, PRIMARY KEY(`id`))",
                )
                db.execSQL("CREATE TABLE IF NOT EXISTS `record_taste_keep` (`key` TEXT NOT NULL, `at` INTEGER NOT NULL, PRIMARY KEY(`key`))")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_record_plays_s` ON `record_plays` (`s`)")
                rekeyHidden(db)
            }
        }

        /**
         * v71 -> v72: `playlists.user_hidden`, a playlist taken out of the library from its
         * account's page (the Sync tab overhaul). 0 for every row: nothing was hidden before.
         */
        val MIGRATION_71_72 = object : Migration(71, 72) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN user_hidden INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * `playlists.stack_songs`: stacking moves from one setting per account to a switch per
         * mix. Off here for everyone; the first sync after it turns it on for the mixes an
         * account that was accumulating already had (DiffWorker, once), so nobody's collected
         * mix shrinks back to this week's.
         */
        val MIGRATION_72_73 = object : Migration(72, 73) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE playlists ADD COLUMN stack_songs INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** SoundCloud recording identity; old rows remain unlinked and keep their audio and ordering. */
        val MIGRATION_74_75 = object : Migration(74, 75) {
            override fun migrate(db: SupportSQLiteDatabase) {
                for (table in listOf("tracks", "remote_track_snapshots")) {
                    db.execSQL("ALTER TABLE `$table` ADD COLUMN `soundcloud_id` TEXT")
                    db.execSQL("ALTER TABLE `$table` ADD COLUMN `soundcloud_permalink` TEXT")
                    db.execSQL("ALTER TABLE `$table` ADD COLUMN `soundcloud_preview` INTEGER NOT NULL DEFAULT 0")
                }
                db.execSQL("CREATE UNIQUE INDEX `index_tracks_soundcloud_id` ON `tracks` (`soundcloud_id`)")
                db.execSQL("ALTER TABLE `remote_playlist_snapshots` ADD COLUMN `soundcloud_connection_id` TEXT")
            }
        }

        /**
         * v75 -> v76: duplicates (plan 2026-11-01 §2, steps 4-5). Three new tables, all empty, and
         * nothing else changes: `track_aliases` (the ids a merge takes away, pointing at the row
         * that stays, so a sync or a like never makes the merged row again), `track_merge_log`
         * (one line per row the cleanup or a Merge took out) and `duplicate_dismissals` ("Not a
         * duplicate"). The merging itself runs after the migration, in
         * [com.stash.core.data.library.duplicates.DuplicateCleanup]: SQL can't run the same-song
         * rule.
         */
        val MIGRATION_75_76 = object : Migration(75, 76) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `track_aliases` (`kind` TEXT NOT NULL, `value` TEXT NOT NULL, " +
                        "`track_id` INTEGER NOT NULL, `created_at` INTEGER NOT NULL, PRIMARY KEY(`kind`, `value`), " +
                        "FOREIGN KEY(`track_id`) REFERENCES `tracks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_track_aliases_track_id` ON `track_aliases` (`track_id`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `track_merge_log` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`at` INTEGER NOT NULL, `reason` TEXT NOT NULL, `kept_track_id` INTEGER, " +
                        "`removed_track_id` INTEGER NOT NULL, `title` TEXT NOT NULL, `artist` TEXT NOT NULL, " +
                        "`detail` TEXT NOT NULL)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_track_merge_log_at` ON `track_merge_log` (`at`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `duplicate_dismissals` (`track_a` INTEGER NOT NULL, " +
                        "`track_b` INTEGER NOT NULL, `dismissed_at` INTEGER NOT NULL, PRIMARY KEY(`track_a`, `track_b`), " +
                        "FOREIGN KEY(`track_a`) REFERENCES `tracks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , " +
                        "FOREIGN KEY(`track_b`) REFERENCES `tracks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_duplicate_dismissals_track_b` ON `duplicate_dismissals` (`track_b`)")
            }
        }

        /**
         * v76 -> v77, data only: rebuilds the `tracks_fts` search index from `tracks` (#838). A full
         * re-index, not a check, whatever state the index is in: every row is read again, measured
         * at about 1.8 s per 72k tracks on a desktop (expect longer on a phone). It runs once.
         *
         * Why it's needed: `tracks_fts` is an external-content FTS4 table kept in step by Room's
         * `room_fts_content_sync_*` triggers on `tracks`, and Room drops those triggers for the whole
         * migration chain (`onPreMigrate` -> `dropFtsSyncTriggers`) and only puts them back after.
         * So 66 -> 67, which cleared `album` on ~1,400 rows of the owner's library, left those rows'
         * old album words in the index: search still found the songs by albums they no longer had.
         * Android 15's SQLite (3.44+) is the first whose `PRAGMA integrity_check` looks inside FTS
         * tables; it reports "malformed inverted index for FTS4 table main.tracks_fts", and backup
         * export refused to run. A backup made before 77 is repaired on import by
         * [DatabaseBackupManager.verifyDatabaseIntegrity] (`repairSearchIndex`), because that check
         * runs before this chain does.
         */
        val MIGRATION_76_77 = object : Migration(76, 77) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("INSERT INTO tracks_fts(tracks_fts) VALUES('rebuild')")
            }
        }

        /**
         * v77 -> v78: who uploaded and who made a Spicy Lyrics sync (#837), shown under the lyrics
         * as its attribution. Four nullable `lyrics` columns, so every existing row reads as "no
         * credits" and nothing is backfilled.
         *
         * Each column is added only when it's missing: the PR's first build used these same four
         * columns at v77, and a phone that ran it is already at 77 with them. That 77 never ran
         * #838's `tracks_fts` rebuild ([MIGRATION_76_77]), so such a phone gets it here instead.
         */
        val MIGRATION_77_78 = object : Migration(77, 78) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Frozen here, not shared with the entity: a later rename must not change what 78 adds.
                val columns = listOf("credit_uploader_name", "credit_uploader_url", "credit_maker_name", "credit_maker_url")
                val fromPrBuild = columns.any { db.hasColumn("lyrics", it) }
                for (column in columns) {
                    if (!db.hasColumn("lyrics", column)) {
                        db.execSQL("ALTER TABLE `lyrics` ADD COLUMN `$column` TEXT")
                    }
                }
                if (fromPrBuild) db.execSQL("INSERT INTO tracks_fts(tracks_fts) VALUES('rebuild')")
            }
        }

        /**
         * v78 -> v79: more than one Spotify account, foundation (plan 2026-11-04 §2.1, §2.3).
         * Additive only, nothing backfilled:
         *  - `playlists.spotify_account` and `remote_playlist_snapshots.spotify_account`, nullable:
         *    which Spotify account owns a row / fetched a snapshot. NULL is the main account, so
         *    every existing row stays the main's, exactly today's behaviour.
         *  - `spotify_accounts`: the EXTRA accounts (the main has no row), empty; one account per
         *    Spotify user id. Their sign-ins live in the encrypted token store, never here.
         */
        val MIGRATION_78_79 = object : Migration(78, 79) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `playlists` ADD COLUMN `spotify_account` TEXT")
                db.execSQL("ALTER TABLE `remote_playlist_snapshots` ADD COLUMN `spotify_account` TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `spotify_accounts` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`user_id` TEXT NOT NULL, `label` TEXT NOT NULL, `added_at` INTEGER NOT NULL, " +
                        "`sync_playlists` INTEGER NOT NULL DEFAULT 1, `sync_liked` INTEGER NOT NULL DEFAULT 1, " +
                        "`sync_albums` INTEGER NOT NULL DEFAULT 1, `sync_mixes` INTEGER NOT NULL DEFAULT 0, " +
                        "`signed_out_at` INTEGER)",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_spotify_accounts_user_id` ON `spotify_accounts` (`user_id`)",
                )
            }
        }

        /**
         * v79 -> v80: add-ons phase 2 (plan 2026-11-09 §5.2). `tidal_match_cache` becomes `addon_refs`,
         * one table of add-on answers keyed by (add-on id, song key), which the Tidal rung's two wires
         * (the legacy relay and the v1 add-on) share. Every row carries over unchanged under the add-on
         * id `tidal`: the `td:<n>` ids, the `aaconly|` miss stamps, the backdated short misses and
         * every timestamp, so a song matched before plays without a new search. The columns mirror
         * [MIGRATION_55_56]'s, renamed (`key` -> `song_key`, `tidal_id` -> `remote_id`,
         * `searched_at` -> `resolved_at`). One way: a rollback is by config, never by reinstalling
         * an older build over v80.
         */
        val MIGRATION_79_80 = object : Migration(79, 80) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `addon_refs` (" +
                        "`addon_id` TEXT NOT NULL, `song_key` TEXT NOT NULL, `remote_id` TEXT, " +
                        "`title` TEXT NOT NULL, `artist` TEXT NOT NULL, `artwork` TEXT, `confidence` REAL NOT NULL, " +
                        "`resolved_at` INTEGER NOT NULL, `lossless_miss_at` INTEGER, `aac_miss_at` INTEGER, " +
                        "PRIMARY KEY(`addon_id`, `song_key`))",
                )
                if (db.hasTable("tidal_match_cache")) {
                    db.execSQL(
                        "INSERT OR IGNORE INTO `addon_refs` (`addon_id`, `song_key`, `remote_id`, `title`, `artist`, " +
                            "`artwork`, `confidence`, `resolved_at`, `lossless_miss_at`, `aac_miss_at`) " +
                            "SELECT 'tidal', `key`, `tidal_id`, `title`, `artist`, `artwork`, `confidence`, " +
                            "`searched_at`, `lossless_miss_at`, `aac_miss_at` FROM `tidal_match_cache`",
                    )
                    db.execSQL("DROP TABLE `tidal_match_cache`")
                }
            }
        }

        /**
         * v80 -> v81: true tuning (spec 2026-11-21). Three columns on `tracks` for each recording's own tuning:
         * its offset from the 440 grid in cents, how sure that reading is, and when it was taken. All NULL to
         * start with, which is "not measured yet": the backfill worker fills them in. Nothing existing changes.
         */
        val MIGRATION_80_81 = object : Migration(80, 81) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN tuning_cents REAL")
                db.execSQL("ALTER TABLE tracks ADD COLUMN tuning_confidence REAL")
                db.execSQL("ALTER TABLE tracks ADD COLUMN tuning_measured_at INTEGER")
            }
        }

        /** v84 -> v85, Shrink my library: `tracks.shrunk_to`, nullable. Nothing has been shrunk yet, so every row keeps NULL. */
        val MIGRATION_84_85 = object : Migration(84, 85) {
            override fun migrate(db: SupportSQLiteDatabase) {
                if (!db.hasColumn("tracks", "shrunk_to")) {
                    db.execSQL("ALTER TABLE `tracks` ADD COLUMN `shrunk_to` TEXT")
                }
            }
        }

        /** v83 -> v84: `lyrics.credit_provider`, nullable; added only when missing. */
        val MIGRATION_83_84 = object : Migration(83, 84) {
            override fun migrate(db: SupportSQLiteDatabase) {
                if (!db.hasColumn("lyrics", "credit_provider")) {
                    db.execSQL("ALTER TABLE `lyrics` ADD COLUMN `credit_provider` TEXT")
                }
            }
        }

        /**
         * v81 -> v82, recommendations v2 (design 2026-12-04): the `artist_family` cache, and four columns on
         * `stash_mix_recipes`. Every existing recipe becomes `algo` 1 (the classic builder), so no mix changes
         * until it is edited. Nothing else is touched.
         */
        val MIGRATION_81_82 = object : Migration(81, 82) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `artist_family` (`artist_key` TEXT NOT NULL, `members_json` TEXT NOT NULL, " +
                        "`found` INTEGER NOT NULL, `fetched_at` INTEGER NOT NULL, PRIMARY KEY(`artist_key`))",
                )
                db.execSQL("ALTER TABLE stash_mix_recipes ADD COLUMN `algo` INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE stash_mix_recipes ADD COLUMN `blend` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE stash_mix_recipes ADD COLUMN `seed_tracks_json` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE stash_mix_recipes ADD COLUMN `senses_json` TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * v82 -> v83, Home's "Your listening" with albums and playlists (owner's option A, 2026-12-10): four
         * nullable columns on `listening_events` saying what each listen was played from (its kind, id, name and
         * an album's artist). Every existing listen keeps NULL, which shows as a song as before. Local only:
         * nothing that syncs or exports listens reads them.
         */
        val MIGRATION_82_83 = object : Migration(82, 83) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `listening_events` ADD COLUMN `played_from_kind` TEXT")
                db.execSQL("ALTER TABLE `listening_events` ADD COLUMN `played_from_id` TEXT")
                db.execSQL("ALTER TABLE `listening_events` ADD COLUMN `played_from_name` TEXT")
                db.execSQL("ALTER TABLE `listening_events` ADD COLUMN `played_from_artist` TEXT")
            }
        }

        /** Edit order tables start empty, so existing playlists retain their native order. */
        val MIGRATION_73_74 = object : Migration(73, 74) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `playlist_order` (`playlist_id` INTEGER NOT NULL, PRIMARY KEY(`playlist_id`), " +
                        "FOREIGN KEY(`playlist_id`) REFERENCES `playlists`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `playlist_order_entries` (`playlist_id` INTEGER NOT NULL, `track_id` INTEGER NOT NULL, " +
                        "`rank` INTEGER NOT NULL, PRIMARY KEY(`playlist_id`, `track_id`), " +
                        "FOREIGN KEY(`playlist_id`) REFERENCES `playlists`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , " +
                        "FOREIGN KEY(`track_id`) REFERENCES `tracks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playlist_order_entries_playlist_id_rank` ON `playlist_order_entries` (`playlist_id`, `rank`)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_order_entries_track_id` ON `playlist_order_entries` (`track_id`)")
            }
        }

        /** `record_hidden` keyed by today's [com.stash.core.model.weblink.SongKey.songKey], the first spelling of each kept. */
        internal fun rekeyHidden(db: SupportSQLiteDatabase) {
            class Row(val key: String, val t: String, val a: String)
            val rows = ArrayList<Row>()
            db.query("SELECT `key`, t, a FROM record_hidden ORDER BY rowid").use { c ->
                while (c.moveToNext()) rows += Row(c.getString(0), c.getString(1), c.getString(2))
            }
            val keyed = rows.map { it to com.stash.core.model.weblink.SongKey.songKey(it.t, it.a) }
            if (keyed.all { (r, k) -> r.key == k }) return
            db.execSQL("DELETE FROM record_hidden")
            val insert = db.compileStatement("INSERT OR IGNORE INTO record_hidden (`key`, t, a) VALUES (?, ?, ?)")
            for ((r, k) in keyed) {
                insert.clearBindings()
                insert.bindString(1, k)
                insert.bindString(2, r.t)
                insert.bindString(3, r.a)
                insert.executeInsert()
            }
        }

        /**
         * Master's v56 `tidal_match_cache`, for the steps above that heal the All Songs PR's debug
         * databases (they skipped master's 55 -> 56). Must stay identical to [MIGRATION_55_56]'s
         * table; the migration tests validate both against the exported schema.
         */
        private fun createTidalMatchCacheIfMissing(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `tidal_match_cache` (" +
                    "`key` TEXT NOT NULL, `tidal_id` TEXT, `title` TEXT NOT NULL, " +
                    "`artist` TEXT NOT NULL, `artwork` TEXT, `confidence` REAL NOT NULL, " +
                    "`searched_at` INTEGER NOT NULL, `lossless_miss_at` INTEGER, " +
                    "`aac_miss_at` INTEGER, PRIMARY KEY(`key`))",
            )
        }

        /** True when [table] exists. */
        private fun SupportSQLiteDatabase.hasTable(table: String): Boolean =
            query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf<Any?>(table)).use { it.moveToFirst() }

        /** True when [table] has a column named [column] (false when the table doesn't exist). */
        private fun SupportSQLiteDatabase.hasColumn(table: String, column: String): Boolean =
            query("PRAGMA table_info(`$table`)").use { c ->
                val name = c.getColumnIndexOrThrow("name")
                var found = false
                while (!found && c.moveToNext()) found = c.getString(name) == column
                found
            }

        /**
         * The complete migration chain, shared by every builder of a
         * [StashDatabase]: the DI singleton in
         * [com.stash.core.data.di.DatabaseModule] AND the throwaway instance
         * DatabaseBackupManager opens over a staged backup file to roll it
         * forward before a library-merge import (#235).
         *
         * Declared `by lazy` so declaration order in this companion stops
         * mattering: the array captures every `MIGRATION_*` on first use,
         * not while the companion is still initializing. When adding
         * `MIGRATION_N_N+1` above, append it here too; DatabaseModule spreads
         * this array, so there is exactly ONE place to forget — and
         * AllMigrationsChainTest fails the build when it falls behind.
         *
         * Search index rule: Room drops `tracks_fts`'s sync triggers while
         * migrations run, so a migration that changes `title`, `artist` or
         * `album`, or inserts or deletes `tracks` rows, must end with
         * `INSERT INTO tracks_fts(tracks_fts) VALUES('rebuild')` (see
         * [MIGRATION_76_77]), or search and Android 15's integrity_check see
         * the old rows. Never write `tracks` with REPLACE, in a migration or a
         * DAO: its implicit delete skips the delete trigger even when the
         * triggers are in place.
         */
        val ALL_MIGRATIONS: Array<Migration> by lazy {
            arrayOf(
                MIGRATION_3_4,
                MIGRATION_4_5,
                MIGRATION_5_6,
                MIGRATION_6_7,
                MIGRATION_7_8,
                MIGRATION_8_9,
                MIGRATION_9_10,
                MIGRATION_10_11,
                MIGRATION_11_12,
                MIGRATION_12_13,
                MIGRATION_13_14,
                MIGRATION_14_15,
                MIGRATION_15_16,
                MIGRATION_16_17,
                MIGRATION_17_18,
                MIGRATION_18_19,
                MIGRATION_19_20,
                MIGRATION_20_21,
                MIGRATION_21_22,
                MIGRATION_22_23,
                MIGRATION_23_24,
                MIGRATION_24_25,
                MIGRATION_25_26,
                MIGRATION_26_27,
                MIGRATION_27_28,
                MIGRATION_28_29,
                MIGRATION_29_30,
                MIGRATION_30_31,
                MIGRATION_31_32,
                MIGRATION_32_33,
                MIGRATION_33_34,
                MIGRATION_34_35,
                MIGRATION_35_36,
                MIGRATION_36_37,
                MIGRATION_37_38,
                MIGRATION_38_39,
                MIGRATION_39_40,
                MIGRATION_40_41,
                MIGRATION_41_42,
                MIGRATION_42_43,
                MIGRATION_43_44,
                MIGRATION_44_45,
                MIGRATION_45_46,
                MIGRATION_46_47,
                MIGRATION_47_48,
                MIGRATION_48_49,
                MIGRATION_49_50,
                MIGRATION_50_51,
                MIGRATION_51_52,
                MIGRATION_52_53,
                MIGRATION_53_54,
                MIGRATION_54_55,
                MIGRATION_55_56,
                MIGRATION_56_57,
                MIGRATION_57_58,
                MIGRATION_58_59,
                MIGRATION_59_60,
                MIGRATION_60_61,
                MIGRATION_61_62,
                MIGRATION_62_63,
                MIGRATION_63_64,
                MIGRATION_64_65,
                MIGRATION_65_66,
                MIGRATION_66_67,
                MIGRATION_67_68,
                MIGRATION_68_69,
                MIGRATION_69_70,
                MIGRATION_70_71,
                MIGRATION_71_72,
                MIGRATION_72_73,
                MIGRATION_73_74,
                MIGRATION_74_75,
                MIGRATION_75_76,
                MIGRATION_76_77,
                MIGRATION_77_78,
                MIGRATION_78_79,
                MIGRATION_79_80,
                MIGRATION_80_81,
                MIGRATION_81_82,
                MIGRATION_82_83,
                MIGRATION_83_84,
                MIGRATION_84_85,
            )
        }
    }
}
