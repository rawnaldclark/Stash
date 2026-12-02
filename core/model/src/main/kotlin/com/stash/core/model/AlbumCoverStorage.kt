package com.stash.core.model

/**
 * Where a downloaded track's cover is kept offline (#928). One setting
 * (Library & Storage → Album cover storage) answers it for the whole app:
 * the download pipeline, the imported-file path and the downloaded-art
 * backfill all consult it before writing anything, so switching it only
 * changes where covers come from — never whether a row can show one.
 */
enum class AlbumCoverStorageMode {
    /**
     * A durable copy of every cover in `filesDir/downloaded_art/`
     * ([com.stash.data.download.files.DownloadedCoverStore]), independent
     * of the audio file. The behaviour this fix shipped with, and the
     * default: an update changes nothing until the user chooses otherwise.
     */
    PERMANENT,

    /**
     * The picture embedded in each downloaded audio file, addressed by
     * [EmbeddedArtSource] — no second copy of the bytes on disk. A file
     * without an embedded picture has no offline cover (it keeps the
     * remote URL online, exactly as before this fix).
     */
    ORIGINAL,

    /**
     * The embedded picture when the file carries one; a durable copy only
     * for files that don't, so every track keeps an offline cover while
     * nothing is duplicated that the file already holds.
     */
    COMBINED,
}

/**
 * A cover address that points INTO a downloaded audio file: the picture
 * embedded in its own tags, written to `tracks.album_art_path` as
 * `"embedded:" + filePathOrUri` when [AlbumCoverStorageMode.ORIGINAL] or
 * [AlbumCoverStorageMode.COMBINED] resolved the cover to the file's own
 * art. The row then holds a working offline address with no second copy
 * of the bytes on disk.
 *
 * The app's image loader turns these into bitmaps (app
 * `EmbeddedArtFetcher`), so library rows, Now Playing, the ambient palette
 * and the widget all draw them through the same Coil pipeline. System
 * media surfaces cannot read them and skip to the remote URL — the same
 * way they treat the `""` checked-and-none sentinel. The address leaves
 * with its audio file: deleting or replacing the track drops it.
 */
object EmbeddedArtSource {
    const val PREFIX = "embedded:"

    /** The address of the picture embedded in [audioPathOrUri] (a plain path or a `content://` row). */
    fun uriFor(audioPathOrUri: String): String = PREFIX + audioPathOrUri

    fun isEmbedded(albumArtPath: String?): Boolean =
        albumArtPath != null && albumArtPath.startsWith(PREFIX)

    /** The audio file the address points into; only meaningful when [isEmbedded]. */
    fun audioPathOf(albumArtPath: String): String = albumArtPath.removePrefix(PREFIX)
}
