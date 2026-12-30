package com.stash.feature.sync

import com.stash.core.data.db.dao.UnmatchedTrackView
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.TrackIdentityEvents
import com.stash.core.media.preview.PreviewErrorEvent
import com.stash.core.media.preview.PreviewPlayer
import com.stash.core.media.preview.PreviewState
import com.stash.data.download.DownloadExecutor
import com.stash.data.download.DownloadResult
import com.stash.data.download.files.FileOrganizer
import com.stash.data.download.files.SwapCoordinator
import com.stash.data.download.files.SwapOutcome
import com.stash.data.download.matching.AlbumMatchExecutor
import com.stash.data.download.matching.HybridSearchExecutor
import com.stash.data.download.matching.ResyncCandidate
import com.stash.data.download.prefs.QualityPreferencesManager
import com.stash.data.download.preview.PreviewUrlExtractor
import com.stash.core.model.QualityTier
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import androidx.lifecycle.viewModelScope
import com.stash.core.model.DownloadFailureType
import com.stash.core.model.DownloadStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Approving a resync candidate names a temp file and a yt-dlp URL after the
 * candidate's video id and writes the id to the track. A candidate whose id
 * doesn't have the YouTube video-id shape is refused before any of that.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FailedMatchesApproveVideoIdTest {
    /**
     * Runs the ViewModel's work, then the approved downloads. Those run in backgroundScope, and
     * advanceUntilIdle() stops once only background work is left: with the ViewModel's own work
     * cancelled (the screen closed) they never ran at all.
     */
    private fun TestScope.settle() {
        advanceUntilIdle()
        runCurrent()
    }


    private val musicRepository: MusicRepository = mockk(relaxed = true)
    private val previewPlayer: PreviewPlayer = mockk(relaxed = true)
    private val previewUrlExtractor: PreviewUrlExtractor = mockk(relaxed = true)
    private val searchExecutor: HybridSearchExecutor = mockk(relaxed = true)
    private val downloadExecutor: DownloadExecutor = mockk(relaxed = true)
    private val fileOrganizer: FileOrganizer = mockk(relaxed = true)
    private val qualityPrefs: QualityPreferencesManager = mockk(relaxed = true)
    private val trackDao = mockk<com.stash.core.data.db.dao.TrackDao>(relaxed = true)
    private val downloadQueueDao = mockk<com.stash.core.data.db.dao.DownloadQueueDao>(relaxed = true)
    private val swapCoordinator: SwapCoordinator = mockk(relaxed = true)
    private val blocklistGuard = mockk<com.stash.core.data.blocklist.BlocklistGuard>(relaxed = true)
    private val trackIdentityEvents = mockk<TrackIdentityEvents>(relaxed = true)
    private val albumMatchExecutor = mockk<AlbumMatchExecutor>(relaxed = true)

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { previewPlayer.playerErrors } returns MutableSharedFlow<PreviewErrorEvent>()
        every { previewPlayer.previewState } returns MutableStateFlow(PreviewState.Idle)
        every { swapCoordinator.outcomes } returns MutableSharedFlow<SwapOutcome>()
        every { swapCoordinator.running } returns MutableStateFlow(emptySet())
        every { qualityPrefs.qualityTier } returns flowOf(QualityTier.MAX)
        coEvery { blocklistGuard.isBlockedByTrackId(any()) } returns false
        coEvery { trackDao.findByYoutubeId(any()) } returns null
        coEvery { downloadExecutor.download(any(), any(), any(), any(), any()) } returns
            DownloadResult.Error("test-stop")
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun makeVm(downloadedArt: com.stash.data.download.files.DownloadedArtRecorder? = null): FailedMatchesViewModel {
        val unmatched = UnmatchedTrackView(
            id = 1L, trackId = 1L, title = "Title", artist = "Artist",
            albumArtUrl = null, createdAt = 0L, rejectedVideoId = null,
            searchQuery = "Artist - Title",
        )
        every { musicRepository.getUnmatchedTracks() } returns flowOf(listOf(unmatched))
        every { musicRepository.getFlaggedTracks() } returns flowOf(emptyList())
        return FailedMatchesViewModel(
            musicRepository, previewPlayer, previewUrlExtractor, searchExecutor,
            downloadExecutor, fileOrganizer, qualityPrefs, trackDao,
            downloadQueueDao, swapCoordinator, blocklistGuard,
            mockk(relaxed = true) { every { acceptDownloadOrDelete(any()) } returns true },
            trackIdentityEvents, albumMatchExecutor, mockk(relaxed = true),
            RuntimeEnvironment.getApplication(),
            downloadedArt = downloadedArt,
        )
    }

    private fun candidate(videoId: String) = ResyncCandidate(
        videoId = videoId,
        title = "Title",
        artist = "Artist",
        thumbnailUrl = null,
        durationSeconds = 200.0,
    )

    @Test fun `a candidate whose id isn't a YouTube video id is refused before anything is written`() = runTest {
        val vm = makeVm()
        val messages = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.userMessages.collect { messages.add(it) } }

        val malformed = listOf("../x", "a%(title)s", "x\\y", "dQw4w9WgXc", "")
        malformed.forEach { id ->
            vm.approveMatch(trackId = 1L, queueEntryId = 1L, candidate = candidate(id))
        }
        settle()

        coVerify(exactly = 0) { downloadExecutor.download(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { trackDao.updateYoutubeId(any(), any()) }
        coVerify(exactly = 0) { downloadQueueDao.updateStatus(any(), any(), any(), any(), any(), any()) }
        assertTrue("the user is told, got $messages", messages.size == malformed.size)
    }

    @Test fun `a real video id is approved and downloaded under its own name`() = runTest {
        val vm = makeVm()
        vm.approvedDownloadScope = backgroundScope

        vm.approveMatch(trackId = 1L, queueEntryId = 1L, candidate = candidate("dQw4w9WgXcQ"))
        settle()

        coVerify(exactly = 1) { trackDao.updateYoutubeId(1L, "dQw4w9WgXcQ") }
        coVerify(exactly = 1) {
            downloadExecutor.download(
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                any(),
                "approve_dQw4w9WgXcQ",
                any(),
                any(),
            )
        }
    }

    // -- Approved downloads outlive the screen, two at a time (A9) ------------------

    /**
     * Approve hides the row at once, so the user taps Back: that cleared the
     * ViewModel and cancelled the download, while the queue row already said
     * COMPLETED — the track was never downloaded and nothing retried it.
     */
    @Test fun `an approved download still finishes after the screen is closed`() = runTest {
        coEvery { downloadExecutor.download(any(), any(), any(), any(), any()) } returns
            DownloadResult.Success(java.io.File("approve_dQw4w9WgXcQ.opus"))
        val vm = makeVm()
        vm.approvedDownloadScope = backgroundScope

        vm.approveMatch(trackId = 1L, queueEntryId = 1L, candidate = candidate("dQw4w9WgXcQ"))
        vm.viewModelScope.cancel() // the user leaves Failed Matches
        settle()

        coVerify(exactly = 1) { trackDao.markAsDownloaded(1L, any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) {
            downloadQueueDao.updateStatus(1L, DownloadStatus.FAILED, any(), any(), any(), any())
        }
    }

    @Test fun `an approved download that fails goes back to Failed Matches`() = runTest {
        val vm = makeVm()
        vm.approvedDownloadScope = backgroundScope

        vm.approveMatch(trackId = 1L, queueEntryId = 1L, candidate = candidate("dQw4w9WgXcQ"))
        settle()

        coVerify(exactly = 0) { trackDao.markAsDownloaded(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) {
            downloadQueueDao.updateStatus(1L, DownloadStatus.FAILED, any(), any(), DownloadFailureType.NO_MATCH, any())
        }
    }

    /** Approve All used to start one yt-dlp process per approved row, all at once. */
    @Test fun `approved downloads run at most two at a time`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var running = 0
        var mostAtOnce = 0
        coEvery { downloadExecutor.download(any(), any(), any(), any(), any()) } coAnswers {
            running++
            mostAtOnce = maxOf(mostAtOnce, running)
            gate.await()
            running--
            DownloadResult.Error("test-stop")
        }
        val vm = makeVm()
        vm.approvedDownloadScope = backgroundScope

        listOf("dQw4w9WgXcQ", "aaaaaaaaaaa", "bbbbbbbbbbb", "ccccccccccc").forEachIndexed { i, id ->
            vm.approveMatch(trackId = i + 1L, queueEntryId = i + 1L, candidate = candidate(id))
        }
        settle()
        assertEquals(2, mostAtOnce)

        gate.complete(Unit) // release the shared slots for the other tests
        settle()
        coVerify(exactly = 4) { downloadExecutor.download(any(), any(), any(), any(), any()) }
    }

    /**
     * Approving hid the row with nothing saying the song was on its way: the
     * list just emptied. The approval now counts in [FailedMatchesViewModel.approvedDownloads]
     * (the "Downloading N approved songs" banner) until its download finishes.
     * Compared as deltas: the count is process-wide, like the downloads.
     */
    @Test fun `an approval counts as downloading until its download finishes`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { downloadExecutor.download(any(), any(), any(), any(), any()) } coAnswers {
            gate.await()
            DownloadResult.Success(java.io.File("approve_dQw4w9WgXcQ.opus"))
        }
        val vm = makeVm()
        vm.approvedDownloadScope = backgroundScope
        val before = vm.approvedDownloads.value

        vm.approveMatch(trackId = 1L, queueEntryId = 1L, candidate = candidate("dQw4w9WgXcQ"))
        runCurrent()
        val during = vm.approvedDownloads.value
        assertEquals(before.waiting + 1, during.waiting)
        assertTrue(during.active)

        gate.complete(Unit)
        runCurrent()
        val after = vm.approvedDownloads.value
        assertEquals(before.waiting, after.waiting)
        assertEquals(during.done + 1, after.done)
    }

    /** Nothing in an approval embeds a cover: the song's own (else the video's) is kept on the phone with it. */
    @Test fun `an approved download keeps the song's cover on the phone`() = runTest {
        coEvery { downloadExecutor.download(any(), any(), any(), any(), any()) } returns
            DownloadResult.Success(java.io.File("approve_dQw4w9WgXcQ.opus"))
        val recorder = mockk<com.stash.data.download.files.DownloadedArtRecorder>(relaxed = true)
        val vm = makeVm(recorder)
        vm.approvedDownloadScope = backgroundScope

        vm.approveMatch(trackId = 1L, queueEntryId = 1L, candidate = candidate("dQw4w9WgXcQ"))
        settle()

        coVerify(exactly = 1) {
            recorder.fetchAndKeepFor(1L, "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg")
        }
    }

    @Test fun `a failed approval keeps no cover`() = runTest {
        val recorder = mockk<com.stash.data.download.files.DownloadedArtRecorder>(relaxed = true)
        val vm = makeVm(recorder)
        vm.approvedDownloadScope = backgroundScope

        vm.approveMatch(trackId = 1L, queueEntryId = 1L, candidate = candidate("dQw4w9WgXcQ"))
        settle()

        coVerify(exactly = 0) { recorder.fetchAndKeepFor(any(), any()) }
    }
}
