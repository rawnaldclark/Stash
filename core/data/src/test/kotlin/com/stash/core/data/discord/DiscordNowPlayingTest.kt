package com.stash.core.data.discord

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The card on the Discord profile: the desktop app's, line by line (stash-desktop, crates/stashd/src/discord.rs). */
class DiscordNowPlayingTest {

    private val cover = "https://covers.example/santeria.jpg"

    private fun card(title: String = "Santeria", artist: String = "Sublime", album: String = "Sublime", art: String? = cover) =
        nowPlayingActivity(title, artist, album, art, DiscordActivity.Timestamps(start = 970_000, end = 1_170_000))

    @Test
    fun `the card is the desktop's`() {
        val sent = Json.encodeToString(DiscordActivity.serializer(), card())
        assertEquals(
            Json.parseToJsonElement(
                """
                {
                  "application_id": "934292861724270632",
                  "platform": "android",
                  "type": 2,
                  "name": "Santeria",
                  "status_display_type": 2,
                  "details": "Santeria",
                  "state": "Sublime",
                  "timestamps": { "start": 970000, "end": 1170000 },
                  "assets": {
                    "large_image": "https://covers.example/santeria.jpg",
                    "large_text": "Sublime · on Stash",
                    "small_image": "https://play.stashfm.app/icons/icon-512.png",
                    "small_text": "Stash"
                  },
                  "buttons": ["Listen on Stash"],
                  "metadata": { "button_urls": ["https://stashfm.app"] }
                }
                """,
            ),
            Json.parseToJsonElement(sent),
        )
    }

    @Test
    fun `without a cover the mark is the picture, with no second mark on it`() {
        for (art in listOf(null, "http://covers.example/a.jpg", "content://media/1", "https://covers.example/" + "a".repeat(300))) {
            val assets = card(art = art).assets!!
            assertEquals(STASH_MARK, assets.largeImage)
            assertNull(assets.smallImage)
            assertNull(assets.smallText)
        }
    }

    @Test
    fun `Stash is named whatever the album`() {
        assertEquals("on Stash", card(album = "  ").assets!!.largeText)
        val long = card(album = "a".repeat(300)).assets!!.largeText!!
        assertEquals(128, long.length)
        assertTrue(long, long.endsWith("a… · on Stash"))
    }

    @Test
    fun `an unknown artist is left out`() {
        assertNull(card(artist = " ").state)
    }

    @Test
    fun `lines fit Discord's 2 to 128 characters`() {
        assertEquals("X\u2800", card(title = "X").name)
        val long = card(title = "é".repeat(300))
        assertEquals(128, long.details!!.length)
        assertTrue(long.details!!.endsWith("é…"))
        // the cut falls inside an emoji: the emoji goes, not half of it
        val emoji = card(title = "a".repeat(126) + "🎵🎵").name!!
        assertEquals("a".repeat(126) + "…", emoji)
    }

    @Test
    fun `plainer wordings lose the button first, the song as the top line last`() {
        val (whole, noButton, old) = card().wordings()
        assertEquals(card(), whole)
        assertEquals("Santeria", noButton.name)
        assertNull(noButton.buttons)
        assertNull(noButton.metadata)
        assertEquals("Stash", old.name)
        assertNull(old.statusDisplayType)
        assertEquals("Sublime · on Stash", old.assets!!.largeText)
    }
}
