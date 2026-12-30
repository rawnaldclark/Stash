package com.stash.core.media.service

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.media.radio.InternetStation
import com.stash.core.media.radio.mediaItem
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

/** [ShuffleFromPlayingSong] on a real ExoPlayer, told of changes the way the service is. */
@RunWith(RobolectricTestRunner::class)
class ShuffleFromPlayingSongTest {

    private lateinit var player: ExoPlayer
    private val shuffle = ShuffleFromPlayingSong()
    private var ownOrder = false

    @Before
    fun setUp() {
        player = newPlayer()
        player.addListener(listenerFor(player))
    }

    @After
    fun tearDown() {
        player.release()
    }

    private fun newPlayer() = ExoPlayer.Builder(ApplicationProvider.getApplicationContext()).build()

    private fun listenerFor(player: ExoPlayer) = object : Player.Listener {
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) =
            shuffle.onShuffleModeChanged(player, ownOrder)

        override fun onTimelineChanged(timeline: Timeline, reason: Int) =
            shuffle.onTimelineChanged(player, ownOrder)
    }

    private fun items(range: IntRange) =
        range.map { MediaItem.Builder().setMediaId("$it").setUri("file:///s/$it.opus").build() }

    private fun ids(range: IntRange) = range.map(Int::toString)

    /** The ids in the order [player] plays them under shuffle. */
    private fun walk(player: ExoPlayer = this.player): List<String> {
        ShadowLooper.idleMainLooper()
        val timeline = player.currentTimeline
        val out = mutableListOf<String>()
        var i = timeline.getFirstWindowIndex(true)
        while (i != C.INDEX_UNSET) {
            out += player.getMediaItemAt(i).mediaId
            i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, true)
        }
        return out
    }

    @Test
    fun `shuffle turned on part-way leaves every other song to come`() {
        player.setMediaItems(items(0..59), 25, 0L)
        player.shuffleModeEnabled = true

        val walk = walk()
        assertThat(walk.first()).isEqualTo("25")
        assertThat(walk).containsExactlyElementsIn(ids(0..59))
        assertThat(walk.drop(1)).isNotEqualTo(ids(0..59) - "25")
    }

    @Test
    fun `a new queue with shuffle already on starts at the tapped song`() {
        player.shuffleModeEnabled = true
        player.setMediaItems(items(0..59), 40, 0L)
        assertThat(walk().first()).isEqualTo("40")

        player.setMediaItems(items(100..159), 30, 0L)
        val walk = walk()
        assertThat(walk.first()).isEqualTo("130")
        assertThat(walk).containsExactlyElementsIn(ids(100..159))
    }

    @Test
    fun `the same songs set again are a new queue`() {
        player.shuffleModeEnabled = true
        player.setMediaItems(items(0..59), 5, 0L)
        walk()
        player.setMediaItems(items(0..59), 50, 0L)
        assertThat(walk().first()).isEqualTo("50")
    }

    @Test
    fun `music back from behind a live station keeps the order it had`() {
        player.shuffleModeEnabled = true
        player.setMediaItems(items(0..59), 25, 0L)
        val before = walk()
        val order = before.map(String::toInt).toIntArray()
        val station = InternetStation("Coast", "https://radio.example.org/live").mediaItem()
        player.setMediaItem(station)
        walk()

        shuffle.orderNextQueue(order)
        player.setMediaItems(items(0..59), 40, 0L)
        assertThat(walk()).isEqualTo(before)
        assertThat(player.currentMediaItem!!.mediaId).isEqualTo("40")

        // Only that queue: the next one the listener plays starts at its own song.
        player.setMediaItems(items(0..59), 7, 0L)
        assertThat(walk().first()).isEqualTo("7")

        // Stopped at once: the station itself lands after the order, and before the music.
        shuffle.orderNextQueue(order)
        player.setMediaItem(station)
        walk()
        player.setMediaItems(items(0..59), 40, 0L)
        assertThat(walk()).isEqualTo(before)
    }

    @Test
    fun `an order for another queue is let go`() {
        player.shuffleModeEnabled = true
        shuffle.orderNextQueue(IntArray(5) { 4 - it })
        player.setMediaItems(items(0..59), 40, 0L)
        assertThat(walk().first()).isEqualTo("40")
        player.setMediaItems(items(0..4), 2, 0L)
        assertThat(walk().first()).isEqualTo("2")
    }

    @Test
    fun `an edit of the queue keeps the order, so heard songs stay heard`() {
        player.setMediaItems(items(0..59), 25, 0L)
        player.shuffleModeEnabled = true
        val before = walk()

        // Three songs on, as the player would go.
        player.seekTo(before[3].toInt(), 0L)
        player.addMediaItems(items(60..64))
        assertThat(walk().filter { it.toInt() < 60 }).isEqualTo(before)

        player.removeMediaItem(before[10].toInt())
        assertThat(walk().filter { it.toInt() < 60 }).isEqualTo(before - before[10])

        // The playing song itself removed.
        val playing = player.currentMediaItem!!.mediaId
        player.removeMediaItem(player.currentMediaItemIndex)
        assertThat(walk().filter { it.toInt() < 60 }).isEqualTo(before - before[10] - playing)
    }

    @Test
    fun `a player that takes over the queue keeps its order`() {
        player.setMediaItems(items(0..59), 25, 0L)
        player.shuffleModeEnabled = true
        walk()

        val other = newPlayer()
        try {
            other.shuffleModeEnabled = true
            other.setMediaItems(items(0..59), 7, 0L)
            val before = walk(other)
            other.addListener(listenerFor(other))
            shuffle.follow(other)

            other.addMediaItems(items(60..60))
            assertThat(walk(other) - "60").isEqualTo(before)
        } finally {
            other.release()
        }
    }

    @Test
    fun `a big queue's window keeps its own order`() {
        ownOrder = true
        player.setMediaItems(items(0..59), 25, 0L)
        player.shuffleModeEnabled = true
        keepShuffleWalkInTimelineOrder(player)
        assertThat(walk()).isEqualTo(ids(0..59))
    }

    @Test
    fun `with shuffle off the list plays as it is`() {
        player.setMediaItems(items(0..59), 25, 0L)
        ShadowLooper.idleMainLooper()
        assertThat(player.nextMediaItemIndex).isEqualTo(26)
    }
}
