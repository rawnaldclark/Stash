package com.stash.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

/** [PlaybackSource] survives the DataStore round trip the saved queue takes. */
class PlaybackSourceTest {

    @Test fun `every source round-trips through serialize and deserialize`() {
        val sources = listOf(
            PlaybackSource.Library,
            PlaybackSource.Liked("ALL"),
            PlaybackSource.Playlist(42L, "Chill Vibes"),
            PlaybackSource.Artist("Portishead"),
            PlaybackSource.Album("Dummy", "Portishead"),
            PlaybackSource.Album("Dummy", "Portishead", PlaybackSource.streamedAlbumId("YOUTUBE", "MPREb_abc")),
            PlaybackSource.Album("Dummy", "Portishead", PlaybackSource.savedAlbumId(42L)),
            PlaybackSource.Radio("Glory Box"),
            PlaybackSource.Search,
            PlaybackSource.AllSongs,
            PlaybackSource.Handoff("Late night"),
            PlaybackSource.Listening("History · Sat, Oct 11"),
            PlaybackSource.Community("AAAAAAAA", "sad boy hours"),
            PlaybackSource.Unknown,
        )
        for (source in sources) {
            assertEquals(source, PlaybackSource.deserialize(source.serialize()))
        }
    }

    @Test fun `an album saved before streamed albums had an id reads back as a library album`() {
        assertEquals(PlaybackSource.Album("Dummy", "Portishead"), PlaybackSource.deserialize("ALBUM|Dummy|Portishead"))
        assertEquals("ALBUM|Dummy|Portishead|QOBUZ:123", PlaybackSource.Album("Dummy", "Portishead", "QOBUZ:123").serialize())
    }

    @Test fun `a listening label keeps a pipe inside it`() {
        val source = PlaybackSource.Listening("History | Today")
        assertEquals("LISTENING|History | Today", source.serialize())
        assertEquals(source, PlaybackSource.deserialize(source.serialize()))
    }

    @Test fun `a listening source shows its label as Playing from`() {
        assertEquals("History · Today", PlaybackSource.Listening("History · Today").displayLabel)
    }

    @Test fun `a bare LISTENING reads as an empty label, not Unknown`() {
        assertEquals(PlaybackSource.Listening(""), PlaybackSource.deserialize("LISTENING"))
    }

    @Test fun `a community post shows its title as Playing from, and keeps a pipe in it`() {
        val source = PlaybackSource.Community("AAAAAAAA", "late | night")
        assertEquals("late | night", source.displayLabel)
        assertEquals(source, PlaybackSource.deserialize(source.serialize()))
    }
}
