package com.stash.core.data.db.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.stash.core.data.db.chunkedForBind
import com.stash.core.data.db.chunkedForBindWrite
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import kotlinx.coroutines.flow.Flow

/**
 * Projection holding a playlist together with its associated tracks.
 *
 * @property playlist  The playlist metadata.
 * @property tracks    Ordered list of tracks belonging to the playlist.
 */
data class PlaylistWithTracks(
    val playlist: PlaylistEntity,
    val tracks: List<TrackEntity>,
)

/**
 * When a playlist last gained a track — the "this actually changed" signal Home
 * orders its mix rails by. See [PlaylistDao.observeLatestAdditionPerPlaylist].
 *
 * @property playlistId    The playlist.
 * @property latestAddedAt Epoch millis of its newest live membership.
 */
data class PlaylistRecency(
    val playlistId: Long,
    val latestAddedAt: Long,
)

/**
 * How much of a mix the listener has played: [playedTracks] of its [liveTracks]
 * have been played at least once. See [PlaylistDao.observeMixPlayedShare].
 */
data class PlaylistPlayedShare(
    val playlistId: Long,
    val liveTracks: Int,
    val playedTracks: Int,
)

/**
 * One row of the diagnostics bundle's Library section: active playlists of one
 * source + type. See [PlaylistDao.diagnosticsCounts].
 *
 * @property switchedOn  Rows with the sync switch on.
 * @property neverSynced Rows with no `last_synced` yet.
 * @property empty       Rows with no live track linked — the "playlist shows 0 songs" reports.
 */
data class PlaylistDiagnosticsRow(
    val source: String,
    val type: String,
    val total: Int,
    val switchedOn: Int,
    val neverSynced: Int,
    val empty: Int,
)

/** A song in a playlist, by the playlist's name ([PlaylistDao.playlistNamesOfSongs]). */
data class SongPlaylistName(
    val trackId: Long,
    val name: String,
)

/** A saved playlist's songs, and how many of them are downloaded ([PlaylistDao.observeSavedSongsOnPhone]). */
data class SavedSongsOnPhone(
    val playlistId: Long,
    val songs: Int,
    val onPhone: Int,
)

/**
 * Data-access object for [PlaylistEntity] and the
 * [PlaylistTrackCrossRef] join table.
 */
@Dao
interface PlaylistDao {

    /**
     * Every song's playlists by name: the listener's own and the ones synced from a service, not Stash's mixes, its
     * Downloads list or its own likes (a like travels on its own). Send to computer tells the computer each song's
     * playlists, to choose songs by.
     */
    @Query("""
        SELECT pt.track_id AS trackId, p.name AS name FROM playlist_tracks pt
        INNER JOIN playlists p ON p.id = pt.playlist_id
        WHERE pt.removed_at IS NULL
          AND p.is_active = 1
          AND p.type NOT IN ('STASH_MIX', 'DOWNLOADS_MIX', 'STASH_LIKED')
        ORDER BY p.name
    """)
    suspend fun playlistNamesOfSongs(): List<SongPlaylistName>

    // ── Inserts ─────────────────────────────────────────────────────────

    /**
     * Insert a NEW playlist. ABORT (not REPLACE) on conflict: `playlists` is a
     * cascade PARENT of playlist_tracks, and REPLACE = DELETE-then-INSERT would
     * cascade-wipe a playlist's entire membership on a source_id collision.
     * Callers find-by-source_id first (see [ensurePlaylist]); a surviving
     * conflict now fails loudly instead of silently emptying the playlist.
     */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(playlist: PlaylistEntity): Long

    /** Insert without replacing an existing source_id row. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(playlist: PlaylistEntity): Long

    /** Insert a cross-reference linking a track to a playlist. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCrossRef(crossRef: PlaylistTrackCrossRef)

    /**
     * Atomically rewrite a mix playlist's ordered membership: clear the old
     * cross-refs, rename, reinsert in [orderedTrackIds] order, and set the
     * count — all in ONE transaction (audit: materializeMix FK-787 window).
     *
     * If a track in [orderedTrackIds] was deleted concurrently, its
     * insertCrossRef raises SQLITE_CONSTRAINT_FOREIGNKEY (787) and the whole
     * swap rolls back, so the mix keeps its PREVIOUS membership instead of
     * being left as a torn prefix; the refresh just retries next cycle. Same
     * protection against process death mid-rewrite.
     */
    @Transaction
    suspend fun replaceMixMembership(
        playlistId: Long,
        orderedTrackIds: List<Long>,
        name: String,
        addedAt: java.time.Instant,
    ) {
        clearPlaylistTracks(playlistId)
        updateName(playlistId, name)
        orderedTrackIds.forEachIndexed { position, trackId ->
            insertCrossRef(
                PlaylistTrackCrossRef(
                    playlistId = playlistId,
                    trackId = trackId,
                    position = position,
                    addedAt = addedAt,
                )
            )
        }
        updateTrackCount(playlistId, orderedTrackIds.size)
    }

    /**
     * Atomically create a fresh mix playlist and populate its ordered
     * membership + count in ONE transaction, returning the new id. Same
     * FK-787 / process-death rollback protection as [replaceMixMembership]:
     * a concurrent delete rolls the whole create back rather than leaving a
     * half-populated new mix.
     */
    @Transaction
    suspend fun createMixWithMembership(
        playlist: PlaylistEntity,
        orderedTrackIds: List<Long>,
        addedAt: java.time.Instant,
    ): Long {
        val playlistId = insert(playlist)
        orderedTrackIds.forEachIndexed { position, trackId ->
            insertCrossRef(
                PlaylistTrackCrossRef(
                    playlistId = playlistId,
                    trackId = trackId,
                    position = position,
                    addedAt = addedAt,
                )
            )
        }
        updateTrackCount(playlistId, orderedTrackIds.size)
        return playlistId
    }

    /**
     * Returns the existing cross-reference for (playlistId, trackId) if any,
     * so the caller can preserve `addedAt` when re-inserting (otherwise
     * REPLACE would reset it every sync, breaking chronological ordering in
     * ACCUMULATE mode where we want the newest additions on top).
     */
    @Query("""
        SELECT * FROM playlist_tracks
        WHERE playlist_id = :playlistId AND track_id = :trackId
    """)
    suspend fun getCrossRef(playlistId: Long, trackId: Long): PlaylistTrackCrossRef?

    /**
     * Atomically returns the existing playlist or inserts it without REPLACE.
     * Avoiding REPLACE matters because replacing a playlist cascades deletion
     * to every playlist_tracks membership.
     */
    @Transaction
    suspend fun ensurePlaylist(playlist: PlaylistEntity): Long {
        findBySourceId(playlist.sourceId)?.let { return it.id }
        val insertedId = insertIfAbsent(playlist)
        if (insertedId != -1L) return insertedId
        return checkNotNull(findBySourceId(playlist.sourceId)) {
            "Playlist insert was ignored but source_id=${playlist.sourceId} was not found"
        }.id
    }

    /**
     * Atomically ensures [playlist] exists and [trackId] has an active
     * membership. Unlike the UI-facing repository helper, this operation is
     * strict: foreign-key/insert failures propagate and a soft-deleted
     * cross-reference is reactivated before returning.
     *
     * This is used for the load-bearing "Your Downloads" membership. Keeping
     * seeding and linking in one Room transaction prevents concurrent search
     * downloads from replacing the playlist row between those operations.
     */
    @Transaction
    suspend fun ensurePlaylistAndActiveCrossRef(
        playlist: PlaylistEntity,
        trackId: Long,
    ): Long {
        val playlistId = ensurePlaylist(playlist)
        val existing = getCrossRef(playlistId, trackId)
        if (existing?.removedAt != null || existing == null) {
            val position = getNextPosition(playlistId)
            insertCrossRef(
                existing?.copy(
                    position = position,
                    removedAt = null,
                    locallyAdded = true,
                ) ?: PlaylistTrackCrossRef(
                    playlistId = playlistId,
                    trackId = trackId,
                    position = position,
                    locallyAdded = true,
                ),
            )
        }

        val active = getCrossRef(playlistId, trackId)
        check(active != null && active.removedAt == null) {
            "Failed to create active playlist membership for trackId=$trackId"
        }
        return playlistId
    }

    /**
     * Adds each of [trackIds] to [playlist] (made if missing) after its last song, in ONE
     * transaction, and leaves every link that exists as it is: one in it keeps its place, one
     * the user took out stays out. Songs no longer in the library are skipped (read inside the
     * transaction, so no delete can land between the check and the insert). Returns the
     * playlist's id. For the one-time Your Downloads pass (#761), which can link hundreds of
     * songs where [ensurePlaylistAndActiveCrossRef] would take five queries each.
     */
    @Transaction
    suspend fun ensurePlaylistAndAddAbsent(playlist: PlaylistEntity, trackIds: List<Long>): Long {
        val playlistId = ensurePlaylist(playlist)
        val wanted = trackIds.distinct()
        val present = wanted.chunkedForBind { existingTrackIdsRaw(it) }.toSet()
        var position = getNextPosition(playlistId)
        insertCrossRefsIfAbsent(
            wanted.filter { it in present }.map { trackId ->
                PlaylistTrackCrossRef(
                    playlistId = playlistId,
                    trackId = trackId,
                    position = position++,
                    locallyAdded = true,
                )
            },
        )
        return playlistId
    }

    /** The ids among [ids] that are still tracks. Route through [chunkedForBind]. */
    @Query("SELECT id FROM tracks WHERE id IN (:ids)")
    suspend fun existingTrackIdsRaw(ids: List<Long>): List<Long>

    /**
     * Bulk counterpart to [insertCrossRef] — one INSERT statement covering
     * every row instead of N round-trips. Used by DiffWorker's batched
     * sync-diff pass to link (or re-link) many tracks to a playlist at once.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAllCrossRefs(crossRefs: List<PlaylistTrackCrossRef>)

    /**
     * Every current cross-ref row for a playlist (including soft-deleted
     * ones). Used by DiffWorker to preload addedAt-preservation and
     * soft-delete state for the WHOLE playlist in one query instead of one
     * [getCrossRef] SELECT per track.
     */
    @Query("SELECT * FROM playlist_tracks WHERE playlist_id = :playlistId")
    suspend fun getCrossRefsForPlaylist(playlistId: Long): List<PlaylistTrackCrossRef>

    /**
     * Chunked bulk counterpart to [getCrossRefsForPlaylist] — every cross-ref
     * row (active AND soft-deleted) for the given playlists in one pass.
     * Route through [com.stash.core.data.db.chunkedForBind]; a library-sized
     * playlist id list overflows SQLite's bind cap unchunked.
     */
    /**
     * The live memberships of [trackIds] in switched-on, active playlists other than Stash Mixes:
     * where the sync's requeue finds each song it skips, so it can link the song's copy there
     * ([com.stash.core.data.library.LibraryReconciliationUseCase]).
     */
    @Query("""
        SELECT pt.* FROM playlist_tracks pt
        INNER JOIN playlists p ON p.id = pt.playlist_id
        WHERE pt.track_id IN (:trackIds)
          AND pt.removed_at IS NULL
          AND p.sync_enabled = 1
          AND p.is_active = 1
          AND p.type != 'STASH_MIX'
    """)
    suspend fun getSyncedMembershipsRaw(trackIds: List<Long>): List<PlaylistTrackCrossRef>

    /** [getSyncedMembershipsRaw], chunked for SQLite's bind cap. */
    suspend fun getSyncedMemberships(trackIds: List<Long>): List<PlaylistTrackCrossRef> =
        trackIds.chunkedForBind { getSyncedMembershipsRaw(it) }

    /**
     * Inserts links that are absent and leaves any existing one as it is: a copy already in the
     * playlist keeps its place, and one the user took out (a removal mark written meanwhile
     * included) stays out. For a song's copy linked where the song sits.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertCrossRefsIfAbsent(crossRefs: List<PlaylistTrackCrossRef>)

    @Query("SELECT * FROM playlist_tracks WHERE playlist_id IN (:playlistIds)")
    suspend fun getCrossRefsForPlaylists(playlistIds: List<Long>): List<PlaylistTrackCrossRef>

    // ── Backup merge snapshots (#235) ───────────────────────────────────

    /**
     * One-shot read of EVERY playlist row regardless of visibility or
     * sync state. Used by DatabaseBackupManager's library-merge import,
     * which must see hidden/inactive playlists too: a backup's mix may be
     * currently rotated off in the live library, but its memberships still
     * need somewhere to land. Not for UI consumers.
     */
    @Query("SELECT * FROM playlists")
    suspend fun getAllForBackupMerge(): List<PlaylistEntity>

    /** One-shot read of every cross-ref row, soft-deleted included.
     *  Merge-import counterpart to [getAllForBackupMerge]. */
    @Query("SELECT * FROM playlist_tracks")
    suspend fun getAllCrossRefsForBackupMerge(): List<PlaylistTrackCrossRef>

    // ── Update / Delete ─────────────────────────────────────────────────

    /** Update an existing playlist entity. */
    @Update
    suspend fun update(playlist: PlaylistEntity)

    /** Delete a playlist entity. Cascades to playlist_tracks rows. */
    @Delete
    suspend fun delete(playlist: PlaylistEntity)

    /** Delete a playlist by id. Cascades to playlist_tracks rows. */
    @Query("DELETE FROM playlists WHERE id = :playlistId")
    suspend fun deleteById(playlistId: Long)

    /**
     * One-time cleanup: removes playlists created by the original
     * DatabaseSeeder. The seeder used very specific source IDs that do
     * not collide with real Spotify or YouTube Music playlists created
     * by the sync pipeline (real YouTube liked uses `youtube_liked_songs`,
     * real YouTube mixes use `VLRDTMAK5uy_*`). These five source IDs are
     * only ever present when the seeder ran on a fresh install.
     *
     * @return The number of playlist rows deleted.
     */
    @Query(
        """
        DELETE FROM playlists
        WHERE source_id IN (
            'spotify:playlist:dailymix1',
            'spotify:playlist:dailymix2',
            'spotify:collection:tracks',
            'RDMM',
            'LM'
        )
        """
    )
    suspend fun deleteSeederPlaylists(): Int

    // ── List queries ────────────────────────────────────────────────────

    /** All active (non-hidden) playlists ordered alphabetically.
     *
     *  Unfiltered by `sync_enabled` — for UI consumers use
     *  [getAllVisible] instead. This variant exists for maintenance
     *  passes (dedup, migrations) that legitimately need every active
     *  row regardless of the user's Sync Preferences toggles. */
    @Query("SELECT * FROM playlists WHERE is_active = 1 ORDER BY name ASC")
    fun getAllActive(): Flow<List<PlaylistEntity>>

    /**
     * All playlists eligible to render on Home/Library.
     *
     * Visibility is now coupled to the per-playlist `sync_enabled`
     * toggle: turning sync off in Sync Preferences hides the playlist
     * from Home + Library. The escape hatch is downloaded content —
     * if the playlist has at least one downloaded, non-blacklisted
     * track, it stays visible regardless of `sync_enabled`. This
     * preserves user investment in playlists they previously synced.
     *
     * The Sync tab continues to show every playlist via dedicated DAO
     * methods ([getSpotifyPlaylistsForPreferences],
     * [getYouTubePlaylistsForPreferences]) so the user can flip sync
     * back on for any playlist they want.
     *
     * Pre-v0.9.9 this was decoupled — `sync_enabled = 0` only meant
     * "skip on the next sync," and once-imported playlists stayed
     * forever. The change addresses the long-standing complaint that
     * upstream Spotify/YouTube libraries flooded Home with mosaics
     * for playlists the user never opted into.
     */
    /**
     * v0.9.27 — the escape-hatch EXISTS clause now considers streamable
     * tracks too when `includeStreamable = true`. Without this, a
     * sync_enabled = 0 playlist whose tracks are all stream-only would
     * disappear in Online mode even though the user can still play
     * every track in it. The `sync_enabled = 1` arm and the unconditional
     * `is_active = 1` arm are unchanged. Callers MUST pass the flag
     * explicitly — see TrackDao.getByPlaylist for rationale.
     *
     * A never-checked track counts as streamable here. Nothing in the app
     * writes `is_streamable` (TrackDao.setStreamable has no caller), so every
     * synced track sits at `is_streamable = 0` with a NULL
     * `is_streamable_checked_at` forever; on the bare flag this arm admitted
     * nothing, and a fresh Online install showed an empty Home over a full
     * library (#477, #478). Only a CONFIRMED check is a negative signal — the
     * same reading AutoBrowse and next-track prefetch already use.
     */
    @Query("""
        SELECT p.* FROM playlists p
        WHERE p.is_active = 1
          AND (
              p.sync_enabled = 1
              -- Pinned on Home from the manage screen: the user asked for it, so it
              -- shows even before any of its tracks is downloaded or indexed. Mixes
              -- never auto-download (#368), so without this arm a radio sharing no
              -- track with the user's own playlists could never reach Home.
              OR p.pinned_to_home_at IS NOT NULL
              -- Followed shared mix (spec §6): the user chose it, so it shows even with Download off.
              OR p.source_id LIKE 'share:%'
              -- A list made in Stash (a playlist the user made or imported, incl. a saved copy of a
              -- shared mix, one of Stash Bot's, a saved album) shows in Library with downloads off.
              -- Android Auto filters these back out.
              OR (p.source = 'BOTH' AND p.type = 'CUSTOM')
              OR EXISTS (
                  SELECT 1 FROM playlist_tracks pt
                  JOIN tracks t ON pt.track_id = t.id
                  WHERE pt.playlist_id = p.id
                    AND pt.removed_at IS NULL
                    AND (
                        t.is_downloaded = 1
                        OR t.source = 'CLOUD'
                        OR (:includeStreamable AND (t.is_streamable = 1 OR t.is_streamable_checked_at IS NULL))
                    )
              )
          )
        ORDER BY p.name ASC
    """)
    fun getAllVisible(includeStreamable: Boolean): Flow<List<PlaylistEntity>>

    /**
     * When each playlist last GAINED a track, for ordering Home's mix rails.
     *
     * Home used to inherit [getAllVisible]'s `ORDER BY p.name ASC`, which meant
     * the front of every rail was a fixed alphabetical prefix — on a real library
     * the first cards were "'00s R&B", "'70s Lite Hits", "'70s Rock", forever.
     * A sync could add hundreds of songs and Home looked identical, because the
     * mixes that changed sorted into the middle where nobody scrolls.
     *
     * Deliberately a separate query rather than a new ORDER BY on [getAllVisible]:
     * that one is shared with Android Auto's browse tree
     * (StashPlaybackService), where alphabetical is the right answer.
     *
     * `removed_at IS NULL` so a mix doesn't look fresh because of a track it
     * dropped. Playlists with no live memberships are simply absent — callers
     * treat missing as "no recency" and sort it last.
     *
     * No index on `added_at` (see PlaylistTrackCrossRef); this is one grouped
     * scan of the membership table — ~21k rows / ~270 playlists on a large real
     * library. Revisit if that grows by an order of magnitude.
     */
    @Query(
        """
        SELECT pt.playlist_id AS playlistId, MAX(pt.added_at) AS latestAddedAt
        FROM playlist_tracks pt
        WHERE pt.removed_at IS NULL
        GROUP BY pt.playlist_id
        """
    )
    fun observeLatestAdditionPerPlaylist(): Flow<List<PlaylistRecency>>

    /**
     * Per service mix (DAILY_MIX), how many of its live tracks have ever been
     * played. Home's "unplayed mixes first" reads it: Stash records plays per
     * track, not per mix, so "a mix you've barely played" is a mix whose songs
     * you've barely played. Live memberships only, like the recency query.
     */
    @Query(
        """
        SELECT pt.playlist_id AS playlistId,
               COUNT(*) AS liveTracks,
               SUM(CASE WHEN t.play_count > 0 THEN 1 ELSE 0 END) AS playedTracks
        FROM playlist_tracks pt
        JOIN tracks t ON t.id = pt.track_id
        JOIN playlists p ON p.id = pt.playlist_id
        WHERE pt.removed_at IS NULL AND p.type = 'DAILY_MIX'
        GROUP BY pt.playlist_id
        """
    )
    fun observeMixPlayedShare(): Flow<List<PlaylistPlayedShare>>

    /** All playlists from a specific music source. */
    @Query("SELECT * FROM playlists WHERE source = :source ORDER BY name ASC")
    fun getBySource(source: MusicSource): Flow<List<PlaylistEntity>>

    /** All active playlists of a specific type, ordered alphabetically. */
    @Query("SELECT * FROM playlists WHERE type = :type AND is_active = 1 ORDER BY name ASC")
    fun getByType(type: PlaylistType): Flow<List<PlaylistEntity>>

    // ── Single-item lookups ─────────────────────────────────────────────

    /** Find a playlist by primary key. */
    @Query("SELECT * FROM playlists WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): PlaylistEntity?

    /** Reactive twin of [getById] — emits again whenever the row changes. */
    @Query("SELECT * FROM playlists WHERE id = :id LIMIT 1")
    fun getByIdFlow(id: Long): Flow<PlaylistEntity?>

    /** Find a playlist by its remote source ID (e.g. Spotify playlist ID). */
    @Query("SELECT * FROM playlists WHERE source_id = :sourceId LIMIT 1")
    suspend fun findBySourceId(sourceId: String): PlaylistEntity?

    // ── Playlist with tracks ────────────────────────────────────────────

    /**
     * Load a playlist alongside all its non-removed tracks.
     *
     * Runs inside a single transaction to guarantee a consistent snapshot.
     */
    @Transaction
    suspend fun getPlaylistWithTracks(playlistId: Long): PlaylistWithTracks? {
        val playlist = getById(playlistId) ?: return null
        val tracks = getTracksForPlaylist(playlistId)
        return PlaylistWithTracks(playlist, tracks)
    }

    /** Internal helper: fetch ordered tracks for a playlist. */
    @Query(
        """
        SELECT t.* FROM tracks t
        INNER JOIN playlist_tracks pt ON t.id = pt.track_id
        WHERE pt.playlist_id = :playlistId AND pt.removed_at IS NULL
        ORDER BY pt.position ASC
        """
    )
    suspend fun getTracksForPlaylist(playlistId: Long): List<TrackEntity>

    /**
     * Whether [playlistId] holds at least one downloaded (non-removed) track.
     * Android Auto's Playlists row asks this of every custom playlist on each
     * open; loading each one's whole track list for it was tens of thousands
     * of rows per browse.
     */
    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM playlist_tracks pt
            INNER JOIN tracks t ON t.id = pt.track_id
            WHERE pt.playlist_id = :playlistId AND pt.removed_at IS NULL AND t.is_downloaded = 1
        )
        """
    )
    suspend fun hasDownloadedTrack(playlistId: Long): Boolean

    /**
     * Distinct non-removed tracks across [playlistIds] that the car can play
     * (downloaded, streamable, or never checked: AutoBrowse's
     * `isPlayableInAuto`). The count on Android Auto's one merged "Liked Songs"
     * row, without loading, merging and sorting every likes playlist for it.
     */
    @Query(
        """
        SELECT COUNT(DISTINCT t.id) FROM tracks t
        INNER JOIN playlist_tracks pt ON t.id = pt.track_id
        WHERE pt.playlist_id IN (:playlistIds) AND pt.removed_at IS NULL
          AND (t.is_downloaded = 1 OR t.is_streamable = 1 OR t.is_streamable_checked_at IS NULL)
        """
    )
    suspend fun countPlayableInAutoAcross(playlistIds: List<Long>): Int

    /**
     * True when [trackId] appears in any active Stash Mix playlist —
     * i.e. a playlist with `type = STASH_MIX`. Stash Mixes are the
     * locally-curated rotating playlists; downloads from those should
     * always go through the lossless source if one's available, even
     * when the global lossless toggle is off.
     *
     * Returns false for tracks that exist in the library only via
     * other playlist types (custom, daily mix, liked songs, etc.).
     * The `removed_at IS NULL` clause excludes soft-deleted tracks
     * so a track that was once in a mix but isn't any more no longer
     * forces lossless mode.
     *
     * Stored as TEXT via [com.stash.core.data.db.converter.Converters.playlistTypeToString]
     * — comparing against the literal "STASH_MIX" string is correct.
     */
    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM playlists p
            INNER JOIN playlist_tracks pt ON p.id = pt.playlist_id
            WHERE pt.track_id = :trackId
              AND pt.removed_at IS NULL
              AND p.type = 'STASH_MIX'
              AND p.is_active = 1
        )
        """
    )
    suspend fun isTrackInStashMix(trackId: Long): Boolean

    // ── Metadata updates ────────────────────────────────────────────────

    /** Update the cached track count for a playlist. */
    @Query("UPDATE playlists SET track_count = :count WHERE id = :playlistId")
    suspend fun updateTrackCount(playlistId: Long, count: Int)

    /** Mark a playlist as last synced at the given epoch-millis timestamp. */
    @Query("UPDATE playlists SET last_synced = :timestamp WHERE id = :playlistId")
    suspend fun updateLastSynced(playlistId: Long, timestamp: Long)

    // ── Like mirroring: "is it liked on Spotify already?" ────────────────

    /**
     * When the main Spotify account's synced Liked Songs was last read (epoch millis), or null when it never was. A Liked
     * Songs snapshot carries no revision, so every sync re-diffs it and moves this
     * ([com.stash.core.data.sync.workers.DiffWorker]).
     *
     * The main account's row only ([com.stash.core.data.sync.SpotifyPlaylistIds.MAIN_LIKED_SONGS]): hearts go to the main
     * account, and an extra account's Liked Songs (`spotify_liked_songs:<userId>`) being fresh says nothing about it.
     */
    @Query(
        "SELECT MAX(last_synced) FROM playlists " +
            "WHERE type = 'LIKED_SONGS' AND source = 'SPOTIFY' AND source_id = 'spotify_liked_songs'",
    )
    suspend fun spotifyLikedSongsLastSynced(): Long?

    /**
     * Whether the main Spotify account's synced Liked Songs holds the song: its row, or any row with the same Spotify URI.
     * The main account's row only (see [spotifyLikedSongsLastSynced]): a song liked only on an extra account is not liked
     * where Stash's hearts go, so it must not count as "already liked there".
     */
    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM playlist_tracks pt
            INNER JOIN playlists p ON p.id = pt.playlist_id
            INNER JOIN tracks t ON t.id = pt.track_id
            WHERE p.type = 'LIKED_SONGS' AND p.source = 'SPOTIFY' AND p.source_id = 'spotify_liked_songs'
              AND pt.removed_at IS NULL
              AND (pt.track_id = :trackId OR (:spotifyUri IS NOT NULL AND t.spotify_uri = :spotifyUri))
        )
        """
    )
    suspend fun isInSpotifyLikedSongs(trackId: Long, spotifyUri: String?): Boolean

    /**
     * A Spotify account's Liked Songs as the last sync stored them: the songs' Spotify URIs, top first ([sourceId] is
     * that account's row, [com.stash.core.data.sync.SpotifyPlaylistIds]). The next sync keeps this order wherever
     * Spotify's add dates can't decide it (#920).
     */
    @Query(
        """
        SELECT t.spotify_uri FROM playlist_tracks pt
        INNER JOIN playlists p ON p.id = pt.playlist_id
        INNER JOIN tracks t ON t.id = pt.track_id
        WHERE p.type = 'LIKED_SONGS' AND p.source = 'SPOTIFY' AND p.source_id = :sourceId
          AND pt.removed_at IS NULL AND t.spotify_uri IS NOT NULL
        ORDER BY pt.position ASC, pt.added_at ASC, t.id ASC
        """
    )
    suspend fun spotifyLikedSongsStoredOrder(sourceId: String): List<String>

    // ── Snapshot queries ─────────────────────────────────────────────────

    /** Retrieve the snapshot ID for a playlist, used for change detection. */
    @Query("SELECT snapshot_id FROM playlists WHERE id = :playlistId LIMIT 1")
    suspend fun getSnapshotId(playlistId: Long): String?

    /** Update the snapshot ID for a playlist after a successful sync. */
    @Query("UPDATE playlists SET snapshot_id = :snapshotId WHERE id = :playlistId")
    suspend fun updateSnapshotId(playlistId: Long, snapshotId: String?)

    /**
     * [playlistId]'s [mirrorDigestOf] now; null when there is no such
     * playlist. The diff stamps it after its last write to the playlist, so it
     * describes exactly what that mirror left; the fetch step computes it only
     * for a playlist whose revision and mode already match its stamp.
     */
    @Transaction
    suspend fun mirrorDigest(playlistId: Long): String? {
        val trackCount = trackCountOf(playlistId) ?: return null
        return mirrorDigestOf(trackCount, mirrorRows(playlistId), mirrorCopies(playlistId))
    }

    /**
     * [mirrorDigest] for several playlists in three queries, whatever their number (the saved-albums
     * step asks for a listing page's at once). The same fingerprint, playlist by playlist; one that
     * doesn't exist has none. Keep [playlistIds] to a page (SQLite binds at most 999).
     */
    @Transaction
    suspend fun mirrorDigests(playlistIds: List<Long>): Map<Long, String> {
        if (playlistIds.isEmpty()) return emptyMap()
        val rows = mirrorRowsOf(playlistIds).groupBy { it.playlistId }
        val copies = mirrorCopiesOf(playlistIds).groupBy({ it.playlistId }, { it.toMirrorCopy() })
        return trackCountsOf(playlistIds).associate { p ->
            p.id to mirrorDigestOf(p.trackCount, rows[p.id].orEmpty(), copies[p.id].orEmpty())
        }
    }

    @Query("SELECT id, track_count AS trackCount FROM playlists WHERE id IN (:playlistIds)")
    suspend fun trackCountsOf(playlistIds: List<Long>): List<PlaylistTrackCount>

    /** [mirrorRows] for several playlists. */
    @Query(
        """
        SELECT pt.playlist_id AS playlistId, pt.track_id AS trackId, pt.position AS position,
               (pt.removed_at IS NOT NULL) AS removed, pt.locally_added AS locallyAdded,
               EXISTS(SELECT 1 FROM download_queue dq WHERE dq.track_id = pt.track_id AND dq.status = 'FAILED') AS failed
        FROM playlist_tracks pt WHERE pt.playlist_id IN (:playlistIds)
        """
    )
    suspend fun mirrorRowsOf(playlistIds: List<Long>): List<MirrorRow>

    /** [mirrorCopies] for several playlists, each copy with the playlist it was found for. */
    @Query(
        """
        SELECT DISTINCT pt.playlist_id AS playlistId,
               c.id AS id, c.is_downloaded AS downloaded, (c.file_path IS NOT NULL) AS hasFile,
               c.match_dismissed AS matchDismissed, c.title AS title,
               c.spotify_uri AS spotifyUri, c.youtube_id AS youtubeId
        FROM playlist_tracks pt
        INNER JOIN tracks m ON m.id = pt.track_id
        INNER JOIN tracks c ON c.canonical_title = m.canonical_title AND c.canonical_artist = m.canonical_artist
        WHERE pt.playlist_id IN (:playlistIds)
          AND TRIM(m.canonical_title) != '' AND TRIM(m.canonical_artist) != ''
        """
    )
    suspend fun mirrorCopiesOf(playlistIds: List<Long>): List<PlaylistMirrorCopy>

    /** Every Spotify playlist that carries a mirror stamp: the fetch step's skip candidates. */
    @Query(
        """
        SELECT id, source_id AS sourceId, snapshot_id AS stamp, track_count AS trackCount
        FROM playlists WHERE source = 'SPOTIFY' AND snapshot_id IS NOT NULL
        """
    )
    suspend fun stampedSpotifyPlaylists(): List<StampedSpotifyPlaylist>

    /**
     * [playlistId]'s rows for [mirrorDigestOf], each with whether its song has a
     * FAILED download: the full diff closes that download when a downloaded copy
     * of the song is linked, so a download that failed since the stamp must
     * make the next sync read the playlist.
     */
    @Query(
        """
        SELECT pt.playlist_id AS playlistId, pt.track_id AS trackId, pt.position AS position,
               (pt.removed_at IS NOT NULL) AS removed, pt.locally_added AS locallyAdded,
               EXISTS(SELECT 1 FROM download_queue dq WHERE dq.track_id = pt.track_id AND dq.status = 'FAILED') AS failed
        FROM playlist_tracks pt WHERE pt.playlist_id = :playlistId
        """
    )
    suspend fun mirrorRows(playlistId: Long): List<MirrorRow>

    /**
     * The library rows sharing canonical words with any song of [playlistId]
     * (live or removed), the songs themselves included: what the full diff's
     * downloaded-copy linking and its by-words matching look at (downloaded,
     * dismissed, title for the version check, ids for SameSongRule). Songs
     * with blank words are left out, as
     * the diff leaves them out (a blank key would match every local import).
     * Index-backed: playlist_tracks by its key, then tracks by id and by
     * (canonical_title, canonical_artist), the index from schema 55. The bare
     * columns are compared, as the diff's own lookup does.
     */
    @Query(
        """
        SELECT DISTINCT c.id AS id, c.is_downloaded AS downloaded, (c.file_path IS NOT NULL) AS hasFile,
               c.match_dismissed AS matchDismissed, c.title AS title,
               c.spotify_uri AS spotifyUri, c.youtube_id AS youtubeId
        FROM playlist_tracks pt
        INNER JOIN tracks m ON m.id = pt.track_id
        INNER JOIN tracks c ON c.canonical_title = m.canonical_title AND c.canonical_artist = m.canonical_artist
        WHERE pt.playlist_id = :playlistId
          AND TRIM(m.canonical_title) != '' AND TRIM(m.canonical_artist) != ''
        """
    )
    suspend fun mirrorCopies(playlistId: Long): List<MirrorCopy>

    @Query("SELECT track_count FROM playlists WHERE id = :playlistId")
    suspend fun trackCountOf(playlistId: Long): Int?

    /**
     * Drops [playlistId]'s mirror stamp, if it has one: a complete mirror that
     * couldn't be stamped (see DiffWorker.recordMirrorStamp) must not leave an
     * older stamp vouching for it.
     */
    @Query("UPDATE playlists SET snapshot_id = NULL WHERE id = :playlistId AND snapshot_id IS NOT NULL")
    suspend fun forgetMirrorStamp(playlistId: Long): Int

    /**
     * Forgets every Spotify playlist's mirror stamp, so the next sync reads
     * them all in full. For a change the stamps' digests can't see in the
     * playlists' own rows: a block (a twin of the song in another playlist is
     * filtered by a full sync) and an unblock (which playlists hold it on
     * Spotify isn't known here). Returns rows changed.
     */
    @Query("UPDATE playlists SET snapshot_id = NULL WHERE source = 'SPOTIFY' AND snapshot_id IS NOT NULL")
    suspend fun forgetSpotifyMirrorStamps(): Int

    /**
     * [forgetSpotifyMirrorStamps] for the Spotify playlists only, never a synced saved album: what a
     * block needs. A saved album that held the blocked song loses that row, so its own stamp stops
     * matching anyway; a twin of the song in another album is hidden by the album queries, which
     * leave blocked songs out. Thousands of albums aren't read again for one block.
     */
    @Query("UPDATE playlists SET snapshot_id = NULL WHERE source = 'SPOTIFY' AND snapshot_id IS NOT NULL AND source_id NOT LIKE 'album:%'")
    suspend fun forgetSpotifyPlaylistStamps(): Int

    /**
     * After an unblock: forgets the stamps of the synced Spotify albums the song may belong to, so
     * the next sync reads them and gives the song back. Its rows were deleted with the block, so the
     * album is found by what's left: one holding a song by the same act ([canonicalArtist]), or one
     * holding fewer songs than Spotify gave it. Any other album keeps its stamp.
     */
    @Query(
        """
        UPDATE playlists SET snapshot_id = NULL
        WHERE source = 'SPOTIFY' AND snapshot_id IS NOT NULL AND source_id LIKE 'album:spotify:%'
          AND (
              id IN (
                  SELECT pt.playlist_id FROM playlist_tracks pt
                  INNER JOIN tracks t ON t.id = pt.track_id
                  WHERE t.canonical_artist = :canonicalArtist
              )
              OR track_count > (
                  SELECT COUNT(*) FROM playlist_tracks pt
                  WHERE pt.playlist_id = playlists.id AND pt.removed_at IS NULL
              )
          )
        """
    )
    suspend fun forgetSpotifyAlbumStampsForUnblock(canonicalArtist: String): Int

    /** All active playlists from a specific music source. */
    @Query("SELECT * FROM playlists WHERE source = :source AND is_active = 1 ORDER BY name ASC")
    suspend fun getActivePlaylistsBySource(source: MusicSource): List<PlaylistEntity>

    /**
     * Hard-delete all track associations for a playlist. Called by
     * StashMixRefreshWorker on each refresh — the mix's tracks are
     * regenerated from scratch every time, so wiping locally-added rows
     * along with sync-added ones is intentional.
     *
     * **NOT used by DiffWorker (sync) anymore** — use
     * [clearSyncedPlaylistTracks] instead so user-added tracks survive
     * REFRESH-mode re-sync of an imported playlist.
     */
    @Query("DELETE FROM playlist_tracks WHERE playlist_id = :playlistId")
    suspend fun clearPlaylistTracks(playlistId: Long)

    /**
     * v0.9.23 — hard-delete only the SYNC-added playlist_tracks rows.
     * User-added rows (locally_added = 1) are preserved across REFRESH
     * so manual additions to imported Spotify/YT Music playlists persist.
     * See issue #42.
     */
    @Query("DELETE FROM playlist_tracks WHERE playlist_id = :playlistId AND locally_added = 0 AND removed_at IS NULL")
    suspend fun clearSyncedPlaylistTracks(playlistId: Long)

    /**
     * Remove a single track's membership from a specific playlist. Used by
     * the cascade-delete flow so unlinking (a) a track being removed from
     * one playlist while protected by another, and (b) a track being hard-
     * deleted, both go through the same primitive.
     */
    @Query("DELETE FROM playlist_tracks WHERE playlist_id = :playlistId AND track_id = :trackId")
    suspend fun removeTrackFromPlaylist(playlistId: Long, trackId: Long)

    /**
     * v0.9.15: Hard-delete every cross-ref for [trackId] across all
     * playlists. Used by [com.stash.core.data.blocklist.BlocklistGuard.block]
     * so a blocked track stops appearing in any playlist UI immediately,
     * and so the next sync's `getUnqueuedTrackIds` doesn't see a sync-
     * enabled-playlist membership that would re-queue the download.
     */
    @Query("DELETE FROM playlist_tracks WHERE track_id = :trackId")
    suspend fun deleteAllCrossRefsForTrack(trackId: Long)

    /** Every playlist holding [trackId], so a block can recount their song counts. */
    @Query("SELECT DISTINCT playlist_id FROM playlist_tracks WHERE track_id = :trackId")
    suspend fun playlistIdsForTrack(trackId: Long): List<Long>

    /**
     * One-time cleanup: hard-delete all soft-deleted playlist_tracks entries.
     * These accumulate from daily mix rotations and serve no purpose after
     * the soft-delete marker is set. Reduces table bloat.
     */
    @Query("DELETE FROM playlist_tracks WHERE removed_at IS NOT NULL")
    suspend fun purgeRemovedPlaylistTracks(): Int

    // ── Sync preference queries ─────────────────────────────────────────

    /**
     * The Sync tab's switch decides Home (2026-09-07): syncing a playlist pins
     * it there (`pinned_to_home_at`, an earlier pin stamp is kept so the rail
     * order stays put), turning sync off unpins it. Liked Songs is exempt: it
     * has its own Home card and never belongs on the Your playlists rail.
     *
     * Mixes are exempt too, both ways (2026-11-02): on a mix the pin is its
     * Favorite (#686), which only the user sets. Switching a mix on used to
     * pin it, and v0.9.119 showed every one of those pins as a heart.
     *
     * Saved albums likewise ([SAVED_ALBUM], 2026-11-02): one goes on Home only
     * by hand, and the switch leaves that pin alone either way.
     */
    @Query(
        """
        UPDATE playlists SET
            sync_enabled = :enabled,
            pinned_to_home_at = CASE
                WHEN type IN ('DAILY_MIX', 'STASH_MIX') THEN pinned_to_home_at
                -- A saved album goes on Home only by hand, like a mix (2026-11-02).
                WHEN EXISTS (SELECT 1 FROM playlists p WHERE p.id = :playlistId AND """ + SAVED_ALBUM + """) THEN pinned_to_home_at
                WHEN :enabled = 0 THEN NULL
                WHEN type IN ('LIKED_SONGS', 'STASH_LIKED') THEN pinned_to_home_at
                ELSE COALESCE(pinned_to_home_at, :now)
            END
        WHERE id = :playlistId
        """
    )
    suspend fun setSyncEnabledAndPin(playlistId: Long, enabled: Boolean, now: Long)

    /**
     * One-time backfill for installs that synced playlists before the pin
     * rule existed: every active, synced, unpinned playlist gets pinned now,
     * Liked Songs and mixes excepted. Returns the number of rows pinned. Idempotent.
     */
    @Query(
        """
        UPDATE playlists SET pinned_to_home_at = :now
        WHERE is_active = 1 AND sync_enabled = 1 AND pinned_to_home_at IS NULL
          AND type NOT IN ('LIKED_SONGS', 'STASH_LIKED', 'DAILY_MIX', 'STASH_MIX')
        """
    )
    suspend fun pinSyncedPlaylists(now: Long): Int

    /**
     * One-time cleanup (2026-11-02, [com.stash.core.data.db.MixPinCleanup]):
     * a mix pinned before [before] loses its pin, and with it the heart. Only
     * mixes; every other type keeps its pin. Returns the number of rows cleared.
     */
    @Query(
        """
        UPDATE playlists SET pinned_to_home_at = NULL
        WHERE type IN ('DAILY_MIX', 'STASH_MIX') AND pinned_to_home_at < :before
        """
    )
    suspend fun clearMixPinsBefore(before: Long): Int

    /** How many mixes are pinned (favorited) now: the cleanup's log line. */
    @Query(
        """
        SELECT COUNT(*) FROM playlists
        WHERE type IN ('DAILY_MIX', 'STASH_MIX') AND pinned_to_home_at IS NOT NULL
        """
    )
    suspend fun countPinnedMixes(): Int

    /** Toggle whether a playlist is hidden from the Home rails. */
    @Query("UPDATE playlists SET hide_from_home = :hidden WHERE id = :playlistId")
    suspend fun setHideFromHome(playlistId: Long, hidden: Boolean)

    /**
     * Home visibility in one write: a hidden mix is never pinned, and a mix the
     * user shows on Home is pinned there (`pinned_to_home_at`), so "Shown on
     * Home" holds past the rail's freshness cut (2026-09-07, Cup Noodle Radio).
     */
    @Query("UPDATE playlists SET hide_from_home = :hidden, pinned_to_home_at = :pinnedAt WHERE id = :playlistId")
    suspend fun setHomeVisibility(playlistId: Long, hidden: Boolean, pinnedAt: Long?)

    /** Toggle whether a playlist is pinned to the top of the Library grid. */
    @Query("UPDATE playlists SET pinned = :pinned WHERE id = :playlistId")
    suspend fun setPinned(playlistId: Long, pinned: Boolean)

    /** Pin/unpin a playlist on Home's "Your playlists" rail (null = off). */
    @Query("UPDATE playlists SET pinned_to_home_at = :pinnedAt WHERE id = :playlistId")
    suspend fun setPinnedToHome(playlistId: Long, pinnedAt: Long?)

    /**
     * v0.9.26 — flip `is_active` on every playlist materialized by a
     * built-in Stash Mix recipe. Used by the Stash-Mixes opt-out toggle
     * so the Daily Discover / Deep Cuts / First Listen surfaces hide from
     * Home and Library without being hard-deleted. Re-enabling restores
     * them with their existing track lists intact.
     */
    @Query(
        """
        UPDATE playlists
        SET is_active = :active
        WHERE id IN (
            SELECT playlist_id FROM stash_mix_recipes
            WHERE is_builtin = 1 AND playlist_id IS NOT NULL
        )
        """
    )
    suspend fun setActiveForBuiltinMixes(active: Boolean): Int

    /** Update the cover art URL (local file path or remote URL) for a playlist. */
    @Query("UPDATE playlists SET art_url = :artUrl WHERE id = :playlistId")
    suspend fun updateArtUrl(playlistId: Long, artUrl: String?)

    /**
     * Distinct album-art URLs of a playlist's tracks, ordered by first
     * appearance, capped at [limit]. Used to build the Stash Mix cover mosaic
     * from ALL its tracks (library + stream-only discovery survivors), so a
     * 100%-streaming mix still gets a cover. Excludes null/blank art.
     */
    @Query(
        """
        SELECT t.album_art_url FROM tracks t
        INNER JOIN playlist_tracks pt ON t.id = pt.track_id
        WHERE pt.playlist_id = :playlistId
          AND pt.removed_at IS NULL
          AND t.album_art_url IS NOT NULL
          AND t.album_art_url != ''
        GROUP BY t.album_art_url
        ORDER BY MIN(pt.position) ASC
        LIMIT :limit
        """
    )
    suspend fun getCoverArtUrlsForPlaylist(playlistId: Long, limit: Int): List<String>

    /**
     * Rebuilds a Stash Mix's cover from its songs' art: up to 4 distinct arts
     * ([getCoverArtUrlsForPlaylist]), "|"-joined, as the mix card draws a tile
     * mosaic and single-image call sites take the first (PlaylistMapper).
     * Keeps the old cover while no song has art, and writes only when the
     * cover changes, so an unchanged one doesn't re-emit every playlist flow.
     */
    @Transaction
    suspend fun refreshMixCover(playlistId: Long) {
        val arts = getCoverArtUrlsForPlaylist(playlistId, limit = 4)
        if (arts.isEmpty()) return
        val old = getById(playlistId)?.artUrl
        val new = arts.joinToString("|")
        updateArtUrlIfChanged(playlistId, new)
        if (old != null && old != new) com.stash.core.data.db.PlaylistCoverFiles.deleteIfOwn(old, new) // a cover picture it replaced

    }

    /** Sets the cover and answers the one it had, read in the same transaction (what to delete when it was a picture file). */
    @Transaction
    suspend fun swapArtUrl(playlistId: Long, artUrl: String?): String? {
        val old = getById(playlistId)?.artUrl
        updateArtUrl(playlistId, artUrl)
        return old
    }

    /** [updateArtUrl] that touches no row when the cover is already [artUrl]. */
    @Query("UPDATE playlists SET art_url = :artUrl WHERE id = :playlistId AND art_url IS NOT :artUrl")
    suspend fun updateArtUrlIfChanged(playlistId: Long, artUrl: String)

    /** Every playlist's id, hidden ones too: a playlist not among them was deleted. */
    @Query("SELECT id FROM playlists")
    fun observeIds(): Flow<List<Long>>

    /** Every Stash Mix playlist's id, for [refreshMixCover]. */
    @Query("SELECT id FROM playlists WHERE type = 'STASH_MIX'")
    suspend fun getStashMixPlaylistIds(): List<Long>

    /**
     * Refreshes the user-facing name for a synced playlist. Spotify changes
     * the display name for its generated mixes over time (e.g. "Your Daily
     * Mix 1" → "Daily Mix 1" or back), so sync runs update the name to
     * whatever the remote source currently reports.
     */
    @Query("UPDATE playlists SET name = :name WHERE id = :playlistId")
    suspend fun updateName(playlistId: Long, name: String)

    /** All Spotify playlists ordered by type (liked first, then mixes, then custom) and name. */
    @Query("""
        SELECT * FROM playlists
        WHERE source = 'SPOTIFY' AND (is_active = 1 OR user_hidden = 1)
        ORDER BY
            CASE type
                WHEN 'LIKED_SONGS' THEN 0
                WHEN 'CUSTOM' THEN 1
                WHEN 'DAILY_MIX' THEN 2
            END,
            name ASC
    """)
    fun getSpotifyPlaylistsForPreferences(): Flow<List<PlaylistEntity>>

    /**
     * One Spotify account's rows for its own Sync page (plan 2026-11-04 §3.7), ordered as
     * [getSpotifyPlaylistsForPreferences]: [account] null for the main account's (untagged) rows,
     * an extra's Spotify user id (as its `spotify_accounts` row stores it) for that extra's. A
     * playlist two accounts follow is one row and shows under the account that owns it.
     */
    @Query("""
        SELECT * FROM playlists
        WHERE source = 'SPOTIFY' AND (is_active = 1 OR user_hidden = 1)
          AND spotify_account IS :account
        ORDER BY
            CASE type
                WHEN 'LIKED_SONGS' THEN 0
                WHEN 'CUSTOM' THEN 1
                WHEN 'DAILY_MIX' THEN 2
            END,
            name ASC
    """)
    fun getSpotifyAccountPlaylistsForPreferences(account: String?): Flow<List<PlaylistEntity>>

    /**
     * Gives the Spotify row [playlistId] to [account] (null = the main account): the sync's diff,
     * when a snapshot from another account is applied to it (ownership follows the snapshot).
     */
    @Query("UPDATE playlists SET spotify_account = :account WHERE id = :playlistId")
    suspend fun updateSpotifyAccount(playlistId: Long, account: String?)

    /**
     * Hides every row the Spotify sync filed for the extra account [userId] (plan 2026-11-04 §3.5,
     * removing an account): `is_active = 0` on its source-SPOTIFY rows, nothing else. Tracks, their
     * downloads and every other account's rows stay; a row the listener saved in Stash themselves
     * (source BOTH) stays too. Its rows keep their tag, so adding the same account again re-adopts
     * them: each comes back when its listing names it again (the diff revives a listed row).
     *
     * @return the rows hidden.
     */
    @Query("UPDATE playlists SET is_active = 0 WHERE source = 'SPOTIFY' AND spotify_account = :userId AND is_active = 1")
    suspend fun hideSpotifyAccountRows(userId: String): Int

    /** All YouTube Music playlists ordered by type (liked first, then mixes) and name. */
    @Query("""
        SELECT * FROM playlists
        WHERE source = 'YOUTUBE' AND (is_active = 1 OR user_hidden = 1)
        ORDER BY
            CASE type
                WHEN 'LIKED_SONGS' THEN 0
                WHEN 'DAILY_MIX' THEN 1
                ELSE 2
            END,
            name ASC
    """)
    fun getYouTubePlaylistsForPreferences(): Flow<List<PlaylistEntity>>

    /**
     * Whether any of [source]'s playlists are still in the library: the rows the
     * Sync screens list for it (the two queries above). Keeps a disconnected
     * account's Refresh/Accumulate counting while its songs are here (#273).
     */
    @Query("SELECT EXISTS(SELECT 1 FROM playlists WHERE source = :source AND (is_active = 1 OR user_hidden = 1))")
    suspend fun hasLibraryPlaylists(source: MusicSource): Boolean

    /** The followed mix's "Download this mix" switch (spec §6): sync_enabled only, no Home pin. */
    @Query("UPDATE playlists SET sync_enabled = :enabled WHERE id = :playlistId")
    suspend fun setSyncEnabled(playlistId: Long, enabled: Boolean)

    /**
     * The first-sync sheet's "Save to this phone" says to pick what to save, so every list made in Stash starts unpicked
     * like the account's own: the listener's playlists (`custom_`), Stash Bot's (`opus_`), a saved album (`album:`). Their
     * rows are made switched on (createPlaylist and ensureCustomPlaylist do), and in Download mode the first sync
     * downloaded every song in them. One the listener already keeps (`keep_offline`) stays on, and so does a followed mix
     * (`share:`), whose switch only the listener sets. Each still shows in Library ([getAllVisible]'s arm for lists made in
     * Stash), and nothing downloaded is taken off. Stash Mixes are another type and never download.
     */
    @Query(
        """
        UPDATE playlists SET sync_enabled = 0
        WHERE source = 'BOTH' AND type = 'CUSTOM' AND source_id NOT LIKE 'share:%'
          AND keep_offline = 0 AND sync_enabled = 1
        """
    )
    suspend fun leaveOwnPlaylistsUnpicked()

    /**
     * How many of each saved playlist's songs are on the phone, for the Sync tab's lines. Saved is its Save switch, or with
     * [withSynced] (Download mode) switched on for sync: the rule of the Sync tab's own rows. A playlist with no songs here
     * yet has its row too, with zeros.
     */
    @Query(
        """
        SELECT p.id AS playlistId, COUNT(t.id) AS songs, COALESCE(SUM(t.is_downloaded), 0) AS onPhone
        FROM playlists p
        LEFT JOIN playlist_tracks pt ON pt.playlist_id = p.id AND pt.removed_at IS NULL
        LEFT JOIN tracks t ON t.id = pt.track_id
        WHERE p.keep_offline = 1 OR (:withSynced AND p.sync_enabled = 1)
        GROUP BY p.id
        """
    )
    fun observeSavedSongsOnPhone(withSynced: Boolean): Flow<List<SavedSongsOnPhone>>

    /** The playlist page's Download switch (#474). Never touches sync_enabled. */
    @Query("UPDATE playlists SET keep_offline = :on WHERE id = :playlistId")
    suspend fun setKeepOffline(playlistId: Long, on: Boolean)

    /** Active playlists with the Download switch on: the post-sync sweep queues each one (#474). */
    @Query("SELECT id FROM playlists WHERE keep_offline = 1 AND is_active = 1")
    suspend fun getKeepOfflinePlaylistIds(): List<Long>

    /**
     * One-shot data migration: hide every YouTube playlist that currently
     * has zero linked tracks. Cleans up stale "My Mix N" rows left over
     * from syncs that ran while sync_enabled was false — they were created
     * as playlist shells but never populated with tracks, then kept
     * cluttering the Home screen indefinitely because the feed rotated
     * past them. Future DiffWorker runs re-activate any such row if the
     * same mix reappears in a later snapshot.
     *
     * @return the number of rows hidden.
     */
    @Query(
        """
        UPDATE playlists SET is_active = 0
        WHERE source = 'YOUTUBE' AND is_active = 1
          AND id NOT IN (
              SELECT playlist_id FROM playlist_tracks
              WHERE removed_at IS NULL
          )
        """
    )
    suspend fun hideEmptyYouTubePlaylists(): Int

    /** All sync-enabled playlists for a given source. Used by the sync
     *  pipeline to skip disabled playlists. */
    @Query("SELECT * FROM playlists WHERE source = :source AND is_active = 1 AND sync_enabled = 1")
    suspend fun getSyncEnabledPlaylists(source: MusicSource): List<PlaylistEntity>

    /**
     * Soft-deactivate playlists from [source] whose [source_id] isn't in
     * [currentSourceIds]. Used after a sync to hide playlists that rotated
     * off the remote's home feed (e.g. a YouTube Music Home Mix that isn't
     * surfaced today). The rows stay in the DB with their track links
     * intact, so the playlist can be cheaply revived if it reappears
     * later — see [reactivateById]. Returns the number of rows flipped.
     *
     * The "missing" set is worked out in memory and written by id in chunks.
     * It used to be one `source_id NOT IN (:currentSourceIds)` UPDATE, which
     * binds a variable per id: past 999 (the library walk allows 2000) it
     * threw "too many SQL variables" on API 26-30, the caller caught it, and
     * deactivation silently never ran. A NOT IN can't simply be chunked: each
     * chunk would hide the rows the other chunks list.
     */
    @Transaction
    suspend fun deactivateMissingForSource(
        source: MusicSource,
        currentSourceIds: List<String>,
    ): Int {
        val current = currentSourceIds.toHashSet()
        val missing = getActivePlaylistsBySource(source)
            .filter { it.sourceId !in current }
            .map { it.id }
        return deactivateByIdsChunked(missing)
    }

    /** Flip every still-active row in [ids] to inactive. Use [deactivateByIdsChunked]. */
    @Query("UPDATE playlists SET is_active = 0 WHERE is_active = 1 AND id IN (:ids)")
    suspend fun deactivateByIdsRaw(ids: List<Long>): Int

    /** Bind-safe [deactivateByIdsRaw]; returns the total number of rows flipped. */
    suspend fun deactivateByIdsChunked(ids: List<Long>): Int {
        var flipped = 0
        ids.chunkedForBindWrite { flipped += deactivateByIdsRaw(it) }
        return flipped
    }

    /**
     * Whether any ACTIVE YouTube row of [type] exists, split on whether it is
     * a saved album ([SAVED_ALBUM], the one rule: for a YouTube row, a
     * `MPREb_…` browse id): saved albums and library playlists are both typed
     * CUSTOM but come from different listings. The sync fetch asks this when
     * a library-level listing comes back Empty. A logged-out (expired-cookie)
     * browse returns an empty library rather than an error, so "the listing
     * is empty but we hold active rows of that kind" is read as an incomplete
     * inventory instead of letting REFRESH hide the user's whole YouTube library.
     */
    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM playlists p
            WHERE p.source = 'YOUTUBE' AND p.is_active = 1 AND p.type = :type
              AND """ + SAVED_ALBUM + """ = :savedAlbums
        )
        """
    )
    suspend fun hasActiveYouTubeRows(type: PlaylistType, savedAlbums: Boolean): Boolean

    /** Every row keyed one of [sourceIds] (at most one each: the key is unique). Keep it to a page. */
    @Query("SELECT * FROM playlists WHERE source_id IN (:sourceIds)")
    suspend fun findBySourceIds(sourceIds: List<String>): List<PlaylistEntity>

    /**
     * Notes when a pasted Spotify album (source BOTH, `album:spotify:` key) was taken out, in its
     * otherwise unused `snapshot_id` (the sync stamps only its own rows): `removed:<epoch ms>`. Saved
     * on Spotify after that moment, the album comes back with the sync
     * ([com.stash.core.data.sync.removedAtOf]); saved before it, it stays out. Any other row: no-op.
     */
    @Query(
        """
        UPDATE playlists SET snapshot_id = 'removed:' || :nowMs
        WHERE id = :playlistId AND source = 'BOTH' AND source_id LIKE 'album:spotify:%'
        """
    )
    suspend fun markPastedSpotifyAlbumRemoved(playlistId: Long, nowMs: Long): Int

    /**
     * A removed pasted Spotify album the listener saved on Spotify since: the sync's own from now on
     * (source SPOTIFY), no longer taken out, its removal note dropped. The diff shows it again when it
     * mirrors the album's songs.
     */
    @Query(
        """
        UPDATE playlists SET source = 'SPOTIFY', user_hidden = 0, snapshot_id = NULL
        WHERE id = :playlistId AND source = 'BOTH' AND source_id LIKE 'album:spotify:%'
        """
    )
    suspend fun returnToSpotifySync(playlistId: Long): Int

    /**
     * Makes a synced Spotify album the listener's own save in Stash (source BOTH), as a pasted link
     * makes one: the sync then never reads, rewrites or hides it. For a link pasted for an album the
     * listener had taken out, or that the sync had hidden.
     */
    @Query("UPDATE playlists SET source = 'BOTH' WHERE id = :playlistId AND source = 'SPOTIFY'")
    suspend fun takeIntoStash(playlistId: Long): Int

    /** Flip [is_active] back to 1 for a specific playlist id. Paired with
     *  [deactivateMissingForSource] so a rotating home-feed mix that
     *  returns tomorrow re-surfaces on the Home screen instead of
     *  remaining silently hidden. */
    @Query("UPDATE playlists SET is_active = 1 WHERE id = :playlistId AND is_active = 0")
    suspend fun reactivateById(playlistId: Long): Int

    /**
     * Take a playlist out of the library, or put it back (the account page's
     * "In your library"). Out is inactive, which every surface already leaves
     * out, and off Home; sync leaves a hidden playlist alone. Back in shows it
     * again; the next sync re-hides it as usual if the account no longer has it.
     */
    @Query(
        """
        UPDATE playlists SET
            user_hidden = :hidden,
            is_active = CASE WHEN :hidden THEN 0 ELSE 1 END,
            pinned_to_home_at = CASE WHEN :hidden THEN NULL ELSE pinned_to_home_at END
        WHERE id = :playlistId
        """
    )
    suspend fun setUserHidden(playlistId: Long, hidden: Boolean)

    /** A mix's Stack switch ([PlaylistEntity.stackSongs]). */
    @Query("UPDATE playlists SET stack_songs = :on WHERE id = :playlistId")
    suspend fun setStackSongs(playlistId: Long, on: Boolean)

    /** Every service mix, in or out of the library. */
    @Query("SELECT * FROM playlists WHERE type = 'DAILY_MIX'")
    suspend fun getMixPlaylists(): List<PlaylistEntity>

    /**
     * Set [is_active] on one playlist, either direction. Used by app-managed
     * surfaces (e.g. [com.stash.core.data.mix.LastFmRecommendationSource]) that
     * hide their playlist without hard-deleting it — the same pattern as
     * [setActiveForBuiltinMixes], scoped to a single row.
     */
    @Query("UPDATE playlists SET is_active = :active WHERE id = :playlistId")
    suspend fun setActiveById(playlistId: Long, active: Boolean)

    /**
     * Re-file a playlist under the type today's snapshot reports.
     *
     * `type` used to be write-once — whichever fetch pass saw the `source_id`
     * first owned it forever. A playlist the Spotify home-feed mix pass had
     * filed as DAILY_MIX therefore never returned to the Library Playlists
     * tab, no matter how many syncs saw it as the user's own (issue #437).
     *
     * [mixNumber] travels with the type: it only means anything for a mix, so
     * a row leaving DAILY_MIX must not keep a stale ordinal.
     */
    @Query("UPDATE playlists SET type = :type, mix_number = :mixNumber WHERE id = :playlistId")
    suspend fun updateType(playlistId: Long, type: PlaylistType, mixNumber: Int?)

    // ── Custom playlist management ──────────────────────────────────────

    /** Get the next available position for appending a track to a playlist. */
    @Query("SELECT COALESCE(MAX(position), -1) + 1 FROM playlist_tracks WHERE playlist_id = :playlistId AND removed_at IS NULL")
    suspend fun getNextPosition(playlistId: Long): Int

    /**
     * All user-created custom playlists (source = BOTH means local): the "Add to playlist"
     * pickers. A saved album ([SAVED_ALBUM]) is a release, not a list to add songs to, so it
     * stays out (owner, 2026-11-02).
     */
    @Query(
        """
        SELECT p.* FROM playlists p WHERE p.type = 'CUSTOM' AND p.source = 'BOTH' AND p.is_active = 1
          AND NOT """ + SAVED_ALBUM + """
          AND p.id NOT IN (SELECT playlist_id FROM shared_mixes WHERE role = 'FOLLOWER' AND status = 'ACTIVE')
        ORDER BY p.name ASC
        """
    )
    fun getUserCreatedPlaylists(): Flow<List<PlaylistEntity>>

    /**
     * Library › Albums' rows: every active saved album ([SAVED_ALBUM]) with its songs counted and
     * named ([SavedAlbumRow]). One row per saved copy; merging copies of one album and Download
     * mode's rule are [com.stash.core.data.album.SavedAlbums.forLibrary]'s.
     *
     * Its songs are what the album page lists in Stream only: live memberships, blocked songs left
     * out, and a song counted once however many rows hold it ([SavedAlbumSlot]: a copy already on
     * the phone is linked beside the song's own row when the album downloads). A song is on the
     * phone when one of its rows is (`is_downloaded`, what Download mode lists,
     * [com.stash.core.data.repository.MusicRepository.getShownTracksByPlaylist]), and explicit when
     * one of its rows is marked so (a clean edition has no explicit song).
     *
     * The songs' artists and titles come in no set order (SQLite doesn't promise GROUP_CONCAT's):
     * they're only compared as a set. The album's order is the page's ([TrackDao.getByPlaylist]).
     */
    @Query(
        """
        SELECT p.id AS id, p.name AS name, p.source AS source, p.source_id AS sourceId,
               p.art_url AS artUrl, p.date_added AS dateAdded,
               COUNT(m.playlist_id) AS trackCount,
               COALESCE(SUM(m.on_phone), 0) AS downloadedCount,
               COALESCE(SUM(m.is_explicit), 0) AS explicitCount,
               GROUP_CONCAT(m.artist, char(31)) AS artists,
               GROUP_CONCAT(m.title, char(31)) AS titles
        FROM playlists p
        LEFT JOIN (
            SELECT pt.playlist_id AS playlist_id,
                   MIN(t.artist) AS artist, MIN(t.title) AS title,
                   MAX(t.is_downloaded = 1) AS on_phone,
                   MAX(t.explicit = 1) AS is_explicit
            FROM playlist_tracks pt
            INNER JOIN playlists p ON p.id = pt.playlist_id
            INNER JOIN tracks t ON t.id = pt.track_id
            WHERE pt.removed_at IS NULL
              AND p.is_active = 1
              AND """ + SAVED_ALBUM + """
              AND NOT EXISTS (
                  SELECT 1 FROM track_blocklist bl
                  WHERE bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
                     OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
                     OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
              )
            -- One row per song: its own row and a copy linked beside it fill one slot.
            GROUP BY pt.playlist_id, pt.position, t.canonical_title, t.canonical_artist
        ) m ON m.playlist_id = p.id
        WHERE p.is_active = 1
          AND """ + SAVED_ALBUM + """
        GROUP BY p.id
        ORDER BY p.date_added DESC, p.id DESC
        """
    )
    fun observeSavedAlbums(): Flow<List<SavedAlbumRow>>

    /**
     * [playlistId]'s live memberships with the song slot each fills, when it is a saved album
     * ([SAVED_ALBUM]); empty for any other playlist. What collapses a saved album's copies to one
     * row per song ([com.stash.core.data.album.SavedAlbums.oneRowPerSong]).
     */
    @Query(
        """
        SELECT pt.track_id AS trackId, pt.position AS position,
               t.canonical_title AS canonicalTitle, t.canonical_artist AS canonicalArtist
        FROM playlist_tracks pt
        INNER JOIN playlists p ON p.id = pt.playlist_id
        INNER JOIN tracks t ON t.id = pt.track_id
        WHERE pt.playlist_id = :playlistId
          AND pt.removed_at IS NULL
          AND """ + SAVED_ALBUM + """
        """
    )
    fun observeSavedAlbumSlots(playlistId: Long): Flow<List<SavedAlbumSlot>>

    /**
     * Whether [playlistId] is a saved album ([SAVED_ALBUM]). Reads the playlists table only, so a
     * song's write (a download landing) never re-runs it.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM playlists p WHERE p.id = :playlistId AND " + SAVED_ALBUM + ")")
    fun observeIsSavedAlbum(playlistId: Long): Flow<Boolean>

    /**
     * v0.9.23 — playlists the user can pick as a destination for
     * "Save to Playlist." Includes custom playlists AND imported
     * Spotify / YT Music CUSTOM playlists (issue #42), excludes
     * system surfaces the user shouldn't add tracks to directly
     * (Stash Mix recipes, Downloads Mix, daily mixes/liked songs).
     * LIKED_SONGS is intentionally not pickable here — Like is a
     * separate first-class action.
     *
     * v0.9.25 fix — visibility mirrors [getAllVisible]'s Home/Library
     * rule: a playlist is pickable if either (a) its sync toggle is
     * on, OR (b) it already has at least one downloaded track. This
     * matches the established invariant that "playlists you've invested
     * in stay visible regardless of sync_enabled." `source = 'BOTH'`
     * (Stash-native customs) is included as a defensive third arm so
     * brand-new empty custom playlists are always pickable as a save
     * destination, even before they have tracks.
     *
     * A saved album ([SAVED_ALBUM]) is never a destination (owner, 2026-11-02).
     */
    @Query(
        """
        SELECT p.* FROM playlists p
        WHERE p.is_active = 1
          AND p.type IN ('CUSTOM')
          AND NOT """ + SAVED_ALBUM + """
          -- An active followed shared mix is read-only (spec §6).
          AND p.id NOT IN (SELECT playlist_id FROM shared_mixes WHERE role = 'FOLLOWER' AND status = 'ACTIVE')
          AND (
              p.source = 'BOTH'
              OR p.sync_enabled = 1
              OR EXISTS (
                  SELECT 1 FROM playlist_tracks pt
                  JOIN tracks t ON pt.track_id = t.id
                  WHERE pt.playlist_id = p.id
                    AND pt.removed_at IS NULL
                    AND (t.is_downloaded = 1 OR t.source = 'CLOUD')
              )
          )
        ORDER BY
          CASE WHEN p.source = 'BOTH' THEN 0 ELSE 1 END,
          p.name ASC
        """
    )
    fun getPickablePlaylists(): Flow<List<PlaylistEntity>>

    /**
     * Soft-delete a single track from a playlist.
     *
     * `removed_at` is an epoch-millis [java.time.Instant] column. This used to
     * write SQL `CURRENT_TIMESTAMP`, i.e. TEXT like '2026-10-11 12:34:56',
     * which Room reads back with getLong as the leading digits —
     * `Instant.ofEpochMilli(2026)` — and which was copied verbatim into undo
     * points and backups. Only `IS NULL` reads it today; anything ordering or
     * windowing on it would have been wrong.
     */
    suspend fun softDeleteTrackFromPlaylist(playlistId: Long, trackId: Long) =
        softDeleteTrackFromPlaylistAt(playlistId, trackId, System.currentTimeMillis())

    @Query("UPDATE playlist_tracks SET removed_at = :removedAtMs WHERE playlist_id = :playlistId AND track_id = :trackId AND removed_at IS NULL")
    suspend fun softDeleteTrackFromPlaylistAt(playlistId: Long, trackId: Long, removedAtMs: Long)

    /**
     * Returns DISTINCT track ids that appear in any of the given playlists.
     * Used by [com.stash.core.data.sync.workers.StashMixRefreshWorker]'s
     * single-recipe refresh path to seed `excludeIds` from the user's
     * currently-materialized OTHER mixes — without this, a manual refresh
     * of one mix sees an empty exclude set and naturally produces overlap
     * with the others (the very symptom PR 3's batch-mode dedup was meant
     * to fix).
     */
    @Query("SELECT DISTINCT track_id FROM playlist_tracks WHERE playlist_id IN (:playlistIds)")
    suspend fun getTrackIdsForPlaylists(playlistIds: List<Long>): List<Long>

    /**
     * The CURRENT ordered (by position) track ids of a single playlist,
     * excluding soft-removed rows. Used by
     * [com.stash.core.data.sync.workers.StashMixRefreshWorker.materializeMix]
     * to detect a no-op refresh: if the ordered list it is about to write
     * equals this, the destructive clear + reinsert (and the visible track
     * flash it causes) is skipped. Order matters — the comparison is
     * element-wise.
     */
    @Query(
        "SELECT track_id FROM playlist_tracks " +
            "WHERE playlist_id = :playlistId AND removed_at IS NULL " +
            "ORDER BY position ASC",
    )
    suspend fun getOrderedTrackIdsForPlaylist(playlistId: Long): List<Long>

    /**
     * Like [DiscoveryQueueDao.getDoneTrackIdsForRecipe] but also returns
     * ids whose track row is stream-only (`is_streamable = 1`, no
     * `is_downloaded`). The Stash Mix streaming-first rollout (v0.9.37)
     * inserts stream-only stubs from `StashDiscoveryWorker`;
     * [com.stash.core.data.sync.workers.StashMixRefreshWorker.materializeMix]
     * must surface both downloaded and streamable tracks when assembling
     * the Mix, so the rotating playlists keep filling even when new
     * discoveries never land on disk.
     *
     * Mirrors the existing query's INNER JOIN + status / track_id filters
     * exactly — the only difference is the OR-relaxed track predicate
     * (`is_downloaded = 1 OR is_streamable = 1`). The original method is
     * preserved for non-Mix callers; this one is materializer-only.
     */
    @Query(
        """
        SELECT dq.track_id FROM discovery_queue dq
        INNER JOIN tracks t ON t.id = dq.track_id
        WHERE dq.recipe_id = :recipeId
          AND dq.status = 'DONE'
          AND dq.track_id IS NOT NULL
          AND (t.is_downloaded = 1 OR t.is_streamable = 1)
        ORDER BY dq.completed_at DESC
        """
    )
    suspend fun getStreamableOrDoneTrackIdsForRecipe(recipeId: Long): List<Long>

    /** Diagnostics: active playlists counted per source + type. */
    @Query(
        """
        SELECT p.source AS source, p.type AS type, COUNT(*) AS total,
               SUM(p.sync_enabled) AS switchedOn,
               SUM(p.last_synced IS NULL) AS neverSynced,
               SUM(NOT EXISTS (
                   SELECT 1 FROM playlist_tracks pt
                   WHERE pt.playlist_id = p.id AND pt.removed_at IS NULL
               )) AS empty
        FROM playlists p
        WHERE p.is_active = 1
        GROUP BY p.source, p.type
        ORDER BY p.source, p.type
        """
    )
    suspend fun diagnosticsCounts(): List<PlaylistDiagnosticsRow>

    /** Diagnostics: playlists marked inactive (gone upstream or unfollowed). */
    @Query("SELECT COUNT(*) FROM playlists WHERE is_active = 0")
    suspend fun inactiveCount(): Int
}
