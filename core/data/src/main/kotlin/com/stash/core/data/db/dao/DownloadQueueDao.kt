package com.stash.core.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.ColumnInfo
import androidx.room.Transaction
import com.stash.core.data.db.chunkedForBind
import com.stash.core.data.db.chunkedForBindWrite
import com.stash.core.data.db.entity.DownloadQueueEntity
import com.stash.core.model.DownloadFailureType
import com.stash.core.model.DownloadStatus
import kotlinx.coroutines.flow.Flow

/** Room projection for status count diagnostic query. */
data class StatusCount(
    val status: String,
    @ColumnInfo(name = "COUNT(*)") val count: Int,
)

/** Room projection for source count diagnostic query. */
data class SourceCount(
    val source: String,
    val cnt: Int,
)

/** Joined queue/track row used by the download-management screen. */
data class DownloadManagementRow(
    val queueId: Long,
    val trackId: Long,
    val title: String,
    val artist: String,
    val album: String,
    val albumArtUrl: String?,
    val status: DownloadStatus,
    val retryCount: Int,
    val errorMessage: String?,
    val failureType: DownloadFailureType,
    val createdAt: Long,
    val completedAt: Long?,
    /** The sync that queued it, or null: a download the user asked for. Online mode never downloads a sync's rows. */
    val syncId: Long? = null,
)

/**
 * A playlist `p` that downloads its own songs, outside any sync: kept on the phone
 * (`keep_offline`, the playlist page's Download button), or a followed mix with
 * "Download this mix" on (`sync_enabled`, while the follow is ACTIVE: the page shows
 * that switch only then). Once the owner stops sharing, the mix is an ordinary
 * playlist with the page's own button, and its `sync_enabled` downloads only through
 * a sync, like any playlist's (#532). Active playlists only. The subquery's columns
 * are qualified, like [WANTED_BY_A_PLAYLIST]'s.
 */
private const val DOWNLOADS_ITS_SONGS = """
    p.is_active = 1
    AND (p.keep_offline = 1 OR (p.sync_enabled = 1 AND p.id IN (
        SELECT sm.playlist_id FROM shared_mixes sm WHERE sm.role = 'FOLLOWER' AND sm.status = 'ACTIVE'
    )))
"""

/**
 * A song still in a playlist that downloads it ([DOWNLOADS_ITS_SONGS]), by a live
 * membership: the same "still wanted" rule [DownloadQueueDao.cancelWaitingForPlaylist]
 * spares rows by.
 *
 * Every column inside the subquery is qualified, so the bare `track_id` resolves
 * to download_queue in the query this is pasted into.
 */
private const val WANTED_BY_A_PLAYLIST = """
    (track_id IN (
        SELECT pt.track_id FROM playlist_tracks pt
        INNER JOIN playlists p ON p.id = pt.playlist_id
        WHERE pt.removed_at IS NULL
          AND """ + DOWNLOADS_ITS_SONGS + """
    ))
"""

/**
 * A discovery row (no sync run) the user asked for, the only kind a background
 * download takes (#532): a tap (`user_requested`: a song, an album's or a
 * selection's Download, a Retry, Library Health's "Download N again"), or a song
 * a playlist downloads ([WANTED_BY_A_PLAYLIST]).
 *
 * Any other discovery row is a leftover: one Library Health's Verify filed, a tap
 * or a playlist download from before taps were marked (v0.9.110), a retired Stash
 * Mix discovery, a song since taken out of its kept playlist. v0.9.110 downloaded
 * those at every app start, Stream-only included.
 */
private const val ASKED_FOR = "(user_requested = 1 OR " + WANTED_BY_A_PLAYLIST + ")"

/**
 * A sync row a sync still downloads: its song sits in a switched-on, active playlist
 * or mix (the rule [DownloadQueueDao.getAllPendingBySources] takes sync rows by).
 */
private const val WANTED_BY_A_SYNC = """
    (sync_id IS NOT NULL AND track_id IN (
        SELECT pt.track_id FROM playlist_tracks pt
        INNER JOIN playlists p ON p.id = pt.playlist_id
        WHERE pt.removed_at IS NULL
          AND p.sync_enabled = 1
          AND p.is_active = 1
          AND p.type != 'STASH_MIX'
    ))
"""

/**
 * The track `t` may download for a sync with these connected `:sources`: its own service is
 * connected, it is a SoundCloud upload with SoundCloud connected, or a switched-on, active playlist
 * that holds it is a connected service's or Stash's own (`:sources` always has BOTH).
 *
 * A song's own service only says where Stash first saw it. One known from Spotify that joins a YouTube
 * playlist keeps its Spotify row, and with Spotify not connected it sat in the playlist without a file and
 * never showed in Downloads (ParaliyzedEvo/Stash#481); a YouTube stream added to a Spotify playlist, or
 * liked, did the same with only Spotify connected. Neither kind needs its service's login to download.
 */
private const val FROM_A_CONNECTED_SOURCE = """
    ((t.source IN (:sources) AND t.soundcloud_id IS NULL)
     OR (t.soundcloud_id IS NOT NULL AND 'SOUNDCLOUD' IN (:sources))
     OR (t.source IN ('SPOTIFY', 'YOUTUBE') AND t.soundcloud_id IS NULL AND EXISTS (
         SELECT 1 FROM playlist_tracks own_pt
         INNER JOIN playlists own_p ON own_p.id = own_pt.playlist_id
         WHERE own_pt.track_id = t.id
           AND own_pt.removed_at IS NULL
           AND own_p.source IN (:sources)
           AND own_p.sync_enabled = 1
           AND own_p.is_active = 1
           AND own_p.type != 'STASH_MIX'
     )))
"""

/**
 * The rows a sync's download step takes, past the status, source and blocklist checks
 * ([DownloadQueueDao.getAllPendingBySources], [DownloadQueueDao.getRetryableBySources]), and
 * the resume run with them ([DownloadQueueDao.hasResumableSyncDownload]). One text, so the
 * three can't drift apart. `dq` is the queue row, `t` its track.
 */
private const val TAKEN_BY_A_SYNC_DOWNLOAD = """
          -- A track the user asked for by hand (Library & Storage ->
          -- "Re-download missing") carries no sync run and need not sit in a
          -- synced playlist: the ask IS the authorisation. Every other row
          -- still needs both, so the automatic requeue can never widen.
          (
            dq.user_requested = 1
            OR (
              dq.sync_id IS NOT NULL
              AND EXISTS (
              SELECT 1 FROM playlist_tracks pt
              INNER JOIN playlists p ON p.id = pt.playlist_id
              WHERE pt.track_id = t.id
                AND pt.removed_at IS NULL
                AND p.sync_enabled = 1
                -- Must also be ACTIVE (visible in the Sync UI). A playlist
                -- can be sync_enabled=1 yet is_active=0 — e.g. a YouTube
                -- daily mix force-enabled by the one-shot migration, then
                -- rotated out of the feed. Hidden from the UI (so the user
                -- can't toggle it off) but it kept downloading (observed:
                -- Replay Mix queued 90 tracks). Mirrors the is_active=1
                -- guard in PlaylistDao.getSyncEnabledPlaylists.
                AND p.is_active = 1
                -- A mix counts only when its switch is on, exactly like a
                -- playlist: the arm above already requires sync_enabled = 1, and
                -- discovered mixes start switched off (#368 — auto-enabled mixes
                -- once pulled thousands of tracks nobody asked for, refreshed on
                -- every rotation). Stash Mixes are local recipes with no switch
                -- and never download.
                AND p.type != 'STASH_MIX'
              )
            )
          )
"""

/** The track is blocked ("Delete and block forever"): no download takes it. */
private const val BLOCKED_TRACK = """
    EXISTS (
        SELECT 1 FROM track_blocklist bl
        WHERE bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
           OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
           OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
    )
"""

/**
 * What a cancelled (SKIPPED) row keeps in `error_message`, which it has no other use for, when
 * the user cancelled that one song on its own (Downloads, the song's Cancel): the song stays out
 * ([KEPT_OUT]) until the user asks for it again (its Retry, a tap on the song).
 *
 * Clear queue writes no mark. It stops what was queued and nothing more: a song it cancelled is
 * simply not downloaded, so a playlist's Download queues it again, and so does the next sync (its
 * requeue in Download mode, a kept playlist's pass after it), though not the sync already running
 * ([CANCELLED_DURING_SYNC]). A followed mix in Stream-only mode has no such pass: its Download
 * button ("Download N more") or the mix's next update queues the song. A cancel from before the
 * mark existed gets it once if it was a lone cancel, not one row of a Clear queue
 * ([com.stash.core.data.db.LoneCancelBackfill]).
 */
const val KEPT_OUT_MARK = "cancel:kept_out"

/** A song the user cancelled on its own ([KEPT_OUT_MARK]). `dq` is its queue row. */
private const val KEPT_OUT = "(dq.status = 'SKIPPED' AND dq.error_message = '" + KEPT_OUT_MARK + "')"

/**
 * A song cancelled while the sync `:runningSync` runs (after it started): that sync's own passes
 * (its requeue, the kept playlists' pass at its end) leave the song alone. Without it a Clear queue
 * tapped during a sync was undone seconds later by that same sync. The next sync queues the song
 * again. A null `:runningSync` (the user's own Download, a followed mix) matches nothing, so those
 * queue the song at once. `dq` is its queue row.
 */
private const val CANCELLED_DURING_SYNC = """
    (dq.status = 'SKIPPED'
     AND dq.completed_at >= (SELECT sh.started_at FROM sync_history sh WHERE sh.id = :runningSync))
"""

/**
 * Data-access object for [DownloadQueueEntity].
 *
 * Manages the download work queue with insert, status updates,
 * retry tracking, and cleanup operations.
 */
@Dao
interface DownloadQueueDao {

    // ── Inserts ─────────────────────────────────────────────────────────

    /** Insert a single download queue entry. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: DownloadQueueEntity): Long

    /** Insert multiple download queue entries. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entries: List<DownloadQueueEntity>): List<Long>

    // ── Queries ─────────────────────────────────────────────────────────

    /** Reactive stream of pending downloads, ordered by creation time. */
    @Query("SELECT * FROM download_queue WHERE status = 'PENDING' ORDER BY created_at ASC")
    fun getPending(): Flow<List<DownloadQueueEntity>>

    /** Reactive stream of downloads filtered by [status]. */
    @Query("SELECT * FROM download_queue WHERE status = :status ORDER BY created_at ASC")
    fun getByStatus(status: DownloadStatus): Flow<List<DownloadQueueEntity>>

    /** Active queue, including deliberate lossless deferrals, oldest first.
     *  Bounded: a full-library sync queues thousands of rows and this feed
     *  re-emits on every queue write — an unbounded join would rebuild the
     *  whole list each tick. 500 is far past what the screen can scroll.
     *
     *  Only rows a download will take: a running one, or a waiting one someone
     *  asked for ([ASKED_FOR]) or a sync still wants ([WANTED_BY_A_SYNC]), whose
     *  song isn't blocked. Anything else (a playlist switched off, a blocked song,
     *  a leftover from an older version) sat in "Up next" forever. */
    @Transaction
    @Query("""
        SELECT dq.id AS queueId, dq.track_id AS trackId,
               t.title, t.artist, t.album, t.album_art_url AS albumArtUrl,
               dq.status, dq.retry_count AS retryCount,
               dq.error_message AS errorMessage, dq.failure_type AS failureType,
               dq.created_at AS createdAt, dq.completed_at AS completedAt,
               dq.sync_id AS syncId
          FROM download_queue dq
          INNER JOIN tracks t ON t.id = dq.track_id
         WHERE dq.status = 'IN_PROGRESS'
            OR (dq.status IN ('PENDING', 'WAITING_FOR_LOSSLESS')
                AND (""" + ASKED_FOR + " OR " + WANTED_BY_A_SYNC + """)
                AND NOT """ + BLOCKED_TRACK + """)
         ORDER BY dq.created_at ASC, dq.id ASC
         LIMIT 500
    """)
    fun observeActiveDownloadRows(): Flow<List<DownloadManagementRow>>

    /** Every row a download could still take or is running: what Clear queue cancels. */
    @Query("SELECT id FROM download_queue WHERE status IN ('PENDING', 'IN_PROGRESS', 'WAITING_FOR_LOSSLESS')")
    suspend fun activeIds(): List<Long>

    /** The rows marked downloading, live or not. */
    @Query("SELECT id FROM download_queue WHERE status = 'IN_PROGRESS'")
    suspend fun inProgressIds(): List<Long>

    /** Terminal download history, newest first and bounded for UI consumption. */
    @Query("""
        SELECT dq.id AS queueId, dq.track_id AS trackId,
               t.title, t.artist, t.album, t.album_art_url AS albumArtUrl,
               dq.status, dq.retry_count AS retryCount,
               dq.error_message AS errorMessage, dq.failure_type AS failureType,
               dq.created_at AS createdAt, dq.completed_at AS completedAt,
               dq.sync_id AS syncId
          FROM download_queue dq
          INNER JOIN tracks t ON t.id = dq.track_id
         WHERE dq.status IN ('COMPLETED', 'FAILED', 'SKIPPED')
         ORDER BY COALESCE(dq.completed_at, dq.created_at) DESC, dq.id DESC
         LIMIT :limit
    """)
    fun observeDownloadHistory(limit: Int): Flow<List<DownloadManagementRow>>

    /** Find a download queue entry by the associated track ID. */
    @Query("SELECT * FROM download_queue WHERE track_id = :trackId LIMIT 1")
    suspend fun getByTrackId(trackId: Long): DownloadQueueEntity?

    /** Whether the user asked by hand for [trackId] to download: a queue row of theirs (`user_requested`), in any state. */
    @Query("SELECT EXISTS(SELECT 1 FROM download_queue WHERE track_id = :trackId AND user_requested = 1)")
    suspend fun hasUserRequest(trackId: Long): Boolean

    /**
     * Whether [trackId] has a row a bulk "download this playlist" must leave
     * alone: waiting or running, failed (its retries and the Failed downloads
     * screen own it), or cancelled by the user on its own ([KEPT_OUT_MARK]). The
     * rows [getUnqueuedTrackIds] already counts as queued, plus WAITING_FOR_LOSSLESS.
     * A song Clear queue cancelled is not among them: it is queued again, and
     * [dropStoppedCancels] takes its cancelled row out of History; unless it was
     * cancelled during [runningSync], the sync this pass belongs to
     * ([CANCELLED_DURING_SYNC]; null for the user's own Download). Checks EVERY row:
     * [getByTrackId]'s LIMIT 1 answers with the oldest, so one old FAILED row
     * let a re-queue add a fresh row on every call (#474's per-sync sweep).
     */
    @Query("""
        SELECT EXISTS(
            SELECT 1 FROM download_queue dq WHERE dq.track_id = :trackId
              AND (dq.status IN ('PENDING', 'IN_PROGRESS', 'WAITING_FOR_LOSSLESS', 'FAILED')
                   OR """ + KEPT_OUT + """ OR """ + CANCELLED_DURING_SYNC + """)
        )
    """)
    suspend fun hasRowToLeaveAlone(trackId: Long, runningSync: Long? = null): Boolean

    /**
     * The cancelled rows of [trackIds] that only stopped an attempt (Clear queue, or a cancel from
     * before [KEPT_OUT_MARK]), dropped when those songs are queued again. Left in place, History
     * kept listing a song as cancelled, with its Retry, while it was queued or done.
     */
    @Query("""
        DELETE FROM download_queue
         WHERE track_id IN (:trackIds)
           AND status = 'SKIPPED'
           AND COALESCE(error_message, '') != '""" + KEPT_OUT_MARK + """'
    """)
    suspend fun dropStoppedCancelsRaw(trackIds: List<Long>): Int

    /** [dropStoppedCancelsRaw], chunked: a whole playlist or a sync's requeue can pass thousands (#337). */
    suspend fun dropStoppedCancels(trackIds: List<Long>) =
        trackIds.chunkedForBindWrite { dropStoppedCancelsRaw(it) }

    /**
     * Of [trackIds], the songs a re-queue leaves alone, read at once: [hasRowToLeaveAlone]'s rule,
     * where a WAITING_FOR_LOSSLESS row counts only with [leaveWaiting] (the sync's requeue,
     * [getUnqueuedTrackIds], has never counted one).
     */
    @Query("""
        SELECT DISTINCT dq.track_id FROM download_queue dq
         WHERE dq.track_id IN (:trackIds)
           AND (dq.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
                OR (:leaveWaiting AND dq.status = 'WAITING_FOR_LOSSLESS')
                OR """ + KEPT_OUT + """ OR """ + CANCELLED_DURING_SYNC + """)
    """)
    suspend fun songsToLeaveAloneRaw(trackIds: List<Long>, runningSync: Long?, leaveWaiting: Boolean): List<Long>

    /** [songsToLeaveAloneRaw] over any number of songs (chunked for the bind cap). */
    suspend fun songsToLeaveAlone(trackIds: List<Long>, runningSync: Long?, leaveWaiting: Boolean = true): Set<Long> =
        trackIds.chunkedForBind { songsToLeaveAloneRaw(it, runningSync, leaveWaiting) }.toSet()

    /** The songs of [trackIds] whose stopped cancel ([dropStoppedCancelsRaw]'s rows) was the user's own ask. */
    @Query("""
        SELECT DISTINCT track_id FROM download_queue
         WHERE track_id IN (:trackIds)
           AND status = 'SKIPPED'
           AND user_requested = 1
           AND COALESCE(error_message, '') != '""" + KEPT_OUT_MARK + """'
    """)
    suspend fun stoppedAsksRaw(trackIds: List<Long>): List<Long>

    /**
     * Files [entries] (one new row per song), as a playlist's Download and a sync's requeue do, in
     * one transaction. Returns how many went in.
     *
     * - Each song is checked again here ([songsToLeaveAlone]): a Retry in History or a tap can
     *   give it a live row after the caller looked, and two live rows let two runners take it.
     * - The stopped cancels of the songs that go are dropped ([dropStoppedCancels]), so History
     *   doesn't list them as cancelled while they download.
     * - A song the user had asked for by hand (a tap's row that Clear queue stopped) keeps that ask
     *   on its new row (`user_requested`): turning a playlist off still spares it
     *   ([cancelWaitingForPlaylist]), and the orphan sweep still keeps its file.
     */
    @Transaction
    suspend fun queueSongs(
        entries: List<DownloadQueueEntity>,
        runningSync: Long?,
        leaveWaiting: Boolean = true,
    ): Int {
        val leave = songsToLeaveAlone(entries.map { it.trackId }, runningSync, leaveWaiting)
        val going = entries.filter { it.trackId !in leave }
        if (going.isEmpty()) return 0
        val ids = going.map { it.trackId }
        val asked = ids.chunkedForBind { stoppedAsksRaw(it) }.toSet()
        dropStoppedCancels(ids)
        insertAll(going.map { if (it.trackId in asked) it.copy(userRequested = true) else it })
        return going.size
    }

    /**
     * Stream-only mode (#474): the sync's download step never runs there, so a
     * row an earlier Download-mode sync queued for one of [playlistId]'s songs
     * would wait forever. [hasRowToLeaveAlone] counts it as handled, so the
     * playlist's Download switch couldn't queue the song either. This hands those
     * rows to the discovery drain: the ones it would still pick up, PENDING or
     * FAILED with retries left (the same status rule as [pendingDiscoveryDownloads]).
     * They count as asked for there ([ASKED_FOR]): only a kept playlist or a
     * followed mix with Download on queues through here.
     *
     * @return Number of rows moved.
     */
    @Query("""
        UPDATE download_queue SET sync_id = NULL
        WHERE sync_id IS NOT NULL
          AND (status = 'PENDING' OR (status = 'FAILED' AND retry_count < 3))
          AND track_id IN (
              SELECT track_id FROM playlist_tracks
              WHERE playlist_id = :playlistId AND removed_at IS NULL
          )
    """)
    suspend fun moveSyncRowsToDiscovery(playlistId: Long): Int

    /** Reactive count of tracks deferred because no lossless source could serve them. */
    @Query("SELECT COUNT(*) FROM download_queue WHERE status = 'WAITING_FOR_LOSSLESS'")
    fun waitingForLosslessCount(): Flow<Int>

    /**
     * Deferred entries for [LosslessRetryWorker] to re-resolve, which downloads every
     * one it resolves. A sync's own while a playlist the sync downloads still holds the
     * song (the rule [getAllPendingBySources] picks up by), or a row the user asked for
     * ([ASKED_FOR], #532). Switching a playlist off drops only the sync's PENDING rows
     * ([cancelDownloadsWithNoEnabledPlaylist]), so its waits stay until the next
     * reconcile ([deleteOrphanedQueueEntries]), without downloading. A discovery row
     * that stopped being wanted while it waited (its song left a kept playlist, its mix
     * was unfollowed) waits for [cancelLeftoverDiscoveryDownloads] the same way.
     *
     * [streamOnly]: Stream-only mode downloads no sync's songs (#474; the sync's own
     * download step refuses them there), so a sync's row comes back only when the user
     * asked for the song too: a tap (a Retry, a search download left waiting), or a song
     * a kept playlist or a followed mix downloads, which download in either mode. The
     * others keep waiting, for Download mode.
     */
    @Query(
        """
        SELECT * FROM download_queue
        WHERE status = 'WAITING_FOR_LOSSLESS'
          AND (
            (sync_id IS NOT NULL AND :streamOnly = 0 AND track_id IN (
                SELECT pt.track_id FROM playlist_tracks pt
                INNER JOIN playlists p ON p.id = pt.playlist_id
                WHERE pt.removed_at IS NULL
                  AND p.sync_enabled = 1
                  AND p.is_active = 1
                  AND p.type != 'STASH_MIX'
            ))
            OR """ + ASKED_FOR + """
          )
        ORDER BY created_at ASC
        """
    )
    suspend fun waitingForLosslessTracks(streamOnly: Boolean): List<DownloadQueueEntity>

    /** Retrieve all pending downloads for a specific sync run, ordered by creation time. */
    @Query("SELECT * FROM download_queue WHERE sync_id = :syncId AND status = 'PENDING' ORDER BY created_at ASC")
    suspend fun getPendingBySyncId(syncId: Long): List<DownloadQueueEntity>

    /** Retrieve ALL pending downloads whose track is in a currently
     *  sync-enabled playlist, filtered by connected sources. Without
     *  the EXISTS predicate, prior syncs of now-disabled playlists
     *  leak their PENDING rows into every subsequent sync — turning
     *  a 55-track sync into thousands of phantom downloads.
     *  Spotify tracks (no youtube_url) are prioritized. */
    @Query("""
        SELECT dq.* FROM download_queue dq
        INNER JOIN tracks t ON t.id = dq.track_id
        LEFT JOIN track_blocklist bl
            ON bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
            OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
            OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
        WHERE dq.status = 'PENDING'
          AND """ + FROM_A_CONNECTED_SOURCE + """
          AND bl.canonical_key IS NULL
          AND """ + TAKEN_BY_A_SYNC_DOWNLOAD + """
        ORDER BY (CASE WHEN dq.youtube_url IS NULL THEN 0 ELSE 1 END) ASC, dq.created_at ASC
    """)
    suspend fun getAllPendingBySources(sources: List<String>): List<DownloadQueueEntity>

    /**
     * Retrieve failed downloads that should be retried (max 3 attempts),
     * filtered to only include tracks from the given [sources] AND from
     * a currently sync-enabled playlist. Without the playlist predicate,
     * failed entries from disabled playlists keep getting retried every
     * sync forever.
     * Spotify tracks (needing YouTube search) are prioritized first.
     */
    @Query("""
        SELECT dq.* FROM download_queue dq
        INNER JOIN tracks t ON t.id = dq.track_id
        LEFT JOIN track_blocklist bl
            ON bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
            OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
            OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
        WHERE dq.status = 'FAILED' AND dq.retry_count < 3
          AND """ + FROM_A_CONNECTED_SOURCE + """
          AND bl.canonical_key IS NULL
          AND """ + TAKEN_BY_A_SYNC_DOWNLOAD + """
        ORDER BY (CASE WHEN dq.youtube_url IS NULL THEN 0 ELSE 1 END) ASC, dq.created_at ASC
    """)
    suspend fun getRetryableBySources(sources: List<String>): List<DownloadQueueEntity>

    /**
     * Whether a sync's download step has a song waiting for it: a row
     * [getAllPendingBySources] returns. The resume run (DownloadQueueResumer) asks this
     * before it starts, so a start with nothing to download never posts a notification.
     * PENDING only, like [hasPendingDiscoveryDownload] (#474): failed rows
     * ([getRetryableBySources]) ride along when a run has real work, but never start one,
     * or every app start re-ran the whole Failed list. Same joins and checks.
     */
    @Query("""
        SELECT EXISTS(
            SELECT 1 FROM download_queue dq
            INNER JOIN tracks t ON t.id = dq.track_id
            LEFT JOIN track_blocklist bl
                ON bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
                OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
                OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
            WHERE dq.status = 'PENDING'
              AND """ + FROM_A_CONNECTED_SOURCE + """
              AND bl.canonical_key IS NULL
              AND """ + TAKEN_BY_A_SYNC_DOWNLOAD + """
        )
    """)
    suspend fun hasResumableSyncDownload(sources: List<String>): Boolean

    /**
     * Discovery rows queued for download — `sync_id IS NULL` partitions
     * them away from sync-chain [com.stash.core.data.sync.workers.TrackDownloadWorker]
     * (which after the v0.9.20 predicate update only touches rows with
     * non-null sync_id).
     *
     * Includes FAILED rows with retry_count < 3 so a transient network
     * blip doesn't permanently sideline a discovery candidate — matches
     * the retry posture of [getRetryableBySources].
     *
     * Filtered to exclude WAITING_FOR_LOSSLESS (owned by LosslessRetryWorker)
     * and IN_PROGRESS / COMPLETED (already running or done).
     *
     * Only rows the user asked for ([ASKED_FOR], #532). Every start of the drain
     * (a tap, a cold start, a sync, a followed mix's update) reads through here,
     * so none of them can take a leftover.
     */
    @Query(
        """
        SELECT * FROM download_queue
        WHERE sync_id IS NULL
          AND (status = 'PENDING' OR (status = 'FAILED' AND retry_count < 3))
          AND """ + ASKED_FOR + """
        ORDER BY created_at ASC
        """
    )
    suspend fun pendingDiscoveryDownloads(): List<DownloadQueueEntity>

    /**
     * Whether a discovery download is waiting to start: PENDING only. FAILED
     * rows retry whenever a drain runs for real work; starting one just for
     * them retried an unmatchable song at every app start and every sync, a
     * lossless attempt each time (#474).
     *
     * Same rule as [pendingDiscoveryDownloads] ([ASKED_FOR]), so a leftover alone
     * starts nothing: the worker shows its notification before it reads the queue.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM download_queue WHERE sync_id IS NULL AND status = 'PENDING' AND " + ASKED_FOR + ")")
    suspend fun hasPendingDiscoveryDownload(): Boolean

    // ── Updates ─────────────────────────────────────────────────────────

    /**
     * Update the status of a download queue entry.
     *
     * @param id            Row ID of the queue entry.
     * @param status        New [DownloadStatus].
     * @param errorMessage  Error description when status is FAILED, null otherwise.
     * @param completedAt   Epoch-millis timestamp when the download finished, or null.
     */
    @Query("""
        UPDATE download_queue
        SET status = :status,
            error_message = :errorMessage,
            completed_at = :completedAt,
            failure_type = :failureType,
            rejected_video_id = :rejectedVideoId
        WHERE id = :id
    """)
    suspend fun updateStatus(
        id: Long,
        status: DownloadStatus,
        errorMessage: String? = null,
        completedAt: Long? = null,
        failureType: DownloadFailureType = DownloadFailureType.NONE,
        rejectedVideoId: String? = null,
    )

    /**
     * A row waiting for lossless goes back to PENDING so its download can start (LosslessRetryWorker),
     * as [updateStatus] did, but only while it still waits: the sweep decides from a snapshot taken
     * before its lookups, and a cancel (the X, Clear queue) landing meanwhile must win, mark and all.
     * Returns 1 when it moved, 0 when the row had moved on.
     */
    @Query("""
        UPDATE download_queue
           SET status = 'PENDING', error_message = NULL, completed_at = NULL,
               failure_type = 'NONE', rejected_video_id = NULL
         WHERE id = :id AND status = 'WAITING_FOR_LOSSLESS'
    """)
    suspend fun requeueIfStillWaiting(id: Long): Int

    /** Atomically claims a pending row for a worker. */
    @Query("""
        UPDATE download_queue
           SET status = 'IN_PROGRESS', error_message = NULL,
               failure_type = 'NONE', completed_at = NULL
         WHERE id = :id AND status IN ('PENDING', 'FAILED')
    """)
    suspend fun claimForDownload(id: Long): Int

    /**
     * Cancels an active row without allowing a terminal state to be overwritten. [keptOut]: the
     * user cancelled this one song on its own, and it stays out ([KEPT_OUT_MARK]); false only stops
     * this attempt, as Clear queue does to every row at once ([cancelAllActive]).
     */
    @Query("""
        UPDATE download_queue
           SET status = 'SKIPPED',
               error_message = CASE WHEN :keptOut THEN '""" + KEPT_OUT_MARK + """' ELSE NULL END,
               failure_type = 'NONE', completed_at = :completedAt
         WHERE id = :id
           AND status IN ('PENDING', 'IN_PROGRESS', 'WAITING_FOR_LOSSLESS')
    """)
    suspend fun markCancelledIfActive(id: Long, completedAt: Long, keptOut: Boolean): Int

    /** [cancelAllActive]'s one write. No mark ([KEPT_OUT_MARK]): it only stops this attempt. */
    @Query("""
        UPDATE download_queue
           SET status = 'SKIPPED', error_message = NULL,
               failure_type = 'NONE', completed_at = :completedAt
         WHERE status IN ('PENDING', 'IN_PROGRESS', 'WAITING_FOR_LOSSLESS')
    """)
    suspend fun markAllActiveCancelled(completedAt: Long): Int

    /**
     * Clear queue: cancels every active row in one write, however many there are, and returns the
     * rows it cancelled. A write per row made every open list read the queue again after each song,
     * so a queue of thousands emptied one song at a time.
     */
    @Transaction
    suspend fun cancelAllActive(completedAt: Long): List<Long> {
        val ids = activeIds()
        if (ids.isNotEmpty()) markAllActiveCancelled(completedAt)
        return ids
    }

    /**
     * [com.stash.core.data.db.LoneCancelBackfill]'s one update: a cancel from before [KEPT_OUT_MARK]
     * existed gets the mark when it was a song cancelled on its own. Only unmarked cancels finished
     * before [before] (the pass's first run, so nothing this build cancelled) are looked at. One
     * from before [clearQueueSince] is always the X, the only cancel there was; a later one is the X
     * unless another cancel finished within [burstWindowMs] of it, which makes it one row of a
     * Clear queue. Idempotent: it reads only `status` and `completed_at`, which it never changes.
     */
    @Query("""
        UPDATE download_queue
           SET error_message = '""" + KEPT_OUT_MARK + """'
         WHERE status = 'SKIPPED'
           AND error_message IS NULL
           AND COALESCE(completed_at, 0) < :before
           AND (COALESCE(completed_at, 0) < :clearQueueSince
                OR NOT EXISTS (
                    SELECT 1 FROM download_queue o
                     WHERE o.status = 'SKIPPED'
                       AND o.id != download_queue.id
                       AND ABS(o.completed_at - download_queue.completed_at) <= :burstWindowMs))
    """)
    suspend fun markLoneCancelsKeptOut(before: Long, clearQueueSince: Long, burstWindowMs: Long): Int

    /** Completes only the worker claim that is still in progress. */
    @Query("""
        UPDATE download_queue
           SET status = 'COMPLETED', error_message = NULL,
               failure_type = 'NONE', rejected_video_id = NULL,
               completed_at = :completedAt
         WHERE id = :id AND status = 'IN_PROGRESS'
    """)
    suspend fun completeIfInProgress(id: Long, completedAt: Long): Int

    /** Fails only the worker claim that is still in progress. */
    @Query("""
        UPDATE download_queue
           SET status = 'FAILED', error_message = :errorMessage,
               failure_type = :failureType,
               rejected_video_id = :rejectedVideoId,
               completed_at = :completedAt
         WHERE id = :id AND status = 'IN_PROGRESS'
    """)
    suspend fun failIfInProgress(
        id: Long,
        errorMessage: String?,
        failureType: DownloadFailureType,
        completedAt: Long,
        rejectedVideoId: String? = null,
    ): Int

    /**
     * Defers only the worker claim that is still in progress. [reason] is why it waits
     * ([com.stash.core.model.DownloadWaitReason.code]): a waiting row keeps it in
     * `error_message`, which it has no other use for.
     */
    @Query("""
        UPDATE download_queue
           SET status = 'WAITING_FOR_LOSSLESS', error_message = :reason,
               failure_type = 'NONE', completed_at = NULL
         WHERE id = :id AND status = 'IN_PROGRESS'
    """)
    suspend fun deferIfInProgress(id: Long, reason: String?): Int

    /**
     * [deferIfInProgress] for the row a worker claimed for [trackId], found by its status.
     * A song can have two rows (a sync's and a tap's); looking it up with [getByTrackId]
     * answered with the oldest, and the claimed one stayed IN_PROGRESS.
     */
    @Query("""
        UPDATE download_queue
           SET status = 'WAITING_FOR_LOSSLESS', error_message = :reason,
               failure_type = 'NONE', completed_at = NULL
         WHERE track_id = :trackId AND status = 'IN_PROGRESS'
    """)
    suspend fun deferInProgressForTrack(trackId: Long, reason: String?): Int

    /** Lightweight status lookup used to resolve cancellation races. */
    @Query("SELECT status FROM download_queue WHERE id = :id LIMIT 1")
    suspend fun getStatusById(id: Long): DownloadStatus?

    /**
     * Live status of [trackId]'s download, for Now Playing's download ring: null
     * while the track has no queue row. A track can carry more than one row (a
     * sync's and a tap's), so the one furthest from settled speaks for it:
     * downloading, then waiting, then done, then held for a lossless copy, then
     * failed, then cancelled. Uses the `track_id` index.
     */
    @Query("""
        SELECT status FROM download_queue WHERE track_id = :trackId
        ORDER BY CASE status
            WHEN 'IN_PROGRESS' THEN 0
            WHEN 'PENDING' THEN 1
            WHEN 'COMPLETED' THEN 2
            WHEN 'WAITING_FOR_LOSSLESS' THEN 3
            WHEN 'FAILED' THEN 4
            ELSE 5
        END
        LIMIT 1
    """)
    fun observeStatusForTrack(trackId: Long): Flow<DownloadStatus?>

    // ── Failed Downloads viewer (Library Health phase 1) ────────────────

    /** Look up a single queue row by primary key. Used by the
     *  Failed Downloads viewer and by tests that need to read back
     *  exactly what [markFailed] / [atomicallyClaimForRetry] wrote. */
    @Query("SELECT * FROM download_queue WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): DownloadQueueEntity?

    /**
     * Reactive feed for the Failed Downloads viewer (Task 16). Joins the
     * queue row to its [com.stash.core.data.db.entity.TrackEntity] for
     * title / artist / album art, and pulls a single playlist name via a
     * scalar subquery so the viewer can show "from <playlist>" without a
     * separate query per row.
     *
     * Returns the first sync-enabled playlist a track belongs to, falling
     * back to the first non-sync-enabled playlist if none are enabled —
     * `ORDER BY p.sync_enabled DESC, p.id ASC` prefers enabled rows (1 > 0)
     * and uses the smallest id as a stable tie-breaker. This matches the
     * spec §3.6 rule "pick the first sync-enabled playlist arbitrarily"
     * while still surfacing *some* name for orphaned tracks whose only
     * memberships are sync-disabled.
     *
     * Excludes `NONE` (the implicit value for non-failed rows that may
     * still carry a `FAILED` status from legacy data) and `NO_MATCH`
     * (which has its own dedicated Failed Matches detail screen — see
     * [getUnmatchedTracks]).
     */
    @Query("""
        SELECT dq.id AS queueId, t.id AS trackId, t.title, t.artist,
               t.album_art_url AS albumArtUrl,
               (SELECT p.name FROM playlists p
                 INNER JOIN playlist_tracks pt ON pt.playlist_id = p.id
                 WHERE pt.track_id = t.id AND pt.removed_at IS NULL
                 ORDER BY p.sync_enabled DESC, p.id ASC LIMIT 1) AS playlistName,
               dq.failure_type AS failureType,
               dq.error_message AS errorMessage,
               dq.retry_count AS retryCount,
               dq.completed_at AS completedAt
          FROM download_queue dq
          INNER JOIN tracks t ON t.id = dq.track_id
         WHERE dq.status = 'FAILED'
           AND dq.failure_type != 'NONE'
           AND dq.failure_type != 'NO_MATCH'
         ORDER BY COALESCE(dq.completed_at, dq.created_at) DESC
    """)
    fun getFailedDownloads(): Flow<List<FailedDownloadRow>>

    /**
     * Atomic single-row retry claim: flip status FAILED → PENDING, clear
     * the classified failure_type / error_message in one UPDATE. Returns
     * the number of rows affected so the caller can detect lost races
     * (e.g. another worker already claimed the row).
     *
     * SKIPPED is accepted too: a song cancelled on its own is otherwise a dead
     * end (nothing re-enqueues it — see [KEPT_OUT_MARK]), so "Retry" on a
     * cancelled download in the Downloads screen is the way back. The retry
     * clears the mark (error_message).
     *
     * A Retry is a tap (#532): the row counts as asked for from here on
     * ([ASKED_FOR]), so a run that waits or gets cut short is still taken later,
     * not cleaned up as a leftover. A sync's row too: the retry runs in either mode,
     * and in Stream-only mode only an ask brings a sync's waiting song back
     * ([waitingForLosslessTracks]). Not a song a playlist downloads
     * ([WANTED_BY_A_PLAYLIST]): that one is asked for through its playlist already,
     * and stays the playlist's, so turning its Download off still stops it
     * ([cancelWaitingForPlaylist] spares a tap, #474).
     */
    @Query(
        """
        UPDATE download_queue
           SET status = 'PENDING', error_message = NULL, failure_type = 'NONE',
               user_requested = CASE WHEN NOT """ + WANTED_BY_A_PLAYLIST + """
                   THEN 1 ELSE user_requested END
         WHERE id = :queueId AND status IN ('FAILED', 'SKIPPED')
        """
    )
    suspend fun atomicallyClaimForRetry(queueId: Long): Int

    /** Internal helper for [atomicallyClaimGroupForRetry]. */
    @Query("SELECT id FROM download_queue WHERE status = 'FAILED' AND failure_type = :type")
    suspend fun selectFailedIdsByType(type: DownloadFailureType): List<Long>

    /** Internal helper for [atomicallyClaimAllForRetry]. */
    @Query("SELECT id FROM download_queue WHERE status = 'FAILED' AND failure_type NOT IN ('NONE', 'NO_MATCH')")
    suspend fun selectAllNonMatchFailedIds(): List<Long>

    /** How many rows "Retry all failed" would retry ([atomicallyClaimAllForRetry]), live. */
    @Query("SELECT COUNT(*) FROM download_queue WHERE status = 'FAILED' AND failure_type NOT IN ('NONE', 'NO_MATCH')")
    fun observeRetryableFailedCount(): Flow<Int>

    /**
     * Internal helper: bulk flip a known set of FAILED rows back to PENDING, for
     * Failed downloads' "Retry group" and "Retry all". A retry, so a row counts as
     * asked for, a sync's too, and a song a playlist downloads stays the playlist's,
     * like [atomicallyClaimForRetry] (#532).
     */
    @Query(
        """
        UPDATE download_queue
           SET status = 'PENDING', error_message = NULL, failure_type = 'NONE',
               user_requested = CASE WHEN NOT """ + WANTED_BY_A_PLAYLIST + """
                   THEN 1 ELSE user_requested END
         WHERE id IN (:ids)
        """
    )
    suspend fun resetToPendingRaw(ids: List<Long>)

    /**
     * A tap reuses the song's old row (#474): PENDING again, and a download the user
     * asked for by hand, so a playlist's Download switch going off leaves it alone
     * ([cancelWaitingForPlaylist]). One write: with two, the leftover cleanup
     * ([cancelLeftoverDiscoveryDownloads]) could delete the row in between and the
     * tap would download nothing (#532).
     *
     * @return 1, or 0 when the row is gone and the caller has to file a fresh one.
     */
    @Query("""
        UPDATE download_queue
           SET status = 'PENDING', error_message = NULL, failure_type = 'NONE', user_requested = 1
         WHERE id = :id
    """)
    suspend fun requeueForTap(id: Long): Int

    /**
     * A tap on a song that is downloading right now: its row becomes a download
     * the user asked for by hand, as [requeueForTap] makes it, and nothing else
     * changes, so the download in flight carries on.
     */
    @Query("UPDATE download_queue SET user_requested = 1 WHERE id = :id")
    suspend fun markUserRequested(id: Long): Int

    /**
     * A search download (a tap) found no lossless source and waits on the song's
     * row: WAITING_FOR_LOSSLESS, as [updateStatus] writes it, and in the same write
     * the row becomes the user's ask, as [requeueForTap] marks it: the leftover
     * cleanup keeps it, and [LosslessRetryWorker] takes it in either mode (#532). A
     * sync's row too, the one this usually finds: in Stream-only mode only an ask
     * brings a sync's waiting song back ([waitingForLosslessTracks]). [reason]: see
     * [deferIfInProgress].
     */
    @Query("""
        UPDATE download_queue
           SET status = 'WAITING_FOR_LOSSLESS', error_message = :reason, completed_at = NULL,
               failure_type = 'NONE', rejected_video_id = NULL, user_requested = 1
         WHERE id = :id
    """)
    suspend fun deferForTap(id: Long, reason: String?)

    /**
     * Chunked wrapper for [resetToPendingRaw]: a retry-all over a large failed
     * batch can exceed the bind cap, so chunk it (#337 class).
     */
    suspend fun resetToPending(ids: List<Long>) =
        ids.chunkedForBindWrite { resetToPendingRaw(it) }

    /**
     * Atomic group retry: select all FAILED rows of a given failure type
     * then flip them back to PENDING inside a single transaction. Returns
     * the list of queue IDs that were claimed (so the caller can enqueue
     * the corresponding workers).
     */
    @Transaction
    suspend fun atomicallyClaimGroupForRetry(type: DownloadFailureType): List<Long> {
        val ids = selectFailedIdsByType(type)
        if (ids.isNotEmpty()) resetToPending(ids)
        return ids
    }

    /**
     * Atomic "retry all": flip every classified-failure FAILED row back to
     * PENDING (excluding `NO_MATCH` and `NONE`) inside a single transaction.
     * Returns the list of queue IDs claimed.
     */
    @Transaction
    suspend fun atomicallyClaimAllForRetry(): List<Long> {
        val ids = selectAllNonMatchFailedIds()
        if (ids.isNotEmpty()) resetToPending(ids)
        return ids
    }

    /**
     * Thin wrapper over the existing [updateStatus] — sets status=FAILED +
     * error_message + classified failure_type + completed_at in one place,
     * while leaving the existing [updateStatus] contract (which supports
     * `rejected_video_id` for the NO_MATCH lane) untouched. Pass
     * `rejectedVideoId=null` because the classified-failure caller has no
     * rejected match to record.
     */
    suspend fun markFailed(
        queueId: Long,
        errorMessage: String?,
        failureType: DownloadFailureType,
        completedAt: Long = System.currentTimeMillis(),
    ) {
        updateStatus(
            id = queueId,
            status = DownloadStatus.FAILED,
            errorMessage = errorMessage,
            completedAt = completedAt,
            failureType = failureType,
            rejectedVideoId = null,
        )
    }

    /** Increment the retry count for a download queue entry. */
    @Query("UPDATE download_queue SET retry_count = retry_count + 1 WHERE id = :id")
    suspend fun incrementRetryCount(id: Long)

    /**
     * Used when a download attempt is interrupted by a transient cause
     * (network drop, storage hiccup, mid-run auth expiry, etc.). Leaves the
     * row at PENDING for the next sync to retry, but bumps retry_count and
     * records the last error type/message for telemetry. Crucially: status
     * is PENDING, NOT FAILED — the track itself isn't broken, the sync just
     * couldn't finish it this time.
     *
     * Note: `failure_type` is populated for telemetry but the row stays at
     * status=PENDING, which keeps it out of the Failed Downloads viewer's
     * `getFailedDownloads()` query (that query gates on `status='FAILED'`).
     *
     * Callers should escalate to [markFailed] once retry_count reaches the
     * `DownloadFailureClassifier.TRANSIENT_RETRY_LIMIT`, so persistently-
     * stuck rows eventually surface to the user.
     */
    @Query("""
        UPDATE download_queue
           SET status = 'PENDING',
               error_message = :lastErrorMessage,
               failure_type = :lastFailureType,
               retry_count = retry_count + 1,
               completed_at = NULL
         WHERE id = :queueId AND status = 'IN_PROGRESS'
    """)
    suspend fun revertToPendingAfterInterruption(
        queueId: Long,
        lastErrorMessage: String?,
        lastFailureType: DownloadFailureType,
    )

    /**
     * [revertToPendingAfterInterruption] without using a retry, for a phone that is out of
     * space: the song isn't the problem, and burning a retry per song turned every queued song
     * FAILED. Guarded on IN_PROGRESS so a row the user cancelled meanwhile stays cancelled.
     */
    @Query("""
        UPDATE download_queue
           SET status = 'PENDING',
               error_message = :lastErrorMessage,
               failure_type = :lastFailureType,
               completed_at = NULL
         WHERE id = :queueId AND status = 'IN_PROGRESS'
    """)
    suspend fun revertToPendingKeepingRetries(
        queueId: Long,
        lastErrorMessage: String?,
        lastFailureType: DownloadFailureType,
    ): Int

    /**
     * Gives back the retry a failure used, for songs that went back to the queue when a whole
     * batch failed the same transient way (no connection that works, an extractor broken for
     * everyone): the songs weren't the problem, and burning a retry for each turned the whole
     * queue FAILED within hours. Only rows still waiting.
     */
    @Query("""
        UPDATE download_queue
           SET retry_count = CASE WHEN retry_count > 0 THEN retry_count - 1 ELSE 0 END
         WHERE id IN (:ids) AND status = 'PENDING'
    """)
    suspend fun refundRetries(ids: List<Long>): Int

    /**
     * Stamp a YouTube URL onto a pending queue row that doesn't have one
     * yet. Used by DiffWorker enrichment: when a YT Music sync deduplicates
     * a track snapshot against a Spotify-source row whose queue entry has
     * `youtube_url IS NULL`, we fill it in so DownloadManager skips the
     * Spotify → YT match path and uses the YT URL directly. Guarded by
     * `youtube_url IS NULL` so already-stamped rows aren't overwritten.
     */
    @Query(
        """
        UPDATE download_queue
        SET youtube_url = :url
        WHERE track_id = :trackId
          AND status = 'PENDING'
          AND youtube_url IS NULL
        """
    )
    suspend fun fillMissingYoutubeUrlForTrack(trackId: Long, url: String): Int

    /**
     * Cancel-by-delete: drop PENDING queue rows for tracks that no
     * longer belong to any sync-enabled playlist. Run as a defensive
     * cleanup so deselecting a playlist eventually stops its leftover
     * downloads. Tracks linked to at least one enabled playlist (any
     * source) are preserved. `is_active = 1` excludes archived
     * playlists from the membership check.
     *
     * `removed_at IS NULL` matters as much as the other two: membership
     * removal is SOFT, so without it a track dropped from the only enabled
     * playlist that referenced it still counts as "wanted" and keeps its
     * queued download forever — downloads the user never asked for and
     * can't stop by deselecting (#368). The sibling
     * [getAllPendingBySources] has always filtered it; this query was
     * simply missing it.
     *
     * Never a row the user asked for (`user_requested`, #761): a tap on a song a sync
     * once queued reuses the sync's row ([requeueForTap], [markUserRequested]), so it
     * keeps its `sync_id`, and a Retry marks a sync's row the same way
     * ([atomicallyClaimForRetry]). The download feeders take such a row ([TAKEN_BY_A_SYNC_DOWNLOAD]); this
     * sweep deleting it at the next cold start dropped the tap without a word. The
     * user's own Cancel ([markCancelledIfActive]) and Remove download
     * ([deleteByTrackId]) still stop it.
     *
     * Returns the number of queue rows deleted.
     */
    @Query(
        """
        DELETE FROM download_queue
        WHERE status = 'PENDING'
          -- Sync partition only. A NULL sync_id is a user's explicit "download
          -- this" tap, which is the strongest statement of intent there is — this
          -- sweep drains phantom rows a SYNC created, never a request the user
          -- made. Without this, tapping Download on a track that lives only in a
          -- mix silently produced nothing.
          AND sync_id IS NOT NULL
          -- Nor a sync's row a tap or a Retry took over (#761).
          AND user_requested = 0
          AND track_id NOT IN (
            SELECT DISTINCT pt.track_id
            FROM playlist_tracks pt
            INNER JOIN playlists p ON p.id = pt.playlist_id
            WHERE p.sync_enabled = 1
              AND p.is_active = 1
              AND pt.removed_at IS NULL
              -- A switched-on mix spares its rows like any playlist (the WHERE
              -- above requires sync_enabled = 1); a switched-off one does not,
              -- so its rows drain here. Stash Mixes are local recipes created
              -- with sync_enabled = true and no switch, so they never count.
              -- Same rule as getUnqueuedTrackIds and deleteOrphanedQueueEntries.
              AND p.type != 'STASH_MIX'
          )
        """
    )
    suspend fun cancelDownloadsWithNoEnabledPlaylist(): Int

    /**
     * The playlist page's Download switch turned off (#474): drop this playlist's
     * downloads that haven't started. Discovery partition only (the switch's own
     * rows); a row running or done is left alone, and so is a tap
     * (`user_requested`: Library Health's "Re-download missing", a song tapped or
     * retried on its own), which the user asked for apart from the playlist. A
     * Retry of one of the playlist's songs stays the playlist's, so it goes too
     * ([atomicallyClaimForRetry]). A song another playlist still keeps on the
     * phone, or a followed mix still downloads, keeps its row.
     *
     * DELETE, not SKIPPED: the songs were never cancelled one by one, and a song
     * cancelled on its own counts as handled ([hasRowToLeaveAlone]), so it would
     * stop a later On from queueing the song.
     *
     * "Still wanted" here is [WANTED_BY_A_PLAYLIST], written out for the playlists
     * other than this one.
     *
     * @return Number of rows deleted.
     */
    @Query(
        """
        DELETE FROM download_queue
        WHERE sync_id IS NULL
          AND user_requested = 0
          AND status IN ('PENDING', 'FAILED', 'WAITING_FOR_LOSSLESS')
          AND track_id IN (
              SELECT track_id FROM playlist_tracks
              WHERE playlist_id = :playlistId AND removed_at IS NULL
          )
          AND track_id NOT IN (
              SELECT pt.track_id FROM playlist_tracks pt
              INNER JOIN playlists p ON p.id = pt.playlist_id
              WHERE pt.removed_at IS NULL
                AND p.id != :playlistId
                AND """ + DOWNLOADS_ITS_SONGS + """
          )
        """
    )
    suspend fun cancelWaitingForPlaylist(playlistId: Long): Int

    /**
     * Drops the discovery rows nobody asked for (#532, see [ASKED_FOR]). Nothing
     * takes them any more ([pendingDiscoveryDownloads], [waitingForLosslessTracks]),
     * so they would sit in Downloads as queued forever.
     *
     * - PENDING and WAITING_FOR_LOSSLESS leftovers go. A waiting one would otherwise
     *   download whenever a lossless source turned up, and relay pacing deferred
     *   whole batches of v0.9.110's unasked downloads.
     * - A FAILED leftover goes only when Verify filed it (no search query; every
     *   other inserter writes "artist - title", and Library Health's "Download N
     *   again" rows are asked for). Before v0.9.110 a tap left no mark, so any other
     *   failed row may be the user's: nothing retries it unasked, and it keeps its
     *   Retry on Failed downloads. Verify's would also hide its song from a sync's
     *   requeue ([getUnqueuedTrackIds]) forever.
     * - A song running now finishes (IN_PROGRESS); cancelled and finished rows are
     *   history. Sync rows follow the sync's own sweeps.
     *
     * Not a one-off: a song taken out of a kept playlist, an unfollowed mix or a
     * restored backup leaves leftovers the same way, so this runs before each
     * background start and in every reconcile.
     *
     * @return Number of rows deleted.
     */
    @Query(
        """
        DELETE FROM download_queue
        WHERE sync_id IS NULL
          AND (status IN ('PENDING', 'WAITING_FOR_LOSSLESS') OR (status = 'FAILED' AND search_query = ''))
          AND NOT """ + ASKED_FOR
    )
    suspend fun cancelLeftoverDiscoveryDownloads(): Int

    /**
     * [playlistId]'s songs that won't download unless the user acts (#474's Download button): a
     * failed download (what Failed downloads and Failed matches list), one the user cancelled on
     * its own ([KEPT_OUT_MARK]), or a dismissed match. The playlist's queueing leaves all of these
     * alone ([hasRowToLeaveAlone]; a dismissed match is never queued), so the button leaves them out
     * of its "N of M" instead of sitting at "Downloading 11 of 12" forever.
     *
     * A song Clear queue cancelled is not given up: it is simply not downloaded yet. The button
     * counts it as missing and, with nothing of the playlist queued ([observeHasQueuedSongs]), says
     * "Download N more": a tap queues it again. So does the next sync, for a kept playlist or in
     * Download mode (see [KEPT_OUT_MARK]).
     *
     * Every FAILED row counts, not only an exhausted one (retry_count >= 3): [resetExhaustedRetries]
     * gives those another chance at each app start and sync, and a drain only starts for a PENDING
     * row ([hasPendingDiscoveryDownload]), so "retries left" can mean waiting for nothing. A retry
     * that does run makes the row IN_PROGRESS, and the song counts again.
     *
     * ponytail: a song with a FAILED row AND a newer live row (rare: [getByTrackId] reuses the
     * oldest) counts as given up, so the button can say Downloaded while it still lands. Add
     * `NOT EXISTS` over live rows if that ever shows.
     */
    @Query(
        """
        SELECT t.id FROM playlist_tracks pt
        INNER JOIN tracks t ON t.id = pt.track_id
        WHERE pt.playlist_id = :playlistId
          AND pt.removed_at IS NULL
          AND t.is_downloaded = 0
          AND (
              t.match_dismissed = 1
              OR EXISTS (
                  SELECT 1 FROM download_queue dq
                  WHERE dq.track_id = t.id AND (dq.status = 'FAILED' OR """ + KEPT_OUT + """)
              )
          )
        """
    )
    fun observeGivenUpTrackIds(playlistId: Long): Flow<List<Long>>

    /**
     * Whether any of [playlistId]'s songs has a download waiting or running (PENDING, IN_PROGRESS,
     * WAITING_FOR_LOSSLESS; a Pause leaves them PENDING). The page's Download button says
     * "Downloading" while one does; with none and songs still missing it says "Download N more".
     */
    @Query("""
        SELECT EXISTS(
            SELECT 1 FROM playlist_tracks pt
            INNER JOIN download_queue dq ON dq.track_id = pt.track_id
            WHERE pt.playlist_id = :playlistId
              AND pt.removed_at IS NULL
              AND dq.status IN ('PENDING', 'IN_PROGRESS', 'WAITING_FOR_LOSSLESS')
        )
    """)
    fun observeHasQueuedSongs(playlistId: Long): Flow<Boolean>

    // ── Cleanup ─────────────────────────────────────────────────────────

    /**
     * Delete terminal history rows to free up space: COMPLETED plus the
     * user-cancelled SKIPPED rows the Downloads screen accumulates. Without
     * SKIPPED here, cancelling is a one-way ratchet on table size — nothing
     * else ever removes those rows.
     *
     * ponytail: a song cancelled on its own ([KEPT_OUT_MARK]) keeps its SKIPPED
     * row as the tombstone that keeps [getUnqueuedTrackIds] from re-enqueueing
     * it, so purging it makes the track eligible again on the next reconciliation. That is
     * acceptable at history-sweep cadence (the user cancelled a while ago,
     * the track is still in a sync-enabled playlist, so re-offering it is
     * the sane default). If cancellation must be permanent, move the
     * tombstone to a dedicated column instead of widening this sweep.
     */
    @Query("DELETE FROM download_queue WHERE status IN ('COMPLETED', 'SKIPPED')")
    suspend fun deleteCompleted()

    /** Reset retry count for all failed entries so they can be retried after a bug fix. */
    @Query("UPDATE download_queue SET retry_count = 0, status = 'FAILED' WHERE status = 'FAILED' AND retry_count >= 3")
    suspend fun resetExhaustedRetries()

    /**
     * Hands one claimed row back (IN_PROGRESS → PENDING) when its worker is stopped
     * before it finishes — WorkManager cancelling for an unmet constraint, say — so
     * the rerun can [claimForDownload] it again. Guarded on IN_PROGRESS so a row the
     * user skipped, or one that already finished, is never resurrected.
     */
    @Query("UPDATE download_queue SET status = 'PENDING' WHERE id = :id AND status = 'IN_PROGRESS'")
    suspend fun releaseClaim(id: Long): Int

    /**
     * Bulk requeue: flip every WAITING_FOR_LOSSLESS row back to PENDING.
     * Called when the user disables lossless or enables YouTube fallback —
     * the deferred state only makes sense under "lossless on + fallback off",
     * so any other configuration should release the queue.
     *
     * @return number of rows flipped.
     */
    @Query("UPDATE download_queue SET status = 'PENDING' WHERE status = 'WAITING_FOR_LOSSLESS'")
    suspend fun requeueWaitingForLossless(): Int

    /**
     * Cancel all pending/in-progress downloads for tracks from a specific source.
     * Called when the user disconnects a service (Spotify/YouTube) to prevent
     * stale downloads from clogging the queue.
     *
     * @return Number of entries cancelled.
     */
    @Query("""
        DELETE FROM download_queue
        WHERE status IN ('PENDING', 'IN_PROGRESS')
        AND track_id IN (SELECT id FROM tracks WHERE (source = :source AND soundcloud_id IS NULL) OR (:source = 'SOUNDCLOUD' AND soundcloud_id IS NOT NULL))
    """)
    suspend fun cancelDownloadsForSource(source: String): Int

    /** Diagnostic: count queue entries by status. */
    @Query("SELECT status, COUNT(*) FROM download_queue GROUP BY status")
    suspend fun getStatusCounts(): List<StatusCount>

    /** Diagnostic: count undownloaded tracks (in a sync-enabled playlist)
     *  with no active queue entry, by source. Mirrors the predicate in
     *  [getUnqueuedTrackIds] so the diagnostic count matches what will
     *  actually be re-queued. */
    @Query("""
        SELECT t.source, COUNT(*) as cnt FROM tracks t
        WHERE t.is_downloaded = 0
          AND t.match_dismissed = 0
          AND EXISTS (
              SELECT 1 FROM playlist_tracks pt
              INNER JOIN playlists p ON p.id = pt.playlist_id
              WHERE pt.track_id = t.id
                AND pt.removed_at IS NULL
                AND p.sync_enabled = 1
                -- Must also be ACTIVE (visible in the Sync UI). A playlist
                -- can be sync_enabled=1 yet is_active=0 — e.g. a YouTube
                -- daily mix force-enabled by the one-shot migration, then
                -- rotated out of the feed. Hidden from the UI (so the user
                -- can't toggle it off) but it kept downloading (observed:
                -- Replay Mix queued 90 tracks). Mirrors the is_active=1
                -- guard in PlaylistDao.getSyncEnabledPlaylists.
                AND p.is_active = 1
                -- A mix counts only when its switch is on, exactly like a
                -- playlist: the arm above already requires sync_enabled = 1, and
                -- discovered mixes start switched off (#368 — auto-enabled mixes
                -- once pulled thousands of tracks nobody asked for, refreshed on
                -- every rotation). Stash Mixes are local recipes with no switch
                -- and never download.
                AND p.type != 'STASH_MIX'
          )
          AND t.id NOT IN (
              SELECT dq.track_id FROM download_queue dq
              -- A song cancelled on its own (KEPT_OUT_MARK): the user stopped
              -- it on purpose. It is an active statement of intent, not a hole
              -- to backfill, so it suppresses the count exactly like a PENDING
              -- row would. Clear queue's cancel only stopped that attempt.
              -- Must stay in lockstep with getUnqueuedTrackIds.
              WHERE dq.status IN ('PENDING', 'IN_PROGRESS', 'FAILED') OR """ + KEPT_OUT + """
          )
        GROUP BY t.source
    """)
    suspend fun getOrphanedTrackCounts(): List<SourceCount>

    /**
     * Find tracks that need downloading but have no active queue entry.
     * These are tracks where is_downloaded=0 AND there's no PENDING/IN_PROGRESS
     * queue entry. Returns track IDs that need fresh queue entries.
     *
     * This covers tracks that:
     * - Had all their retries exhausted and queue entries cleaned up
     * - Were added by sync but never got queue entries (edge case)
     * - Had their queue entries deleted
     *
     * [runningSync]: the sync this requeue runs in. A song cancelled since it started stays out
     * until the next sync ([CANCELLED_DURING_SYNC]).
     */
    @Query("""
        SELECT t.id FROM tracks t
        LEFT JOIN track_blocklist bl
            ON bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
            OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
            OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
        WHERE t.is_downloaded = 0
          AND t.match_dismissed = 0
          AND t.soundcloud_preview = 0
          AND """ + FROM_A_CONNECTED_SOURCE + """
          AND bl.canonical_key IS NULL
          AND EXISTS (
              SELECT 1 FROM playlist_tracks pt
              INNER JOIN playlists p ON p.id = pt.playlist_id
              WHERE pt.track_id = t.id
                AND pt.removed_at IS NULL
                AND p.sync_enabled = 1
                -- Must also be ACTIVE (visible in the Sync UI). A playlist
                -- can be sync_enabled=1 yet is_active=0 — e.g. a YouTube
                -- daily mix force-enabled by the one-shot migration, then
                -- rotated out of the feed. Hidden from the UI (so the user
                -- can't toggle it off) but it kept downloading (observed:
                -- Replay Mix queued 90 tracks). Mirrors the is_active=1
                -- guard in PlaylistDao.getSyncEnabledPlaylists.
                AND p.is_active = 1
                -- A mix counts only when its switch is on, exactly like a
                -- playlist: the arm above already requires sync_enabled = 1, and
                -- discovered mixes start switched off (#368 — auto-enabled mixes
                -- once pulled thousands of tracks nobody asked for, refreshed on
                -- every rotation). Stash Mixes are local recipes with no switch
                -- and never download.
                AND p.type != 'STASH_MIX'
          )
          AND t.id NOT IN (
              SELECT dq.track_id FROM download_queue dq
              -- A song cancelled on its own (KEPT_OUT_MARK) must be here or
              -- per-item cancellation is cosmetic: the next reconciliation
              -- sees the track as "undownloaded with no active queue entry"
              -- and hands it a fresh PENDING row, so the download the user
              -- cancelled restarts. Clear queue's cancel is not here: it only
              -- stopped that attempt, so the next sync queues the song again
              -- (the caller drops the cancelled row, dropStoppedCancels), but
              -- not the sync running when it was cancelled (runningSync).
              -- Mirrored in getOrphanedTrackCounts, less runningSync.
              WHERE dq.status IN ('PENDING', 'IN_PROGRESS', 'FAILED')
                 OR """ + KEPT_OUT + """ OR """ + CANCELLED_DURING_SYNC + """
          )
    """)
    suspend fun getUnqueuedTrackIds(sources: List<String>, runningSync: Long? = null): List<Long>

    /**
     * Self-healing sweep: delete PENDING/FAILED/WAITING_FOR_LOSSLESS queue
     * entries for tracks whose only parent playlists are sync-disabled.
     * Runs at the start of each [TrackDownloadWorker] run to evict the
     * stale rows that prior (pre-fix) syncs left behind. Without this,
     * the user's queue stays bloated with thousands of phantom downloads
     * even after the predicate fix lands.
     *
     * Spares any track that is still a member of at least one currently
     * sync-enabled playlist, and any IN_PROGRESS row (which the worker is
     * actively handling). Tracks with zero playlist memberships at all
     * (e.g. legacy search-tab orphans) are also evicted, matching the new
     * "must live in a sync-enabled playlist" contract enforced by the
     * other queries.
     *
     * v0.9.17: extended to also evict WAITING_FOR_LOSSLESS deferred rows
     * — they're queue entries with the same orphan semantics, just paused
     * waiting for a lossless source instead of actively pending.
     *
     * SKIPPED joins them for the same reason: a cancelled row is kept
     * around as history, and a song cancelled on its own as the tombstone
     * that stops [getUnqueuedTrackIds] re-enqueueing the track. Once the
     * track has no sync-enabled parent there is nothing left to suppress,
     * so the tombstone is just garbage. (Only orphans are swept — a
     * cancelled row whose track is still in a sync-enabled playlist
     * survives here and keeps doing its job.)
     *
     * Never a row the user asked for (`user_requested`, #761), in any of these states:
     * see [cancelDownloadsWithNoEnabledPlaylist]. A tap waiting for lossless, or one
     * that failed and waits for its Retry, was dropped by the next sync's reconcile.
     * A cancelled one stays as History until Clear history, like a manual row.
     *
     * @return Number of rows deleted.
     */
    @Query("""
        DELETE FROM download_queue
        WHERE status IN ('PENDING', 'FAILED', 'WAITING_FOR_LOSSLESS', 'SKIPPED')
          -- Sync partition only — see cancelDownloadsWithNoEnabledPlaylist. A
          -- manual (sync_id NULL) row is a download the user asked for; sweeping
          -- it is how search-tab downloads went missing on relaunch.
          AND sync_id IS NOT NULL
          -- Nor a sync's row a tap or a Retry took over (#761).
          AND user_requested = 0
          AND track_id NOT IN (
              SELECT pt.track_id FROM playlist_tracks pt
              INNER JOIN playlists p ON p.id = pt.playlist_id
              WHERE pt.removed_at IS NULL
                AND p.sync_enabled = 1
                -- Only an ACTIVE parent spares a row. A hidden (is_active=0)
                -- but sync_enabled=1 playlist — e.g. a rotated-out YouTube
                -- daily mix — does NOT spare its tracks, so this sweep drains
                -- the invisible-download backlog (Replay Mix's 90 queued
                -- tracks) the same way it drains mix-only orphans.
                AND p.is_active = 1
                -- A switched-on mix membership spares a row like any playlist's;
                -- a switched-off mix's tracks are orphans and get swept. That is
                -- what drains the legacy pre-v0.9.48 backlog of force-queued mix
                -- downloads and #368's auto-enabled backlog — those mixes are
                -- off. Stash Mixes are local recipes with no switch; never count.
                AND p.type != 'STASH_MIX'
          )
    """)
    suspend fun deleteOrphanedQueueEntries(): Int

    // ── Unmatched track queries ─────────────────────────────────────────

    /** Unmatched tracks for the Failed Matches detail screen. */
    @Query("""
        SELECT dq.id, dq.track_id AS trackId, t.title, t.artist,
               t.album_art_url AS albumArtUrl, dq.created_at AS createdAt,
               dq.rejected_video_id AS rejectedVideoId,
               dq.search_query AS searchQuery
        FROM download_queue dq
        INNER JOIN tracks t ON dq.track_id = t.id
        WHERE dq.failure_type = 'NO_MATCH'
          AND dq.status = 'FAILED'
          AND t.match_dismissed = 0
        ORDER BY dq.created_at DESC
    """)
    fun getUnmatchedTracks(): Flow<List<UnmatchedTrackView>>

    /** Count of unmatched tracks for the Sync tab card. */
    @Query("""
        SELECT COUNT(*)
        FROM download_queue dq
        INNER JOIN tracks t ON dq.track_id = t.id
        WHERE dq.failure_type = 'NO_MATCH'
          AND dq.status = 'FAILED'
          AND t.match_dismissed = 0
    """)
    fun getUnmatchedCount(): Flow<Int>

    /** Delete all queue entries for a track (used on dismiss to prevent retry paths from picking it up). */
    @Query("DELETE FROM download_queue WHERE track_id = :trackId")
    suspend fun deleteByTrackId(trackId: Long)

    /** Find a queue entry by track ID (used for auto-reconciliation). */
    @Query("SELECT * FROM download_queue WHERE track_id = :trackId AND status = 'FAILED' LIMIT 1")
    suspend fun getFailedByTrackId(trackId: Long): DownloadQueueEntity?
}

/**
 * Room projection for unmatched track display.
 * Uses column aliases to map join results to flat fields.
 */
data class UnmatchedTrackView(
    val id: Long,
    val trackId: Long,
    val title: String,
    val artist: String,
    val albumArtUrl: String?,
    val createdAt: Long,
    val rejectedVideoId: String?,
    val searchQuery: String,
)

/**
 * Room projection for the Failed Downloads viewer (Task 16). One row per
 * FAILED queue entry whose `failure_type` is a classified, retryable
 * failure (i.e. not `NONE` and not `NO_MATCH` — the latter has its own
 * dedicated screen). `playlistName` is a single representative playlist
 * scalar-subqueried at the SQL layer to avoid an N+1.
 */
data class FailedDownloadRow(
    val queueId: Long,
    val trackId: Long,
    val title: String,
    val artist: String,
    val albumArtUrl: String?,
    val playlistName: String?,
    val failureType: DownloadFailureType,
    val errorMessage: String?,
    val retryCount: Int,
    val completedAt: Long?,
)
