package com.stash.core.media

/**
 * Emitted by [PlayerRepository] when consecutive stream errors hit
 * the cascade-guard threshold, or when the last song in the queue fails
 * (there is nothing to skip to). UI surfaces a notice; the player itself
 * is already paused (stopped, at the end of the queue) by the time this fires.
 */
data class StreamingHaltedEvent(
    val failingTitle: String?,
    val consecutiveErrorCount: Int,
    /**
     * The songs failed on a cast speaker (it couldn't fetch or play them), not as streams on this phone:
     * the notice points at the speaker and the network, not at the connection or the song's source.
     */
    val onSpeaker: Boolean = false,
)
