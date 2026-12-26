package com.stash.data.download.files

import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * The app's own reader for an Ogg file's cover (an Opus or Vorbis file's METADATA_BLOCK_PICTURE), which
 * the embedder hands back to a re-tag and the cover keeper falls back to when Android's reader finds
 * nothing. Built Ogg pages, no ffmpeg: runs on any JVM, CI's included.
 */
class OggCoverReaderTest {

    @get:Rule val tmp = TemporaryFolder()

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4, 5, 0xFF.toByte(), 0xD9.toByte())

    @Test fun `an Opus file's cover is read`() = runTest {
        val file = tmp.newFile("song.opus").apply { writeBytes(OggFixture.opus(cover = jpeg)) }

        assertThat(OggCoverReader.read(file)).isEqualTo(jpeg)
    }

    @Test fun `an Ogg Vorbis file's cover is read`() = runTest {
        val file = tmp.newFile("song.ogg").apply { writeBytes(OggFixture.vorbis(cover = jpeg)) }

        assertThat(OggCoverReader.read(file)).isEqualTo(jpeg)
    }

    @Test fun `an Opus file with no cover, or a file that isn't Ogg, or one that is gone, is null`() = runTest {
        val bare = tmp.newFile("bare.opus").apply { writeBytes(OggFixture.opus(cover = null)) }
        val notOgg = tmp.newFile("song.m4a").apply { writeBytes(ByteArray(64) { 7 }) }
        val damaged = tmp.newFile("cut.opus").apply { writeBytes(OggFixture.opus(cover = jpeg).copyOf(40)) }

        assertThat(OggCoverReader.read(bare)).isNull()
        assertThat(OggCoverReader.read(notOgg)).isNull()
        assertThat(OggCoverReader.read(damaged)).isNull()
        assertThat(OggCoverReader.read(tmp.root.resolve("gone.opus"))).isNull()
    }

    @Test fun `the keeper falls back to it when Android's reader finds nothing in an Opus file`() = runTest {
        val file = tmp.newFile("song.opus").apply { writeBytes(OggFixture.opus(cover = jpeg)) }
        val reads = mutableListOf<String>()
        val sources = DeviceCoverSources(
            context = mockk(relaxed = true),
            albumArtCache = mockk(relaxed = true),
            scaler = mockk(relaxed = true),
            androidReader = { reads += it; null },
        )

        assertThat(sources.embedded(file.absolutePath)).isEqualTo(jpeg)
        assertThat(reads).containsExactly(file.absolutePath)
    }

    @Test fun `Android's reader wins when it finds the picture`() = runTest {
        val file = tmp.newFile("song.opus").apply { writeBytes(OggFixture.opus(cover = jpeg)) }
        val android = byteArrayOf(9, 9, 9)
        val sources = DeviceCoverSources(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), androidReader = { android })

        assertThat(sources.embedded(file.absolutePath)).isEqualTo(android)
    }

    @Test fun `a file with no picture for either reader is null`() = runTest {
        val file = tmp.newFile("bare.opus").apply { writeBytes(OggFixture.opus(cover = null)) }
        val sources = DeviceCoverSources(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), androidReader = { null })

        assertThat(sources.embedded(file.absolutePath)).isNull()
        assertThat(sources.embedded("file://" + file.absolutePath)).isNull()
    }
}

/** Minimal Ogg Opus / Vorbis files (CRC left 0: the app's parser doesn't check it). */
internal object OggFixture {

    fun opus(cover: ByteArray?, title: String = "Song"): ByteArray {
        val head = bytes { ascii("OpusHead"); u8(1); u8(2); u8(0x38); u8(0x01); u32le(48000); u8(0); u8(0); u8(0) }
        val tags = bytes { ascii("OpusTags"); write(comments(title, cover)) }
        return page(5, 0, 0, head, headerType = 2) + page(5, 1, 0, tags) + page(5, 2, 48_000L * 3, ByteArray(200), headerType = 4)
    }

    fun vorbis(cover: ByteArray?, title: String = "Song"): ByteArray {
        val id = bytes { u8(1); ascii("vorbis"); u32le(0); u8(2); u32le(44100); u32le(0); u32le(128000); u32le(0); u8(0); u8(1) }
        val comment = bytes { u8(3); ascii("vorbis"); write(comments(title, cover)); u8(1) }
        return page(6, 0, 0, id, headerType = 2) + page(6, 1, 0, comment) + page(6, 2, 44_100L * 3, ByteArray(200), headerType = 4)
    }

    private fun comments(title: String, cover: ByteArray?): ByteArray {
        val kv = mutableListOf("TITLE=$title", "ARTIST=Artist")
        if (cover != null) {
            val block = bytes {
                u32be(3); u32be(10); ascii("image/jpeg"); u32be(0); u32be(0); u32be(0); u32be(24); u32be(0)
                u32be(cover.size.toLong()); write(cover)
            }
            kv += "METADATA_BLOCK_PICTURE=" + Base64.getEncoder().encodeToString(block)
        }
        return bytes {
            val vendor = "test".toByteArray()
            u32le(vendor.size.toLong()); write(vendor)
            u32le(kv.size.toLong())
            kv.forEach { val b = it.toByteArray(Charsets.UTF_8); u32le(b.size.toLong()); write(b) }
        }
    }

    /** One page carrying [packet] (under 255*255 bytes). */
    private fun page(serial: Long, seq: Long, granule: Long, packet: ByteArray, headerType: Int = 0) = bytes {
        val lacing = bytes {
            var left = packet.size
            while (left >= 255) { u8(255); left -= 255 }
            u8(left)
        }
        ascii("OggS"); u8(0); u8(headerType); u64le(granule); u32le(serial); u32le(seq); u32le(0)
        u8(lacing.size); write(lacing)
        write(packet)
    }

    private fun bytes(block: ByteArrayOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().apply(block).toByteArray()

    private fun ByteArrayOutputStream.ascii(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))
    private fun ByteArrayOutputStream.u8(v: Int) = write(v and 0xFF)
    private fun ByteArrayOutputStream.u32be(v: Long) { u8((v shr 24).toInt()); u8((v shr 16).toInt()); u8((v shr 8).toInt()); u8(v.toInt()) }
    private fun ByteArrayOutputStream.u32be(v: Int) = u32be(v.toLong())
    private fun ByteArrayOutputStream.u32le(v: Long) { u8(v.toInt()); u8((v shr 8).toInt()); u8((v shr 16).toInt()); u8((v shr 24).toInt()) }
    private fun ByteArrayOutputStream.u32le(v: Int) = u32le(v.toLong())
    private fun ByteArrayOutputStream.u64le(v: Long) { u32le(v and 0xFFFFFFFFL); u32le(v ushr 32) }
}
