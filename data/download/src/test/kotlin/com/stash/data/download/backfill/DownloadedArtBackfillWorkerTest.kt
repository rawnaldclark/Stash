package com.stash.data.download.backfill

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.DownloadedCoverStore
import com.stash.data.download.files.EmbeddedPictureReader
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Unit tests for [DownloadedArtBackfillWorker].
 *
 * Instantiated directly with mocked assisted params, as
 * [MetadataBackfillWorkerTest] does — no Hilt graph needed.
 *
 * Behaviour under test:
 *  - An empty candidate set short-circuits to `Result.success()` with no
 *    writes at all.
 *  - A row whose file carries an embedded picture gets the durable store's
 *    path stamped on it; the URL rung is never reached for it.
 *  - A row with no embedded picture and no URL gets the `""` checked-and-none
 *    sentinel, so the batch query makes progress and the loop terminates.
 *  - A row with no embedded picture but a usable URL gets the store path
 *    resolved through [AlbumArtCache].
 *  - Every row is stamped exactly once — the self-draining shape mirrors
 *    [MetadataBackfillWorker]'s.
 */
class DownloadedArtBackfillWorkerTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context: Context = mockk(relaxed = true)
    private val workerParams: WorkerParameters = mockk(relaxed = true)
    private val trackDao: TrackDao = mockk(relaxed = true)
    private val albumArtCache: AlbumArtCache = mockk(relaxed = true)
    private val pictureReader: EmbeddedPictureReader = mockk(relaxed = true)
    private val coverStore by lazy { DownloadedCoverStore(File(tmp.root, "downloaded_art")) }

    private val captured = mutableListOf<Pair<Long, String>>()

    private fun buildSubject(): DownloadedArtBackfillWorker = DownloadedArtBackfillWorker(
        appContext = context,
        params = workerParams,
        trackDao = trackDao,
        albumArtCache = albumArtCache,
        pictureReader = pictureReader,
        coverStore = coverStore,
    )

    private fun stubEntity(
        id: Long,
        filePath: String? = "/music/$id.flac",
        albumArtUrl: String? = null,
    ) = TrackEntity(
        id = id,
        title = "Track $id",
        artist = "Artist $id",
        album = "Album $id",
        filePath = filePath,
        isDownloaded = true,
        albumArtUrl = albumArtUrl,
    )

    private fun setUpCapture() {
        coEvery { trackDao.setAlbumArtPath(any(), any()) } answers {
            captured += firstArg<Long>() to secondArg()
            Unit
        }
    }

    @Test
    fun `empty library returns success without touching any row`() = runTest {
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any()) } returns emptyList()

        val result = buildSubject().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { trackDao.setAlbumArtPath(any(), any()) }
        coVerify(exactly = 0) { pictureReader.read(any()) }
    }

    @Test
    fun `a row with embedded art gets the durable path and the URL rung is skipped`() = runTest {
        val embedded = ByteArray(300) { it.toByte() }
        every { pictureReader.read("/music/1.flac") } returns embedded
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 1)),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured).containsExactly(1L to coverStore.save(embedded)!!)
        // The remote rung costs a network fetch — never paid when the file
        // already carried the cover.
        coVerify(exactly = 0) { albumArtCache.resolveArt(any()) }
    }

    @Test
    fun `a row with nothing embedded and no URL gets the checked-and-none sentinel`() = runTest {
        every { pictureReader.read("/music/2.flac") } returns null
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 2)),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        // "" leaves the candidate query's IS NULL set, terminating the sweep;
        // the next version's run retries the row wholesale.
        assertThat(captured).containsExactly(2L to "")
    }

    @Test
    fun `a row without embedded art falls back to its album art URL`() = runTest {
        val artFile = File(tmp.root, "cache-art.jpg").apply { writeBytes(ByteArray(128) { 9 }) }
        val entity = stubEntity(id = 3, albumArtUrl = "https://i.scdn.co/image/abc")
        every { pictureReader.read("/music/3.flac") } returns null
        coEvery { albumArtCache.resolveArt(any()) } returns artFile
        every { albumArtCache.persistArtFile(artFile) } returns "/files/downloaded_art/cover_abc.jpg"
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any()) } returnsMany listOf(
            listOf(entity),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured).containsExactly(3L to "/files/downloaded_art/cover_abc.jpg")
    }

    @Test
    fun `every row is stamped exactly once, however it ends`() = runTest {
        val embedded = ByteArray(64) { 1 }
        every { pictureReader.read(any()) } returnsMany listOf(embedded, null, embedded)
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any()) } returnsMany listOf(
            listOf(
                stubEntity(id = 10),
                stubEntity(id = 11),
                stubEntity(id = 12, albumArtUrl = "https://art/12"),
            ),
            emptyList(),
        )
        coEvery { albumArtCache.resolveArt(any()) } returns null
        setUpCapture()

        buildSubject().doWork()

        assertThat(captured.map { it.first }).containsExactly(10L, 11L, 12L).inOrder()
        coVerify(exactly = 3) { trackDao.setAlbumArtPath(any(), any()) }
    }
}
