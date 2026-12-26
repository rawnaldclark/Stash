package com.stash.core.data.sync.workers

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.stash.core.common.TrackCanonical
import com.stash.core.data.blocklist.BlocklistGuard
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.dao.SyncHistoryDao
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.RemotePlaylistSnapshotEntity
import com.stash.core.data.db.entity.RemoteTrackSnapshotEntity
import com.stash.core.data.db.entity.SyncHistoryEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.SyncPreferencesManager
import com.stash.core.data.sync.SyncStateManager
import com.stash.core.data.sync.TrackMatcher
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import com.stash.core.model.SyncMode
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a sync's cover may replace in a song's row (failure path 4 of the catalog title and cover
 * work): a YouTube sync brings the video's thumbnail with every run, and used to write it over the
 * album cover a lossless match had stored, so the library's lists went back to the video frame.
 *
 * Runs the real worker on a real DB; the row's cover address is read back from the table.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class DiffWorkerCoverRuleTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: StashDatabase

    private val remoteSnapshotDao = mockk<com.stash.core.data.db.dao.RemoteSnapshotDao>()
    private val syncHistoryDao = mockk<SyncHistoryDao>(relaxed = true)
    private val syncStateManager = mockk<SyncStateManager>(relaxed = true)
    private val musicRepository = mockk<MusicRepository>(relaxed = true)
    private val syncPreferencesManager = mockk<SyncPreferencesManager>()
    private val blocklistGuard = mockk<BlocklistGuard>()
    private val streamingPreference = mockk<StreamingPreference>()

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        runBlocking { db.syncHistoryDao().insert(SyncHistoryEntity(id = SYNC_ID)) }
        coEvery { blocklistGuard.isBlocked(any(), any(), any(), any()) } returns false
        coEvery { streamingPreference.current() } returns true // Streaming mode: nothing is queued, only rows change.
        every { syncPreferencesManager.spotifySyncMode } returns flowOf(SyncMode.ACCUMULATE)
        every { syncPreferencesManager.youtubeSyncMode } returns flowOf(SyncMode.ACCUMULATE)
        every { syncPreferencesManager.pinNewPlaylists } returns flowOf(false)
        every { syncPreferencesManager.mixStackSeeded } returns flowOf(true)
    }

    @After fun tearDown() = db.close()

    @Test fun `a sync's video thumbnail does not replace a stored catalog cover`() = runBlocking {
        val covers = listOf(TIDAL_COVER, QOBUZ_COVER, ADDON_COVER, SPOTIFY_COVER)
        val ids = covers.mapIndexed { n, cover -> row("Song number $n", "video00000$n", art = cover) }
        youtubePlaylist(
            *covers.indices.map { n -> snapshot("Song number $n", "video00000$n", position = n, art = frame("video00000$n")) }.toTypedArray(),
        )

        buildWorker().doWork()

        covers.forEachIndexed { n, cover -> assertEquals(cover, db.trackDao().getById(ids[n])!!.albumArtUrl) }
    }

    @Test fun `a row with a video frame still takes the sync's new thumbnail`() = runBlocking {
        val id = row("Song", "video000001", art = "https://i.ytimg.com/vi/video000001/hqdefault.jpg")
        youtubePlaylist(snapshot("Song", "video000001", position = 0, art = frame("video000001")))

        buildWorker().doWork()

        assertEquals(frame("video000001"), db.trackDao().getById(id)!!.albumArtUrl)
    }

    @Test fun `a row with no cover takes the sync's thumbnail`() = runBlocking {
        val id = row("Song", "video000001", art = null)
        youtubePlaylist(snapshot("Song", "video000001", position = 0, art = frame("video000001")))

        buildWorker().doWork()

        assertEquals(frame("video000001"), db.trackDao().getById(id)!!.albumArtUrl)
    }

    @Test fun `an album cover a sync brings replaces a stored video frame and a stored cover, as before`() = runBlocking {
        val framed = row("Song A", "video00000A", art = frame("video00000A"))
        val covered = row("Song B", "video00000B", art = TIDAL_COVER)
        youtubePlaylist(
            snapshot("Song A", "video00000A", position = 0, art = YTM_COVER),
            snapshot("Song B", "video00000B", position = 1, art = YTM_COVER),
        )

        buildWorker().doWork()

        assertEquals(YTM_COVER, db.trackDao().getById(framed)!!.albumArtUrl)
        assertEquals(YTM_COVER, db.trackDao().getById(covered)!!.albumArtUrl)
    }

    @Test fun `a new song is stored with the sync's thumbnail`() = runBlocking {
        youtubePlaylist(snapshot("Brand New", "video00000N", position = 0, art = frame("video00000N")))

        buildWorker().doWork()

        val row = db.trackDao().findByYoutubeId("video00000N")
        assertNotNull(row)
        assertEquals(frame("video00000N"), row!!.albumArtUrl)
    }

    // ── Fixtures ───────────────────────────────────────────────────────────

    private fun frame(videoId: String) = "https://i.ytimg.com/vi/$videoId/maxresdefault.jpg"

    private suspend fun row(title: String, youtubeId: String, art: String?): Long = db.trackDao().insert(
        TrackEntity(
            title = title, artist = ARTIST, durationMs = 200_000L, youtubeId = youtubeId,
            source = MusicSource.YOUTUBE, albumArtUrl = art,
            canonicalTitle = TrackCanonical.title(title), canonicalArtist = TrackCanonical.artist(ARTIST),
        ),
    )

    private fun snapshot(title: String, youtubeId: String, position: Int, art: String?) =
        RemoteTrackSnapshotEntity(
            syncId = SYNC_ID, snapshotPlaylistId = SNAPSHOT_ID, title = title, artist = ARTIST,
            youtubeId = youtubeId, durationMs = 200_000L, position = position, albumArtUrl = art,
        )

    /** A switched-on YouTube playlist whose fetched snapshot is [tracks]; returns its id. */
    private suspend fun youtubePlaylist(vararg tracks: RemoteTrackSnapshotEntity): Long {
        val sourceId = "PLyoutube"
        val id = db.playlistDao().insert(
            PlaylistEntity(name = "Liked", source = MusicSource.YOUTUBE, sourceId = sourceId, type = PlaylistType.CUSTOM, syncEnabled = true),
        )
        coEvery { remoteSnapshotDao.getPlaylistSnapshotsBySyncId(SYNC_ID) } returns listOf(
            RemotePlaylistSnapshotEntity(
                id = SNAPSHOT_ID, syncId = SYNC_ID, source = MusicSource.YOUTUBE, sourcePlaylistId = sourceId,
                playlistName = "Liked", playlistType = PlaylistType.CUSTOM,
            ),
        )
        coEvery { remoteSnapshotDao.getTrackSnapshotsByPlaylistId(SNAPSHOT_ID) } returns tracks.toList()
        return id
    }

    private fun buildWorker(): DiffWorker = TestListenableWorkerBuilder<DiffWorker>(context)
        .setInputData(workDataOf(PlaylistFetchWorker.KEY_SYNC_ID to SYNC_ID))
        .setWorkerFactory(object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ) = DiffWorker(
                appContext, workerParameters,
                database = db,
                remoteSnapshotDao = remoteSnapshotDao,
                trackDao = db.trackDao(),
                playlistDao = db.playlistDao(),
                downloadQueueDao = db.downloadQueueDao(),
                syncHistoryDao = syncHistoryDao,
                trackMatcher = TrackMatcher(),
                syncStateManager = syncStateManager,
                musicRepository = musicRepository,
                syncPreferencesManager = syncPreferencesManager,
                blocklistGuard = blocklistGuard,
                streamingPreference = streamingPreference,
                syncUndoDao = db.syncUndoDao(),
                syncLog = com.stash.core.data.sync.SyncLog(),
                canonicalRecompute = io.mockk.mockk(relaxed = true),
            )
        })
        .build()

    private companion object {
        const val SYNC_ID = 1L
        const val SNAPSHOT_ID = 7L
        const val ARTIST = "Some Artist"
        const val TIDAL_COVER = "https://resources.tidal.com/images/aa/bb/cc/1280x1280.jpg"
        const val QOBUZ_COVER = "https://static.qobuz.com/images/covers/ab/cd/0060254788359_600.jpg"
        const val ADDON_COVER = "https://addon-host.example/covers/1.jpg"
        const val SPOTIFY_COVER = "https://i.scdn.co/image/ab67616d0000b273abc"
        const val YTM_COVER = "https://lh3.googleusercontent.com/abc=w544-h544-l90-rj"
    }
}
