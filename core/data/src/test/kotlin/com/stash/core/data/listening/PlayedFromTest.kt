package com.stash.core.data.listening

import com.stash.core.model.PlaybackSource
import com.stash.core.model.PlaylistType
import org.junit.Assert.assertEquals
import org.junit.Test

/** What a listen keeps of the queue it was played from (v83, Home's mixed "Your listening" rail). */
class PlayedFromTest {

    @Test fun `an album keeps its name, artist and the id that finds it again`() {
        assertEquals(
            PlayedFrom("album", "YOUTUBE:MPREb_x", "Dummy", "Portishead"),
            PlayedFrom.of(PlaybackSource.Album("Dummy", "Portishead", "YOUTUBE:MPREb_x"), null),
        )
        assertEquals(PlayedFrom("album", null, "Dummy", null), PlayedFrom.of(PlaybackSource.Album("Dummy", ""), null))
        // Nameless, it could be neither shown nor found: none.
        assertEquals(PlayedFrom.NONE, PlayedFrom.of(PlaybackSource.Album(" ", "Portishead"), null))
    }

    @Test fun `a playlist is a mix when the app or a service makes it`() {
        val source = PlaybackSource.Playlist(9, "Daily Discover")
        for (type in listOf(PlaylistType.STASH_MIX, PlaylistType.DAILY_MIX, PlaylistType.DOWNLOADS_MIX)) {
            assertEquals(PlayedFrom("mix", "9", "Daily Discover"), PlayedFrom.of(source, type))
        }
        for (type in listOf(PlaylistType.CUSTOM, PlaylistType.LIKED_SONGS, null)) {
            assertEquals(PlayedFrom("playlist", "9", "Daily Discover"), PlayedFrom.of(source, type))
        }
    }

    @Test fun `the Liked list keeps its filter, and the rest say only what they were`() {
        assertEquals(PlayedFrom("liked", "SPOTIFY"), PlayedFrom.of(PlaybackSource.Liked("SPOTIFY"), null))
        assertEquals(PlayedFrom("liked", "ALL"), PlayedFrom.of(PlaybackSource.Liked(""), null))
        assertEquals(PlayedFrom("artist", name = "Portishead"), PlayedFrom.of(PlaybackSource.Artist("Portishead"), null))
        assertEquals(PlayedFrom("radio", name = "Glory Box"), PlayedFrom.of(PlaybackSource.Radio("Glory Box"), null))
        assertEquals(PlayedFrom("search"), PlayedFrom.of(PlaybackSource.Search, null))
        for (source in listOf(
            PlaybackSource.Library, PlaybackSource.AllSongs, PlaybackSource.Unknown, PlaybackSource.Handoff("Chill"),
            PlaybackSource.Listening("Recently played"), PlaybackSource.Community("p1", "Post"),
        )) {
            assertEquals(PlayedFrom.NONE, PlayedFrom.of(source, null))
        }
    }
}
