package com.stash.data.download

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.files.LocalFileOps
import com.stash.core.data.library.SongEdit
import com.stash.core.data.library.SongEdits
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.sync.TrackMatcher
import com.stash.core.model.DownloadMode
import com.stash.core.model.QualityTier
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.FileOrganizer
import com.stash.data.download.jiosaavn.JioSaavnResolver
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.LosslessSourceRegistry
import com.stash.data.download.lossless.TrackQuery
import com.stash.data.download.lossless.quota.LosslessQuota
import com.stash.data.download.lossless.tidal.MemoryPreferencesStore
import com.stash.data.download.lossless.tidal.TidalAac
import com.stash.data.download.lossless.tidal.TidalAacResolver
import com.stash.data.download.matching.AlbumMatchExecutor
import com.stash.data.download.matching.HybridSearchExecutor
import com.stash.data.download.matching.MatchScorer
import com.stash.data.download.prefs.QualityPreferencesManager
import com.stash.data.download.ytdlp.YtDlpSearchResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A song the listener renamed (Edit details) is looked for by the names it came with, at every source, and its file gets the
 * listener's. Pixel 5, 2026-12-28: "Paper Planes" renamed "Planes Test" by "Mia Test" was never found again.
 */
class DownloadManagerEditedSongTest {

    @get:Rule val tmp = TemporaryFolder()

    /** The song as its row has it now. */
    private val row = TrackEntity(id = 7, title = "Planes Test", artist = "Mia Test", album = "Mine", durationMs = 200_000)

    private val edits = SongEdits(MemoryPreferencesStore())
    private val downloadExecutor: DownloadExecutor = mockk(relaxed = true)
    private val fileOrganizer: FileOrganizer = mockk(relaxed = true)
    private val searchExecutor: HybridSearchExecutor = mockk(relaxed = true)
    private val albumMatchExecutor: AlbumMatchExecutor = mockk(relaxed = true)
    private val registry: LosslessSourceRegistry = mockk(relaxed = true)
    private val trackDao: TrackDao = mockk(relaxed = true) { coEvery { getById(7) } returns row }
    private val asked = mutableListOf<TrackQuery>()

    @Before fun setUp() = runBlocking<Unit> {
        edits.put(7, SongEdit("Paper Lanterns", "Mira Okafor", "Night Market", ""))
        coEvery { registry.resolve(capture(asked)) } returns null
        coEvery { fileOrganizer.getTempDir() } returns tmp.root
        coEvery { fileOrganizer.commitDownload(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            FileOrganizer.CommittedTrack("/music/planes test.opus", 5L)
        coEvery { albumMatchExecutor.findTrackInAlbum(any(), any(), any(), any(), any()) } returns null
        coEvery { searchExecutor.search(any(), any()) } returns emptyList()
        coEvery { searchExecutor.searchYtDlpDirect(any(), any()) } returns emptyList()
        coEvery { searchExecutor.verifyVideo(any()) } returns null
    }

    private fun manager(mode: DownloadMode = DownloadMode.LOSSLESS) = DownloadManager(
        downloadExecutor = downloadExecutor,
        searchExecutor = searchExecutor,
        albumMatchExecutor = albumMatchExecutor,
        matchScorer = MatchScorer(TrackMatcher()),
        duplicateDetection = mockk(relaxed = true),
        fileOrganizer = fileOrganizer,
        qualityPrefs = mockk<QualityPreferencesManager>(relaxed = true) { every { qualityTier } returns flowOf(QualityTier.MAX) },
        ytLibraryCanonicalizer = mockk(relaxed = true),
        trackDao = trackDao,
        playlistDao = mockk(relaxed = true),
        lastFmApiClient = mockk(relaxed = true),
        lastFmCredentials = mockk(relaxed = true),
        losslessRegistry = registry,
        losslessUrlDownloader = mockk(relaxed = true),
        losslessPrefs = mockk<LosslessSourcePreferences>(relaxed = true) {
            coEvery { downloadModeNow() } returns mode
            coEvery { youtubeFallbackEnabledNow() } returns true
        },
        jioSaavnResolver = mockk<JioSaavnResolver> { coEvery { resolve(capture(asked), any()) } returns null },
        tidalAacResolver = mockk<TidalAacResolver> { coEvery { resolve(capture(asked), any(), any()) } returns TidalAac.NoAac },
        trackFinalizer = mockk(relaxed = true),
        loudnessMeasurer = mockk(relaxed = true),
        metadataEmbedder = mockk(relaxed = true),
        albumArtCache = mockk<AlbumArtCache>(relaxed = true) { coEvery { resolveArt(any()) } returns null },
        lyricsFetchTrigger = mockk(relaxed = true),
        audioDurationExtractor = mockk(relaxed = true),
        losslessHealthGate = mockk(relaxed = true),
        localFileOps = mockk<LocalFileOps> { every { acceptDownloadOrDelete(any()) } returns true },
        losslessQuota = LosslessQuota.inMemory(),
        songEdits = edits,
    )

    @Test fun `every source is asked for the song by its first names, and the file is named by the new ones`() = runBlocking<Unit> {
        coEvery { searchExecutor.search("Mira Okafor Paper Lanterns", any()) } returns listOf(
            YtDlpSearchResult(
                id = "lanternsRow", title = "Paper Lanterns", uploader = "Mira Okafor", channel = "Mira Okafor", duration = 0.0,
                viewCount = 0, webpageUrl = "https://www.youtube.com/watch?v=lanternsRow",
            ),
        )
        val file = tmp.newFile("dl_7.opus").apply { writeText("audio") }
        coEvery { downloadExecutor.download(any(), any(), any(), any(), any()) } returns DownloadResult.Success(file)

        val result = manager().downloadTrack(row.toDomain())

        // Lossless, Tidal's AAC, JioSaavn.
        assertThat(asked.map { Triple(it.title, it.artist, it.album) }).hasSize(3)
        assertThat(asked.map { Triple(it.title, it.artist, it.album) }.distinct())
            .containsExactly(Triple("Paper Lanterns", "Mira Okafor", "Night Market"))
        // And YouTube.
        assertThat(result).isInstanceOf(TrackDownloadResult.Success::class.java)
        coVerify(exactly = 1) {
            downloadExecutor.download("https://www.youtube.com/watch?v=lanternsRow", any(), any(), any(), any())
        }
        coVerify(exactly = 1) { fileOrganizer.commitDownload(any(), "Mia Test", "Mine", "Planes Test", any(), 7L, any(), any()) }
    }

    @Test fun `Find in FLAC looks for it by its first names too`() = runBlocking<Unit> {
        manager().tryLosslessDownload(row.toDomain(), forced = true)
        assertThat(asked.single().title).isEqualTo("Paper Lanterns")
        assertThat(asked.single().artist).isEqualTo("Mira Okafor")
    }

    @Test fun `put back, or with only its cover chosen, a song is looked for as its row has it`() = runBlocking<Unit> {
        edits.change(7) { it?.copy(named = false) }
        manager().tryLosslessDownload(row.toDomain())
        edits.putBack(7)
        manager().tryLosslessDownload(row.toDomain())
        assertThat(asked.map { it.title }).containsExactly("Planes Test", "Planes Test")
    }
}
