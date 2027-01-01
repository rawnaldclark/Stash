package com.stash.data.download.shrink

import com.stash.data.download.lossless.FlacRateLimit
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream

/** What a FLAC says of itself at its start (STREAMINFO). [frames] is 0 where it doesn't say how long it is. */
internal data class FlacHead(val format: FlacRateLimit.Format, val channels: Int, val frames: Long) {
    val seconds: Double get() = frames.toDouble() / format.rateHz

    companion object {
        private const val STREAM_INFO = 0
        private const val PICTURE = 6
        private const val FRONT_COVER = 3

        /** No cover is this big; a length that says so is a broken file's. */
        private const val MAX_PICTURE_BYTES = 32 * 1024 * 1024

        fun read(file: File): FlacHead? = file.inputStream().buffered().use(::read)

        /** Null for anything that isn't a FLAC. */
        fun read(input: InputStream): FlacHead? = orNull {
            val data = DataInputStream(input)
            if (data.readInt() != 0x664C6143) return null // "fLaC"
            if (data.readUnsignedByte() and 0x7F != STREAM_INFO) return null
            data.skipFully(3 + 10) // the block's length; block and frame sizes
            val packed = data.readLong() // 20 bits of rate, 3 of channels, 5 of depth, 36 of frames
            val rate = (packed ushr 44).toInt()
            val channels = (packed ushr 41 and 0x7).toInt() + 1
            val bits = (packed ushr 36 and 0x1F).toInt() + 1
            if (rate <= 0) null else FlacHead(FlacRateLimit.Format(rate, bits), channels, packed and 0xF_FFFF_FFFFL)
        }

        fun cover(file: File): ByteArray? = file.inputStream().buffered().use(::cover)

        /** The picture in the file as it is there (JPEG or PNG, mostly): its front cover, else the first one; null when it has none. */
        fun cover(input: InputStream): ByteArray? = orNull {
            val data = DataInputStream(input)
            if (data.readInt() != 0x664C6143) return null
            var first: ByteArray? = null
            var last = false
            while (!last) {
                val head = data.readInt()
                val length = head and 0xFFFFFF
                if (head ushr 24 and 0x7F == PICTURE) {
                    val kind = data.readInt()
                    data.skipFully(data.readInt()) // its type's name
                    data.skipFully(data.readInt()) // its description
                    data.skipFully(16) // width, height, depth, colours
                    val size = data.readInt()
                    if (size !in 1..MAX_PICTURE_BYTES) return first
                    val picture = ByteArray(size).also(data::readFully)
                    if (kind == FRONT_COVER) return picture
                    first = first ?: picture
                } else {
                    data.skipFully(length)
                }
                last = head < 0
            }
            first
        }

        private inline fun <T> orNull(read: () -> T?): T? = try {
            read()
        } catch (_: EOFException) {
            null
        }

        private fun DataInputStream.skipFully(bytes: Int) {
            if (bytes < 0) throw EOFException()
            var left = bytes
            while (left > 0) {
                val skipped = skipBytes(left)
                if (skipped > 0) left -= skipped else { readByte(); left-- }
            }
        }
    }
}
