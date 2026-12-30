package com.stash.core.data.library

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.auth.TokenManager
import com.stash.core.auth.spotify.SpotifyAccounts
import com.stash.core.data.db.LoneCancelBackfill
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.dao.KEPT_OUT_MARK
import com.stash.core.data.db.entity.DownloadQueueEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.ScanFolderEntity
import com.stash.core.data.db.entity.ScannedSongEntity
import com.stash.core.data.db.entity.SyncHistoryEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.sync.DownloadJobRegistry
import com.stash.core.model.DownloadStatus
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Only a sync requeues songs (#532). Library Health's Verify (a reconcile with no sync
 * run) filed rows outside any sync, which nothing but the background drain took: it
 * downloaded them unasked at every app start, Stream-only included. They also hid
 * their songs from the next Download-mode sync's own requeue.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class LibraryReconciliationRequeueTest {

    private lateinit var db: StashDatabase

    // No service connected: the requeue then looks at BOTH-source songs only.
    private val tokens = mockk<TokenManager> {
        coEvery { isAuthenticated(any()) } returns false
        coEvery { hasSoundCloudConnection() } returns false
    }
    private val spotify = mockk<SpotifyAccounts> { coEvery { isSpotifyAuthenticated() } returns false }

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After fun tearDown() { db.close() }

    @Test fun `Verify queues nothing`() = runTest {
        val song = missingSong()

        val result = reconciler().reconcile()

        assertEquals(0, result.unqueuedRequeued)
        assertNull(db.downloadQueueDao().getByTrackId(song))
    }

    @Test fun `a sync's reconcile still requeues, with its own sync id`() = runTest {
        val song = missingSong()
        val run = db.syncHistoryDao().insert(SyncHistoryEntity())

        val result = reconciler().reconcile(syncId = run)

        assertEquals(1, result.unqueuedRequeued)
        assertEquals(run, db.downloadQueueDao().getByTrackId(song)!!.syncId)
    }

    @Test fun `reconcile clears a leftover, so the sync requeues its song in the same pass`() = runTest {
        val song = missingSong()
        // What Verify used to file: no sync run, no search query, not asked for.
        db.downloadQueueDao().insert(DownloadQueueEntity(trackId = song))
        val run = db.syncHistoryDao().insert(SyncHistoryEntity())

        val result = reconciler().reconcile(syncId = run)

        assertEquals(1, result.orphansSwept)
        assertEquals(1, result.unqueuedRequeued)
        assertEquals(run, db.downloadQueueDao().getByTrackId(song)!!.syncId)
        assertEquals(
            listOf(DownloadStatus.PENDING.name to 1),
            db.downloadQueueDao().getStatusCounts().map { it.status to it.count },
        )
    }

    /**
     * Clear queue stops an attempt; the next sync is a new one (owner, 2026-11-09). A song the user
     * cancelled on its own stays out. The sync's row replaces the cleared one, so History doesn't
     * list the song as cancelled while it downloads.
     */
    @Test fun `a sync requeues a song Clear queue cancelled, never one cancelled on its own`() = runTest {
        val cleared = missingSong(title = "Cleared")
        val keptOut = missingSong(title = "Cancelled on its own")
        val dao = db.downloadQueueDao()
        val earlier = db.syncHistoryDao().insert(SyncHistoryEntity())
        val clearedRow = dao.insert(DownloadQueueEntity(trackId = cleared, syncId = earlier))
        val keptOutRow = dao.insert(DownloadQueueEntity(trackId = keptOut, syncId = earlier))
        dao.markCancelledIfActive(clearedRow, completedAt = 700, keptOut = false)
        dao.markCancelledIfActive(keptOutRow, completedAt = 700, keptOut = true)
        val run = db.syncHistoryDao().insert(SyncHistoryEntity())

        val result = reconciler().reconcile(syncId = run)

        assertEquals(1, result.unqueuedRequeued)
        assertNull("the cleared row is replaced", dao.getById(clearedRow))
        val requeued = dao.getByTrackId(cleared)!!
        assertEquals(DownloadStatus.PENDING, requeued.status)
        assertEquals(run, requeued.syncId)
        assertEquals(DownloadStatus.SKIPPED, dao.getByTrackId(keptOut)!!.status)
        assertEquals(keptOutRow, dao.getByTrackId(keptOut)!!.id)
    }

    /**
     * Review of #873, R2-3: the first launch after the update. The one-time pass that marks old
     * lone cancels starts at launch, and a sync WorkManager restarts in the new process can reach
     * its requeue first. Queued there, a lone cancel's row was dropped, so the pass could never
     * mark it. The requeue waits for the pass.
     */
    @Test fun `on the first launch after the update the requeue waits for the pass over old cancels`() = runTest {
        val lone = missingSong(title = "Cancelled on its own")
        val cleared = listOf(missingSong(title = "Cleared 1", position = 1), missingSong(title = "Cleared 2", position = 2))
        val dao = db.downloadQueueDao()
        val since = LoneCancelBackfill.CLEAR_QUEUE_SINCE_MS
        val loneRow = cancelled(lone, at = since + DAY)
        cleared.forEachIndexed { i, song -> cancelled(song, at = since + 2 * DAY + 40L * i) }
        val prefs = ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSharedPreferences("lone_cancels_requeue_test", android.content.Context.MODE_PRIVATE)
            .also { it.edit().clear().commit() }
        val pass = LoneCancelBackfill(dao, prefs, now = { LoneCancelBackfill.MARK_SINCE_MS + DAY })
        val run = db.syncHistoryDao().insert(SyncHistoryEntity())

        val result = LibraryReconciliationUseCase(dao, db.trackDao(), tokens, spotify, db.playlistDao(), DownloadJobRegistry(), pass)
            .reconcile(syncId = run)

        assertEquals("the Clear queue's songs come back", 2, result.unqueuedRequeued)
        cleared.forEach { assertEquals(DownloadStatus.PENDING, dao.getByTrackId(it)!!.status) }
        assertEquals("the lone cancel keeps its row", loneRow, dao.getByTrackId(lone)!!.id)
        assertEquals(KEPT_OUT_MARK, dao.getById(loneRow)!!.errorMessage)
    }

    /** A cancelled row for [song], finished at [at]: what a build before the mark wrote. */
    private suspend fun cancelled(song: Long, at: Long): Long = db.downloadQueueDao().insert(
        DownloadQueueEntity(trackId = song, status = DownloadStatus.SKIPPED, completedAt = java.time.Instant.ofEpochMilli(at)),
    )

    @Test fun `a song Clear queue cancelled during the sync waits for the next sync's requeue`() = runTest {
        val song = missingSong(title = "Cleared during the sync")
        val dao = db.downloadQueueDao()
        val running = db.syncHistoryDao().insert(SyncHistoryEntity(startedAt = java.time.Instant.ofEpochMilli(1_000)))
        val row = dao.insert(DownloadQueueEntity(trackId = song, syncId = running))
        dao.markCancelledIfActive(row, completedAt = 1_500, keptOut = false)

        // The sync the user stopped doesn't start the song again.
        assertEquals(0, reconciler().reconcile(syncId = running).unqueuedRequeued)
        assertEquals(DownloadStatus.SKIPPED, dao.getById(row)!!.status)

        val next = db.syncHistoryDao().insert(SyncHistoryEntity(startedAt = java.time.Instant.ofEpochMilli(2_000)))
        assertEquals(1, reconciler().reconcile(syncId = next).unqueuedRequeued)
        assertNull(dao.getById(row))
        assertEquals(next, dao.getByTrackId(song)!!.syncId)
    }

    /**
     * The sync leaves a song unqueued when its audio is already on the phone as another row, and
     * links that copy instead (DiffWorker, a Download switch). The requeue used to file it again in
     * the same pass, and the second download happened anyway.
     */
    @Test fun `a sync's requeue skips a song already on the phone as another row, and links that copy where it sits`() = runTest {
        val alreadyHere = missingSong(title = "Starting Over", position = 4)
        val copy = db.trackDao().insert(
            TrackEntity(
                title = "Starting Over (Official Audio)", artist = "A", durationMs = 1000L, source = MusicSource.YOUTUBE,
                youtubeId = "handVideo01", filePath = "/music/starting-over.flac", isDownloaded = true,
                canonicalTitle = com.stash.core.common.TrackCanonical.title("Starting Over"), canonicalArtist = "a",
            )
        )
        val notHere = missingSong(title = "Never Heard")
        val run = db.syncHistoryDao().insert(SyncHistoryEntity())

        val result = reconciler().reconcile(syncId = run)

        assertEquals(1, result.unqueuedRequeued)
        assertNull("one file of a song is enough", db.downloadQueueDao().getByTrackId(alreadyHere))
        assertEquals(run, db.downloadQueueDao().getByTrackId(notHere)!!.syncId)

        // Offline, Download mode shows only rows with a file: without the link the song vanished.
        val link = db.playlistDao().getCrossRef(syncedPlaylist(), copy)
        assertNotNull("the phone's copy is in the playlist", link)
        assertNull(link!!.removedAt)
        assertEquals("where the song sits", 4, link.position)
        assertEquals(
            "the playlist's count includes the copy",
            db.trackDao().countByPlaylist(syncedPlaylist(), includeStreamable = true),
            db.playlistDao().getById(syncedPlaylist())!!.trackCount,
        )
    }

    /** "Play my own files first": the song plays from the listener's own file, so no sync downloads it. */
    @Test fun `a sync's requeue skips a song that plays from the listener's own file, and only while the switch is on`() = runTest {
        val song = missingSong(title = "Starting Over")
        val folder = db.scannedSongDao().insertFolder(ScanFolderEntity(treeUri = "content://tree/1", displayName = "Music", addedAt = 1))
        db.scannedSongDao().insertSongs(
            listOf(
                ScannedSongEntity(
                    folderId = folder, uri = "content://own/1", title = "Starting Over", artist = "A", album = "", durationMs = 1000L,
                    fileFormat = "flac", fileSizeBytes = 20_000_000, lastModified = 1, dateAdded = 1,
                ),
            ),
        )
        // Imported files count too; a download is not one of the listener's own files.
        db.trackDao().insert(TrackEntity(title = "Mine", artist = "B", source = MusicSource.LOCAL, filePath = "/music/mine.mp3", isDownloaded = true))
        db.trackDao().insert(TrackEntity(title = "Theirs", artist = "B", source = MusicSource.SPOTIFY, filePath = "/music/theirs.opus", isDownloaded = true))
        assertEquals(setOf("content://own/1", "/music/mine.mp3"), db.scannedSongDao().getOwnFiles().map { it.uri }.toSet())

        val on = MutableStateFlow(true)
        val ownFiles = OwnFiles(mockk { every { playFirst } returns on }, db.scannedSongDao(), backgroundScope)
        val reconciler = LibraryReconciliationUseCase(
            db.downloadQueueDao(), db.trackDao(), tokens, spotify, db.playlistDao(), DownloadJobRegistry(), ownFiles = ownFiles,
        )
        val run = db.syncHistoryDao().insert(SyncHistoryEntity())

        assertEquals(0, reconciler.reconcile(syncId = run).unqueuedRequeued)
        assertNull(db.downloadQueueDao().getByTrackId(song))

        on.value = false
        assertEquals("off again, the song downloads as before", 1, reconciler.reconcile(syncId = run).unqueuedRequeued)
    }

    @Test fun `a copy the user took out of the playlist stays out, and the song is still not downloaded twice`() = runTest {
        val alreadyHere = missingSong(title = "Starting Over")
        val copy = db.trackDao().insert(
            TrackEntity(
                title = "Starting Over", artist = "A", durationMs = 1000L, source = MusicSource.YOUTUBE,
                youtubeId = "handVideo01", filePath = "/music/starting-over.flac", isDownloaded = true,
                canonicalTitle = com.stash.core.common.TrackCanonical.title("Starting Over"), canonicalArtist = "a",
            )
        )
        db.playlistDao().insertCrossRef(
            PlaylistTrackCrossRef(playlistId = syncedPlaylist(), trackId = copy, position = 9, removedAt = java.time.Instant.now()),
        )
        val run = db.syncHistoryDao().insert(SyncHistoryEntity())

        reconciler().reconcile(syncId = run)

        assertNull(db.downloadQueueDao().getByTrackId(alreadyHere))
        val link = db.playlistDao().getCrossRef(syncedPlaylist(), copy)!!
        assertNotNull("still removed", link.removedAt)
        assertEquals(9, link.position)
    }

    /**
     * Someone with only Spotify connected, in Download mode, liked a YouTube stream before this fix:
     * Liked Songs (BOTH, switched on) holds it as a Spotify row with no Spotify id. The launch's data
     * fix relabels it YouTube. The sync's requeue and its download step pick rows by connected
     * source, and YouTube isn't one, so without the BOTH arm the like would stop downloading. A
     * YouTube download needs no login.
     */
    @Test fun `Spotify only, Download mode, a liked YouTube stream is relabelled and still requeued and downloaded`() = runTest {
        val spotifyOnly = mockk<TokenManager> {
            coEvery { isAuthenticated(any()) } returns false
            coEvery { hasSoundCloudConnection() } returns false
        }
        val spotifySignedIn = mockk<SpotifyAccounts> { coEvery { isSpotifyAuthenticated() } returns true }
        val likedSongs = db.playlistDao().insert(
            PlaylistEntity(
                name = "Liked Songs", source = MusicSource.BOTH, sourceId = "stash_liked_songs",
                type = PlaylistType.STASH_LIKED, syncEnabled = true,
            )
        )
        // Saved by the old Now Playing as a Spotify song: no Spotify id, a video id.
        val liked = db.trackDao().insert(
            TrackEntity(
                title = "Liked Stream", artist = "A", durationMs = 1000L, source = MusicSource.SPOTIFY,
                youtubeId = "likedVid001",
                canonicalTitle = com.stash.core.common.TrackCanonical.title("Liked Stream"), canonicalArtist = "a",
            )
        )
        db.playlistDao().insertCrossRef(
            PlaylistTrackCrossRef(playlistId = likedSongs, trackId = liked, position = 0, locallyAdded = true),
        )
        // The launch's data fix: the liked row's dot turns red.
        assertEquals(1, db.trackDao().relabelYouTubeRowsClaimingSpotify())
        assertEquals(MusicSource.YOUTUBE, db.trackDao().getById(liked)!!.source)
        val run = db.syncHistoryDao().insert(SyncHistoryEntity())

        val result = LibraryReconciliationUseCase(db.downloadQueueDao(), db.trackDao(), spotifyOnly, spotifySignedIn, db.playlistDao(), DownloadJobRegistry())
            .reconcile(syncId = run)

        assertEquals(1, result.unqueuedRequeued)
        assertEquals(run, db.downloadQueueDao().getByTrackId(liked)!!.syncId)
        // What TrackDownloadWorker asks for with only Spotify connected.
        val taken = db.downloadQueueDao().getAllPendingBySources(listOf("SPOTIFY", "BOTH")).map { it.trackId }
        assertEquals(listOf(liked), taken)
    }

    @Test fun `Spotify only, a YouTube song only in a YouTube playlist still waits for YouTube`() = runTest {
        val spotifyOnly = mockk<TokenManager> {
            coEvery { isAuthenticated(any()) } returns false
            coEvery { hasSoundCloudConnection() } returns false
        }
        val spotifySignedIn = mockk<SpotifyAccounts> { coEvery { isSpotifyAuthenticated() } returns true }
        val youtubePlaylist = db.playlistDao().insert(
            PlaylistEntity(name = "Yt", source = MusicSource.YOUTUBE, sourceId = "PLyt", type = PlaylistType.CUSTOM, syncEnabled = true)
        )
        val song = db.trackDao().insert(
            TrackEntity(
                title = "Yt Song", artist = "A", durationMs = 1000L, source = MusicSource.YOUTUBE, youtubeId = "ytVideo0001",
                canonicalTitle = com.stash.core.common.TrackCanonical.title("Yt Song"), canonicalArtist = "a",
            )
        )
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = youtubePlaylist, trackId = song, position = 0))
        val run = db.syncHistoryDao().insert(SyncHistoryEntity())

        val result = LibraryReconciliationUseCase(db.downloadQueueDao(), db.trackDao(), spotifyOnly, spotifySignedIn, db.playlistDao(), DownloadJobRegistry())
            .reconcile(syncId = run)

        assertEquals(0, result.unqueuedRequeued)
        assertNull(db.downloadQueueDao().getByTrackId(song))
    }

    /**
     * The song's own service says where Stash first saw it, not who wants it now: one streamed from YouTube and then
     * added to a Spotify playlist sat there without a file, and never showed in Downloads
     * (ParaliyzedEvo/Stash#481 is the same the other way round).
     */
    @Test fun `Spotify only, a song Stash knows from YouTube is queued once it joins a Spotify playlist`() = runTest {
        val song = youtubeSong("Streamed Before")
        playlistWith(song, source = MusicSource.SPOTIFY)

        assertEquals(1, spotifyOnlyReconcile().unqueuedRequeued)

        val taken = db.downloadQueueDao().getAllPendingBySources(listOf("SPOTIFY", "BOTH")).map { it.trackId }
        assertEquals("the download step takes it", listOf(song), taken)
        assertEquals(true, db.downloadQueueDao().hasResumableSyncDownload(listOf("SPOTIFY", "BOTH")))
    }

    @Test fun `only a switched-on playlist that's still there lends a song its service`() = runTest {
        playlistWith(youtubeSong("Switched off"), source = MusicSource.SPOTIFY, syncEnabled = false)
        playlistWith(youtubeSong("Hidden"), source = MusicSource.SPOTIFY, isActive = false)
        // Wanted by a YouTube playlist only, and YouTube isn't connected. A Stash Mix never downloads, so it doesn't count.
        val inMix = youtubeSong("In a Stash Mix")
        playlistWith(inMix, source = MusicSource.YOUTUBE)
        playlistWith(inMix, source = MusicSource.BOTH, type = PlaylistType.STASH_MIX)

        assertEquals(0, spotifyOnlyReconcile().unqueuedRequeued)
    }

    /** One sync's requeue with only Spotify connected. */
    private suspend fun spotifyOnlyReconcile(): ReconciliationResult {
        val spotifySignedIn = mockk<SpotifyAccounts> { coEvery { isSpotifyAuthenticated() } returns true }
        val run = db.syncHistoryDao().insert(SyncHistoryEntity())
        return LibraryReconciliationUseCase(db.downloadQueueDao(), db.trackDao(), tokens, spotifySignedIn, db.playlistDao(), DownloadJobRegistry())
            .reconcile(syncId = run)
    }

    private suspend fun youtubeSong(title: String): Long = db.trackDao().insert(
        TrackEntity(
            title = title, artist = "A", durationMs = 1000L, source = MusicSource.YOUTUBE, youtubeId = "vid-$title",
            canonicalTitle = com.stash.core.common.TrackCanonical.title(title), canonicalArtist = "a",
        )
    )

    private suspend fun playlistWith(
        song: Long,
        source: MusicSource,
        type: PlaylistType = PlaylistType.CUSTOM,
        syncEnabled: Boolean = true,
        isActive: Boolean = true,
    ) {
        val playlist = db.playlistDao().insert(
            PlaylistEntity(
                name = "$source $type $song", source = source, sourceId = "$source-$type-$song", type = type,
                syncEnabled = syncEnabled, isActive = isActive,
            )
        )
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = playlist, trackId = song, position = 0))
    }

    @Test fun `a copy whose file is gone doesn't count, so its song is requeued`() = runTest {
        val song = missingSong(title = "Starting Over")
        val gone = db.trackDao().insert(
            TrackEntity(
                title = "Starting Over", artist = "A", durationMs = 1000L, source = MusicSource.YOUTUBE,
                youtubeId = "handVideo01", filePath = "/music/gone.flac", isDownloaded = true,
                canonicalTitle = com.stash.core.common.TrackCanonical.title("Starting Over"), canonicalArtist = "a",
            )
        )
        val run = db.syncHistoryDao().insert(SyncHistoryEntity())

        reconciler().reconcile(
            syncId = run,
            checkFileExists = { _, _, _, _, _ -> FileExistenceResult(exists = false) },
        )

        assertEquals(false, db.trackDao().getById(gone)!!.isDownloaded)
        assertEquals(run, db.downloadQueueDao().getByTrackId(song)!!.syncId)
    }

    private fun reconciler() = LibraryReconciliationUseCase(db.downloadQueueDao(), db.trackDao(), tokens, spotify, db.playlistDao(), DownloadJobRegistry())

    private companion object {
        const val DAY = 86_400_000L
    }

    /** The switched-on playlist [missingSong] puts its songs in; returns its id. */
    private suspend fun syncedPlaylist(): Long =
        db.playlistDao().findBySourceId("custom_synced")?.id ?: db.playlistDao().insert(
            PlaylistEntity(
                name = "Synced", source = MusicSource.BOTH, sourceId = "custom_synced",
                type = PlaylistType.CUSTOM, syncEnabled = true,
            )
        )

    /** An undownloaded song in a synced playlist with no download row: what the requeue looks for. */
    private suspend fun missingSong(title: String = "Missing", position: Int = 0): Long {
        val playlist = syncedPlaylist()
        val song = db.trackDao().insert(
            TrackEntity(
                title = title, artist = "A", durationMs = 1000L, source = MusicSource.BOTH,
                canonicalTitle = com.stash.core.common.TrackCanonical.title(title), canonicalArtist = "a",
            )
        )
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = playlist, trackId = song, position = position))
        return song
    }
}
