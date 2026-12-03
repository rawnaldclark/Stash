package com.stash.core.media.cast

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
class DashFlattenerTest {

    @get:Rule val tmp = TemporaryFolder()

    private val base = "https://bitchord.test/dash/td/42"
    private val mpdUrl = "$base.mpd"

    // ── MP4 building blocks ─────────────────────────────────────────────

    private fun box(type: String, vararg payload: ByteArray): ByteArray {
        val body = payload.fold(ByteArray(0)) { acc, b -> acc + b }
        return ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(type.toByteArray(Charsets.ISO_8859_1)).put(body).array()
    }

    private fun full(type: String, flags: Int, vararg payload: ByteArray) = box(type, ByteBuffer.allocate(4).putInt(flags).array(), *payload)
    private fun u32(vararg values: Long) = ByteBuffer.allocate(4 * values.size).apply { values.forEach { putInt(it.toInt()) } }.array()

    /** STREAMINFO for 44.1 kHz stereo 16-bit, with [totalSamples] (0: unknown, as MP4 often has it). */
    private fun streamInfo(totalSamples: Long): ByteArray {
        val bits = (44_100L shl 44) or (1L shl 41) or (15L shl 36) or totalSamples
        return ByteBuffer.allocate(34).putShort(4096).putShort(4096).put(ByteArray(6)).putLong(bits).put(ByteArray(16) { 7 }).array()
    }

    private val padding = byteArrayOf(0x81.toByte(), 0, 0, 3, 0, 0, 0) // PADDING, last, 3 bytes

    /** An init segment with a fLaC sample entry whose dfLa says STREAMINFO isn't the last block. */
    private fun flacInit(totalSamples: Long = 0): ByteArray {
        val dfla = full("dfLa", 0, byteArrayOf(0, 0, 0, 34), streamInfo(totalSamples), padding)
        // AudioSampleEntry: 6 reserved, data ref index, 8 reserved, channels, sample size, 4 reserved, rate (0: Tidal's).
        val entry = box("fLaC", ByteArray(6), byteArrayOf(0, 1), ByteArray(8), byteArrayOf(0, 2, 0, 16), ByteArray(4), ByteArray(4), dfla)
        return init(entry)
    }

    private fun init(sampleEntry: ByteArray): ByteArray {
        val stsd = full("stsd", 0, u32(1), sampleEntry)
        val mdhd = full("mdhd", 0, u32(0, 0, 44_100, 0), ByteArray(4))
        val trak = box("trak", box("mdia", mdhd, box("minf", box("stbl", stsd))))
        val trex = full("trex", 0, u32(1, 1, 4096, 0, 0)) // default sample duration 4096
        return box("ftyp", "iso8".toByteArray()) + box("moov", box("mvex", trex), trak)
    }

    /** A media segment: a moof whose trun gives each sample's duration (or relies on trex), then the frames. */
    private fun segment(frames: ByteArray, durations: List<Long>?): ByteArray {
        val tfhd = full("tfhd", 0, u32(1))
        val trun = if (durations != null) {
            full("trun", 0x100, u32(durations.size.toLong()), u32(*durations.toLongArray()))
        } else {
            full("trun", 0, u32(3))
        }
        return box("styp", "msdh".toByteArray()) + box("moof", full("mfhd", 0, u32(1)), box("traf", tfhd, trun)) + box("mdat", frames)
    }

    private fun manifest(codecs: String, segments: Int = 2) = """
        <?xml version="1.0" encoding="UTF-8"?>
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" profiles="urn:mpeg:dash:profile:isoff-main:2011" type="static"
             mediaPresentationDuration="PT0.5S" minBufferTime="PT1S">
          <Period id="0">
            <AdaptationSet id="0" contentType="audio" mimeType="audio/mp4">
              <Representation id="a" codecs="$codecs" bandwidth="1000000" audioSamplingRate="44100">
                <SegmentTemplate timescale="44100" initialization="42/init.mp4" media="42/seg-${'$'}Number${'$'}.mp4" startNumber="1">
                  <SegmentTimeline><S d="8192" r="${segments - 1}"/></SegmentTimeline>
                </SegmentTemplate>
              </Representation>
            </AdaptationSet>
          </Period>
        </MPD>
    """.trimIndent().toByteArray()

    // ── a server that is a map ──────────────────────────────────────────

    /** Serves [byUrl]; a URL in [gone] answers HTTP 404, any other unknown one drops the connection. */
    private class Files(val byUrl: Map<String, ByteArray>, val gone: Set<String> = emptySet()) : DataSource.Factory {
        val requested = mutableListOf<String>()
        override fun createDataSource(): DataSource = object : DataSource {
            private var delegate: ByteArrayDataSource? = null
            override fun addTransferListener(transferListener: TransferListener) = Unit
            override fun open(dataSpec: DataSpec): Long {
                synchronized(requested) { requested += dataSpec.uri.toString() }
                if (dataSpec.uri.toString() in gone) {
                    throw HttpDataSource.InvalidResponseCodeException(404, "Not Found", null, emptyMap(), dataSpec, ByteArray(0))
                }
                val bytes = byUrl[dataSpec.uri.toString()] ?: throw IOException("connection dropped: ${dataSpec.uri}")
                return ByteArrayDataSource(bytes).also { delegate = it }.open(dataSpec)
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int) = delegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
            override fun getUri(): Uri? = delegate?.uri
            override fun close() { delegate?.close() }
        }
    }

    private val frames1 = ByteArray(5_000) { 0x11 }
    private val frames2 = ByteArray(3_000) { 0x22 }

    // ── tests ──────────────────────────────────────────────────────────

    @Test fun `FLAC in MP4 becomes a plain FLAC file with its length filled in`() = runBlocking {
        val files = Files(mapOf(
            mpdUrl to manifest("flac"),
            "$base/init.mp4" to flacInit(),
            "$base/seg-1.mp4" to segment(frames1, durations = listOf(4096, 4096)),
            "$base/seg-2.mp4" to segment(frames2, durations = null), // trex's 4096 for each of 3 samples
        ))
        val out = tmp.newFile("song.part")

        val result = DashFlattener().flatten(mpdUrl, files, out)

        assertThat(result.contentType).isEqualTo("audio/flac")
        val flac = out.readBytes()
        assertThat(result.length).isEqualTo(flac.size.toLong())
        val expected = ByteArrayOutputStream().apply {
            write("fLaC".toByteArray())
            write(byteArrayOf(0x00, 0, 0, 34)) // STREAMINFO, no longer marked last
            write(streamInfo(totalSamples = 5L * 4096))
            write(padding) // the box's last block, still marked last
            write(frames1)
            write(frames2)
        }.toByteArray()
        assertThat(flac).isEqualTo(expected)
        assertThat(CastMediaServer.sniff(flac, flac.size, isArtwork = false)).isEqualTo("audio/flac")
    }

    @Test fun `a known total in STREAMINFO is left alone`() = runBlocking {
        val files = Files(mapOf(
            mpdUrl to manifest("flac", segments = 1),
            "$base/init.mp4" to flacInit(totalSamples = 999),
            "$base/seg-1.mp4" to segment(frames1, durations = listOf(4096)),
        ))
        val out = tmp.newFile("song.part")

        DashFlattener().flatten(mpdUrl, files, out)

        val info = out.readBytes().copyOfRange(8, 8 + 34)
        assertThat(info).isEqualTo(streamInfo(totalSamples = 999))
    }

    @Test fun `another codec is served as its container, init then segments`() = runBlocking {
        val init = init(box("mp4a", ByteArray(28)))
        val seg1 = segment(frames1, durations = listOf(1024))
        val seg2 = segment(frames2, durations = listOf(1024))
        val files = Files(mapOf(
            mpdUrl to manifest("mp4a.40.2"),
            "$base/init.mp4" to init,
            "$base/seg-1.mp4" to seg1,
            "$base/seg-2.mp4" to seg2,
        ))
        val out = tmp.newFile("song.part")

        val result = DashFlattener().flatten(mpdUrl, files, out)

        assertThat(result.contentType).isEqualTo("audio/mp4")
        assertThat(out.readBytes()).isEqualTo(init + seg1 + seg2)
    }

    @Test fun `segments are written in order whatever order they load in`() = runBlocking {
        val segments = (1..9).associate { n -> "$base/seg-$n.mp4" to segment(ByteArray(100) { n.toByte() }, listOf(4096)) }
        val files = Files(mapOf(mpdUrl to manifest("flac", segments = 9), "$base/init.mp4" to flacInit()) + segments)
        val out = tmp.newFile("song.part")

        DashFlattener(parallelDownloads = 4).flatten(mpdUrl, files, out)

        val audio = out.readBytes().let { it.copyOfRange(it.size - 900, it.size) }
        assertThat(audio.toList().chunked(100).map { it.first() }).isEqualTo((1..9).map { it.toByte() })
    }

    @Test fun `a segment that never loads fails the song and leaves no file`() = runBlocking {
        val files = Files(mapOf(
            mpdUrl to manifest("flac"),
            "$base/init.mp4" to flacInit(),
            "$base/seg-1.mp4" to segment(frames1, durations = listOf(4096)),
        ))
        val out = tmp.newFile("song.part")

        val failure = runCatching { DashFlattener().flatten(mpdUrl, files, out) }.exceptionOrNull()

        assertThat(failure).isInstanceOf(IOException::class.java)
        assertThat(out.exists()).isFalse()
        // Tried more than once before giving up.
        assertThat(files.requested.count { it.endsWith("seg-2.mp4") }).isEqualTo(DashFlattener.SEGMENT_ATTEMPTS)
    }

    @Test fun `a segment the server says is gone fails the song at once, without retries`() = runBlocking {
        val files = Files(
            mapOf(mpdUrl to manifest("flac"), "$base/init.mp4" to flacInit(), "$base/seg-1.mp4" to segment(frames1, listOf(4096))),
            gone = setOf("$base/seg-2.mp4"),
        )
        val out = tmp.newFile("song.part")

        val failure = runCatching { DashFlattener().flatten(mpdUrl, files, out) }.exceptionOrNull()

        assertThat(failure).isInstanceOf(HttpDataSource.InvalidResponseCodeException::class.java)
        assertThat(files.requested.count { it.endsWith("seg-2.mp4") }).isEqualTo(1)
        assertThat(out.exists()).isFalse()
    }

    @Test fun `a song in one single file is read through and remuxed like segments`() = runBlocking {
        val single = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" profiles="urn:mpeg:dash:profile:isoff-on-demand:2011" type="static"
                 mediaPresentationDuration="PT0.5S" minBufferTime="PT1S">
              <Period id="0">
                <AdaptationSet id="0" contentType="audio" mimeType="audio/mp4">
                  <Representation id="a" codecs="flac" bandwidth="1000000" audioSamplingRate="44100">
                    <BaseURL>42/song.mp4</BaseURL>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent().toByteArray()
        val whole = flacInit() + segment(frames1, durations = listOf(4096, 4096)) + segment(frames2, durations = null)
        val files = Files(mapOf(mpdUrl to single, "$base/song.mp4" to whole))
        val out = tmp.newFile("song.part")

        val result = DashFlattener().flatten(mpdUrl, files, out)

        assertThat(result.contentType).isEqualTo("audio/flac")
        assertThat(files.requested.count { it.endsWith("song.mp4") }).isEqualTo(1)
        val flac = out.readBytes()
        assertThat(flac.copyOfRange(8, 8 + 34)).isEqualTo(streamInfo(totalSamples = 5L * 4096))
        assertThat(flac.copyOfRange(flac.size - 8_000, flac.size)).isEqualTo(frames1 + frames2)
    }

    @Test fun `encrypted audio is refused`() = runBlocking {
        val files = Files(mapOf(
            mpdUrl to manifest("flac", segments = 1),
            "$base/init.mp4" to init(box("enca", ByteArray(28))),
            "$base/seg-1.mp4" to segment(frames1, durations = listOf(4096)),
        ))
        val out = tmp.newFile("song.part")

        val failure = runCatching { DashFlattener().flatten(mpdUrl, files, out) }.exceptionOrNull()

        assertThat(failure).hasMessageThat().contains("encrypted")
        assertThat(out.exists()).isFalse()
    }

    @Test fun `a song over the size limit is refused`() = runBlocking {
        val files = Files(mapOf(
            mpdUrl to manifest("flac", segments = 1),
            "$base/init.mp4" to flacInit(),
            "$base/seg-1.mp4" to segment(frames1, durations = listOf(4096)),
        ))
        val out = tmp.newFile("song.part")

        val failure = runCatching { DashFlattener(maxBytes = 1_000).flatten(mpdUrl, files, out) }.exceptionOrNull()

        assertThat(failure).isInstanceOf(DashFlattener.UnsupportedDashException::class.java)
        assertThat(out.exists()).isFalse()
    }
}
