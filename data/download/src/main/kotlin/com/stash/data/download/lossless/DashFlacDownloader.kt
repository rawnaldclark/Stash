package com.stash.data.download.lossless

import android.util.Log
import com.stash.core.addons.AddonStreamTag
import com.stash.core.data.audio.FFmpegBridge
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.BufferedSink
import okio.buffer
import okio.sink

/**
 * Downloads a DASH-served FLAC (Tidal) to a real `.flac` file.
 *
 * Tidal serves lossless as fragmented MP4 over a DASH manifest with no DRM: the
 * init segment followed by every media segment, byte-concatenated, is a valid
 * fMP4 holding a FLAC stream. We fetch them all from the phone (Tidal's CDN
 * refuses Cloudflare, so the Worker can't do it) into a temp `.mp4`, then let
 * ffmpeg stream-copy the FLAC out into its native container — no re-encode, and
 * the result tags/plays like every other FLAC in the library.
 *
 * All-or-nothing: any segment that still fails after retries, or a remux
 * failure, fails the download and removes partials. An `.mp4` must never land
 * on disk named `.flac`.
 *
 * A song a Mornye extension put together itself comes here for the last step alone ([intoFlac]).
 */
@Singleton
class DashFlacDownloader @Inject constructor(
    private val ffmpeg: FFmpegBridge,
) {
    /**
     * @param client      The caller's fetch client (LosslessUrlDownloader's, with its stall timeouts).
     *   For an add-on's answer it is the add-on media client: the manifest AND every segment URL it
     *   names are then held to the base rules by that client's guard (review-882 B1), so a segment
     *   on the user's own network is refused before any connection is opened.
     * @param maxBytes    The most the segments may add up to (`SourceResult.maxBytes`); null = no ceiling.
     *   Set for an add-on's answer, and then nothing it serves is held in memory past what the
     *   song may still be (review-882 round 2, F3): its manifest is read up to
     *   [MAX_ADDON_MANIFEST_BYTES] and its segment URLs may add up to [MAX_ADDON_PLAN_CHARS];
     *   each segment is read up to what is left of this ceiling and never past
     *   [MAX_ADDON_SEGMENT_BYTES], the read stopping there (round 3, R2: what is left is 58-354 MB
     *   for a whole song). Stash's own Tidal (null) keeps the one bound a segment always had.
     * @param fetchTimeLimitMs  The most the fetch may take: the manifest and every segment, not
     *   the remux after it (review-882 round 3, nit 5). Null = no limit (Stash's own Tidal). When it
     *   runs out the answer is `LosslessUrlDownloader.TookTooLongException`, not logged here: the
     *   caller says it once (nit 4).
     * @param songMs      The song's length in ms; 0 = unknown. A manifest far shorter than it (a
     *   preview, by the downloads' one rule) fails with [LosslessUrlDownloader.PreviewException]
     *   before a segment is fetched.
     * @param onProgress  (segmentsDone, totalSegments) — the init counts as one.
     */
    suspend fun download(
        client: OkHttpClient,
        mpdUrl: String,
        headers: Map<String, String>,
        destination: File,
        maxBytes: Long? = null,
        fetchTimeLimitMs: Long? = null,
        songMs: Long = 0L,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
    ): Result<File> = withContext(Dispatchers.IO) {
        val temp = File(destination.parentFile, "${destination.nameWithoutExtension}.dash.mp4")
        try {
            withFetchTimeLimit(fetchTimeLimitMs) { fetchToTemp(client, mpdUrl, headers, destination, temp, maxBytes, songMs, onProgress) }
                ?: run {
                    runCatching { destination.delete() }
                    return@withContext Result.failure(LosslessUrlDownloader.TookTooLongException())
                }
            if (temp.length() == 0L) throw IOException("dash download produced empty file")

            remux(temp, destination)
            Result.success(destination)
        } catch (e: CancellationException) {
            runCatching { destination.delete() }
            throw e
        } catch (e: Exception) {
            // Message only: an IOException's text can carry a signed URL.
            Log.w(TAG, "dash fetch failed: ${e.javaClass.simpleName}")
            runCatching { destination.delete() }
            Result.failure(e)
        } finally {
            runCatching { temp.delete() }
        }
    }

    /**
     * Turns [song], an MP4 file with FLAC or ALAC in it, into a FLAC file in the same place, with the same sound: a FLAC is
     * copied out of its MP4 as it is, and ALAC is unpacked and packed again as FLAC, which loses nothing either way.
     *
     * What comes out is checked by its own header against what the engine read of [song] ([sampleRateHz], [bitsPerSample],
     * [durationMs]; null or 0 where it could not say): the same rate and depth, and no shorter. Anything else, a broken file
     * included, throws an [IOException] and leaves no file.
     */
    suspend fun intoFlac(song: File, codec: String?, sampleRateHz: Int?, bitsPerSample: Int?, durationMs: Long?): Unit =
        withContext(Dispatchers.IO) {
            if (codec != "flac" && codec != "alac") throw IOException("not a lossless song")
            val mp4 = File(song.parentFile, "${song.nameWithoutExtension}.kept.mp4")
            try {
                runCatching { mp4.delete() }
                if (!song.renameTo(mp4)) throw IOException("the kept song could not be set aside")
                remux(mp4, song, if (codec == "alac") buildAlacToFlacArgs(mp4, song) else buildRemuxArgs(mp4, song))
                val made = FlacHeader.of(song) ?: throw IOException("no FLAC came out")
                val sameSound = (sampleRateHz == null || sampleRateHz <= 0 || made.sampleRateHz == sampleRateHz) &&
                    (bitsPerSample == null || bitsPerSample <= 0 || made.bitsPerSample == bitsPerSample)
                if (!sameSound) throw IOException("the FLAC is ${made.bitsPerSample} bit at ${made.sampleRateHz} Hz, not what the song was")
                // 0 samples: the header does not say (a FLAC copied out as it was sent).
                val madeMs = made.durationMs
                if (madeMs != null && durationMs != null && durationMs > 0 && madeMs < durationMs - SHORTER_MS) {
                    throw IOException("the FLAC is $madeMs ms, shorter than the song's $durationMs ms")
                }
            } catch (e: Throwable) {
                runCatching { song.delete() }
                throw e
            } finally {
                runCatching { mp4.delete() }
            }
        }

    /** What a FLAC file's first block (STREAMINFO) says of it; [samples] is 0 when it does not say how many there are. */
    internal class FlacHeader(val sampleRateHz: Int, val bitsPerSample: Int, val samples: Long) {
        val durationMs: Long? get() = if (samples > 0 && sampleRateHz > 0) samples * 1000 / sampleRateHz else null

        companion object {
            /** Null for a file that does not begin as a FLAC does. */
            fun of(file: File): FlacHeader? = try {
                java.io.DataInputStream(file.inputStream()).use { input ->
                    val head = ByteArray(26)
                    input.readFully(head)
                    val marker = String(head, 0, 4, Charsets.ISO_8859_1) == "fLaC"
                    if (!marker || (head[4].toInt() and 0x7f) != 0) {
                        null
                    } else {
                        // After the block sizes and frame sizes: 20 bits of rate, 3 of channels, 5 of depth, 36 of samples.
                        var bits = 0L
                        for (i in 18..25) bits = (bits shl 8) or (head[i].toLong() and 0xff)
                        FlacHeader((bits ushr 44).toInt(), ((bits ushr 36) and 0x1f).toInt() + 1, bits and 0xf_ffff_ffffL)
                    }
                }
            } catch (e: IOException) {
                null
            }
        }
    }

    /** The manifest, then the init and every segment into [temp], in order. */
    private suspend fun fetchToTemp(
        client: OkHttpClient,
        mpdUrl: String,
        headers: Map<String, String>,
        destination: File,
        temp: File,
        maxBytes: Long?,
        songMs: Long,
        onProgress: (done: Long, total: Long) -> Unit,
    ) {
        // The MPD comes from our own Worker and may carry headers (token); the
        // segment URLs are Tidal-signed and get none — never leak them to the CDN.
        val manifestLimit = if (maxBytes != null) MAX_ADDON_MANIFEST_BYTES else MAX_SEGMENT_BYTES
        val mpd = fetchBytes(client, mpdUrl, headers, manifestLimit, stream = mpdUrl).toString(Charsets.UTF_8)
        val plan = DashManifestParser.parse(mpd, mpdUrl, maxPlanChars = if (maxBytes != null) MAX_ADDON_PLAN_CHARS else null)
        // A preview says so in its own timeline: refused here, before a byte of it is fetched.
        plan.durationMs?.takeIf { com.stash.data.download.isLosslessDurationDegraded(it, songMs) }?.let {
            throw LosslessUrlDownloader.PreviewException(it)
        }
        val urls = listOf(plan.initUrl) + plan.mediaUrls
        val total = urls.size.toLong()

        destination.parentFile?.mkdirs()
        var written = 0L
        temp.sink().buffer().use { sink ->
            urls.forEachIndexed { i, url ->
                currentCoroutineContext().ensureActive()
                // What this segment may be: the read stops there, before it is all in memory.
                val limit = if (maxBytes != null) {
                    val left = maxBytes - written
                    if (left <= 0) throw TooLargeException()
                    minOf(left, MAX_ADDON_SEGMENT_BYTES)
                } else {
                    MAX_SEGMENT_BYTES
                }
                written += fetchWithRetry(
                    client, url, sink, label = if (i == 0) "init" else "segment $i/${total - 1}", limit = limit,
                    stream = mpdUrl,
                )
                if (maxBytes != null && written > maxBytes) throw TooLargeException()
                onProgress(i + 1L, total)
            }
            sink.flush()
        }
    }

    private suspend fun remux(input: File, output: File, args: List<String> = buildRemuxArgs(input, output)) {
        runCatching { output.delete() }
        try {
            ffmpeg.runWithStderrCapture(args)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException("remux failed: ${e.message}", e)
        }
        if (!output.exists() || output.length() == 0L) throw IOException("remux produced no output")
    }

    /**
     * One URL into [sink], retried on I/O errors and 5xx. Each attempt buffers the
     * segment in memory first (Tidal's are ~0.5–2 MB) so a mid-body failure never
     * leaves half a segment appended to the file.
     */
    private suspend fun fetchWithRetry(client: OkHttpClient, url: String, sink: BufferedSink, label: String, limit: Long, stream: String): Long {
        var attempt = 0
        while (true) {
            try {
                val bytes = fetchBytes(client, url, emptyMap(), limit, stream)
                sink.write(bytes)
                return bytes.size.toLong()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                // Cancelled (the time limit, or Stop), the read fails as the cancel closed it: no
                // retry, and no "attempt failed" line for it (review-882 round 3, nit 4).
                currentCoroutineContext().ensureActive()
                // A URL the add-on guard refused stays refused: asking again only asks the add-on's host again.
                val refused = LosslessUrlDownloader.isGuardRefusal(e)
                // Nor is one that was too large any smaller the next time: asking again fetched it all again.
                val retryable = !refused && e !is TooLargeException && (e !is HttpStatusException || e.code >= 500)
                if (!retryable || attempt >= MAX_RETRIES) throw IOException("$label failed: ${e.message}", e)
                attempt++
                Log.d(TAG, "$label attempt $attempt failed (${e.javaClass.simpleName}); retrying")
            }
        }
    }

    /**
     * The body at [url], read no further than [limit] bytes ([TooLargeException] past it).
     * [stream]: the manifest's URL, the stream every request here belongs to. The add-on media
     * client's guard reports a refused segment under it ([AddonStreamTag]); no other client reads it.
     */
    private suspend fun fetchBytes(client: OkHttpClient, url: String, headers: Map<String, String>, limit: Long, stream: String): ByteArray {
        val req = Request.Builder().url(url).get().tag(AddonStreamTag::class.java, AddonStreamTag(stream)).apply {
            for ((k, v) in headers) header(k, v)
        }.build()
        val call = client.newCall(req)
        return coroutineScope {
            // A blocking read ignores coroutine cancellation; cancel the call ourselves.
            val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            try {
                call.execute().use { r ->
                    if (!r.isSuccessful) throw HttpStatusException(r.code)
                    val body = r.body ?: throw IOException("empty body")
                    if (body.contentLength() > limit) throw TooLargeException()
                    // No Content-Length is no promise: read no further than the ceiling.
                    val source = body.source()
                    if (source.request(limit + 1)) throw TooLargeException()
                    val bytes = source.buffer.readByteArray()
                    // A body that ends cleanly short of its stated length is not the segment
                    // (`ResponseBody.bytes()` checked this; over HTTP/2 nothing else does). Appended
                    // as it was, it left a hole in the file (review-882 round 2, n1).
                    val stated = body.contentLength()
                    if (stated != -1L && stated != bytes.size.toLong()) throw IOException("Content-Length and stream length disagree")
                    bytes
                }
            } finally {
                watcher.cancel()
            }
        }
    }

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    /** A manifest or a segment is larger than it may be, or the segments add up to more than the song can be. Never retried. */
    class TooLargeException : IOException("larger than this song can be")

    companion object {
        private const val TAG = "DashFlacDownloader"
        const val MAX_RETRIES = 2
        private const val MAX_SEGMENT_BYTES = 64L * 1024 * 1024

        /** The most an add-on's DASH manifest may weigh. A real one is a few kilobytes. */
        const val MAX_ADDON_MANIFEST_BYTES = 1L * 1024 * 1024

        /**
         * The most one segment of an add-on's DASH may be. Tidal's are 0.5-2 MB, so this is four
         * times the largest; a segment is held twice while it is read (the buffer and its array),
         * so one download holds at most 16 MiB of it, not 128 (review-882 round 3, R2).
         */
        const val MAX_ADDON_SEGMENT_BYTES = 8L * 1024 * 1024

        /**
         * The most an add-on's segment URLs may add up to, in characters (16 MB of strings): 10,000
         * segments of 800-character URLs, longer than any song is.
         */
        const val MAX_ADDON_PLAN_CHARS = 8L * 1024 * 1024

        /** How much shorter than the song a FLAC made from it may be: the two are measured differently. */
        private const val SHORTER_MS = 1_000L

        /**
         * The first audio stream (ALAC) packed again as FLAC, at its own rate and depth. A packet that cannot be read stops
         * it (`-xerror`): ffmpeg would otherwise leave a hole, or an end, and call it done.
         */
        fun buildAlacToFlacArgs(input: File, output: File): List<String> = listOf(
            "-xerror",
            "-y",
            "-i", input.absolutePath,
            "-map", "0:a:0",
            "-c:a", "flac",
            "-vn",
            "-f", "flac",
            output.absolutePath,
        )

        /** Stream-copy the first audio stream (FLAC) out of the fMP4 into a native FLAC container. */
        fun buildRemuxArgs(input: File, output: File): List<String> = listOf(
            "-y",
            "-i", input.absolutePath,
            "-map", "0:a:0",
            "-c:a", "copy",
            "-vn",
            // Explicit muxer: the caller's temp name need not end in .flac.
            "-f", "flac",
            output.absolutePath,
        )
    }
}
