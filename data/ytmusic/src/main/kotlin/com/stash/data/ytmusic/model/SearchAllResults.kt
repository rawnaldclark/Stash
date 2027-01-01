package com.stash.data.ytmusic.model

import kotlinx.serialization.Serializable

/**
 * One section shown in the sectioned Search results.
 *
 * The Search tab renders up to four sections — Top, Songs, Artists, Albums —
 * in that fixed order. Each section is a discriminated case of this sealed
 * interface so the UI can pattern-match on the kind and render the
 * appropriate composable (tall card, vertical list, horizontal row, etc.).
 */
sealed interface SearchResultSection {
    /** Single tall "Top result" card (either artist or track). */
    data class Top(val item: TopResultItem) : SearchResultSection

    /** Up to 4 inline song rows. */
    data class Songs(val tracks: List<TrackSummary>) : SearchResultSection

    /** Horizontal row of artist avatar cards. */
    data class Artists(val artists: List<ArtistSummary>) : SearchResultSection

    /** Horizontal row of album square cards. */
    data class Albums(val albums: List<AlbumSummary>) : SearchResultSection
}

/**
 * Discriminator for the tall "Top result" card at the top of a search page.
 *
 * InnerTube decides whether the top result is an artist (when the query
 * matches an artist name) or a track (when the query matches a specific
 * song). Both cases are surfaced here so the UI can render either variant.
 */
sealed interface TopResultItem {
    data class ArtistTop(val artist: ArtistSummary) : TopResultItem
    data class TrackTop(val track: TrackSummary) : TopResultItem
}

/**
 * Full result of a Search tab query — an ordered list of sections.
 *
 * An empty [sections] list signals "no results"; the UI should render an
 * appropriate empty-state rather than a blank list.
 *
 * [topAlbum] is YouTube's top-result card when that card is an album. Search's
 * top slot shows artists and tracks only, so it rides alongside the sections
 * for [com.stash.data.ytmusic.YTMusicApiClient.resolveAlbum]: for a new release
 * the card is often the only place a search names the album (#481).
 */
data class SearchAllResults(
    val sections: List<SearchResultSection>,
    val topAlbum: AlbumSummary? = null,
)

/** Minimal artist identity for cards, top-result, and related-artists rows. */
@Serializable
data class ArtistSummary(
    val id: String,
    val name: String,
    val avatarUrl: String?,
)

/**
 * Which catalog an album entry came from. Drives AlbumCache routing + play path. [YOUTUBE_PLAYLIST] is a YouTube
 * Music playlist (`VL…`, Home's Moods & moments) shown on the album page: its songs carry videoIds like an album's,
 * but each keeps its own album and artist. [TIDAL] is an album of the Tidal add-on (a pasted or shared Tidal link): its
 * songs have no videoId, each names its own `td:` id ([TrackSummary.remoteId]).
 */
@Serializable
enum class AlbumSource { YOUTUBE, QOBUZ, QOBUZ_PLAYLIST, YOUTUBE_PLAYLIST, TIDAL }

/**
 * Minimal album identity for horizontal album rows and discography grids.
 *
 * [releaseType] is YouTube's label from a search result or an artist page's
 * card ("Album", "Single", "EP"...), null where the source doesn't say (the
 * artist page's Albums carousel gives the year alone). #481: a single that
 * shares an album's title is a different release. [trackCount] is how many
 * tracks the release has where the source lists it (Qobuz's rows do, and send
 * no release type, so it is how a Qobuz single is told from an album); null
 * otherwise.
 */
@Serializable
data class AlbumSummary(
    val id: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String?,
    val year: String?,
    val source: AlbumSource = AlbumSource.YOUTUBE,
    val releaseType: String? = null,
    val trackCount: Int? = null,
)

/** Minimal playlist identity for the Home discovery playlist row. */
@Serializable
data class PlaylistSummary(
    val id: String,
    val title: String,
    val curator: String,
    val thumbnailUrl: String?,
    val trackCount: Int,
)

/**
 * Minimal track identity for search song rows and artist "Popular" lists.
 *
 * [durationSeconds] is a [Double] to accept fractional values from some
 * InnerTube responses; UI code should round for display.
 *
 * [explicit] is `true` when YouTube Music shows its explicit badge on the row
 * ([com.stash.data.ytmusic.explicitFromBadge]) and null otherwise: YouTube marks
 * explicit songs and leaves clean edits and never-explicit songs alike unmarked.
 *
 * [musicVideoType] is the row's [MusicVideoType] name ("ATV", "OMV", ...) as `tracks.music_video_type`
 * stores it, null when the row doesn't say. A music video's length is the video's, often an
 * edit's: the lossless lookups read the type to know the length is only a hint.
 *
 * [isrc] is the recording's ISRC where the catalog lists it (a Qobuz album or playlist page's
 * tracks), null otherwise (YouTube sends none). It rides into the queue so the lossless sources
 * match that very recording, which matters most on a compilation. In memory only: the album cache
 * keeps pages in memory, and the artist page's disk cache never has one to write.
 */
@Serializable
data class TrackSummary(
    val videoId: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationSeconds: Double,
    val thumbnailUrl: String?,
    val explicit: Boolean? = null,
    val musicVideoType: String? = null,
    val isrc: String? = null,
    /** The catalog's own id for the song where the page plays by it (a Tidal album's `td:<n>`), null otherwise. */
    val remoteId: String? = null,
    /** Its place on its disc, where the source lists it (a Tidal album's songs), null otherwise. */
    val trackNumber: Int? = null,
    /** Its disc, from 1, where the source lists it, null otherwise. */
    val discNumber: Int? = null,
    /** The browse id of [album]'s page where the row links it (the search's "Songs"), null otherwise. */
    val albumId: String? = null,
)

/**
 * Full Artist Profile — populated from a single InnerTube `browse` call.
 *
 * Shelves that don't exist on a given artist page (e.g. a brand-new artist
 * with no albums) surface as empty lists rather than nulls; the UI hides
 * empty rows.
 */
@Serializable
data class ArtistProfile(
    val id: String,
    val name: String,
    val avatarUrl: String?,
    /**
     * The YouTube channel's subscriber count, as YouTube writes it ("290K"). Never shown: it is a
     * different, smaller number than the monthly listeners people compare (Sonic Youth: 290K
     * subscribers, 574K monthly audience, 1.7M on Spotify). Still parsed and cached so a blob this
     * build writes keeps decoding in an older build, whose model requires the field.
     */
    val subscribersText: String?,
    val popular: List<TrackSummary>,
    val albums: List<AlbumSummary>,
    val singles: List<AlbumSummary>,
    val related: List<ArtistSummary>,
    val about: ArtistAbout? = null,
    /**
     * YouTube's monthly audience for the channel (the header's `monthlyListenerCount`, "574K
     * monthly audience"), as a number. The artist page's listener count when Spotify has none.
     * Null when YouTube sends none, and in profiles cached before this field existed.
     */
    val monthlyAudience: Long? = null,
    /**
     * The artist's recent releases dated to the day, from the Qobuz discography merge (YouTube's
     * cards give the year alone). The artist page's Latest releases row tells a release from the
     * last weeks from an older one of the same year by them. Empty when Qobuz doesn't have the
     * artist, before the merge has answered (a cold miss's first paint), and in profiles cached
     * before this field existed.
     */
    val releaseDates: List<DatedRelease> = emptyList(),
)

/**
 * One of an artist's releases with the day it came out, as a catalog that dates releases to the
 * day lists it (Qobuz's `release_date_original`). [date] is ISO, "2026-10-30". [trackCount] tells
 * a single from an album of the same name; null when unknown.
 */
@Serializable
data class DatedRelease(
    val title: String,
    val date: String,
    val trackCount: Int? = null,
)
