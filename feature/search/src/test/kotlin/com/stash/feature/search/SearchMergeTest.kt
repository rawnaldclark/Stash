package com.stash.feature.search

import com.stash.data.ytmusic.model.AlbumSource
import com.stash.data.ytmusic.model.AlbumSummary
import com.stash.data.ytmusic.model.ArtistSummary
import com.stash.data.ytmusic.model.MusicVideoType
import com.stash.data.ytmusic.model.SearchAllResults
import com.stash.data.ytmusic.model.SearchResultSection
import com.stash.data.ytmusic.model.TopResultItem
import com.stash.data.ytmusic.model.TrackSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SearchMerge]: the Search tab's sections from YouTube Music's two searches and Qobuz's
 * albums. The answers here are built the way each source shapes them: catalogue songs carry
 * an album and a Google-hosted cover, uploads a frame of the video (i.ytimg.com), Qobuz cards a
 * track count and no release type.
 */
class SearchMergeTest {

    // ── Songs ────────────────────────────────────────────────────────────────────────────────

    @Test fun `an upload never sits above a catalogue song, even one answering better`() {
        val sections = SearchMerge.sections(
            "love poetry and revolution",
            youtube = yt(songs = listOf(upload("u1", "Love Poetry and Revolution (full album)"))),
            songs = listOf(song("s1", "Revolution", "The Beatles"), song("s2", "Love", "John Lennon")),
            qobuzAlbums = null,
        )
        assertEquals(listOf("s1", "s2", "u1"), songsOf(sections).map { it.videoId })
    }

    @Test fun `the unfiltered rows fill the slots left, uploads and video frames last`() {
        val sections = SearchMerge.sections(
            "mii channel",
            youtube = yt(
                songs = listOf(
                    upload("u1", "Mii Channel Theme 10 hours"),
                    video("v1", "Mii Channel Theme (Official Video)"),
                    song("f1", "Mii Channel Remix", "DJ"),
                ),
            ),
            songs = listOf(song("s1", "Mii Channel Theme", "Insaneintherainmusic")),
            qobuzAlbums = null,
        )
        assertEquals(listOf("s1", "f1", "v1", "u1"), songsOf(sections).map { it.videoId })
    }

    @Test fun `songs stay four rows, one per video`() {
        val catalogue = (1..6).map { song("s$it", "Song $it", "A") }
        val sections = SearchMerge.sections(
            "song",
            youtube = yt(songs = listOf(song("s1", "Song 1", "A"), upload("u1", "Song upload"))),
            songs = catalogue,
            qobuzAlbums = null,
        )
        val ids = songsOf(sections).map { it.videoId }
        assertEquals(SearchMerge.SONGS_SHOWN, ids.size)
        assertEquals(ids.distinct(), ids)
        assertFalse(ids.contains("u1"))
    }

    @Test fun `without the songs search, the unfiltered rows show with uploads last`() {
        val sections = SearchMerge.sections(
            "creep radiohead",
            youtube = yt(songs = listOf(upload("u1", "Creep (cover)"), song("s1", "Creep", "Radiohead"))),
            songs = null,
            qobuzAlbums = null,
        )
        assertEquals(listOf("s1", "u1"), songsOf(sections).map { it.videoId })
    }

    @Test fun `within the catalogue songs, the one with every typed word comes first`() {
        val sections = SearchMerge.sections(
            "yesterday beatles",
            youtube = yt(),
            songs = listOf(
                song("a", "Yesterday", "Leona Lewis"),
                song("b", "Yesterday - Remastered 2009", "The Beatles", album = "Help!"),
            ),
            qobuzAlbums = null,
        )
        assertEquals(listOf("b", "a"), songsOf(sections).map { it.videoId })
    }

    @Test fun `an upload as YouTube's top card goes to the end of Songs instead`() {
        val top = upload("u1", "Love Poetry and Revolution full album")
        val sections = SearchMerge.sections(
            "love poetry and revolution",
            youtube = yt(top = TopResultItem.TrackTop(top)),
            songs = listOf(song("s1", "Revolution", "The Beatles")),
            qobuzAlbums = null,
        )
        assertNull(sections.firstNotNullOfOrNull { it as? SearchResultSection.Top })
        assertEquals(listOf("s1", "u1"), songsOf(sections).map { it.videoId })
    }

    @Test fun `a music video or an artist as the top card stays on top`() {
        val omv = video("v1", "Creep (Official Video)", type = MusicVideoType.OMV)
        val withVideo = SearchMerge.sections("creep", yt(top = TopResultItem.TrackTop(omv)), songs = emptyList(), qobuzAlbums = null)
        assertTrue(withVideo.first() is SearchResultSection.Top)
        val artist = TopResultItem.ArtistTop(ArtistSummary("UC1", "Radiohead", null))
        val withArtist = SearchMerge.sections("radiohead", yt(top = artist), songs = emptyList(), qobuzAlbums = null)
        assertEquals(SearchResultSection.Top(artist), withArtist.first())
    }

    // ── Albums ───────────────────────────────────────────────────────────────────────────────

    @Test fun `the album with every typed word leads, and albums with under half of them leave`() {
        val sections = SearchMerge.sections(
            "love poetry and revolution",
            youtube = yt(albums = listOf(ytAlbum("Revolution", "The Beatles"), ytAlbum("Love", "The Cult"))),
            songs = emptyList(),
            qobuzAlbums = listOf(
                qobuz("t6iy7zn0t1m3b", "Love, Poetry And Revolution: A Journey Through The British Psychedelic And Underground Scenes 1966 - 1972", "Various Artists", "2021", 26),
                qobuz("q2", "Poetry and Love", "Someone", "2010", 10),
            ),
        )
        val albums = albumsOf(sections)
        assertEquals(listOf("t6iy7zn0t1m3b", "q2"), albums.map { it.id })
        assertEquals("the compilation is Qobuz's, with its FLAC badge", AlbumSource.QOBUZ, albums.first().source)
    }

    @Test fun `with no album holding every typed word, none leaves`() {
        val sections = SearchMerge.sections(
            "love revolution",
            youtube = yt(albums = listOf(ytAlbum("Revolution", "The Beatles"), ytAlbum("Love", "The Cult"))),
            songs = emptyList(),
            qobuzAlbums = listOf(qobuz("q1", "Other", "X", "2000", 10)),
        )
        assertEquals(3, albumsOf(sections).size)
    }

    @Test fun `the artist of the album with every word keeps their other albums`() {
        val sections = SearchMerge.sections(
            "the weeknd blinding lights",
            youtube = yt(
                albums = listOf(
                    ytAlbum("Lights", "Ellie Goulding"),
                    ytAlbum("After Hours", "The Weeknd", year = "2020"),
                    ytAlbum("Blinding Lights", "The Weeknd", year = "2019", type = "Single"),
                ),
            ),
            songs = emptyList(),
            qobuzAlbums = null,
        )
        assertEquals(listOf("Blinding Lights", "After Hours"), albumsOf(sections).map { it.title })
    }

    @Test fun `YouTube's top album card comes first among equals`() {
        val sections = SearchMerge.sections(
            "kind of blue",
            youtube = yt(
                topAlbum = ytAlbum("Kind of Blue", "Miles Davis", year = "1959", id = "MPREtop"),
                albums = listOf(ytAlbum("Kind of Blue", "Miles Davis", year = "1959", id = "MPREtop"), ytAlbum("Kind of Blue (Legacy Edition)", "Miles Davis", year = "1959")),
            ),
            songs = emptyList(),
            qobuzAlbums = null,
        )
        val albums = albumsOf(sections)
        assertEquals("MPREtop", albums.first().id)
        assertEquals("the top card and the shelf's copy are one", 2, albums.size)
    }

    @Test fun `the same album from both catalogs shows once, as YouTube's`() {
        val sections = SearchMerge.sections(
            "loveless",
            youtube = yt(albums = listOf(ytAlbum("Loveless", "My Bloody Valentine", year = "1991"))),
            songs = emptyList(),
            qobuzAlbums = listOf(qobuz("q1", "Loveless", "My Bloody Valentine", "1991", 11)),
        )
        val albums = albumsOf(sections)
        assertEquals(1, albums.size)
        assertEquals(AlbumSource.YOUTUBE, albums.single().source)
    }

    /** The real Qobuz answer for "kind of blue" (fixture album_search_kind_of_blue.json), beside YouTube's card. */
    @Test fun `kind of blue - the original once, its other editions and reissues kept`() {
        val sections = SearchMerge.sections(
            "kind of blue",
            youtube = yt(topAlbum = ytAlbum("Kind of Blue", "Miles Davis", year = "1959", id = "MPREkob")),
            songs = emptyList(),
            qobuzAlbums = KIND_OF_BLUE_QOBUZ,
        )
        val albums = albumsOf(sections)
        val ids = albums.map { it.id }
        assertEquals("YouTube's copy first", "MPREkob", ids.first())
        assertFalse("Qobuz's 1959 original is YouTube's card", "5099749522428" in ids)
        assertTrue("an edition named on one side only is another album", "0888880696069" in ids)
        assertTrue("the 2018 reissue is years apart", "gqq1grrc19m9a" in ids)
        assertTrue("both of Emily Barker's", ids.containsAll(listOf("muqmttj1quifb", "lann2t03h87rc")))
        // One of two words is half, not under half: it stays, below every album with both.
        assertEquals("'Three Of A Kind' last", "vabb38vo9skyc", ids.last())
        assertEquals("one card per album", ids.distinct(), ids)
    }

    @Test fun `a remaster is the same album, a bigger edition named on one side is not`() {
        val yt = ytAlbum("Abbey Road", "The Beatles", year = "1969")
        assertTrue(SearchMerge.sameRelease(yt, qobuz("q1", "Abbey Road (Remastered 2009)", "The Beatles", "1969", 17)))
        assertFalse(SearchMerge.sameRelease(yt, qobuz("q2", "Abbey Road (Super Deluxe Edition)", "The Beatles", "1969", 40)))
        assertTrue(
            SearchMerge.sameRelease(
                ytAlbum("Abbey Road (Deluxe)", "The Beatles", year = "1969"),
                qobuz("q3", "Abbey Road (Deluxe Edition)", "The Beatles", "1969", 40),
            ),
        )
    }

    @Test fun `a single is never merged into the album of its name`() {
        val single = ytAlbum("After Hours", "The Weeknd", year = "2020", type = "Single")
        val qobuzAlbum = qobuz("q1", "After Hours", "The Weeknd", "2020", 14)
        assertFalse(SearchMerge.sameRelease(single, qobuzAlbum))
        val qobuzSingle = qobuz("q2", "After Hours", "The Weeknd", "2020", 1)
        assertTrue(SearchMerge.sameRelease(single, qobuzSingle))
        assertTrue(SearchMerge.sameRelease(ytAlbum("After Hours", "The Weeknd", year = "2020", type = "Album"), qobuzAlbum))
    }

    @Test fun `Qobuz's hi-res and CD copies titled alike show once, its editions apart`() {
        val hiRes = qobuz("a", "Loveless", "My Bloody Valentine", "1991", 11)
        val cd = qobuz("b", "Loveless", "My Bloody Valentine", "1991", 11)
        val deluxe = qobuz("c", "Loveless (Deluxe Edition)", "My Bloody Valentine", "1991", 22)
        assertTrue(SearchMerge.sameQobuzRelease(hiRes, cd))
        assertFalse(SearchMerge.sameQobuzRelease(hiRes, deluxe))
        val albums = albumsOf(SearchMerge.sections("loveless", yt(), emptyList(), listOf(hiRes, cd, deluxe)))
        assertEquals(listOf("a", "c"), albums.map { it.id })
    }

    // ── the albums-filtered search ───────────────────────────────────────────────────────────

    @Test fun `an album only the filtered search lists is shown, after the shelf's`() {
        val shelf = ytAlbum("Love Poetry", "Somebody", year = "2001")
        val box = ytAlbum("Love, Poetry and Revolution: A Journey Through the British Psychedelic and Underground Scenes 1966 to 1972", "Various Artists", year = "2021")
        val sections = SearchMerge.sections(
            "love poetry and revolution",
            youtube = yt(albums = listOf(shelf)),
            songs = null,
            qobuzAlbums = null,
            filteredAlbums = listOf(box),
        )
        assertEquals(setOf(shelf.id, box.id), albumsOf(sections).map { it.id }.toSet())
    }

    @Test fun `a filtered album the shelf already lists shows once`() {
        val shelf = ytAlbum("Abbey Road", "The Beatles", year = "1969", id = "MPREa")
        val sameId = ytAlbum("Abbey Road", "The Beatles", year = "1969", id = "MPREa")
        val sameRelease = ytAlbum("Abbey Road (Remastered)", "The Beatles", year = "1969", id = "MPREb")
        val sections = SearchMerge.sections(
            "abbey road",
            youtube = yt(albums = listOf(shelf)),
            songs = null,
            qobuzAlbums = null,
            filteredAlbums = listOf(sameId, sameRelease),
        )
        assertEquals(listOf("MPREa"), albumsOf(sections).map { it.id })
    }

    @Test fun `an irrelevant filtered album is still dropped by the album cut`() {
        val match = ytAlbum("Love Poetry and Revolution", "Various Artists", year = "2021", id = "MPREm")
        val stray = ytAlbum("Revolution Radio", "Green Day", year = "2016", id = "MPREs")
        val sections = SearchMerge.sections(
            "love poetry and revolution",
            youtube = yt(albums = listOf(match)),
            songs = null,
            qobuzAlbums = null,
            filteredAlbums = listOf(stray),
        )
        assertEquals(listOf("MPREm"), albumsOf(sections).map { it.id })
    }

    // ── Artists, and nothing at all ──────────────────────────────────────────────────────────

    @Test fun `artists are ranked by name, and one the search isn't about leaves`() {
        val sections = SearchMerge.sections(
            "beatles",
            youtube = yt(artists = listOf(artist("Beatles Revival"), artist("Paul McCartney"), artist("The Beatles"))),
            songs = emptyList(),
            qobuzAlbums = null,
        )
        assertEquals(listOf("The Beatles", "Beatles Revival"), artistsOf(sections))
    }

    // ── the Artists cut, across searches ─────────────────────────────────────────────────────

    /** As seen on the phone: a title search brought two loosely related acts. */
    @Test fun `a title search keeps no loosely related artist, and the row goes`() {
        val sections = SearchMerge.sections(
            "love poetry and revolution",
            youtube = yt(
                songs = listOf(song("s1", "Revolution", "The Beatles"), song("s2", "Love", "John Lennon")),
                artists = listOf(artist("The Last Poets"), artist("Gil Scott-Heron")),
            ),
            songs = null,
            qobuzAlbums = listOf(qobuz("t6iy7zn0t1m3b", "Love, Poetry And Revolution: A Journey Through The British Psychedelic And Underground Scenes 1966 - 1972", "Various Artists", "2021", 26)),
        )
        assertTrue(artistsOf(sections).isEmpty())
        assertFalse(sections.any { it is SearchResultSection.Artists })
        assertTrue("the rest stays", sections.any { it is SearchResultSection.Albums } && sections.any { it is SearchResultSection.Songs })
    }

    @Test fun `an artist search keeps the artist`() {
        val radiohead = SearchMerge.sections(
            "radiohead",
            yt(top = TopResultItem.ArtistTop(ArtistSummary("UC-radiohead", "Radiohead", null)), artists = listOf(ArtistSummary("UC-radiohead", "Radiohead", null), artist("Thom Yorke"))),
            songs = listOf(song("s1", "Creep", "Radiohead")),
            qobuzAlbums = null,
        )
        assertEquals("the act asked for; a side project isn't what was typed", listOf("Radiohead"), artistsOf(radiohead))
        assertEquals(listOf("Björk"), artistsOf(SearchMerge.sections("bjork", yt(artists = listOf(artist("Björk"), artist("Sigur Rós"))), emptyList(), null)))
        assertEquals(
            "half the words is enough",
            listOf("Simon & Garfunkel", "Paul Simon", "Art Garfunkel"),
            artistsOf(
                SearchMerge.sections(
                    "simon and garfunkel",
                    yt(artists = listOf(artist("Paul Simon"), artist("Carole King"), artist("Simon & Garfunkel"), artist("Art Garfunkel"))),
                    emptyList(),
                    null,
                ),
            ),
        )
    }

    @Test fun `a song or album with every typed word keeps its artist`() {
        val weeknd = SearchMerge.sections(
            "the weeknd blinding lights",
            yt(artists = listOf(artist("Ellie Goulding"), artist("The Weeknd"))),
            songs = listOf(song("s1", "Blinding Lights", "The Weeknd", album = "After Hours")),
            qobuzAlbums = null,
        )
        assertEquals(listOf("The Weeknd"), artistsOf(weeknd))

        val creep = SearchMerge.sections("creep", yt(artists = listOf(artist("Radiohead"), artist("TLC"))), listOf(song("s1", "Creep", "Radiohead")), null)
        assertEquals(listOf("Radiohead"), artistsOf(creep))

        // A collaboration's credit: each act on it counts.
        val gullyBoy = SearchMerge.sections(
            "gully boy",
            yt(
                artists = listOf(artist("DIVINE"), artist("Badshah")),
                albums = listOf(ytAlbum("Gully Boy (Original Motion Picture Soundtrack)", "Karsh Kale, Dub Sharma, Rishi Rich & DIVINE", year = "2019")),
            ),
            songs = emptyList(),
            qobuzAlbums = null,
        )
        assertEquals(listOf("DIVINE"), artistsOf(gullyBoy))
    }

    @Test fun `YouTube's top card artist stays, even for a misspelling`() {
        val sections = SearchMerge.sections(
            "radiohed",
            yt(top = TopResultItem.ArtistTop(ArtistSummary("UC-radiohead", "Radiohead", null)), artists = listOf(ArtistSummary("UC-radiohead", "Radiohead", null), artist("Muse"))),
            songs = emptyList(),
            qobuzAlbums = null,
        )
        assertEquals(listOf("Radiohead"), artistsOf(sections))
    }

    @Test fun `a compilation's Various Artists keeps no act`() {
        val sections = SearchMerge.sections(
            "now thats what i call music",
            yt(
                artists = listOf(artist("Various Artists"), artist("Madonna")),
                albums = listOf(ytAlbum("NOW That's What I Call Music! 100", "Various Artists")),
            ),
            songs = emptyList(),
            qobuzAlbums = null,
        )
        assertEquals("neither name has the words, and a compilation credits no act", emptyList<String>(), artistsOf(sections))
    }

    @Test fun `no answer at all is no sections, and the order is Top, Songs, Artists, Albums`() {
        assertTrue(SearchMerge.sections("anything", null, null, null).isEmpty())
        val all = SearchMerge.sections(
            "radiohead",
            youtube = yt(
                top = TopResultItem.ArtistTop(ArtistSummary("UC1", "Radiohead", null)),
                artists = listOf(ArtistSummary("UC1", "Radiohead", null)),
                albums = listOf(ytAlbum("OK Computer", "Radiohead")),
            ),
            songs = listOf(song("s1", "Creep", "Radiohead")),
            qobuzAlbums = emptyList(),
        )
        assertEquals(
            listOf(SearchResultSection.Top::class, SearchResultSection.Songs::class, SearchResultSection.Artists::class, SearchResultSection.Albums::class),
            all.map { it::class },
        )
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────

    private fun yt(
        top: TopResultItem? = null,
        songs: List<TrackSummary> = emptyList(),
        artists: List<ArtistSummary> = emptyList(),
        albums: List<AlbumSummary> = emptyList(),
        topAlbum: AlbumSummary? = null,
    ) = SearchAllResults(
        sections = listOfNotNull(
            top?.let { SearchResultSection.Top(it) },
            songs.takeIf { it.isNotEmpty() }?.let { SearchResultSection.Songs(it) },
            artists.takeIf { it.isNotEmpty() }?.let { SearchResultSection.Artists(it) },
            albums.takeIf { it.isNotEmpty() }?.let { SearchResultSection.Albums(it) },
        ),
        topAlbum = topAlbum,
    )

    private fun song(id: String, title: String, artist: String, album: String? = "Album") = TrackSummary(
        videoId = id, title = title, artist = artist, album = album, durationSeconds = 200.0,
        thumbnailUrl = "https://lh3.googleusercontent.com/$id", musicVideoType = MusicVideoType.ATV.name,
    )

    private fun upload(id: String, title: String) = TrackSummary(
        videoId = id, title = title, artist = "someone's channel", album = null, durationSeconds = 0.0,
        thumbnailUrl = "https://i.ytimg.com/vi/$id/hqdefault.jpg", musicVideoType = MusicVideoType.UGC.name,
    )

    private fun video(id: String, title: String, type: MusicVideoType = MusicVideoType.OMV) = TrackSummary(
        videoId = id, title = title, artist = "Artist", album = null, durationSeconds = 0.0,
        thumbnailUrl = "https://i.ytimg.com/vi/$id/hqdefault.jpg", musicVideoType = type.name,
    )

    private fun ytAlbum(title: String, artist: String, year: String? = null, type: String? = "Album", id: String = "MPRE-$title-$artist") =
        AlbumSummary(id = id, title = title, artist = artist, thumbnailUrl = null, year = year, releaseType = type)

    private fun qobuz(id: String, title: String, artist: String, year: String, tracks: Int) =
        AlbumSummary(id = id, title = title, artist = artist, thumbnailUrl = null, year = year, source = AlbumSource.QOBUZ, trackCount = tracks)

    private fun songsOf(sections: List<SearchResultSection>) =
        sections.filterIsInstance<SearchResultSection.Songs>().singleOrNull()?.tracks.orEmpty()

    private fun artist(name: String) = ArtistSummary(id = "UC-$name", name = name, avatarUrl = null)

    private fun artistsOf(sections: List<SearchResultSection>) =
        sections.filterIsInstance<SearchResultSection.Artists>().singleOrNull()?.artists.orEmpty().map { it.name }

    private fun albumsOf(sections: List<SearchResultSection>) =
        sections.filterIsInstance<SearchResultSection.Albums>().singleOrNull()?.albums.orEmpty()

    private companion object {
        /** album_search_kind_of_blue.json as QobuzAlbumSearchImpl maps it (edition joined to the title). */
        val KIND_OF_BLUE_QOBUZ = listOf(
            AlbumSummary("5099749522428", "Kind Of Blue", "Miles Davis", null, "1959", AlbumSource.QOBUZ, trackCount = 5),
            AlbumSummary("0888880696069", "Kind Of Blue (Legacy Edition)", "Miles Davis", null, "1959", AlbumSource.QOBUZ, trackCount = 21),
            AlbumSummary("qm8vajeh4xphc", "What Kind of Blue Are You?", "Winter", null, "2022", AlbumSource.QOBUZ, trackCount = 10),
            AlbumSummary("vabb38vo9skyc", "Three Of A Kind", "The Stylistics", null, "2008", AlbumSource.QOBUZ, trackCount = 15),
            AlbumSummary("pjqya1n43t3za", "Some Kind of Blue", "Noire", null, "2025", AlbumSource.QOBUZ, trackCount = 9),
            AlbumSummary("gqq1grrc19m9a", "Kind of Blue", "Miles Davis", null, "2018", AlbumSource.QOBUZ, trackCount = 5),
            AlbumSummary("0191018878641", "Solo Wurlitzer Electric Piano: Miles Davis' Kind of Blue", "Solo Sounds", null, "2017", AlbumSource.QOBUZ, trackCount = 5),
            AlbumSummary("pbg3uran913zb", "My Kind Of Blue", "Christophe Goze", null, "2024", AlbumSource.QOBUZ, trackCount = 10),
            AlbumSummary("muqmttj1quifb", "Sweet Kind of Blue", "Emily Barker", null, "2017", AlbumSource.QOBUZ, trackCount = 10),
            AlbumSummary("lann2t03h87rc", "Sweet Kind of Blue (Deluxe Edition)", "Emily Barker", null, "2017", AlbumSource.QOBUZ, trackCount = 18),
        )
    }
}
