package com.stash.feature.library

import com.stash.core.model.Playlist
import com.stash.core.model.Track

/**
 * UI state for the Library screen.
 *
 * Artists are split into multi-track (primary) and single-track (collapsed) lists so the UI can
 * show the main library prominently and hide the noise from daily-mix one-off entries behind an
 * expandable section. Albums are saved albums only, so they need no such split.
 */
data class LibraryUiState(
    val activeTab: LibraryTab = LibraryTab.TRACKS,
    val searchQuery: String = "",
    /** Each list's own sort (see [SortList]). */
    val sorts: LibrarySorts = LibrarySorts(),
    val sourceFilter: SourceFilter = SourceFilter.ALL,

    /** Under [SourceFilter.FLAC]: the one sample rate shown, in Hz (see FlacRates.kt); null = any. */
    val flacRate: Int? = null,

    /** Under [SourceFilter.FLAC]: the rates the library's FLACs come in; empty under any other filter. */
    val flacRates: List<Int> = emptyList(),
    val tracks: List<Track> = emptyList(),

    /**
     * Under [SortOrder.GENRE] for Songs: [tracks] cut into one section per genre, in the order [tracks]
     * has (so playing or selecting "all" follows what is on screen). Empty under every other sort.
     */
    val genreSections: List<GenreSection> = emptyList(),
    val playlists: List<Playlist> = emptyList(),

    /** Recently downloaded tracks — feeds the Songs recently-downloaded rail. */
    val recentlyAdded: List<Track> = emptyList(),

    /** Artists with 2+ tracks, in the Artists sort. */
    val artists: List<ArtistInfo> = emptyList(),
    /** Artists with exactly 1 track, collapsed by default. */
    val singleTrackArtists: List<ArtistInfo> = emptyList(),

    /** Saved albums only, one card per album (see [AlbumInfo]). */
    val albums: List<AlbumInfo> = emptyList(),

    val isLoading: Boolean = true,
    val spotifyConnected: Boolean = false,
    val youTubeConnected: Boolean = false,
    val currentlyPlayingTrackId: Long? = null,

    /** Total downloaded songs in the library (unfiltered) — drives the Shuffle hero count. */
    val librarySongCount: Int = 0,

    /** The library holds cloud storage songs: the Cloud filter is offered (hidden otherwise). */
    val hasCloudSongs: Boolean = false,

    /** Stream-only mode: Songs shows online rows too, and the Downloaded/Online filter is offered. */
    val streamingMode: Boolean = false,

    /**
     * Stream only's "In your library" choice for Artists: they, their counts and the pages they
     * open list only the songs Songs lists. Always false in Download, which ignores it. (Albums
     * are saved albums, all in the library already.)
     */
    val libraryOnly: Boolean = false,
)

/** Tabs available in the library browser. LIKED sits between Songs and Playlists. */
enum class LibraryTab { PLAYLISTS, TRACKS, LIKED, ARTISTS, ALBUMS, DEVICE }

/** Source sift for the Liked subcategory: all likes, or one origin. */
enum class LikedFilter { ALL, STASH, SPOTIFY, YOUTUBE, SOUNDCLOUD }

/**
 * The orders a list can be in. Each list offers only the ones that mean something for its rows
 * ([SortList.options]), and names some its own way ([SortList.labelRes]). The names are what is
 * saved ([LibraryPreferencesStore]): never rename one, add new ones at the end.
 */
enum class SortOrder {
    RECENT, ALPHABETICAL, MOST_PLAYED, DURATION, GENRE,

    /** Songs by artist, then album, then title; albums by artist. */
    ARTIST,

    /** Songs by album (then album artist, then title); on an artist's page, the page's own order. */
    ALBUM,

    /** The latest play first; never played last. */
    RECENTLY_PLAYED,

    /** The biggest file first (a song not on the phone has none). */
    FILE_SIZE,

    /** Playlists, artists and albums with the most songs first. */
    MOST_SONGS,

    /** A playlist's page: the playlist's own order, the listener's (Edit order) or the service's. */
    PLAYLIST_ORDER,
}

/**
 * Top-level filter applied to the Tracks tab. Originally just service
 * source (Spotify / YouTube); [FLAC] piggybacks on the same chip row
 * because the user-facing question is the same — "show me some subset
 * of my tracks". When selected, only lossless-codec files (flac, alac,
 * wav, etc.) survive. [NON_FLAC] is the inverse — downloaded tracks
 * still on a lossy codec, i.e. the batch-upgrade worklist.
 * [DOWNLOADED] and [ONLINE] split by whether the file is on this phone;
 * they're offered only in Stream-only mode.
 */
enum class SourceFilter {
    ALL, YOUTUBE, SPOTIFY, FLAC, NON_FLAC, DOWNLOADED, ONLINE,

    /** Songs from the user's own cloud storage (Dropbox / OneDrive); offered only when there are some. */
    CLOUD,
}

/**
 * @property name           Display name of the artist.
 * @property trackCount     Songs the artist's page lists (see [buildArtistCards]): every song
 *                          crediting them in Stream only, the downloaded ones in Download.
 * @property totalDurationMs Combined duration of those songs in milliseconds.
 * @property artUrl         Remote artwork URL (album art proxy from their top track).
 * @property downloadedCount What "Delete All by Artist" removes and its dialog names: the
 *                          downloaded songs whose credit leads with this artist. 0 hides it.
 * @property latestDateAdded When the newest of those songs was added (epoch millis): Recently added.
 * @property totalPlays     Their plays added up: Most played. Kept current only while the Artists
 *                          sort reads plays (see [SortOrder.readsPlays]); don't show it.
 * @property lastPlayed     The latest play of any of them, null when none was ever played:
 *                          Recently played. Current under the same rule as [totalPlays].
 */
data class ArtistInfo(
    val name: String,
    val trackCount: Int,
    val totalDurationMs: Long,
    val artUrl: String? = null,
    val photoUrl: String? = null,
    val downloadedCount: Int = 0,
    val latestDateAdded: Long = 0L,
    val totalPlays: Int = 0,
    val lastPlayed: Long? = null,
)

/**
 * One Library › Albums card: a saved album ([com.stash.core.data.album.SavedAlbum]), never songs
 * grouped by their album text. Keyed by [playlistId], the saved album's own row: its page lists
 * every song in album order.
 *
 * @property artist      The act most of its songs credit first.
 * @property trackCount  Its songs.
 * @property dateAdded   When it was saved (epoch millis): Recently added sorts by it.
 * @property copyIds     Every saved copy of the album (the one shown first): Remove takes them all.
 */
data class AlbumInfo(
    val playlistId: Long,
    val name: String,
    val artist: String,
    val trackCount: Int,
    val artUrl: String? = null,
    val dateAdded: Long = 0L,
    val copyIds: List<Long> = listOf(playlistId),
)
