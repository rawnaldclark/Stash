package com.stash.data.download.files

import android.util.Base64
import com.stash.core.common.AppVersionProvider
import com.stash.core.model.Track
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
 * The tag arguments through a REAL ffmpeg (skipped where there is none on the PATH; CI installs one).
 *
 * What it guards: a YouTube file carries `GENRE=Music` and `DATE=20160406` (yt-dlp's), and the catalogue's genre and
 * year must REPLACE them, leaving one genre and one date, with the other tags (and the cover) kept. For Opus that only
 * works with the tags on the audio stream: container-level `-metadata` is ignored when the stream already has
 * Vorbis comments. The app bundles ffmpeg 7.0.1; this was checked on 7.0.1 and 8.1 by hand as well.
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
}
