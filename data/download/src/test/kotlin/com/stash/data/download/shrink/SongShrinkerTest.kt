package com.stash.data.download.shrink

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.audio.FFmpegBridge
import com.stash.core.data.db.dao.ShrinkableTrack
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.files.LocalFileOps
import com.stash.core.model.MusicSource
import com.stash.data.download.backfill.TagPassGuard
import com.stash.data.download.files.FileOrganizer
import com.stash.data.download.files.MetadataEmbedder
import com.stash.data.download.lossless.FlacRateLimit.Format
import com.stash.data.download.shrink.SongShrinker.Outcome
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * What happens to a song's file, with a stand-in for ffmpeg: whatever goes wrong, and whenever it is stopped, the song
 * keeps a file that plays and the library knows which. Real conversions are in [SongShrinkerRealFfmpegTest].
 */
class SongShrinkerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true)
    private val dao = mockk<TrackDao>(relaxed = true)
    private val embedder = mockk<MetadataEmbedder>(relaxed = true)
    private val playing = HashSet<Long>()
    private lateinit var cache: File
    private lateinit var folder: File
    private lateinit var old: File

    /** A stand-in: what it "converts" is [made] in [madeBytes], and it "decodes" to [seconds] of a level. */
    private inner class Ffmpeg : FFmpegBridge {
        var made = Format(48_000, 24)
        var madeBytes = 400_000
        var newSeconds = 2.0
        var newLevel = 1_000
        var oldSeconds = 2.0
        var failure: Exception? = null
        var onDecode: suspend (File) -> Unit = {}
        val runs = ArrayList<List<String>>()

        override suspend fun runWithStderrCapture(args: List<String>): String {
            runs += args
            failure?.let { throw it }
            val out = File(args.last())
            out.writeBytes(if (out.extension == "opus") ByteArray(madeBytes) else flacBytes(made, sound = madeBytes))
            return ""
        }

        override suspend fun streamStdout(args: List<String>, onBytes: (bytes: ByteArray, length: Int) -> Unit) {
            val file = File(args[args.indexOf("-i") + 1])
            onDecode(file)
            val new = "_new." in file.name
            val rate = if (file.extension == "opus") 48_000 else FlacHead.read(file)!!.format.rateHz
            val level = if (new) newLevel else 1_000
            var left = ((if (new) newSeconds else oldSeconds) * rate).toLong() * 4
            val block = ByteArray(65_536) { i -> ((if (i / 2 % 2 == 0) level else -level) shr (8 * (i % 2))).toByte() }
            while (left > 0) {
                val n = minOf(left, block.size.toLong()).toInt()
                onBytes(block, n)
                left -= n
            }
        }
    }

    private val ffmpeg = Ffmpeg()

    private fun shrinker() = SongShrinker(
        context, dao, ffmpeg, embedder, FileOrganizer(context, mockk(relaxed = true), dao), TagPassGuard { it in playing }, LocalFileOps(context),
    ).apply { freeBytes = { 10_000_000_000 } }

    @Before fun setUp() {
        cache = tmp.newFolder("cache")
        folder = tmp.newFolder("music")
        every { context.cacheDir } returns cache
        every { context.filesDir } returns tmp.newFolder("files")
        old = File(folder, "song.flac").apply { writeBytes(flacBytes(Format(96_000, 24), frames = 192_000, sound = 1_000_000)) }
        song()
        coEvery { dao.idsWithFilePath(old.absolutePath) } returns listOf(1L)
        coEvery { dao.recordShrunkFile(any(), any(), any(), any(), any(), any(), any(), any()) } returns 1
    }

    private fun song(source: MusicSource = MusicSource.SPOTIFY, format: String = "flac", shrunkTo: String? = null, downloaded: Boolean = true) {
        coEvery { dao.getById(1) } returns TrackEntity(
            id = 1, title = "Song", artist = "Artist", album = "Album", source = source, filePath = old.absolutePath, fileFormat = format,
            isDownloaded = downloaded, durationMs = 2_000, shrunkTo = shrunkTo,
        )
    }

    private fun shrink(level: ShrinkLevel = ShrinkLevel.KHZ_48) = runBlocking { shrinker().shrink(1, level) }

    private fun assertUntouched(bytes: ByteArray) {
        assertThat(folder.listFiles()!!.map { it.name }).containsExactly("song.flac")
        assertThat(old.readBytes()).isEqualTo(bytes)
        assertNothingLeftBehind()
    }

    private fun assertNothingLeftBehind() {
        assertThat(File(cache, "downloads").listFiles()!!.toList()).isEmpty()
    }

    @Test fun `the small file takes the old one's place, and the library knows what it is`() {
        val before = old.length()
        var heard = 0L
        val outcome = runBlocking { shrinker().shrink(1, ShrinkLevel.KHZ_48) { heard = it } }

        val freed = before - old.length()
        assertThat(outcome).isEqualTo(Outcome.Shrunk(freed))
        assertThat(heard).isEqualTo(freed)
        assertThat(FlacHead.read(old)!!.format).isEqualTo(Format(48_000, 24))
        assertThat(folder.listFiles()!!.map { it.name }).containsExactly("song.flac")
        coVerify(exactly = 1) {
            dao.recordShrunkFile(old.absolutePath, old.absolutePath, old.length(), "flac", (old.length() * 8 / 2_000).toInt(), 48_000, 24, "KHZ_48")
        }
        assertNothingLeftBehind()
    }

    @Test fun `an Opus file is in the library before the FLAC goes`() {
        coEvery { dao.recordShrunkFile(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            assertThat(old.exists()).isTrue()
            assertThat(File(secondArg<String>()).exists()).isTrue()
            1
        }
        assertThat(shrink(ShrinkLevel.OPUS)).isInstanceOf(Outcome.Shrunk::class.java)

        assertThat(folder.listFiles()!!.map { it.name }).containsExactly("song.opus")
        coVerify { dao.recordShrunkFile(old.absolutePath, File(folder, "song.opus").absolutePath, 400_000, "opus", 192, 48_000, null, "OPUS") }
        assertNothingLeftBehind()
    }

    @Test fun `another song's file is never written over`() {
        File(folder, "song.opus").writeText("another song")
        shrink(ShrinkLevel.OPUS)

        assertThat(File(folder, "song.opus").readText()).isEqualTo("another song")
        assertThat(folder.listFiles()).hasLength(2)
        assertThat(old.exists()).isFalse()
    }

    @Test fun `a new file that is shorter, silent or louder is not trusted`() {
        val bytes = old.readBytes()
        ffmpeg.newSeconds = 1.9
        assertThat(shrink()).isInstanceOf(Outcome.Failed::class.java)
        ffmpeg.newSeconds = 2.0
        for (level in listOf(0, 500, 2_000)) {
            ffmpeg.newLevel = level
            assertThat(shrink()).isInstanceOf(Outcome.Failed::class.java)
        }
        assertUntouched(bytes)
        coVerify(exactly = 0) { dao.recordShrunkFile(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `a song that is cut short already is left alone`() {
        val bytes = old.readBytes()
        ffmpeg.oldSeconds = 1.2
        ffmpeg.newSeconds = 1.2
        assertThat(shrink()).isInstanceOf(Outcome.Failed::class.java)
        assertUntouched(bytes)
    }

    @Test fun `a new file of another format than asked for is not trusted`() {
        val bytes = old.readBytes()
        ffmpeg.made = Format(96_000, 24)
        assertThat(shrink()).isInstanceOf(Outcome.Failed::class.java)
        assertUntouched(bytes)
    }

    @Test fun `ffmpeg's refusal leaves the song, and a full disk ends it`() {
        val bytes = old.readBytes()
        ffmpeg.failure = IOException("exit 1: Invalid data found")
        assertThat(shrink()).isInstanceOf(Outcome.Failed::class.java)
        ffmpeg.failure = IOException("exit 1", IOException("write failed: ENOSPC (No space left on device)"))
        assertThat(shrink()).isEqualTo(Outcome.NoRoom)
        assertUntouched(bytes)
    }

    @Test fun `without room for the new file it doesn't start`() {
        val outcome = runBlocking { shrinker().apply { freeBytes = { 50_000_000 } }.shrink(1, ShrinkLevel.KHZ_48) }
        assertThat(outcome).isEqualTo(Outcome.NoRoom)
        assertThat(ffmpeg.runs).isEmpty()
    }

    @Test fun `a new file that is hardly smaller isn't worth it, and is not tried again`() {
        val bytes = old.readBytes()
        ffmpeg.madeBytes = 990_000
        assertThat(shrink()).isEqualTo(Outcome.Kept)
        assertUntouched(bytes)
        coVerify { dao.recordShrunkFile(old.absolutePath, old.absolutePath, old.length(), "flac", any(), 96_000, 24, "KHZ_48") }
    }

    @Test fun `a song in the player is left for later, also when it starts halfway`() {
        val bytes = old.readBytes()
        playing += 1
        assertThat(shrink()).isEqualTo(Outcome.InUse)
        assertThat(ffmpeg.runs).isEmpty()

        playing.clear()
        ffmpeg.onDecode = { if ("_new." in it.name) playing += 1 }
        assertThat(shrink()).isEqualTo(Outcome.InUse)
        assertUntouched(bytes)
    }

    @Test fun `a file that changed meanwhile is not replaced`() {
        ffmpeg.onDecode = { if ("_new." in it.name) old.appendText("new tags") }
        assertThat(shrink()).isEqualTo(Outcome.InUse)
        assertThat(FlacHead.read(old)!!.format).isEqualTo(Format(96_000, 24))
        assertNothingLeftBehind()
    }

    @Test fun `stopped halfway, nothing has happened`() = runBlocking {
        val bytes = old.readBytes()
        val there = CompletableDeferred<Unit>()
        ffmpeg.onDecode = {
            if ("_new." in it.name) {
                there.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        val job = launch { shrinker().shrink(1, ShrinkLevel.KHZ_48) }
        there.await()
        job.cancelAndJoin()
        assertUntouched(bytes)
    }

    @Test fun `when the library can't be written the old file stays the song's`() {
        val bytes = old.readBytes()
        coEvery { dao.recordShrunkFile(any(), any(), any(), any(), any(), any(), any(), any()) } throws IllegalStateException("database is locked")
        assertThat(shrink(ShrinkLevel.OPUS)).isInstanceOf(Outcome.Failed::class.java)
        assertUntouched(bytes)
    }

    @Test fun `a song removed meanwhile leaves no stray file`() {
        coEvery { dao.recordShrunkFile(any(), any(), any(), any(), any(), any(), any(), any()) } returns 0
        shrink(ShrinkLevel.OPUS)
        assertThat(folder.listFiles()!!.map { it.name }).containsExactly("song.flac")
    }

    @Test fun `the listener's own music, other formats and songs that are gone are left alone`() {
        for (own in listOf(MusicSource.LOCAL, MusicSource.CLOUD, MusicSource.DEVICE)) {
            song(source = own)
            assertThat(shrink()).isEqualTo(Outcome.Kept)
        }
        song(format = "opus")
        assertThat(shrink()).isEqualTo(Outcome.Kept)
        song(downloaded = false)
        assertThat(shrink()).isEqualTo(Outcome.Kept)
        coEvery { dao.getById(1) } returns null
        assertThat(shrink()).isEqualTo(Outcome.Kept)
        assertThat(ffmpeg.runs).isEmpty()
    }

    @Test fun `a song that needs nothing has its row put right`() {
        old.writeBytes(flacBytes(Format(44_100, 16), sound = 1_000_000))
        assertThat(shrink()).isEqualTo(Outcome.Kept)
        assertThat(ffmpeg.runs).isEmpty()
        coVerify { dao.recordShrunkFile(old.absolutePath, old.absolutePath, old.length(), "flac", any(), 44_100, 16, null) }
    }

    @Test fun `a song with more than two channels is left, and remembered as one`() {
        old.writeBytes(flacBytes(Format(48_000, 24), channels = 6, sound = 1_000_000))
        song(shrunkTo = ShrinkLevel.LIGHT.name)
        assertThat(shrink(ShrinkLevel.OPUS)).isEqualTo(Outcome.Kept)
        assertThat(ffmpeg.runs).isEmpty()
        coVerify { dao.recordShrunkFile(old.absolutePath, old.absolutePath, old.length(), "flac", any(), 48_000, 24, ShrinkLevel.SURROUND) }
    }

    @Test fun `what a row doesn't say is read from the file, once`() = runBlocking {
        val bare = ShrinkableTrack(1, "Song", "Artist", "Album", null, null, old.absolutePath, 0, 2_000, null, null, null)
        val known = shrinker().known(bare)
        assertThat(known).isEqualTo(bare.copy(fileSizeBytes = old.length(), sampleRateHz = 96_000, bitsPerSample = 24))
        coVerify { dao.recordShrunkFile(old.absolutePath, old.absolutePath, old.length(), "flac", any(), 96_000, 24, null) }
        assertThat(shrinker().known(known)).isSameInstanceAs(known)
        // A file that is gone, or is no FLAC, leaves the row as it is.
        assertThat(shrinker().known(bare.copy(filePath = "/gone.flac"))).isEqualTo(bare.copy(filePath = "/gone.flac"))
        old.writeText("not a FLAC at all, though it is called one and is long enough to be read")
        assertThat(shrinker().known(bare)).isEqualTo(bare)
    }

    @Test fun `what a killed app left behind is cleared`() {
        File(cache, "downloads").mkdirs()
        File(cache, "downloads/shrink_9_abcdef12_raw").writeText("a whole song")
        shrink()
        assertNothingLeftBehind()
    }
}
