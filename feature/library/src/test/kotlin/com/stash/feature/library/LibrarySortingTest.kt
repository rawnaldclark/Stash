package com.stash.feature.library

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.data.db.dao.PlaylistSongAdded
import com.stash.core.model.MusicSource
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
import org.junit.Test

/**
 * Each Library list's orders (LibrarySorting.kt): every order; ties in an order by a name broken
 * the same way whatever order the rows came in, ties in a song order by a number left in the order
 * the songs came in; never-played last; names compared as A–Z does (case ignored); and what each
 * list shows under the sort every list shared before.
 */
class LibrarySortingTest {

    // ── Songs ───────────────────────────────────────────────────────────────

    private fun song(
        id: Long,
        title: String,
        artist: String = "Artist",
        album: String = "",
        albumArtist: String = "",
        plays: Int = 0,
        lastPlayed: Long? = null,
        durationMs: Long = 0,
        sizeBytes: Long = 0,
        dateAdded: Long = 0,
    ) = Track(
        id = id, title = title, artist = artist, album = album, albumArtist = albumArtist, playCount = plays,
        lastPlayed = lastPlayed, durationMs = durationMs, fileSizeBytes = sizeBytes, dateAdded = dateAdded,
    )

    private fun List<Track>.ids() = map { it.id }

    /** Every order of [songs], from both directions: a total order doesn't care how rows arrive. */
    private fun assertSongOrder(songs: List<Track>, order: SortOrder, expected: List<Long>) {
        assertThat(sortSongs(songs, order).ids()).containsExactlyElementsIn(expected).inOrder()
        assertThat(sortSongs(songs.reversed(), order).ids()).containsExactlyElementsIn(expected).inOrder()
    }

    @Test fun `songs Recently added and Genre keep the database order, sorting nothing`() {
        val songs = listOf(song(3, "c"), song(1, "a"), song(2, "b"))
        assertThat(sortSongs(songs, RECENT)).isSameInstanceAs(songs)
        assertThat(sortSongs(songs, GENRE)).isSameInstanceAs(songs)
    }

    @Test fun `songs by title ignore case, then go by id`() {
        val songs = listOf(song(4, "banana"), song(2, "Apple"), song(3, "apple"), song(1, "Cherry"))
        assertSongOrder(songs, ALPHABETICAL, listOf(2, 3, 4, 1))
    }

    @Test fun `songs by artist, then album, then title, blank artists last`() {
        val songs = listOf(
            song(1, "Zed", artist = "drake", album = "B"),
            song(2, "Alpha", artist = "Drake", album = "a"),
            song(3, "Beta", artist = "ABBA", album = "Gold"),
            song(4, "Untagged", artist = "", album = "X"),
            song(5, "Alpha", artist = "DRAKE", album = "A"),
        )
        // Drake's three, case ignored: album a/A (Alpha 2, Alpha 5 by id), then B.
        assertSongOrder(songs, ARTIST, listOf(3, 2, 5, 1, 4))
    }

    @Test fun `songs by album keep an album together under its album artist, blank albums last`() {
        val songs = listOf(
            song(1, "B side", artist = "Drake, 21 Savage", album = "Her Loss", albumArtist = "Drake, 21 Savage"),
            song(2, "A side", artist = "21 Savage", album = "Her Loss", albumArtist = "Drake, 21 Savage"),
            song(3, "Single", artist = "Someone", album = ""),
            song(4, "Hits", artist = "Queen", album = "Greatest Hits"),
            song(5, "Hits", artist = "ABBA", album = "greatest hits"),
        )
        // Two "Greatest Hits": ABBA's (no album artist, so its artist) before Queen's.
        assertSongOrder(songs, ALBUM, listOf(5, 4, 2, 1, 3))
    }

    /**
     * [order] on [songs] as they come, and on them reversed: a number order is a stable sort, so
     * ties keep the order the songs came in (Songs' database order is itself total).
     */
    private fun assertNumberOrder(songs: List<Track>, order: SortOrder, expected: List<Long>, reversed: List<Long>) {
        assertThat(sortSongs(songs, order).ids()).containsExactlyElementsIn(expected).inOrder()
        assertThat(sortSongs(songs.reversed(), order).ids()).containsExactlyElementsIn(reversed).inOrder()
    }

    @Test fun `songs by most played, never played last, ties in the order they came`() {
        val songs = listOf(
            song(1, "b", plays = 3),
            song(2, "a", plays = 0),
            song(3, "c", plays = 7),
            song(4, "A", plays = 3),
            song(5, "Z", plays = 0),
        )
        assertNumberOrder(songs, MOST_PLAYED, expected = listOf(3, 1, 4, 2, 5), reversed = listOf(3, 4, 1, 5, 2))
    }

    @Test fun `songs by recently played, the latest play first, never played last`() {
        val songs = listOf(
            song(1, "never b"),
            song(2, "old", lastPlayed = 100),
            song(3, "new", lastPlayed = 900),
            song(4, "never a"),
            song(5, "same", lastPlayed = 100),
        )
        assertNumberOrder(songs, RECENTLY_PLAYED, expected = listOf(3, 2, 5, 1, 4), reversed = listOf(3, 5, 2, 4, 1))
    }

    @Test fun `songs by duration and by file size, the longest and the biggest first`() {
        val songs = listOf(
            song(1, "b", durationMs = 200, sizeBytes = 0),
            song(2, "a", durationMs = 300, sizeBytes = 5_000),
            song(3, "c", durationMs = 200, sizeBytes = 9_000),
        )
        assertNumberOrder(songs, DURATION, expected = listOf(2, 1, 3), reversed = listOf(2, 3, 1))
        // A song not on the phone has no file: last.
        assertNumberOrder(songs, FILE_SIZE, expected = listOf(3, 2, 1), reversed = listOf(3, 2, 1))
    }

    // ── Liked ───────────────────────────────────────────────────────────────

    @Test fun `liked takes the song orders, and Recently liked stays the like order`() {
        val a = song(1, "b", artist = "Zed").copy(stashLikedAt = 10)
        val b = song(2, "a", artist = "Abe").copy(spotifySavedAt = 50)
        val synced = song(3, "c", artist = "Mid")
        val liked = listOf(a, b, synced)

        assertThat(sortLikedTracks(liked, RECENT).ids()).containsExactly(2L, 1L, 3L).inOrder()
        // Genre isn't a Liked order: the like order.
        assertThat(sortLikedTracks(liked, GENRE).ids()).containsExactly(2L, 1L, 3L).inOrder()
        assertThat(sortLikedTracks(liked, ARTIST).ids()).containsExactly(2L, 3L, 1L).inOrder()
        assertThat(sortLikedTracks(liked, ALPHABETICAL).ids()).containsExactly(2L, 1L, 3L).inOrder()
    }

    // ── An artist's page ────────────────────────────────────────────────────

    @Test fun `artist page orders`() {
        // The page's query order: album, then title.
        val page = listOf(
            song(1, "Zulu", album = "A", plays = 2, dateAdded = 300),
            song(2, "alpha", album = "B", plays = 0, dateAdded = 100),
            song(3, "Bravo", album = "B", plays = 9, dateAdded = 300),
        )
        assertThat(sortArtistPage(page, ALBUM)).isSameInstanceAs(page)
        assertThat(sortArtistPage(page, ALPHABETICAL).ids()).containsExactly(2L, 3L, 1L).inOrder()
        assertThat(sortArtistPage(page, MOST_PLAYED).ids()).containsExactly(3L, 1L, 2L).inOrder()
        // Newest first; the same date: the later row first (as Songs' database order).
        assertThat(sortArtistPage(page, RECENT).ids()).containsExactly(3L, 1L, 2L).inOrder()
    }

    // ── Playlists ───────────────────────────────────────────────────────────

    private fun playlist(id: Long, name: String, tracks: Int = 0, added: Long = 0, pinned: Boolean = false) =
        Playlist(id = id, name = name, source = MusicSource.BOTH, trackCount = tracks, dateAdded = added, pinned = pinned)

    @Test fun `playlists in each order, pinned first A to Z, ties by name then id`() {
        val lists = listOf(
            playlist(1, "road trip", tracks = 10, added = 100),
            playlist(2, "Gym", tracks = 40, added = 300),
            playlist(3, "Chill", tracks = 10, added = 300),
            playlist(4, "zz pinned", pinned = true, added = 0),
            playlist(5, "Aa pinned", pinned = true, added = 999),
            playlist(6, "Road Trip", tracks = 10, added = 100),
        )
        fun order(o: SortOrder) = sortPlaylists(lists, o).map { it.id }

        assertThat(order(RECENT)).containsExactly(5L, 4L, 3L, 2L, 1L, 6L).inOrder()
        assertThat(order(ALPHABETICAL)).containsExactly(5L, 4L, 3L, 2L, 1L, 6L).inOrder()
        assertThat(order(MOST_SONGS)).containsExactly(5L, 4L, 2L, 3L, 1L, 6L).inOrder()
        assertThat(sortPlaylists(lists.reversed(), MOST_SONGS).map { it.id }).isEqualTo(order(MOST_SONGS))
    }

    // ── Artists ─────────────────────────────────────────────────────────────

    private fun artist(
        name: String,
        songs: Int = 1,
        lengthMs: Long = 0,
        added: Long = 0,
        plays: Int = 0,
        lastPlayed: Long? = null,
    ) = ArtistInfo(
        name = name, trackCount = songs, totalDurationMs = lengthMs,
        latestDateAdded = added, totalPlays = plays, lastPlayed = lastPlayed,
    )

    @Test fun `artists in every order on its own key, ties by name`() {
        val artists = listOf(
            artist("drake", songs = 5, lengthMs = 900, added = 100, plays = 0),
            artist("ABBA", songs = 9, lengthMs = 100, added = 500, plays = 12, lastPlayed = 50),
            artist("Drake", songs = 5, lengthMs = 300, added = 900, plays = 3, lastPlayed = 70),
            artist("Cher", songs = 2, lengthMs = 900, added = 500, plays = 12, lastPlayed = 70),
        )
        fun order(o: SortOrder) = sortArtists(artists, o).map { it.name }

        assertThat(order(MOST_SONGS)).containsExactly("ABBA", "Drake", "drake", "Cher").inOrder()
        assertThat(order(ALPHABETICAL)).containsExactly("ABBA", "Cher", "Drake", "drake").inOrder()
        assertThat(order(RECENT)).containsExactly("Drake", "ABBA", "Cher", "drake").inOrder()
        // Never played (drake) last.
        assertThat(order(MOST_PLAYED)).containsExactly("ABBA", "Cher", "Drake", "drake").inOrder()
        assertThat(order(RECENTLY_PLAYED)).containsExactly("Cher", "Drake", "ABBA", "drake").inOrder()
        assertThat(order(DURATION)).containsExactly("Cher", "drake", "Drake", "ABBA").inOrder()
        for (o in SortList.ARTISTS.options) {
            assertThat(sortArtists(artists.reversed(), o).map { it.name }).isEqualTo(order(o))
        }
    }

    // ── Albums ──────────────────────────────────────────────────────────────

    private fun album(id: Long, name: String, artist: String, tracks: Int = 10, added: Long = 0) =
        AlbumInfo(playlistId = id, name = name, artist = artist, trackCount = tracks, dateAdded = added)

    @Test fun `albums in every order, ties by name then artist then id`() {
        val albums = listOf(
            album(1, "Scorpion", "Drake", tracks = 25, added = 100),
            album(2, "Gold", "ABBA", tracks = 19, added = 300),
            album(3, "gold", "Abba", tracks = 19, added = 300),
            album(4, "Arrival", "", tracks = 10, added = 200),
        )
        fun order(o: SortOrder) = sortAlbums(albums, o).map { it.playlistId }

        assertThat(order(RECENT)).containsExactly(2L, 3L, 4L, 1L).inOrder()
        assertThat(order(ALPHABETICAL)).containsExactly(4L, 2L, 3L, 1L).inOrder()
        // An album with no artist last.
        assertThat(order(ARTIST)).containsExactly(2L, 3L, 1L, 4L).inOrder()
        assertThat(order(MOST_SONGS)).containsExactly(1L, 2L, 3L, 4L).inOrder()
        for (o in SortList.ALBUMS.options) {
            assertThat(sortAlbums(albums.reversed(), o).map { it.playlistId }).isEqualTo(order(o))
        }
    }

    // ── A playlist's page ───────────────────────────────────────────────────

    /** In the playlist's own order. Synced in two goes: 1, 2 and 3 first, 4 and 5 a day later. */
    private val inPlaylist = listOf(
        song(3, "Charlie", artist = "Zed", plays = 1, durationMs = 10),
        song(1, "alpha", artist = "ABBA", plays = 7, durationMs = 30),
        song(2, "Bravo", artist = "Drake", plays = 1, durationMs = 20),
        song(5, "Echo", artist = "Drake", album = "A", plays = 0, durationMs = 20),
        song(4, "delta", artist = "abba", plays = 0, durationMs = 5),
    )
    private val whenAdded = listOf(
        PlaylistSongAdded(3, addedAt = 100, position = 0),
        PlaylistSongAdded(1, addedAt = 100, position = 1),
        PlaylistSongAdded(2, addedAt = 101, position = 2),
        PlaylistSongAdded(5, addedAt = 900, position = 3),
        PlaylistSongAdded(4, addedAt = 901, position = 4),
    )

    @Test fun `a playlist's page in each of its orders`() {
        fun order(o: SortOrder) = sortPlaylistPage(inPlaylist, o, whenAdded).ids()
        assertThat(sortPlaylistPage(inPlaylist, PLAYLIST_ORDER)).isSameInstanceAs(inPlaylist)
        // The latest to come in first; of two that came together, the one lower down.
        assertThat(order(RECENT)).containsExactly(4L, 5L, 2L, 1L, 3L).inOrder()
        assertThat(order(ALPHABETICAL)).containsExactly(1L, 2L, 3L, 4L, 5L).inOrder()
        assertThat(order(ARTIST)).containsExactly(1L, 4L, 5L, 2L, 3L).inOrder()
        // A tie by a number stays in the playlist's own order.
        assertThat(order(MOST_PLAYED)).containsExactly(1L, 3L, 2L, 5L, 4L).inOrder()
        assertThat(order(DURATION)).containsExactly(1L, 2L, 5L, 3L, 4L).inOrder()
    }

    @Test fun `Recently added puts a song whose date isn't read yet last, and keeps the likes' newest-first order`() {
        assertThat(sortPlaylistPage(inPlaylist, RECENT, whenAdded.filter { it.trackId != 4L }).ids().last()).isEqualTo(4L)
        // A service lists its likes newest first, though the sync stamps them from the top down.
        assertThat(sortPlaylistPage(inPlaylist.reversed(), RECENT, whenAdded, PlaylistType.LIKED_SONGS).ids())
            .containsExactly(3L, 1L, 2L, 5L, 4L).inOrder()
    }

    // ── What each list offers, and the old shared sort ──────────────────────

    @Test fun `each list offers only its own orders`() {
        assertThat(SortList.SONGS.options).containsExactly(
            RECENT, ALPHABETICAL, ARTIST, ALBUM, MOST_PLAYED, RECENTLY_PLAYED, DURATION, FILE_SIZE, GENRE,
        ).inOrder()
        assertThat(SortList.PLAYLISTS.options).containsExactly(RECENT, ALPHABETICAL, MOST_SONGS).inOrder()
        assertThat(SortList.ARTISTS.options)
            .containsExactly(MOST_SONGS, ALPHABETICAL, RECENT, MOST_PLAYED, RECENTLY_PLAYED, DURATION).inOrder()
        assertThat(SortList.ALBUMS.options).containsExactly(RECENT, ALPHABETICAL, ARTIST, MOST_SONGS).inOrder()
        assertThat(SortList.DEVICE.options).containsExactly(RECENT, ALPHABETICAL, DURATION).inOrder()
        assertThat(SortList.ARTIST_PAGE.options).containsExactly(ALBUM, ALPHABETICAL, MOST_PLAYED, RECENT).inOrder()
        assertThat(SortList.PLAYLIST_PAGE.options).containsExactly(
            PLAYLIST_ORDER, RECENT, ALPHABETICAL, ARTIST, ALBUM, MOST_PLAYED, RECENTLY_PLAYED, DURATION, FILE_SIZE,
        ).inOrder()
        // Only a playlist's page has an order of its own to go back to.
        assertThat(SortList.entries.filter { PLAYLIST_ORDER in it.options }).containsExactly(SortList.PLAYLIST_PAGE)
        // Genre is Songs' alone.
        assertThat(SortList.entries.filter { GENRE in it.options }).containsExactly(SortList.SONGS)
    }

    /** What each list showed under each value the one shared sort could hold. */
    @Test fun `the old shared sort becomes the order each list showed under it`() {
        val expected = mapOf(
            RECENT to listOf(RECENT, RECENT, RECENT, MOST_SONGS, RECENT, RECENT),
            ALPHABETICAL to listOf(ALPHABETICAL, ALPHABETICAL, ALPHABETICAL, ALPHABETICAL, ALPHABETICAL, ALPHABETICAL),
            MOST_PLAYED to listOf(MOST_PLAYED, MOST_PLAYED, MOST_SONGS, MOST_SONGS, MOST_SONGS, ALPHABETICAL),
            DURATION to listOf(DURATION, DURATION, RECENT, DURATION, MOST_SONGS, DURATION),
            GENRE to listOf(GENRE, RECENT, RECENT, MOST_SONGS, RECENT, ALPHABETICAL),
        )
        val lists = listOf(SortList.SONGS, SortList.LIKED, SortList.PLAYLISTS, SortList.ARTISTS, SortList.ALBUMS, SortList.DEVICE)
        for ((shared, perList) in expected) {
            assertWithMessage("shared $shared").that(lists.map { it.fromShared(shared) }).isEqualTo(perList)
        }
        // Whatever it was, it is one the list offers.
        for (list in SortList.entries) for (shared in SortOrder.entries) {
            assertThat(list.options).contains(list.fromShared(shared))
        }
        assertThat(SortList.ARTIST_PAGE.default).isEqualTo(ALBUM)
        assertThat(SortList.ARTISTS.default).isEqualTo(MOST_SONGS)
        assertThat(SortList.PLAYLIST_PAGE.default).isEqualTo(PLAYLIST_ORDER)
    }

    @Test fun `a saved sort the list doesn't offer falls back to the shared one`() {
        assertThat(SortList.ARTISTS.resolve(saved = RECENTLY_PLAYED, shared = RECENT)).isEqualTo(RECENTLY_PLAYED)
        assertThat(SortList.ARTISTS.resolve(saved = GENRE, shared = ALPHABETICAL)).isEqualTo(ALPHABETICAL)
        assertThat(SortList.ARTISTS.resolve(saved = null, shared = MOST_PLAYED)).isEqualTo(MOST_SONGS)
    }

    @Test fun `labels say what each list sorts by`() {
        assertThat(SortList.LIKED.labelRes(RECENT)).isEqualTo(R.string.library_sort_recently_liked)
        assertThat(SortList.SONGS.labelRes(RECENT)).isEqualTo(R.string.library_sort_recently_added)
        assertThat(SortList.SONGS.labelRes(ALPHABETICAL)).isEqualTo(R.string.library_sort_title)
        assertThat(SortList.ARTIST_PAGE.labelRes(ALPHABETICAL)).isEqualTo(R.string.library_sort_title)
        assertThat(SortList.PLAYLIST_PAGE.labelRes(ALPHABETICAL)).isEqualTo(R.string.library_sort_title)
        assertThat(SortList.ARTISTS.labelRes(ALPHABETICAL)).isEqualTo(R.string.library_sort_a_to_z)
        assertThat(SortList.ARTISTS.labelRes(DURATION)).isEqualTo(R.string.library_sort_total_length)
        assertThat(SortList.SONGS.labelRes(DURATION)).isEqualTo(R.string.library_sort_duration)
        assertThat(SortList.ALBUMS.labelRes(MOST_SONGS)).isEqualTo(R.string.library_sort_most_songs)
    }

    @Test fun `the scrollbar letter reads the name the list is sorted by`() {
        val track = song(1, "Title", artist = "Artist", album = "Album")
        assertThat(songSectionName(ALPHABETICAL)?.invoke(track)).isEqualTo("Title")
        assertThat(songSectionName(ARTIST)?.invoke(track)).isEqualTo("Artist")
        assertThat(songSectionName(ALBUM)?.invoke(track)).isEqualTo("Album")
        assertThat(songSectionName(MOST_PLAYED)).isNull()
        val album = album(1, "Name", "Act")
        assertThat(albumSectionName(ARTIST)?.invoke(album)).isEqualTo("Act")
        assertThat(albumSectionName(RECENT)).isNull()
    }
}
