package com.stash.core.data.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TidalLinksTest {

    private fun parse(url: String) = MusicLinks.find(url)

    @Test
    fun `album links on each host and scheme`() {
        val album = MusicLink.TidalAlbum("58990523")
        assertEquals(album, parse("https://tidal.com/album/58990523"))
        assertEquals(album, parse("https://www.tidal.com/album/58990523"))
        assertEquals(album, parse("https://listen.tidal.com/album/58990523"))
        assertEquals(album, parse("http://tidal.com/album/58990523"))
        assertEquals(album, parse("HTTPS://TIDAL.COM/album/58990523"))
    }

    @Test
    fun `query, fragment, trailing u, a locale and browse are set aside`() {
        val album = MusicLink.TidalAlbum("58990523")
        assertEquals(album, parse("https://tidal.com/album/58990523?utm_source=x&u=1"))
        assertEquals(album, parse("https://tidal.com/album/58990523#top"))
        assertEquals(album, parse("https://tidal.com/album/58990523/u"))
        assertEquals(album, parse("https://tidal.com/browse/album/58990523"))
        assertEquals(album, parse("https://tidal.com/browse/album/58990523/u?x=1"))
        assertEquals(album, parse("https://tidal.com/de/album/58990523"))
        assertEquals(album, parse("https://listen.tidal.com/pt-br/browse/album/58990523/u"))
    }

    @Test
    fun `an album with a slug takes the last all-digit segment`() {
        assertEquals(MusicLink.TidalAlbum("123456"), parse("https://tidal.com/album/some-slug/123456"))
        // A numeric slug before the id: the id is the last digits segment.
        assertEquals(MusicLink.TidalAlbum("58990523"), parse("https://tidal.com/album/1989/58990523"))
        assertEquals(MusicLink.TidalAlbum("58990523"), parse("https://tidal.com/album/1989/58990523/u"))
        assertEquals(MusicLink.TidalAlbum("58990523", "77"), parse("https://tidal.com/album/1989/58990523/track/77"))
        assertEquals(MusicLink.TidalAlbum("1989"), parse("https://tidal.com/album/1989/%2e%2e")) // only digits ever reach a request
        assertNull(parse("https://tidal.com/album/../58990523x"))
    }

    @Test
    fun `an album's track link names the song`() {
        assertEquals(MusicLink.TidalAlbum("58990523", "58990525"), parse("https://tidal.com/album/58990523/track/58990525"))
        assertEquals(MusicLink.TidalAlbum("58990523", "58990525"), parse("https://tidal.com/browse/album/58990523/track/58990525/u"))
        // A track with an id that is no id is just the album.
        assertEquals(MusicLink.TidalAlbum("58990523"), parse("https://tidal.com/album/58990523/track/0123"))
    }

    @Test
    fun `a song link alone`() {
        assertEquals(MusicLink.TidalTrack("58990525"), parse("https://tidal.com/track/58990525"))
        assertEquals(MusicLink.TidalTrack("58990525"), parse("https://tidal.com/browse/track/58990525?u"))
    }

    @Test
    fun `other kinds are unsupported, not ignored`() {
        assertEquals(MusicLink.TidalUnsupported("playlist"), parse("https://tidal.com/playlist/36ea71a8-445e-41a4-82ab-6628c581535d"))
        assertEquals(MusicLink.TidalUnsupported("artist"), parse("https://tidal.com/browse/artist/3566483"))
        assertEquals(MusicLink.TidalUnsupported("mix"), parse("https://tidal.com/mix/0123abc"))
        assertEquals(MusicLink.TidalUnsupported("video"), parse("https://tidal.com/video/12345678"))
    }

    @Test
    fun `junk is not a tidal link`() {
        assertNull(parse("https://tidal.com/"))
        assertNull(parse("https://tidal.com/album"))
        assertNull(parse("https://tidal.com/album/abc"))
        assertNull(parse("https://tidal.com/album/12345678901")) // 11 digits
        assertNull(parse("https://tidal.com/album/0123"))        // leading zero
        assertNull(parse("https://tidal.com/album/0"))
        assertNull(parse("https://tidal.com/track/12a"))
        assertNull(parse("https://tidal.com/track/12345678901"))
        assertNull(parse("https://tidal.com/playlist"))
        assertNull(parse("https://tidal.com/search?q=x"))
        assertNull(parse("https://example.com/album/58990523"))
        assertNull(parse("https://nottidal.com/album/58990523"))
        assertNull(parse("https://tidal.com.evil.example/album/58990523"))
        assertNull(parse("ftp://tidal.com/album/58990523"))
        assertNull(parse("https://user@tidal.com/album/58990523"))        // userinfo
        assertNull(parse("https://user:pw@tidal.com/album/58990523"))
        assertNull(parse("https://tidal.com:8443/album/58990523"))        // a port
        assertNull(parse("https://tidal.com./album/58990523"))            // a trailing-dot host
        assertNull(parse("https://tidal.com/album/\u0661\u0662\u0663")) // Arabic-Indic digits are not digits here
        assertNull(parse("https://tidal.com/album/\uFF11\uFF12\uFF13")) // full-width digits
    }

    @Test
    fun `a ten digit id is the longest`() {
        assertEquals(MusicLink.TidalAlbum("1234567890"), parse("https://tidal.com/album/1234567890"))
        assertEquals(MusicLink.TidalAlbum("1"), parse("https://tidal.com/album/1"))
    }

    @Test
    fun `found in shared text`() {
        assertEquals(
            "https://tidal.com/album/58990523?u",
            MusicLinks.findUrl("Listen to this on TIDAL https://tidal.com/album/58990523?u."),
        )
    }
}
