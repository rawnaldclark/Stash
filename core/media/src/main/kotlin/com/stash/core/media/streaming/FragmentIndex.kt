package com.stash.core.media.streaming

/**
 * Where each piece (`moof`) of an MP4 in pieces begins, in the file and in the song.
 *
 * Mornye's Tidal extension puts a song together from its DASH segments: the file has no index of its own (`sidx`), and
 * Media3 cannot seek in one, so a tap anywhere on the seek bar started the song over. The whole file is on the phone, so
 * the index is read from the headers of its boxes; none of the sound is read for it.
 */
internal class FragmentIndex private constructor(private val positions: LongArray, private val timesUs: LongArray) {
    val size: Int get() = positions.size

    /** The last piece that begins at or before [timeUs]; the first one for a time before them all. */
    fun at(timeUs: Long): Int = timesUs.binarySearch(timeUs).let { if (it >= 0) it else (-it - 2).coerceAtLeast(0) }

    fun positionOf(piece: Int): Long = positions[piece]

    fun timeUsOf(piece: Int): Long = timesUs[piece]

    /** A file: fills [into] from [position], and says whether all of it was there. */
    fun interface Bytes {
        fun read(position: Long, into: ByteArray): Boolean
    }

    companion object {
        /** A real `moov` or `moof` of an audio file is a few kilobytes. */
        private const val MOST_HEADER = 4 * 1024 * 1024L

        /** A song in pieces has hundreds; this many is not one. */
        private const val MOST_BOXES = 100_000

        /**
         * The index of the MP4 in [file], [length] bytes long. Null when it is no MP4 in pieces, has an index already, or says
         * something this cannot follow: it is then played as before.
         */
        fun of(file: Bytes, length: Long): FragmentIndex? {
            val positions = ArrayList<Long>()
            val times = ArrayList<Long>()
            var scale = 0L
            var at = 0L
            var boxes = 0
            while (at + 8 <= length) {
                if (++boxes > MOST_BOXES) return null
                val head = ByteArray(minOf(16L, length - at).toInt())
                if (!file.read(at, head)) return null
                val type = type(head, 4)
                if (at == 0L && type != "ftyp" && type != "styp") return null
                var headSize = 8L
                val size = when (val short = u32(head, 0)) {
                    0L -> length - at
                    1L -> if (head.size < 16) return null else u64(head, 8).also { headSize = 16 }
                    else -> short
                }
                if (size < headSize || size > length - at) return null
                when (type) {
                    "sidx" -> return null
                    "moov", "moof" -> {
                        if (size > MOST_HEADER) return null
                        val box = ByteArray((size - headSize).toInt())
                        if (!file.read(at + headSize, box)) return null
                        if (type == "moov") {
                            scale = timescaleOf(box) ?: return null
                        } else {
                            val start = startOf(box) ?: return null
                            if (scale <= 0) return null
                            // Split so that no long song overflows.
                            val us = start / scale * 1_000_000 + start % scale * 1_000_000 / scale
                            if (times.isNotEmpty() && us <= times.last()) return null
                            positions += at
                            times += us
                        }
                    }
                }
                at += size
            }
            return if (positions.isEmpty()) null else FragmentIndex(positions.toLongArray(), times.toLongArray())
        }

        /** The ticks in a second of the file's one track (`trak/mdia/mdhd`); null when it has another number of tracks. */
        private fun timescaleOf(moov: ByteArray): Long? {
            val track = children(moov, 0, moov.size).filter { it.type == "trak" }.singleOrNull() ?: return null
            val media = children(moov, track.from, track.to).firstOrNull { it.type == "mdia" } ?: return null
            val header = children(moov, media.from, media.to).firstOrNull { it.type == "mdhd" } ?: return null
            val at = header.from + if (moov.getOrNull(header.from)?.toInt() == 1) 20 else 12
            return if (at + 4 <= header.to) u32(moov, at).takeIf { it > 0 } else null
        }

        /** When a piece begins, in its track's ticks (`traf/tfdt`). */
        private fun startOf(moof: ByteArray): Long? {
            val track = children(moof, 0, moof.size).filter { it.type == "traf" }.singleOrNull() ?: return null
            val time = children(moof, track.from, track.to).firstOrNull { it.type == "tfdt" } ?: return null
            val long = moof.getOrNull(time.from)?.toInt() == 1
            val at = time.from + 4
            if (at + (if (long) 8 else 4) > time.to) return null
            return (if (long) u64(moof, at) else u32(moof, at)).takeIf { it >= 0 }
        }

        /** A box inside another: its contents are [from] until [to]. */
        private class Box(val type: String, val from: Int, val to: Int)

        private fun children(data: ByteArray, from: Int, to: Int): List<Box> {
            val found = ArrayList<Box>()
            var at = from
            while (at + 8 <= to) {
                val size = u32(data, at)
                if (size < 8 || size > to - at) break
                found += Box(type(data, at + 4), at + 8, at + size.toInt())
                at += size.toInt()
            }
            return found
        }

        private fun type(data: ByteArray, at: Int) = String(data, at, 4, Charsets.ISO_8859_1)

        private fun u32(data: ByteArray, at: Int): Long =
            (0 until 4).fold(0L) { n, i -> (n shl 8) or (data[at + i].toLong() and 0xff) }

        private fun u64(data: ByteArray, at: Int): Long = (u32(data, at) shl 32) or u32(data, at + 4)
    }
}
