package com.stash.data.download.files

import androidx.test.core.app.ApplicationProvider
import com.stash.core.common.AppVersionProvider
import com.stash.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

/**
 * A download cancelled while its catalogue lookup is waiting must leave nothing beside the song:
 * the Opus cover's `_picmeta.ffmetadata` sidecar used to be written before the lookup, outside
 * the try/finally that deletes it.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class MetadataEmbedderCancelTest {
    private val dir = Files.createTempDirectory("embedder-cancel").toFile()
    private val version = object : AppVersionProvider {
        override val versionName = "test"
        override val versionCode = 1
    }
    private val track = Track(id = 1, title = "Nude", artist = "Radiohead")

    @After fun cleanup() {
        dir.deleteRecursively()
    }

    /** A cover big enough that its base64 passes the inline limit, so the sidecar is wanted. */
    private fun bigCover() = File(dir, "cover.jpg").apply { writeBytes(ByteArray(120 * 1024) { 1 }) }

    private fun audio() = File(dir, "song.opus").apply { writeText("original") }

    private fun sidecars() = dir.listFiles().orEmpty().filter { it.name.endsWith("_picmeta.ffmetadata") }

    private fun embedder(source: ExtraTagSource) =
        MetadataEmbedder(ApplicationProvider.getApplicationContext(), version, source).apply {
            readExisting = { ExistingTags() }
        }

    @Test
    fun `a download cancelled during the lookup leaves no sidecar behind`() = runTest {
        val waiting = CompletableDeferred<Unit>()
        var sidecarsAtLookup = -1
        val source = object : ExtraTagSource {
            override suspend fun lookUp(track: Track): ExtraTags? {
                sidecarsAtLookup = sidecars().size
                waiting.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val song = audio()
        val cover = bigCover()
        val job = launch { runCatching { embedder(source).embedMetadata(song, track, cover) } }
        waiting.await()
        job.cancel(CancellationException("download cancelled"))
        job.join()
        advanceUntilIdle()

        assertTrue("the lookup ran", sidecarsAtLookup >= 0)
        assertTrue("nothing is written before the lookup", sidecarsAtLookup == 0)
        assertFalse("no sidecar is left", sidecars().isNotEmpty())
        assertTrue("the song is untouched", song.readText() == "original")
    }

    @Test
    fun `a failed tag pass removes its sidecar`() = runTest {
        // No ffmpeg binary on the test device: the pass fails after the sidecar was written.
        val song = audio()
        val cover = bigCover()
        runCatching { embedder(ExtraTagSource.None).embedMetadata(song, track, cover) }

        assertFalse("no sidecar is left", sidecars().isNotEmpty())
    }
}
