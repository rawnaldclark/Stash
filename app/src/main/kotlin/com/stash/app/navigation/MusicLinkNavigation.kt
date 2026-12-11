package com.stash.app.navigation

import androidx.navigation.NavController
import com.stash.core.data.link.MusicLink
import com.stash.core.data.link.MusicLinks
import com.stash.data.ytmusic.model.AlbumSource

/**
 * The album page route a Tidal link opens, or null for a link that is not a Tidal album or song (Spotify, YouTube and
 * the unsupported Tidal kinds go to Add from a link, which says what it can do with them). A song link with no album in
 * it opens with a blank album id: the page finds the album from the song ([highlightTrack]).
 */
internal fun tidalAlbumRoute(link: MusicLink?): SearchAlbumRoute? {
    val (albumId, trackId) = when (link) {
        is MusicLink.TidalAlbum -> link.albumId to link.trackId
        is MusicLink.TidalTrack -> "" to link.trackId
        else -> return null
    }
    return SearchAlbumRoute(
        browseId = albumId,
        title = "Tidal album",
        artist = "",
        thumbnailUrl = null,
        year = null,
        source = AlbumSource.TIDAL,
        highlightTrack = trackId,
    )
}

/** Opens a pasted or shared music link ([url], as `MusicLinks.findUrl` found it): Tidal's on the album page, any other on Add from a link. */
internal fun NavController.openMusicLink(url: String) {
    navigate(tidalAlbumRoute(MusicLinks.find(url)) ?: LinkImportRoute(url))
}
