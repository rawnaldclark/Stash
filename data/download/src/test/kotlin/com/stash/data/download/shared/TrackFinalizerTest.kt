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

    @Test fun `a saved song is offered to be made smaller by its real extension, and trouble there loses no song`() = runTest {
        committing()
        coEvery { albumArtCache.resolveArt(any()) } returns null
        coEvery { metadataEmbedder.embedMetadataReporting(any(), any(), any(), any()) } answers {
            com.stash.data.download.files.EmbedReport(firstArg(), false)
        }
        val offered = mutableListOf<String>()
        val smaller = io.mockk.mockk<com.stash.data.download.shrink.ShrinkNewSongs> {
            coEvery { onSaved(any()) } answers { offered += firstArg<String>(); error("WorkManager is not there") }
        }
        val subject = TrackFinalizer(metadataEmbedder, fileOrganizer, audioExtractor, albumArtCache, shrinkNew = smaller)
        val saved = subject.finalizeFile(File.createTempFile("src", ".opus"), stubTrack(), AudioFormat(codec = "flac", bitrateKbps = 0)) as TrackFinalizer.FinalizeResult.Success
        assertEquals("/library/Drake/x.opus", saved.committed.filePath)
        assertEquals(listOf("opus"), offered)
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

    // ---- a download from a trusted catalog: the catalog's tags and cover in the file, the row's words for the path ----

    private val tidal = com.stash.data.download.files.CatalogFileTags(
        "tidal",
        com.stash.core.model.CatalogDetails("Song (Remastered 2011)", "Artist", "The Album", "https://catalog/cover.jpg"),
    )

    private val youTubeRow = Track(
        id = 5L, title = "Artist - Song (Official Video)", artist = "ArtistVEVO", album = "",
        albumArtUrl = "https://i.ytimg.com/vi/abc/maxresdefault.jpg",
    )

    @Test fun `a catalog download embeds and keeps the catalog's cover, not the row's video frame`() = runTest {
        val (subject, _) = keepingCovers()
        val frame = File.createTempFile("frame", ".jpg").apply { writeBytes(byteArrayOf(1)) }
        val cover = File.createTempFile("cover", ".jpg").apply { writeBytes(byteArrayOf(2)) }
        val asked = mutableListOf<String?>()
        coEvery { albumArtCache.resolveArt(any()) } answers {
            val url = firstArg<Track>().albumArtUrl
            asked += url
            if (url == "https://catalog/cover.jpg") cover else frame
        }
        var embeddedArt: File? = SENTINEL
        var tags: com.stash.data.download.files.CatalogFileTags? = null
        var tagged: Track? = null
        coEvery { metadataEmbedder.embedMetadataReporting(any(), any(), any(), any(), any()) } answers {
            tagged = secondArg()
            embeddedArt = thirdArg()
            tags = arg(4)
            com.stash.data.download.files.EmbedReport(firstArg(), false)
        }
        val filedAs = mutableListOf<String?>()
        coEvery { fileOrganizer.commitDownload(any(), any(), any(), any(), any(), any()) } answers {
            filedAs += listOf(secondArg<String>(), thirdArg<String?>(), arg<String>(3))
            FileOrganizer.CommittedTrack("/library/ArtistVEVO/x.flac", 100)
        }
        coEvery { audioExtractor.extract(any()) } returns null

        val result = subject.finalizeFile(
            File.createTempFile("src", ".flac"), youTubeRow,
            AudioFormat(codec = "flac", bitrateKbps = 0, bitsPerSample = 16, sampleRateHz = 44100),
            catalog = tidal,
        )

        // Only the catalog's cover is fetched: the video frame never reaches the file or the kept copy.
        assertEquals(listOf<String?>("https://catalog/cover.jpg"), asked)
        assertSame(cover, embeddedArt)
        assertEquals("/files/downloaded_art/art_${cover.name}", (result as TrackFinalizer.FinalizeResult.Success).keptArtPath)
        // The embedder is given the catalog's tags to write, beside the row.
        assertEquals(tidal, tags)
        assertEquals(youTubeRow, tagged)
        // The file is filed under the row's own words: its path does not move, and the row is not renamed.
        assertEquals(listOf<String?>("ArtistVEVO", null, "Artist - Song (Official Video)"), filedAs)
        frame.delete(); cover.delete()
    }

    @Test fun `a catalog cover that can't be fetched leaves the row's cover for the file`() = runTest {
        val (subject, _) = keepingCovers()
        val rowArt = File.createTempFile("row", ".jpg").apply { writeBytes(byteArrayOf(1)) }
        val asked = mutableListOf<String?>()
        coEvery { albumArtCache.resolveArt(any()) } answers {
            val url = firstArg<Track>().albumArtUrl
            asked += url
            rowArt.takeIf { url == youTubeRow.albumArtUrl }
        }
        var embeddedArt: File? = SENTINEL
        coEvery { metadataEmbedder.embedMetadataReporting(any(), any(), any(), any(), any()) } answers {
            embeddedArt = thirdArg()
            com.stash.data.download.files.EmbedReport(firstArg(), false)
        }
        committing()

        subject.finalizeFile(File.createTempFile("src", ".flac"), youTubeRow, AudioFormat(codec = "flac", bitrateKbps = 0), catalog = tidal)

        assertEquals(listOf<String?>("https://catalog/cover.jpg", youTubeRow.albumArtUrl), asked)
        assertSame(rowArt, embeddedArt)
        rowArt.delete()
    }

    @Test fun `a catalog with no cover tags the file and keeps the row's cover`() = runTest {
        val (subject, _) = keepingCovers()
        val rowArt = File.createTempFile("row", ".jpg").apply { writeBytes(byteArrayOf(1)) }
        val asked = mutableListOf<String?>()
        coEvery { albumArtCache.resolveArt(any()) } answers { asked += firstArg<Track>().albumArtUrl; rowArt }
        var tags: com.stash.data.download.files.CatalogFileTags? = null
        coEvery { metadataEmbedder.embedMetadataReporting(any(), any(), any(), any(), any()) } answers {
            tags = arg(4)
            com.stash.data.download.files.EmbedReport(firstArg(), false)
        }
        committing()
        val noCover = tidal.copy(details = tidal.details.copy(coverArtUrl = null))

        subject.finalizeFile(File.createTempFile("src", ".flac"), youTubeRow, AudioFormat(codec = "flac", bitrateKbps = 0), catalog = noCover)

        assertEquals(listOf<String?>(youTubeRow.albumArtUrl), asked)
        assertEquals(noCover, tags)
        rowArt.delete()
    }

    @Test fun `a download with no catalog is tagged from its row, as before`() = runTest {
        val (subject, _) = keepingCovers()
        var tags: com.stash.data.download.files.CatalogFileTags? = tidal
        coEvery { albumArtCache.resolveArt(any()) } returns null
        coEvery { metadataEmbedder.embedMetadataReporting(any(), any(), any(), any(), any()) } answers {
            tags = arg(4)
            com.stash.data.download.files.EmbedReport(firstArg(), false)
        }
        committing()

        subject.finalizeFile(File.createTempFile("src", ".opus"), youTubeRow, AudioFormat(codec = "opus", bitrateKbps = 0))

        assertNull(tags)
    }
}
