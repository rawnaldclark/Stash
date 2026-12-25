package com.stash.core.data.sync.workers

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.stash.core.auth.TokenManager
import com.stash.core.auth.model.AuthService
import com.stash.core.auth.spotify.SpotifyAccounts
import com.stash.core.data.blocklist.BlocklistGuard
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.library.LibraryReconciliationUseCase
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.sync.AuthExpiryState
import com.stash.core.data.sync.DownloadJobRegistry
import com.stash.core.data.sync.SyncLog
import com.stash.core.data.sync.SyncPhase
import com.stash.core.data.sync.SyncPreferencesManager
import com.stash.core.data.sync.SyncStateManager
import com.stash.core.data.sync.TrackMatcher
import com.stash.core.data.sync.UnreadPlaylists
import com.stash.core.data.sync.auth.SpotifyAuthHealthProbe
import com.stash.core.data.sync.auth.YoutubeAuthHealthProbe
import com.stash.core.data.sync.connectedDownloadSources
import com.stash.core.data.sync.unreadPlaylistsIn
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import com.stash.core.model.StepStatus
import com.stash.core.model.SyncMode
import com.stash.core.model.SyncResult
import com.stash.core.model.SyncState
import com.stash.core.model.SyncStepResult
import com.stash.data.spotify.SpotifyLibrary
import com.stash.data.spotify.SpotifyLibraryPage
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.PagedPlaylists
import com.stash.data.ytmusic.model.PagedTracks
import com.stash.data.ytmusic.model.YTMusicPlaylist
import com.stash.data.ytmusic.model.YTMusicTrack
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Songs added to a YouTube playlist reach Downloads (ParaliyzedEvo/Stash#481), or the sync says why they didn't. Driven
 * through [PlaylistFetchWorker], [DiffWorker] and the download step's requeue ([LibraryReconciliationUseCase]), as the
 * sync chain runs them in Download mode, on a real in-memory database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class YouTubeNewSongsSyncTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: StashDatabase

    private val downloadMode = mockk<StreamingPreference> { coEvery { current() } returns false }
    private val tokenManager = mockk<TokenManager> {
        coEvery { isAuthenticated(AuthService.YOUTUBE_MUSIC) } returns true
        coEvery { hasSoundCloudConnection() } returns false
    }
    private var spotifyConnected = false
    private val spotifyAccounts = mockk<SpotifyAccounts> { coEvery { isSpotifyAuthenticated() } answers { spotifyConnected } }

    /** Spotify, when connected: signed in, with nothing in its library. */
    private val spotify = mockk<SpotifyLibrary>(relaxed = true) {
        coEvery { getUserPlaylists(any(), any(), any()) } returns
            SpotifyLibraryPage(emptyList(), folderUris = emptyList(), rawItemCount = 0)
        coEvery { getLikedSongs(any(), any()) } returns SyncResult.Empty("no liked songs")
    }

    /** What the sync's check of the YouTube sign-in finds. */
    private var youTubeSignInExpired = false
    private val syncStateManager = SyncStateManager()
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
    }
    private val syncLog = SyncLog()

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, StashDatabase::class.java).allowMainThreadQueries().build()
    }

    @After fun tearDown() = db.close()

    /**
     * Stash knew the song from Spotify, which isn't connected any more: the sync put it in the playlist, and neither the
     * requeue nor the download step took it, because the song's own service wasn't connected. It never showed in Downloads.
     */
    @Test fun `a song Stash already knows from Spotify is downloaded once it joins a YouTube playlist`() = runBlocking {
        playlist("PLmine")
        val known = track("Known Song", spotifyUri = "spotify:track:known")
        account("PLmine" to listOf("Known Song", "Brand New"))

        sync()

        assertEquals(listOf("Brand New", "Known Song"), waitingToDownload())
        assertEquals("the row Stash had, not a second one", 1, db.trackDao().getAllForIntegrityScan().count { it.title == "Known Song" })
        assertEquals(MusicSource.SPOTIFY, db.trackDao().getById(known)!!.source)
    }

    @Test fun `a switched-off YouTube playlist still downloads nothing`() = runBlocking {
        playlist("PLmine", syncEnabled = false)
        track("Known Song", spotifyUri = "spotify:track:known")
        account("PLmine" to listOf("Known Song", "Brand New"))

        sync()

        assertEquals(emptyList<String>(), waitingToDownload())
    }

    // ── A sign-in that ran out ───────────────────────────────────────────

    /**
     * YouTube answers a dead sign-in as it would a visitor: a library with nothing in it. The sync "worked" every day, the
     * songs added since never came, and nothing said why.
     */
    @Test fun `a YouTube sign-in that ran out is said, and nothing there is read or hidden`() = runBlocking {
        val mine = playlist("PLmine")
        spotifyConnected = true
        youTubeSignInExpired = true

        val syncId = sync()

        assertEquals(AuthExpiryState(spotifyExpired = false, youtubeExpired = true), syncStateManager.authExpiry.value)
        assertTrue("the live log says it: ${warnings()}", "YouTube Music — sign in again to sync it (kept as it was)" in warnings())
        assertEquals("and so does Sync History", StepStatus.ERROR, steps(syncId).single { it.step == "signIn" }.status)
        assertTrue("Spotify still syncs", steps(syncId).any { it.service == "SPOTIFY" && it.step == "getUserPlaylists" })
        assertTrue("Refresh takes none of it for gone", db.playlistDao().getById(mine)!!.isActive)
        verify { youTube wasNot io.mockk.Called }
    }

    @Test fun `with only YouTube connected, a sign-in that ran out stops the sync and says so`() = runBlocking {
        youTubeSignInExpired = true

        val result = fetch()

        assertTrue("$result", result is ListenableWorker.Result.Failure)
        val syncId = (result as ListenableWorker.Result.Failure).outputData.getLong(PlaylistFetchWorker.KEY_SYNC_ID, -1L)
        val run = db.syncHistoryDao().getById(syncId)!!
        assertEquals(SyncState.FAILED, run.status)
        assertEquals("Credentials expired — re-authenticate to resume sync", run.errorMessage)
        assertTrue(syncStateManager.phase.value is SyncPhase.Error)
        assertTrue(syncStateManager.authExpiry.value.youtubeExpired)
        verify { youTube wasNot io.mockk.Called }
    }

    @Test fun `a sync that finds the sign-in working takes the notice away`() = runBlocking {
        syncStateManager.onAuthExpiryProbed(AuthExpiryState(spotifyExpired = false, youtubeExpired = true))
        account("PLmine" to listOf("Brand New"))

        sync()

        assertFalse(syncStateManager.authExpiry.value.anyExpired)
        assertTrue(warnings().isEmpty())
    }

    // ── A playlist that can't be read ────────────────────────────────────

    @Test fun `a YouTube playlist that can't be read is named, and the rest still sync`() = runBlocking {
        val unread = playlist("PLunread")
        playlist("PLmine")
        account("PLmine" to listOf("Brand New"), "PLunread" to emptyList())
        coEvery { youTube.getPlaylistTracks("PLunread", any()) } returns SyncResult.Error("page did not load")

        val syncId = sync()

        val step = steps(syncId).single { it.step == "getUserPlaylists" }
        assertEquals(StepStatus.ERROR, step.status)
        assertEquals("couldn't read 1 playlist: PLunread (kept as it was)", step.errorMessage)
        assertEquals("the one that was read still counts", 1, step.itemCount)
        assertEquals(
            "what the Recent syncs row reads back",
            UnreadPlaylists(1, listOf("PLunread")),
            unreadPlaylistsIn(db.syncHistoryDao().getById(syncId)!!.diagnostics),
        )
        assertEquals(listOf("PLunread — couldn't read its songs (kept as it was)"), warnings())
        assertTrue(db.playlistDao().getById(unread)!!.isActive)
        assertEquals(listOf("Brand New"), waitingToDownload())
    }

    @Test fun `a YouTube playlist with no songs was read fine`() = runBlocking {
        playlist("PLempty")
        account("PLempty" to emptyList())
        coEvery { youTube.getPlaylistTracks("PLempty", any()) } returns SyncResult.Empty("no songs")

        val syncId = sync()

        val step = steps(syncId).single { it.step == "getUserPlaylists" }
        assertEquals(StepStatus.SUCCESS, step.status)
        assertNull(step.errorMessage)
        assertEquals(1, step.itemCount)
        assertTrue(warnings().isEmpty())
    }

    // ── Fixtures ─────────────────────────────────────────────────────────

    private suspend fun playlist(sourceId: String, syncEnabled: Boolean = true): Long = db.playlistDao().insert(
        PlaylistEntity(
            name = sourceId, source = MusicSource.YOUTUBE, sourceId = sourceId, type = PlaylistType.CUSTOM, syncEnabled = syncEnabled,
        ),
    )

    private suspend fun track(title: String, spotifyUri: String): Long = db.trackDao().insert(
        TrackEntity(
            title = title, artist = "Artist", durationMs = 200_000L, source = MusicSource.SPOTIFY, spotifyUri = spotifyUri,
            canonicalTitle = TrackMatcher().canonicalTitle(title), canonicalArtist = TrackMatcher().canonicalArtist("Artist"),
        ),
    )

    /** The account's playlists, each with its songs by title. */
    private fun account(vararg playlists: Pair<String, List<String>>) {
        coEvery { youTube.getUserPlaylists() } returns
            SyncResult.Success(PagedPlaylists(playlists.map { (id, _) -> YTMusicPlaylist(playlistId = id, title = id) }))
        for ((id, songs) in playlists) {
            coEvery { youTube.getPlaylistTracks(id, any()) } returns SyncResult.Success(
                PagedTracks(songs.map { YTMusicTrack(videoId = "vid-$it", title = it, artists = "Artist", durationMs = 200_000L) }),
            )
        }
    }

    /** What the sync's download step takes, by title. */
    private suspend fun waitingToDownload(): List<String> =
        db.downloadQueueDao().getAllPendingBySources(connectedDownloadSources(tokenManager, spotifyAccounts))
            .map { db.trackDao().getById(it.trackId)!!.title }.sorted()

    private suspend fun steps(syncId: Long): List<SyncStepResult> =
        Json.decodeFromString(db.syncHistoryDao().getById(syncId)!!.diagnostics!!)

    /** The live log's warnings. */
    private fun warnings(): List<String> = syncLog.lines.value.filter { it.level == SyncLog.Level.WARN }.map { it.text }

    /** The sync's first step: reads the connected services. */
    private suspend fun fetch(): ListenableWorker.Result = TestListenableWorkerBuilder<PlaylistFetchWorker>(context)
        .setWorkerFactory(factory { appContext, params ->
            PlaylistFetchWorker(
                appContext, params,
                tokenManager = tokenManager,
                spotifyAccounts = spotifyAccounts,
                spotifyLibrary = spotify,
                ytMusicApiClient = youTube,
                innerTubeClient = mockk(relaxed = true),
                playlistDao = db.playlistDao(),
                syncHistoryDao = db.syncHistoryDao(),
                remoteSnapshotDao = db.remoteSnapshotDao(),
                syncStateManager = syncStateManager,
                syncLog = syncLog,
                syncNotificationManager = mockk(relaxed = true),
                syncPreferencesManager = syncPreferencesManager,
                spotifyAuthHealthProbe = mockk<SpotifyAuthHealthProbe> { coEvery { isExpired() } returns false },
                youtubeAuthHealthProbe = mockk<YoutubeAuthHealthProbe> { coEvery { isExpired() } answers { youTubeSignInExpired } },
                streamingPreference = downloadMode,
                syncUndoDao = db.syncUndoDao(),
            )
        })
        .build()
        .doWork()

    /** One sync, as the chain runs it, up to the download step's requeue. Answers its id. */
    private suspend fun sync(): Long {
        val fetched = fetch()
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
                    streamingPreference = downloadMode,
                    syncUndoDao = db.syncUndoDao(),
                    syncLog = syncLog,
                    canonicalRecompute = mockk(relaxed = true),
                )
            })
            .build()
            .doWork()
        assertTrue("diff must succeed: $diffed", diffed is ListenableWorker.Result.Success)
        LibraryReconciliationUseCase(
            db.downloadQueueDao(), db.trackDao(), tokenManager, spotifyAccounts, db.playlistDao(), DownloadJobRegistry(),
        ).reconcile(syncId = syncId)
        return syncId
    }

    private fun factory(create: (Context, WorkerParameters) -> ListenableWorker) = object : WorkerFactory() {
        override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
            create(appContext, workerParameters)
    }
}
