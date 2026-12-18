package com.stash.data.download.files

import com.stash.data.cloud.tags.RangeReader
import com.stash.data.cloud.tags.TagReader
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * The cover inside an Ogg file (Opus or Vorbis: its METADATA_BLOCK_PICTURE comment), read with the
 * app's own Ogg parser ([TagReader], which the cloud scanner uses), not Android's reader.
 *
 * Two places need it. A re-tag of an Opus file that has no new cover to give must hand the file's own
 * picture back to ffmpeg, which otherwise drops it ([MetadataEmbedder]). And [DownloadedArtKeeper]
 * falls back to it when Android's reader finds no picture in a file that has one.
 *
 * Only a file that starts like an Ogg stream (`OggS`) is parsed; anything else is null at the cost of
 * four bytes. The parser bounds what it reads (the comment packet at 8 MB, the picture at 5 MB, the
 * tail at 64 KB), so a damaged file can't make it read the whole file.
 */
internal object OggCoverReader {

    /** The cover in the Ogg file at [file], or null when it isn't an Ogg file, has none, or can't be read. */
    suspend fun read(file: File): ByteArray? {
        if (!file.isFile) return null
        return try {
            RandomAccessFile(file, "r").use { raf -> read(raf.channel) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Unreadable (gone, no permission): no picture from it.
            null
        }
    }

    /** The cover in the Ogg stream open on [channel] (which must be seekable), or null. The caller closes it. */
    suspend fun read(channel: FileChannel): ByteArray? = try {
        val reader = ChannelRangeReader(channel)
        if (!reader.read(0, OGG_MAGIC.size).contentEquals(OGG_MAGIC)) {
            null
        } else {
            TagReader.read(reader).picture?.bytes?.takeIf { it.isNotEmpty() }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // A damaged file, a read past a budget, a channel that can't seek: no picture from it.
        null
    }

    private val OGG_MAGIC = "OggS".toByteArray(Charsets.US_ASCII)

    /** [RangeReader] over a local file: positional reads, nothing kept between them. */
    private class ChannelRangeReader(private val channel: FileChannel) : RangeReader {
        override val size: Long = channel.size()

        override suspend fun read(offset: Long, length: Int): ByteArray {
            if (offset < 0 || length <= 0 || offset >= size) return ByteArray(0)
            val wanted = minOf(length.toLong(), size - offset).toInt()
            val buffer = ByteBuffer.allocate(wanted)
            var at = offset
            while (buffer.hasRemaining()) {
                val n = channel.read(buffer, at)
                if (n < 0) break
                at += n
            }
            return if (buffer.position() == wanted) buffer.array() else buffer.array().copyOf(buffer.position())
        }
    }
}
