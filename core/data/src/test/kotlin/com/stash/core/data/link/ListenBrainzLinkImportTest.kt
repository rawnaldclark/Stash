package com.stash.core.data.link

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.listenbrainz.ListenBrainzPlaylist
import com.stash.core.data.listenbrainz.ListenBrainzPlaylistClient
import com.stash.core.data.listenbrainz.ListenBrainzPlaylistKind
import com.stash.core.data.weblink.handoff.WireSong
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** A ListenBrainz playlist link opens in Add from a link like any other (issue #1113). */
class ListenBrainzLinkImportTest {

    private val mbid = "11111111-1111-4111-8111-111111111111"
    private val client: ListenBrainzPlaylistClient = mockk()
    private val links = LinkImporter(mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), listenBrainz = client)

    @Test fun `a weekly playlist becomes a playlist of its own, named as ListenBrainz names it`() = runTest {
        val songs = listOf(WireSong(title = "Teardrop", artist = "Massive Attack", album = "Mezzanine"))
        coEvery { client.playlist(mbid) } returns ListenBrainzPlaylistClient.Fetch.Ok(
            ListenBrainzPlaylist(mbid, "Weekly Jams for rob, week of 2026-12-14 Mon", "troi-bot", ListenBrainzPlaylistKind.WEEKLY_JAMS, songs),
        )

        val load = links.load(MusicLinks.find("https://listenbrainz.org/playlist/$mbid/")!!)

        assertThat(load).isInstanceOf(LinkLoad.Ok::class.java)
        val preview = (load as LinkLoad.Ok).preview
        assertThat(preview.kind).isEqualTo(LinkKind.PLAYLIST)
        assertThat(preview.name).isEqualTo("Weekly Jams for rob, week of 2026-12-14 Mon")
        assertThat(preview.byline).isEqualTo("troi-bot")
        assertThat(preview.service).isEqualTo(LinkImporter.LISTENBRAINZ)
        assertThat(preview.songs).isEqualTo(songs)
        assertThat(preview.sourceId).isEqualTo("custom_link_lb_$mbid")
    }

    @Test fun `a playlist that can't be read says why`() = runTest {
        val link = MusicLink.ListenBrainzPlaylist(mbid)

        coEvery { client.playlist(mbid) } returns ListenBrainzPlaylistClient.Fetch.NotFound
        assertThat(links.load(link)).isEqualTo(LinkLoad.Failed(LinkImporter.CANT_OPEN_PLAYLIST))

        coEvery { client.playlist(mbid) } returns ListenBrainzPlaylistClient.Fetch.Unavailable
        assertThat(links.load(link)).isEqualTo(LinkLoad.Failed(LinkImporter.CANT_OPEN))

        coEvery { client.playlist(mbid) } returns ListenBrainzPlaylistClient.Fetch.Ok(
            ListenBrainzPlaylist(mbid, "Empty", null, ListenBrainzPlaylistKind.OTHER, emptyList()),
        )
        assertThat(links.load(link)).isEqualTo(LinkLoad.Failed(LinkImporter.NO_SONGS))
    }
}
