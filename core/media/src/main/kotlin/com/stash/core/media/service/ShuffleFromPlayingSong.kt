package com.stash.core.media.service

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import com.stash.core.media.QueueDisplay
import com.stash.core.media.radio.isBroadcast
import kotlin.random.Random

/**
 * Under shuffle, the playing song is the first of the shuffled order, so every other song is still
 * to come. Media3 alone puts it at a random place in the order: the songs before that place left
 * "Up next" and, with repeat off, never played.
 *
 * The order is made when shuffle goes on and when a whole new queue arrives with shuffle already
 * on. An edit of the same queue (an insert, a removal, a move) keeps the order it has, so songs
 * already heard don't come back. Songs added at the queue's end play last, in the order they were
 * added, and a song put in another's slot plays when that one would have: Media3 gives both a random
 * place, before the playing song too. A one-song queue that a radio carried on from lost the songs
 * that landed there. The app can't see to it: the order it sends ([order]) gets here before the songs
 * do, as a session runs custom commands ahead of queue edits. A big queue's window keeps its own order (see
 * [StashPlaybackService.COMMAND_KEEP_TIMELINE_ORDER]): the caller passes that as `ownOrder`.
 *
 * Main thread.
 */
@OptIn(UnstableApi::class)
internal class ShuffleFromPlayingSong(private val random: Random = Random.Default) {

    /** The ids Media3 gave the songs of the queue last seen, slot by slot; they survive every edit of that queue. */
    private var queue: List<Any> = emptyList()

    /** The slots of [queue] in play order under shuffle. */
    private var playOrder: List<Int> = emptyList()

    /** An [order] that got here ahead of the edit it is for, and when. */
    private var held: Pair<IntArray, Long>? = null

    /** [player] took over the same queue (a crossfade's other player): its ids are new, the queue isn't. */
    fun follow(player: ExoPlayer) = note(player)

    /**
     * The app's play order for the queue, as its slots in that order ([StashPlaybackService.COMMAND_SET_SHUFFLE_ORDER]).
     * One that doesn't fit yet (its songs, or shuffle itself, are still on their way) waits for them, [HOLD_MS] at most.
     * False when it is no play order at all.
     */
    fun order(player: ExoPlayer, order: IntArray): Boolean {
        if (order.sorted() != order.indices.toList()) return false
        held = null
        if (player.shuffleModeEnabled && order.size == player.mediaItemCount) {
            shuffleAs(player, order)
        } else {
            held = order to SystemClock.elapsedRealtime()
        }
        return true
    }

    /** The play order a queue on its way comes back in ([orderNextQueue]). */
    private var comingOrder: IntArray? = null

    /**
     * The next new queue keeps [order] (its timeline indexes in play order) instead of a fresh one: the music a live station
     * stood in front of, or the last session, which the screen lists shuffled before it plays. Told ahead of the queue,
     * whose songs the service still has to look up.
     */
    fun orderNextQueue(order: IntArray) {
        comingOrder = order
    }

    fun onShuffleModeChanged(player: ExoPlayer, ownOrder: Boolean) {
        if (ownOrder || !player.shuffleModeEnabled) return
        takeHeld(player.mediaItemCount)?.let { shuffleAs(player, it) } ?: startAtPlayingSong(player)
    }

    fun onTimelineChanged(player: ExoPlayer, ownOrder: Boolean) {
        val before = queue
        val orderBefore = playOrder
        note(player)
        val now = queue
        if (now.isEmpty() || now == before) return
        val known = before.toHashSet()
        if (now.none { it in known }) {
            val coming = comingOrder?.takeIf { it.size == now.size }
            // A station stopped before it got here arrives first; the queue it was about is still to come.
            if (player.currentMediaItem?.isBroadcast != true) comingOrder = null
            if (ownOrder || !player.shuffleModeEnabled) return
            held = null
            if (coming != null) shuffleAs(player, coming) else startAtPlayingSong(player)
            return
        }
        if (ownOrder || !player.shuffleModeEnabled) return
        val told = takeHeld(now.size)
        val kept = when {
            orderBefore.size != before.size -> null
            // Added at the end: Add to queue, a radio carrying on.
            now.size > before.size && now.subList(0, before.size) == before -> orderBefore + (before.size until now.size)
            // Put in another's slot: the stream found for a song, or for one whose file has gone.
            now.size == before.size && now.indices.all { now[it] == before[it] || now[it] !in known } -> orderBefore
            else -> null
        }
        val order = kept?.toIntArray() ?: told ?: return
        if (order.toList() != playOrder) shuffleAs(player, order)
    }

    /** The [held] order for a queue of [size] songs, once, while it is recent enough to be about this edit. */
    private fun takeHeld(size: Int): IntArray? {
        val (order, since) = held ?: return null
        val recent = SystemClock.elapsedRealtime() - since <= HOLD_MS
        if (!recent || order.size == size) held = null
        return order.takeIf { recent && it.size == size }
    }

    private fun note(player: ExoPlayer) {
        val timeline = player.currentTimeline
        val window = Timeline.Window()
        queue = List(timeline.windowCount) { timeline.getWindow(it, window).uid }
        playOrder = if (timeline.isEmpty) {
            emptyList()
        } else {
            QueueDisplay.walkShuffleOrder(timeline.windowCount, timeline.getFirstWindowIndex(true)) {
                timeline.getNextWindowIndex(it, Player.REPEAT_MODE_OFF, true)
            }
        }
    }

    private fun startAtPlayingSong(player: ExoPlayer) {
        val count = player.mediaItemCount
        val playing = player.currentMediaItemIndex
        if (!player.shuffleModeEnabled || count < 2 || playing !in 0 until count) return
        val rest = (0 until count).filter { it != playing }.shuffled(random)
        shuffleAs(player, (listOf(playing) + rest).toIntArray())
    }

    private fun shuffleAs(player: ExoPlayer, order: IntArray) =
        player.setShuffleOrder(DefaultShuffleOrder(order, SystemClock.elapsedRealtime()))

    private companion object {
        /** How long an order waits for its edit: the service looks added songs up before the player gets them. */
        const val HOLD_MS = 10_000L
    }
}
