package com.stash.data.download.backfill

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.prefs.CatalogueTagsPreference
import com.stash.core.data.sync.DownloadSlots
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.EmbedReport
import com.stash.data.download.files.MetadataEmbedder
import com.stash.data.download.files.OwedTagLookups
import com.stash.data.download.lossless.tidal.MemoryPreferencesStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The background pass that fills in the songs a busy sync saved without their catalogue lookup. */
class TagLookupPassWorkerTest {
    private val context: Context = mockk(relaxed = true)
    private val params: WorkerParameters = mockk(relaxed = true)
    private val trackDao: TrackDao = mockk(relaxed = true)
    private val embedder: MetadataEmbedder = mockk(relaxed = true)
    private val art: AlbumArtCache = mockk(relaxed = true)
    private val preference: CatalogueTagsPreference = mockk()
    private val slots = DownloadSlots()
    private val owed = OwedTagLookups(MemoryPreferencesStore())
    private var inUse = emptySet<Long>()
    private var switchState = true
    private val files = mutableListOf<File>()

    @After fun cleanup() {
        files.forEach { it.delete() }
    }

    private val gate = com.stash.data.download.files.LibraryRewriteGate()

    private fun worker() = TagLookupPassWorker(
        context, params, owed, trackDao, embedder, art, preference, slots,
        TagPassGuard { id -> id in inUse }, gate,
    )

    private fun song(id: Long, exists: Boolean = true): TrackEntity {
        val file = File.createTempFile("owed", ".opus").also { files += it }
        if (!exists) file.delete()
        return TrackEntity(
            id = id, title = "Song $id", artist = "Artist", album = "", filePath = file.absolutePath, isDownloaded = true,
        )
    }

    private fun given(vararg tracks: TrackEntity, switchOn: Boolean = true) {
        switchState = switchOn
        coEvery { preference.current() } answers { switchState }
        coEvery { art.resolveArt(any()) } returns null
        for (t in tracks) coEvery { trackDao.getById(t.id) } returns t
        coEvery { embedder.embedMetadataReporting(any(), any(), any(), any()) } answers { EmbedReport(firstArg(), false) }
    }

    @Test fun `a song owed a lookup is filled in patiently and no longer owed`() = runTest {
        val s = song(1)
        given(s)
        owed.add(1)

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { embedder.embedMetadataReporting(any(), any(), any(), eq(true)) }
        assertTrue(owed.isEmpty())
    }

    @Test fun `with the switch off nothing is asked and the debt waits`() = runTest {
        val s = song(1)
        given(s, switchOn = false)
        owed.add(1)

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { embedder.embedMetadataReporting(any(), any(), any(), any()) }
        assertEquals(listOf(1L), owed.ids())
    }

    @Test fun `the switch turned off part way stops the pass at the next song`() = runTest {
        val a = song(1)
        val b = song(2)
        given(a, b)
        owed.add(1)
        owed.add(2)
        coEvery { embedder.embedMetadataReporting(any(), any(), any(), any()) } answers {
            switchState = false
            EmbedReport(firstArg(), false)
        }

        worker().doWork()

        coVerify(exactly = 1) { embedder.embedMetadataReporting(any(), any(), any(), any()) }
        assertEquals(listOf(2L), owed.ids())
    }

    @Test fun `a cancellation is rethrown and the song stays owed`() = runTest {
        val s = song(1)
        given(s)
        owed.add(1)
        coEvery { embedder.embedMetadataReporting(any(), any(), any(), any()) } throws CancellationException("stopped")

        val failure = runCatching { worker().doWork() }.exceptionOrNull()

        assertTrue("rethrown, not swallowed", failure is CancellationException)
        assertEquals(listOf(1L), owed.ids())
    }

    @Test fun `while a download holds a slot the pass takes none and tries again later`() = runTest {
        val s = song(1)
        given(s)
        owed.add(1)
        slots.permits.acquire()
        try {
            val result = worker().doWork()

            assertEquals(ListenableWorker.Result.retry(), result)
            coVerify(exactly = 0) { embedder.embedMetadataReporting(any(), any(), any(), any()) }
            assertEquals(DownloadSlots.COUNT - 1, slots.permits.availablePermits)
        } finally {
            slots.permits.release()
        }
        assertEquals(listOf(1L), owed.ids())
    }

    @Test fun `a song that is playing or being sent is left alone for the next run`() = runTest {
        val playing = song(1)
        val other = song(2)
        given(playing, other)
        owed.add(1)
        owed.add(2)
        inUse = setOf(1L)

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        coVerify(exactly = 1) { embedder.embedMetadataReporting(any(), any(), any(), any()) }
        assertEquals(listOf(1L), owed.ids())
    }

    @Test fun `a song whose file is gone, or that was removed, is dropped from the debt`() = runTest {
        val gone = song(1, exists = false)
        given(gone)
        coEvery { trackDao.getById(2) } returns null
        owed.add(1)
        owed.add(2)

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { embedder.embedMetadataReporting(any(), any(), any(), any()) }
        assertTrue(owed.isEmpty())
    }

    @Test fun `the catalogue resting keeps the song owed and asks WorkManager to try again`() = runTest {
        val s = song(1)
        given(s)
        owed.add(1)
        coEvery { embedder.embedMetadataReporting(any(), any(), any(), any()) } answers { EmbedReport(firstArg(), true) }

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        assertEquals(listOf(1L), owed.ids())
    }

    @Test fun `a file that cannot be tagged is not tried again`() = runTest {
        val s = song(1)
        given(s)
        owed.add(1)
        coEvery { embedder.embedMetadataReporting(any(), any(), any(), any()) } throws java.io.IOException("ffmpeg failed")

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(owed.isEmpty())
    }

    @Test fun `a song owed by its path is found by its row once there is one, and filled in`() = runTest {
        val s = song(5)
        given(s)
        coEvery { trackDao.getByFilePath(s.filePath!!) } returns s
        owed.addPath(s.filePath!!)

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { embedder.embedMetadataReporting(any(), any(), any(), eq(true)) }
        assertTrue(owed.isEmpty())
    }

    @Test fun `a path with no row is dropped from the debt`() = runTest {
        given()
        coEvery { trackDao.getByFilePath(any()) } returns null
        owed.addPath("/gone/x.opus")

        val result = worker().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { embedder.embedMetadataReporting(any(), any(), any(), any()) }
        assertTrue(owed.isEmpty())
    }

    @Test fun `while the library is being shrunk or moved it writes to no file and tries again later`() = runTest {
        given(song(1))
        owed.add(1)
        gate.tryAcquire("Shrink my library")

        assertEquals(ListenableWorker.Result.retry(), worker().doWork())
        coVerify(exactly = 0) { embedder.embedMetadataReporting(any(), any(), any(), any()) }

        gate.release("Shrink my library")
        worker().doWork()
        coVerify(exactly = 1) { embedder.embedMetadataReporting(any(), any(), any(), any()) }
    }
}
