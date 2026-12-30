package com.stash.core.media.streaming

/**
 * How many samples a FLAC holds when its header says none (0 is "unknown").
 *
 * FFmpeg copies a FLAC out of an MP4 (Mornye's Amazon extension hands its songs over so) with the header the MP4 had, and
 * many state no count. Media3 cannot seek in such a file: a tap anywhere on the seek bar would start the song over. The file
 * is whole and on the phone, so the count is read from its last frame, which says where in the song it begins.
 */
internal object FlacLength {
    /** `fLaC`, a block's header (4) and the STREAMINFO block (34), which always comes first. */
    private const val HEAD = 42

    /** Where the count is: the low half of this byte and the four after it. */
    private const val COUNT_AT = 21

    /** More than the longest last frame there is (32-bit, two channels, blocks of 16,384 samples). */
    private const val TAIL = 256 * 1024

    /** The count the header of the FLAC in [file], [length] bytes long, should state; null when it states one, or is no FLAC. */
    fun missing(file: FragmentIndex.Bytes, length: Long): Long? {
        val head = ByteArray(HEAD)
        if (length <= HEAD || !file.read(0, head)) return null
        if (head[0] != 'f'.code.toByte() || head[1] != 'L'.code.toByte() || head[2] != 'a'.code.toByte() || head[3] != 'C'.code.toByte()) return null
        if (head[4].toInt() and 0x7f != 0) return null
        if (head[COUNT_AT].toInt() and 0x0f != 0 || (1..4).any { head[COUNT_AT + it].toInt() != 0 }) return null
        val smallest = u16(head, 8)
        val biggest = u16(head, 10)

        val tail = ByteArray(minOf(length - HEAD, TAIL.toLong()).toInt())
        if (!file.read(length - tail.size, tail)) return null
        for (at in tail.size - 8 downTo 0) {
            val frame = Frame.at(tail, at) ?: continue
            // The last frame reaches to the end of the file, and its last two bytes make the whole of it come out as 0.
            if (crc16(tail, at) != 0) continue
            // Counted in samples, or in blocks that are all as long as each other but the last.
            val start = if (frame.inSamples) frame.number else if (smallest == biggest) frame.number * biggest else return null
            return (start + frame.samples).takeIf { it in 1 until (1L shl 36) }
        }
        return null
    }

    /** Writes [samples] into the [count] bytes of a FLAC's beginning that were read from [position] to [at] in [into]. */
    fun write(samples: Long, position: Long, into: ByteArray, at: Int, count: Int) {
        for (i in 0..4) {
            val here = COUNT_AT + i - position
            if (here !in 0 until count) continue
            val part = (samples ushr (8 * (4 - i))).toInt()
            val index = at + here.toInt()
            into[index] = (if (i == 0) (into[index].toInt() and 0xf0) or (part and 0x0f) else part).toByte()
        }
    }

    /** What a frame's header says: where it begins ([number], in samples or in blocks) and how many samples it holds. */
    private class Frame(val number: Long, val inSamples: Boolean, val samples: Int) {
        companion object {
            /** The frame that begins at [at], or null when its header is none (its own check, a CRC-8, says so). */
            fun at(data: ByteArray, at: Int): Frame? {
                fun byte(i: Int): Int = data.getOrNull(at + i)?.let { it.toInt() and 0xff } ?: -1
                if (byte(0) != 0xff || byte(1) and 0xfe != 0xf8 || byte(1) < 0) return null
                val blockCode = byte(2) shr 4
                val rateCode = byte(2) and 0x0f
                if (byte(2) < 0 || blockCode == 0 || rateCode == 15 || byte(3) < 0 || byte(3) shr 4 > 10 || byte(3) and 1 != 0) return null
                // The number is written as UTF-8 writes a character, up to 36 bits long.
                var i = 4
                val first = byte(i++)
                val more = when {
                    first < 0 -> return null
                    first < 0x80 -> 0
                    first < 0xc0 || first == 0xff -> return null
                    else -> Integer.numberOfLeadingZeros(first.inv() and 0xff) - 25
                }
                var number = if (more == 0) first.toLong() else (first and (0x3f shr more)).toLong()
                repeat(more) {
                    val next = byte(i++)
                    if (next < 0 || next and 0xc0 != 0x80) return null
                    number = (number shl 6) or (next and 0x3f).toLong()
                }
                val samples = when (blockCode) {
                    1 -> 192
                    in 2..5 -> 576 shl (blockCode - 2)
                    6 -> byte(i++) + 1
                    7 -> (byte(i++) shl 8 or byte(i++)) + 1
                    else -> 256 shl (blockCode - 8)
                }
                i += when (rateCode) {
                    12 -> 1
                    13, 14 -> 2
                    else -> 0
                }
                if (byte(i) < 0) return null
                var crc = 0
                for (j in 0..i) {
                    crc = crc xor byte(j)
                    repeat(8) { crc = if (crc and 0x80 != 0) (crc shl 1 xor 0x07) and 0xff else crc shl 1 }
                }
                return if (crc == 0) Frame(number, inSamples = byte(1) and 1 == 1, samples) else null
            }
        }
    }

    private fun crc16(data: ByteArray, from: Int): Int {
        var crc = 0
        for (i in from until data.size) {
            crc = crc xor ((data[i].toInt() and 0xff) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1 xor 0x8005) and 0xffff else crc shl 1 }
        }
        return crc
    }

    private fun u16(data: ByteArray, at: Int): Int = (data[at].toInt() and 0xff shl 8) or (data[at + 1].toInt() and 0xff)
}
