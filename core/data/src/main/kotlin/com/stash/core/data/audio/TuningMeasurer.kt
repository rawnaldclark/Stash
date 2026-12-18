package com.stash.core.data.audio

import com.stash.core.model.tuning.TuningEstimator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Measures a downloaded file's own tuning (true tuning, spec 2026-11-21 §3.1): ffmpeg decodes it to mono
 * [RATE] Hz floats on its stdout, and [TuningEstimator.Meter] reads them as they arrive, so the file is never held
 * in memory. The estimator needs nothing above 2 kHz, and at this rate it does a quarter of the work.
 *
 * One whole file at a time ([mutex]): a decode takes a whole core.
 *
 * [measurePiece] reads twenty seconds from inside a song instead (a file, or a stream's URL) and doesn't queue
 * behind the whole files: it is what a song that is about to start waits for.
 */
@Singleton
class TuningMeasurer @Inject constructor(
    private val bridge: FFmpegBridge,
) {
    private val mutex = Mutex()

    sealed class Result {
        /**
         * What the file reads as. A low [confidence] is still a measurement: the song has no steady pitch to find
         * (speech, drums) or two tunings at once, and measuring it again would say the same.
         */
        data class Measured(val cents: Float, val confidence: Float) : Result()

        /** The file couldn't be decoded. [reason] is for the log. */
        data class Failed(val reason: String) : Result()
    }

    /** Never throws but for cancellation: a cancelled measurement is not a broken file. */
    suspend fun measure(file: File): Result = mutex.withLock {
        decode(listOf("-i", file.absolutePath))
    }

    /**
     * Reads [PIECE_SECONDS] of [input] (a file's path, or an http(s) URL ffmpeg opens itself) from [startSeconds]
     * in. Cancelling it stops ffmpeg, and with it the download. Never throws but for cancellation.
     *
     * Why a piece from inside the song, and why this long: on the owner's corpus (19 songs) twenty seconds from a
     * quarter of the way in read within 3 cents of the whole song for every song the piece was sure of (16 of 19;
     * median 0.9, 90th percentile 2.3, worst 2.9). The first twenty seconds were up to 19 cents out (intros), and
     * ten-second pieces up to 15.
     *
     * @param network [input] is a URL: ffmpeg gets the player's user agent and gives up on a connection that
     *   stalls, rather than hold a song's start for it.
     */
    suspend fun measurePiece(input: String, startSeconds: Double, network: Boolean): Result {
        val source = buildList {
            if (network) {
                add("-user_agent"); add(STREAM_USER_AGENT)
                add("-rw_timeout"); add(NETWORK_STALL_US.toString())
            }
            add("-ss"); add(String.format(java.util.Locale.US, "%.3f", startSeconds.coerceAtLeast(0.0)))
            add("-t"); add(PIECE_SECONDS.toString())
            add("-i"); add(input)
        }
        // ffmpeg's error text names its input: a stream's signed link stays out of the log.
        return decode(source, nameInput = !network)
    }

    /** Decodes what [source] (ffmpeg's input arguments) names to mono floats and reads their tuning. */
    private suspend fun decode(source: List<String>, nameInput: Boolean = true): Result {
        val meter = TuningEstimator.Meter(RATE)
        val floats = FloatArray(BLOCK / 4)
        // A read can end mid-sample: the odd bytes wait here for the next block.
        val carry = ByteArray(4)
        var carried = 0
        var samples = 0L
        val args = listOf("-nostats", "-hide_banner", "-v", "error") + source +
            listOf("-vn", "-ac", "1", "-ar", RATE.toString(), "-f", "f32le", "-")
        try {
            bridge.streamStdout(args) { bytes, length ->
                var at = 0
                if (carried > 0) {
                    while (carried < 4 && at < length) carry[carried++] = bytes[at++]
                    if (carried < 4) return@streamStdout
                    floats[0] = ByteBuffer.wrap(carry).order(ByteOrder.LITTLE_ENDIAN).float
                    meter.add(floats, 1)
                    samples++
                    carried = 0
                }
                val whole = (length - at) / 4
                var done = 0
                while (done < whole) {
                    val count = minOf(floats.size, whole - done)
                    ByteBuffer.wrap(bytes, at + done * 4, count * 4).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats, 0, count)
                    meter.add(floats, count)
                    done += count
                }
                samples += whole
                at += whole * 4
                while (at < length) carry[carried++] = bytes[at++]
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.Failed(if (nameInput) "ffmpeg failed: ${e.message?.take(300)}" else "ffmpeg could not read the stream")
        }
        if (samples == 0L) return Result.Failed("no audio decoded")
        val read = meter.result()
        return Result.Measured(cents = read.cents.toFloat(), confidence = read.confidence.toFloat())
    }

    companion object {
        private const val RATE = 11_025
        private const val BLOCK = 1 shl 16

        /** How much of a song [measurePiece] reads. */
        const val PIECE_SECONDS = 20

        /** Where in a song of [durationMs] the piece starts: a quarter in, or a minute in when the length isn't known. */
        fun pieceStartSeconds(durationMs: Long?): Double =
            if (durationMs != null && durationMs > 0) durationMs / 1000.0 * 0.25 else 60.0

        /** A piece is believed from this confidence up (the corpus numbers above are for it). */
        const val PIECE_CONFIDENCE = 0.7f

        /** The user agent the player's own stream requests carry (StreamingMediaSourceFactory). */
        private const val STREAM_USER_AGENT = "Stash/0.9.26"

        /** A stream connection silent for this long is given up, in microseconds. */
        private const val NETWORK_STALL_US = 4_000_000L
    }
}
