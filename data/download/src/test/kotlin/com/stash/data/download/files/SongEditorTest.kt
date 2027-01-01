package com.stash.data.download.files

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.library.FileWords
import com.stash.core.data.library.SongEdits
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import com.stash.data.download.lossless.tidal.MemoryPreferencesStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Edit details: what a save writes, what stays, and that the original comes back whole. */
class SongEditorTest {
    @get:Rule val tmp = TemporaryFolder()

    private var row: TrackEntity? = TrackEntity(
        id = 7, title = "Paper Lanterns (Official Video) [HD]", artist = "MiraVEVO", albumArtist = "MiraVEVO", youtubeId = "abc",
        albumArtUrl = "https://i.ytimg.com/vi/abc/hqdefault.jpg", isDownloaded = true, filePath = "/music/paper.opus",
    )
    private val trackDao = mockk<TrackDao>()
    private val edits = SongEdits(MemoryPreferencesStore())
    private val albumArtCache = mockk<AlbumArtCache>()
    private val files = mockk<SongFileWriter>()
    private lateinit var store: DownloadedArtStore
    private lateinit var editor: SongEditor

    /** A picture is any text but "garbage"; cutting it square is noted in it. */
    private val pictures = object : SquarePicture(mockk<Context>()) {
        override suspend fun square(bytes: ByteArray): ByteArray? = String(bytes).takeIf { it != "garbage" }?.let { "square $it".toByteArray() }
    }

    @Before fun setUp() {
        store = DownloadedArtStore(File(tmp.root, DownloadedArtStore.DIR_NAME))
        editor = SongEditor(trackDao, edits, store, albumArtCache, pictures, files, CoroutineScope(Dispatchers.Unconfined))
        coEvery { trackDao.getById(7) } answers { row }
        coEvery { trackDao.setSongDetails(7, any(), any(), any(), any(), any()) } answers {
            row = row!!.copy(title = arg(1), artist = arg(2), album = arg(3), albumArtist = arg(4), albumArtPath = arg(5))
            1
        }
    }

    private fun picture(text: String) = tmp.newFile().apply { writeText(text) }

    private fun words() = row!!.let { listOf(it.title, it.artist, it.album, it.albumArtist) }

    @Test fun `new words go in the row, trimmed, and the first ones are kept`() = runTest {
        assertThat(editor.save(7, " Paper Lanterns ", "Mira Okafor", "Night Market", NewCover.Same, changeFile = false)).isEqualTo(EditResult.SAVED)

        // The album was by the song's own artist, so it still is.
        assertThat(words()).containsExactly("Paper Lanterns", "Mira Okafor", "Night Market", "Mira Okafor").inOrder()
        assertThat(row!!.albumArtPath).isNull()
        assertThat(edits.of(7)?.title).isEqualTo("Paper Lanterns (Official Video) [HD]")
        assertThat(edits.owedFiles()).isEmpty()
        assertThat(editor.details(Track(id = 7, title = "", artist = ""))?.edited).isTrue()
    }

    @Test fun `an album by somebody else keeps its artist`() = runTest {
        row = row!!.copy(album = "Summer Hits", albumArtist = "Various Artists")
        editor.save(7, "Paper Lanterns", "Mira Okafor", "Summer Hits", NewCover.Same, changeFile = false)
        assertThat(row!!.albumArtist).isEqualTo("Various Artists")
    }

    @Test fun `a second edit still goes back to the very first words`() = runTest {
        editor.save(7, "Paper Lantern", "Mira", "", NewCover.Same, changeFile = false)
        editor.save(7, "Paper Lanterns", "Mira Okafor", "Night Market", NewCover.Same, changeFile = false)

        assertThat(editor.putBack(7)).isEqualTo(EditResult.SAVED)
        assertThat(words()).containsExactly("Paper Lanterns (Official Video) [HD]", "MiraVEVO", "", "MiraVEVO").inOrder()
        assertThat(edits.of(7)).isNull()
        assertThat(editor.details(Track(id = 7, title = "", artist = ""))?.edited).isFalse()
    }

    @Test fun `a chosen cover is kept square, goes to the file, and the first cover comes back`() = runTest {
        val firstCover = store.save("first".toByteArray())!!
        row = row!!.copy(albumArtPath = firstCover)

        assertThat(editor.save(7, "Paper Lanterns", "Mira Okafor", "", NewCover.Photo(picture("photo")), changeFile = true)).isEqualTo(EditResult.FILE_NEXT)
        assertThat(File(row!!.albumArtPath!!).readText()).isEqualTo("square photo")
        assertThat(edits.of(7)?.cover).isEqualTo(row!!.albumArtPath)
        // The cover it had is among those the clean-up leaves.
        assertThat(edits.firstCovers()).containsExactly(firstCover)
        assertThat(edits.owedFiles()).containsExactly(7L, true)

        // The words alone, later: the chosen cover stays.
        editor.save(7, "Paper lanterns", "Mira Okafor", "", NewCover.Same, changeFile = false)
        assertThat(File(row!!.albumArtPath!!).readText()).isEqualTo("square photo")
        written()

        // It went into the file, so the file is written again on the way back.
        assertThat(editor.putBack(7)).isEqualTo(EditResult.FILE_NEXT)
        assertThat(row!!.albumArtPath).isEqualTo(firstCover)
        assertThat(edits.owedFiles()).containsExactly(7L, true)
    }

    /** What [SongFileWriter] notes once an edit is in the song's file. */
    private suspend fun written(cover: Boolean = true) {
        edits.change(7) { it?.copy(fileWords = FileWords("Its own"), written = FileWords("Theirs"), coverInFile = cover) }
        edits.filePaid(7)
    }

    @Test fun `put back before the file was written, there is no file to write`() = runTest {
        assertThat(editor.save(7, "Paper Lanterns", "Mira", "", NewCover.Same, changeFile = true)).isEqualTo(EditResult.FILE_NEXT)
        assertThat(editor.putBack(7)).isEqualTo(EditResult.SAVED)
        assertThat(edits.owedFiles()).isEmpty()
        assertThat(editor.chosen(7)).isNull()
    }

    @Test fun `a cover that stayed out of the file goes in with the next edit that changes it`() = runTest {
        editor.save(7, row!!.title, row!!.artist, "", NewCover.Photo(picture("photo")), changeFile = false)
        assertThat(edits.owedFiles()).isEmpty()
        // The cover alone: the song's names aren't the listener's.
        assertThat(editor.chosen(7)?.named).isFalse()
        editor.save(7, "Paper Lanterns", "Mira", "", NewCover.Same, changeFile = true)
        assertThat(edits.owedFiles()).containsExactly(7L, true)
        assertThat(editor.chosen(7)?.named).isTrue()
        written()
        editor.save(7, "Paper Lantern", "Mira", "", NewCover.Same, changeFile = true)
        assertThat(edits.owedFiles()).containsExactly(7L, false)
    }

    @Test fun `with no cover file at first, the song goes back to its cover's address`() = runTest {
        coEvery { albumArtCache.resolveArt(match { it.id == 0L && it.albumArtUrl == "https://covers.example/1.jpg" }) } returns picture("found")
        editor.save(7, "Paper Lanterns", "Mira", "", NewCover.Found("https://covers.example/1.jpg"), changeFile = false)
        assertThat(File(row!!.albumArtPath!!).readText()).isEqualTo("square found")
        editor.putBack(7)
        assertThat(row!!.albumArtPath).isNull()
        assertThat(row!!.albumArtUrl).isEqualTo("https://i.ytimg.com/vi/abc/hqdefault.jpg")
    }

    @Test fun `a cover that can't be had changes nothing at all`() = runTest {
        val before = row
        coEvery { albumArtCache.resolveArt(any()) } returns null
        assertThat(editor.save(7, "New", "New", "", NewCover.Found("https://covers.example/gone.jpg"), true)).isEqualTo(EditResult.COVER_FAILED)
        assertThat(editor.save(7, "New", "New", "", NewCover.Photo(picture("garbage")), true)).isEqualTo(EditResult.COVER_FAILED)
        assertThat(row).isEqualTo(before)
        assertThat(edits.of(7)).isNull()
        coVerify(exactly = 0) { trackDao.setSongDetails(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `a song that isn't downloaded has no file to change`() = runTest {
        row = row!!.copy(isDownloaded = false, filePath = null)
        assertThat(editor.details(Track(id = 7, title = "", artist = ""))?.hasFile).isFalse()
        assertThat(editor.save(7, "Paper Lanterns", "Mira", "", NewCover.Same, changeFile = true)).isEqualTo(EditResult.SAVED)
        assertThat(edits.owedFiles()).isEmpty()
        // Nothing was asked about a file: one downloaded later says what the song says.
        assertThat(edits.of(7)?.inFile).isTrue()
    }

    @Test fun `only the library's own songs are edited`() = runTest {
        // A played search result whose made-up number is another song's.
        assertThat(editor.details(Track(id = 7, title = "", artist = "", youtubeId = "other"))).isNull()
        assertThat(editor.details(Track(id = 7, title = "", artist = "", youtubeId = "abc"))).isNotNull()
        // A song in the listener's cloud is named by its file there.
        row = row!!.copy(source = MusicSource.CLOUD)
        assertThat(editor.details(Track(id = 7, title = "", artist = ""))).isNull()
        row = null
        assertThat(editor.details(Track(id = 7, title = "", artist = ""))).isNull()
        assertThat(editor.save(7, "a", "b", "", NewCover.Same, false)).isEqualTo(EditResult.GONE)
        assertThat(editor.putBack(7)).isEqualTo(EditResult.GONE)
    }
}
