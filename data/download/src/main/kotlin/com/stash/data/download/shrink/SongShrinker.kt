package com.stash.data.download.shrink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.stash.core.data.audio.FFmpegBridge
import com.stash.core.data.db.dao.ShrinkableTrack
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.files.LocalFileOps
import com.stash.core.data.mapper.toDomain
import com.stash.core.model.MusicSource
import com.stash.data.download.backfill.TagPassGuard
import com.stash.data.download.files.FileOrganizer
import com.stash.data.download.files.MetadataEmbedder
import com.stash.data.download.files.WordChange
import com.stash.data.download.lossless.FlacRateLimit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Makes one downloaded FLAC smaller, and puts the small file in its place.
 *
 * There is no way back from it but a new download, so nothing of the old file goes until the new one has been played
 * through (decoded to its end) and found to be the same music: as long as the old one and as loud, and smaller. Then the
 * new file is written whole beside the old one and takes its place ([FileOrganizer.putInPlaceOf]), and a file with a new
 * name goes into the library before the old one is deleted. Whatever fails, and wherever the app is stopped, the song is
 * left with a file that plays.
 *
 * Left alone: a song that is playing or next, or being sent to a computer (the player reads it by position), the
 * listener's own music, and a file that something else wrote to meanwhile.
 */
@Singleton
class SongShrinker @Inject constructor(
    @ApplicationContext private val context: Context,
    private val trackDao: TrackDao,
    private val ffmpeg: FFmpegBridge,
    private val embedder: MetadataEmbedder,
    private val organizer: FileOrganizer,
    private val guard: TagPassGuard,
    private val files: LocalFileOps,
) {
    sealed interface Outcome {
        /** The song is smaller by [freedBytes]. */
        data class Shrunk(val freedBytes: Long) : Outcome

        /** There was nothing to do, or nothing to gain: it is as small as this level makes it. */
        data object Kept : Outcome

        /** It is playing, or something else has hold of it: worth another try later. */
        data object InUse : Outcome

        /** Not enough free space to make the new file. Every next song would end the same way. */
        data object NoRoom : Outcome

        data class Failed(val why: String) : Outcome
    }

    /** Test seam: the free space where [File] is. */
    internal var freeBytes: (File) -> Long = { it.usableSpace }

    /**
     * Makes song [trackId]'s file what [level] makes of it. [onShrunk] is told the bytes it gave back once the small file is
     * in place, and is heard even when the caller is being stopped just then, which the returned outcome isn't.
     *
     * One song at a time: callers hold the [com.stash.data.download.files.LibraryRewriteGate].
     */
    suspend fun shrink(trackId: Long, level: ShrinkLevel, onShrunk: suspend (Long) -> Unit = {}): Outcome = withContext(Dispatchers.IO) {
        val row = trackDao.getById(trackId) ?: return@withContext Outcome.Kept
        val path = row.filePath
        if (!row.isDownloaded || path.isNullOrBlank() || !row.fileFormat.equals("flac", ignoreCase = true) || row.source in THEIR_OWN) {
            return@withContext Outcome.Kept
        }
        if (inUse(path)) return@withContext Outcome.InUse
        val tag = "shrink_${trackId}_${UUID.randomUUID().toString().take(8)}"
        val work = Work(organizer.getTempDir(), tag)
        // What an app that was killed halfway left behind, a whole song's sound at the most.
        work.dir.listFiles { file -> file.name.startsWith("shrink_") }?.forEach { it.delete() }
        try {
            shrink(row, path, level, work, onShrunk)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "song $trackId stays as it is: ${e.javaClass.simpleName}: ${e.message?.take(300)}")
            // An SD card's own free space is only known by running out of it.
            if (generateSequence<Throwable>(e) { it.cause }.any { it.message?.contains("ENOSPC") == true || it.message?.contains("No space left") == true }) {
                Outcome.NoRoom
            } else {
                Outcome.Failed(e.message?.take(300) ?: e.javaClass.simpleName)
            }
        } finally {
            work.clear()
        }
    }

    /**
     * [song] with the size, rate and depth its row lacks read from its file, and written to the row: downloads into a
     * picked folder were saved without a size up to 0.9.130, and older ones without a rate. As it was where the file
     * can't be read.
     */
    suspend fun known(song: ShrinkableTrack): ShrinkableTrack {
        if (song.fileSizeBytes > 0 && song.sampleRateHz != null && song.bitsPerSample != null) return song
        return withContext(Dispatchers.IO) {
            try {
                val stamp = stampOf(song.filePath)
                val head = stamp?.let { openOf(song.filePath) }?.buffered()?.use(FlacHead::read)
                if (stamp == null || head == null) return@withContext song
                val mark = markOf(head, song.shrunkTo)
                record(song.filePath, song.filePath, stamp.bytes, "flac", head.format, song.durationMs, mark)
                song.copy(fileSizeBytes = stamp.bytes, sampleRateHz = head.format.rateHz, bitsPerSample = head.format.bits, shrunkTo = mark)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "song ${song.id}'s file doesn't say what it is: ${e.message}")
                song
            }
        }
    }

    private suspend fun shrink(row: TrackEntity, path: String, level: ShrinkLevel, work: Work, onShrunk: suspend (Long) -> Unit): Outcome {
        val stamp = stampOf(path) ?: return Outcome.Failed("its file can't be found")
        // The new file, its copy beside the old one, and for a light FLAC its sound as it comes (16-bit stereo at 48 kHz).
        val sound = if (level == ShrinkLevel.LIGHT) row.durationMs * 192 else 0
        val needs = stamp.bytes * 2 + sound + SPARE_BYTES
        if (freeBytes(work.dir) < needs) return Outcome.NoRoom
        val old = if (path.startsWith("content://")) work.file("old.flac").also { copyIn(path, it, stamp.bytes) } else File(path.removePrefix("file://"))

        val head = FlacHead.read(old) ?: return Outcome.Failed("not a FLAC inside")
        val goal = level.goalFor(head, row.shrunkTo)
        if (goal == null) {
            // The row said there was something to do: put right what it says of its file.
            record(path, path, stamp.bytes, "flac", head.format, row.durationMs, markOf(head, row.shrunkTo))
            return Outcome.Kept
        }

        val made = coroutineScope {
            val was = async { listenTo(old, head.format.rateHz, head.channels) }
            val made = when (goal) {
                is ShrinkGoal.Limit -> limit(old, goal.format, work)
                is ShrinkGoal.Light -> light(old, head, goal.rateHz, work)
                ShrinkGoal.Opus -> opus(old, row, work)
            }
            check(was.await(), listenTo(made.file, made.rateHz, head.channels), head)
            made
        }
        val size = made.file.length()
        if (size >= stamp.bytes * ShrinkEstimate.WORTH_IT) {
            // As small as it gets: noted, so it isn't counted and tried again every time.
            record(path, path, stamp.bytes, "flac", head.format, row.durationMs, level.name)
            return Outcome.Kept
        }

        // From here on it is finished whatever happens: a stop halfway would leave a file nobody knows of.
        return withContext(NonCancellable) {
            if (stampOf(path) != stamp || inUse(path)) return@withContext Outcome.InUse
            val saved = organizer.putInPlaceOf(made.file, path, made.extension, row.artist, row.album.takeIf { it.isNotBlank() }, row.title, row.id).filePath
            val rows = try {
                record(path, saved, size, made.extension, made.format, row.durationMs, level.name)
            } catch (e: Exception) {
                if (saved != path) files.delete(saved)
                throw e
            }
            if (saved != path) {
                // No song plays from the old file any more; if none played from it all along, the new one is nobody's.
                files.delete(if (rows > 0) path else saved)
            }
            Log.i(TAG, "song ${row.id} ${level.name}: ${stamp.bytes / 1024} to ${size / 1024} KB")
            onShrunk(stamp.bytes - size)
            Outcome.Shrunk(stamp.bytes - size)
        }
    }

    private suspend fun record(path: String, saved: String, size: Long, format: String, has: FlacRateLimit.Format, durationMs: Long, shrunkTo: String?): Int =
        trackDao.recordShrunkFile(
            oldPath = path,
            newPath = saved,
            sizeBytes = size,
            fileFormat = format,
            qualityKbps = if (format == "opus") OPUS_KBPS else if (durationMs > 0) (size * 8 / durationMs).toInt() else 0,
            sampleRateHz = has.rateHz,
            bitsPerSample = has.bits.takeIf { it > 0 },
            shrunkTo = shrunkTo,
        )

    private suspend fun inUse(path: String): Boolean = trackDao.idsWithFilePath(path).any { guard.inUse(it) }

    // ── Making the new file ─────────────────────────────────────────────

    private class Made(val file: File, val extension: String, val format: FlacRateLimit.Format) {
        val rateHz get() = format.rateHz
    }

    private suspend fun limit(old: File, to: FlacRateLimit.Format, work: Work): Made {
        val out = work.file("new.flac")
        ffmpeg.runWithStderrCapture(listOf("-xerror") + FlacRateLimit.buildArgs(old, out, to))
        if (FlacHead.read(out)?.format != to) throw IOException("the new file is not ${to.bits} bit at ${to.rateHz} Hz")
        return Made(out, "flac", to)
    }

    private suspend fun light(old: File, head: FlacHead, rateHz: Int, work: Work): Made {
        val raw = work.file("raw")
        raw.outputStream().buffered(1 shl 18).use { out ->
            val light = LightFlac(rateHz, head.channels) { bytes, n -> out.write(bytes, 0, n) }
            ffmpeg.streamStdout(
                buildList {
                    addAll(listOf("-v", "error", "-xerror", "-i", old.absolutePath, "-map", "0:a:0"))
                    if (head.format.bits > 16 || head.format.rateHz != rateHz) addAll(listOf("-af", "${FlacRateLimit.resampler(rateHz)}:output_sample_bits=16:dither_method=triangular"))
                    addAll(listOf("-f", "s16le", "-"))
                },
            ) { bytes, n -> light.feed(bytes, n) }
            light.finish()
        }
        val out = work.file("new.flac")
        ffmpeg.runWithStderrCapture(
            listOf(
                "-v", "error", "-y", "-f", "s16le", "-ar", "$rateHz", "-ac", "${head.channels}", "-i", raw.absolutePath, "-i", old.absolutePath,
                // The sound from the one, the cover and the tags from the other.
                "-map", "0:a", "-map", "1:v?", "-map_metadata", "1", "-c:v", "copy",
                "-c:a", "flac", "-sample_fmt", "s16", "-frame_size", "${LightFlac.BLOCK}", "-compression_level", "8", out.absolutePath,
            ),
        )
        raw.delete()
        val to = FlacRateLimit.Format(rateHz, 16)
        if (FlacHead.read(out)?.format != to) throw IOException("the light file is not 16 bit at $rateHz Hz")
        return Made(out, "flac", to)
    }

    private suspend fun opus(old: File, row: TrackEntity, work: Work): Made {
        val out = work.file("new.opus")
        ffmpeg.runWithStderrCapture(
            listOf(
                "-v", "error", "-xerror", "-y", "-i", old.absolutePath, "-map", "0:a:0", "-map_metadata", "0",
                "-af", FlacRateLimit.resampler(OPUS_RATE_HZ), "-c:a", "libopus", "-b:a", "${OPUS_KBPS}k", out.absolutePath,
            ),
        )
        // An Opus file carries its cover as a tag, as a JPEG.
        FlacHead.cover(old)?.let(::asJpeg)?.let { picture ->
            val cover = work.file("cover.jpg").apply { writeBytes(picture) }
            embedder.changeWords(out, row.toDomain(), WordChange.NONE, cover)
        }
        // Opus has no bit depth.
        return Made(out, "opus", FlacRateLimit.Format(OPUS_RATE_HZ, 0))
    }

    private fun asJpeg(picture: ByteArray): ByteArray? {
        if (picture.size > 3 && picture[0] == 0xFF.toByte() && picture[1] == 0xD8.toByte()) return picture
        val image = BitmapFactory.decodeByteArray(picture, 0, picture.size) ?: return null
        return ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray()
    }

    // ── Checking it ─────────────────────────────────────────────────────

    /** A file played through: how long its sound really is, and how loud (RMS, in 16-bit steps). */
    internal data class Heard(val seconds: Double, val level: Double)

    private suspend fun listenTo(file: File, rateHz: Int, channels: Int): Heard {
        var samples = 0L
        var power = 0.0
        var low = -1
        ffmpeg.streamStdout(listOf("-v", "error", "-xerror", "-i", file.absolutePath, "-map", "0:a:0", "-f", "s16le", "-")) { bytes, n ->
            var i = 0
            var sum = 0L
            if (low >= 0 && n > 0) {
                val v = (bytes[i++].toInt() shl 8) or low
                sum += v.toLong() * v
                samples++
                low = -1
            }
            while (i + 1 < n) {
                val v = (bytes[i + 1].toInt() shl 8) or (bytes[i].toInt() and 0xFF)
                sum += v.toLong() * v
                samples++
                i += 2
            }
            if (i < n) low = bytes[i].toInt() and 0xFF
            power += sum
        }
        return Heard(samples.toDouble() / channels / rateHz, if (samples == 0L) 0.0 else sqrt(power / samples))
    }

    /** Throws unless [new] is the same music as [old], and [old] was whole itself. */
    private fun check(old: Heard, new: Heard, head: FlacHead) {
        if (old.seconds < MIN_SECONDS) throw IOException("its file has no music in it")
        if (head.frames > 0 && abs(old.seconds - head.seconds) > SAME_LENGTH_S) {
            throw IOException("its file says ${head.seconds} s and holds ${old.seconds}")
        }
        if (abs(old.seconds - new.seconds) > SAME_LENGTH_S) throw IOException("${old.seconds} s became ${new.seconds}")
        // What is taken out is above hearing or under the music, so the level barely moves (most in a quiet recording
        // with loud noise above hearing). A file gone silent, or at half or twice the level, is not the same music.
        if (abs(old.level - new.level) > max(old.level * 0.3, 2.0)) throw IOException("its level went from ${old.level} to ${new.level}")
    }

    // ── Files ───────────────────────────────────────────────────────────

    /** Tells a file from itself after something wrote to it. */
    private data class Stamp(val bytes: Long, val changed: Long)

    private fun stampOf(path: String): Stamp? {
        val stamp = if (path.startsWith("content://")) {
            DocumentFile.fromSingleUri(context, Uri.parse(path))?.let { Stamp(it.length(), it.lastModified()) }
        } else {
            File(path.removePrefix("file://")).let { Stamp(it.length(), it.lastModified()) }
        }
        return stamp?.takeIf { it.bytes > 0 }
    }

    private fun markOf(head: FlacHead, mark: String?) = if (head.channels > 2) ShrinkLevel.SURROUND else mark

    private fun openOf(path: String): InputStream? =
        if (path.startsWith("content://")) context.contentResolver.openInputStream(Uri.parse(path)) else File(path.removePrefix("file://")).inputStream()

    private fun copyIn(path: String, to: File, bytes: Long) {
        openOf(path)?.use { from -> to.outputStream().use { from.copyTo(it) } }
        if (to.length() != bytes) throw IOException("it couldn't be read whole: ${to.length()} of $bytes bytes")
    }

    /** The files made on the way, in the app's own cache. */
    private class Work(val dir: File, private val tag: String) {
        fun file(name: String) = File(dir, "${tag}_$name")
        fun clear() {
            dir.listFiles { file -> file.name.startsWith(tag) }?.forEach { it.delete() }
        }
    }

    private companion object {
        const val TAG = "SongShrinker"
        const val OPUS_KBPS = 192
        const val OPUS_RATE_HZ = 48_000
        const val MIN_SECONDS = 1.0
        const val SAME_LENGTH_S = 0.05
        const val SPARE_BYTES = 100L * 1024 * 1024
        val THEIR_OWN = setOf(MusicSource.LOCAL, MusicSource.CLOUD, MusicSource.DEVICE)
    }
}
