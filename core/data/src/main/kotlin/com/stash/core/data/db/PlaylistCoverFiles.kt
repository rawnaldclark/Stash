package com.stash.core.data.db

import java.io.File

/**
 * The cover pictures this phone keeps for playlists, in `files/playlist_covers/`: `<id>.jpg` (older picks) or `<id>-<stamp>.jpg`
 * (every pick and every cover taken from the web account is written to a file of its own, never over another: a reader of the
 * old file can't see it change under it). Whose they are is the place and the name, not one exact file name. One goes when
 * `art_url` stops naming it.
 */
object PlaylistCoverFiles {
    const val DIR = "playlist_covers"

    /** The names of playlist [id]'s cover files (and a half-written `.tmp` of one). */
    fun namesOf(id: Long) = Regex("^$id(-[0-9a-f]+)?\\.jpg(\\.tmp)?$")

    /** A new file name for playlist [id]'s cover: unique, so writing it never touches the one `art_url` names now. */
    fun uniqueName(id: Long): String {
        val rnd = java.util.concurrent.ThreadLocalRandom.current().nextLong() ushr 40
        return "$id-${java.lang.Long.toHexString(System.nanoTime())}${java.lang.Long.toHexString(rnd)}.jpg"
    }

    /** The file [artUrl] names when it is in the cover directory, else null (a web URL, a mosaic). */
    private fun fileOf(artUrl: String?): File? {
        if (artUrl == null || !artUrl.startsWith("file://")) return null
        val f = File(artUrl.substringBefore('?').removePrefix("file://"))
        return f.takeIf { it.parentFile?.name == DIR && it.name.endsWith(".jpg") }
    }

    /** Whether [artUrl] is a picture someone chose for the playlist, not a cover of one of its songs. */
    fun isPicked(artUrl: String?): Boolean = fileOf(artUrl) != null

    /**
     * Deletes the cover file the OLD `art_url` [old] names, unless it is the file [keep] (the new `art_url`) names. Anything that
     * isn't one of this phone's cover files is left.
     */
    fun deleteIfOwn(old: String?, keep: String? = null) {
        val f = fileOf(old) ?: return
        if (fileOf(keep)?.absolutePath == f.absolutePath) return
        runCatching { f.delete() }
    }

    /** Deletes every cover file of playlist [id] in [dir] (the playlist is going). */
    fun deleteAllFor(dir: File, id: Long) {
        val names = namesOf(id)
        runCatching { dir.listFiles { f -> names.matches(f.name) }?.forEach { it.delete() } }
    }
}
