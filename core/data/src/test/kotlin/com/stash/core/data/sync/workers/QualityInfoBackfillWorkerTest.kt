package com.stash.core.data.sync.workers

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.stash.core.data.audio.AudioDurationExtractor
import com.stash.core.data.audio.AudioMetadata
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** [QualityInfoBackfillWorker]: a sweep reads each file once, in row order, and ends. */
class QualityInfoBackfillWorkerTest {

    private val trackDao: TrackDao = mockk(relaxed = true)
    private val extractor: AudioDurationExtractor = mockk()

    /** The rows further sweeps were asked to start after. */
    private val next = mutableListOf<Long>()

    private fun worker(afterId: Long = 0L): QualityInfoBackfillWorker {
        val params: WorkerParameters = mockk(relaxed = true) {
            every { inputData } returns workDataOf(QualityInfoBackfillWorker.KEY_AFTER_ID to afterId)
        }
        return object : QualityInfoBackfillWorker(mockk<Context>(relaxed = true), params, trackDao, extractor) {
            override fun enqueueNext(afterId: Long) {
                next += afterId
            }
        }
    }

    private fun songs(ids: LongRange) = ids.map { TrackEntity(id = it, title = "T$it", artist = "A", filePath = "/$it.flac") }

    private val limit = QualityInfoBackfillWorker.BATCH_LIMIT

    @Test fun `the values of the file are saved, and a short page ends the sweep`() = runTest {
        coEvery { trackDao.getMissingQualityInfo(0L, limit) } returns songs(1L..2L)
        every { extractor.extract("/1.flac") } returns
            AudioMetadata(durationMs = 1L, bitrateKbps = 0, format = "flac", bitsPerSample = 24, sampleRateHz = 96_000)
        every { extractor.extract("/2.flac") } returns null

        assertEquals(ListenableWorker.Result.success(), worker().doWork())

        coVerify(exactly = 1) { trackDao.updateQualityInfo(1L, 96_000, 24) }
        coVerify(exactly = 0) { trackDao.updateQualityInfo(2L, any(), any()) }
        assertEquals(emptyList<Long>(), next)
    }

    /** With a plain LIMIT a full page of unreadable files was the first page of every run, for ever. */
    @Test fun `a full page of files that never answer moves on to the rows behind it`() = runTest {
        coEvery { trackDao.getMissingQualityInfo(0L, limit) } returns songs(1L..limit.toLong())
        coEvery { trackDao.getMissingQualityInfo(limit.toLong(), limit) } returns emptyList()
        every { extractor.extract(any()) } returns null

        worker().doWork()
        assertEquals(listOf(limit.toLong()), next)

        worker(afterId = next.single()).doWork()
        assertEquals("the second page was empty: no third run", 1, next.size)
    }
}
