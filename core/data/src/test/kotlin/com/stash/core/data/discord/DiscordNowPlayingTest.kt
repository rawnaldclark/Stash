package com.stash.core.data.discord

import com.stash.core.data.prefs.DiscordStatusLine
import com.stash.core.data.prefs.DiscordStatusOptions
import com.stash.core.data.prefs.DiscordStatusVerb
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** How each option words the activity Discord gets. */
class DiscordNowPlayingTest {

    private val song = DiscordNowPlaying(
        title = "Song",
        artist = "Artist",
        album = "Album",
        albumArtUrl = "https://covers.example/a.jpg",
        timestamps = DiscordActivity.Timestamps(start = 1_000, end = 2_000),
    )

    @Test
    fun `untouched options send what Stash always sent`() {
        val activity = song.toActivity(DiscordStatusOptions())

        assertEquals(
            DiscordActivity(
                applicationId = DiscordRpcConfig.CLIENT_ID,
                name = "Stash",
                platform = "android",
                type = 2,
                details = "Song",
                state = "Artist",
                assets = DiscordActivity.Assets(largeText = "Album", largeImage = "https://covers.example/a.jpg"),
                timestamps = DiscordActivity.Timestamps(start = 1_000, end = 2_000),
            ),
            activity,
        )
        assertFalse(Json.encodeToString(DiscordActivity.serializer(), activity).contains("status_display_type"))
    }

    @Test
    fun `the short status can show the song or the artist`() {
        assertEquals(2, song.toActivity(DiscordStatusOptions(line = DiscordStatusLine.SONG)).statusDisplayType)
        assertEquals(1, song.toActivity(DiscordStatusOptions(line = DiscordStatusLine.ARTIST)).statusDisplayType)
    }

    @Test
    fun `an unknown artist leaves the song in the short status`() {
        val activity = song.copy(artist = "").toActivity(DiscordStatusOptions(line = DiscordStatusLine.ARTIST))

        assertEquals(2, activity.statusDisplayType)
    }

    @Test
    fun `Playing and the listener's own title change nothing else`() {
        val plain = song.toActivity(DiscordStatusOptions())
        val worded = song.toActivity(DiscordStatusOptions(verb = DiscordStatusVerb.PLAYING, title = "my records"))

        assertEquals(plain.copy(type = 0, name = "my records"), worded)
    }
}
