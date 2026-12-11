package com.stash.core.data.db

import java.io.File

/**
 * The cover pictures this phone keeps for playlists (`files/playlist_covers/<id>.jpg`, or `<id>-<stamp>.jpg` when written by the
 * web-account mirror). One goes when something else takes the playlist's `art_url` over (a mix's rotating mosaic): nobody names
 * the file after that, and it would sit there for good.
 */
object PlaylistCoverFiles {
    private const val DIR = "playlist_covers"

    /** Deletes the file [artUrl] names when it is one of this phone's own cover files; anything else (a web URL, a mosaic) is left. */
    fun deleteIfOwn(artUrl: String?) {
        if (artUrl == null || !artUrl.startsWith("file://")) return
        val f = File(artUrl.substringBefore('?').removePrefix("file://"))
        if (f.parentFile?.name == DIR && f.name.endsWith(".jpg")) runCatching { f.delete() }
    }
}
