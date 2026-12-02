package com.stash.data.download.backfill

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.prefs.AlbumCoverStoragePreference
import com.stash.core.model.AlbumCoverStorageMode
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.DownloadedCoverPolicy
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
 *  - A row whose file carries an embedded picture gets the address its
 *    storage mode records — the store's path in the permanent mode, an
 *    `embedded:` address in the read-from-audio-files and combined modes
 *    (no file written) — and the URL rung is never reached for it.
 *  - The read-from-audio-files mode skips the URL rung entirely: nothing
 *    it resolves would be written, so a row with no embedded picture gets
 *    the `""` checked-and-none sentinel without a fetch.
 *  - A row with no embedded picture and a usable URL gets the store path
 *    resolved through [AlbumArtCache] (the copy-writing modes).
 *  - Every row is stamped exactly once — the self-draining shape mirrors
 *    [MetadataBackfillWorker]'s.
 *  - A row whose stamp write fails ends the run with `Result.retry()`:
 *    the loop never re-selects an unstamped row forever (the offset-0
 *    query would return it on every pass otherwise).
 *  - A copy-writing mode re-checks rows already carrying an `embedded:`
 *    address (the mode-switch re-derivation), and the read-from-audio-files
 *    mode leaves them alone.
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

    /** A real policy over a stubbed preference, so the mode is the only variable. */
    private fun coverPolicy(mode: AlbumCoverStorageMode): DownloadedCoverPolicy {
        val preference = mockk<AlbumCoverStoragePreference>()
        coEvery { preference.current() } returns mode
        return DownloadedCoverPolicy(preference)
    }

    private fun buildSubject(mode: AlbumCoverStorageMode = AlbumCoverStorageMode.PERMANENT): DownloadedArtBackfillWorker =
        DownloadedArtBackfillWorker(
            appContext = context,
            params = workerParams,
            trackDao = trackDao,
            albumArtCache = albumArtCache,
            pictureReader = pictureReader,
            coverStore = coverStore,
            coverPolicy = coverPolicy(mode),
        )

    private fun stubEntity(
        id: Long,
        filePath: String? = "/music/$id.flac",
        albumArtUrl: String? = null,
        albumArtPath: String? = null,
    ) = TrackEntity(
        id = id,
        title = "Track $id",
        artist = "Artist $id",
        album = "Album $id",
        filePath = filePath,
        isDownloaded = true,
        albumArtUrl = albumArtUrl,
        albumArtPath = albumArtPath,
    )

    private fun setUpCapture() {
        coEvery { trackDao.setAlbumArtPath(any(), any()) } answers {
            captured += firstArg<Long>() to secondArg()
            Unit
        }
    }

    @Test
    fun `empty library returns success without touching any row`() = runTest {
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returns emptyList()

        val result = buildSubject().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { trackDao.setAlbumArtPath(any(), any()) }
        coVerify(exactly = 0) { pictureReader.read(any()) }
    }

    @Test
    fun `a row with embedded art gets the durable path and the URL rung is skipped`() = runTest {
        val embedded = ByteArray(300) { it.toByte() }
        every { pictureReader.read("/music/1.flac") } returns embedded
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 1)),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.PERMANENT).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured).containsExactly(1L to coverStore.save(embedded)!!)
        // The remote rung costs a network fetch — never paid when the file
        // already carried the cover.
        coVerify(exactly = 0) { albumArtCache.resolveArt(any()) }
    }

    @Test
    fun `read-from-audio-files addresses the row's own file and writes no copy`() = runTest {
        val embedded = ByteArray(300) { it.toByte() }
        every { pictureReader.read("/music/1.flac") } returns embedded
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 1)),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.ORIGINAL).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured).containsExactly(1L to "embedded:/music/1.flac")
        // Nothing was written to the durable store for this row.
        assertThat(coverStore.dir.listFiles().orEmpty().filter { it.name.startsWith(DownloadedCoverStore.PREFIX) }).isEmpty()
    }

    @Test
    fun `combined addresses the row's own file too, and keeps the URL rung for files without a picture`() = runTest {
        val embedded = ByteArray(64) { 1 }
        every { pictureReader.read("/music/10.flac") } returns embedded
        every { pictureReader.read("/music/11.flac") } returns null
        val artFile = File(tmp.root, "cache-art.jpg").apply { writeBytes(ByteArray(128) { 9 }) }
        coEvery { albumArtCache.resolveArt(any()) } returns artFile
        every { albumArtCache.persistArtFile(artFile) } returns "/files/downloaded_art/cover_abc.jpg"
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 10), stubEntity(id = 11, albumArtUrl = "https://i.scdn.co/image/abc")),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.COMBINED).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured).containsExactly(
            10L to "embedded:/music/10.flac",
            11L to "/files/downloaded_art/cover_abc.jpg",
        ).inOrder()
    }

    @Test
    fun `read-from-audio-files skips the URL rung entirely`() = runTest {
        every { pictureReader.read("/music/2.flac") } returns null
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 2, albumArtUrl = "https://i.scdn.co/image/abc")),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.ORIGINAL).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        // "" leaves the candidate query's IS NULL set, terminating the sweep;
        // the next version's run retries the row wholesale. No fetch was
        // paid: nothing the URL rung resolves would be written in this mode.
        assertThat(captured).containsExactly(2L to "")
        coVerify(exactly = 0) { albumArtCache.resolveArt(any()) }
    }

    @Test
    fun `a row with nothing embedded and no URL gets the checked-and-none sentinel`() = runTest {
        every { pictureReader.read("/music/2.flac") } returns null
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
            listOf(stubEntity(id = 2)),
            emptyList(),
        )
        setUpCapture()

        val result = buildSubject().doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertThat(captured).containsExactly(2L to "")
    }

    @Test
    fun `a row without embedded art falls back to its album art URL`() = runTest {
        val artFile = File(tmp.root, "cache-art.jpg").apply { writeBytes(ByteArray(128) { 9 }) }
        val entity = stubEntity(id = 3, albumArtUrl = "https://i.scdn.co/image/abc")
        every { pictureReader.read("/music/3.flac") } returns null
        coEvery { albumArtCache.resolveArt(any()) } returns artFile
        every { albumArtCache.persistArtFile(artFile) } returns "/files/downloaded_art/cover_abc.jpg"
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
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
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returnsMany listOf(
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

    @Test
    fun `a failed stamp write ends the run with retry instead of looping forever`() = runTest {
        // The row never leaves the candidate set: its stamp write fails.
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), any()) } returns listOf(stubEntity(id = 20))
        every { pictureReader.read(any()) } returns null
        coEvery { trackDao.setAlbumArtPath(any(), any()) } throws RuntimeException("disk full")

        val result = buildSubject().doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        // Exactly one attempt per run — the failure stops the loop; WorkManager's
        // backoff, not this while(true), spaces the next try.
        coVerify(exactly = 1) { trackDao.setAlbumArtPath(any(), any()) }
    }

    @Test
    fun `a copy-writing mode re-checks rows already carrying an embedded address`() = runTest {
        val embedded = ByteArray(32) { 2 }
        every { pictureReader.read("/music/5.flac") } returns embedded
        // The permanent mode's query includes the embedded: rows...
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), includeEmbedded = true) } returnsMany listOf(
            listOf(stubEntity(id = 5, albumArtPath = "embedded:/music/5.flac")),
            emptyList(),
        )
        coEvery { trackDao.getTracksNeedingDownloadedArt(any(), any(), includeEmbedded = false) } returns emptyList()
        setUpCapture()

        val result = buildSubject(mode = AlbumCoverStorageMode.PERMANENT).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        // ...and re-derives the row under the copy-writing rule.
        assertThat(captured).containsExactly(5L to coverStore.save(embedded)!!)
    }
}
