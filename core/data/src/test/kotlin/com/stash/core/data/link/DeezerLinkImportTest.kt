package com.stash.core.data.link

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.handoff.WireSong
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** A Deezer link opens in Add from a link like a Spotify one. */
class DeezerLinkImportTest {

    private val client: DeezerLinkClient = mockk()
    private val links = LinkImporter(mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), deezer = client)
    private val songs = listOf(WireSong(title = "Ivy", artist = "Frank Ocean", isrc = "QZ5C81600002"))
    private val read = DeezerLinkClient.Fetch.Ok(DeezerList("Road trip", "Sam", null, songs))

    private suspend fun preview(url: String) = (links.load(MusicLinks.find(url)!!) as LinkLoad.Ok).preview

    @Test fun `a playlist, an album and a song each become what they are`() = runTest {
        coEvery { client.playlist("77") } returns read
        coEvery { client.album("9") } returns read
        coEvery { client.track("3") } returns read

        val playlist = preview("https://www.deezer.com/us/playlist/77?utm_source=x")
        assertThat(playlist.kind).isEqualTo(LinkKind.PLAYLIST)
        assertThat(playlist.service).isEqualTo("Deezer")
        assertThat(playlist.name).isEqualTo("Road trip")
        assertThat(playlist.sourceId).isEqualTo("custom_link_dz_77")
        assertThat(playlist.songs).isEqualTo(songs)

        assertThat(preview("https://www.deezer.com/en/album/9").sourceId).isEqualTo("album:deezer:9")
        assertThat(preview("https://deezer.com/track/3").sourceId).isEqualTo(LinkImporter.SONGS_SOURCE_ID)
    }

    @Test fun `a short link opens what it leads to`() = runTest {
        coEvery { client.resolveShortLink("https://link.deezer.com/s/30abc") } returns MusicLink.DeezerPlaylist("77")
        coEvery { client.playlist("77") } returns read
        assertThat(preview("Listen on Deezer https://link.deezer.com/s/30abc").sourceId).isEqualTo("custom_link_dz_77")

        coEvery { client.resolveShortLink(any()) } returns null
        assertThat(links.load(MusicLink.DeezerShort("https://link.deezer.com/s/x"))).isEqualTo(LinkLoad.Failed(LinkImporter.NOT_MUSIC))
    }

    @Test fun `one that can't be read says why`() = runTest {
        coEvery { client.playlist("77") } returns DeezerLinkClient.Fetch.NotFound
        assertThat(links.load(MusicLink.DeezerPlaylist("77"))).isEqualTo(LinkLoad.Failed(LinkImporter.CANT_OPEN_PLAYLIST))
        coEvery { client.playlist("77") } returns DeezerLinkClient.Fetch.Unavailable
        assertThat(links.load(MusicLink.DeezerPlaylist("77"))).isEqualTo(LinkLoad.Failed(LinkImporter.CANT_OPEN))
        coEvery { client.playlist("77") } returns DeezerLinkClient.Fetch.Ok(DeezerList("Empty", null, null, emptyList()))
        assertThat(links.load(MusicLink.DeezerPlaylist("77"))).isEqualTo(LinkLoad.Failed(LinkImporter.NO_SONGS))
    }
}
