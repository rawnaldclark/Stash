package com.stash.data.download.files

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A download keeps the cover it embeds as the song's cover on the phone, with its file: the same
 * bytes, in [DownloadedArtStore], recorded in the row. Nothing here can fail a download.
 */
class DownloadedArtRecorderTest {

    @get:Rule val tmp = TemporaryFolder()

    private val trackDao = mockk<TrackDao>()
    private val albumArtCache = mockk<AlbumArtCache>()
    private lateinit var store: DownloadedArtStore
    private lateinit var recorder: DownloadedArtRecorder
    private val recorded = mutableMapOf<Long, String>()

    /** Reads a picture's long side from `name@px`; 0 when there is no `@` (not a picture). */
    private val scaler = object : EmbedArtScaler() {
        override suspend fun fit(bytes: ByteArray, maxPx: Int): Fitted? =
            Fitted(bytes, String(bytes).substringAfter('@', "0").toIntOrNull() ?: 0)
    }

    @Before fun setUp() {
        store = DownloadedArtStore(File(tmp.newFolder("files"), DownloadedArtStore.DIR_NAME))
        recorder = DownloadedArtRecorder(store, scaler, trackDao, albumArtCache)
        coEvery { trackDao.setAlbumArtPath(any(), any()) } answers {
            recorded[firstArg()] = secondArg()
            1
        }
    }

    private fun art(text: String) = tmp.newFile().apply { writeBytes(text.toByteArray()) }

    @Test fun `the embedded cover is kept byte for byte and recorded`() = runTest {
        val path = recorder.keepFor(7, art("cover@1200"))

        assertThat(path).isNotNull()
        assertThat(File(path!!).parentFile).isEqualTo(store.dir)
        assertThat(File(path).readText()).isEqualTo("cover@1200")
        assertThat(recorded[7]).isEqualTo(path)
    }

    @Test fun `a cover the listener chose stays when the song is downloaded again`() = runTest {
        val edits = com.stash.core.data.library.SongEdits(com.stash.data.download.lossless.tidal.MemoryPreferencesStore())
        val recorder = DownloadedArtRecorder(store, scaler, trackDao, albumArtCache, edits)
        val words = com.stash.core.data.library.SongEdit("T", "A", "", "")
        edits.put(7, words.copy(cover = "/kept/chosen.jpg"))
        edits.put(8, words)

        recorder.keepFor(7, art("cover@1200"))
        recorder.keepFor(8, art("cover@1200"))

        // Only the words of 8 were changed: its cover is a download's as ever.
        assertThat(recorded.keys).containsExactly(8L)
    }

    @Test fun `the songs of one album share one kept file`() = runTest {
        val a = recorder.keepFor(1, art("album@1200"))
        val b = recorder.keepFor(2, art("album@1200"))

        assertThat(a).isEqualTo(b)
        assertThat(store.dir.list()!!.toList()).hasSize(1)
    }

    @Test fun `no cover, an empty file or one that isn't a picture is not kept`() = runTest {
        assertThat(recorder.keepFor(1, null)).isNull()
        assertThat(recorder.keepFor(2, tmp.newFile())).isNull()
        assertThat(recorder.keepFor(3, art("garbage"))).isNull()
        assertThat(recorder.keepFor(4, tmp.root.resolve("gone.jpg"))).isNull()

        assertThat(recorded).isEmpty()
        assertThat(store.dir.list().orEmpty().toList()).isEmpty()
    }

    @Test fun `a row that can't be written doesn't fail the download`() = runTest {
        coEvery { trackDao.setAlbumArtPath(any(), any()) } throws IllegalStateException("database closed")

        val path = recorder.keepFor(1, art("cover@1200"))

        assertThat(path).isNotNull()
        assertThat(recorder.record(1, path)).isFalse()
    }

    @Test fun `a cancel is not swallowed`() = runTest {
        coEvery { trackDao.setAlbumArtPath(any(), any()) } throws CancellationException("stopped")

        var thrown = false
        try {
            recorder.record(1, "/x/art_1.jpg")
        } catch (e: CancellationException) {
            thrown = true
        }
        assertThat(thrown).isTrue()
    }

    @Test fun `a download that embeds nothing fetches the row's cover, else the fallback, and keeps it`() = runTest {
        coEvery { trackDao.getById(5) } returns TrackEntity(id = 5, title = "t", artist = "a", albumArtUrl = null)
        val asked = slot<Track>()
        coEvery { albumArtCache.resolveArt(capture(asked)) } returns art("thumb@1280")

        val path = recorder.fetchAndKeepFor(5, "https://i.ytimg.com/vi/abc/maxresdefault.jpg")

        assertThat(asked.captured.albumArtUrl).isEqualTo("https://i.ytimg.com/vi/abc/maxresdefault.jpg")
        assertThat(File(path!!).readText()).isEqualTo("thumb@1280")
        assertThat(recorded[5]).isEqualTo(path)
    }

    @Test fun `the row's own cover address wins over the fallback`() = runTest {
        coEvery { trackDao.getById(5) } returns TrackEntity(id = 5, title = "t", artist = "a", albumArtUrl = "https://catalog/cover.jpg")
        val asked = slot<Track>()
        coEvery { albumArtCache.resolveArt(capture(asked)) } returns null

        assertThat(recorder.fetchAndKeepFor(5, "https://i.ytimg.com/vi/abc/maxresdefault.jpg")).isNull()

        assertThat(asked.captured.albumArtUrl).isEqualTo("https://catalog/cover.jpg")
        coVerify(exactly = 0) { trackDao.setAlbumArtPath(any(), any()) }
    }

    @Test fun `the fallback cover only fills a blank address`() {
        val blank = Track(id = 1, title = "t", artist = "a", albumArtUrl = " ")
        val catalog = blank.copy(albumArtUrl = "https://catalog/cover.jpg")

        assertThat(blank.withArtFallback("https://fallback").albumArtUrl).isEqualTo("https://fallback")
        assertThat(catalog.withArtFallback("https://fallback").albumArtUrl).isEqualTo("https://catalog/cover.jpg")
        assertThat(blank.withArtFallback(null)).isSameInstanceAs(blank)
        assertThat(youTubeCoverFor("https://www.youtube.com/watch?v=abcdefghijk"))
            .isEqualTo("https://i.ytimg.com/vi/abcdefghijk/maxresdefault.jpg")
        assertThat(youTubeCoverFor("not a url")).isNull()
    }
}
