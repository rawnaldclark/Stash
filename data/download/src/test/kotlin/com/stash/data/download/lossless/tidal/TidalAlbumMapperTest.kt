package com.stash.data.download.lossless.tidal

import com.google.common.truth.Truth.assertThat
import com.stash.addons.contract.Album
import com.stash.addons.contract.Artwork
import com.stash.addons.contract.ErrorCode
import com.stash.addons.contract.Track
import com.stash.core.addons.AddonFailure
import com.stash.core.data.discography.TidalAlbumException.Reason
import org.junit.Test

class TidalAlbumMapperTest {

    private fun track(
        n: Int,
        disc: Int? = 1,
        isrc: String? = "USAAA2400$n",
        explicit: Boolean? = false,
        artist: String = "Artist",
    ) = Track(
        id = "td:900$n", title = "Song $n", artist = artist, album = "The Album", albumId = "td:58990523",
        durationMs = 200_000L + n, isrc = isrc, explicit = explicit,
        artwork = listOf(Artwork("https://img/t$n-small.jpg", 80), Artwork("https://img/t$n-big.jpg", 640)),
        trackNumber = n, volumeNumber = disc,
    )

    private fun album(tracks: List<Track>, volumes: Int? = 1, complete: Boolean? = true) = Album(
        id = "td:58990523", title = "The Album", artist = "Artist", year = 2024,
        artwork = listOf(Artwork("https://img/a-small.jpg", 160), Artwork("https://img/a-big.jpg", 1280)),
        tracks = tracks, volumeCount = volumes, trackCount = tracks.size, complete = complete,
    )

    @Test
    fun `a single disc album keeps its order, ids and numbers`() {
        val d = TidalAlbumMapper.toDetail(album(listOf(track(1), track(2))))
        assertThat(d.id).isEqualTo("58990523")
        assertThat(d.title).isEqualTo("The Album")
        assertThat(d.year).isEqualTo("2024")
        assertThat(d.thumbnailUrl).isEqualTo("https://img/a-big.jpg")
        assertThat(d.discCount).isEqualTo(1)
        assertThat(d.complete).isTrue()
        assertThat(d.tracks.map { it.remoteId }).containsExactly("td:9001", "td:9002").inOrder()
        assertThat(d.tracks.map { it.trackNumber }).containsExactly(1, 2).inOrder()
        assertThat(d.tracks.map { it.videoId }).containsExactly("", "")
        assertThat(d.tracks[0].durationSeconds).isWithin(0.001).of(200.001)
        assertThat(d.tracks[0].thumbnailUrl).isEqualTo("https://img/t1-big.jpg")
    }

    @Test
    fun `a multi-volume album is grouped by disc and says how many`() {
        val d = TidalAlbumMapper.toDetail(album(listOf(track(1, disc = 1), track(1, disc = 2), track(2, disc = 1)), volumes = 2))
        assertThat(d.discCount).isEqualTo(2)
        assertThat(d.tracks.map { it.discNumber }).containsExactly(1, 1, 2).inOrder()
        assertThat(d.tracks.map { it.trackNumber }).containsExactly(1, 2, 1).inOrder()
    }

    @Test
    fun `the disc count is never below the discs the songs name`() {
        val d = TidalAlbumMapper.toDetail(album(listOf(track(1, disc = 3)), volumes = null))
        assertThat(d.discCount).isEqualTo(3)
    }

    @Test
    fun `an album with more songs than it sent is not complete`() {
        assertThat(TidalAlbumMapper.toDetail(album(listOf(track(1)), complete = false)).complete).isFalse()
        // An add-on that does not say: whole.
        assertThat(TidalAlbumMapper.toDetail(album(listOf(track(1)), complete = null)).complete).isTrue()
    }

    @Test
    fun `a song with no ISRC, no length and no artist still maps`() {
        val bare = Track(id = "td:77", title = "Bare", artist = "")
        val d = TidalAlbumMapper.toDetail(album(listOf(bare)))
        val t = d.tracks.single()
        assertThat(t.isrc).isNull()
        assertThat(t.durationSeconds).isEqualTo(0.0)
        assertThat(t.artist).isEqualTo("Artist")
        assertThat(t.trackNumber).isNull()
        assertThat(t.discNumber).isNull()
        assertThat(t.thumbnailUrl).isEqualTo("https://img/a-big.jpg")
    }

    @Test
    fun `a played song asks for its own id, the ref keyed by ISRC and the twin`() {
        val d = TidalAlbumMapper.toDetail(album(listOf(track(1, explicit = true), track(2, explicit = false))))
        val explicit = TidalAlbumMapper.refFor(d.tracks[0], d.title, 5L)!!
        val clean = TidalAlbumMapper.refFor(d.tracks[1], d.title, 5L)!!
        assertThat(explicit.addonId).isEqualTo("tidal")
        assertThat(explicit.songKey).isEqualTo("isrc:USAAA24001|explicit")
        assertThat(explicit.remoteId).isEqualTo("td:9001")
        assertThat(clean.songKey).isEqualTo("isrc:USAAA24002|clean")
        assertThat(explicit.resolvedAt).isEqualTo(5L)
    }

    @Test
    fun `without an ISRC the ref is keyed by the words and length`() {
        val d = TidalAlbumMapper.toDetail(album(listOf(track(1, isrc = null))))
        val ref = TidalAlbumMapper.refFor(d.tracks.single(), d.title, 1L)!!
        assertThat(ref.songKey).startsWith("t:artist|song 1|")
        assertThat(ref.remoteId).isEqualTo("td:9001")
    }

    @Test
    fun `failures come to plain reasons`() {
        fun refused(code: ErrorCode) = AddonFailure.Refused(code, code.status, null, null)
        assertThat(TidalAlbumMapper.reasonOf(refused(ErrorCode.NOT_FOUND))).isEqualTo(Reason.NOT_FOUND)
        assertThat(TidalAlbumMapper.reasonOf(refused(ErrorCode.REGION_UNAVAILABLE))).isEqualTo(Reason.REGION)
        assertThat(TidalAlbumMapper.reasonOf(refused(ErrorCode.RATE_LIMITED))).isEqualTo(Reason.BUSY)
        assertThat(TidalAlbumMapper.reasonOf(refused(ErrorCode.UNAVAILABLE))).isEqualTo(Reason.BUSY)
        assertThat(TidalAlbumMapper.reasonOf(AddonFailure.Paused)).isEqualTo(Reason.BUSY)
        assertThat(TidalAlbumMapper.reasonOf(AddonFailure.NotOffered)).isEqualTo(Reason.NO_ADDON)
        assertThat(TidalAlbumMapper.reasonOf(AddonFailure.Timeout)).isEqualTo(Reason.FAILED)
        assertThat(TidalAlbumMapper.reasonOf(AddonFailure.Network)).isEqualTo(Reason.FAILED)
        assertThat(TidalAlbumMapper.reasonOf(refused(ErrorCode.UNAUTHORIZED))).isEqualTo(Reason.FAILED)
        assertThat(Reason.REGION.message).isEqualTo("Tidal does not offer this album here.")
        assertThat(Reason.NOT_FOUND.canRetry).isFalse()
        assertThat(Reason.BUSY.canRetry).isTrue()
    }
}
