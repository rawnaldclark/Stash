package com.stash.core.data.db.dao

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.DownloadQueueEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.SyncHistoryEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.DownloadFailureType
import com.stash.core.model.DownloadStatus
import com.stash.core.model.MusicSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class DownloadQueueDaoManagementTest {
    private lateinit var db: StashDatabase
    private lateinit var dao: DownloadQueueDao
    private lateinit var trackDao: TrackDao

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.downloadQueueDao()
        trackDao = db.trackDao()
    }

    @After fun tearDown() = db.close()

    @Test fun active_feed_joins_metadata_and_orders_oldest_first() = runTest {
        seedTrack(1, "Newest", "Artist C", "Album C", "art-c")
        seedTrack(2, "Oldest", "Artist A", "Album A", "art-a")
        seedTrack(3, "Middle", "Artist B", "Album B", null)
        seedQueue(1, 1, DownloadStatus.PENDING, createdAt = 300, userRequested = true)
        seedQueue(2, 2, DownloadStatus.IN_PROGRESS, createdAt = 100)
        seedQueue(3, 3, DownloadStatus.WAITING_FOR_LOSSLESS, createdAt = 200, userRequested = true)

        val rows = dao.observeActiveDownloadRows().first()

        assertEquals(listOf(2L, 3L, 1L), rows.map { it.queueId })
        assertEquals("Oldest", rows[0].title)
        assertEquals("Artist A", rows[0].artist)
        assertEquals("Album A", rows[0].album)
        assertEquals("art-a", rows[0].albumArtUrl)
        assertEquals(DownloadStatus.WAITING_FOR_LOSSLESS, rows[1].status)
    }

    @Test fun active_feed_leaves_out_waiting_rows_no_download_will_take() = runTest {
        val syncId = db.syncHistoryDao().insert(SyncHistoryEntity())
        (1L..6L).forEach { seedTrack(it, "Track $it", "Artist $it", "Album", null) }
        seedPlaylistMembership(trackId = 2)
        seedQueue(1, 1, DownloadStatus.PENDING, createdAt = 100, userRequested = true) // a tap
        seedQueue(2, 2, DownloadStatus.PENDING, createdAt = 200, syncId = syncId) // a switched-on playlist's
        seedQueue(3, 3, DownloadStatus.PENDING, createdAt = 300, syncId = syncId) // its playlist is gone
        seedQueue(4, 4, DownloadStatus.PENDING, createdAt = 400) // a leftover nobody asked for
        seedQueue(5, 5, DownloadStatus.PENDING, createdAt = 500, userRequested = true) // blocked below
        seedQueue(6, 6, DownloadStatus.IN_PROGRESS, createdAt = 600) // running: always shown
        db.trackBlocklistDao().insert(
            com.stash.core.data.db.entity.TrackBlocklistEntity(canonicalKey = "artist 5|track 5", artist = "Artist 5", title = "Track 5", blockedAt = 1L, blockedFrom = "OTHER"),
        )

        val rows = dao.observeActiveDownloadRows().first()

        assertEquals(listOf(1L, 2L, 6L), rows.map { it.queueId })
    }

    @Test fun active_and_in_progress_ids_feed_clear_queue_and_dead_claims() = runTest {
        (1L..4L).forEach { seedTrack(it, "Track $it", "Artist", "Album", null) }
        seedQueue(1, 1, DownloadStatus.PENDING, createdAt = 100)
        seedQueue(2, 2, DownloadStatus.IN_PROGRESS, createdAt = 200)
        seedQueue(3, 3, DownloadStatus.WAITING_FOR_LOSSLESS, createdAt = 300)
        seedQueue(4, 4, DownloadStatus.COMPLETED, createdAt = 400, completedAt = 500)

        assertEquals(setOf(1L, 2L, 3L), dao.activeIds().toSet())
        assertEquals(listOf(2L), dao.inProgressIds())
    }

    @Test fun history_orders_by_terminal_time_with_created_fallback_and_honors_limit() = runTest {
        (1L..4L).forEach { seedTrack(it, "Track $it", "Artist", "Album", null) }
        seedQueue(1, 1, DownloadStatus.COMPLETED, createdAt = 10, completedAt = 200)
        seedQueue(2, 2, DownloadStatus.FAILED, createdAt = 20, completedAt = 400)
        seedQueue(3, 3, DownloadStatus.SKIPPED, createdAt = 300, completedAt = null)
        seedQueue(4, 4, DownloadStatus.COMPLETED, createdAt = 100, completedAt = 300)

        val rows = dao.observeDownloadHistory(limit = 3).first()

        assertEquals(listOf(2L, 4L, 3L), rows.map { it.queueId })
    }

    @Test fun active_and_history_are_disjoint_and_react_to_terminal_transition() = runTest {
        seedTrack(1, "Track", "Artist", "Album", null)
        seedQueue(1, 1, DownloadStatus.IN_PROGRESS, createdAt = 100)
        assertEquals(listOf(1L), dao.observeActiveDownloadRows().first().map { it.queueId })
        assertEquals(emptyList<Long>(), dao.observeDownloadHistory(20).first().map { it.queueId })

        assertEquals(1, dao.completeIfInProgress(1, completedAt = 500))

        assertEquals(emptyList<Long>(), dao.observeActiveDownloadRows().first().map { it.queueId })
        assertEquals(listOf(1L), dao.observeDownloadHistory(20).first().map { it.queueId })
    }

    @Test fun claim_is_atomic_and_idempotent() = runTest {
        seedTrack(1, "Track", "Artist", "Album", null)
        seedQueue(1, 1, DownloadStatus.PENDING, createdAt = 100)

        assertEquals(1, dao.claimForDownload(1))
        assertEquals(0, dao.claimForDownload(1))
        assertEquals(DownloadStatus.IN_PROGRESS, dao.getStatusById(1))
    }

    @Test fun claim_accepts_failed_retry_and_clears_terminal_failure() = runTest {
        seedTrack(1, "Track", "Artist", "Album", null)
        seedQueue(
            1, 1, DownloadStatus.FAILED, createdAt = 100, completedAt = 200,
            error = "retry me", failureType = DownloadFailureType.NETWORK,
        )

        assertEquals(1, dao.claimForDownload(1))
        val row = dao.getById(1)!!
        assertEquals(DownloadStatus.IN_PROGRESS, row.status)
        assertNull(row.errorMessage)
        assertNull(row.completedAt)
        assertEquals(DownloadFailureType.NONE, row.failureType)
    }

    @Test fun cancel_is_atomic_idempotent_and_clears_failure_fields() = runTest {
        seedTrack(1, "Track", "Artist", "Album", null)
        seedQueue(
            1, 1, DownloadStatus.IN_PROGRESS, createdAt = 100,
            error = "old", failureType = DownloadFailureType.NETWORK,
        )

        assertEquals(1, dao.markCancelledIfActive(1, completedAt = 700, keptOut = false))
        assertEquals(0, dao.markCancelledIfActive(1, completedAt = 900, keptOut = false))
        val row = dao.getById(1)!!
        assertEquals(DownloadStatus.SKIPPED, row.status)
        assertEquals(Instant.ofEpochMilli(700), row.completedAt)
        assertNull(row.errorMessage)
        assertEquals(DownloadFailureType.NONE, row.failureType)
    }

    @Test fun `clear queue's write takes every active row and no other`() = runTest {
        (1L..6L).forEach { seedTrack(it, "Track $it", "Artist", "Album", null) }
        seedQueue(1, 1, DownloadStatus.PENDING, createdAt = 100, error = "old", failureType = DownloadFailureType.NETWORK)
        seedQueue(2, 2, DownloadStatus.IN_PROGRESS, createdAt = 100)
        seedQueue(3, 3, DownloadStatus.WAITING_FOR_LOSSLESS, createdAt = 100, error = "wait:aac")
        seedQueue(4, 4, DownloadStatus.COMPLETED, createdAt = 100, completedAt = 200)
        seedQueue(5, 5, DownloadStatus.FAILED, createdAt = 100, completedAt = 300, error = "boom")
        seedQueue(6, 6, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 400, error = KEPT_OUT_MARK)
        val settled = (4L..6L).map { dao.getById(it) }

        assertEquals(listOf(1L, 2L, 3L), dao.cancelAllActive(completedAt = 700).sorted())

        (1L..3L).forEach {
            val row = dao.getById(it)!!
            assertEquals(DownloadStatus.SKIPPED, row.status)
            assertEquals(Instant.ofEpochMilli(700), row.completedAt)
            // No mark, no old error or wait reason: only this attempt stops.
            assertNull(row.errorMessage)
            assertEquals(DownloadFailureType.NONE, row.failureType)
        }
        assertEquals(settled, (4L..6L).map { dao.getById(it) })
        assertEquals(emptyList<Long>(), dao.cancelAllActive(completedAt = 900))
    }

    @Test fun cancel_then_late_terminal_writes_are_noops() = runTest {
        seedTrack(1, "Track", "Artist", "Album", null)
        seedQueue(1, 1, DownloadStatus.IN_PROGRESS, createdAt = 100)
        assertEquals(1, dao.markCancelledIfActive(1, completedAt = 700, keptOut = false))

        assertEquals(0, dao.completeIfInProgress(1, completedAt = 800))
        assertEquals(0, dao.failIfInProgress(1, "late", DownloadFailureType.NETWORK, 800))
        assertEquals(0, dao.deferIfInProgress(1, null))
        assertEquals(DownloadStatus.SKIPPED, dao.getStatusById(1))
    }

    @Test fun completion_then_cancel_preserves_completion() = runTest {
        seedTrack(1, "Track", "Artist", "Album", null)
        seedQueue(1, 1, DownloadStatus.IN_PROGRESS, createdAt = 100)
        assertEquals(1, dao.completeIfInProgress(1, completedAt = 800))

        assertEquals(0, dao.markCancelledIfActive(1, completedAt = 900, keptOut = false))
        assertEquals(DownloadStatus.COMPLETED, dao.getStatusById(1))
        assertEquals(Instant.ofEpochMilli(800), dao.getById(1)?.completedAt)
    }

    @Test fun fail_and_defer_only_transition_in_progress_rows() = runTest {
        seedTrack(1, "Failed", "Artist", "Album", null)
        seedTrack(2, "Deferred", "Artist", "Album", null)
        seedTrack(3, "Pending", "Artist", "Album", null)
        seedQueue(1, 1, DownloadStatus.IN_PROGRESS, createdAt = 100)
        seedQueue(2, 2, DownloadStatus.IN_PROGRESS, createdAt = 200)
        seedQueue(3, 3, DownloadStatus.PENDING, createdAt = 300)

        assertEquals(1, dao.failIfInProgress(1, "boom", DownloadFailureType.NETWORK, 500))
        assertEquals(1, dao.deferIfInProgress(2, "wait:aac"))
        assertEquals(0, dao.failIfInProgress(3, "no", DownloadFailureType.NETWORK, 500))
        assertEquals(DownloadStatus.FAILED, dao.getStatusById(1))
        assertEquals(DownloadStatus.WAITING_FOR_LOSSLESS, dao.getStatusById(2))
        assertEquals(DownloadStatus.PENDING, dao.getStatusById(3))
        // The row keeps why it waits.
        assertEquals("wait:aac", dao.getById(2)?.errorMessage)
    }

    // ── Cancellation durability ─────────────────────────────────────────
    //
    // Cancelling one song on its own is only real if nothing puts it back. The
    // reconciliation pass re-queues any undownloaded track that has no
    // active queue row, so that cancel must read as "active intent" there
    // — otherwise Cancel just restarts the download on the next sync.
    // Clear queue only stops the attempt: the next sync queues the songs again.

    @Test fun `a song cancelled on its own is not re-enqueued by reconciliation`() = runTest {
        seedTrack(1, "Cancelled", "Artist", "Album", null)
        seedPlaylistMembership(trackId = 1)
        seedQueue(1, 1, DownloadStatus.PENDING, createdAt = 100)

        // Still PENDING: already queued, so not an "unqueued" track either.
        assertEquals(emptyList<Long>(), dao.getUnqueuedTrackIds(listOf("SPOTIFY")))

        assertEquals(1, dao.markCancelledIfActive(1, completedAt = 700, keptOut = true))

        assertEquals(emptyList<Long>(), dao.getUnqueuedTrackIds(listOf("SPOTIFY")))
        assertEquals(0, dao.getOrphanedTrackCounts().size)
    }

    @Test fun `a song Clear queue cancelled is re-enqueued by the next reconciliation`() = runTest {
        seedTrack(1, "Cleared", "Artist", "Album", null)
        seedPlaylistMembership(trackId = 1)
        seedQueue(1, 1, DownloadStatus.PENDING, createdAt = 100)

        assertEquals(1, dao.markCancelledIfActive(1, completedAt = 700, keptOut = false))

        assertEquals(listOf(1L), dao.getUnqueuedTrackIds(listOf("SPOTIFY")))
        assertEquals(1, dao.getOrphanedTrackCounts().single().cnt)
    }

    @Test fun `only a cancel on its own leaves the mark`() = runTest {
        seedTrack(1, "On its own", "Artist", "Album", null)
        seedTrack(2, "Cleared", "Artist", "Album", null)
        seedQueue(1, 1, DownloadStatus.WAITING_FOR_LOSSLESS, createdAt = 100, error = "wait:aac")
        seedQueue(2, 2, DownloadStatus.WAITING_FOR_LOSSLESS, createdAt = 100, error = "wait:aac")

        assertEquals(1, dao.markCancelledIfActive(1, completedAt = 700, keptOut = true))
        assertEquals(1, dao.markCancelledIfActive(2, completedAt = 700, keptOut = false))

        assertEquals(KEPT_OUT_MARK, dao.getById(1)!!.errorMessage)
        // Clear queue's cancel keeps nothing, not even the wait reason it had.
        assertNull(dao.getById(2)!!.errorMessage)
        assertEquals(DownloadStatus.SKIPPED, dao.getStatusById(1))
        assertEquals(DownloadStatus.SKIPPED, dao.getStatusById(2))
    }

    @Test fun `a playlist's Download leaves a song cancelled on its own alone, not one Clear queue cancelled`() = runTest {
        seedTrack(1, "On its own", "Artist", "Album", null)
        seedTrack(2, "Cleared", "Artist", "Album", null)
        seedQueue(1, 1, DownloadStatus.PENDING, createdAt = 100)
        seedQueue(2, 2, DownloadStatus.PENDING, createdAt = 100)
        dao.markCancelledIfActive(1, completedAt = 700, keptOut = true)
        dao.markCancelledIfActive(2, completedAt = 700, keptOut = false)

        assertEquals(true, dao.hasRowToLeaveAlone(1))
        assertEquals(false, dao.hasRowToLeaveAlone(2))
    }

    @Test fun `queueing a song again drops only the cancel that stopped an attempt`() = runTest {
        (1L..4L).forEach { seedTrack(it, "Track $it", "Artist", "Album", null) }
        seedQueue(1, 1, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700) // Clear queue
        seedQueue(2, 2, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700, error = KEPT_OUT_MARK)
        seedQueue(3, 3, DownloadStatus.FAILED, createdAt = 100, completedAt = 700, error = "boom")
        seedQueue(4, 4, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700) // not queued again

        dao.dropStoppedCancels(listOf(1L, 2L, 3L))

        assertNull(dao.getById(1))
        assertEquals(DownloadStatus.SKIPPED, dao.getStatusById(2))
        assertEquals(DownloadStatus.FAILED, dao.getStatusById(3))
        assertEquals(DownloadStatus.SKIPPED, dao.getStatusById(4))
    }

    @Test fun `a song Clear queue cancelled during a sync waits for the next sync`() = runTest {
        seedTrack(1, "Cleared during the sync", "Artist", "Album", null)
        seedTrack(2, "Cleared before it", "Artist", "Album", null)
        seedPlaylistMembership(trackId = 1)
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = 1000, trackId = 2))
        val running = db.syncHistoryDao().insert(SyncHistoryEntity(startedAt = Instant.ofEpochMilli(1_000)))
        seedQueue(1, 1, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 1_500)
        seedQueue(2, 2, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700)

        // That sync's own passes leave the song it was told to stop alone.
        assertEquals(listOf(2L), dao.getUnqueuedTrackIds(listOf("SPOTIFY"), runningSync = running))
        assertEquals(true, dao.hasRowToLeaveAlone(1, runningSync = running))
        assertEquals(false, dao.hasRowToLeaveAlone(2, runningSync = running))
        // The user's own Download takes it at once, and the next sync takes it too.
        assertEquals(false, dao.hasRowToLeaveAlone(1))
        val next = db.syncHistoryDao().insert(SyncHistoryEntity(startedAt = Instant.ofEpochMilli(2_000)))
        assertEquals(listOf(1L, 2L), dao.getUnqueuedTrackIds(listOf("SPOTIFY"), runningSync = next).sorted())
    }

    @Test fun `queueSongs checks each song again, so a Retry that landed first keeps its song's one row`() = runTest {
        seedTrack(1, "Retried", "Artist", "Album", null)
        seedTrack(2, "Cleared", "Artist", "Album", null)
        seedQueue(1, 1, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700)
        seedQueue(2, 2, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700)
        // The pass found both needing a row; then the user tapped Retry on song 1 in History.
        assertEquals(1, dao.atomicallyClaimForRetry(1))

        val queued = dao.queueSongs(listOf(DownloadQueueEntity(trackId = 1), DownloadQueueEntity(trackId = 2)), runningSync = null)

        assertEquals(1, queued)
        assertEquals(1, rowCount(trackId = 1))
        assertEquals(DownloadStatus.PENDING, dao.getStatusById(1))
        assertNull("song 2's cancel goes", dao.getById(2))
        assertEquals(DownloadStatus.PENDING, dao.getByTrackId(2)!!.status)
    }

    @Test fun `a tap's row Clear queue stopped keeps the user's ask when the song is queued again`() = runTest {
        seedTrack(1, "Tapped", "Artist", "Album", null)
        seedTrack(2, "The playlist's", "Artist", "Album", null)
        seedQueue(1, 1, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700, userRequested = true)
        seedQueue(2, 2, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700)

        assertEquals(2, dao.queueSongs(listOf(DownloadQueueEntity(trackId = 1), DownloadQueueEntity(trackId = 2)), runningSync = null))

        assertEquals(true, dao.getByTrackId(1)!!.userRequested)
        assertEquals(false, dao.getByTrackId(2)!!.userRequested)
    }

    @Test fun `only a playlist's queueing counts a song waiting for lossless as queued`() = runTest {
        seedTrack(1, "Waiting", "Artist", "Album", null)
        seedQueue(1, 1, DownloadStatus.WAITING_FOR_LOSSLESS, createdAt = 100, error = "wait:aac")

        assertEquals(0, dao.queueSongs(listOf(DownloadQueueEntity(trackId = 1)), runningSync = null))
        // The sync's requeue never counted it (getUnqueuedTrackIds), and still doesn't.
        assertEquals(1, dao.queueSongs(listOf(DownloadQueueEntity(trackId = 1)), runningSync = null, leaveWaiting = false))
    }

    @Test fun `the lossless sweep's requeue moves only a row still waiting`() = runTest {
        seedTrack(1, "Still waiting", "Artist", "Album", null)
        seedTrack(2, "Cancelled meanwhile", "Artist", "Album", null)
        seedQueue(1, 1, DownloadStatus.WAITING_FOR_LOSSLESS, createdAt = 100, error = "wait:aac")
        seedQueue(2, 2, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700, error = KEPT_OUT_MARK)

        assertEquals(1, dao.requeueIfStillWaiting(1))
        assertEquals(DownloadStatus.PENDING, dao.getStatusById(1))
        assertNull(dao.getById(1)!!.errorMessage)
        assertEquals(0, dao.requeueIfStillWaiting(2))
        assertEquals(DownloadStatus.SKIPPED, dao.getStatusById(2))
        assertEquals(KEPT_OUT_MARK, dao.getById(2)!!.errorMessage)
    }

    @Test fun `a playlist has songs queued only while one of them waits or runs`() = runTest {
        seedTrack(1, "Cleared", "Artist", "Album", null)
        seedTrack(2, "Later", "Artist", "Album", null)
        seedPlaylistMembership(trackId = 1)
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = 1000, trackId = 2))
        seedQueue(1, 1, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700)
        assertEquals(false, dao.observeHasQueuedSongs(1000).first())

        seedQueue(2, 2, DownloadStatus.WAITING_FOR_LOSSLESS, createdAt = 100)
        assertEquals(true, dao.observeHasQueuedSongs(1000).first())
    }

    @Test fun `retry claim un-cancels a skipped row`() = runTest {
        seedTrack(1, "Cancelled", "Artist", "Album", null)
        seedQueue(1, 1, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700)

        assertEquals(1, dao.atomicallyClaimForRetry(1))
        assertEquals(DownloadStatus.PENDING, dao.getStatusById(1))
        // And the un-cancelled row is claimable by a worker again.
        assertEquals(1, dao.claimForDownload(1))
    }

    @Test fun `retry claim takes the mark off a song cancelled on its own`() = runTest {
        seedTrack(1, "Cancelled", "Artist", "Album", null)
        seedQueue(1, 1, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700, error = KEPT_OUT_MARK)

        assertEquals(1, dao.atomicallyClaimForRetry(1))
        assertEquals(DownloadStatus.PENDING, dao.getStatusById(1))
        assertNull(dao.getById(1)!!.errorMessage)
    }

    @Test fun `history sweep purges cancelled rows alongside completed ones`() = runTest {
        (1L..6L).forEach { seedTrack(it, "Track $it", "Artist", "Album", null) }
        seedQueue(1, 1, DownloadStatus.COMPLETED, createdAt = 10, completedAt = 200)
        seedQueue(2, 2, DownloadStatus.SKIPPED, createdAt = 20, completedAt = 300)
        seedQueue(3, 3, DownloadStatus.FAILED, createdAt = 30, completedAt = 400)
        seedQueue(4, 4, DownloadStatus.PENDING, createdAt = 40)
        seedQueue(5, 5, DownloadStatus.IN_PROGRESS, createdAt = 50)
        seedQueue(6, 6, DownloadStatus.WAITING_FOR_LOSSLESS, createdAt = 60)

        dao.deleteCompleted()

        // FAILED survives — it is still retryable and drives the Failed
        // Downloads viewer. COMPLETED and SKIPPED are dead history.
        assertNull(dao.getById(1))
        assertNull(dao.getById(2))
        assertEquals(DownloadStatus.FAILED, dao.getStatusById(3))
        // Clear history never touches the queue: waiting and running rows stay.
        assertEquals(DownloadStatus.PENDING, dao.getStatusById(4))
        assertEquals(DownloadStatus.IN_PROGRESS, dao.getStatusById(5))
        assertEquals(DownloadStatus.WAITING_FOR_LOSSLESS, dao.getStatusById(6))
    }

    @Test fun `orphan sweep evicts a cancelled row once its track loses every playlist`() = runTest {
        // sync_id is FK-constrained and the sweep only touches sync-created
        // rows, so the run has to exist.
        val syncId = db.syncHistoryDao().insert(SyncHistoryEntity())
        seedTrack(1, "Kept", "Artist", "Album", null)
        seedTrack(2, "Orphan", "Artist", "Album", null)
        seedPlaylistMembership(trackId = 1)
        seedQueue(1, 1, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700, syncId = syncId)
        seedQueue(2, 2, DownloadStatus.SKIPPED, createdAt = 100, completedAt = 700, syncId = syncId)

        assertEquals(1, dao.deleteOrphanedQueueEntries())

        // Track 1 still lives in a sync-enabled playlist, so its row stays
        // (a song cancelled on its own keeps suppressing re-enqueue with it).
        assertEquals(DownloadStatus.SKIPPED, dao.getStatusById(1))
        assertNull(dao.getById(2))
    }

    /** A sync-enabled, active, non-mix parent — the shape every "is this
     *  track wanted?" predicate in the DAO checks for. */
    private fun rowCount(trackId: Long): Int =
        db.query("SELECT COUNT(*) FROM download_queue WHERE track_id = ?", arrayOf<Any?>(trackId)).use {
            it.moveToFirst()
            it.getInt(0)
        }

    private suspend fun seedPlaylistMembership(trackId: Long) {
        val playlistDao = db.playlistDao()
        playlistDao.insert(
            PlaylistEntity(
                id = trackId * 1000,
                name = "Playlist $trackId",
                source = MusicSource.SPOTIFY,
                syncEnabled = true,
                isActive = true,
            )
        )
        playlistDao.insertCrossRef(
            PlaylistTrackCrossRef(playlistId = trackId * 1000, trackId = trackId)
        )
    }

    private suspend fun seedTrack(
        id: Long,
        title: String,
        artist: String,
        album: String,
        art: String?,
    ) {
        trackDao.insert(
            TrackEntity(
                id = id,
                title = title,
                artist = artist,
                album = album,
                albumArtUrl = art,
                canonicalTitle = title.lowercase(),
                canonicalArtist = artist.lowercase(),
            )
        )
    }

    private suspend fun seedQueue(
        id: Long,
        trackId: Long,
        status: DownloadStatus,
        createdAt: Long,
        completedAt: Long? = null,
        error: String? = null,
        failureType: DownloadFailureType = DownloadFailureType.NONE,
        syncId: Long? = null,
        userRequested: Boolean = false,
    ) {
        dao.insert(
            DownloadQueueEntity(
                id = id,
                trackId = trackId,
                status = status,
                searchQuery = "query",
                createdAt = Instant.ofEpochMilli(createdAt),
                completedAt = completedAt?.let(Instant::ofEpochMilli),
                errorMessage = error,
                failureType = failureType,
                syncId = syncId,
                userRequested = userRequested,
            )
        )
    }
}
