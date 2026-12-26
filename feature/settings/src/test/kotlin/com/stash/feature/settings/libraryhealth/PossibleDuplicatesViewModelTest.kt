package com.stash.feature.settings.libraryhealth

import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.library.duplicates.DuplicateCleanupState
import com.stash.core.data.library.duplicates.DuplicateKind
import com.stash.core.data.library.duplicates.DuplicatePair
import com.stash.core.data.library.duplicates.MergeRefusal
import com.stash.core.data.library.duplicates.PossibleDuplicates
import com.stash.core.data.repository.MusicRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Possible duplicates' screen logic: a merge that would delete a file asks once first, the row
 * holding the song's only file can't be unticked, and "Not a duplicate" is remembered.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PossibleDuplicatesViewModelTest {

    private val duplicates = mockk<PossibleDuplicates>(relaxed = true)
    private val cleanupState = mockk<DuplicateCleanupState> {
        every { lastRun } returns flowOf(null)
    }
    private val musicRepository = mockk<MusicRepository>(relaxed = true)

    @Before fun setUp() {
        val main = UnconfinedTestDispatcher()
        Dispatchers.setMain(main)
        PossibleDuplicatesViewModel.io = main
    }

    @After fun tearDown() {
        PossibleDuplicatesViewModel.io = Dispatchers.IO
        Dispatchers.resetMain()
    }

    private fun row(id: Long, file: String? = null) = TrackEntity(
        id = id, title = "Starting Over", artist = "LSD and the Search for God", youtubeId = "video$id",
        filePath = file, isDownloaded = file != null, fileFormat = if (file?.endsWith(".flac") == true) "flac" else "opus",
    )

    private fun vm() = PossibleDuplicatesViewModel(duplicates, cleanupState, musicRepository)

    @Test fun `a merge that removes a file asks first, then merges the row the user ticked`() {
        val pair = DuplicatePair(row(1, "/m/a.flac"), row(2, "/m/b.opus"), DuplicateKind.TWO_FILES)
        coEvery { duplicates.find() } returns listOf(pair)
        coEvery { duplicates.merge(any(), any(), any(), any()) } returns
            PossibleDuplicates.MergeResult.Merged(keptId = 2, removedId = 1, removedFile = true)
        val vm = vm()
        val key = vm.state.value.pairs.single().key

        vm.chooseKeeper(key, 2L)
        vm.merge(key)

        assertEquals("asks before anything is deleted", key, vm.state.value.confirming?.key)
        coVerify(exactly = 0) { duplicates.merge(any(), any(), any(), any()) }

        vm.confirmMerge()

        coVerify(exactly = 1) { duplicates.merge(keeperId = 2L, otherId = 1L, confirmed = true, now = any()) }
        coVerify { musicRepository.announceTrackGone(1L) }
        assertNull(vm.state.value.confirming)
        assertEquals(DuplicatesMessage.MERGED_FILE_REMOVED, vm.state.value.message)
    }

    @Test fun `cancel merges nothing`() {
        val pair = DuplicatePair(row(1, "/m/a.flac"), row(2, "/m/b.opus"), DuplicateKind.TWO_FILES)
        coEvery { duplicates.find() } returns listOf(pair)
        val vm = vm()

        vm.merge(vm.state.value.pairs.single().key)
        vm.cancelConfirm()

        coVerify(exactly = 0) { duplicates.merge(any(), any(), any(), any()) }
        assertNull(vm.state.value.confirming)
    }

    @Test fun `a download that landed after the list loaded asks before its file goes`() {
        val pair = DuplicatePair(row(1, "/m/a.flac"), row(2), DuplicateKind.TWO_UPLOADS)
        coEvery { duplicates.find() } returns listOf(pair)
        coEvery { duplicates.merge(any(), any(), confirmed = false, any()) } returns PossibleDuplicates.MergeResult.NeedsConfirmation
        coEvery { duplicates.merge(any(), any(), confirmed = true, any()) } returns
            PossibleDuplicates.MergeResult.Merged(keptId = 1, removedId = 2, removedFile = true)
        val vm = vm()
        val key = vm.state.value.pairs.single().key

        vm.merge(key)

        assertEquals("the question comes now", key, vm.state.value.confirming?.key)
        assertNull(vm.state.value.message)
        vm.confirmMerge()
        coVerify(exactly = 1) { duplicates.merge(keeperId = 1L, otherId = 2L, confirmed = true, now = any()) }
        assertEquals(DuplicatesMessage.MERGED_FILE_REMOVED, vm.state.value.message)
    }

    @Test fun `a kept copy whose file is missing says to keep the other`() {
        val pair = DuplicatePair(row(1, "/m/a.flac"), row(2, "/m/b.opus"), DuplicateKind.TWO_FILES)
        coEvery { duplicates.find() } returns listOf(pair)
        coEvery { duplicates.merge(any(), any(), any(), any()) } returns PossibleDuplicates.MergeResult.Refused(MergeRefusal.KEPT_FILE_MISSING)
        val vm = vm()

        vm.merge(vm.state.value.pairs.single().key)
        vm.confirmMerge()

        assertEquals(DuplicatesMessage.KEPT_FILE_MISSING, vm.state.value.message)
        coVerify(exactly = 0) { musicRepository.announceTrackGone(any()) }
    }

    @Test fun `a merge with one file merges at once and keeps the downloaded row`() {
        val pair = DuplicatePair(row(1, "/m/a.flac"), row(2), DuplicateKind.TWO_UPLOADS)
        coEvery { duplicates.find() } returns listOf(pair)
        coEvery { duplicates.merge(any(), any(), any(), any()) } returns
            PossibleDuplicates.MergeResult.Merged(keptId = 1, removedId = 2, removedFile = false)
        val vm = vm()
        val key = vm.state.value.pairs.single().key

        vm.chooseKeeper(key, 2L) // the row without the file can't be the one kept
        assertEquals(1L, vm.state.value.pairs.single().keepId)
        vm.merge(key)

        assertNull("nothing to confirm: no file goes", vm.state.value.confirming)
        coVerify(exactly = 1) { duplicates.merge(keeperId = 1L, otherId = 2L, confirmed = false, now = any()) }
        coVerify(exactly = 0) { musicRepository.announceTrackGone(any()) }
        assertEquals(DuplicatesMessage.MERGED, vm.state.value.message)
    }

    @Test fun `not a duplicate is remembered and the pair leaves the list`() {
        val pair = DuplicatePair(row(1, "/m/a.flac"), row(2), DuplicateKind.VERSION_WORDS)
        coEvery { duplicates.find() } returnsMany listOf(listOf(pair), emptyList())
        val vm = vm()

        vm.notADuplicate(vm.state.value.pairs.single().key)

        coVerify { duplicates.dismiss(1L, 2L, any()) }
        assertTrue(vm.state.value.pairs.isEmpty())
        assertEquals(DuplicatesMessage.DISMISSED, vm.state.value.message)
    }

    @Test fun `merge all asks first, covers every kind but version words, and says how it went`() {
        val same = DuplicatePair(row(1), row(2), DuplicateKind.SAME_SONG)
        val files = DuplicatePair(row(3, "/m/a.flac"), row(4, "/m/b.opus"), DuplicateKind.TWO_FILES)
        val live = DuplicatePair(row(5), row(6), DuplicateKind.VERSION_WORDS)
        coEvery { duplicates.find() } returns listOf(same, files, live)
        coEvery { duplicates.merge(1L, 2L, false, any()) } returns PossibleDuplicates.MergeResult.Merged(1, 2, false)
        coEvery { duplicates.merge(3L, 4L, true, any()) } returns PossibleDuplicates.MergeResult.Merged(3, 4, true)
        val vm = vm()

        vm.mergeAll()
        assertTrue(vm.state.value.confirmingAll)
        assertEquals(2, vm.state.value.mergeAllPairs.size)
        coVerify(exactly = 0) { duplicates.merge(any(), any(), any(), any()) }

        vm.confirmMergeAll()

        coVerify(exactly = 1) { duplicates.merge(1L, 2L, false, any()) }
        coVerify(exactly = 1) { duplicates.merge(3L, 4L, true, any()) }
        coVerify(exactly = 0) { duplicates.merge(5L, 6L, any(), any()) }
        coVerify { musicRepository.announceTrackGone(4L) }
        assertEquals(BulkResult(merged = 2, failed = 0, stopped = false), vm.state.value.bulkResult)
        assertNull(vm.state.value.bulk)
    }

    @Test fun `merge all goes on past a pair that fails, and counts it`() {
        val a = DuplicatePair(row(1), row(2), DuplicateKind.SAME_SONG)
        val b = DuplicatePair(row(3), row(4), DuplicateKind.TWO_UPLOADS)
        val c = DuplicatePair(row(5), row(6), DuplicateKind.TWO_UPLOADS)
        coEvery { duplicates.find() } returns listOf(a, b, c)
        coEvery { duplicates.merge(1L, 2L, any(), any()) } returns PossibleDuplicates.MergeResult.Merged(1, 2, false)
        coEvery { duplicates.merge(3L, 4L, any(), any()) } throws IllegalStateException("boom")
        coEvery { duplicates.merge(5L, 6L, any(), any()) } returns PossibleDuplicates.MergeResult.Merged(5, 6, false)
        val vm = vm()

        vm.mergeAll()
        vm.confirmMergeAll()

        assertEquals(BulkResult(merged = 2, failed = 1, stopped = false, reasons = listOf(NotMerged.ERROR)), vm.state.value.bulkResult)
        coVerify(exactly = 1) { duplicates.merge(5L, 6L, any(), any()) }
    }

    @Test fun `a pair that can't merge for good leaves the merge all count, shows why, and isn't tried again`() {
        val a = DuplicatePair(row(1), row(2), DuplicateKind.SAME_SONG)
        val b = DuplicatePair(row(3, "/m/c.flac"), row(4, "/m/d.opus"), DuplicateKind.TWO_FILES)
        coEvery { duplicates.find() } returnsMany listOf(listOf(a, b), listOf(b))
        coEvery { duplicates.merge(1L, 2L, any(), any()) } returns PossibleDuplicates.MergeResult.Merged(1, 2, false)
        coEvery { duplicates.merge(3L, 4L, any(), any()) } returns PossibleDuplicates.MergeResult.Refused(MergeRefusal.BOTH_BACKED_UP)
        val vm = vm()
        assertEquals(2, vm.state.value.mergeAllPairs.size)

        vm.mergeAll()
        vm.confirmMergeAll()

        assertEquals(
            "the closing message names the reason",
            BulkResult(merged = 1, failed = 1, stopped = false, reasons = listOf(NotMerged.BACKED_UP_TWICE)),
            vm.state.value.bulkResult,
        )
        val left = vm.state.value.pairs.single()
        assertEquals("its card says why it is still here", NotMerged.BACKED_UP_TWICE, vm.state.value.whyNotMerged(left))
        assertTrue("the button no longer counts it", vm.state.value.mergeAllPairs.isEmpty())

        vm.mergeAll()
        vm.confirmMergeAll()

        assertEquals("nothing to ask about", false, vm.state.value.confirmingAll)
        coVerify(exactly = 1) { duplicates.merge(3L, 4L, any(), any()) }
    }

    @Test fun `a pair the list says can't merge is shown with its reason and left out of merge all`() {
        val backedUpTwice = DuplicatePair(
            row(1, "/m/a.flac"), row(2, "/m/b.opus"), DuplicateKind.TWO_FILES,
            refusal = MergeRefusal.BOTH_BACKED_UP, refusalKeepingOther = MergeRefusal.BOTH_BACKED_UP,
        )
        val fine = DuplicatePair(row(3), row(4), DuplicateKind.TWO_UPLOADS)
        coEvery { duplicates.find() } returns listOf(backedUpTwice, fine)
        coEvery { duplicates.merge(3L, 4L, any(), any()) } returns PossibleDuplicates.MergeResult.Merged(3, 4, false)
        val vm = vm()

        val shown = vm.state.value.pairs.first { it.first.id == 1L }
        assertEquals(NotMerged.BACKED_UP_TWICE, vm.state.value.whyNotMerged(shown))
        assertEquals(listOf(3L), vm.state.value.mergeAllPairs.map { it.keepId })

        vm.mergeAll()
        vm.confirmMergeAll()

        coVerify(exactly = 0) { duplicates.merge(1L, 2L, any(), any()) }
        assertEquals(BulkResult(merged = 1, failed = 0, stopped = false), vm.state.value.bulkResult)
    }

    @Test fun `a passing reason is tried again once the list is read afresh`() {
        val pair = DuplicatePair(row(1, "/m/a.flac"), row(2), DuplicateKind.TWO_UPLOADS)
        coEvery { duplicates.find() } returns listOf(pair)
        coEvery { duplicates.merge(1L, 2L, any(), any()) } returns PossibleDuplicates.MergeResult.Refused(MergeRefusal.DOWNLOAD_RUNNING)
        val vm = vm()

        vm.mergeAll()
        vm.confirmMergeAll()

        assertEquals(listOf(NotMerged.DOWNLOADING), vm.state.value.bulkResult?.reasons)
        assertEquals("the fresh read says nothing is in the way now", 1, vm.state.value.mergeAllPairs.size)
    }

    @Test fun `ticking the other row clears a missing kept file, and merge all counts the pair again`() {
        val pair = DuplicatePair(row(1, "/m/a.flac"), row(2, "/m/b.opus"), DuplicateKind.TWO_FILES)
        coEvery { duplicates.find() } returns listOf(pair)
        coEvery { duplicates.merge(1L, 2L, any(), any()) } returns PossibleDuplicates.MergeResult.Refused(MergeRefusal.KEPT_FILE_MISSING)
        val vm = vm()
        vm.mergeAll()
        vm.confirmMergeAll()
        val key = vm.state.value.pairs.single().key
        assertEquals(NotMerged.KEPT_FILE_MISSING, vm.state.value.whyNotMerged(vm.state.value.pairs.single()))
        assertTrue(vm.state.value.mergeAllPairs.isEmpty())

        vm.chooseKeeper(key, 2L)

        assertNull(vm.state.value.whyNotMerged(vm.state.value.pairs.single()))
        assertEquals(listOf(2L), vm.state.value.mergeAllPairs.map { it.keepId })
    }

    @Test fun `merge all does nothing when only version-word pairs are listed`() {
        coEvery { duplicates.find() } returns listOf(DuplicatePair(row(5), row(6), DuplicateKind.VERSION_WORDS))
        val vm = vm()

        vm.mergeAll()

        assertEquals(false, vm.state.value.confirmingAll)
    }

    @Test fun `cancelling the merge all confirmation merges nothing`() {
        coEvery { duplicates.find() } returns listOf(DuplicatePair(row(1), row(2), DuplicateKind.SAME_SONG))
        val vm = vm()

        vm.mergeAll()
        vm.cancelMergeAll()

        assertEquals(false, vm.state.value.confirmingAll)
        coVerify(exactly = 0) { duplicates.merge(any(), any(), any(), any()) }
    }
}
