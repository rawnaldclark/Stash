package com.stash.core.data.listening

import com.google.common.truth.Truth.assertThat
import com.stash.core.auth.TokenManager
import com.stash.core.data.cache.AlbumCache
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.SCANNED_UNKNOWN_ARTIST
import com.stash.core.model.Track
import com.stash.data.ytmusic.model.AlbumDetail
import com.stash.data.ytmusic.model.AlbumSource
import com.stash.data.ytmusic.model.TrackSummary
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * A "Your listening" card of a page only streamed, an album or a playlist, plays that page again as the page queues
 * it (phone test 2026-12-10: a streamed page's songs were loose songs, and a playlist's could not be played again).
 */
class RecentPlayTracksTest {

    private val musicRepository = mockk<MusicRepository>(relaxed = true)
    private val albumCache = mockk<AlbumCache>()
    private val tracks = RecentPlayTracks(musicRepository, mockk<PlaylistDao>(relaxed = true), albumCache, mockk<TokenManager>(relaxed = true))

    private val newest = TrackEntity(id = 1L, title = "Your Other Life", artist = "Lord Huron")

    private fun card(albumId: String?, name: String = "Coffee Shop Blend", artist: String = "YouTube Music") =
        RecentPlay.Album(name = name, artist = artist, albumId = albumId, track = newest, lastPlayedAt = 1L)

    private val coffeeShop = AlbumDetail(
        id = "VLRDCLAK5uy_1", title = "Coffee Shop Blend", artist = "YouTube Music", artistId = null,
        thumbnailUrl = "cover", year = null, moreByArtist = emptyList(),
        tracks = listOf(
            TrackSummary("H-zVEnHB3_g", "Your Other Life", "Lord Huron", "Long Lost", 240.0, "art-1"),
            TrackSummary("LKroEZ9vVyw", "Rain on a tin roof", "", null, 600.0, null),
        ),
    )

    @Test
    fun `a streamed playlist page plays again, each song with its own artist and album`() = runTest {
        coEvery { albumCache.get("VLRDCLAK5uy_1", AlbumSource.YOUTUBE_PLAYLIST) } returns coffeeShop

        val queue = tracks.tracksFor(card("YOUTUBE_PLAYLIST:VLRDCLAK5uy_1"), online = true)

        assertThat(queue.map { it.youtubeId }).containsExactly("H-zVEnHB3_g", "LKroEZ9vVyw").inOrder()
        assertThat(queue.map { it.id }).containsExactly("H-zVEnHB3_g".hashCode().toLong(), "LKroEZ9vVyw".hashCode().toLong()).inOrder()
        // Never the playlist's maker or name: the page's queue, as AlbumDiscoveryViewModel builds it.
        assertThat(queue.map { it.artist }).containsExactly("Lord Huron", SCANNED_UNKNOWN_ARTIST).inOrder()
        assertThat(queue.map { it.album }).containsExactly("Long Lost", "").inOrder()
        assertThat(queue.map { it.durationMs }).containsExactly(240_000L, 600_000L).inOrder()
        assertThat(queue.last().albumArtUrl).isEqualTo("cover")
    }

    @Test
    fun `a streamed Qobuz playlist's songs are kept in the library first, as its page does`() = runTest {
        coEvery { albumCache.get("qp-9", AlbumSource.QOBUZ_PLAYLIST) } returns coffeeShop.copy(id = "qp-9")
        coEvery { musicRepository.ensureTrackPersisted(any()) } returnsMany listOf(71L, 72L)

        val queue = tracks.tracksFor(card("QOBUZ_PLAYLIST:qp-9"), online = true)

        assertThat(queue.map { it.id }).containsExactly(71L, 72L).inOrder()
    }

    @Test
    fun `offline, a streamed playlist looks for no album under its name, where a streamed album does`() = runTest {
        val dummy = listOf(Track(id = 5L, title = "Roads", artist = "Portishead", album = "Dummy"))
        every { musicRepository.getTracksByAlbum("Dummy", "Portishead") } returns flowOf(dummy)

        assertThat(tracks.tracksFor(card("YOUTUBE_PLAYLIST:VLRDCLAK5uy_1"), online = false)).isEmpty()
        verify(exactly = 0) { musicRepository.getTracksByAlbum("Coffee Shop Blend", any()) }
        assertThat(tracks.tracksFor(card("YOUTUBE:MPREb_dummy", "Dummy", "Portishead"), online = false)).isEqualTo(dummy)
        coVerify(exactly = 0) { albumCache.get(any(), any()) }
    }

    @Test
    fun `only a playlist page's card is a streamed playlist`() {
        assertThat(card("YOUTUBE_PLAYLIST:VLRDCLAK5uy_1").streamedPlaylist).isTrue()
        assertThat(card("QOBUZ_PLAYLIST:qp-9").streamedPlaylist).isTrue()
        assertThat(card("YOUTUBE:MPREb_dummy").streamedPlaylist).isFalse()
        assertThat(card("QOBUZ:0060253780968").streamedPlaylist).isFalse()
        assertThat(card("SAVED:7").streamedPlaylist).isFalse()
        assertThat(card(null).streamedPlaylist).isFalse()
    }
}
