package com.stash.core.media.streaming

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The index read from an MP4 in pieces that has none of its own (`mornye-pieces.mp4`: 12 s of FLAC, a piece about every second). */
class FragmentIndexTest {
    private val song = checkNotNull(javaClass.getResourceAsStream("/mornye-pieces.mp4")).use { it.readBytes() }

    private fun indexOf(data: ByteArray, length: Long = data.size.toLong()) = FragmentIndex.of(
        { position, into ->
            (position + into.size <= data.size).also { if (it) data.copyInto(into, 0, position.toInt(), position.toInt() + into.size) }
        },
        length,
    )

    /** Where every box of the type [type] at the top of [data] begins. */
    private fun boxes(data: ByteArray, type: String): List<Long> {
        val found = ArrayList<Long>()
        var at = 0
        while (at + 8 <= data.size) {
            if (String(data, at + 4, 4, Charsets.ISO_8859_1) == type) found += at.toLong()
            at += java.nio.ByteBuffer.wrap(data, at, 4).int
        }
        return found
    }

    @Test fun `every piece is found where it is, and a time leads to the piece it is in`() {
        val index = checkNotNull(indexOf(song))
        assertThat((0 until index.size).map(index::positionOf)).isEqualTo(boxes(song, "moof"))
        assertThat(index.timeUsOf(0)).isEqualTo(0)
        assertThat(index.timeUsOf(index.size - 1)).isIn(com.google.common.collect.Range.closed(9_500_000L, 12_000_000L))

        assertThat(index.at(-5)).isEqualTo(0)
        assertThat(index.at(0)).isEqualTo(0)
        assertThat(index.at(index.timeUsOf(3) - 1)).isEqualTo(2)
        assertThat(index.at(index.timeUsOf(3))).isEqualTo(3)
        assertThat(index.at(Long.MAX_VALUE)).isEqualTo(index.size - 1)
    }

    @Test fun `a file that has an index, is in one piece, is no MP4 or is cut short gets none`() {
        val sidx = byteArrayOf(0, 0, 0, 8) + "sidx".toByteArray()
        val firstPiece = boxes(song, "moof").first().toInt()
        assertThat(indexOf(song.copyOfRange(0, firstPiece) + sidx + song.copyOfRange(firstPiece, song.size))).isNull()
        assertThat(indexOf(song.copyOfRange(0, firstPiece))).isNull()
        assertThat(indexOf("fLaC".toByteArray() + ByteArray(4096))).isNull()
        assertThat(indexOf(song.copyOf(song.size - 400))).isNull()
        assertThat(indexOf(song, song.size + 10_000L)).isNull()
        assertThat(indexOf(ByteArray(0))).isNull()
    }
}
