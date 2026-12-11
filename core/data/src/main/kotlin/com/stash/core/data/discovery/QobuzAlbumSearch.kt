package com.stash.core.data.discovery

import com.stash.data.ytmusic.model.AlbumSummary

/**
 * Qobuz's catalog searched for albums, for the Search tab's Albums row: Qobuz lists real
 * releases (compilations, box sets, reissues) that a signed-out YouTube Music search often
 * doesn't name. Impl lives in `data:download` (it needs the qbdlx client) and is bound via
 * Hilt, like [HomeDiscoveryRepository].
 *
 * Unlike Home's rows this one is not fail-soft: a failure throws, and the caller decides
 * what a missing answer means (the Search tab drops Qobuz for that search). A cancelled
 * caller cancels the request on the wire.
 */
fun interface QobuzAlbumSearch {
    /** Qobuz's albums for [query], most relevant first as Qobuz ranks them; [AlbumSummary.source] is QOBUZ. */
    suspend fun searchAlbums(query: String): List<AlbumSummary>
}
