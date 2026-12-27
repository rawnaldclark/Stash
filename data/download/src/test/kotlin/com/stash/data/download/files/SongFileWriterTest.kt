package com.stash.data.download.files

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.library.SongEdit
import com.stash.core.data.library.SongEdits
import com.stash.core.data.prefs.LibraryLayout
import com.stash.core.data.prefs.StoragePreference
import com.stash.data.download.backfill.TagPassGuard
import com.stash.data.download.files.SongFileWriter.Written
import com.stash.data.download.lossless.tidal.MemoryPreferencesStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** An edited song's file: written with the row's words, left alone while it plays, and never lost on the way. */
class SongFileWriterTest {
    @get:Rule val tmp = TemporaryFolder()

    private var row: TrackEntity? = null
    private val trackDao = mockk<TrackDao>(relaxed = true)
    private val edits = SongEdits(MemoryPreferencesStore())
    private val embedder = mockk<MetadataEmbedder>()
    private val albumArtCache = mockk<AlbumArtCache>()
    private val gate = LibraryRewriteGate()
    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)
    private val storage = mockk<StoragePreference>()
    private var playing = false
    private var scheduled = 0

    /** What the tag pass was given: the words, the cover, and whether they go in exactly. */
    private val written = mutableListOf<String>()
    private lateinit var writer: SongFileWriter

    @Before fun setUp() {
        every { context.filesDir } returns tmp.newFolder("files")
        every { context.cacheDir } returns tmp.newFolder("cache")
        every { context.contentResolver } returns resolver
        every { storage.externalTreeUri } returns flowOf(null)
        every { storage.libraryLayout } returns flowOf(LibraryLayout.ARTIST_ALBUM)
        coEvery { trackDao.getById(7) } answers { row }
        coEvery { trackDao.setMetadataEmbeddedAt(any(), any()) } just runs
        coEvery { trackDao.countOtherTracksWithFilePath(any(), any()) } returns 0
        coEvery { trackDao.healFilePath(7, any()) } answers { row = row!!.copy(filePath = secondArg()) }
        coEvery { embedder.embedMetadataReporting(any(), any(), any(), any(), any(), any()) } answers {
            val file = firstArg<File>()
            val track = secondArg<com.stash.core.model.Track>()
            written += "${track.title}|${track.artist}|${track.album}|${thirdArg<File?>()?.readText()}|${arg<Boolean>(5)}"
            file.writeText("tagged ${file.readText()}")
            EmbedReport(file, false)
        }
        writer = SongFileWriter(
            context, trackDao, edits, embedder, albumArtCache, FileOrganizer(context, storage, trackDao), TagPassGuard { playing }, gate,
        ).apply { scheduleLater = { scheduled++ } }
    }

    @After fun tearDown() = unmockkStatic(DocumentFile::class, Uri::class)

    private fun song(path: String, cover: String? = null) {
        row = TrackEntity(id = 7, title = "New title", artist = "New artist", album = "", isDownloaded = true, filePath = path, albumArtPath = cover)
    }

    @Test fun `the file gets the row's words exactly, and the cover only when it changed`() = runTest {
        val file = tmp.newFile("song.opus").apply { writeText("audio") }
        val cover = tmp.newFile("cover.jpg").apply { writeText("chosen") }
        song(file.path, cover.path)

        assertThat(writer.write(7)).isEqualTo(Written.DONE)
        assertThat(written).isEmpty() // nothing owed

        edits.oweFile(7, cover = false)
        assertThat(writer.write(7)).isEqualTo(Written.DONE)
        edits.oweFile(7, cover = true)
        assertThat(writer.write(7)).isEqualTo(Written.DONE)

        assertThat(written).containsExactly("New title|New artist||null|true", "New title|New artist||chosen|true").inOrder()
        assertThat(edits.owedFiles()).isEmpty()
        assertThat(scheduled).isEqualTo(0)
    }

    @Test fun `a file that is playing, or a library being moved, waits and stays owed`() = runTest {
        song(tmp.newFile("song.opus").path)
        edits.oweFile(7, cover = false)
        playing = true
        assertThat(writer.write(7)).isEqualTo(Written.LATER)
        playing = false
        gate.tryAcquire("move")
        assertThat(writer.write(7)).isEqualTo(Written.LATER)
        assertThat(scheduled).isEqualTo(2)
        assertThat(edits.owedFiles()).containsExactly(7L, false)
        gate.release("move")
        assertThat(writer.write(7)).isEqualTo(Written.DONE)
        assertThat(edits.owedFiles()).isEmpty()
    }

    @Test fun `a file that can't be written says so once, and a removed download owes nothing`() = runTest {
        song(tmp.newFile("song.opus").path)
        edits.oweFile(7, cover = false)
        coEvery { embedder.embedMetadataReporting(any(), any(), any(), any(), any(), any()) } throws IOException("ffmpeg")
        assertThat(writer.write(7)).isEqualTo(Written.FAILED)
        assertThat(edits.owedFiles()).isEmpty()

        edits.oweFile(7, cover = false)
        row = row!!.copy(isDownloaded = false, filePath = null)
        assertThat(writer.write(7)).isEqualTo(Written.NO_FILE)
        assertThat(edits.owedFiles()).isEmpty()
        coVerify(exactly = 0) { trackDao.setMetadataEmbeddedAt(any(), any()) }
    }

    // ── A folder the listener chose ──

    private lateinit var tree: FakeSafTree

    private fun inFolder(path: String) {
        mockkStatic(DocumentFile::class, Uri::class)
        tree = FakeSafTree(resolver, storage)
        val document = tree.seed(path, "audio".toByteArray())
        val stored = tree.uriOf(path)
        val uri = document.uri
        every { Uri.parse(stored) } returns uri
        every { DocumentFile.fromSingleUri(any(), uri) } returns document
        every { document.length() } answers { tree.written[stored]?.size?.toLong() ?: 0L }
        every { resolver.openInputStream(uri) } answers { tree.written[stored]!!.inputStream() }
        song(stored)
    }

    @Test fun `a file in the listener's folder is replaced at its own name`() = runTest {
        inFolder("miravevo/night/paper.opus")
        edits.put(7, SongEdit(title = "Paper", artist = "MiraVEVO", album = "Night", albumArtist = ""))
        edits.oweFile(7, cover = false)

        assertThat(writer.write(7)).isEqualTo(Written.DONE)

        // Named by the song's first words, as before, so its lyrics file still sits beside it.
        assertThat(row!!.filePath).isEqualTo(tree.uriOf("miravevo/night/paper.opus"))
        assertThat(String(tree.written[row!!.filePath]!!)).isEqualTo("tagged audio")
        assertThat(File(context.cacheDir, "downloads").list().orEmpty().toList()).isEmpty()
    }

    @Test fun `a full card leaves the file in the folder as it was`() = runTest {
        inFolder("miravevo/night/paper.opus")
        edits.put(7, SongEdit(title = "Paper", artist = "MiraVEVO", album = "Night", albumArtist = ""))
        edits.oweFile(7, cover = false)
        tree.failWritesTo = { true }

        assertThat(writer.write(7)).isEqualTo(Written.FAILED)
        assertThat(String(tree.written[tree.uriOf("miravevo/night/paper.opus")]!!)).isEqualTo("audio")
        assertThat(row!!.filePath).isEqualTo(tree.uriOf("miravevo/night/paper.opus"))
    }

    @Test fun `a file in a folder Stash left is not brought into the phone`() = runTest {
        inFolder("miravevo/night/paper.opus")
        every { storage.externalTreeUri } returns flowOf(null)
        edits.oweFile(7, cover = false)
        assertThat(writer.write(7)).isEqualTo(Written.FAILED)
        assertThat(tree.exists("miravevo/night/paper.opus")).isTrue()
        coVerify(exactly = 0) { trackDao.healFilePath(any(), any()) }
    }
}
