package com.stash.data.download.files

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.library.FileWords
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

/** An edited song's file: what the listener changed goes in, the rest stays, and its own names come back. */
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

    /** The tag passes made. */
    private val changes = mutableListOf<WordChange>()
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
        // A song file here is text: its four names, its cover, its audio.
        coEvery { embedder.readWords(any()) } answers { namesIn(firstArg<File>().readText()) }
        coEvery { embedder.changeWords(any(), any(), any(), any()) } answers {
            val file = firstArg<File>()
            val change = thirdArg<WordChange>()
            changes += change
            val (_, cover, audio) = file.readText().lines()
            val now = namesIn(file.readText())
            val names = FileWords(change.title ?: now.title, change.artist ?: now.artist, change.album ?: now.album, change.albumArtist ?: now.albumArtist)
            file.writeText(song(names, arg<File?>(3)?.readText() ?: cover, audio))
        }
        writer = SongFileWriter(
            context, trackDao, edits, embedder, albumArtCache, FileOrganizer(context, storage, trackDao), TagPassGuard { playing }, gate,
        ).apply { scheduleLater = { scheduled++ } }
    }

    @After fun tearDown() = unmockkStatic(DocumentFile::class, Uri::class)

    private fun song(names: FileWords, cover: String = "own cover", audio: String = "audio") =
        "${names.title}|${names.artist}|${names.album}|${names.albumArtist}\n$cover\n$audio"

    private fun namesIn(text: String): FileWords {
        val (title, artist, album, albumArtist) = text.lines()[0].split("|")
        return FileWords(title, artist, album, albumArtist)
    }

    /** A catalog's names, better than the library's, and an album the library doesn't know. */
    private val own = FileWords("Paper Lanterns", "Mira Okafor", "Night Market", "Mira Okafor")

    /** What the library called it. */
    private val first = SongEdit(title = "Mira - Paper (Official Video)", artist = "MiraVEVO", album = "", albumArtist = "MiraVEVO", inFile = true)

    private fun library(file: String, title: String = first.title, artist: String = first.artist, album: String = "", cover: String? = null) {
        row = TrackEntity(
            id = 7, title = title, artist = artist, album = album, albumArtist = artist, isDownloaded = true, filePath = file, albumArtPath = cover,
        )
    }

    private fun songFile(names: FileWords = own) = tmp.newFile().apply { writeText(song(names)) }

    private fun cover(text: String) = tmp.newFile().apply { writeText(text) }.path

    private suspend fun edited(edit: SongEdit = first, cover: Boolean = false) {
        edits.change(7) { was -> (was ?: edit).copy(cover = edit.cover) }
        edits.oweFile(7, cover)
        assertThat(writer.write(7)).isEqualTo(Written.DONE)
    }

    private suspend fun putBack() {
        library(row!!.filePath!!)
        assertThat(edits.putBack(7)).isTrue()
        assertThat(writer.write(7)).isEqualTo(Written.DONE)
        assertThat(edits.owedFiles()).isEmpty()
        assertThat(edits.backOf(7)).isNull()
    }

    @Test fun `only what the listener changed goes into the file, and its own names come back`() = runTest {
        val file = songFile()
        library(file.path, title = "Porch song")
        assertThat(writer.write(7)).isEqualTo(Written.DONE)
        assertThat(changes).isEmpty() // nothing owed

        edited()
        assertThat(file.readText()).isEqualTo(song(own.copy(title = "Porch song")))

        // A second edit, of the artist too, and the album artist goes along.
        library(file.path, title = "Porch song", artist = "Grandpa")
        edited()
        assertThat(namesIn(file.readText())).isEqualTo(FileWords("Porch song", "Grandpa", "Night Market", "Grandpa"))

        putBack()
        assertThat(file.readText()).isEqualTo(song(own))
        assertThat(scheduled).isEqualTo(0)
    }

    @Test fun `a new cover alone leaves every name, and the album, in the file`() = runTest {
        val file = songFile()
        library(file.path, cover = cover("chosen"))
        edited(first.copy(cover = row!!.albumArtPath), cover = true)
        assertThat(file.readText()).isEqualTo(song(own, "chosen"))
        assertThat(changes).containsExactly(WordChange.NONE)

        row = row!!.copy(albumArtPath = cover("first cover"))
        assertThat(edits.putBack(7)).isTrue()
        assertThat(edits.owedFiles()).containsExactly(7L, true)
        assertThat(writer.write(7)).isEqualTo(Written.DONE)
        assertThat(file.readText()).isEqualTo(song(own, "first cover"))
    }

    @Test fun `an album the listener empties is taken out, and one they give goes in`() = runTest {
        val file = songFile()
        library(file.path)
        edited(first.copy(album = "Night Market"))
        assertThat(namesIn(file.readText()).album).isEmpty()
        library(file.path, album = "Porch")
        edited()
        assertThat(namesIn(file.readText())).isEqualTo(own.copy(album = "Porch"))
    }

    @Test fun `a song downloaded again gets the listener's names, and goes back to the new file's own`() = runTest {
        library(songFile().path, title = "Porch song")
        edited()

        // Another source calls it something else; the download is tagged as any other.
        val other = own.copy(title = "Paper Lanterns - Single Version", album = "Paper Lanterns EP")
        val file = songFile(other)
        row = row!!.copy(filePath = file.path)
        edited()
        assertThat(namesIn(file.readText())).isEqualTo(other.copy(title = "Porch song"))

        putBack()
        assertThat(namesIn(file.readText())).isEqualTo(other)
    }

    @Test fun `an edit that stays out of the file changes nothing in it`() = runTest {
        val file = songFile()
        library(file.path, title = "Porch song")
        edits.put(7, first.copy(inFile = false))
        edits.oweFile(7, cover = false)
        assertThat(writer.write(7)).isEqualTo(Written.DONE)
        assertThat(file.readText()).isEqualTo(song(own))
        assertThat(changes).isEmpty()
    }

    @Test fun `closed between the note and the write, or after the write, the file's own names are never lost`() = runTest {
        val file = songFile()
        library(file.path, title = "Porch song")
        // The write went through and the app was closed: the note is there, the file is still owed.
        edits.put(7, first.copy(fileWords = own, written = own.copy(title = "Porch song")))
        file.writeText(song(own.copy(title = "Porch song")))
        edited()
        putBack()
        assertThat(file.readText()).isEqualTo(song(own))

        // Closed before the write: the note says it was written, the file says otherwise.
        library(file.path, title = "Porch song")
        edits.put(7, first.copy(fileWords = own, written = own.copy(title = "Porch song")))
        edited()
        assertThat(namesIn(file.readText()).title).isEqualTo("Porch song")
        putBack()
        assertThat(file.readText()).isEqualTo(song(own))
    }

    @Test fun `a song edited again while its file is written is written again`() = runTest {
        val file = songFile()
        library(file.path, title = "Porch song")
        edits.put(7, first)
        edits.oweFile(7, cover = false)
        coEvery { trackDao.setMetadataEmbeddedAt(any(), any()) } answers { row = row!!.copy(title = "Porch song, June") }
        assertThat(writer.write(7)).isEqualTo(Written.DONE)
        assertThat(namesIn(file.readText()).title).isEqualTo("Porch song, June")
        assertThat(edits.owedFiles()).isEmpty()
        coEvery { trackDao.setMetadataEmbeddedAt(any(), any()) } just runs
        putBack()
        assertThat(file.readText()).isEqualTo(song(own))
    }

    @Test fun `a file that is playing, or a library being moved, waits and stays owed`() = runTest {
        library(songFile().path, title = "Porch song")
        edits.put(7, first)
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

    @Test fun `a file that can't be read or written says so once`() = runTest {
        library(songFile().path, title = "Porch song")
        edits.put(7, first)
        edits.oweFile(7, cover = false)
        coEvery { embedder.changeWords(any(), any(), any(), any()) } throws IOException("ffmpeg")
        assertThat(writer.write(7)).isEqualTo(Written.FAILED)
        assertThat(edits.owedFiles()).isEmpty()

        edits.oweFile(7, cover = false)
        coEvery { embedder.readWords(any()) } throws IOException("ffmpeg")
        assertThat(writer.write(7)).isEqualTo(Written.FAILED)
        coVerify(exactly = 0) { trackDao.setMetadataEmbeddedAt(any(), any()) }
    }

    @Test fun `with its download removed a file is owed only when the next one is to say the listener's names`() = runTest {
        library(songFile().path, title = "Porch song")
        row = row!!.copy(isDownloaded = false, filePath = null)
        edits.put(7, first)
        edits.oweFile(7, cover = false)
        assertThat(writer.write(7)).isEqualTo(Written.NO_FILE)
        assertThat(edits.owedFiles()).containsExactly(7L, false)

        edits.put(7, first.copy(inFile = false))
        assertThat(writer.write(7)).isEqualTo(Written.NO_FILE)
        assertThat(edits.owedFiles()).isEmpty()
    }

    // ── A folder the listener chose ──

    private lateinit var tree: FakeSafTree

    private fun inFolder(path: String) {
        mockkStatic(DocumentFile::class, Uri::class)
        tree = FakeSafTree(resolver, storage)
        val document = tree.seed(path, song(own).toByteArray())
        val stored = tree.uriOf(path)
        val uri = document.uri
        every { Uri.parse(stored) } returns uri
        every { DocumentFile.fromSingleUri(any(), uri) } returns document
        every { document.length() } answers { tree.written[stored]?.size?.toLong() ?: 0L }
        every { resolver.openInputStream(uri) } answers { tree.written[stored]!!.inputStream() }
        library(stored, title = "Porch song")
    }

    /** The library's first words, which name the file. */
    private val named = SongEdit(title = "Paper", artist = "MiraVEVO", album = "Night", albumArtist = "", inFile = true)

    @Test fun `a file in the listener's folder is replaced at its own name`() = runTest {
        inFolder("miravevo/night/paper.opus")
        library(tree.uriOf("miravevo/night/paper.opus"), title = "Porch song", album = "Night")
        edits.put(7, named)
        edits.oweFile(7, cover = false)

        assertThat(writer.write(7)).isEqualTo(Written.DONE)

        // Named by the song's first words, as before, so its lyrics file still sits beside it.
        assertThat(row!!.filePath).isEqualTo(tree.uriOf("miravevo/night/paper.opus"))
        assertThat(String(tree.written[row!!.filePath]!!)).isEqualTo(song(own.copy(title = "Porch song")))
        assertThat(File(context.cacheDir, "downloads").list().orEmpty().toList()).isEmpty()
    }

    @Test fun `a full card leaves the file in the folder as it was`() = runTest {
        inFolder("miravevo/night/paper.opus")
        edits.put(7, named)
        edits.oweFile(7, cover = false)
        tree.failWritesTo = { true }

        assertThat(writer.write(7)).isEqualTo(Written.FAILED)
        assertThat(String(tree.written[tree.uriOf("miravevo/night/paper.opus")]!!)).isEqualTo(song(own))
        assertThat(row!!.filePath).isEqualTo(tree.uriOf("miravevo/night/paper.opus"))
    }

    @Test fun `a file in a folder Stash left is not brought into the phone`() = runTest {
        inFolder("miravevo/night/paper.opus")
        every { storage.externalTreeUri } returns flowOf(null)
        edits.put(7, named)
        edits.oweFile(7, cover = false)
        assertThat(writer.write(7)).isEqualTo(Written.FAILED)
        assertThat(tree.exists("miravevo/night/paper.opus")).isTrue()
        coVerify(exactly = 0) { trackDao.healFilePath(any(), any()) }
    }
}
