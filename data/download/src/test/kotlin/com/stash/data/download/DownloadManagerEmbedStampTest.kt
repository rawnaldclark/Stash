package com.stash.data.download

import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.audio.AudioMetadata
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmCredentials
import com.stash.core.model.QualityTier
import com.stash.core.model.Track
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.DownloadedArtRecorder
import com.stash.data.download.files.FileOrganizer
import com.stash.data.download.files.MetadataEmbedder
import com.stash.data.download.jiosaavn.JioSaavnResolver
import com.stash.data.download.lossless.AudioFormat
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.LosslessSourceRegistry
import com.stash.data.download.lossless.LosslessUrlDownloader
import com.stash.data.download.lossless.SourceResult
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
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pins the v0.9.35 metadata-embedding plan, Task 7 contract for
 * [DownloadManager]:
 *
 *  * On the lossless-source success path, [TrackDao.setMetadataEmbeddedAt]
 *    must fire with a non-zero timestamp before the download returns
 *    Success.
 *
 *  * Stamping is non-fatal — if the DAO call throws, the download still
 *    surfaces as [TrackDownloadResult.Success] (the file is on disk).
 *
 * The yt-dlp branch is covered by the parallel
 * [com.stash.data.download.search.SearchDownloadCoordinatorEmbedStampTest]
 * and the integration test in Task 14 (real device, real ffmpeg). Mocking
 * the full yt-dlp branch in DownloadManager would require staging a real
 * file on disk for downstream `fileOrganizer.commitDownload` to accept,
 * which adds noise without proving more than the lossless test already
 * does — both paths share the same one-line stamp call.
 */
class DownloadManagerEmbedStampTest {

    private val downloadExecutor: DownloadExecutor = mockk(relaxed = true)
    private val searchExecutor: HybridSearchExecutor = mockk(relaxed = true)
    private val albumMatchExecutor: AlbumMatchExecutor = mockk(relaxed = true)
    private val matchScorer: MatchScorer = mockk(relaxed = true)
    private val duplicateDetection: DuplicateDetectionService = mockk(relaxed = true)
    private val fileOrganizer: FileOrganizer = mockk(relaxed = true)
    private val qualityPrefs: QualityPreferencesManager = mockk(relaxed = true) {
        every { qualityTier } returns flowOf(QualityTier.MAX)
    }
    private val ytLibraryCanonicalizer: YtLibraryCanonicalizer = mockk(relaxed = true)
    private val trackDao: TrackDao = mockk(relaxed = true)
    private val playlistDao: PlaylistDao = mockk(relaxed = true)
    private val lastFmApiClient: LastFmApiClient = mockk(relaxed = true)
    private val lastFmCredentials: LastFmCredentials = mockk(relaxed = true)
    private val losslessRegistry: LosslessSourceRegistry = mockk()
    private val losslessUrlDownloader: LosslessUrlDownloader = mockk()
    private val losslessPrefs: LosslessSourcePreferences = mockk(relaxed = true)
    private val jioSaavnResolver: JioSaavnResolver = mockk {
        coEvery { resolve(any(), any()) } returns null
    }
    private val trackFinalizer: TrackFinalizer = mockk()
    private val loudnessMeasurer: com.stash.core.data.audio.LoudnessMeasurer = mockk(relaxed = true)
    private val metadataEmbedder: MetadataEmbedder = mockk(relaxed = true)
    private val albumArtCache: AlbumArtCache = mockk(relaxed = true)
    private val lyricsFetchTrigger: LyricsFetchTrigger = mockk(relaxed = true)
    private val audioDurationExtractor: com.stash.core.data.audio.AudioDurationExtractor =
        mockk(relaxed = true)
    private val losslessHealthGate: com.stash.data.download.lossless.LosslessSourceHealthGate =
        mockk(relaxed = true)

    private fun newSubject(downloadedArt: DownloadedArtRecorder? = null): DownloadManager = DownloadManager(
        downloadExecutor = downloadExecutor,
        searchExecutor = searchExecutor,
        albumMatchExecutor = albumMatchExecutor,
        matchScorer = matchScorer,
        duplicateDetection = duplicateDetection,
        fileOrganizer = fileOrganizer,
        qualityPrefs = qualityPrefs,
        ytLibraryCanonicalizer = ytLibraryCanonicalizer,
        trackDao = trackDao,
        playlistDao = playlistDao,
        lastFmApiClient = lastFmApiClient,
        lastFmCredentials = lastFmCredentials,
        losslessRegistry = losslessRegistry,
        losslessUrlDownloader = losslessUrlDownloader,
        losslessPrefs = losslessPrefs,
        jioSaavnResolver = jioSaavnResolver,
        tidalAacResolver = mockk<com.stash.data.download.lossless.tidal.TidalAacResolver> { coEvery { resolve(any(), any(), any()) } returns com.stash.data.download.lossless.tidal.TidalAac.NoAac },
        trackFinalizer = trackFinalizer,
        loudnessMeasurer = loudnessMeasurer,
        metadataEmbedder = metadataEmbedder,
        albumArtCache = albumArtCache,
        lyricsFetchTrigger = lyricsFetchTrigger,
        audioDurationExtractor = audioDurationExtractor,
        losslessHealthGate = losslessHealthGate,
        // Every fetched file counts as audio here; DownloadManagerJunkBodyTest checks the gate.
        localFileOps = mockk<com.stash.core.data.files.LocalFileOps> { every { acceptDownloadOrDelete(any()) } returns true },
        losslessQuota = com.stash.data.download.lossless.quota.LosslessQuota.inMemory(),
        downloadedArt = downloadedArt,
    )

    private fun stubTrack(): Track = Track(
        id = 42L,
        title = "Sample",
        artist = "Sample Artist",
        album = "Sample Album",
    )

    private fun stubSourceResult(tempFile: File): SourceResult = SourceResult(
        sourceId = "test",
        downloadUrl = "https://example.test/file.flac",
        format = AudioFormat(codec = "flac", bitrateKbps = 1000, bitsPerSample = 16, sampleRateHz = 44100),
        confidence = 0.95f,
    )

    private fun jioSaavnResult(kbps: Int = 320) = SourceResult(
        sourceId = JioSaavnResolver.SOURCE_ID,
        downloadUrl = "https://aac.saavncdn.com/song_$kbps.mp4",
        format = AudioFormat(
            codec = "aac",
            bitrateKbps = kbps,
            sampleRateHz = 44_100,
            fileExtension = "m4a",
        ),
        confidence = 0.94f,
    )

    /**
     * The user picked [tier]; JioSaavn answers at whatever kbps it is asked for,
     * and the fetched file measures [measuredKbps] over [durationMs].
     */
    private fun arrangeJioSaavnVariant(tier: QualityTier, measuredKbps: Int, durationMs: Long = 200_000L) {
        every { qualityPrefs.qualityTier } returns flowOf(tier)
        coEvery { fileOrganizer.getTempDir() } returns File.createTempFile("tmp", "").apply { delete(); mkdirs() }
        coEvery { jioSaavnResolver.resolve(any(), any()) } coAnswers { jioSaavnResult(secondArg()) }
        coEvery { losslessUrlDownloader.download(any(), any(), any()) } answers {
            Result.success(secondArg<File>().apply { writeText("fake-m4a-bytes") })
        }
        every { audioDurationExtractor.extract(any()) } returns AudioMetadata(
            durationMs = durationMs,
            bitrateKbps = measuredKbps,
            format = "aac",
            sampleRateHz = 44_100,
        )
        coEvery { trackFinalizer.finalizeFile(any(), any(), any()) } returns TrackFinalizer.FinalizeResult.Success(
            FileOrganizer.CommittedTrack(filePath = "/library/Sample Artist/Sample.m4a", sizeBytes = 1234L),
            meta = null,
        )
    }

    @Test
    fun `Normal quality asks JioSaavn for 96 kbps and keeps a 96 kbps file`() = runTest {
        arrangeJioSaavnVariant(QualityTier.NORMAL, measuredKbps = 97)

        val result = newSubject().tryJioSaavnDownload(stubTrack().copy(durationMs = 200_000L))

        assertTrue("expected Success, got $result", result is TrackDownloadResult.Success)
        coVerify { jioSaavnResolver.resolve(any(), 96) }
    }

    @Test
    fun `a 96 kbps file is rejected when 320 was asked for`() = runTest {
        arrangeJioSaavnVariant(QualityTier.MAX, measuredKbps = 97)

        val result = newSubject().tryJioSaavnDownload(stubTrack().copy(durationMs = 200_000L))

        assertEquals(null, result)
        coVerify(exactly = 0) { trackFinalizer.finalizeFile(any(), any(), any()) }
    }

    @Test
    fun `a 30 second preview is rejected even at the 96 kbps asked for`() = runTest {
        arrangeJioSaavnVariant(QualityTier.NORMAL, measuredKbps = 97, durationMs = 30_000L)

        val result = newSubject().tryJioSaavnDownload(stubTrack().copy(durationMs = 200_000L))

        assertEquals(null, result)
        coVerify(exactly = 0) { trackFinalizer.finalizeFile(any(), any(), any()) }
    }

    @Test
    fun `JioSaavn AAC 320 is committed as m4a before YouTube fallback`() = runTest {
        val track = stubTrack().copy(durationMs = 200_000L)
        val tempDir = File.createTempFile("tmp", "").apply { delete(); mkdirs() }
        coEvery { fileOrganizer.getTempDir() } returns tempDir
        coEvery { jioSaavnResolver.resolve(any(), any()) } returns jioSaavnResult()
        coEvery { losslessUrlDownloader.download(any(), any(), any()) } answers {
            val destination = secondArg<File>()
            destination.writeText("fake-m4a-bytes")
            Result.success(destination)
        }
        every { audioDurationExtractor.extract(any()) } returns AudioMetadata(
            durationMs = 200_000L,
            bitrateKbps = 313,
            format = "aac",
            sampleRateHz = 44_100,
        )
        val committed = FileOrganizer.CommittedTrack(
            filePath = "/library/Sample Artist/Sample.m4a",
            sizeBytes = 1234L,
        )
        coEvery { trackFinalizer.finalizeFile(any(), any(), any()) } returns
            TrackFinalizer.FinalizeResult.Success(committed, meta = null)

        val result = newSubject().tryJioSaavnDownload(track)

        assertTrue("expected Success, got $result", result is TrackDownloadResult.Success)
        assertEquals(committed.filePath, (result as TrackDownloadResult.Success).filePath)
        coVerify { trackFinalizer.finalizeFile(any(), any(), match { it.fileExtension == "m4a" }) }
    }

    @Test
    fun `JioSaavn media below 256 kbps is rejected before commit`() = runTest {
        val track = stubTrack().copy(durationMs = 200_000L)
        val tempDir = File.createTempFile("tmp", "").apply { delete(); mkdirs() }
        coEvery { fileOrganizer.getTempDir() } returns tempDir
        coEvery { jioSaavnResolver.resolve(any(), any()) } returns jioSaavnResult()
        coEvery { losslessUrlDownloader.download(any(), any(), any()) } answers {
            val destination = secondArg<File>()
            destination.writeText("fake-low-bitrate-m4a")
            Result.success(destination)
        }
        every { audioDurationExtractor.extract(any()) } returns AudioMetadata(
            durationMs = 200_000L,
            bitrateKbps = 160,
            format = "aac",
        )

        val result = newSubject().tryJioSaavnDownload(track)

        assertEquals(null, result)
        coVerify(exactly = 0) { trackFinalizer.finalizeFile(any(), any(), any()) }
    }

    @Test
    fun `lossless success path stamps metadata_embedded_at with non-zero timestamp`() = runTest {
        val track = stubTrack()
        val tempDir = File.createTempFile("tmp", "").apply { delete(); mkdirs() }
        coEvery { fileOrganizer.getTempDir() } returns tempDir

        val match = stubSourceResult(tempDir)
        coEvery { losslessRegistry.resolve(any()) } returns match
        coEvery { losslessUrlDownloader.download(any(), any(), any()) } answers {
            // Touch the destination file so callers see a fetched artefact.
            val destination = secondArg<File>()
            destination.parentFile?.mkdirs()
            destination.writeText("fake-flac-bytes")
            Result.success(destination)
        }

        val committed = FileOrganizer.CommittedTrack(
            filePath = "/library/Sample Artist/Sample.flac",
            sizeBytes = 1234L,
        )
        coEvery { trackFinalizer.finalizeFile(any(), any(), any()) } returns
            TrackFinalizer.FinalizeResult.Success(committed, meta = null)

        val tsSlot = slot<Long>()
        coEvery { trackDao.setMetadataEmbeddedAt(track.id, capture(tsSlot)) } answers { }

        val before = System.currentTimeMillis()
        val result = newSubject().tryLosslessDownload(track)
        val after = System.currentTimeMillis()

        assertTrue("expected Success, got $result", result is TrackDownloadResult.Success)
        coVerify { trackDao.setMetadataEmbeddedAt(track.id, any()) }
        assertTrue(
            "stamp ${tsSlot.captured} must be in [$before, $after]",
            tsSlot.captured in before..after,
        )
    }

    @Test
    fun `lossless success path remains Success when stamp DAO call throws`() = runTest {
        val track = stubTrack()
        val tempDir = File.createTempFile("tmp", "").apply { delete(); mkdirs() }
        coEvery { fileOrganizer.getTempDir() } returns tempDir

        val match = stubSourceResult(tempDir)
        coEvery { losslessRegistry.resolve(any()) } returns match
        coEvery { losslessUrlDownloader.download(any(), any(), any()) } answers {
            val destination = secondArg<File>()
            destination.parentFile?.mkdirs()
            destination.writeText("fake-flac-bytes")
            Result.success(destination)
        }

        val committed = FileOrganizer.CommittedTrack(
            filePath = "/library/Sample Artist/Sample.flac",
            sizeBytes = 1234L,
        )
        coEvery { trackFinalizer.finalizeFile(any(), any(), any()) } returns
            TrackFinalizer.FinalizeResult.Success(committed, meta = null)
        coEvery { trackDao.setMetadataEmbeddedAt(any(), any()) } throws
            RuntimeException("simulated DAO failure")

        val result = newSubject().tryLosslessDownload(track)

        assertTrue("expected Success despite stamp failure, got $result", result is TrackDownloadResult.Success)
        assertEquals(committed.filePath, (result as TrackDownloadResult.Success).filePath)
    }

    // ---- the cover kept with the file, the source's cover for a blank row, a failed tag pass ----

    private val keptPath = "/data/files/downloaded_art/art_abc.jpg"

    private fun recorder() = DownloadedArtRecorder(mockk(relaxed = true), mockk(relaxed = true), trackDao, albumArtCache)

    /** A lossless match with its own cover; the finalizer answers [result]. */
    private fun arrangeLossless(result: TrackFinalizer.FinalizeResult, rowArtUrl: String?): io.mockk.CapturingSlot<Track> {
        val tempDir = File.createTempFile("tmp", "").apply { delete(); mkdirs() }
        coEvery { fileOrganizer.getTempDir() } returns tempDir
        coEvery { trackDao.getById(42L) } returns com.stash.core.data.db.entity.TrackEntity(
            id = 42L, title = "Sample", artist = "Sample Artist", album = "Sample Album", albumArtUrl = rowArtUrl,
        )
        coEvery { losslessRegistry.resolve(any()) } returns stubSourceResult(tempDir).copy(coverArtUrl = "https://catalog/cover.jpg")
        coEvery { losslessUrlDownloader.download(any(), any(), any()) } answers {
            Result.success(secondArg<File>().apply { parentFile?.mkdirs(); writeText("fake-flac-bytes") })
        }
        val finalizedTrack = slot<Track>()
        coEvery { trackFinalizer.finalizeFile(any(), capture(finalizedTrack), any()) } returns result
        return finalizedTrack
    }

    private val committedFlac = FileOrganizer.CommittedTrack(filePath = "/library/Sample Artist/Sample.flac", sizeBytes = 1234L)

    @Test
    fun `a lossless download records the cover it kept with the file`() = runTest {
        arrangeLossless(TrackFinalizer.FinalizeResult.Success(committedFlac, meta = null, keptArtPath = keptPath), rowArtUrl = "https://row/cover.jpg")

        val result = newSubject(recorder()).tryLosslessDownload(stubTrack())

        assertTrue("expected Success, got $result", result is TrackDownloadResult.Success)
        coVerify(exactly = 1) { trackDao.setAlbumArtPath(42L, keptPath) }
    }

    @Test
    fun `a lossless download for a row with no cover address embeds the source's cover`() = runTest {
        val finalizedTrack = arrangeLossless(TrackFinalizer.FinalizeResult.Success(committedFlac, meta = null), rowArtUrl = null)

        newSubject(recorder()).tryLosslessDownload(stubTrack())

        assertEquals("https://catalog/cover.jpg", finalizedTrack.captured.albumArtUrl)
    }

    @Test
    fun `a lossless download keeps the row's own cover address for the file`() = runTest {
        val finalizedTrack = arrangeLossless(TrackFinalizer.FinalizeResult.Success(committedFlac, meta = null), rowArtUrl = "https://row/cover.jpg")

        newSubject(recorder()).tryLosslessDownload(stubTrack())

        assertEquals("https://row/cover.jpg", finalizedTrack.captured.albumArtUrl)
    }

    @Test
    fun `a lossless download whose tag pass failed is saved but not marked done`() = runTest {
        arrangeLossless(TrackFinalizer.FinalizeResult.Success(committedFlac, meta = null, tagged = false, keptArtPath = keptPath), rowArtUrl = null)

        val result = newSubject(recorder()).tryLosslessDownload(stubTrack())

        assertTrue("expected Success, got $result", result is TrackDownloadResult.Success)
        coVerify(exactly = 0) { trackDao.setMetadataEmbeddedAt(any(), any()) }
        coVerify(exactly = 1) { trackDao.setAlbumArtPath(42L, keptPath) }
    }

    @Test
    fun `an AAC download records its kept cover and leaves a failed tag pass unmarked`() = runTest {
        arrangeJioSaavnVariant(QualityTier.MAX, measuredKbps = 313)
        coEvery { trackFinalizer.finalizeFile(any(), any(), any()) } returns TrackFinalizer.FinalizeResult.Success(
            FileOrganizer.CommittedTrack(filePath = "/library/Sample Artist/Sample.m4a", sizeBytes = 1234L),
            meta = null,
            tagged = false,
            keptArtPath = keptPath,
        )

        val result = newSubject(recorder()).tryJioSaavnDownload(stubTrack().copy(durationMs = 200_000L))

        assertTrue("expected Success, got $result", result is TrackDownloadResult.Success)
        coVerify(exactly = 1) { trackDao.setAlbumArtPath(42L, keptPath) }
        coVerify(exactly = 0) { trackDao.setMetadataEmbeddedAt(any(), any()) }
    }

    // ---- a download from a trusted catalog: its own tags and cover in the file ----

    private val catalog = com.stash.core.model.CatalogDetails("Sample (Remastered 2011)", "Sample Artist", "Sample Album", "https://catalog/cover.jpg")

    /** A lossless match that says what it is ([catalog]); the finalizer answers [result]. Returns the catalog tags it was handed. */
    private fun arrangeCatalogLossless(
        result: TrackFinalizer.FinalizeResult,
        row: com.stash.core.data.db.entity.TrackEntity,
        details: com.stash.core.model.CatalogDetails? = catalog,
    ): Pair<io.mockk.CapturingSlot<Track>, MutableList<com.stash.data.download.files.CatalogFileTags?>> {
        val tempDir = File.createTempFile("tmp", "").apply { delete(); mkdirs() }
        coEvery { fileOrganizer.getTempDir() } returns tempDir
        coEvery { trackDao.getById(42L) } returns row
        coEvery { losslessRegistry.resolve(any()) } returns
            stubSourceResult(tempDir).copy(coverArtUrl = "https://catalog/cover.jpg", catalog = details)
        coEvery { losslessUrlDownloader.download(any(), any(), any()) } answers {
            Result.success(secondArg<File>().apply { parentFile?.mkdirs(); writeText("fake-flac-bytes") })
        }
        val finalizedTrack = slot<Track>()
        val tags = mutableListOf<com.stash.data.download.files.CatalogFileTags?>()
        coEvery { trackFinalizer.finalizeFile(any(), capture(finalizedTrack), any(), any(), any()) } answers {
            tags += arg<com.stash.data.download.files.CatalogFileTags?>(4)
            result
        }
        return finalizedTrack to tags
    }

    private val youTubeRow = com.stash.core.data.db.entity.TrackEntity(
        id = 42L, title = "Sample Artist - Sample (Official Video)", artist = "SampleVEVO", album = "",
        albumArtUrl = "https://i.ytimg.com/vi/abc/maxresdefault.jpg",
    )

    @Test
    fun `a lossless download from a catalog hands the finalizer the catalog's tags, under the source's name`() = runTest {
        val (finalizedTrack, tags) = arrangeCatalogLossless(TrackFinalizer.FinalizeResult.Success(committedFlac, meta = null, keptArtPath = keptPath), youTubeRow)
        val sourceId = stubSourceResult(File(".")).sourceId

        val result = newSubject(recorder()).tryLosslessDownload(stubTrack().copy(title = youTubeRow.title, artist = youTubeRow.artist))

        assertTrue("expected Success, got $result", result is TrackDownloadResult.Success)
        assertEquals(listOf<com.stash.data.download.files.CatalogFileTags?>(com.stash.data.download.files.CatalogFileTags(sourceId, catalog)), tags)
        // The row's own words still name the file's place in the library: the row is not renamed.
        assertEquals(youTubeRow.title, finalizedTrack.captured.title)
        assertEquals(youTubeRow.artist, finalizedTrack.captured.artist)
    }

    @Test
    fun `a match that came with no catalog details is finalized from its row, as before`() = runTest {
        val (_, tags) = arrangeCatalogLossless(TrackFinalizer.FinalizeResult.Success(committedFlac, meta = null), youTubeRow, details = null)

        newSubject(recorder()).tryLosslessDownload(stubTrack())

        assertEquals(listOf<com.stash.data.download.files.CatalogFileTags?>(null), tags)
    }

    @Test
    fun `a FLAC upgrade of a song first downloaded from YouTube replaces its kept video frame and its cover address`() = runTest {
        // The song as its YouTube download left it: the video's frame kept on the phone, the thumbnail as its address.
        val downloaded = youTubeRow.copy(
            isDownloaded = true, filePath = "/library/SampleVEVO/Sample.opus", fileFormat = "opus",
            albumArtPath = "/data/files/downloaded_art/art_frame.jpg",
        )
        arrangeCatalogLossless(TrackFinalizer.FinalizeResult.Success(committedFlac, meta = null, keptArtPath = keptPath), downloaded)

        val result = newSubject(recorder()).tryLosslessDownload(stubTrack(), forced = true)

        assertTrue("expected Success, got $result", result is TrackDownloadResult.Success)
        // The cover the FLAC embedded (the catalog's: see TrackFinalizerTest) is recorded over the old frame...
        coVerify(exactly = 1) { trackDao.setAlbumArtPath(42L, keptPath) }
        // ...and the row's address becomes the catalog's cover, so lists and the next sync's rule see an album cover.
        coVerify(exactly = 1) { trackDao.updateAlbumArtUrl(42L, "https://catalog/cover.jpg") }
    }
}
