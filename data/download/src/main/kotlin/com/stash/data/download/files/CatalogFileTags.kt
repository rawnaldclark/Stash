package com.stash.data.download.files

import com.stash.core.model.CatalogDetails
import com.stash.core.model.CatalogDisplay
import com.stash.core.model.Track
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * The tags of a file downloaded from a trusted catalog (Tidal, the user's own Qobuz, an official
 * add-on): the catalog's own title, artist and album ([details]), and which source gave the file
 * ([source], written as the [CatalogDisplay.FILE_TAG] comment that marks the file).
 *
 * The FILE says what its audio is; the song's row keeps its own words. So a row a sync named
 * "Artist - Song (Official Video)" still downloads to a FLAC tagged "Song" by "Artist" on its
 * album, which is what the player shows while that file plays and what another app or a computer
 * reads from it.
 */
data class CatalogFileTags(val source: String, val details: CatalogDetails) {

    /** [track] with the catalog's title, its artist and its album when it gave them: what the file is tagged with. */
    fun over(track: Track): Track = track.copy(
        title = details.title,
        artist = details.artist.ifBlank { track.artist },
        album = details.album?.takeIf { it.isNotBlank() } ?: track.album,
    )

    companion object {
        /** The tags for a download from [source] that came with [details]; null when it came with none. */
        fun of(source: String?, details: CatalogDetails?): CatalogFileTags? =
            if (details == null || source.isNullOrBlank()) null else CatalogFileTags(source, details)

        /** The extension the marker can be written to and read back from: a Vorbis comment, in a FLAC file. */
        fun marks(extension: String): Boolean = extension.equals("flac", ignoreCase = true)
    }
}

/**
 * Reads back the catalog tags of a FLAC file Stash downloaded ([CatalogFileTags]), so that a later
 * tag pass over the file (the catalogue lookup a busy download left owed, the background re-tag)
 * writes them again rather than the row's words over them.
 *
 * Only the VORBIS_COMMENT block of a file that starts as FLAC is read: block headers are walked,
 * nothing else is loaded. A file with no marker, another kind of file, or one that can't be read
 * gives null, and the pass tags it from its row as it always did.
 */
internal object FlacCatalogTagReader {

    private const val TYPE_VORBIS_COMMENT = 4

    /** The largest comment block read: a cover kept as a comment can make one big, and such a file is not ours to parse whole. */
    private const val MAX_COMMENT_BYTES = 4 * 1024 * 1024

    /** Most blocks walked before giving up on a corrupt file. */
    private const val MAX_BLOCKS = 128

    fun read(file: File): CatalogFileTags? {
        if (!file.extension.equals("flac", ignoreCase = true) || !file.isFile) return null
        return try {
            RandomAccessFile(file, "r").use { f -> commentBlock(f)?.let(::parse) }
        } catch (e: IOException) {
            null
        }
    }

    /** The bytes of [f]'s VORBIS_COMMENT block, or null when it has none within reach. */
    private fun commentBlock(f: RandomAccessFile): ByteArray? {
        val marker = ByteArray(4)
        if (f.read(marker) != 4 || String(marker, Charsets.ISO_8859_1) != "fLaC") return null
        val header = ByteArray(4)
        repeat(MAX_BLOCKS) {
            if (f.read(header) != 4) return null
            val last = (header[0].toInt() and 0x80) != 0
            val type = header[0].toInt() and 0x7F
            val length = ((header[1].toInt() and 0xFF) shl 16) or ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
            if (type == TYPE_VORBIS_COMMENT) {
                if (length > MAX_COMMENT_BYTES) return null
                val block = ByteArray(length)
                f.readFully(block)
                return block
            }
            if (last) return null
            f.seek(f.filePointer + length)
        }
        return null
    }

    /** The catalog tags in a VORBIS_COMMENT block's bytes; null without the marker or a title. Internal for tests. */
    internal fun parse(block: ByteArray): CatalogFileTags? {
        var p = 0
        fun u32(): Long? {
            if (p + 4 > block.size) return null
            val v = (block[p].toLong() and 0xFF) or ((block[p + 1].toLong() and 0xFF) shl 8) or
                ((block[p + 2].toLong() and 0xFF) shl 16) or ((block[p + 3].toLong() and 0xFF) shl 24)
            p += 4
            return v
        }
        val vendor = u32() ?: return null
        if (p + vendor > block.size) return null
        p += vendor.toInt()
        val count = u32() ?: return null
        var source: String? = null
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var n = 0L
        while (n < count) {
            val len = u32() ?: break
            if (p + len > block.size) break
            val entry = String(block, p, len.toInt(), Charsets.UTF_8)
            p += len.toInt()
            n++
            val eq = entry.indexOf('=')
            if (eq <= 0) continue
            val value = entry.substring(eq + 1)
            // Comment names are case-insensitive; the first of a repeated one is the tagger's main value.
            when (entry.substring(0, eq).uppercase()) {
                CatalogDisplay.FILE_TAG -> source = source ?: value
                "TITLE" -> title = title ?: value
                "ARTIST" -> artist = artist ?: value
                "ALBUM" -> album = album ?: value
            }
        }
        if (source.isNullOrBlank()) return null
        return CatalogFileTags.of(source, CatalogDetails.of(title, artist, album))
    }
}
