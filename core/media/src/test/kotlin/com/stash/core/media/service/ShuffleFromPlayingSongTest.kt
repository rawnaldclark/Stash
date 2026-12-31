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
    fun `the last session plays in the order the screen listed it`() {
        player.shuffleModeEnabled = true
        shuffle.orderNextQueue(intArrayOf(2, 0, 4, 1, 3))
        player.setMediaItems(items(0..4), 2, 0L)
        assertThat(walk()).containsExactly("2", "0", "4", "1", "3").inOrder()

        // Only that queue: the next one of its size starts at its own song.
        player.setMediaItems(items(10..14), 3, 0L)
        assertThat(walk().first()).isEqualTo("13")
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
    fun `a radio carrying on from one song plays all its songs after it, in their order`() {
        player.shuffleModeEnabled = true
        player.setMediaItems(items(0..0), 0, 0L)
        walk()

        player.addMediaItems(items(1..25))

        assertThat(walk()).isEqualTo(ids(0..25))
    }

    @Test
    fun `songs added at the end play last, whichever song plays`() {
        player.setMediaItems(items(0..59), 25, 0L)
        player.shuffleModeEnabled = true
        val before = walk()
        player.seekTo(before[20].toInt(), 0L)

        player.addMediaItems(items(60..64))
        player.addMediaItems(items(65..65))

        assertThat(walk()).isEqualTo(before + ids(60..65))
    }

    @Test
    fun `a song put in another's slot plays when that one would have`() {
        player.setMediaItems(items(0..59), 25, 0L)
        player.shuffleModeEnabled = true
        val before = walk()

        // Another address, as when the next song's stream is found: Media3 takes it for a new song.
        val slot = before[1].toInt()
        player.replaceMediaItem(slot, MediaItem.Builder().setMediaId("$slot").setUri("https://example.test/$slot").build())

        assertThat(walk()).isEqualTo(before)
    }

    @Test
    fun `the app's order gets here before the songs it is for, and waits for them`() {
        player.setMediaItems(items(0..4), 2, 0L)
        player.shuffleModeEnabled = true
        walk()

        // Undo of a swipe: song 9 back at slot 1, third to play.
        val order = intArrayOf(3, 0, 1, 5, 2, 4)
        assertThat(shuffle.order(player, order)).isTrue()
        player.addMediaItem(1, items(9..9).single())

        assertThat(walk()).containsExactly("2", "0", "9", "4", "1", "3").inOrder()

        // Used once: the next edit is not that order's.
        player.addMediaItem(items(10..10).single())
        assertThat(walk()).containsExactly("2", "0", "9", "4", "1", "3", "10").inOrder()
    }

    @Test
    fun `an order that comes before shuffle goes on is the order it goes on with`() {
        player.setMediaItems(items(0..1), 0, 0L)
        walk()

        // A queue from another device: its order, then the rest of its songs, then shuffle.
        assertThat(shuffle.order(player, intArrayOf(2, 4, 0, 3, 1))).isTrue()
        player.addMediaItems(0, items(10..11))
        player.addMediaItems(items(12..12))
        player.shuffleModeEnabled = true

        assertThat(walk()).containsExactly("0", "12", "10", "1", "11").inOrder()
    }

    @Test
    fun `an order whose songs never came is not a later queue's`() {
        player.setMediaItems(items(0..4), 2, 0L)
        player.shuffleModeEnabled = true
        walk()

        shuffle.order(player, intArrayOf(0, 1, 2, 3, 4, 5)) // the song it is for is refused
        player.setMediaItems(items(10..15), 3, 0L)

        assertThat(walk().first()).isEqualTo("13")
    }

    @Test
    fun `an order that isn't one is refused`() {
        player.setMediaItems(items(0..2), 0, 0L)
        player.shuffleModeEnabled = true
        val before = walk()

        assertThat(shuffle.order(player, intArrayOf(0, 0, 1))).isFalse()
        assertThat(walk()).isEqualTo(before)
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
            assertThat(walk(other)).isEqualTo(before + "60")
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
