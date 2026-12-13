package com.stash.data.ytmusic.model

import kotlinx.serialization.Serializable

/**
 * Full album detail fetched from InnerTube `browse(albumBrowseId)`.
 *
 * Returned in a single round-trip by [com.stash.data.ytmusic.YTMusicApiClient.getAlbum]
 * and parsed by [com.stash.data.ytmusic.AlbumResponseParser]. Renders the
 * Album Discovery screen: hero (title/artist/year/cover), full tracklist, and
 * the "More by this artist" shelf at the bottom.
 *
 * @property id The album browseId (e.g. `MPREb_…`) — matches the value the caller
 *   passed to `getAlbum`.
 * @property title Album title, or "Unknown album" when the header was malformed.
 * @property artist The artist as the header writes it ("Various Artists" for a
 *   compilation, whose name has no link), or [UNKNOWN_ARTIST] when the header
 *   names none.
 * @property artistId Channel browseId (`UC…`) of the first linked artist, or null
 *   if the header links none (a various-artists compilation).
 * @property thumbnailUrl Square cover art at the largest size the fixture ships;
 *   null when the header is missing its thumbnail block.
 * @property year Release year as a 4-digit string, or null when the subtitle
 *   didn't include a year token (e.g. singles, compilations).
 * @property tracks Full tracklist in InnerTube order. Empty when the
 *   `musicShelfRenderer` is missing (region-block or similar — the parser
 *   returns empty rather than throws).
 * @property moreByArtist "More by this artist" shelf items; may be empty for
 *   compilations or for artists with a single release on YouTube Music.
 */
@Serializable
data class AlbumDetail(
    val id: String,
    val title: String,
    val artist: String,
    val artistId: String?,
    val thumbnailUrl: String?,
    val year: String?,
    val tracks: List<TrackSummary>,
    val moreByArtist: List<AlbumSummary>,
    /** Discs the album has; the page puts a "Disc n" header before each when this is above 1. */
    val discCount: Int = 1,
    /** False when the source listed only the first part of a longer album (a Tidal album past 200 songs). */
    val complete: Boolean = true,
) {
    companion object {
        /** [artist] when the album's header names no artist at all: the album page shows the card's instead. */
        const val UNKNOWN_ARTIST = "Unknown artist"
    }
}
