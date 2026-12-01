package com.stash.data.download

import android.content.Context
import com.stash.core.common.constants.StashConstants
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.files.LocalFileOps
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmCredentials
import com.stash.core.model.QualityTier
import com.stash.core.model.Track
import com.stash.data.download.files.AlbumArtCache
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** A failed keep from a Mornye extension makes the download try the next source, and leaves nothing behind. */
class DownloadManagerMornyeKeepTest {

    @get:Rule val tmp = TemporaryFolder()

    private val downloadExecutor: DownloadExecutor = mockk(relaxed = true)
    private val fileOrganizer: FileOrganizer = mockk(relaxed = true)
    private val qualityPrefs: QualityPreferencesManager = mockk(relaxed = true)
    private val losslessPrefs: LosslessSourcePreferences = mockk(relaxed = true)
    private val losslessRegistry: LosslessSourceRegistry = mockk()
    private val losslessUrlDownloader: LosslessUrlDownloader = mockk()
    private val trackFinalizer: TrackFinalizer = mockk(relaxed = true)
    private val trackDao: TrackDao = mockk(relaxed = true)

    /** The real gate: plain temp paths need nothing from the context. */
    private val localFileOps = LocalFileOps(mockk<Context>(relaxed = true))

    @Before
    fun setUp() {
        every { qualityPrefs.qualityTier } returns flowOf(QualityTier.MAX)
        coEvery { losslessPrefs.downloadModeNow() } returns com.stash.core.model.DownloadMode.OPUS
        coEvery { trackDao.getById(any()) } returns null
        coEvery { fileOrganizer.getTempDir() } returns tmp.root
        coEvery { fileOrganizer.commitDownload(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            FileOrganizer.CommittedTrack("/music/evanescence-lacrymosa.opus", AUDIO_BYTES.toLong())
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
        losslessRegistry = losslessRegistry,
        losslessUrlDownloader = losslessUrlDownloader,
        losslessPrefs = losslessPrefs,
        jioSaavnResolver = mockk<JioSaavnResolver> { coEvery { resolve(any(), any()) } returns null },
        tidalAacResolver = mockk<com.stash.data.download.lossless.tidal.TidalAacResolver> { coEvery { resolve(any(), any(), any()) } returns com.stash.data.download.lossless.tidal.TidalAac.NoAac },
        trackFinalizer = trackFinalizer,
        loudnessMeasurer = mockk(relaxed = true),
        metadataEmbedder = mockk<MetadataEmbedder>(relaxed = true),
        albumArtCache = mockk<AlbumArtCache>(relaxed = true),
        lyricsFetchTrigger = mockk<LyricsFetchTrigger>(relaxed = true),
        audioDurationExtractor = mockk(relaxed = true),
        losslessHealthGate = mockk(relaxed = true),
        localFileOps = localFileOps,
        losslessQuota = com.stash.data.download.lossless.quota.LosslessQuota.inMemory(),
    )

    /** A downloaded song whose audio the user picked: straight to the YouTube rung. */
    private val track = Track(
        id = 7L,
        title = "Lacrymosa",
        artist = "Evanescence",
        album = "Synthesis",
        youtubeId = "pickedVideo",
        matchPickedAt = 1_000L,
        filePath = "/music/evanescence-lacrymosa.opus",
        isDownloaded = true,
    )

    private fun ytDlpWrites(bytes: Int): File {
        val file = tmp.newFile("dl_7_abcd1234.webm").apply { writeBytes(ByteArray(bytes)) }
        coEvery { downloadExecutor.download(any(), any(), any(), any(), any()) } returns DownloadResult.Success(file)
        return file
    }

    private val mornyeSource = SourceResult(
        sourceId = "addon:mornye.qobuz",
        downloadUrl = "mornye-keep:",
        format = AudioFormat(codec = "flac", bitrateKbps = 0, bitsPerSample = 0, sampleRateHz = 0, fileExtension = "flac"),
        confidence = 0.95f,
    )
    private val qobuzSource = SourceResult(
        sourceId = "squid_qobuz",
        downloadUrl = "https://example.test/x.flac",
        format = AudioFormat(codec = "flac", bitrateKbps = 1000, bitsPerSample = 16, sampleRateHz = 44100),
        confidence = 0.95f,
    )

    @Test
    fun `a failed keep from a Mornye extension makes the next source get its turn, not the same keep again`() = runTest {
        // The registry answers with the extension first; once its keep failed it is left out of the next attempt.
        val asked = mutableListOf<String>()
        coEvery { losslessRegistry.resolve(any()) } coAnswers {
            val skip = kotlin.coroutines.coroutineContext[com.stash.data.download.lossless.SkipLosslessSources]?.ids.orEmpty()
            (if (mornyeSource.sourceId in skip) qobuzSource else mornyeSource).also { asked += it.sourceId }
        }
        val fetches = mutableListOf<String>()
        coEvery { losslessUrlDownloader.download(any(), any(), any()) } answers {
            val source = firstArg<SourceResult>()
            fetches += source.sourceId
            if (source.sourceId == mornyeSource.sourceId) {
                Result.failure(LosslessUrlDownloader.MornyeKeepFailed())
            } else {
                Result.failure(IllegalStateException("the second source fails too"))
            }
        }

        val result = newSubject().tryLosslessDownload(track)

        assertNull(result)
        assertEquals(listOf("addon:mornye.qobuz", "squid_qobuz"), asked)
        assertEquals(listOf("addon:mornye.qobuz", "squid_qobuz"), fetches)
        coVerify(exactly = 0) { trackFinalizer.finalizeFile(any(), any(), any(), any()) }
    }

    private companion object {
        /** A yt-dlp error body written as audio. */
        const val JUNK_BYTES = 274
        val AUDIO_BYTES = (StashConstants.MIN_PLAYABLE_LOCAL_BYTES + 1).toInt()
    }
}
