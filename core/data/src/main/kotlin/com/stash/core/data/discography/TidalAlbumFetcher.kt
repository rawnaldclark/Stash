package com.stash.core.data.discography

import com.stash.core.common.onThisDevice
import com.stash.data.ytmusic.model.AlbumDetail

/**
 * Loads a Tidal album from the Tidal add-on (`GET album/td:<id>`) as the album page shows one. The impl is in
 * data:download, which can see the add-on; this is the seam [com.stash.core.data.cache.AlbumCache] routes through,
 * as it does for [QobuzAlbumFetcher]. Throws [TidalAlbumException] for every failure it can name.
 */
interface TidalAlbumFetcher {
    /** The album [albumId] (digits only, no `td:`), its songs ready to play by their own Tidal ids. */
    suspend fun getAlbum(albumId: String): AlbumDetail

    /** The album the Tidal song [trackId] (digits only) is on: what a `tidal.com/track/<id>` link opens. */
    suspend fun albumIdOfTrack(trackId: String): String
}

/**
 * Why a Tidal album did not load. [reason] picks the words the page says ([plainMessage]); [canRetry] is whether asking
 * again can change it.
 */
class TidalAlbumException(val reason: Reason, cause: Throwable? = null) : RuntimeException("Tidal album: $reason", cause) {
    enum class Reason(val canRetry: Boolean, val message: String) {
        /** No Tidal add-on on this install, or it does not list the album route. */
        NO_ADDON(false, "Tidal isn't set up on this phone, so this album can't open."),

        /** Tidal is switched off in Settings > Add-ons. */
        SWITCHED_OFF(false, "Tidal is switched off in Settings. Turn it on to open this album."),

        /** `not_found`. */
        NOT_FOUND(false, "This Tidal album wasn't found. The link may be old."),

        /** `region_unavailable`. */
        REGION(false, "Tidal does not offer this album here."),

        /** A busy add-on (429/503) or one album it can't read right now (502): later may work. */
        BUSY(true, "Tidal is busy right now. Try again in a moment."),

        /** The add-on is not loaded yet (a cold start, before the signed config applied): moments later it is. */
        LOADING(true, "Tidal is still starting up. Try again in a moment."),

        /** The add-on's stored manifest does not list this route yet and a fresh read did not change that. */
        UPDATING(true, "Tidal is updating. Try again in a moment."),

        /** The album came back with no songs. */
        EMPTY(false, "This album has no songs Tidal can play here."),

        /** Download mode: fully offline, nothing streams. Retry works once streaming is on. */
        OFFLINE(true, "Tidal albums need streaming. Switch to Stream mode to open this album."),

        /** No answer, a broken answer, anything else. */
        FAILED(true, "Check your connection and try again."),
    }

    val canRetry: Boolean get() = reason.canRetry
    val plainMessage: String get() = reason.message.onThisDevice()
}
