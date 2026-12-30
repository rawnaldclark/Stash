package com.stash.core.media.streaming

import java.io.FileNotFoundException

/**
 * No source has the song, and YouTube, the last of them, refuses this phone's searches just now, so whether it has it can't be
 * known ([StreamSourceRegistry.searchRefusedFor]). A [FileNotFoundException], because Media3 tries any other failure of an open
 * three times more, paused or not: on a Pixel 5 (2026-12-29) a song stayed silent for minutes that way, unsaid. This one is
 * final, and `onPlayerError` moves on and says why. Known by its message too: an error keeps no more of its cause on the way
 * to the player's listeners.
 */
class YouTubeSearchRefusedException(trackId: Long) :
    FileNotFoundException("$MESSAGE_PREFIX (track $trackId)") {

    companion object {
        internal const val MESSAGE_PREFIX = "YouTube refuses this phone's searches just now"

        /** Whether [error], or what caused it, is such a song. */
        fun isIn(error: Throwable?): Boolean = generateSequence(error) { it.cause }.take(MAX_CAUSES).any {
            it is YouTubeSearchRefusedException || it.message?.startsWith(MESSAGE_PREFIX) == true
        }

        private const val MAX_CAUSES = 8
    }
}
