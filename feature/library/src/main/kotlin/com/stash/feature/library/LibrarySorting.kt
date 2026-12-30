package com.stash.feature.library

import androidx.annotation.StringRes
import com.stash.core.data.db.dao.PlaylistSongAdded
import com.stash.core.model.Playlist
import com.stash.core.model.PlaylistType
import com.stash.core.model.Track
import com.stash.feature.library.SortOrder.ALBUM
import com.stash.feature.library.SortOrder.ALPHABETICAL
import com.stash.feature.library.SortOrder.ARTIST
import com.stash.feature.library.SortOrder.DURATION
import com.stash.feature.library.SortOrder.FILE_SIZE
import com.stash.feature.library.SortOrder.GENRE
import com.stash.feature.library.SortOrder.MOST_PLAYED
import com.stash.feature.library.SortOrder.MOST_SONGS
import com.stash.feature.library.SortOrder.PLAYLIST_ORDER
import com.stash.feature.library.SortOrder.RECENT
import com.stash.feature.library.SortOrder.RECENTLY_PLAYED

/**
 * A list with a sort of its own: the six Library lists, and an artist's page (one choice for every
 * artist page). Until 2026-12 the Library's lists shared one sort, so most orders were wrong for
 * some list: Artists' "Recently added" and "Most played" both sorted by song count, for one.
 *
 * @property key     Where its sort is saved in "library_prefs" ([LibraryPreferencesStore]). Never
 *                   change one: it is what users already saved.
 * @property options The orders its sheet offers, in the sheet's order: only orders its rows have.
 */
enum class SortList(internal val key: String, internal val options: List<SortOrder>) {
    SONGS(
        "sort_order_songs",
        listOf(RECENT, ALPHABETICAL, ARTIST, ALBUM, MOST_PLAYED, RECENTLY_PLAYED, DURATION, FILE_SIZE, GENRE),
    ),
    LIKED(
        "sort_order_liked",
        listOf(RECENT, ALPHABETICAL, ARTIST, ALBUM, MOST_PLAYED, RECENTLY_PLAYED, DURATION, FILE_SIZE),
    ),
    PLAYLISTS("sort_order_playlists", listOf(RECENT, ALPHABETICAL, MOST_SONGS)),
    ARTISTS("sort_order_artists", listOf(MOST_SONGS, ALPHABETICAL, RECENT, MOST_PLAYED, RECENTLY_PLAYED, DURATION)),
    ALBUMS("sort_order_albums", listOf(RECENT, ALPHABETICAL, ARTIST, MOST_SONGS)),

    /** "On this device": scanned files have no play counts, sizes are not shown. */
    DEVICE("sort_order_device", listOf(RECENT, ALPHABETICAL, DURATION)),
    ARTIST_PAGE("sort_order_artist_page", listOf(ALBUM, ALPHABETICAL, MOST_PLAYED, RECENT)),

    /** A playlist's page. Each playlist keeps a sort of its own ([LibraryPreferencesStore.getPlaylistSort]). */
    PLAYLIST_PAGE(
        "sort_order_playlist_page",
        listOf(PLAYLIST_ORDER, RECENT, ALPHABETICAL, ARTIST, ALBUM, MOST_PLAYED, RECENTLY_PLAYED, DURATION, FILE_SIZE),
    ),
    ;

    /**
     * This list's sort while none has been picked for it: the order it showed under [shared], the
     * one sort every Library list used before each had its own. An old choice that sorted this list
     * by something other than its name becomes the order the list really showed, now under its true
     * name, so updating changes nobody's order:
     * - Artists under "Recently added" or "Most played" (or Genre) were by song count: Most songs.
     *   Under "Duration" they were by total length, which keeps that name here.
     * - Playlists and Albums under "Most played" were by song count: Most songs. Albums under
     *   "Duration" too. Playlists under "Duration", and every list but Songs under Genre, were
     *   Recently added.
     * - On this device under "Most played" or Genre was by title.
     * - The artist page never had a sort: by album, as it always was. Nor did a playlist's page: its own order.
     */
    fun fromShared(shared: SortOrder): SortOrder = when (this) {
        SONGS -> if (shared in options) shared else RECENT
        LIKED -> when (shared) {
            ALPHABETICAL, MOST_PLAYED, DURATION -> shared
            else -> RECENT
        }
        PLAYLISTS -> when (shared) {
            ALPHABETICAL -> ALPHABETICAL
            MOST_PLAYED -> MOST_SONGS
            else -> RECENT
        }
        ARTISTS -> when (shared) {
            ALPHABETICAL, DURATION -> shared
            else -> MOST_SONGS
        }
        ALBUMS -> when (shared) {
            ALPHABETICAL -> ALPHABETICAL
            MOST_PLAYED, DURATION -> MOST_SONGS
            else -> RECENT
        }
        DEVICE -> when (shared) {
            RECENT, DURATION -> shared
            else -> ALPHABETICAL
        }
        ARTIST_PAGE -> ALBUM
        PLAYLIST_PAGE -> PLAYLIST_ORDER
    }

    /** A first run's sort: what the old shared sort's own default (Recently added) showed. */
    val default: SortOrder get() = fromShared(RECENT)

    /** [saved] when this list offers it, else [fromShared]. */
    fun resolve(saved: SortOrder?, shared: SortOrder = RECENT): SortOrder =
        saved?.takeIf { it in options } ?: fromShared(shared)

    /** The name [order] has in this list's sheet. */
    @StringRes
    internal fun labelRes(order: SortOrder): Int = when (order) {
        RECENT -> if (this == LIKED) R.string.library_sort_recently_liked else R.string.library_sort_recently_added
        // Song lists also offer Artist and Album, so "A – Z" would not say by what.
        ALPHABETICAL -> if (isSongs) R.string.library_sort_title else R.string.library_sort_a_to_z
        ARTIST -> R.string.library_sort_artist
        ALBUM -> R.string.library_sort_album
        MOST_PLAYED -> R.string.library_sort_most_played
        RECENTLY_PLAYED -> R.string.library_sort_recently_played
        DURATION -> if (this == ARTISTS) R.string.library_sort_total_length else R.string.library_sort_duration
        FILE_SIZE -> R.string.library_sort_file_size
        MOST_SONGS -> R.string.library_sort_most_songs
        GENRE -> R.string.library_sort_genre
        PLAYLIST_ORDER -> R.string.library_sort_playlist_order
    }

    private val isSongs: Boolean
        get() = this == SONGS || this == LIKED || this == DEVICE || this == ARTIST_PAGE || this == PLAYLIST_PAGE
}

/** The list whose sort this tab's sheet sets. */
internal val LibraryTab.sortList: SortList
    get() = when (this) {
        LibraryTab.TRACKS -> SortList.SONGS
        LibraryTab.LIKED -> SortList.LIKED
        LibraryTab.PLAYLISTS -> SortList.PLAYLISTS
        LibraryTab.ARTISTS -> SortList.ARTISTS
        LibraryTab.ALBUMS -> SortList.ALBUMS
        LibraryTab.DEVICE -> SortList.DEVICE
    }

/** The sort each Library list is in. */
data class LibrarySorts(
    val songs: SortOrder = SortList.SONGS.default,
    val liked: SortOrder = SortList.LIKED.default,
    val playlists: SortOrder = SortList.PLAYLISTS.default,
    val artists: SortOrder = SortList.ARTISTS.default,
    val albums: SortOrder = SortList.ALBUMS.default,
    val device: SortOrder = SortList.DEVICE.default,
) {
    operator fun get(tab: LibraryTab): SortOrder = when (tab) {
        LibraryTab.TRACKS -> songs
        LibraryTab.LIKED -> liked
        LibraryTab.PLAYLISTS -> playlists
        LibraryTab.ARTISTS -> artists
        LibraryTab.ALBUMS -> albums
        LibraryTab.DEVICE -> device
    }

    fun with(tab: LibraryTab, order: SortOrder): LibrarySorts = when (tab) {
        LibraryTab.TRACKS -> copy(songs = order)
        LibraryTab.LIKED -> copy(liked = order)
        LibraryTab.PLAYLISTS -> copy(playlists = order)
        LibraryTab.ARTISTS -> copy(artists = order)
        LibraryTab.ALBUMS -> copy(albums = order)
        LibraryTab.DEVICE -> copy(device = order)
    }

    /** These sorts, except [current]'s for each tab in [picked] (a pick made before these loaded wins). */
    fun keeping(current: LibrarySorts, picked: Set<LibraryTab>): LibrarySorts =
        picked.fold(this) { sorts, tab -> sorts.with(tab, current[tab]) }
}

/** The two orders that read plays, which every listen changes. */
internal val SortOrder.readsPlays: Boolean
    get() = this == MOST_PLAYED || this == RECENTLY_PLAYED

// ── Orders ──────────────────────────────────────────────────────────────────
//
// Every list comes out the same on every read. Orders by a name end in a tie-break no two rows
// share (an id; a card's exact name); names compare as A–Z does ([alphabeticalOrder]), and a
// blank artist or album sorts after the named ones. A song list's orders by a number (plays, last
// play, length, size) are stable sorts that leave ties in the order the songs came in, which is
// itself total: Songs' database order (newest first, then id), the like order, an artist page's
// album order. A title tie-break there cost 288 ms against 37 ms per update under Most played at
// 66,703 songs (PC JVM, 2026-12-15), where about 70% of songs tie at 0 plays, and every listen
// re-runs it. Plays and dates are most/newest first, never played last.

/** By [name] as A–Z files it, blank names last. */
private fun <T> blankLastByName(name: (T) -> String): Comparator<T> =
    compareBy<T> { name(it).isBlank() }.thenBy(alphabeticalOrder, name)

/** Ties in a song order by a name: title, then the row id. */
private val songByTitle: Comparator<Track> =
    compareBy<Track, String>(alphabeticalOrder) { it.title }.thenBy { it.id }

/** Newest first, the later row first on the same date: Songs' database order, and an artist page's Recently added. */
private val songByDateAdded: Comparator<Track> =
    compareByDescending<Track> { it.dateAdded }.thenByDescending { it.id }

/**
 * A song list's order under [order], or null to keep the order the songs came in: Recently added on
 * Songs is the database's own order (newest first, see `TrackDao.getLibraryIdsByDateAdded`), and
 * sorting a whole library again on every update for it was pure churn. Genre is a later stage
 * ([groupTracksByGenre]) on that same order.
 */
internal fun songComparator(order: SortOrder): Comparator<Track>? = when (order) {
    RECENT, GENRE, MOST_SONGS, PLAYLIST_ORDER -> null
    ALPHABETICAL -> songByTitle
    ARTIST -> blankLastByName<Track> { it.artist }.then(blankLastByName { it.album }).then(songByTitle)
    // The album artist keeps two albums of one name apart and an album's features together.
    ALBUM -> blankLastByName<Track> { it.album }.then(blankLastByName { it.albumArtist.ifEmpty { it.artist } }).then(songByTitle)
    // By a number: ties stay in the order the songs came in (see above).
    MOST_PLAYED -> compareByDescending<Track> { it.playCount }
    RECENTLY_PLAYED -> compareByDescending<Track> { it.lastPlayed ?: Long.MIN_VALUE }
    DURATION -> compareByDescending<Track> { it.durationMs }
    FILE_SIZE -> compareByDescending<Track> { it.fileSizeBytes }
}

/** The Songs list in [order]: one sort over the list, or none at all under Recently added and Genre. */
internal fun sortSongs(tracks: List<Track>, order: SortOrder): List<Track> =
    songComparator(order)?.let { tracks.sortedWith(it) } ?: tracks

/**
 * The Liked tab's sort. "Recently liked" (RECENT) means the newest like on top whichever source it
 * came from (Stash, Spotify, YouTube Music, Last.fm). Synced likes carry no like time (their
 * dateAdded is download time, which scrambles them by album), so they keep the order they came in
 * = sync position = the service's newest-first, after the stamped ones. The other orders are the
 * Songs tab's.
 */
internal fun sortLikedTracks(tracks: List<Track>, order: SortOrder): List<Track> {
    songComparator(order)?.let { return tracks.sortedWith(it) }
    val (stamped, synced) = tracks.partition { it.likedAtOrNull() != null }
    return stamped.sortedByDescending { it.likedAtOrNull() } + synced
}

private fun Track.likedAtOrNull(): Long? =
    listOfNotNull(stashLikedAt, spotifySavedAt, ytMusicSavedAt, lastFmLovedAt).maxOrNull()

/** An artist's page in [order]. Album is the order the page's query gives (album, then title). */
internal fun sortArtistPage(tracks: List<Track>, order: SortOrder): List<Track> = when (order) {
    RECENT -> tracks.sortedWith(songByDateAdded)
    ALPHABETICAL, MOST_PLAYED -> sortSongs(tracks, order)
    else -> tracks
}

/**
 * A playlist's page in [order]. [tracks] come in the playlist's own order, which breaks the ties of an order by a number.
 *
 * Recently added is by when each song came into the playlist ([added]), not into the library: the latest first. A sync
 * stamps the songs it brings one after the other from the top, and services add at the end, so of songs that came together
 * the lower one is the newer. The services' likes are the other way round, newest at the top, which is the order they are
 * in already ([type]).
 */
internal fun sortPlaylistPage(
    tracks: List<Track>,
    order: SortOrder,
    added: List<PlaylistSongAdded> = emptyList(),
    type: PlaylistType = PlaylistType.CUSTOM,
): List<Track> {
    if (order != RECENT) return sortSongs(tracks, order)
    val byId = added.associateBy { it.trackId }
    if (type == PlaylistType.LIKED_SONGS) return tracks.sortedBy { byId[it.id]?.position ?: Int.MAX_VALUE }
    return tracks.sortedWith(
        compareByDescending<Track> { byId[it.id]?.addedAt ?: Long.MIN_VALUE }
            .thenByDescending { byId[it.id]?.position ?: -1 },
    )
}

/** Playlists in [order]; pinned ones first, A–Z among themselves, whatever the order. */
internal fun sortPlaylists(playlists: List<Playlist>, order: SortOrder): List<Playlist> {
    val byName = compareBy<Playlist, String>(alphabeticalOrder) { it.name }.thenBy { it.id }
    val sorted = playlists.sortedWith(
        when (order) {
            ALPHABETICAL -> byName
            // Playlists have no play count: the old "Most played" here was this, under the wrong name.
            MOST_SONGS -> compareByDescending<Playlist> { it.trackCount }.then(byName)
            // RECENT: date_added, stable across syncs (not last_synced, which reshuffled every sync; #13).
            else -> compareByDescending<Playlist> { it.dateAdded }.then(byName)
        },
    )
    val (pinned, rest) = sorted.partition { it.pinned }
    return pinned.sortedWith(byName) + rest
}

/**
 * Artist cards in [order]. Card names are unique (two spellings that differ only in case are two
 * cards), so the exact name settles any tie.
 */
internal fun sortArtists(artists: List<ArtistInfo>, order: SortOrder): List<ArtistInfo> {
    val byName = compareBy<ArtistInfo, String>(alphabeticalOrder) { it.name }.thenBy { it.name }
    return artists.sortedWith(
        when (order) {
            ALPHABETICAL -> byName
            RECENT -> compareByDescending<ArtistInfo> { it.latestDateAdded }.then(byName)
            MOST_PLAYED -> compareByDescending<ArtistInfo> { it.totalPlays }.then(byName)
            RECENTLY_PLAYED -> compareBy<ArtistInfo, Long?>(nullsLast(reverseOrder())) { it.lastPlayed }.then(byName)
            DURATION -> compareByDescending<ArtistInfo> { it.totalDurationMs }.then(byName)
            else -> compareByDescending<ArtistInfo> { it.trackCount }.then(byName)
        },
    )
}

/**
 * Album cards in [order]. Most songs is by tracklist length: a saved album carries no plays (its
 * query would have to read every song's play count, and change on every listen).
 */
internal fun sortAlbums(albums: List<AlbumInfo>, order: SortOrder): List<AlbumInfo> {
    val byName = compareBy<AlbumInfo, String>(alphabeticalOrder) { it.name }
        .thenBy(alphabeticalOrder) { it.artist }
        .thenBy { it.playlistId }
    return albums.sortedWith(
        when (order) {
            ALPHABETICAL -> byName
            ARTIST -> blankLastByName<AlbumInfo> { it.artist }.then(byName)
            MOST_SONGS -> compareByDescending<AlbumInfo> { it.trackCount }.then(byName)
            // RECENT: the newest saved first.
            else -> compareByDescending<AlbumInfo> { it.dateAdded }.then(byName)
        },
    )
}

/** The name a song list's scrollbar letter reads under [order]; null when the order is not by a name. */
internal fun songSectionName(order: SortOrder): ((Track) -> String)? = when (order) {
    ALPHABETICAL -> { track -> track.title }
    ARTIST -> { track -> track.artist }
    ALBUM -> { track -> track.album }
    else -> null
}

/** As [songSectionName], for album cards. */
internal fun albumSectionName(order: SortOrder): ((AlbumInfo) -> String)? = when (order) {
    ALPHABETICAL -> { album -> album.name }
    ARTIST -> { album -> album.artist }
    else -> null
}
