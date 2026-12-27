package com.stash.data.download.files

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.common.AppVersionProvider
import com.stash.core.data.library.FileWords
import com.stash.core.data.library.SongEdit
import com.stash.core.data.library.SongEdits
import com.stash.core.model.CatalogDetails
import com.stash.core.model.Track
import com.stash.data.download.lossless.tidal.MemoryPreferencesStore
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException

/** A download, or a later tag pass, of a song the listener edited. ffmpeg here is a script that notes what it was asked. */
@RunWith(RobolectricTestRunner::class)
class MetadataEmbedderEditedSongTest {
    @get:Rule val tmp = TemporaryFolder()

    private val version = object : AppVersionProvider {
        override val versionName = "test"
        override val versionCode = 1
    }
    private val edits = SongEdits(MemoryPreferencesStore())
    private val row = Track(id = 7, title = "Porch song", artist = "Grandpa", album = "", albumArtist = "Grandpa")
    private val edit = SongEdit("Paper Lanterns", "Mira", "Night", "Mira", cover = "/kept/mine.jpg", inFile = true)
    private var asked = 0
    private lateinit var embedder: MetadataEmbedder
    private lateinit var log: File

    @Before fun setUp() {
        assumeTrue("a POSIX shell to stand in for ffmpeg", File("/bin/sh").canExecute())
        log = File(tmp.root, "args.txt")
        embedder = MetadataEmbedder(ApplicationProvider.getApplicationContext<Context>(), version, songEdits = edits).apply {
            ffmpegBinary = { ffmpeg("cp \"\$2\" \"\$out\"") }
            scheduleEdits = { asked++ }
        }
    }

    /** Its last argument is the output file. */
    private fun ffmpeg(then: String): File = File(tmp.root, "ffmpeg").apply {
        writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\" > ${log.path}\nfor out; do :; done\n$then\n")
        setExecutable(true)
    }

    private fun songFile() = tmp.newFile("song.m4a").apply { writeText("audio") }

    /** The names the pass wrote. */
    private fun names() = log.readLines().filter { it.substringBefore('=') in setOf("title", "artist", "album", "album_artist") }

    @Test fun `a new download is tagged as if the song weren't edited, and owed the listener's names`() = runTest {
        edits.put(7, edit)
        embedder.embedMetadata(songFile(), row, tmp.newFile("cover.jpg").apply { writeText("mine") })
        assertThat(names()).containsExactly("title=Paper Lanterns", "artist=Mira", "album=Night", "album_artist=Mira")
        assertThat(edits.owedFiles()).containsExactly(7L, false)
        assertThat(edits.of(7)?.coverInFile).isTrue()
        assertThat(asked).isEqualTo(1)

        // From a catalog: its names, as for any song.
        embedder.embedMetadataReporting(File(tmp.root, "song.m4a"), row, catalog = CatalogFileTags("tidal", CatalogDetails("Paper Lanterns", "Mira Okafor", "Night Market")))
        assertThat(names()).containsAtLeast("title=Paper Lanterns", "artist=Mira Okafor", "album=Night Market")
        assertThat(edits.of(7)?.coverInFile).isFalse()
    }

    @Test fun `a download that couldn't be tagged is owed them all the same`() = runTest {
        edits.put(7, edit)
        embedder.ffmpegBinary = { ffmpeg("exit 1") }
        assertThat(runCatching { embedder.embedMetadata(songFile(), row, null) }.exceptionOrNull()).isInstanceOf(IOException::class.java)
        assertThat(edits.owedFiles()).containsExactly(7L, false)
        assertThat(edits.of(7)?.coverInFile).isFalse()
    }

    @Test fun `a later pass leaves the names and the cover the file has`() = runTest {
        edits.put(7, edit.copy(fileWords = FileWords("Paper Lanterns"), written = FileWords("Porch song")))
        embedder.embedMetadata(songFile(), row, tmp.newFile("cover.jpg").apply { writeText("mine") }, patient = true)
        assertThat(names()).isEmpty()
        assertThat(log.readLines()).doesNotContain(File(tmp.root, "cover.jpg").path)
        assertThat(edits.owedFiles()).isEmpty()
        assertThat(asked).isEqualTo(0)
    }

    @Test fun `any other song is tagged from its row, and owed nothing`() = runTest {
        embedder.embedMetadata(songFile(), row.copy(id = 8), null)
        assertThat(names()).containsExactly("title=Porch song", "artist=Grandpa", "album_artist=Grandpa")
        assertThat(edits.owedFiles()).isEmpty()
        assertThat(asked).isEqualTo(0)
    }
}
