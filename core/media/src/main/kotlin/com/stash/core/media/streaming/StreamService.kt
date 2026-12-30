package com.stash.core.media.streaming

/**
 * The listener-facing name of the service a stream came from, keyed on
 * [StreamUrl.origin] (carried to Now Playing as `Track.streamOrigin`).
 *
 * qbdlx (the listener's own Qobuz account) serves Qobuz files. Tidal FLAC and
 * Tidal's AAC both resolve with [TidalStreamResolver.ORIGIN].
 *
 * Returns null for no origin (a downloaded or local file has none: the source
 * is not stored) and for an origin with no service a listener would know.
 */
object StreamService {
    const val QOBUZ = "Qobuz"
    const val TIDAL = "Tidal"
    const val JIOSAAVN = "JioSaavn"
    const val YOUTUBE = "YouTube"

    /** "Play my own files first" found the song among the listener's own files. */
    const val OWN_FILE = "Your own file"

    fun displayName(origin: String?): String? = when (origin) {
        // QbdlxStreamResolver's ORIGIN (a private companion), pinned by StreamServiceTest.
        "qbdlx" -> QOBUZ
        TidalStreamResolver.ORIGIN -> TIDAL
        JioSaavnStreamResolver.ORIGIN -> JIOSAAVN
        YouTubeStreamResolver.ORIGIN -> YOUTUBE
        com.stash.core.data.library.OwnFiles.ORIGIN -> OWN_FILE
        else -> null
    }
}
