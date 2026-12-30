package com.stash.core.media

/**
 * Decides how [PlayerRepositoryImpl] reacts to a streamed-track playback error.
 *
 * Two behaviours in one small state machine:
 *
 *  1. **Retry the same track first.** A streamed track that hits a transient
 *     error — a mobile-network stall, a dropped CDN connection, an expired URL —
 *     used to skip straight to the next track on the FIRST error. That is the
 *     "songs randomly cut off and skip" cluster (#420/401/334/266/209): one blip
 *     on a cellular connection = a lost track. The first error for a given item
 *     now returns [Verdict.RetrySameItem] so the player re-prepares it in place
 *     (position preserved); only if it keeps failing do we fall through to skip.
 *     Bounded to ONE retry per item so a genuinely-dead URL cannot loop.
 *
 *  2. **Bound the skip cascade.** Once retries are exhausted, skips accumulate;
 *     after [threshold] of them with no successful playback or user transport in
 *     between, return [Verdict.Halt] instead of silently draining the queue.
 *
 * Not thread-safe by itself — caller must invoke from the single MediaController
 * callback thread (which is what we already do).
 */
class StreamErrorCascadeGuard(
    private val threshold: Int = 3,
    /** The most local skips in a row before playback stops, however long the queue: see [onLocalSkip]. */
    private val localSkipLimit: Int = LOCAL_SKIP_LIMIT,
) {
    init {
        require(threshold >= 1) { "threshold must be >= 1, got $threshold" }
        require(localSkipLimit >= 1) { "localSkipLimit must be >= 1, got $localSkipLimit" }
    }

    private var consecutiveErrors: Int = 0

    /** The errors counted since playback last started: what a halt at the end of the queue reports. */
    val consecutiveErrorCount: Int get() = consecutiveErrors

    /**
     * The item that has already spent its one same-track retry. Kept across
     * [onPlaybackStarted] on purpose: a track that reaches READY and then errors
     * again immediately must NOT re-retry (that is the infinite-retry trap), only
     * a deliberate [onUserTransport] rearms it.
     */
    private var retriedItemKey: String? = null

    /** Local-file skips since anything last played; see [onLocalSkip]. */
    private var consecutiveLocalSkips: Int = 0

    /** The local skips counted since anything last played: what a stop after a run of them reports. */
    val consecutiveLocalSkipCount: Int get() = consecutiveLocalSkips

    /** This run of skips has already said why a song couldn't play; see [firstNoticeInRun]. */
    private var noticeGiven: Boolean = false

    sealed class Verdict {
        /** Re-prepare the CURRENT item in place before considering a skip. */
        data object RetrySameItem : Verdict()
        /** Skip to the next item. */
        data object Recover : Verdict()
        /** Stop skipping and halt — the backend is cascading. */
        data class Halt(val consecutiveErrors: Int) : Verdict()
    }

    /**
     * @param itemKey a stable identity for the failing item (its mediaId). The
     *   first error for a not-yet-retried item retries it; `null` (no stable id)
     *   skips retry and counts immediately, preserving the pre-retry behaviour.
     */
    fun onError(itemKey: String?): Verdict {
        if (itemKey != null && itemKey != retriedItemKey) {
            retriedItemKey = itemKey
            return Verdict.RetrySameItem
        }
        consecutiveErrors += 1
        return if (consecutiveErrors >= threshold) Verdict.Halt(consecutiveErrors) else Verdict.Recover
    }

    /**
     * A local file failed and is about to be skipped (offline, so no stream
     * fallback). Returns true when that skip should NOT happen: [queueSize]
     * skips in a row with nothing playing in between means every item in the
     * queue has failed. Local failures stay out of the streaming cascade (one
     * bad download is not a backend outage), but uncounted, an unmounted SD
     * card or revoked folder access with repeat-all on cycled error, skip,
     * prepare several times a second forever: hasNextMediaItem() is always
     * true there, and playWhenReady never dropped, so the idle stop never
     * armed either.
     *
     * A long queue stops sooner, after [localSkipLimit] in a row: a library
     * of thousands whose files this phone can't decode (#1018: ALAC) would
     * otherwise race through every one of them. A stream whose audio the
     * phone can't decode is counted here too: that is the song's format, not
     * a failing source, so it is no business of the streaming cascade.
     */
    fun onLocalSkip(queueSize: Int): Boolean {
        consecutiveLocalSkips += 1
        return consecutiveLocalSkips >= queueSize.coerceIn(1, localSkipLimit)
    }

    /**
     * True the first time it is asked in a run of skips (nothing played since): the one time that
     * run says why a song couldn't play. A run of skipped songs is one notice, not one per song.
     */
    fun firstNoticeInRun(): Boolean {
        if (noticeGiven) return false
        noticeGiven = true
        return true
    }

    /** A track actually started playing — backend is alive; reset the skip count. */
    fun onPlaybackStarted() {
        consecutiveErrors = 0
        consecutiveLocalSkips = 0
        noticeGiven = false
    }

    /** User did something deliberate (next/prev/seek/play) — rearm everything. */
    fun onUserTransport() {
        consecutiveErrors = 0
        consecutiveLocalSkips = 0
        noticeGiven = false
        retriedItemKey = null
    }

    /**
     * The player is to play again, whoever asked for it. After a [Verdict.Halt], which pauses it, that is the user, as in
     * [onUserTransport]. Otherwise it changes nothing: the player also pauses and goes on by itself in the middle of a run (a
     * call that ends, a song handed to another player), and a song must not get its retry back each time.
     */
    fun onPlayAgain() {
        if (consecutiveErrors >= threshold) onUserTransport()
    }

    companion object {
        /**
         * Local skips in a row that stop playback even when the queue is longer. Enough that a
         * mixed library (some songs this phone can't play) rarely stops, few enough that a queue
         * where nothing can play stops within seconds.
         */
        const val LOCAL_SKIP_LIMIT = 10
    }
}
