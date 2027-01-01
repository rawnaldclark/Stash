package com.stash.core.media

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper

/**
 * Plays [player] to [positionMs] into item [index], then lets every event that made reach its listeners. The player is still
 * playing, and stands still only because the test clock does: it moves while the main looper is run, and not between two calls.
 *
 * Not Media3's `playUntilPosition`, which blocks the playback thread at the position. Once that block is let go (by the next
 * wait), the clock hands out messages for two threads at once instead of one at a time, and the player plays on while another
 * thread hasn't had its turn: the test's own, or a second player's. On a busy machine (CI) it was then past the next position
 * before that was asked for (a timeout), an event was still on its way, the song fading in was seconds behind the one fading
 * out, or the clock ran on without the playback thread ("stuck").
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun playTo(player: ExoPlayer, positionMs: Long, index: Int = 0) {
    TestPlayerRunHelper.play(player).untilPositionAtLeast(index, positionMs)
    TestPlayerRunHelper.run(player).untilPendingCommandsAreFullyHandled()
}
