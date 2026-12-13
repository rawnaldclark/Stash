package com.stash.data.download.lossless.qbdlx

import com.stash.core.data.discovery.QobuzAlbumSearch
import com.stash.data.ytmusic.model.AlbumSummary
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [QobuzAlbumSearch] over the tokenless catalog ([QbdlxApiClient.searchAlbums]), mapped the way
 * Home maps its Qobuz rows ([toAlbumSummary]), with the edition in the title the way Qobuz's own
 * site shows it: its search answers an album and its deluxe edition under one title, and two
 * cards reading alike would be two guesses. No cache here: the Search tab keeps its own per
 * query, of the whole settled answer.
 */
@Singleton
class QobuzAlbumSearchImpl @Inject constructor(
    private val client: QbdlxApiClient,
) : QobuzAlbumSearch {
    override suspend fun searchAlbums(query: String): List<AlbumSummary> =
        client.searchAlbums(query, limit = SEARCH_LIMIT).map { item ->
            val card = item.toAlbumSummary()
            val version = item.version?.trim().orEmpty()
            if (version.isEmpty() || card.title.contains(version, ignoreCase = true)) card
            else card.copy(title = "${card.title} ($version)")
        }

    internal companion object {
        /** About a row's worth: the Albums row scrolls sideways, and Qobuz ranks well past its first few. */
        const val SEARCH_LIMIT = 10
    }
}
