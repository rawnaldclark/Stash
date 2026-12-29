package com.stash.core.data.sync

import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.testing.WorkManagerTestInitHelper
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.dao.KEPT_OUT_MARK
import com.stash.core.data.db.entity.DownloadQueueEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.prefs.DownloadNetworkPreference
import com.stash.core.data.sync.workers.TrackDownloadWorker
import com.stash.core.model.DownloadNetworkMode
import com.stash.core.model.DownloadStatus
import com.stash.core.model.MusicSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours

/**
 * Clearing the queue, or cancelling the last song in it, ends a Pause: left on, the Downloads
 * screen said "Paused" over "No downloads in progress", and the next sync's songs waited for a
 * Resume the user had no reason to tap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class DownloadCancellationControllerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: StashDatabase
    private val queueState = mockk<DownloadQueueState>(relaxed = true)
    private val notifications = SyncNotificationManager(context)
    private val network = mockk<DownloadNetworkPreference> { coEvery { current() } returns DownloadNetworkMode.ANY_NETWORK }
    private val jobs = DownloadJobRegistry()
    private lateinit var controller: DownloadCancellationController

    @Before fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        db = Room.inMemoryDatabaseBuilder(context, StashDatabase::class.java).allowMainThreadQueries().build()
        controller = DownloadCancellationController(context, db.downloadQueueDao(), jobs, queueState, notifications)
    }

    @After fun tearDown() { db.close() }

    @Test fun `clear queue cancels everything and ends the pause`() = runBlocking {
        val songs = (1..3).map { queue(it) }

        assertEquals(3, controller.cancelAll())

        songs.forEach { assertEquals(DownloadStatus.SKIPPED, db.downloadQueueDao().getStatusById(it)) }
        coVerify(exactly = 1) { queueState.setPaused(false) }
    }

    @Test fun `clear queue only stops the attempt, a cancel on its own keeps the song out`() = runBlocking {
        val one = queue(1)
        val rest = (2..3).map { queue(it) }

        controller.cancel(one)
        controller.cancelAll()

        val dao = db.downloadQueueDao()
        assertEquals(KEPT_OUT_MARK, dao.getById(one)!!.errorMessage)
        rest.forEach { assertNull(dao.getById(it)!!.errorMessage) }
        // A playlist's Download queues Clear queue's songs again, never the one cancelled on its own.
        assertEquals(true, dao.hasRowToLeaveAlone(dao.getById(one)!!.trackId))
        rest.forEach { assertEquals(false, dao.hasRowToLeaveAlone(dao.getById(it)!!.trackId)) }
    }

    @Test fun `clear queue on an empty queue still ends the pause`() = runBlocking {
        assertEquals(0, controller.cancelAll())

        coVerify(exactly = 1) { queueState.setPaused(false) }
    }

    /**
     * Owner, 2026-12-26: Clear queue took every song out one by one. The open list is read again after
     * each write, so it may see the whole queue or none of it, never a part.
     */
    @Test fun `clear queue empties a queue of thousands in one step`() = runBlocking {
        val dao = db.downloadQueueDao()
        val songs = 5_000
        val tracks = db.trackDao().insertAll((1..songs).map(::track))
        dao.insertAll(tracks.map { DownloadQueueEntity(trackId = it, userRequested = true) })
        val shown = CopyOnWriteArrayList<Int>()
        val list = launch(Dispatchers.IO) { dao.observeActiveDownloadRows().collect { shown += it.size } }
        withTimeout(30_000) { while (shown.isEmpty()) delay(10) }

        assertEquals(songs, controller.cancelAll())

        withTimeout(30_000) { while (shown.last() != 0) delay(10) }
        list.cancelAndJoin()
        // The list shows at most 500 rows.
        assertEquals(listOf(500, 0), shown.distinct())
        assertEquals(emptyList<Long>(), dao.activeIds())
    }

    @Test fun `clear queue stops the downloads running and leaves other work alone`() = runBlocking {
        val dao = db.downloadQueueDao()
        val running = queue(1)
        val retry = queue(2)
        val finished = queue(3)
        val download = Job()
        val other = Job()
        jobs.claimAndRegister(running, download) { dao.claimForDownload(running) != 0 }
        jobs.claimAndRegister(finished, other) { dao.claimForDownload(finished) != 0 }
        dao.completeIfInProgress(finished, completedAt = 700)
        // A single song's retry, waiting for its turn, and the run that takes the queue.
        SingleTrackDownloadEnqueuer(context, network).enqueueLater(retry, 1.hours)
        TrackDownloadWorker.enqueueResume(context, Constraints.NONE, ExistingWorkPolicy.KEEP, 1.hours).await()

        assertEquals(2, controller.cancelAll())

        assertTrue(download.isCancelled)
        assertFalse(other.isCancelled)
        assertEquals(DownloadStatus.COMPLETED, dao.getStatusById(finished))
        assertEquals(WorkInfo.State.CANCELLED, runState(SingleTrackDownloadEnqueuer.workName(retry)))
        assertEquals(WorkInfo.State.ENQUEUED, runState(TrackDownloadWorker.RESUME_WORK_NAME))
    }

    /** Pixel 5, 2026-12-26: "Downloads slowed down", with a time for its next try, stayed over an empty queue. */
    @Test fun `with nothing left queued, Downloads slowed down goes`() = runBlocking {
        notifications.createChannels()
        notifications.showRateLimited(retryAtMs = 1_000)
        val first = queue(1)
        val last = queue(2)
        assertEquals(1, notificationsShown())

        controller.cancel(first)
        assertEquals("one song still waits for that try", 1, notificationsShown())
        controller.cancel(last)
        assertEquals(0, notificationsShown())

        notifications.showRateLimited(retryAtMs = 1_000)
        queue(3)
        controller.cancelAll()
        assertEquals(0, notificationsShown())
    }

    @Test fun `clear queue finishes even when the screen closes right after the tap`() = runBlocking {
        val songs = (1..3).map { queue(it) }

        val tap = launch(start = CoroutineStart.UNDISPATCHED) { controller.cancelAll() }
        tap.cancelAndJoin()

        songs.forEach { assertEquals(DownloadStatus.SKIPPED, db.downloadQueueDao().getStatusById(it)) }
        coVerify(exactly = 1) { queueState.setPaused(false) }
    }

    @Test fun `cancelling the last song left ends the pause`() = runBlocking {
        val first = queue(1)
        val last = queue(2)

        controller.cancel(first)
        coVerify(exactly = 0) { queueState.setPaused(any()) }

        controller.cancel(last)
        coVerify(exactly = 1) { queueState.setPaused(false) }
    }

    @Test fun `a cancel that changed nothing leaves the pause alone`() = runBlocking {
        val song = queue(1)
        controller.cancel(song)

        assertEquals(false, controller.cancel(song))
        coVerify(exactly = 1) { queueState.setPaused(false) }
    }

    private suspend fun queue(n: Int): Long =
        db.downloadQueueDao().insert(
            DownloadQueueEntity(trackId = db.trackDao().insert(track(n)), userRequested = true, searchQuery = "artist - song $n"),
        )

    private fun track(n: Int) = TrackEntity(
        title = "Song $n", artist = "Artist", durationMs = 1000L, source = MusicSource.YOUTUBE,
        canonicalTitle = "song $n", canonicalArtist = "artist",
    )

    private fun notificationsShown(): Int =
        shadowOf(context.getSystemService(NotificationManager::class.java)).size()

    private fun runState(uniqueName: String): WorkInfo.State =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(uniqueName).get().single().state
}
