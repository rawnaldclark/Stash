package com.stash.data.download.shrink

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.common.AppVersionProvider
import com.stash.core.data.audio.FFmpegBridge
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.files.LocalFileOps
import com.stash.data.download.backfill.TagPassGuard
import com.stash.data.download.files.FileOrganizer
import com.stash.data.download.files.MetadataEmbedder
import com.stash.data.download.lossless.FlacRateLimit.Format
import com.stash.data.download.shrink.SongShrinker.Outcome
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Each level through a REAL ffmpeg (skipped where there is none on the PATH, CI's runner included): the arguments are
 * ones it takes, the file is what was asked for, and the cover and the tags come along.
 */
@RunWith(RobolectricTestRunner::class)
class SongShrinkerRealFfmpegTest {
    @get:Rule val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dao = mockk<TrackDao>(relaxed = true)
    private val version = object : AppVersionProvider {
        override val versionName = "test"
        override val versionCode = 1
    }

    private object Ffmpeg : FFmpegBridge {
        private fun start(args: List<String>) = ProcessBuilder(listOf("ffmpeg", "-nostdin") + args).start()
        override suspend fun runWithStderrCapture(args: List<String>): String {
            val p = start(args)
            val err = p.errorStream.readBytes().decodeToString()
            if (p.waitFor() != 0) throw IOException("exit ${p.exitValue()}: $err")
            return err
        }

        override suspend fun streamStdout(args: List<String>, onBytes: (bytes: ByteArray, length: Int) -> Unit) {
            val p = start(args)
            val block = ByteArray(65_536)
            while (true) {
                val n = p.inputStream.read(block)
                if (n < 0) break
                onBytes(block, n)
            }
            val err = p.errorStream.readBytes().decodeToString()
            if (p.waitFor() != 0) throw IOException("exit ${p.exitValue()}: $err")
        }
    }

    private fun run(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0) { "${cmd.toList()}\n$out" }
        return out
    }

    @Before fun requireFfmpeg() {
        assumeTrue("no ffmpeg/ffprobe on the PATH", runCatching { run("ffmpeg", "-version"); run("ffprobe", "-version") }.isSuccess)
    }

    /** Six seconds of pink noise with a melody over it, tags and a cover. */
    private fun song(rate: Int, bits: Int): File {
        val cover = tmp.root.resolve("cover.jpg")
        run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=s=300x300:d=1", "-frames:v", "1", cover.path)
        val depth = if (bits > 16) listOf("-sample_fmt", "s32", "-bits_per_raw_sample", "24") else listOf("-sample_fmt", "s16")
        val file = tmp.root.resolve("song-$rate-$bits.flac")
        run(
            "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "anoisesrc=c=pink:r=$rate:a=0.3:d=6", "-f", "lavfi", "-i", "sine=f=440:r=$rate:d=6",
            "-i", cover.path, "-filter_complex", "[0][1]amix=2[a];[a]pan=stereo|c0=c0|c1=0.8*c0[b]", "-map", "[b]", "-map", "2:v", "-c:v", "copy",
            "-disposition:v", "attached_pic", "-c:a", "flac", *depth.toTypedArray(),
            "-metadata", "TITLE=Song", "-metadata", "ARTIST=Somebody", "-metadata", "COMMENT=keepme", "-metadata", "REPLAYGAIN_TRACK_GAIN=-7.10 dB", file.path,
        )
        return file
    }

    private fun shrink(file: File, level: ShrinkLevel): Outcome {
        coEvery { dao.getById(1) } returns TrackEntity(id = 1, title = "Song", artist = "Somebody", filePath = file.path, fileFormat = "flac", isDownloaded = true, durationMs = 6_000)
        coEvery { dao.idsWithFilePath(any()) } returns emptyList()
        coEvery { dao.recordShrunkFile(any(), any(), any(), any(), any(), any(), any(), any()) } returns 1
        val onPath = System.getenv("PATH").split(File.pathSeparator).flatMap { listOf(File(it, "ffmpeg"), File(it, "ffmpeg.exe")) }.first { it.isFile }
        val embedder = MetadataEmbedder(context, version).apply { ffmpegBinary = { onPath } }
        val shrinker = SongShrinker(context, dao, Ffmpeg, embedder, FileOrganizer(context, mockk(relaxed = true), dao), TagPassGuard { false }, LocalFileOps(context))
        return runBlocking { shrinker.apply { freeBytes = { Long.MAX_VALUE } }.shrink(1, level) }
    }

    private fun streams(file: File) = run("ffprobe", "-v", "error", "-show_entries", "stream=codec_name,sample_rate,channels", "-of", "csv=p=0", file.path).trim().lines().map { it.trim().trimEnd(',') }
    private fun tags(file: File) = run("ffprobe", "-v", "error", "-show_entries", "format_tags:stream_tags", "-of", "default=nw=1", file.path).lines().map { it.trim().removePrefix("TAG:").lowercase() }

    private fun assertCoverAndTags(file: File) {
        assertThat(streams(file).any { it.startsWith("mjpeg") || it.startsWith("png") }).isTrue()
        assertThat(tags(file)).containsAtLeast("title=song", "artist=somebody", "comment=keepme", "replaygain_track_gain=-7.10 db")
    }

    @Test fun `a 96 kHz song comes down to 48 kHz, CD quality and a light FLAC`() {
        for ((level, format) in listOf(ShrinkLevel.KHZ_48 to Format(48_000, 24), ShrinkLevel.CD to Format(44_100, 16), ShrinkLevel.LIGHT to Format(48_000, 16))) {
            val file = song(96_000, 24)
            val before = file.length()
            val outcome = shrink(file, level)
            assertThat(outcome).isEqualTo(Outcome.Shrunk(before - file.length()))
            assertThat(file.length()).isLessThan(before * 7 / 10)
            assertThat(FlacHead.read(file)!!.format).isEqualTo(format)
            assertThat(FlacHead.read(file)!!.seconds).isWithin(0.01).of(6.0)
            assertCoverAndTags(file)
        }
    }

    @Test fun `a CD quality song becomes a light FLAC of the same format, and smaller`() {
        val file = song(44_100, 16)
        val before = file.length()
        assertThat(shrink(file, ShrinkLevel.LIGHT)).isInstanceOf(Outcome.Shrunk::class.java)
        assertThat(file.length()).isLessThan(before * 9 / 10)
        assertThat(FlacHead.read(file)!!.format).isEqualTo(Format(44_100, 16))
        assertCoverAndTags(file)
    }

    @Test fun `every song becomes Opus, with its cover`() {
        for ((rate, bits) in listOf(44_100 to 16, 192_000 to 24)) {
            val file = song(rate, bits)
            assertThat(shrink(file, ShrinkLevel.OPUS)).isInstanceOf(Outcome.Shrunk::class.java)
            assertThat(file.exists()).isFalse()
            val opus = File(file.path.removeSuffix("flac") + "opus")
            assertThat(streams(opus)).contains("opus,48000,2")
            assertCoverAndTags(opus)
        }
    }
}
