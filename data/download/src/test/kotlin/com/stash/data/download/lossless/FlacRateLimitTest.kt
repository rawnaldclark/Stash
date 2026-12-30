package com.stash.data.download.lossless

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.audio.FFmpegBridge
import com.stash.data.download.lossless.FlacRateLimit.Format
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class FlacRateLimitTest {
    private val dir = Files.createTempDirectory("flac-rate").toFile()

    @After fun cleanup() {
        dir.deleteRecursively()
    }

    /** The start of a FLAC in stereo, as its STREAMINFO says it, and some bytes after it. */
    private fun flac(format: Format, extra: String = "audio"): ByteArray {
        val head = ByteArray(42)
        "fLaC".toByteArray().copyInto(head)
        head[7] = 34
        head[18] = (format.rateHz shr 12).toByte()
        head[19] = (format.rateHz shr 4).toByte()
        head[20] = (((format.rateHz and 0xF) shl 4) or (1 shl 1) or ((format.bits - 1) shr 4)).toByte()
        head[21] = (((format.bits - 1) and 0xF) shl 4).toByte()
        return head + extra.toByteArray()
    }

    private fun file(bytes: ByteArray) = File(dir, "song.flac").apply { writeBytes(bytes) }

    /** ffmpeg stands in as [convert], which is given the output file. */
    private fun limit(tier: LosslessQualityTier, convert: (File) -> Unit = { error("not to be run") }) = FlacRateLimit(
        prefs = mockk { coEvery { rateCeilingNow() } returns tier },
        ffmpeg = object : FFmpegBridge {
            override suspend fun runWithStderrCapture(args: List<String>): String {
                convert(File(args.last()))
                return ""
            }
        },
    )

    @Test fun `a FLAC says its rate and bits, and nothing else is one`() {
        for (f in listOf(Format(44_100, 16), Format(48_000, 24), Format(96_000, 24), Format(176_400, 24), Format(192_000, 24), Format(352_800, 32))) {
            assertThat(FlacRateLimit.formatOf(file(flac(f)))).isEqualTo(f)
        }
        assertThat(FlacRateLimit.formatOf(file("ID3 and an MP3 after it, long enough".toByteArray()))).isNull()
        assertThat(FlacRateLimit.formatOf(file("fLaC".toByteArray()))).isNull()
    }

    @Test fun `a file above the pick comes down by a whole number where it can`() {
        fun down(rate: Int, bits: Int, tier: LosslessQualityTier) = FlacRateLimit.targetFor(Format(rate, bits), tier)
        assertThat(down(96_000, 24, LosslessQualityTier.HI_RES_48)).isEqualTo(Format(48_000, 24))
        assertThat(down(192_000, 24, LosslessQualityTier.HI_RES_48)).isEqualTo(Format(48_000, 24))
        assertThat(down(88_200, 24, LosslessQualityTier.HI_RES_48)).isEqualTo(Format(44_100, 24))
        assertThat(down(192_000, 24, LosslessQualityTier.HI_RES)).isEqualTo(Format(96_000, 24))
        assertThat(down(176_400, 24, LosslessQualityTier.HI_RES)).isEqualTo(Format(88_200, 24))
        assertThat(down(96_000, 24, LosslessQualityTier.CD)).isEqualTo(Format(44_100, 16))
        assertThat(down(44_100, 24, LosslessQualityTier.CD)).isEqualTo(Format(44_100, 16))
        assertThat(down(48_000, 16, LosslessQualityTier.CD)).isEqualTo(Format(44_100, 16))
    }

    @Test fun `a file within the pick is left alone`() {
        assertThat(FlacRateLimit.targetFor(Format(44_100, 16), LosslessQualityTier.CD)).isNull()
        assertThat(FlacRateLimit.targetFor(Format(48_000, 24), LosslessQualityTier.HI_RES_48)).isNull()
        assertThat(FlacRateLimit.targetFor(Format(96_000, 24), LosslessQualityTier.HI_RES)).isNull()
        assertThat(FlacRateLimit.targetFor(Format(192_000, 24), LosslessQualityTier.MAX)).isNull()
    }

    @Test fun `the converted file takes the song's place`() = runTest {
        val song = file(flac(Format(96_000, 24)))
        val converted = flac(Format(48_000, 24), "converted")
        limit(LosslessQualityTier.HI_RES_48) { it.writeBytes(converted) }.apply(song)
        assertThat(song.readBytes()).isEqualTo(converted)
        assertThat(dir.list()!!.toList()).containsExactly("song.flac")
    }

    @Test fun `nothing is run without a pick, or for a file that is no FLAC`() = runTest {
        limit(LosslessQualityTier.MAX).apply(file(flac(Format(192_000, 24))))
        limit(LosslessQualityTier.CD).apply(file("OggS and an Opus file after it, long enough".toByteArray()))
        limit(LosslessQualityTier.CD).apply(File(dir, "missing.flac"))
    }

    @Test fun `a conversion that fails, or gives something else, keeps the song as it came`() = runTest {
        val original = flac(Format(96_000, 24))
        val failures = listOf<(File) -> Unit>(
            { it.writeText("half"); throw IOException("no encoder") },
            { it.writeBytes(flac(Format(96_000, 24), "not converted")) },
            { },
        )
        for (failure in failures) {
            val song = file(original)
            limit(LosslessQualityTier.HI_RES_48, failure).apply(song)
            assertThat(song.readBytes()).isEqualTo(original)
            assertThat(dir.list()!!.toList()).containsExactly("song.flac")
        }
    }

    @Test fun `a stopped download stops here too`() = runTest {
        val song = file(flac(Format(96_000, 24)))
        val stopped = limit(LosslessQualityTier.HI_RES_48) { throw CancellationException("stopped") }
        assertThat(runCatching { stopped.apply(song) }.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
    }

    /** Through a real ffmpeg, where there is one on the PATH (CI's runner has none, and skips it). */
    @Test fun `ffmpeg takes the arguments and gives the format asked for`() {
        assumeTrue("no ffmpeg on the PATH", runCatching { run("ffmpeg", "-version") }.isSuccess)
        for ((from, to) in listOf(Format(96_000, 24) to Format(48_000, 24), Format(176_400, 24) to Format(88_200, 24), Format(96_000, 24) to Format(44_100, 16))) {
            val src = File(dir, "in.flac")
            run(
                "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=1000:sample_rate=${from.rateHz}:duration=1",
                "-metadata", "TITLE=Kept", "-c:a", "flac", "-sample_fmt", "s32", "-bits_per_raw_sample", "24", src.absolutePath,
            )
            val out = File(dir, "out.flac")
            run("ffmpeg", *FlacRateLimit.buildArgs(src, out, to).toTypedArray())
            assertThat(FlacRateLimit.formatOf(out)).isEqualTo(to)
            assertThat(out.readBytes().toString(Charsets.ISO_8859_1)).contains("Kept")
        }
    }

    private fun run(vararg cmd: String) {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0) { "${cmd.toList()}\n$out" }
    }
}
