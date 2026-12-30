package com.stash.data.download.files

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.stash.core.common.AppVersionProvider
import com.stash.core.model.Track
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * The tag arguments through a REAL ffmpeg (skipped where there is no ffmpeg and ffprobe on the PATH, which
 * includes CI's runner as of Dec 2026: its reports list these tests as skipped).
 *
 * What it guards: a YouTube file carries `GENRE=Music` and `DATE=20160406` (yt-dlp's), and the catalogue's genre and
 * year must REPLACE them, leaving one genre and one date, with the other tags (and the cover) kept. For Opus that only
 * works with the tags on the audio stream: container-level `-metadata` is ignored when the stream already has
 * Vorbis comments. The app bundles ffmpeg 7.0.1; this was checked on 7.0.1 and 8.1 by hand as well.
 *
 * The end-to-end cases run the embedder itself (its own cover handling, its sidecar) against the PATH's ffmpeg:
 * an Opus or Ogg file's cover must survive a re-tag that has no cover to give.
 */
@RunWith(RobolectricTestRunner::class)
class MetadataEmbedderRealFfmpegTest {
    private val dir = Files.createTempDirectory("real-ffmpeg").toFile()
    private val version = object : AppVersionProvider {
        override val versionName = "test"
        override val versionCode = 1
    }
    private val track = Track(id = 1, title = "Idioteque", artist = "Radiohead", album = "")
    private val found = ExtraTags(album = "Kid A", year = 2000, trackNumber = 8, genre = "Alternative")

    @Before fun requireFfmpeg() {
        assumeTrue("no ffmpeg/ffprobe on the PATH", runs("ffmpeg") && runs("ffprobe"))
    }

    @After fun cleanup() {
        dir.deleteRecursively()
    }

    private fun runs(tool: String): Boolean = try {
        val p = ProcessBuilder(tool, "-version").redirectErrorStream(true).start()
        p.inputStream.readBytes()
        p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0
    } catch (e: Exception) {
        false
    }

    private fun run(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue("timed out: ${cmd.toList()}", p.waitFor(60, TimeUnit.SECONDS))
        assertEquals("${cmd.toList()}\n$out", 0, p.exitValue())
        return out
    }

    /** A 1 s file with yt-dlp's tags and one the embedder never touches ([COMMENT]). */
    private fun source(ext: String, codec: String): File {
        val f = File(dir, "src.$ext")
        val tags = listOf("GENRE=Music", "DATE=20160406", "TITLE=Old title", "ARTIST=Old artist", "COMMENT=keepme")
        val cmd = mutableListOf("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=1", "-c:a", codec)
        tags.forEach { cmd += listOf("-metadata", it) }
        cmd += f.absolutePath
        run(*cmd.toTypedArray())
        return f
    }

    private fun jpeg(): File = File(dir, "cover.jpg").also {
        run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "color=c=red:s=64x64:d=1", "-frames:v", "1", it.absolutePath)
    }

    private fun tag(src: File, out: File, art: File? = null, sidecar: File? = null) {
        val args = MetadataEmbedder.buildFfmpegArgs(
            audioFile = src, outputFile = out, track = track, albumArtFile = art, appVersion = version,
            opusPictureMetadataFile = sidecar, extraTags = found,
        )
        run(*(listOf("ffmpeg", "-v", "error") + args).toTypedArray())
    }

    /** Every tag of the file's first audio stream and its container, key lowercased, in order. */
    private fun tags(f: File): List<Pair<String, String>> =
        run("ffprobe", "-v", "error", "-select_streams", "a:0", "-show_entries", "format_tags:stream_tags", "-of", "default=nw=1", f.absolutePath)
            .lines().filter { it.startsWith("TAG:") }
            .map { it.removePrefix("TAG:").substringBefore('=').lowercase() to it.substringAfter('=') }

    private fun videoStreams(f: File): Int =
        run("ffprobe", "-v", "error", "-select_streams", "v", "-show_entries", "stream=codec_type", "-of", "csv=p=0", f.absolutePath)
            .lines().count { it.contains("video") }

    private fun assertReplaced(all: List<Pair<String, String>>) {
        for ((key, value) in listOf("genre" to "Alternative", "date" to "2000", "title" to "Idioteque", "artist" to "Radiohead")) {
            assertEquals("one $key, the new one, in $all", listOf(value), all.filter { it.first == key }.map { it.second })
        }
        assertFalse("the old genre is gone: $all", all.any { it.second == "Music" })
        assertFalse("the old date is gone: $all", all.any { it.second == "20160406" })
        assertEquals("a tag we do not write is kept: $all", listOf("keepme"), all.filter { it.first == "comment" }.map { it.second })
    }

    @Test fun `an Opus file with GENRE=Music and DATE=20160406 gets the catalogue's genre and year, once`() {
        val out = File(dir, "out.opus")
        tag(source("opus", "libopus"), out)
        val all = tags(out)
        assertReplaced(all)
        assertEquals(listOf("Kid A"), all.filter { it.first == "album" }.map { it.second })
        assertEquals(listOf("8"), all.filter { it.first == "track" || it.first == "tracknumber" }.map { it.second })
    }

    @Test fun `an Opus file with a small cover keeps the cover and the other tags`() {
        val out = File(dir, "cover.opus")
        tag(source("opus", "libopus"), out, art = jpeg())
        assertReplaced(tags(out))
        assertEquals("the cover is in the file", 1, videoStreams(out))
    }

    @Test fun `an Opus file with a big cover in the sidecar keeps the cover and the other tags`() {
        val block = FlacPictureBlock.build(jpeg().readBytes())
        val sidecar = File(dir, "pic.ffmetadata").apply {
            writeText(";FFMETADATA1\nMETADATA_BLOCK_PICTURE=${Base64.encodeToString(block, Base64.NO_WRAP)}\n")
        }
        val out = File(dir, "sidecar.opus")
        tag(source("opus", "libopus"), out, art = jpeg(), sidecar = sidecar)
        assertReplaced(tags(out))
        assertEquals("the cover is in the file", 1, videoStreams(out))
    }

    @Test fun `an MP3 with genre Music and a upload date is replaced the same way`() {
        val out = File(dir, "out.mp3")
        tag(source("mp3", "libmp3lame"), out)
        assertReplaced(tags(out))
    }

    @Test fun `an M4A with genre Music and an upload date is replaced the same way`() {
        val out = File(dir, "out.m4a")
        tag(source("m4a", "aac"), out)
        assertReplaced(tags(out))
    }

    @Test fun `a FLAC with GENRE=Music and DATE=20160406 is replaced the same way`() {
        val out = File(dir, "out.flac")
        tag(source("flac", "flac"), out)
        assertReplaced(tags(out))
    }

    @Test fun `an Ogg Vorbis file is replaced the same way`() {
        val out = File(dir, "out.ogg")
        tag(source("ogg", "libvorbis"), out)
        assertReplaced(tags(out))
    }

    // ---- end to end through the embedder (its own file handling, the PATH's ffmpeg) ----

    /** [tool] on the PATH as a file the embedder can run, or null. */
    private fun onPath(tool: String): File? = System.getenv("PATH").orEmpty().split(File.pathSeparator)
        .filter { it.isNotBlank() }
        .flatMap { listOf(File(it, tool), File(it, "$tool.exe")) }
        .firstOrNull { it.isFile && it.canExecute() }

    private fun embedder() = MetadataEmbedder(ApplicationProvider.getApplicationContext<Context>(), version).apply {
        ffmpegBinary = { onPath("ffmpeg") }
    }

    /** The cover in [f] as ffmpeg reads it back (an Ogg file's METADATA_BLOCK_PICTURE included), or null. */
    private fun coverOf(f: File): ByteArray? {
        if (videoStreams(f) == 0) return null
        val out = File(dir, "cover-of-${f.name}.jpg")
        run("ffmpeg", "-v", "error", "-y", "-i", f.absolutePath, "-map", "0:v:0", "-c", "copy", "-f", "image2", out.absolutePath)
        return out.readBytes()
    }

    /** A 1200px noise JPEG, about 1 MB: its picture block goes through the sidecar file, not argv (#118). */
    private fun bigJpeg(): File = File(dir, "big.jpg").also {
        run(
            "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "nullsrc=s=1200x1200,geq=random(1)*255:128:128",
            "-frames:v", "1", "-q:v", "2", it.absolutePath,
        )
    }

    /** What yt-dlp leaves: a tagged `.webm` (its --embed-metadata tags), remuxed to `.opus` the way the app does. */
    private fun ytDlpShapedOpus(): File {
        val webm = File(dir, "dl_1_abcd.webm")
        val tags = listOf(
            "title=Idioteque (Official Video)", "artist=RadioheadVEVO", "date=20160406", "genre=Music",
            "purl=https://www.youtube.com/watch?v=abcdefghijk", "comment=https://www.youtube.com/watch?v=abcdefghijk",
            "description=" + "Long video description. ".repeat(40),
        )
        val cmd = mutableListOf("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-c:a", "libopus")
        tags.forEach { cmd += listOf("-metadata", it) }
        cmd += webm.absolutePath
        run(*cmd.toTypedArray())
        val opus = WebmAudioRemuxer.opusTarget(webm)
        run(*(listOf("ffmpeg", "-v", "error") + WebmAudioRemuxer.buildRemuxArgs(webm, opus)).toTypedArray())
        return opus
    }

    @Test fun `re-tagging an Opus file that has a cover, with no new cover, keeps the cover`() = runBlocking {
        val embedder = embedder()
        val file = source("opus", "libopus")
        val art = jpeg()
        embedder.embedMetadata(file, track, art)
        assertTrue("the first tag pass puts the cover in", coverOf(file)?.contentEquals(art.readBytes()) == true)

        // A later re-tag that has no cover to give (MetadataBackfillWorker, TagLookupPass when the art can't be had).
        embedder.embedMetadata(file, track.copy(title = "Idioteque (re-tagged)"), null)

        assertTrue("the re-tag kept the cover, byte for byte", coverOf(file)?.contentEquals(art.readBytes()) == true)
        assertEquals(listOf("Idioteque (re-tagged)"), tags(file).filter { it.first == "title" }.map { it.second })
    }

    @Test fun `a yt-dlp Opus with a big cover keeps it through a re-tag with no cover`() = runBlocking {
        val embedder = embedder()
        val file = ytDlpShapedOpus()
        val art = bigJpeg()
        assertTrue("a big cover: its picture block is past the inline limit", art.length() * 4 / 3 > MetadataEmbedder.MAX_INLINE_PICTURE_BASE64_BYTES)
        embedder.embedMetadata(file, track, art)
        assertTrue("the download's tag pass puts the big cover in", coverOf(file)?.contentEquals(art.readBytes()) == true)

        embedder.embedMetadata(file, track, null)

        assertTrue("the re-tag kept the big cover, byte for byte", coverOf(file)?.contentEquals(art.readBytes()) == true)
        assertEquals(listOf("Idioteque"), tags(file).filter { it.first == "title" }.map { it.second })
    }

    @Test fun `re-tagging an Ogg Vorbis file with no new cover keeps its cover`() = runBlocking {
        val embedder = embedder()
        val file = source("ogg", "libvorbis")
        val art = jpeg()
        embedder.embedMetadata(file, track, art)

        embedder.embedMetadata(file, track.copy(title = "Again"), null)

        assertTrue(coverOf(file)?.contentEquals(art.readBytes()) == true)
        assertEquals(listOf("Again"), tags(file).filter { it.first == "title" }.map { it.second })
        val cache = ApplicationProvider.getApplicationContext<Context>().cacheDir
        assertTrue("no picture file left behind", cache.listFiles().orEmpty().none { it.name.startsWith("owncover_") })
        assertTrue("nothing left beside the song", dir.listFiles()!!.none { it.name.contains("owncover") })
    }

    @Test fun `a re-tag with a new cover writes the new one`() = runBlocking {
        val embedder = embedder()
        val file = source("opus", "libopus")
        embedder.embedMetadata(file, track, jpeg())
        val newer = bigJpeg()

        embedder.embedMetadata(file, track, newer)

        assertTrue(coverOf(file)?.contentEquals(newer.readBytes()) == true)
    }

    @Test fun `a webm left by a failed remux gets the catalogue's tags, its old ones replaced`() = runBlocking {
        val embedder = embedder()
        val webm = File(dir, "dl_2_abcd.webm")
        run(
            "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-c:a", "libopus",
            "-metadata", "title=Idioteque (Official Video)", "-metadata", "artist=RadioheadVEVO", "-metadata", "genre=Music",
            webm.absolutePath,
        )

        // With a cover to give: a webm takes none, and the pass no longer fails over it.
        embedder.embedMetadata(webm, track, jpeg())

        val all = tags(webm)
        assertEquals("$all", listOf("Idioteque"), all.filter { it.first == "title" }.map { it.second })
        assertEquals("$all", listOf("Radiohead"), all.filter { it.first == "artist" }.map { it.second })
        assertEquals(0, videoStreams(webm))
    }

    // ---- a download from a trusted catalog: the catalog's tags and the mark, through the real ffmpeg ----

    private val youTubeRow = Track(id = 0, title = "Radiohead - Idioteque (Official Video)", artist = "RadioheadVEVO", album = "")
    private val tidal = CatalogFileTags("tidal", com.stash.core.model.CatalogDetails("Idioteque", "Radiohead", "Kid A"))

    private fun List<Pair<String, String>>.of(key: String) = filter { it.first == key }.map { it.second }

    @Test fun `a FLAC from a catalog carries the catalog's tags, its cover and the mark, and the mark reads back`() = runBlocking {
        val file = source("flac", "flac")
        val art = jpeg()

        embedder().embedMetadataReporting(file, youTubeRow, art, catalog = tidal)

        val all = tags(file)
        assertEquals("$all", listOf("Idioteque"), all.of("title"))
        assertEquals("$all", listOf("Radiohead"), all.of("artist"))
        assertEquals("$all", listOf("Kid A"), all.of("album"))
        assertEquals("$all", listOf("tidal"), all.of("stash_catalog"))
        assertFalse("none of the row's words are in the file: $all", all.any { "Official Video" in it.second || "VEVO" in it.second })
        assertTrue("the cover is in the file", coverOf(file)?.contentEquals(art.readBytes()) == true)
        // The app's own reader finds the mark in what ffmpeg wrote, with the picture block in the file.
        assertEquals(tidal, FlacCatalogTagReader.read(file))
    }

    @Test fun `a later tag pass over a marked FLAC keeps the catalog's tags and the mark`() = runBlocking {
        val embedder = embedder()
        val file = source("flac", "flac")
        val art = jpeg()
        embedder.embedMetadataReporting(file, youTubeRow, art, catalog = tidal)

        // The background re-tag and an owed catalogue lookup tag from the row, with no catalog in hand.
        embedder.embedMetadata(file, youTubeRow.copy(title = "The row's words, changed since"), null)

        val all = tags(file)
        assertEquals("$all", listOf("Idioteque"), all.of("title"))
        assertEquals("$all", listOf("Radiohead"), all.of("artist"))
        assertEquals("$all", listOf("tidal"), all.of("stash_catalog"))
        assertEquals(tidal, FlacCatalogTagReader.read(file))
        assertTrue("the cover stays", coverOf(file)?.contentEquals(art.readBytes()) == true)
    }

    // ---- a song the listener edited (Edit details) ----

    @Test fun `an edit writes only what it changed, in every kind of file, and the names come back`() = runBlocking {
        val embedder = embedder()
        val codecs = mapOf("opus" to "libopus", "ogg" to "libvorbis", "mp3" to "libmp3lame", "m4a" to "aac", "flac" to "flac")
        for ((ext, codec) in codecs) {
            val file = source(ext, codec)
            embedder.embedMetadata(file, track.copy(album = "Kid A", albumArtist = "Radiohead"), jpeg())
            val own = embedder.readWords(file)
            assertEquals(ext, com.stash.core.data.library.FileWords("Idioteque", "Radiohead", "Kid A", "Radiohead"), own)
            val before = tags(file)
            val cover = coverOf(file)

            embedder.changeWords(file, track, WordChange(title = "Porch = song; #1", album = ""), null)
            assertEquals(ext, own.copy(title = "Porch = song; #1", album = ""), embedder.readWords(file))
            assertTrue("$ext keeps its cover", coverOf(file).contentEquals(cover))

            embedder.changeWords(file, track, WordChange.between(embedder.readWords(file), own), null)
            assertEquals("$ext has every tag it had", before.toSet(), tags(file).toSet())
        }
    }

    @Test fun `a new cover alone leaves the file's names`() = runBlocking {
        val embedder = embedder()
        val file = source("flac", "flac")
        embedder.embedMetadataReporting(file, youTubeRow, jpeg(), catalog = tidal)
        val before = tags(file)
        val newer = bigJpeg()

        embedder.changeWords(file, youTubeRow, WordChange.NONE, newer)

        assertTrue(coverOf(file).contentEquals(newer.readBytes()))
        assertEquals(before.toSet(), tags(file).toSet())
    }

    @Test fun `a FLAC tagged from its row carries no mark`() = runBlocking {
        val file = source("flac", "flac")

        embedder().embedMetadata(file, track, null)

        assertEquals(emptyList<String>(), tags(file).of("stash_catalog"))
        assertEquals(null, FlacCatalogTagReader.read(file))
    }

    @Test fun `an M4A from a catalog (Tidal's AAC) gets the catalog's tags, and no mark`() = runBlocking {
        val file = source("m4a", "aac")

        embedder().embedMetadataReporting(file, youTubeRow, null, catalog = tidal)

        val all = tags(file)
        assertEquals("$all", listOf("Idioteque"), all.of("title"))
        assertEquals("$all", listOf("Radiohead"), all.of("artist"))
        assertEquals("$all", listOf("Kid A"), all.of("album"))
        assertEquals("$all", emptyList<String>(), all.of("stash_catalog"))
    }
}
