package com.stash.data.download.files

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.LibraryLayout
import com.stash.core.data.prefs.StoragePreference
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.URLDecoder

/**
 * A smaller file put where a song's file is, in a folder the listener picked (an SD card): it stays in the song's own
 * folder, and nothing that was there is lost, whatever goes wrong.
 */
class FileOrganizerPutInPlaceTest {
    @get:Rule val tmp = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true)
    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val storagePreference = mockk<StoragePreference>()
    private val trackDao = mockk<TrackDao>(relaxed = true)
    private lateinit var tree: FakeSafTree

    /** Not where a download would go today: the library is one folder per artist and album by now. */
    private val song = "my own folder/07 lacrymosa.flac"

    @Before fun setUp() {
        every { context.filesDir } returns tmp.newFolder("files")
        every { context.cacheDir } returns tmp.newFolder("cache")
        every { context.contentResolver } returns resolver
        every { storagePreference.libraryLayout } returns flowOf(LibraryLayout.ARTIST_ALBUM)
        coEvery { trackDao.countOtherTracksWithFilePath(any(), any()) } returns 0
        coEvery { trackDao.idsWithFilePath(any()) } returns emptyList()
        mockkStatic(DocumentFile::class, Uri::class, DocumentsContract::class)
        tree = FakeSafTree(resolver, storagePreference)
        tree.seed(song, OLD)
        // Android's own storage names a document by its path, so its folder is told from its address.
        every { Uri.parse(any()) } answers { address(firstArg()) }
        every { DocumentsContract.getDocumentId(any()) } answers { idOf(firstArg<Uri>().toString()) }
        every { DocumentsContract.buildDocumentUriUsingTree(any(), any()) } answers { address(tree.uriOf(pathOf(secondArg()))) }
        every { DocumentFile.fromTreeUri(any(), match { it !== tree.treeUri }) } answers { tree.seedDir(pathOf(idOf(secondArg<Uri>().toString()))) }
        every { DocumentFile.fromSingleUri(any(), any()) } answers {
            val path = pathOf(idOf(secondArg<Uri>().toString()))
            tree.seedDir(path.substringBeforeLast('/', "")).findFile(path.substringAfterLast('/'))
        }
    }

    @After fun tearDown() = unmockkStatic(DocumentFile::class, Uri::class, DocumentsContract::class)

    private fun address(text: String): Uri = mockk {
        every { this@mockk.toString() } returns text
        every { authority } returns text.removePrefix("content://").substringBefore('/')
    }

    private fun idOf(address: String) = URLDecoder.decode(address.substringAfter("/document/"), "UTF-8")
    private fun pathOf(id: String) = id.removePrefix("primary:Music").removePrefix("/")

    private fun put(format: String, old: String = tree.uriOf(song)) = runBlocking {
        val made = tmp.newFile().apply { writeBytes(NEW) }
        FileOrganizer(context, storagePreference, trackDao).putInPlaceOf(made, old, format, "Evanescence", "Synthesis", "Lacrymosa", 7L).also {
            assertThat(made.exists()).isFalse()
            assertThat(it.sizeBytes).isEqualTo(NEW.size.toLong())
        }.filePath
    }

    private fun assertOnlyTheOldFile() {
        assertThat(tree.written.keys).containsExactly(tree.uriOf(song))
        assertThat(tree.written[tree.uriOf(song)]).isEqualTo(OLD)
        assertThat(tree.seedDir("my own folder").listFiles().map { it.name }).containsExactly("07 lacrymosa.flac")
    }

    @Test fun `a smaller FLAC takes the old one's place and address`() {
        assertThat(put("flac")).isEqualTo(tree.uriOf(song))
        assertThat(tree.written).hasSize(1)
        assertThat(tree.written[tree.uriOf(song)]).isEqualTo(NEW)
    }

    @Test fun `an Opus file comes beside the FLAC, which stays until the row knows`() {
        assertThat(put("opus")).isEqualTo(tree.uriOf("my own folder/07 lacrymosa.opus"))
        assertThat(tree.written[tree.uriOf("my own folder/07 lacrymosa.opus")]).isEqualTo(NEW)
        assertThat(tree.written[tree.uriOf(song)]).isEqualTo(OLD)
        assertThat(tree.deleted).isEmpty()
    }

    @Test fun `a song at the top of the picked folder stays there`() {
        tree.seed("loose.flac", OLD)
        assertThat(put("opus", tree.uriOf("loose.flac"))).isEqualTo(tree.uriOf("loose.opus"))
    }

    @Test fun `a file that has the name already is never written over`() {
        tree.seed("my own folder/07 lacrymosa.opus", OTHER)
        assertThat(put("opus")).isEqualTo(tree.uriOf("my own folder/07 lacrymosa-2.opus"))
        assertThat(tree.written[tree.uriOf("my own folder/07 lacrymosa.opus")]).isEqualTo(OTHER)
    }

    @Test fun `a name another song's row records is left to it, though its file is gone`() {
        coEvery { trackDao.idsWithFilePath(tree.uriOf("my own folder/07 lacrymosa.opus")) } returns listOf(8L)
        assertThat(put("opus")).isEqualTo(tree.uriOf("my own folder/07 lacrymosa-2.opus"))
        assertThat(tree.exists("my own folder/07 lacrymosa.opus")).isFalse()
    }

    @Test fun `a full card leaves the old file and nothing else`() {
        tree.failWritesTo = { true }
        for (format in listOf("flac", "opus")) {
            assertThrows(IOException::class.java) { put(format) }
            assertOnlyTheOldFile()
        }
    }

    @Test fun `a folder that can't be told goes where a download would`() {
        val elsewhere = "content://some.cloud.provider/tree/1/document/42"
        assertThat(put("opus", elsewhere)).isEqualTo(tree.uriOf("evanescence/synthesis/lacrymosa.opus"))
        assertThat(tree.written[tree.uriOf(song)]).isEqualTo(OLD)
    }

    private companion object {
        val OLD = "old audio".toByteArray()
        val NEW = "new".toByteArray()
        val OTHER = "another song".toByteArray()
    }
}
