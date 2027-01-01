package com.stash.core.media.service

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DiscordWordsTest {
    private fun song(id: String = "7", title: String = "Song", change: MediaMetadata.Builder.() -> Unit = {}) =
        MediaItem.Builder().setMediaId(id)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist("Artist").setAlbumTitle("Album").apply(change).build())
            .build()

    @Test fun `a lyric line on the car's screen is nothing new to Discord`() {
        val plain = discordWords(song())
        assertEquals(plain, discordWords(song { setDisplayTitle("Song").setSubtitle("the first line") }))
        assertEquals(plain, discordWords(song { setDisplayTitle("Song").setSubtitle("the second line") }))
    }

    @Test fun `another song, or other words for it, is`() {
        val plain = discordWords(song())
        assertNotEquals(plain, discordWords(song(id = "8")))
        assertNotEquals(plain, discordWords(song(title = "Song (Live)")))
        assertNotEquals(plain, discordWords(song { setAlbumTitle("Another album") }))
        assertNull(discordWords(null))
    }
}
