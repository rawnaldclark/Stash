package com.stash.core.ui.components

import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.model.MusicPageQuery
import com.stash.core.model.SCANNED_UNKNOWN_ARTIST
import org.junit.Test

/**
 * When a song's menu offers "View Album" and "View Artist": only for a song that names one, and never on the page the
 * entry would open.
 */
class MusicPageLinksTest {

    private data class AlbumRow(val album: String, val onAlbumPage: Boolean, val shown: Boolean)

    @Test fun `View Album shows for a named album, away from that album's page`() {
        listOf(
            AlbumRow(album = "Loveless", onAlbumPage = false, shown = true),
            AlbumRow(album = "", onAlbumPage = false, shown = false),
            AlbumRow(album = "   ", onAlbumPage = false, shown = false),
            AlbumRow(album = "Loveless", onAlbumPage = true, shown = false),
            AlbumRow(album = "", onAlbumPage = true, shown = false),
        ).forEach { row ->
            val song = MusicPageQuery(title = "Sometimes", artist = "My Bloody Valentine", album = row.album)
            assertWithMessage("$row").that(MusicPageLinks.showAlbum(song, row.onAlbumPage)).isEqualTo(row.shown)
        }
    }

    @Test fun `a song without its album's name offers View Album while pages are looked up`() {
        val unnamed = MusicPageQuery(title = "Sometimes", artist = "My Bloody Valentine")
        listOf(
            Triple(unnamed, true, true),
            // Download mode: nothing could find it, and a row that can only say so stays away.
            Triple(unnamed, false, false),
            // Nothing to find it by.
            Triple(unnamed.copy(title = " "), true, false),
            Triple(unnamed.copy(artist = ""), true, false),
            Triple(unnamed.copy(artist = SCANNED_UNKNOWN_ARTIST), true, false),
        ).forEach { (song, looksUp, shown) ->
            assertWithMessage("$song, looks up: $looksUp").that(MusicPageLinks.showAlbum(song, looksUp = looksUp)).isEqualTo(shown)
        }
        assertWithMessage("on the album's own page").that(MusicPageLinks.showAlbum(unnamed, onAlbumPage = true, looksUp = true)).isFalse()
    }

    private data class ArtistRow(val artist: String, val albumArtist: String, val onArtistPage: String?, val shown: Boolean)

    @Test fun `View Artist shows for a named artist, away from that artist's own page`() {
        listOf(
            ArtistRow(artist = "Drake", albumArtist = "", onArtistPage = null, shown = true),
            ArtistRow(artist = "", albumArtist = "", onArtistPage = null, shown = false),
            ArtistRow(artist = "  ", albumArtist = "", onArtistPage = null, shown = false),
            // A blank credit with the album's artist filled in: that act opens.
            ArtistRow(artist = "", albumArtist = "Drake", onArtistPage = null, shown = true),
            // The scanner's stand-in for a file with no artist tag is no artist to open.
            ArtistRow(artist = SCANNED_UNKNOWN_ARTIST, albumArtist = "", onArtistPage = null, shown = false),
            // On the artist's own page, whatever the case of the name.
            ArtistRow(artist = "Drake", albumArtist = "", onArtistPage = "Drake", shown = false),
            ArtistRow(artist = "drake", albumArtist = "", onArtistPage = "Drake", shown = false),
            // A collaboration on its first act's page opens nothing new...
            ArtistRow(artist = "Drake, 21 Savage", albumArtist = "", onArtistPage = "Drake", shown = false),
            // ...but on its second act's page it offers the first act.
            ArtistRow(artist = "Drake, 21 Savage", albumArtist = "", onArtistPage = "21 Savage", shown = true),
            // The credit names the album's artist: the clean name is the page's own.
            ArtistRow(artist = "Drake feat. 21 Savage", albumArtist = "Drake", onArtistPage = "Drake", shown = false),
            // A compilation's Various Artists is not the song's artist: The Weeknd opens, even on that page.
            ArtistRow(artist = "The Weeknd", albumArtist = "Various Artists", onArtistPage = "Various Artists", shown = true),
            // Someone else's page.
            ArtistRow(artist = "Slowdive", albumArtist = "", onArtistPage = "Drake", shown = true),
        ).forEach { row ->
            val song = MusicPageQuery(title = "t", artist = row.artist, albumArtist = row.albumArtist)
            assertWithMessage("$row").that(MusicPageLinks.showArtist(song, row.onArtistPage)).isEqualTo(row.shown)
        }
    }
}
