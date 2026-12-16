package com.stash.data.download.shared

import com.stash.core.data.audio.AudioDurationExtractor
import com.stash.core.model.Track
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.FileOrganizer
import com.stash.data.download.files.MetadataEmbedder
import com.stash.data.download.lossless.AudioFormat
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.CancellationException
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Unit tests for [TrackFinalizer]. v0.9.35 introduces art-resolution
 * through [AlbumArtCache] — these tests pin that the resolved file
 * (or null) is forwarded to [MetadataEmbedder.embedMetadataReporting].
 */
class TrackFinalizerTest {

    private val metadataEmbedder: MetadataEmbedder = mockk()
    private val fileOrganizer: FileOrganizer = mockk()
    private val audioExtractor: AudioDurationExtractor = mockk()
    private val albumArtCache: AlbumArtCache = mockk()

    private val subject = TrackFinalizer(
        metadataEmbedder = metadataEmbedder,
        fileOrganizer = fileOrganizer,
        audioExtractor = audioExtractor,
        albumArtCache = albumArtCache,
    )

    @Test fun `finalizeFile resolves art and passes it to the embedder`() = runTest {
        val art = File.createTempFile("art", ".jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        }
        var passedArt: File? = SENTINEL
        coEvery { albumArtCache.resolveArt(any()) } returns art
        coEvery { metadataEmbedder.embedMetadataReporting(any(), any(), any(), any()) } answers {
            // Capture the third arg out of band — MockK matchers on
            // nullable types are awkward; recording the call's args is
            // less brittle.
            passedArt = thirdArg()
            com.stash.data.download.files.EmbedReport(firstArg(), false)
        }
        coEvery {
            fileOrganizer.commitDownload(any(), any(), any(), any(), any(), any())
        } returns FileOrganizer.CommittedTrack("/library/Drake/x.flac", 100)
        coEvery { audioExtractor.extract(any()) } returns null

        val result = subject.finalizeFile(
            sourceFile = File.createTempFile("src", ".flac"),
            track = stubTrack(),
            format = AudioFormat(codec = "flac", bitrateKbps = 0, bitsPerSample = 16, sampleRateHz = 44100),
        )

        coVerify { metadataEmbedder.embedMetadataReporting(any(), any(), any(), any()) }
        assertSame(art, passedArt)
        assertTrue(result is TrackFinalizer.FinalizeResult.Success)
        art.delete()
    }

    @Test fun `finalizeFile proceeds when art resolve returns null`() = runTest {
        var passedArt: File? = SENTINEL
        var embedderCalled = false
        coEvery { albumArtCache.resolveArt(any()) } returns null
        coEvery { metadataEmbedder.embedMetadataReporting(any(), any(), any(), any()) } answers {
            embedderCalled = true
            passedArt = thirdArg()
            com.stash.data.download.files.EmbedReport(firstArg(), false)
        }
        coEvery {
            fileOrganizer.commitDownload(any(), any(), any(), any(), any(), any())
        } returns FileOrganizer.CommittedTrack("/library/Drake/x.flac", 100)
        coEvery { audioExtractor.extract(any()) } returns null

        val result = subject.finalizeFile(
            sourceFile = File.createTempFile("src", ".flac"),
            track = stubTrack(),
            format = AudioFormat(codec = "flac", bitrateKbps = 0, bitsPerSample = 16, sampleRateHz = 44100),
        )

        assertTrue("embedder must be invoked even when art is null", embedderCalled)
        assertNull(passedArt)
        assertTrue(result is TrackFinalizer.FinalizeResult.Success)
    }

    @Test fun `finalizeFile propagates cancellation from commit`() = runTest {
        coEvery {
            fileOrganizer.commitDownload(any(), any(), any(), any(), any(), any())
        } throws CancellationException("cancelled")

        var cancellationPropagated = false
        try {
            subject.finalizeFile(
                sourceFile = File.createTempFile("src", ".opus"),
                track = stubTrack(),
                format = AudioFormat(codec = "opus", bitrateKbps = 128),
                embedMetadata = false,
            )
        } catch (_: CancellationException) {
            cancellationPropagated = true
        }

        assertTrue("cancellation must propagate", cancellationPropagated)
    }

    @Test fun `the format reaches the library in lower case`() = runTest {
        val formats = mutableListOf<String>()
        coEvery {
            fileOrganizer.commitDownload(any(), any(), any(), any(), capture(formats), any())
        } returns FileOrganizer.CommittedTrack("/library/Drake/x.flac", 100)
        coEvery { audioExtractor.extract(any()) } returns null

        listOf(
            AudioFormat(codec = "FLAC", bitrateKbps = 0),
            AudioFormat(codec = "aac", bitrateKbps = 256, fileExtension = "M4A"),
            AudioFormat(codec = "Opus", bitrateKbps = 128, fileExtension = ""),
        ).forEach { format ->
            val result = subject.finalizeFile(
                sourceFile = File.createTempFile("src", ".bin"),
                track = stubTrack(),
                format = format,
                embedMetadata = false,
            )
            assertTrue("expected Success, got $result", result is TrackFinalizer.FinalizeResult.Success)
        }

        assertEquals(listOf("flac", "m4a", "opus"), formats)
    }

    private fun stubTrack(): Track = Track(
        id = 1L,
        title = "Title",
        artist = "Drake",
        album = "Album",
        albumArtUrl = "https://i.scdn.co/image/abc",
    )

    private companion object {
        // Sentinel so we can distinguish "third arg captured as null" from
        // "test never updated the variable" — the test fails fast either way.
        private val SENTINEL: File = File("__never_captured__")
    }

    @Test fun `a song saved busy without a library row is owed by its file's path, one with a row is not`() = runTest {
        val store = com.stash.data.download.files.OwedTagLookups(
            com.stash.data.download.lossless.tidal.MemoryPreferencesStore(),
        )
        val withOwed = TrackFinalizer(metadataEmbedder, fileOrganizer, audioExtractor, albumArtCache, store)
        coEvery { albumArtCache.resolveArt(any()) } returns null
        coEvery {
            fileOrganizer.commitDownload(any(), any(), any(), any(), any(), any())
        } returns FileOrganizer.CommittedTrack("/library/Drake/x.opus", 100)
        coEvery { audioExtractor.extract(any()) } returns null
        coEvery { metadataEmbedder.embedMetadataReporting(any(), any(), any(), any()) } answers {
            com.stash.data.download.files.EmbedReport(firstArg(), true)
        }

        withOwed.finalizeFile(File.createTempFile("src", ".opus"), stubTrack().copy(id = 0), AudioFormat(codec = "opus", bitrateKbps = 0))
        assertEquals(listOf("path:/library/Drake/x.opus"), store.entries())

        withOwed.finalizeFile(File.createTempFile("src", ".opus"), stubTrack().copy(id = 9), AudioFormat(codec = "opus", bitrateKbps = 0))
        assertEquals(1, store.entries().size)
    }

    // ---- what the caller records: the tag pass's result, the cover kept on the phone ----

    private fun keepingCovers(): Pair<TrackFinalizer, com.stash.data.download.files.DownloadedArtRecorder> {
        val recorder = mockk<com.stash.data.download.files.DownloadedArtRecorder>()
        coEvery { recorder.keep(any()) } answers { firstArg<File?>()?.let { "/files/downloaded_art/art_${it.name}" } }
        return TrackFinalizer(metadataEmbedder, fileOrganizer, audioExtractor, albumArtCache, artRecorder = recorder) to recorder
    }

    private fun committing() {
        coEvery {
            fileOrganizer.commitDownload(any(), any(), any(), any(), any(), any())
        } returns FileOrganizer.CommittedTrack("/library/Drake/x.opus", 100)
        coEvery { audioExtractor.extract(any()) } returns null
    }

    @Test fun `the embedded cover is kept and handed back, with the tag pass marked done`() = runTest {
        val (subject, recorder) = keepingCovers()
        val art = File.createTempFile("art", ".jpg")
        coEvery { albumArtCache.resolveArt(any()) } returns art
        coEvery { metadataEmbedder.embedMetadataReporting(any(), any(), any(), any()) } answers {
            com.stash.data.download.files.EmbedReport(firstArg(), false)
        }
        committing()

        val result = subject.finalizeFile(File.createTempFile("src", ".opus"), stubTrack(), AudioFormat(codec = "opus", bitrateKbps = 0))

        result as TrackFinalizer.FinalizeResult.Success
        assertTrue(result.tagged)
        assertEquals("/files/downloaded_art/art_${art.name}", result.keptArtPath)
        coVerify(exactly = 1) { recorder.keep(art) }
        art.delete()
    }

    @Test fun `a failed tag pass still saves the song and keeps its cover, marked not done`() = runTest {
        val (subject, _) = keepingCovers()
        val art = File.createTempFile("art", ".jpg")
        coEvery { albumArtCache.resolveArt(any()) } returns art
        coEvery { metadataEmbedder.embedMetadataReporting(any(), any(), any(), any()) } throws java.io.IOException("ffmpeg exited 1")
        committing()

        val result = subject.finalizeFile(File.createTempFile("src", ".opus"), stubTrack(), AudioFormat(codec = "opus", bitrateKbps = 0))

        result as TrackFinalizer.FinalizeResult.Success
        assertEquals(false, result.tagged)
        assertEquals("/files/downloaded_art/art_${art.name}", result.keptArtPath)
        art.delete()
    }

    @Test fun `the cover address the caller hands in is the one fetched`() = runTest {
        val (subject, _) = keepingCovers()
        var asked: Track? = null
        coEvery { albumArtCache.resolveArt(any()) } answers { asked = firstArg(); null }
        coEvery { metadataEmbedder.embedMetadataReporting(any(), any(), any(), any()) } answers {
            com.stash.data.download.files.EmbedReport(firstArg(), false)
        }
        committing()

        val result = subject.finalizeFile(
            File.createTempFile("src", ".opus"),
            stubTrack().copy(albumArtUrl = "https://catalog/cover.jpg"),
            AudioFormat(codec = "opus", bitrateKbps = 0),
        )

        assertEquals("https://catalog/cover.jpg", asked?.albumArtUrl)
        assertNull("no cover: nothing kept", (result as TrackFinalizer.FinalizeResult.Success).keptArtPath)
    }
}
