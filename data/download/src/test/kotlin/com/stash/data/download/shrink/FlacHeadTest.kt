package com.stash.data.download.shrink

import com.google.common.truth.Truth.assertThat
import com.stash.data.download.lossless.FlacRateLimit.Format
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class FlacHeadTest {
    @Test fun `a FLAC says its rate, depth, channels and length`() {
        for (format in listOf(Format(44_100, 16), Format(48_000, 24), Format(96_000, 24), Format(192_000, 24), Format(352_800, 32))) {
            for (channels in listOf(1, 2, 6, 8)) {
                assertThat(FlacHead.read(flacBytes(format, channels, frames = 8_640_000).inputStream())).isEqualTo(FlacHead(format, channels, 8_640_000))
            }
        }
        // 36 bits of length, which an Int can't hold.
        assertThat(FlacHead.read(flacBytes(Format(44_100, 16), frames = 0xF_FFFF_FFFFL).inputStream())!!.frames).isEqualTo(0xF_FFFF_FFFFL)
        assertThat(FlacHead(Format(48_000, 24), 2, 96_000).seconds).isEqualTo(2.0)
    }

    @Test fun `anything else is not one`() {
        for (bytes in listOf("", "fLaC", "OggS, an Ogg file that goes on for a while, long enough", "ID3 and an MP3 after it, which is long enough too")) {
            assertThat(FlacHead.read(bytes.toByteArray().inputStream())).isNull()
            assertThat(FlacHead.cover(bytes.toByteArray().inputStream())).isNull()
        }
    }

    @Test fun `the front cover is taken, wherever it stands`() {
        val format = Format(44_100, 16)
        val back = picture(kind = 4, "the back")
        val front = picture(kind = 3, "the front")
        val tags = 4 to ByteArray(300) { 7 }
        assertThat(FlacHead.cover(flacBytes(format, blocks = listOf(tags, back, front)).inputStream())!!.decodeToString()).isEqualTo("the front")
        assertThat(FlacHead.cover(flacBytes(format, blocks = listOf(front, back, tags)).inputStream())!!.decodeToString()).isEqualTo("the front")
        assertThat(FlacHead.cover(flacBytes(format, blocks = listOf(back)).inputStream())!!.decodeToString()).isEqualTo("the back")
        assertThat(FlacHead.cover(flacBytes(format, blocks = listOf(tags)).inputStream())).isNull()
    }

    @Test fun `a picture whose length can't be true is no cover`() {
        val lying = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).run {
                writeInt(3); writeInt(0); writeInt(0); write(ByteArray(16)); writeInt(Int.MAX_VALUE)
            }
        }.toByteArray()
        assertThat(FlacHead.cover(flacBytes(Format(44_100, 16), blocks = listOf(6 to lying)).inputStream())).isNull()
    }

    private fun picture(kind: Int, image: String): Pair<Int, ByteArray> = 6 to ByteArrayOutputStream().also { out ->
        DataOutputStream(out).run {
            writeInt(kind)
            writeInt(10); write("image/jpeg".toByteArray())
            writeInt(5); write("cover".toByteArray())
            write(ByteArray(16))
            writeInt(image.length); write(image.toByteArray())
        }
    }.toByteArray()
}

/** The start of a FLAC as its STREAMINFO says it, with [blocks] (type to body) after that, and some bytes of "sound". */
internal fun flacBytes(format: Format, channels: Int = 2, frames: Long = 0, blocks: List<Pair<Int, ByteArray>> = emptyList(), sound: Int = 64): ByteArray =
    ByteArrayOutputStream().also { out ->
        DataOutputStream(out).run {
            write("fLaC".toByteArray())
            writeInt((if (blocks.isEmpty()) 0x80 shl 24 else 0) or 34)
            write(ByteArray(10))
            writeLong((format.rateHz.toLong() shl 44) or ((channels - 1).toLong() shl 41) or ((format.bits - 1).toLong() shl 36) or frames)
            write(ByteArray(16))
            blocks.forEachIndexed { i, (type, body) ->
                writeInt((if (i == blocks.lastIndex) 0x80 shl 24 else 0) or (type shl 24) or body.size)
                write(body)
            }
            write(ByteArray(sound))
        }
    }.toByteArray()
