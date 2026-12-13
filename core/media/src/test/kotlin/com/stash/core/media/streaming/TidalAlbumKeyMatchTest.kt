package com.stash.core.media.streaming

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.mapper.toEntity
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import com.stash.data.download.lossless.tidal.TidalAlbumMapper
import com.stash.data.download.lossless.tidal.TidalClient
import com.stash.data.ytmusic.model.TrackSummary
import io.mockk.mockk
import org.junit.Test

/**
 * A Tidal album page seeds the add-on's cache under a key; playing the saved song looks it up under the key
 * [TidalStreamResolver] builds. They must be one key, or the first play searches instead of asking for the page's `td:` id.
 */
class TidalAlbumKeyMatchTest {

    private val resolver = TidalStreamResolver(mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))

    private fun summary(isrc: String?, explicit: Boolean?) = TrackSummary(
        videoId = "", title = "Song One", artist = "Some Artist", album = "The Album", durationSeconds = 201.5,
        thumbnailUrl = null, explicit = explicit, isrc = isrc, remoteId = "td:9001",
    )

    /** The page's queue song (AlbumDiscoveryViewModel.synthesizeDomainTracks), as the library row stores it. */
    private fun savedSong(s: TrackSummary) = Track(
        id = 0, title = s.title, artist = s.artist, album = "The Album",
        durationMs = (s.durationSeconds * 1000).toLong(), youtubeId = null, source = MusicSource.YOUTUBE,
        isStreamable = true, isrc = s.isrc, explicit = s.explicit,
    ).toEntity()

    private fun playedKey(s: TrackSummary) = with(resolver) { TidalClient.cacheKey(savedSong(s).toQuery()) }

    @Test fun `with an ISRC, explicit or clean, the keys are one`() {
        for (explicit in listOf(true, false, null)) {
            val s = summary("USAAA2400001", explicit)
            assertThat(TidalAlbumMapper.refFor(s, "The Album", 1L)!!.songKey).isEqualTo(playedKey(s))
        }
    }

    @Test fun `without an ISRC, the words and length key are one`() {
        for (explicit in listOf(true, false, null)) {
            val s = summary(null, explicit)
            assertThat(TidalAlbumMapper.refFor(s, "The Album", 1L)!!.songKey).isEqualTo(playedKey(s))
        }
    }
}
