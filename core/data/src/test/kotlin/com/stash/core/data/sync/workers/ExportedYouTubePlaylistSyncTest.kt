package com.stash.core.data.sync.workers

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.stash.core.auth.TokenManager
import com.stash.core.auth.model.AuthService
import com.stash.core.data.blocklist.BlocklistGuard
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.sync.SyncLog
import com.stash.core.data.sync.SyncPreferencesManager
import com.stash.core.data.sync.TrackMatcher
import com.stash.core.data.sync.auth.YoutubeAuthHealthProbe
import com.stash.core.data.youtube.ExportedYouTubePlaylists
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import com.stash.core.model.SyncMode
import com.stash.core.model.SyncResult
import com.stash.core.model.SyncStepResult
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.PagedPlaylists
import com.stash.data.ytmusic.model.PagedTracks
import com.stash.data.ytmusic.model.YTMusicPlaylist
import com.stash.data.ytmusic.model.YTMusicTrack
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A playlist "Add to YouTube Music" made (#1111) is on the account's list of playlists, so the next sync used to bring it
 * back: in Stream only it showed beside the one it was made from. Driven through [PlaylistFetchWorker] and [DiffWorker], as the
 * sync chain runs them, on a real in-memory database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ExportedYouTubePlaylistSyncTest {
    @get:Rule val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: StashDatabase
    private lateinit var exported: ExportedYouTubePlaylists

    /** Stream only: every playlist's songs are linked, whether it is switched on or not. */
    private val streamingPreference = mockk<StreamingPreference> { coEvery { current() } returns true }
    private val tokenManager = mockk<TokenManager> {
        coEvery { isAuthenticated(AuthService.YOUTUBE_MUSIC) } returns true
    }
    private val syncPreferencesManager = mockk<SyncPreferencesManager> {
        every { discoverAutoMixes } returns flowOf(false)
        every { mixStackSeeded } returns flowOf(true)
        every { spotifySyncMode } returns flowOf(SyncMode.REFRESH)
        every { youtubeSyncMode } returns flowOf(SyncMode.REFRESH)
        every { youtubeLikedStudioOnly } returns flowOf(false)
        every { pinNewPlaylists } returns flowOf(false)
    }
    private val youTube = mockk<YTMusicApiClient> {
        coEvery { getHomeMixes() } returns SyncResult.Empty("no mixes")
        coEvery { getLikedSongs() } returns SyncResult.Empty("no liked songs")
        coEvery { getSavedAlbums() } returns SyncResult.Empty("no albums")
        coEvery { getPlaylistTracks(any(), any()) } answers {
            val id = firstArg<String>()
            SyncResult.Success(PagedTracks(listOf(YTMusicTrack(videoId = "video-$id", title = "Song on $id", artists = "Artist"))))
        }
    }

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, StashDatabase::class.java).allowMainThreadQueries().build()
        val file = folder.newFile("exported_youtube_playlists.preferences_pb").also { it.delete() }
        exported = ExportedYouTubePlaylists(PreferenceDataStoreFactory.create { file }, db.playlistDao())
        account("PLcopy1" to "Road trip", "PLcopy2" to "Road trip", "PLtheirs" to "Theirs")
    }

    @After fun tearDown() = db.close()

    @Test fun `playlists added to YouTube Music don't come back beside the one they were made from`() = runBlocking {
        val original = insert("Road trip", "custom_1")
        // "Add another copy": every one is remembered.
        exported.remember("PLcopy1", original)
        exported.remember("VLPLcopy2", original)

        val step = sync()

        assertEquals(listOf("custom_1", "PLtheirs"), inLibrary())
        assertEquals(1, step.itemCount)
        assertEquals("2 made with Add to YouTube Music left out, the originals are here", step.note)
    }

    @Test fun `once the original is gone, the one on YouTube Music syncs like any other`() = runBlocking {
        val original = insert("Road trip", "custom_1")
        exported.remember("PLcopy1", original)
        exported.remember("PLcopy2", insert("Other", "custom_2"))
        sync()
        assertEquals(listOf("custom_1", "custom_2", "PLtheirs"), inLibrary())

        db.playlistDao().deleteById(original)
        val step = sync()

        assertEquals(listOf("custom_2", "PLcopy1", "PLtheirs"), inLibrary())
        assertEquals(2, step.itemCount)

        // Taken out of the library rather than deleted: gone as well.
        db.playlistDao().setUserHidden(db.playlistDao().findBySourceId("custom_2")!!.id, true)
        sync()
        assertEquals(listOf("PLcopy1", "PLcopy2", "PLtheirs"), inLibrary())
    }

    @Test fun `a restored backup gives the original another row, and its copy stays out`() = runBlocking {
        val original = insert("Road trip", "custom_1")
        exported.remember("PLcopy1", original)
        db.playlistDao().deleteById(original)
        insert("Something else", "custom_9")
        insert("Road trip", "custom_1")
        account("PLcopy1" to "Road trip")

        sync()

        assertEquals(listOf("custom_1", "custom_9"), inLibrary())
    }

    @Test fun `a playlist from another device keeps its copy out while the first sync after a restore hasn't finished`() = runBlocking {
        val original = insert("Road trip", "custom_sync_m_AAAAAAAAAAAAAAAA")
        exported.remember("PLcopy1", original)
        account("PLcopy1" to "Road trip")
        db.mirrorDao().releaseMirrored() // as that sync begins
        val key = db.playlistDao().getById(original)!!.sourceId
        assertTrue(key, key != "custom_sync_m_AAAAAAAAAAAAAAAA")

        sync()
        assertEquals(listOf(key), inLibrary())

        // Gone meanwhile: its copy syncs like any other.
        db.playlistDao().deleteById(original)
        sync()
        assertEquals(listOf("PLcopy1"), inLibrary())
    }

    @Test fun `a sync that can't tell which are its own leaves none out`() = runBlocking {
        insert("Road trip", "custom_1")
        exported = mockk { coEvery { doubles() } throws java.io.IOException("unreadable") }

        sync()

        assertEquals(listOf("custom_1", "PLcopy1", "PLcopy2", "PLtheirs"), inLibrary())
    }

    // ── Fixtures ─────────────────────────────────────────────────────────

    private fun account(vararg playlists: Pair<String, String>) {
        coEvery { youTube.getUserPlaylists() } returns
            SyncResult.Success(PagedPlaylists(playlists.map { (id, title) -> YTMusicPlaylist(playlistId = id, title = title) }))
    }

    private suspend fun insert(name: String, sourceId: String): Long = db.playlistDao().insert(
        PlaylistEntity(name = name, source = MusicSource.BOTH, sourceId = sourceId, type = PlaylistType.CUSTOM),
    )

    /** The playlists Library shows in Stream only, by source id. */
    private suspend fun inLibrary(): List<String> =
        db.playlistDao().getAllVisible(includeStreamable = true).first().map { it.sourceId }.sortedBy { it.lowercase() }

    /** One sync, as the chain runs it; answers what it noted about the account's playlists. */
    private suspend fun sync(): SyncStepResult {
        val fetched = TestListenableWorkerBuilder<PlaylistFetchWorker>(context)
            .setWorkerFactory(factory { appContext, params ->
                PlaylistFetchWorker(
                    appContext, params,
                    tokenManager = tokenManager,
                    spotifyAccounts = mockk { coEvery { isSpotifyAuthenticated() } returns false },
                    spotifyLibrary = mockk(relaxed = true),
                    ytMusicApiClient = youTube,
                    innerTubeClient = mockk(relaxed = true),
                    playlistDao = db.playlistDao(),
                    syncHistoryDao = db.syncHistoryDao(),
                    remoteSnapshotDao = db.remoteSnapshotDao(),
                    syncStateManager = mockk(relaxed = true),
                    syncLog = SyncLog(),
                    syncNotificationManager = mockk(relaxed = true),
                    syncPreferencesManager = syncPreferencesManager,
                    spotifyAuthHealthProbe = mockk(relaxed = true),
                    youtubeAuthHealthProbe = mockk<YoutubeAuthHealthProbe> { coEvery { isExpired() } returns false },
                    streamingPreference = streamingPreference,
                    syncUndoDao = db.syncUndoDao(),
                    exportedPlaylists = exported,
                )
            })
            .build()
            .doWork()
        assertTrue("fetch must succeed: $fetched", fetched is ListenableWorker.Result.Success)
        val data = (fetched as ListenableWorker.Result.Success).outputData
        val syncId = data.getLong(PlaylistFetchWorker.KEY_SYNC_ID, -1L)
        val diffed = TestListenableWorkerBuilder<DiffWorker>(context)
            .setInputData(workDataOf(*data.keyValueMap.map { (k, v) -> k to v }.toTypedArray()))
            .setWorkerFactory(factory { appContext, params ->
                DiffWorker(
                    appContext, params,
                    database = db,
                    remoteSnapshotDao = db.remoteSnapshotDao(),
                    trackDao = db.trackDao(),
                    playlistDao = db.playlistDao(),
                    downloadQueueDao = db.downloadQueueDao(),
                    syncHistoryDao = db.syncHistoryDao(),
                    trackMatcher = TrackMatcher(),
                    syncStateManager = mockk(relaxed = true),
                    musicRepository = mockk(relaxed = true),
                    syncPreferencesManager = syncPreferencesManager,
                    blocklistGuard = mockk<BlocklistGuard> { coEvery { isBlocked(any(), any(), any(), any()) } returns false },
                    streamingPreference = streamingPreference,
                    syncUndoDao = db.syncUndoDao(),
                    syncLog = SyncLog(),
                    canonicalRecompute = mockk(relaxed = true),
                )
            })
            .build()
            .doWork()
        assertTrue("diff must succeed: $diffed", diffed is ListenableWorker.Result.Success)
        return Json.decodeFromString<List<SyncStepResult>>(db.syncHistoryDao().getById(syncId)!!.diagnostics!!)
            .single { it.step == "getUserPlaylists" }
    }

    private fun factory(make: (Context, WorkerParameters) -> ListenableWorker) = object : WorkerFactory() {
        override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
            make(appContext, workerParameters)
    }
}
