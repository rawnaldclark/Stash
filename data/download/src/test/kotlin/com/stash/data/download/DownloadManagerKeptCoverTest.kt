package com.stash.data.download

import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmCredentials
import com.stash.core.model.QualityTier
import com.stash.core.model.Track
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.DownloadedArtRecorder
import com.stash.data.download.files.DownloadedArtStore
import com.stash.data.download.files.EmbedArtScaler
import com.stash.data.download.files.FileOrganizer
import com.stash.data.download.files.MetadataEmbedder
import com.stash.data.download.jiosaavn.JioSaavnResolver
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.LosslessSourceRegistry
import com.stash.data.download.lossless.LosslessUrlDownloader
import com.stash.data.download.lyrics.LyricsFetchTrigger
import com.stash.data.download.matching.AlbumMatchExecutor
import com.stash.data.download.matching.DuplicateDetectionService
import com.stash.data.download.matching.HybridSearchExecutor
import com.stash.data.download.matching.MatchScorer
import com.stash.data.download.matching.YtLibraryCanonicalizer
import com.stash.data.download.prefs.QualityPreferencesManager
import com.stash.data.download.shared.TrackFinalizer
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * The YouTube rung keeps the cover it embeds as the song's cover on the phone, recorded with the file,
 * and gives a row with no cover address the video's own thumbnail. A failed tag pass is not marked done.
 *
 * [runBlocking]: the cover fetch runs on the manager's own scope. Every answer here is immediate:
 * no waiting, no timeouts.
 */
class DownloadManagerKeptCoverTest {

    @get:Rule val tmp = TemporaryFolder()

    private val downloadExecutor: DownloadExecutor = mockk(relaxed = true)
    private val fileOrganizer: FileOrganizer = mockk(relaxed = true)
    private val qualityPrefs: QualityPreferencesManager = mockk(relaxed = true)
    private val losslessPrefs: LosslessSourcePreferences = mockk(relaxed = true)
    private val metadataEmbedder: MetadataEmbedder = mockk(relaxed = true)
    private val albumArtCache: AlbumArtCache = mockk()
    private val trackDao: TrackDao = mockk(relaxed = true)
    private lateinit var downloaded: File
    private lateinit var cover: File
    private lateinit var store: DownloadedArtStore
    private lateinit var recorder: DownloadedArtRecorder

    private val scaler = object : EmbedArtScaler() {
        override suspend fun fit(bytes: ByteArray, maxPx: Int): Fitted = Fitted(bytes, 1200)
    }

    @Before
    fun setUp() {
        every { qualityPrefs.qualityTier } returns flowOf(QualityTier.MAX)
        coEvery { losslessPrefs.downloadModeNow() } returns com.stash.core.model.DownloadMode.OPUS
        coEvery { trackDao.getById(any()) } returns null
        coEvery { fileOrganizer.getTempDir() } returns tmp.root
        coEvery { fileOrganizer.commitDownload(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            FileOrganizer.CommittedTrack("/music/evanescence-lacrymosa.opus", 5L)
        downloaded = tmp.newFile("dl_7_abcd1234.opus").apply { writeText("audio") }
        cover = tmp.newFile("cover.jpg").apply { writeText("the cover") }
        coEvery { albumArtCache.resolveArt(any()) } returns cover
        coEvery { downloadExecutor.download(any(), any(), any(), any(), any()) } returns DownloadResult.Success(downloaded)
        store = DownloadedArtStore(File(tmp.newFolder("files"), DownloadedArtStore.DIR_NAME))
        recorder = DownloadedArtRecorder(store, scaler, trackDao, albumArtCache)
    }

    private fun newSubject(): DownloadManager = DownloadManager(
        downloadExecutor = downloadExecutor,
        searchExecutor = mockk<HybridSearchExecutor>(relaxed = true),
        albumMatchExecutor = mockk<AlbumMatchExecutor>(relaxed = true),
        matchScorer = mockk<MatchScorer>(relaxed = true),
        duplicateDetection = mockk<DuplicateDetectionService>(relaxed = true),
        fileOrganizer = fileOrganizer,
        qualityPrefs = qualityPrefs,
        ytLibraryCanonicalizer = mockk<YtLibraryCanonicalizer>(relaxed = true),
        trackDao = trackDao,
        playlistDao = mockk<PlaylistDao>(relaxed = true),
        lastFmApiClient = mockk<LastFmApiClient>(relaxed = true),
        lastFmCredentials = mockk<LastFmCredentials>(relaxed = true),
        losslessRegistry = mockk<LosslessSourceRegistry>(relaxed = true),
        losslessUrlDownloader = mockk<LosslessUrlDownloader>(relaxed = true),
        losslessPrefs = losslessPrefs,
        jioSaavnResolver = mockk<JioSaavnResolver> { coEvery { resolve(any(), any()) } returns null },
        tidalAacResolver = mockk<com.stash.data.download.lossless.tidal.TidalAacResolver> { coEvery { resolve(any(), any(), any()) } returns com.stash.data.download.lossless.tidal.TidalAac.NoAac },
        trackFinalizer = mockk<TrackFinalizer>(relaxed = true),
        loudnessMeasurer = mockk(relaxed = true),
        metadataEmbedder = metadataEmbedder,
        albumArtCache = albumArtCache,
        lyricsFetchTrigger = mockk<LyricsFetchTrigger>(relaxed = true),
        audioDurationExtractor = mockk(relaxed = true),
        losslessHealthGate = mockk(relaxed = true),
        localFileOps = mockk<com.stash.core.data.files.LocalFileOps> { every { acceptDownloadOrDelete(any()) } returns true },
        losslessQuota = com.stash.data.download.lossless.quota.LosslessQuota.inMemory(),
        downloadedArt = recorder,
    )

    /** A track whose audio the user picked: straight to the YouTube rung. */
    private val track = Track(
        id = 7L,
        title = "Lacrymosa",
        artist = "Evanescence",
        album = "Synthesis",
        albumArtUrl = "https://i.scdn.co/image/synthesis",
        youtubeId = "pickedVideo",
        matchPickedAt = 1_000L,
    )

    @Test
    fun `a YouTube download keeps the cover it embedded and records it with the file`() = runBlocking {
        val result = newSubject().downloadTrack(track)

        assertTrue("got $result", result is TrackDownloadResult.Success)
        coVerify(exactly = 1) { metadataEmbedder.embedMetadata(downloaded, any(), cover) }
        val kept = slot<String>()
        coVerify(exactly = 1) { trackDao.setAlbumArtPath(7L, capture(kept)) }
        assertEquals(store.dir, File(kept.captured).parentFile)
        assertEquals("the cover", File(kept.captured).readText())
        coVerify(exactly = 1) { trackDao.setMetadataEmbeddedAt(7L, any()) }
    }

    @Test
    fun `a row with no cover address gets the video's own thumbnail, embedded and kept`() = runBlocking {
        val asked = slot<Track>()
        coEvery { albumArtCache.resolveArt(capture(asked)) } returns cover

        val result = newSubject().downloadTrack(track.copy(albumArtUrl = null))

        assertTrue("got $result", result is TrackDownloadResult.Success)
        assertEquals("https://i.ytimg.com/vi/pickedVideo/maxresdefault.jpg", asked.captured.albumArtUrl)
        coVerify(exactly = 1) { metadataEmbedder.embedMetadata(downloaded, any(), cover) }
        coVerify(exactly = 1) { trackDao.setAlbumArtPath(7L, any()) }
    }

    @Test
    fun `a row's own cover address is the one fetched`() = runBlocking {
        val asked = slot<Track>()
        coEvery { albumArtCache.resolveArt(capture(asked)) } returns cover

        newSubject().downloadTrack(track)

        assertEquals("https://i.scdn.co/image/synthesis", asked.captured.albumArtUrl)
    }

    @Test
    fun `a failed tag pass saves the song and its cover but is not marked done`() = runBlocking {
        coEvery { metadataEmbedder.embedMetadata(any(), any(), any(), any()) } throws IOException("ffmpeg exited 1")

        val result = newSubject().downloadTrack(track)

        assertTrue("got $result", result is TrackDownloadResult.Success)
        coVerify(exactly = 0) { trackDao.setMetadataEmbeddedAt(any(), any()) }
        coVerify(exactly = 1) { trackDao.setAlbumArtPath(7L, any()) }
    }

    @Test
    fun `with no cover to be had the song is saved and nothing is recorded`() = runBlocking {
        coEvery { albumArtCache.resolveArt(any()) } returns null

        val result = newSubject().downloadTrack(track)

        assertTrue("got $result", result is TrackDownloadResult.Success)
        coVerify(exactly = 0) { trackDao.setAlbumArtPath(any(), any()) }
        coVerify(exactly = 1) { trackDao.setMetadataEmbeddedAt(7L, any()) }
    }
}
