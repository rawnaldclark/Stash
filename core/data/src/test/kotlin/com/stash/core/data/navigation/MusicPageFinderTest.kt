package com.stash.core.data.navigation

import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.MusicPageQuery
import com.stash.core.model.SCANNED_UNKNOWN_ARTIST
import com.stash.core.model.Track
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.YTSong
import com.stash.data.ytmusic.model.AlbumDetail
import com.stash.data.ytmusic.model.AlbumSummary
import com.stash.data.ytmusic.model.ArtistSummary
import com.stash.data.ytmusic.model.TrackSummary
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Where "View Artist" and "View Album" lead: the online page a lookup finds; else the library's own page when the
 * library has songs of it; else nothing (the app says it couldn't find it). Download mode never looks up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MusicPageFinderTest {

    private var streamOnly = true
    private val streaming = mockk<StreamingPreference> { coEvery { current() } answers { streamOnly } }
    private val api = mockk<YTMusicApiClient>()
    private val library = mockk<MusicRepository>()
    private val finder = MusicPageFinder(api, streaming, library)

    private val song = MusicPageQuery(
        title = "Sometimes",
        artist = "My Bloody Valentine",
        album = "Loveless",
        videoId = "vid1",
    )
    private val mbv = ArtistSummary(id = "UC_mbv", name = "My Bloody Valentine", avatarUrl = "http://a")
    private val loveless = AlbumSummary(id = "MPRE_l", title = "Loveless", artist = "My Bloody Valentine", thumbnailUrl = "http://c", year = null)

    private fun librarySongs(artist: Int, album: Int) {
        every { library.getTracksByArtist(any()) } returns flowOf(List(artist) { Track(id = it + 1L, title = "t", artist = "a") })
        every { library.getTracksByAlbum(any(), any()) } returns flowOf(List(album) { Track(id = it + 1L, title = "t", artist = "a") })
    }

    // ── the fallback rule, artist ────────────────────────────────────────────────────────────

    @Test fun `online, the artist the lookup finds opens, and the library is not asked`() = runTest {
        coEvery { api.resolveArtistOfSong("vid1", "My Bloody Valentine") } returns mbv
        librarySongs(artist = 3, album = 3)

        assertEquals(MusicPage.OnlineArtist("UC_mbv", "My Bloody Valentine", "http://a", focusAlbum = "Loveless"), finder.artistPage(song))
        verify(exactly = 0) { library.getTracksByArtist(any()) }
    }

    @Test fun `the song's own artist missing, the name search's artist opens`() = runTest {
        coEvery { api.resolveArtistOfSong(any(), any()) } returns null
        coEvery { api.resolveArtist("My Bloody Valentine") } returns mbv

        assertEquals("UC_mbv", (finder.artistPage(song) as MusicPage.OnlineArtist).id)
    }

    @Test fun `offline with the artist's songs in the library, the library's artist page opens`() = runTest {
        coEvery { api.resolveArtistOfSong(any(), any()) } throws IOException("no network")
        coEvery { api.resolveArtist(any()) } throws IOException("no network")
        librarySongs(artist = 2, album = 0)

        assertEquals(MusicPage.LibraryArtist("My Bloody Valentine"), finder.artistPage(song))
    }

    @Test fun `offline with none of the artist's songs in the library, nothing opens`() = runTest {
        coEvery { api.resolveArtistOfSong(any(), any()) } throws IOException("no network")
        coEvery { api.resolveArtist(any()) } throws IOException("no network")
        librarySongs(artist = 0, album = 0)

        assertEquals(MusicPage.NotFound(MusicPage.Kind.ARTIST), finder.artistPage(song))
    }

    @Test fun `online but the catalog has no such artist, the library's page opens`() = runTest {
        coEvery { api.resolveArtistOfSong(any(), any()) } returns null
        coEvery { api.resolveArtist(any()) } returns null
        librarySongs(artist = 1, album = 0)

        assertEquals(MusicPage.LibraryArtist("My Bloody Valentine"), finder.artistPage(song))
    }

    @Test fun `Download mode never looks the artist up`() = runTest {
        streamOnly = false
        librarySongs(artist = 4, album = 0)

        assertEquals(MusicPage.LibraryArtist("My Bloody Valentine"), finder.artistPage(song))
        coVerify(exactly = 0) { api.resolveArtistOfSong(any(), any()) }
        coVerify(exactly = 0) { api.resolveArtist(any()) }
        coVerify(exactly = 0) { api.searchCanonicalVideoId(any(), any(), any()) }
    }

    @Test fun `Download mode with nothing on the phone opens nothing, still without a lookup`() = runTest {
        streamOnly = false
        librarySongs(artist = 0, album = 0)

        assertEquals(MusicPage.NotFound(MusicPage.Kind.ARTIST), finder.artistPage(song))
        coVerify(exactly = 0) { api.resolveArtist(any()) }
    }

    @Test fun `a collaboration opens its first credited act, online and in the library`() = runTest {
        val collab = song.copy(artist = "Drake, 21 Savage", videoId = null)
        coEvery { api.searchCanonicalVideoId("Drake", "Sometimes", any()) } returns null
        coEvery { api.resolveArtist("Drake") } returns ArtistSummary("UC_d", "Drake", null)
        assertEquals("UC_d", (finder.artistPage(collab) as MusicPage.OnlineArtist).id)

        streamOnly = false
        librarySongs(artist = 1, album = 0)
        assertEquals(MusicPage.LibraryArtist("Drake"), finder.artistPage(collab))
        verify { library.getTracksByArtist("Drake") }
    }

    @Test fun `an album's artist, with no song to read it from, is looked up by name only`() = runTest {
        coEvery { api.resolveArtist("My Bloody Valentine") } returns mbv

        val albumOnly = MusicPageQuery(title = "", artist = "My Bloody Valentine", album = "Loveless")
        assertEquals("UC_mbv", (finder.artistPage(albumOnly) as MusicPage.OnlineArtist).id)
        coVerify(exactly = 0) { api.searchCanonicalVideoId(any(), any(), any()) }
        coVerify(exactly = 0) { api.resolveArtistOfSong(any(), any()) }
    }

    @Test fun `a song with no artist, or the scanner's stand-in, opens nothing and asks nobody`() = runTest {
        assertEquals(MusicPage.NotFound(MusicPage.Kind.ARTIST), finder.artistPage(song.copy(artist = " ")))
        assertEquals(MusicPage.NotFound(MusicPage.Kind.ARTIST), finder.artistPage(song.copy(artist = SCANNED_UNKNOWN_ARTIST)))
        coVerify(exactly = 0) { api.resolveArtist(any()) }
    }

    // ── the fallback rule, album ─────────────────────────────────────────────────────────────

    @Test fun `online, the album the lookup finds opens, narrowed to the album's artist`() = runTest {
        coEvery { api.resolveAlbum("Loveless", "My Bloody Valentine") } returns loveless
        librarySongs(artist = 0, album = 5)

        assertEquals(MusicPage.OnlineAlbum("MPRE_l", "Loveless", "http://c", "My Bloody Valentine"), finder.albumPage(song))
        verify(exactly = 0) { library.getTracksByAlbum(any(), any()) }
    }

    @Test fun `a compilation's album is looked up under its own artist`() = runTest {
        coEvery { api.resolveAlbum("Now 35", "Various Artists") } returns loveless.copy(id = "MPRE_n")
        val track = song.copy(artist = "The Weeknd", album = "Now 35", albumArtist = "Various Artists")

        assertEquals("MPRE_n", (finder.albumPage(track) as MusicPage.OnlineAlbum).id)
    }

    @Test fun `offline with the album's songs in the library, the library's album page opens`() = runTest {
        coEvery { api.resolveAlbum(any(), any()) } throws IOException("no network")
        librarySongs(artist = 0, album = 2)

        assertEquals(MusicPage.LibraryAlbum("Loveless", "My Bloody Valentine"), finder.albumPage(song))
    }

    @Test fun `offline with none of the album's songs in the library, nothing opens`() = runTest {
        coEvery { api.resolveAlbum(any(), any()) } throws IOException("no network")
        librarySongs(artist = 0, album = 0)

        assertEquals(MusicPage.NotFound(MusicPage.Kind.ALBUM), finder.albumPage(song))
    }

    @Test fun `Download mode never looks the album up`() = runTest {
        streamOnly = false
        librarySongs(artist = 0, album = 1)

        assertEquals(MusicPage.LibraryAlbum("Loveless", "My Bloody Valentine"), finder.albumPage(song))
        coVerify(exactly = 0) { api.resolveAlbum(any(), any()) }
    }

    @Test fun `a collaboration's album page in the library lists the album under its first act`() = runTest {
        streamOnly = false
        librarySongs(artist = 0, album = 1)

        val collab = song.copy(artist = "Drake, 21 Savage", album = "Her Loss")
        assertEquals(MusicPage.LibraryAlbum("Her Loss", "Drake"), finder.albumPage(collab))
        verify { library.getTracksByAlbum("Her Loss", "Drake") }
    }

    // ── a song that came without its album's name ─────────────────────────────────────────────

    private val unnamed = song.copy(album = "")
    private val sometimes = YTSong(
        videoId = "vid1", title = "Sometimes", artist = "My Bloody Valentine", album = "Loveless",
        durationMs = 319_000L, thumbnailUrl = "http://c", albumId = "MPRE_l",
    )
    private val lovelessPage = MusicPage.OnlineAlbum("MPRE_l", "Loveless", "http://c", "My Bloody Valentine")

    @Test fun `a song without its album's name opens the album its own video names`() = runTest {
        coEvery { api.getSong("vid1") } returns sometimes

        assertEquals(lovelessPage, finder.albumPage(unnamed))
        coVerify(exactly = 0) { api.searchCanonicalVideoId(any(), any(), any()) }
        coVerify(exactly = 0) { api.resolveAlbum(any(), any()) }
    }

    @Test fun `one with no video kept opens the album of the catalogue's recording of it`() = runTest {
        coEvery { api.searchCanonicalVideoId("My Bloody Valentine", "Sometimes", any()) } returns "vid2"
        coEvery { api.getSong("vid2") } returns sometimes.copy(videoId = "vid2", title = "Sometimes (Remastered)")

        assertEquals(lovelessPage, finder.albumPage(unnamed.copy(videoId = null)))
    }

    @Test fun `a plain upload, which names no album, opens the recording's album`() = runTest {
        val upload = unnamed.copy(title = "My Bloody Valentine - Sometimes (Official Video)", videoId = "up1")
        coEvery { api.getSong("up1") } returns sometimes.copy(videoId = "up1", title = upload.title, album = null, albumId = null)
        coEvery { api.searchCanonicalVideoId("My Bloody Valentine", upload.title, any()) } returns "vid1"
        coEvery { api.getSong("vid1") } returns sometimes

        assertEquals(lovelessPage, finder.albumPage(upload))
    }

    @Test fun `another song, or another act's song of that name, opens nothing`() = runTest {
        coEvery { api.searchCanonicalVideoId(any(), any(), any()) } returns "vid2"

        coEvery { api.getSong("vid2") } returns sometimes.copy(videoId = "vid2", title = "Only Shallow")
        assertEquals(MusicPage.NotFound(MusicPage.Kind.ALBUM), finder.albumPage(unnamed.copy(videoId = null)))

        coEvery { api.getSong("vid2") } returns sometimes.copy(videoId = "vid2", artist = "Erasure")
        assertEquals(MusicPage.NotFound(MusicPage.Kind.ALBUM), finder.albumPage(unnamed.copy(videoId = null)))
    }

    @Test fun `offline, or a song by nobody known, opens nothing`() = runTest {
        coEvery { api.getSong(any()) } throws IOException("no network")
        coEvery { api.searchCanonicalVideoId(any(), any(), any()) } throws IOException("no network")
        assertEquals(MusicPage.NotFound(MusicPage.Kind.ALBUM), finder.albumPage(unnamed))

        assertEquals(MusicPage.NotFound(MusicPage.Kind.ALBUM), finder.albumPage(unnamed.copy(title = "", videoId = "vid9")))
        assertEquals(MusicPage.NotFound(MusicPage.Kind.ALBUM), finder.albumPage(unnamed.copy(artist = SCANNED_UNKNOWN_ARTIST, videoId = "vid9")))
        coVerify(exactly = 0) { api.getSong("vid9") }
    }

    @Test fun `Download mode asks nobody about a song without its album's name`() = runTest {
        streamOnly = false

        assertEquals(MusicPage.NotFound(MusicPage.Kind.ALBUM), finder.albumPage(unnamed))
        coVerify(exactly = 0) { api.getSong(any()) }
        coVerify(exactly = 0) { api.searchCanonicalVideoId(any(), any(), any()) }
    }

    @Test fun `a lookup of the song that never answers opens nothing when its time is up`() = runTest {
        coEvery { api.getSong(any()) } coAnswers { awaitCancellation() }

        assertEquals(MusicPage.NotFound(MusicPage.Kind.ALBUM), finder.albumPage(unnamed))
        assertEquals(MusicPageFinder.ONLINE_LOOKUP_MS, testScheduler.currentTime)
    }

    // ── the catalog lists the album in another version only ───────────────────────────────────

    /** "Blinding Lights" is kept on After Hours alone, and its instrumental single has a page (Pixel 5, Dec 30). */
    private val lights = MusicPageQuery(title = "Blinding Lights", artist = "The Weeknd", album = "Blinding Lights", videoId = "vidB")
    private val instrumental = AlbumSummary("MPRE_i", "Blinding Lights (Instrumental)", "The Weeknd", "http://i", "2020")
    private val afterHours = YTSong(
        videoId = "vidB", title = "Blinding Lights", artist = "The Weeknd", album = "After Hours",
        durationMs = 200_000L, thumbnailUrl = "http://h", albumId = "MPRE_h",
    )

    @Test fun `a single listed as an instrumental only opens the album its song is on`() = runTest {
        coEvery { api.resolveAlbum("Blinding Lights", "The Weeknd") } returns instrumental
        coEvery { api.getSong("vidB") } returns afterHours

        assertEquals(MusicPage.OnlineAlbum("MPRE_h", "After Hours", "http://h", "The Weeknd"), finder.albumPage(lights))
    }

    /** Build 27 on the Pixel 5: the song's own video is the one on its single, a page of that one song. */
    private val onSingle = afterHours.copy(album = "Blinding Lights", albumId = "MPRE_s", thumbnailUrl = "http://s")
    private val afterHoursPage = MusicPage.OnlineAlbum("MPRE_h", "After Hours", "http://h", "The Weeknd")
    private val singlePage = MusicPage.OnlineAlbum("MPRE_s", "Blinding Lights", "http://s", "The Weeknd")

    private fun row(videoId: String, title: String, album: String?, artist: String = "The Weeknd") =
        TrackSummary(videoId, title, artist, album, durationSeconds = 200.0, thumbnailUrl = null)

    /** The catalogue as build 27 met it, its single with [tracks] songs. */
    private fun keptOnItsSingle(tracks: Int = 1) {
        coEvery { api.resolveAlbum("Blinding Lights", "The Weeknd") } returns instrumental
        coEvery { api.getSong("vidB") } returns onSingle
        coEvery { api.getSong("vidH") } returns afterHours.copy(videoId = "vidH")
        coEvery { api.getAlbum("MPRE_s") } returns AlbumDetail(
            id = "MPRE_s", title = "Blinding Lights", artist = "The Weeknd", artistId = null, thumbnailUrl = null, year = "2019",
            tracks = List(tracks) { row("t$it", "Blinding Lights", null) }, moreByArtist = emptyList(),
        )
        coEvery { api.searchSongs("The Weeknd Blinding Lights") } returns listOf(
            row("vidB", "Blinding Lights", "Blinding Lights"),
            row("vidC", "Blinding Lights", "Party Hits", artist = "The Cover Band"),
            row("vidR", "Blinding Lights (Chromatics Remix)", "Blinding Lights (Remixes)"),
            row("vidI", "Blinding Lights", "Blinding Lights (Instrumental)"),
            row("vidH", "Blinding Lights", "After Hours"),
        )
    }

    @Test fun `a song kept on its one-track single opens the album it is on, not that single`() = runTest {
        keptOnItsSingle()

        assertEquals(afterHoursPage, finder.albumPage(lights))
        assertEquals("with no album's name too", afterHoursPage, finder.albumPage(lights.copy(album = "")))
    }

    @Test fun `a single with more on it stays`() = runTest {
        keptOnItsSingle(tracks = 3)

        assertEquals(singlePage, finder.albumPage(lights))
        coVerify(exactly = 0) { api.searchSongs(any()) }
    }

    @Test fun `the single stays when the catalogue names no album, or fails to`() = runTest {
        keptOnItsSingle()
        coEvery { api.searchSongs(any()) } returns listOf(row("vidB", "Blinding Lights", "Blinding Lights"), row("vidX", "Blinding Lights", null))
        assertEquals(singlePage, finder.albumPage(lights))

        coEvery { api.searchSongs(any()) } throws IOException("no network")
        assertEquals(singlePage, finder.albumPage(lights))
    }

    @Test fun `a slow look for the album costs a moment, not the single's page`() = runTest {
        keptOnItsSingle()
        coEvery { api.getSong("vidB") } coAnswers { delay(MusicPageFinder.ONLINE_LOOKUP_MS - 1); onSingle }
        coEvery { api.searchSongs(any()) } coAnswers { awaitCancellation() }

        assertEquals(singlePage, finder.albumPage(lights))
        assertEquals(MusicPageFinder.ONLINE_LOOKUP_MS - 1 + MusicPageFinder.ALBUM_BEHIND_SINGLE_MS, testScheduler.currentTime)
    }

    @Test fun `a single the catalogue lists by the album's own name opens, and nothing else is asked`() = runTest {
        coEvery { api.resolveAlbum("Blinding Lights", "The Weeknd") } returns instrumental.copy(id = "MPRE_s", title = "Blinding Lights", thumbnailUrl = "http://s")

        assertEquals(singlePage, finder.albumPage(lights))
        coVerify(exactly = 0) { api.getAlbum(any()) }
    }

    @Test fun `with no album from the song either, the library's page opens and never the instrumental, karaoke or remix`() = runTest {
        coEvery { api.getSong(any()) } returns afterHours.copy(album = null, albumId = null)
        coEvery { api.searchCanonicalVideoId(any(), any(), any()) } returns null

        for (other in listOf("Instrumental", "Karaoke Version", "Chromatics Remix")) {
            coEvery { api.resolveAlbum(any(), any()) } returns instrumental.copy(title = "Blinding Lights ($other)")
            librarySongs(artist = 0, album = 1)
            assertEquals(other, MusicPage.LibraryAlbum("Blinding Lights", "The Weeknd"), finder.albumPage(lights))
            librarySongs(artist = 0, album = 0)
            assertEquals(other, MusicPage.NotFound(MusicPage.Kind.ALBUM), finder.albumPage(lights))
        }
    }

    @Test fun `a live album stands for one the song can't name`() = runTest {
        coEvery { api.resolveAlbum(any(), any()) } returns loveless.copy(title = "Loveless (Live)")
        coEvery { api.getSong(any()) } returns null
        coEvery { api.searchCanonicalVideoId(any(), any(), any()) } returns null

        assertEquals("MPRE_l", (finder.albumPage(song) as MusicPage.OnlineAlbum).id)
    }

    @Test fun `an instrumental asked for by name opens, and the song isn't asked`() = runTest {
        coEvery { api.resolveAlbum(any(), any()) } returns instrumental

        val asked = lights.copy(album = "Blinding Lights (Instrumental)")
        assertEquals("MPRE_i", (finder.albumPage(asked) as MusicPage.OnlineAlbum).id)
        coVerify(exactly = 0) { api.getSong(any()) }
    }

    @Test fun `an album with no song to ask keeps to the library`() = runTest {
        coEvery { api.resolveAlbum(any(), any()) } returns instrumental
        librarySongs(artist = 0, album = 2)

        assertEquals(MusicPage.LibraryAlbum("Blinding Lights", "The Weeknd"), finder.albumPage(lights.copy(title = "", videoId = null)))
        coVerify(exactly = 0) { api.getSong(any()) }
        coVerify(exactly = 0) { api.searchCanonicalVideoId(any(), any(), any()) }
    }

    // ── a lookup that never answers (virtual time: nothing here waits) ─────────────────────────

    @Test fun `an artist lookup that never answers falls back to the library's page when its time is up`() = runTest {
        coEvery { api.resolveArtistOfSong(any(), any()) } coAnswers { awaitCancellation() }
        librarySongs(artist = 2, album = 0)

        assertEquals(MusicPage.LibraryArtist("My Bloody Valentine"), finder.artistPage(song))
        assertEquals(MusicPageFinder.ONLINE_LOOKUP_MS, testScheduler.currentTime)
    }

    @Test fun `an album lookup that never answers falls back the same way, to nothing when the library has none`() = runTest {
        coEvery { api.resolveAlbum(any(), any()) } coAnswers { awaitCancellation() }
        librarySongs(artist = 0, album = 0)

        assertEquals(MusicPage.NotFound(MusicPage.Kind.ALBUM), finder.albumPage(song))
        assertEquals(MusicPageFinder.ONLINE_LOOKUP_MS, testScheduler.currentTime)
    }

    @Test fun `the time limit covers the whole artist lookup, not each request`() = runTest {
        val half = MusicPageFinder.ONLINE_LOOKUP_MS / 2
        coEvery { api.resolveArtistOfSong(any(), any()) } coAnswers { delay(half); null }
        coEvery { api.resolveArtist(any()) } coAnswers { delay(half + 1); mbv }
        librarySongs(artist = 1, album = 0)

        assertEquals(MusicPage.LibraryArtist("My Bloody Valentine"), finder.artistPage(song))
    }

    @Test fun `a slow answer inside the time limit still opens the online page`() = runTest {
        coEvery { api.resolveAlbum(any(), any()) } coAnswers { delay(MusicPageFinder.ONLINE_LOOKUP_MS - 1); loveless }
        librarySongs(artist = 0, album = 1)

        assertEquals(MusicPage.OnlineAlbum("MPRE_l", "Loveless", "http://c", "My Bloody Valentine"), finder.albumPage(song))
        verify(exactly = 0) { library.getTracksByAlbum(any(), any()) }
    }

    @Test fun `a lookup cancelled by its caller stays cancelled, it is no fallback`() = runTest {
        coEvery { api.resolveAlbum(any(), any()) } coAnswers { awaitCancellation() }
        librarySongs(artist = 0, album = 1)

        val asking = launch { finder.albumPage(song) }
        runCurrent()
        asking.cancel()
        runCurrent()

        assertTrue(asking.isCancelled)
        verify(exactly = 0) { library.getTracksByAlbum(any(), any()) }
    }
}
