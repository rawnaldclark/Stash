package com.stash.data.download.files

import android.content.Context
import android.content.pm.ApplicationInfo
import com.stash.core.common.AppVersionProvider
import com.stash.core.model.Track
import com.stash.data.download.lossless.tidal.MemoryPreferencesStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * A song saved while the catalogue is too busy to ask is marked as owed a lookup (and the pass asked for);
 * a song the catalogue had nothing for, or one the pass itself tags, is not. There is no ffmpeg in these runs,
 * so every tag pass fails after the lookup: the debt is recorded before that, as it must be.
 */
class MetadataEmbedderOwedTest {
    private val root = Files.createTempDirectory("embedder-owed").toFile()
    private val context: Context = mockk()
    private val version = object : AppVersionProvider {
        override val versionName = "test"
        override val versionCode = 1
    }
    private val owed = OwedTagLookups(MemoryPreferencesStore())
    private var scheduled = 0

    init {
        every { context.applicationInfo } returns ApplicationInfo().apply { nativeLibraryDir = File(root, "native").absolutePath }
        every { context.noBackupFilesDir } returns File(root, "no-backup")
    }

    @After fun cleanup() {
        root.deleteRecursively()
    }

    private fun source(answer: CatalogueAnswer) = object : ExtraTagSource {
        override suspend fun lookUp(track: Track): ExtraTags? = (answer as? CatalogueAnswer.Found)?.tags
        override suspend fun ask(track: Track, patient: Boolean) = answer
    }

    private fun embedder(answer: CatalogueAnswer) =
        MetadataEmbedder(context, version, source(answer), owed).apply {
            readExisting = { ExistingTags() }
            scheduleOwedPass = { scheduled++ }
        }

    private suspend fun tag(embedder: MetadataEmbedder, id: Long = 7, patient: Boolean = false) {
        val audio = File(root, "song$id.opus").apply { writeText("original") }
        runCatching { embedder.embedMetadata(audio, Track(id = id, title = "Nude", artist = "Radiohead"), null, patient) }
    }

    @Test fun `a song saved while the catalogue was busy is owed a lookup and the pass is asked for`() = runTest {
        tag(embedder(CatalogueAnswer.Busy))

        assertEquals(listOf(7L), owed.ids())
        assertEquals(1, scheduled)
    }

    @Test fun `a song the catalogue had nothing for, or answered, is not owed`() = runTest {
        tag(embedder(CatalogueAnswer.NoMatch))
        tag(embedder(CatalogueAnswer.Found(ExtraTags(album = "In Rainbows"))))

        assertTrue(owed.isEmpty())
        assertEquals(0, scheduled)
    }

    @Test fun `the pass itself never makes a debt, nor does a song without a row`() = runTest {
        tag(embedder(CatalogueAnswer.Busy), patient = true)
        tag(embedder(CatalogueAnswer.Busy), id = 0)

        assertTrue(owed.isEmpty())
        assertEquals(0, scheduled)
    }

    @Test fun `a song already fully tagged is not looked up and not owed`() = runTest {
        val e = embedder(CatalogueAnswer.Busy).apply {
            readExisting = { ExistingTags(album = "A", hasGenre = true, hasYear = true, hasTrackNumber = true) }
        }
        tag(e)

        assertTrue(owed.isEmpty())
    }

    @Test fun `owed songs are kept once, survive a second add, and come out in order`() = runTest {
        owed.add(9)
        owed.add(3)
        owed.add(9)
        assertEquals(listOf(3L, 9L), owed.ids())
        owed.remove(3)
        owed.remove(9)
        assertTrue(owed.isEmpty())
    }

    @Test fun `the song's own length, not the library's, is what the catalogue is asked about`() = runTest {
        var asked: Long = -1
        val spy = object : ExtraTagSource {
            override suspend fun lookUp(track: Track): ExtraTags? = null
            override suspend fun ask(track: Track, patient: Boolean): CatalogueAnswer {
                asked = track.durationMs
                return CatalogueAnswer.NoMatch
            }
        }
        val e = MetadataEmbedder(context, version, spy, owed).apply {
            readExisting = { ExistingTags(durationMs = 309_000) }
        }
        val audio = File(root, "dur.opus").apply { writeText("original") }
        runCatching { e.embedMetadata(audio, Track(id = 3, title = "Nude", artist = "Radiohead", durationMs = 283_000)) }

        assertEquals(309_000L, asked)
    }

    @Test fun `the pass leaves a file alone when the catalogue still cannot answer`() = runTest {
        val audio = File(root, "patient.opus").apply { writeText("original") }

        val report = embedder(CatalogueAnswer.Busy)
            .embedMetadataReporting(audio, Track(id = 7, title = "Nude", artist = "Radiohead"), null, patient = true)

        assertTrue(report.lookupBusy)
        assertEquals("original", audio.readText())
        assertTrue(owed.isEmpty())
    }
}
