package com.stash.core.media.cast

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.dash.manifest.RangedUri
import androidx.media3.exoplayer.dash.manifest.Representation
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile

/**
 * Turns a DASH stream into one file a cast speaker can play (issue #918).
 *
 * Tidal's lossless and hi-res songs (and some add-ons') come as a DASH manifest plus segments. The phone
 * plays those with a DASH source, but the Default Media Receiver only gets a URL on [CastMediaServer],
 * which serves one file's bytes. Handing the speaker the manifest itself doesn't work either: it can't
 * send the headers or use the guarded add-on client, and it couldn't refresh a signed link.
 *
 * So the song is read here, whole, before the speaker is asked for it:
 *  - FLAC in MP4 (Tidal): remuxed into a plain `.flac` stream, `fLaC` and the metadata of the init
 *    segment's `dfLa` box, then every `mdat`'s FLAC frames. A native FLAC file is what every Cast
 *    receiver lists as supported; FLAC inside fragmented MP4 is not.
 *  - Anything else (AAC in MP4, Opus in WebM): the init segment and the media segments, back to back,
 *    which is a valid fragmented file of the manifest's container type.
 *
 * Whole, not streamed while it downloads: the file's length is only known at the end, and a receiver
 * that gets no length can't seek, nor start a handed-over song mid-way. A few seconds of buffering
 * at the start of a song (the next song is read while the current one plays) buys normal range
 * requests for the rest of it.
 *
 * Only on-demand, single-period manifests: a live one has no end, and a multi-period one never
 * reached Stash.
 */
@OptIn(UnstableApi::class)
class DashFlattener(
    /** Segments read at once. Their order in the file is kept whatever order they arrive in. */
    private val parallelDownloads: Int = PARALLEL_DOWNLOADS,
    /** A song larger than this is refused: a 24-bit/192 kHz FLAC of 20 minutes is about 1 GB. */
    private val maxBytes: Long = MAX_BYTES,
) {
    /** The flattened song: [file], played as [contentType], [length] bytes. */
    class Result(val file: File, val contentType: String, val length: Long)

    /** A DASH stream that can't be flattened; [reason] is fixed words, fit for the diagnostics. */
    class UnsupportedDashException(val reason: String) : IOException(reason)

    /**
     * Reads the DASH stream at [mpdUrl] (manifest and segments on [http]) into [out]. On failure [out]
     * is deleted. Cancellable between segments.
     */
    suspend fun flatten(mpdUrl: String, http: DataSource.Factory, out: File): Result = withContext(Dispatchers.IO) {
        try {
            val manifest = runInterruptible { loadManifest(mpdUrl, http) }
            val plan = plan(manifest)
            val remuxer = if (plan.remuxFlac) Mp4FlacRemuxer() else null
            FileOutputStream(out).use { file ->
                val sink = CappedOutputStream(BufferedOutputStream(file, 256 * 1024), maxBytes)
                // Streamed through to the file, never held whole: a single-file song can be hundreds of MB.
                val write = { input: InputStream -> if (remuxer != null) remuxer.feed(input, sink) else input.copyTo(sink) }
                if (plan.singleFile) {
                    runInterruptible { DataSourceInputStream(http.createDataSource(), plan.requests.single()).use { write(it) } }
                } else {
                    download(plan.requests, http) { bytes -> write(ByteArrayInputStream(bytes)) }
                }
                sink.flush()
                if (remuxer != null && !remuxer.hasHeader) throw UnsupportedDashException("no FLAC stream info in the init segment")
                if (remuxer?.hasFrames == false || sink.count == 0L) throw UnsupportedDashException("no audio in the segments")
            }
            remuxer?.totalSamplesPatch()?.let { (offset, bytes) ->
                RandomAccessFile(out, "rw").use { raf -> raf.seek(offset); raf.write(bytes) }
            }
            Result(out, plan.contentType, out.length())
        } catch (e: Throwable) {
            out.delete()
            throw e
        }
    }

    /** What to read, in order, and how to write it. [singleFile]: one request, the whole song in one file. */
    internal class Plan(val requests: List<DataSpec>, val remuxFlac: Boolean, val contentType: String, val singleFile: Boolean)

    internal fun plan(manifest: DashManifest): Plan {
        if (manifest.dynamic) throw UnsupportedDashException("live DASH stream")
        if (manifest.periodCount != 1) throw UnsupportedDashException("DASH stream with ${manifest.periodCount} periods")
        val period = manifest.getPeriod(0)
        val set = period.adaptationSets.firstOrNull { it.type == C.TRACK_TYPE_AUDIO }
            ?: period.adaptationSets.singleOrNull()
            ?: throw UnsupportedDashException("no audio in the DASH manifest")
        // The best one: what the phone's own DASH source would settle on, on a good Wi-Fi.
        val representation = set.representations.maxByOrNull { it.format.bitrate }
            ?: throw UnsupportedDashException("no representation in the DASH manifest")
        val format = representation.format
        val container = format.containerMimeType ?: MimeTypes.AUDIO_MP4
        val isFlac = format.sampleMimeType == MimeTypes.AUDIO_FLAC ||
            format.codecs?.lowercase()?.split(',')?.any { it.trim() == "flac" } == true
        val remuxFlac = isFlac && container == MimeTypes.AUDIO_MP4
        val contentType = if (remuxFlac) MimeTypes.AUDIO_FLAC else container

        val baseUrl = representation.baseUrls.firstOrNull()?.url
            ?: throw UnsupportedDashException("no base URL in the DASH manifest")
        val index = representation.index
        val requests = mutableListOf<DataSpec>()
        val singleFile = representation is Representation.SingleSegmentRepresentation
        if (singleFile) {
            // One file holds it all: init, index and every fragment. Read through once, streamed to the file.
            requests += DataSpec.Builder().setUri(Uri.parse(baseUrl)).build()
        } else {
            index ?: throw UnsupportedDashException("DASH representation without a segment index")
            val periodDurationUs = manifest.getPeriodDurationUs(0)
            val count = index.getSegmentCount(periodDurationUs)
            if (count == C.LENGTH_UNSET.toLong() || count <= 0 || count > MAX_SEGMENTS) {
                throw UnsupportedDashException("DASH stream with an unusable segment count ($count)")
            }
            representation.initializationUri?.let { requests += it.toDataSpec(baseUrl) }
            val first = index.firstSegmentNum
            for (n in first until first + count) requests += index.getSegmentUrl(n).toDataSpec(baseUrl)
        }
        return Plan(requests, remuxFlac, contentType, singleFile)
    }

    private fun RangedUri.toDataSpec(baseUrl: String): DataSpec =
        DataSpec.Builder().setUri(resolveUri(baseUrl)).setPosition(start).setLength(length).build()

    private fun loadManifest(mpdUrl: String, http: DataSource.Factory): DashManifest {
        val uri = Uri.parse(mpdUrl)
        val source = http.createDataSource()
        return DataSourceInputStream(source, DataSpec(uri)).use { DashManifestParser().parse(uri, it) }
    }

    /**
     * Reads [requests] with up to [parallelDownloads] at once and hands each one's bytes to [write] in
     * order. A segment that fails is tried again before the whole song fails.
     */
    private suspend fun download(requests: List<DataSpec>, http: DataSource.Factory, write: (ByteArray) -> Unit) = coroutineScope {
        val pending = ArrayDeque<Deferred<ByteArray>>()
        var next = 0
        fun launchNext() {
            val spec = requests[next++]
            pending.addLast(async(Dispatchers.IO) { fetch(spec, http) })
        }
        while (next < requests.size && pending.size < parallelDownloads) launchNext()
        while (pending.isNotEmpty()) {
            val bytes = pending.removeFirst().await()
            if (next < requests.size) launchNext()
            ensureActive()
            write(bytes)
        }
    }

    private suspend fun fetch(spec: DataSpec, http: DataSource.Factory): ByteArray {
        var attempt = 0
        while (true) {
            try {
                return runInterruptible {
                    val source = http.createDataSource()
                    try {
                        source.open(spec)
                        DataSourceUtil.readToEnd(source)
                    } finally {
                        runCatching { source.close() }
                    }
                }
            } catch (e: IOException) {
                // A 4xx stays a 4xx (an expired or wrong link): only a dropped connection or a 5xx is worth a retry.
                val refused = e is HttpDataSource.InvalidResponseCodeException && e.responseCode in 400..499
                if (refused || ++attempt >= SEGMENT_ATTEMPTS) throw e
                delay(RETRY_DELAY_MS * attempt)
            }
        }
    }

    /** Counts what is written through it, and refuses a song past [max] bytes. */
    private class CappedOutputStream(out: OutputStream, private val max: Long) : FilterOutputStream(out) {
        var count = 0L
            private set

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            count += len
            if (count > max) throw UnsupportedDashException("song larger than ${max / (1024 * 1024)} MB")
            out.write(b, off, len)
        }
    }

    internal companion object {
        const val PARALLEL_DOWNLOADS = 4
        const val SEGMENT_ATTEMPTS = 3
        const val RETRY_DELAY_MS = 500L
        const val MAX_BYTES = 1024L * 1024 * 1024
        const val MAX_SEGMENTS = 20_000L
    }
}

/**
 * FLAC in (fragmented) MP4 to a plain FLAC stream: `fLaC`, the metadata blocks of the `dfLa` box, then
 * each `mdat`'s payload, which is nothing but whole FLAC frames. Fed the song's bytes in order (an init
 * segment, the media segments, or one whole file) as streams of whole top-level boxes. An `mdat` is
 * copied through as it arrives; only the small boxes around it are held in memory.
 *
 * MP4 keeps the song's length in its boxes, not in STREAMINFO, so the stream info often says 0
 * samples ("unknown"). The sample durations of every `trun` are summed, so [totalSamplesPatch] can
 * set it: a receiver then knows the duration and seeks by it.
 */
internal class Mp4FlacRemuxer {
    var hasHeader = false
        private set

    /** Whether any FLAC frames were written. */
    var hasFrames = false
        private set

    /** Where STREAMINFO's total-samples field sits in the output, and whether it says 0. */
    private var streamInfoOffset = -1L
    private var streamInfoSaysUnknown = false
    private var sampleRate = 0
    private var timescale = 0L
    private var trexDefaultDuration = 0L
    private var totalDuration = 0L
    private var durationKnown = true
    private var written = 0L

    /** The bits-per-sample nibble that shares STREAMINFO's byte with the top of total samples. */
    private var streamInfoHighNibble = 0

    /** Writes what the boxes in [input] add to the FLAC stream to [out], until [input] ends. */
    fun feed(input: InputStream, out: OutputStream) {
        val header = ByteArray(16)
        while (readFully(input, header, 0, 8, eofOk = true)) {
            var size = u32(header, 0)
            val type = String(header, 4, 4, Charsets.ISO_8859_1)
            var headerSize = 8
            if (size == 1L) {
                readFully(input, header, 8, 8)
                size = (u32(header, 8) shl 32) or u32(header, 12)
                headerSize = 16
            }
            // Size 0: the box runs to the end of the input (-1: all that is left).
            val payload = if (size == 0L) -1L else size - headerSize
            if (size != 0L && payload < 0) throw IOException("bad $type box size $size")
            when (type) {
                "mdat" -> {
                    if (!hasHeader) throw IOException("FLAC frames before the init segment")
                    val copied = copy(input, out, payload)
                    written += copied
                    if (copied > 0) hasFrames = true
                }
                "moov", "moof" -> {
                    if (payload < 0 || payload > MAX_BOX) throw IOException("$type box of $size bytes")
                    val data = ByteArray((headerSize + payload).toInt())
                    header.copyInto(data, 0, 0, headerSize)
                    readFully(input, data, headerSize, payload.toInt())
                    val box = Box(type, headerSize, data.size)
                    if (type == "moof") readMoof(data, box) else if (!hasHeader) readMoov(data, box, out)
                }
                else -> copy(input, null, payload) // ftyp, styp, sidx, free, emsg: nothing of the FLAC stream
            }
            if (size == 0L) return
        }
    }

    /** Copies [length] bytes of [input] (all that is left, for -1) to [out], or skips them when it is null. */
    private fun copy(input: InputStream, out: OutputStream?, length: Long): Long {
        val buffer = ByteArray(64 * 1024)
        var copied = 0L
        while (length < 0 || copied < length) {
            val want = if (length < 0) buffer.size else minOf(length - copied, buffer.size.toLong()).toInt()
            val n = input.read(buffer, 0, want)
            if (n < 0) {
                if (length < 0) break
                throw EOFException("truncated box")
            }
            out?.write(buffer, 0, n)
            copied += n
        }
        return copied
    }

    /** Fills [length] bytes of [into] from [at]; false at a clean end of [input] before the first byte, when [eofOk]. */
    private fun readFully(input: InputStream, into: ByteArray, at: Int, length: Int, eofOk: Boolean = false): Boolean {
        var done = 0
        while (done < length) {
            val n = input.read(into, at + done, length - done)
            if (n < 0) {
                if (eofOk && done == 0) return false
                throw EOFException("truncated box")
            }
            done += n
        }
        return true
    }

    /** The offset and bytes that fill in STREAMINFO's total samples, or null when it is known or can't be. */
    fun totalSamplesPatch(): Pair<Long, ByteArray>? {
        if (!streamInfoSaysUnknown || !durationKnown || totalDuration <= 0 || timescale <= 0 || sampleRate <= 0) return null
        val samples = totalDuration * sampleRate / timescale
        if (samples <= 0 || samples >= (1L shl 36)) return null
        return streamInfoOffset to byteArrayOf(
            // The byte the 36-bit count starts in: bits per sample above, the count's top 4 bits below.
            (streamInfoHighNibble or ((samples ushr 32) and 0x0F).toInt()).toByte(),
            (samples ushr 24).toByte(),
            (samples ushr 16).toByte(),
            (samples ushr 8).toByte(),
            samples.toByte(),
        )
    }

    private fun readMoov(data: ByteArray, moov: Box, out: OutputStream) {
        for (child in boxes(data, moov.payload, moov.end)) {
            if (child.type == "mvex") {
                boxes(data, child.payload, child.end).firstOrNull { it.type == "trex" }?.let {
                    trexDefaultDuration = u32(data, it.payload + 12)
                }
            }
        }
        val trak = boxes(data, moov.payload, moov.end).filter { it.type == "trak" }
            .firstNotNullOfOrNull { trak -> flacTrack(data, trak) }
            ?: throw IOException("no FLAC track in the init segment")
        timescale = trak.first
        val dfla = trak.second
        // dfLa: a full box (version and flags), then the FLAC metadata blocks as in a .flac file.
        var at = dfla.payload + 4
        val blocks = mutableListOf<IntRange>()
        while (at + 4 <= dfla.end) {
            val length = ((data[at + 1].toInt() and 0xFF) shl 16) or ((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF)
            if (at + 4 + length > dfla.end) throw IOException("truncated dfLa box")
            blocks += at until at + 4 + length
            val last = data[at].toInt() and 0x80 != 0
            at += 4 + length
            if (last) break
        }
        val first = blocks.firstOrNull() ?: throw IOException("empty dfLa box")
        if (data[first.first].toInt() and 0x7F != 0 || first.last - first.first + 1 != 4 + 34) {
            throw IOException("dfLa doesn't start with STREAMINFO")
        }
        out.write(FLAC_MAGIC)
        blocks.forEachIndexed { i, range ->
            val block = data.copyOfRange(range.first, range.last + 1)
            // Exactly the final block says it is the last one, whatever the box said.
            block[0] = if (i == blocks.lastIndex) (block[0].toInt() or 0x80).toByte() else (block[0].toInt() and 0x7F).toByte()
            out.write(block)
        }
        val streamInfo = first.first + 4
        // STREAMINFO: block sizes (2+2), frame sizes (3+3), then 20 bits of sample rate, 3 of channels,
        // 5 of bits per sample and 36 of total samples, the first 4 of them in byte 13's low nibble.
        sampleRate = ((data[streamInfo + 10].toInt() and 0xFF) shl 12) or ((data[streamInfo + 11].toInt() and 0xFF) shl 4) or
            ((data[streamInfo + 12].toInt() and 0xF0) ushr 4)
        streamInfoHighNibble = data[streamInfo + 13].toInt() and 0xF0
        val total = ((data[streamInfo + 13].toLong() and 0x0F) shl 32) or u32(data, streamInfo + 14)
        streamInfoSaysUnknown = total == 0L
        streamInfoOffset = written + FLAC_MAGIC.size + 4 + 13
        written += FLAC_MAGIC.size + blocks.sumOf { it.last - it.first + 1 }
        hasHeader = true
    }

    /** The mdhd timescale and the dfLa box of [trak] when it holds FLAC; null for any other track. */
    private fun flacTrack(data: ByteArray, trak: Box): Pair<Long, Box>? {
        val mdia = child(data, trak, "mdia") ?: return null
        val mdhd = child(data, mdia, "mdhd") ?: return null
        val timescale = if (data[mdhd.payload].toInt() == 1) u32(data, mdhd.payload + 20) else u32(data, mdhd.payload + 12)
        val stsd = child(data, mdia, "minf")?.let { child(data, it, "stbl") }?.let { child(data, it, "stsd") } ?: return null
        // stsd: a full box and an entry count, then the sample entries.
        val entries = boxes(data, stsd.payload + 8, stsd.end)
        val entry = entries.firstOrNull() ?: return null
        if (entry.type == "enca") throw IOException("encrypted audio")
        if (entry.type != "fLaC") return null
        // An AudioSampleEntry's own fields take 28 bytes; its child boxes follow.
        val dfla = boxes(data, entry.payload + 28, entry.end).firstOrNull { it.type == "dfLa" } ?: return null
        return timescale to dfla
    }

    private fun readMoof(data: ByteArray, moof: Box) {
        for (traf in boxes(data, moof.payload, moof.end).filter { it.type == "traf" }) {
            var defaultDuration = trexDefaultDuration
            for (box in boxes(data, traf.payload, traf.end)) {
                when (box.type) {
                    "tfhd" -> {
                        val flags = u32(data, box.payload).toInt() and 0xFFFFFF
                        var at = box.payload + 8 // version/flags, track id
                        if (flags and 0x01 != 0) at += 8
                        if (flags and 0x02 != 0) at += 4
                        if (flags and 0x08 != 0) defaultDuration = u32(data, at)
                    }
                    "trun" -> {
                        val flags = u32(data, box.payload).toInt() and 0xFFFFFF
                        val count = u32(data, box.payload + 4)
                        if (flags and 0x100 == 0) {
                            if (defaultDuration == 0L) durationKnown = false
                            totalDuration += count * defaultDuration
                        } else {
                            var at = box.payload + 8
                            if (flags and 0x01 != 0) at += 4
                            if (flags and 0x04 != 0) at += 4
                            val stride = 4 * listOf(0x100, 0x200, 0x400, 0x800).count { flags and it != 0 }
                            for (i in 0 until count) {
                                if (at + 4 > box.end) { durationKnown = false; break }
                                totalDuration += u32(data, at)
                                at += stride
                            }
                        }
                    }
                }
            }
        }
    }

    private fun child(data: ByteArray, parent: Box, type: String): Box? = boxes(data, parent.payload, parent.end).firstOrNull { it.type == type }

    class Box(val type: String, val payload: Int, val end: Int)

    private fun boxes(data: ByteArray, from: Int, to: Int): Sequence<Box> = sequence {
        var at = from
        while (at + 8 <= to) {
            var size = u32(data, at)
            val type = String(data, at + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) {
                if (at + 16 > to) throw IOException("truncated $type box")
                size = (u32(data, at + 8) shl 32) or u32(data, at + 12)
                header = 16
            } else if (size == 0L) {
                size = (to - at).toLong()
            }
            if (size < header || at + size > to) throw IOException("truncated $type box")
            yield(Box(type, at + header, (at + size).toInt()))
            at += size.toInt()
        }
    }

    private fun u32(data: ByteArray, at: Int): Long =
        ((data[at].toLong() and 0xFF) shl 24) or ((data[at + 1].toLong() and 0xFF) shl 16) or
            ((data[at + 2].toLong() and 0xFF) shl 8) or (data[at + 3].toLong() and 0xFF)

    private companion object {
        val FLAC_MAGIC = byteArrayOf(0x66, 0x4C, 0x61, 0x43) // fLaC

        /** A moov or moof larger than this isn't an audio stream's: refused rather than held in memory. */
        const val MAX_BOX = 16L * 1024 * 1024
    }
}
