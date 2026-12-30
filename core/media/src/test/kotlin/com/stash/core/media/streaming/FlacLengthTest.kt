package com.stash.core.media.streaming

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The length a FLAC's header leaves out, from its last frame (`mornye-no-count.flac`: 12 s at 8 kHz, as FFmpeg copies one out of an MP4). */
class FlacLengthTest {
    private val song = checkNotNull(javaClass.getResourceAsStream("/mornye-no-count.flac")).use { it.readBytes() }

    private fun missing(data: ByteArray) = FlacLength.missing(
        { position, into ->
            (position + into.size <= data.size).also { if (it) data.copyInto(into, 0, position.toInt(), position.toInt() + into.size) }
        },
        data.size.toLong(),
    )

    /** [data] as the player gets it, in reads of [step] bytes. */
    private fun played(data: ByteArray, samples: Long, step: Int): ByteArray {
        val into = ByteArray(data.size + 3)
        for (from in data.indices step step) {
            val count = minOf(step, data.size - from)
            data.copyInto(into, from + 3, from, from + count)
            FlacLength.write(samples, from.toLong(), into, from + 3, count)
        }
        return into.copyOfRange(3, into.size)
    }

    private fun countIn(data: ByteArray): Long =
        (1..4).fold((data[21].toInt() and 0x0f).toLong()) { n, i -> (n shl 8) or (data[21 + i].toLong() and 0xff) }

    @Test fun `the last frame says how long the song is, and the header does from then on`() {
        assertThat(countIn(song)).isEqualTo(0)
        assertThat(missing(song)).isEqualTo(12 * 8_000)

        for (step in listOf(1, 7, 22, 24, 4096, song.size)) {
            val heard = played(song, 96_000, step)
            assertThat(countIn(heard)).isEqualTo(96_000)
            // Nothing else changed: with the count taken out again it is the same file.
            assertThat(heard.also { d -> d[21] = song[21]; (22..25).forEach { d[it] = 0 } }).isEqualTo(song)
        }
        // The half byte beside it (how many bits a sample has) stays as it was, up to the longest count there is.
        val longest = played(song, (1L shl 36) - 1, 5)
        assertThat(countIn(longest)).isEqualTo((1L shl 36) - 1)
        assertThat(longest[21].toInt() and 0xf0).isEqualTo(song[21].toInt() and 0xf0)
    }

    @Test fun `a FLAC that says its length, one that is cut short and any other file are left as they are`() {
        assertThat(missing(played(song, 96_000, song.size))).isNull()
        assertThat(missing(song.copyOf(song.size - 5))).isNull()
        assertThat(missing(song + "TAG".toByteArray() + ByteArray(125))).isNull()
        assertThat(missing(song.copyOf(42))).isNull()
        assertThat(missing(checkNotNull(javaClass.getResourceAsStream("/mornye-pieces.mp4")).use { it.readBytes() })).isNull()
        assertThat(missing(ByteArray(0))).isNull()
    }
}
