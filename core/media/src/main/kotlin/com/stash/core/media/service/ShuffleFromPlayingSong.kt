package com.stash.core.media.service

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import kotlin.random.Random

/**
 * Under shuffle, the playing song is the first of the shuffled order, so every other song is still
 * to come. Media3 alone puts it at a random place in the order: the songs before that place left
 * "Up next" and, with repeat off, never played.
 *
 * The order is made when shuffle goes on and when a whole new queue arrives with shuffle already
 * on. An edit of the same queue (an insert, a removal, a move) keeps the order it has, so songs
 * already heard don't come back. A big queue's window keeps its own order (see
 * [StashPlaybackService.COMMAND_KEEP_TIMELINE_ORDER]): the caller passes that as `ownOrder`.
 *
 * Main thread.
 */
@OptIn(UnstableApi::class)
internal class ShuffleFromPlayingSong(private val random: Random = Random.Default) {

    /** The ids Media3 gave the songs of the queue last seen; they survive every edit of that queue. */
    private var queue: Set<Any> = emptySet()

    /** [player] took over the same queue (a crossfade's other player): its ids are new, the queue isn't. */
    fun follow(player: ExoPlayer) {
        queue = idsOf(player.currentTimeline)
    }

    fun onShuffleModeChanged(player: ExoPlayer, ownOrder: Boolean) {
        if (!ownOrder) startAtPlayingSong(player)
    }

    fun onTimelineChanged(player: ExoPlayer, ownOrder: Boolean) {
        val now = idsOf(player.currentTimeline)
        val newQueue = now.isNotEmpty() && now.none { it in queue }
        queue = now
        if (newQueue && !ownOrder) startAtPlayingSong(player)
    }

    private fun startAtPlayingSong(player: ExoPlayer) {
        val count = player.mediaItemCount
        val playing = player.currentMediaItemIndex
        if (!player.shuffleModeEnabled || count < 2 || playing !in 0 until count) return
        val rest = (0 until count).filter { it != playing }.shuffled(random)
        player.setShuffleOrder(
            DefaultShuffleOrder((listOf(playing) + rest).toIntArray(), SystemClock.elapsedRealtime()),
        )
    }

    private fun idsOf(timeline: Timeline): Set<Any> {
        val window = Timeline.Window()
        return (0 until timeline.windowCount).mapTo(HashSet()) { timeline.getWindow(it, window).uid }
    }
}
