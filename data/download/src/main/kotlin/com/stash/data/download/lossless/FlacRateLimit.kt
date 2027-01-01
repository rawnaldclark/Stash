package com.stash.data.download.lossless

import android.util.Log
import com.stash.core.data.audio.FFmpegBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Holds a downloaded FLAC to the quality the listener picked ([LosslessSourcePreferences.rateCeiling]).
 *
 * A source can't be asked for it: Tidal gives its best version or CD, nothing between, and the relay
 * that serves phones today gives its best only. So the best is downloaded, and one above the pick is
 * brought down here, with the ffmpeg the app already carries: 96 kHz becomes 48 for a listener with
 * Hi-Res 48, not the CD version. The rate stays in its own family where the pick has room for it
 * (176.4 becomes 88.2, not 96), so it is divided by a whole number.
 *
 * It never costs a song: where the conversion fails, the file stays as it was downloaded.
 */
@Singleton
class FlacRateLimit @Inject constructor(
    private val prefs: LosslessSourcePreferences,
    private val ffmpeg: FFmpegBridge,
) {
    /** Brings [file] down in place, where it is a FLAC above the pick. Anything else is left as it is. */
    suspend fun apply(file: File) {
        val tier = prefs.rateCeilingNow()
        if (tier == LosslessQualityTier.MAX) return
        val has = withContext(Dispatchers.IO) { runCatching { formatOf(file) }.getOrNull() } ?: return
        val wanted = targetFor(has, tier) ?: return
        val converted = File(file.parentFile, "${file.nameWithoutExtension}.rate.flac")
        try {
            ffmpeg.runWithStderrCapture(buildArgs(file, converted, wanted))
            withContext(Dispatchers.IO) {
                // The file is replaced only by one that is what was asked for.
                if (formatOf(converted) != wanted) throw IOException("the converted file is not $wanted")
                if (!converted.renameTo(file)) {
                    converted.copyTo(file, overwrite = true)
                }
            }
            Log.i(TAG, "brought ${has.rateHz} Hz/${has.bits} bit down to ${wanted.rateHz} Hz/${wanted.bits} bit for ${tier.name}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "could not bring ${has.rateHz} Hz down to ${wanted.rateHz} Hz; kept as downloaded: ${e.message?.take(300)}")
        } finally {
            runCatching { converted.delete() }
        }
    }

    /** A FLAC's own sample rate and bit depth. */
    data class Format(val rateHz: Int, val bits: Int)

    companion object {
        private const val TAG = "FlacRateLimit"
        private const val CD_BITS = 16
        private const val MAX_BITS = 24

        /** What the start of a FLAC says it is (STREAMINFO, always its first block); null for any other file. */
        internal fun formatOf(file: File): Format? {
            val head = ByteArray(22)
            val read = file.inputStream().use { input ->
                var n = 0
                while (n < head.size) {
                    val got = input.read(head, n, head.size - n)
                    if (got < 0) break
                    n += got
                }
                n
            }
            if (read < head.size || String(head, 0, 4, Charsets.ISO_8859_1) != "fLaC" || (head[4].toInt() and 0x7F) != 0) return null
            fun at(i: Int) = head[i].toInt() and 0xFF
            // 20 bits of rate, 3 of channels, 5 of bit depth (less one), from byte 18.
            val rate = (at(18) shl 12) or (at(19) shl 4) or (at(20) shr 4)
            val bits = (((at(20) and 0x01) shl 4) or (at(21) shr 4)) + 1
            return if (rate > 0) Format(rate, bits) else null
        }

        /** What a file that [has] this format should be for [tier]; null where it is within it already. */
        internal fun targetFor(has: Format, tier: LosslessQualityTier): Format? {
            val maxBits = if (tier == LosslessQualityTier.CD) CD_BITS else MAX_BITS
            if (tier.holds(has.rateHz) && has.bits <= maxBits) return null
            val rate = if (tier.holds(has.rateHz)) has.rateHz else {
                val family = if (has.rateHz % 44_100 == 0) 44_100 else 48_000
                generateSequence(family) { it * 2 }.takeWhile { it <= tier.maxRateHz }.lastOrNull() ?: tier.maxRateHz
            }
            return Format(rate, minOf(has.bits, maxBits))
        }

        /**
         * The resampler is ffmpeg's own at a longer filter than its default: flat to 20 kHz, and what is
         * above the new rate's half is more than 110 dB under where it was (measured on ffmpeg 6.1 with
         * 96 to 48, 192 to 48, 88.2 to 44.1 and 96 to 44.1). Dithered, as bits are dropped. Tags and a
         * cover in the file are copied.
         */
        internal fun resampler(rateHz: Int): String = "aresample=$rateHz:filter_size=128:phase_shift=10:cutoff=0.97"

        /** Brings [input] to [to] in [output]. */
        internal fun buildArgs(input: File, output: File, to: Format): List<String> = buildList {
            addAll(listOf("-v", "error", "-y", "-i", input.absolutePath, "-map", "0", "-c", "copy", "-c:a", "flac", "-af"))
            add("${resampler(to.rateHz)}:output_sample_bits=${to.bits}:dither_method=triangular")
            // FLAC of more than 16 bits is written from 32-bit samples, of which it keeps the stated number.
            if (to.bits <= CD_BITS) addAll(listOf("-sample_fmt", "s16"))
            else addAll(listOf("-sample_fmt", "s32", "-bits_per_raw_sample", to.bits.toString()))
            add(output.absolutePath)
        }
    }
}
