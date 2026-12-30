package com.stash.core.media

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class StreamErrorCascadeGuardTest {

    // A streamed track that hits a transient error (mobile-network stall, dropped
    // CDN connection, expired URL) used to skip to the next track on the FIRST
    // error — the "songs randomly cut off and skip" cluster (#420/401/334/266/209).
    // The guard now returns RetrySameItem on the first error for an item so the
    // player re-prepares it in place, and only escalates to skip/halt if it keeps
    // failing.

    @Test
    fun firstErrorForAnItem_retriesSameItem() {
        val guard = StreamErrorCascadeGuard(threshold = 3)
        assertThat(guard.onError("track-1")).isEqualTo(StreamErrorCascadeGuard.Verdict.RetrySameItem)
    }

    @Test
    fun secondErrorForSameItem_recoversBySkipping() {
        val guard = StreamErrorCascadeGuard(threshold = 3)
        guard.onError("track-1") // RetrySameItem
        assertThat(guard.onError("track-1")).isEqualTo(StreamErrorCascadeGuard.Verdict.Recover)
    }

    @Test
    fun eachNewItemGetsItsOwnRetryBeforeCounting() {
        val guard = StreamErrorCascadeGuard(threshold = 3)
        // A dead backend: every track gets one retry, then a skip. The skips are
        // what accumulate toward the halt.
        assertThat(guard.onError("a")).isEqualTo(StreamErrorCascadeGuard.Verdict.RetrySameItem)
        assertThat(guard.onError("a")).isEqualTo(StreamErrorCascadeGuard.Verdict.Recover) // skip 1
        assertThat(guard.onError("b")).isEqualTo(StreamErrorCascadeGuard.Verdict.RetrySameItem)
        assertThat(guard.onError("b")).isEqualTo(StreamErrorCascadeGuard.Verdict.Recover) // skip 2
        assertThat(guard.onError("c")).isEqualTo(StreamErrorCascadeGuard.Verdict.RetrySameItem)
        assertThat(guard.onError("c")).isInstanceOf(StreamErrorCascadeGuard.Verdict.Halt::class.java) // skip 3 -> halt
    }

    @Test
    fun retriedItemThatKeepsFailing_doesNotLoopOnRetry() {
        // The one-retry-per-item guarantee: a genuinely dead URL is retried ONCE,
        // then every subsequent error skips/halts — never an infinite retry.
        val guard = StreamErrorCascadeGuard(threshold = 3)
        guard.onError("x") // RetrySameItem
        assertThat(guard.onError("x")).isEqualTo(StreamErrorCascadeGuard.Verdict.Recover)
        assertThat(guard.onError("x")).isEqualTo(StreamErrorCascadeGuard.Verdict.Recover)
        assertThat(guard.onError("x")).isInstanceOf(StreamErrorCascadeGuard.Verdict.Halt::class.java)
    }

    @Test
    fun nullItemKey_skipsRetryAndCountsImmediately() {
        // No stable id to retry against -> preserve the old skip-first behavior.
        val guard = StreamErrorCascadeGuard(threshold = 3)
        assertThat(guard.onError(null)).isEqualTo(StreamErrorCascadeGuard.Verdict.Recover)
    }

    @Test
    fun thirdConsecutiveSkip_haltsCascade() {
        val guard = StreamErrorCascadeGuard(threshold = 3)
        // Three null-key errors = three skips, no retries.
        guard.onError(null)
        guard.onError(null)
        assertThat(guard.onError(null)).isInstanceOf(StreamErrorCascadeGuard.Verdict.Halt::class.java)
    }

    @Test
    fun successfulPlaybackResetsSkipCounterButNotTheRetryGuard() {
        val guard = StreamErrorCascadeGuard(threshold = 3)
        guard.onError(null); guard.onError(null) // 2 skips
        guard.onPlaybackStarted()
        assertThat(guard.onError(null)).isEqualTo(StreamErrorCascadeGuard.Verdict.Recover) // counter reset
        // A track already retried before playback still must not re-retry after a
        // brief READY -> error blip (that is the infinite-retry trap).
        val g2 = StreamErrorCascadeGuard(threshold = 3)
        g2.onError("y") // RetrySameItem
        g2.onPlaybackStarted()
        assertThat(g2.onError("y")).isEqualTo(StreamErrorCascadeGuard.Verdict.Recover)
    }

    @Test
    fun userTransportRearmsBothCounterAndRetryGuard() {
        val guard = StreamErrorCascadeGuard(threshold = 3)
        guard.onError("z") // RetrySameItem
        guard.onError("z") // Recover
        guard.onUserTransport()
        // Deliberate user action = a fresh slate: the same item may retry again.
        assertThat(guard.onError("z")).isEqualTo(StreamErrorCascadeGuard.Verdict.RetrySameItem)
    }

    @Test
    fun haltVerdict_carriesCount() {
        val guard = StreamErrorCascadeGuard(threshold = 3)
        guard.onError(null); guard.onError(null)
        val verdict = guard.onError(null) as StreamErrorCascadeGuard.Verdict.Halt
        assertThat(verdict.consecutiveErrors).isEqualTo(3)
    }

    @Test
    fun localSkips_stopOnceEveryQueuedItemFailedInARow() {
        // Offline, repeat-all, three downloads whose files are gone: skip, skip, then stop
        // instead of cycling error -> skip -> prepare forever.
        val guard = StreamErrorCascadeGuard(threshold = 3)
        assertThat(guard.onLocalSkip(queueSize = 3)).isFalse()
        assertThat(guard.onLocalSkip(queueSize = 3)).isFalse()
        assertThat(guard.onLocalSkip(queueSize = 3)).isTrue()
    }

    @Test
    fun localSkips_resetWhenSomethingPlaysOrTheUserActs() {
        val guard = StreamErrorCascadeGuard(threshold = 3)
        guard.onLocalSkip(queueSize = 2)
        guard.onPlaybackStarted()
        assertThat(guard.onLocalSkip(queueSize = 2)).isFalse()
        guard.onUserTransport()
        assertThat(guard.onLocalSkip(queueSize = 2)).isFalse()
    }

    @Test
    fun localSkips_stopAfterTheLimitInALongQueue() {
        // #1018: a library of thousands that this phone can't decode stops after a run, not after every song.
        val guard = StreamErrorCascadeGuard(threshold = 3, localSkipLimit = 10)
        repeat(9) { assertThat(guard.onLocalSkip(queueSize = 3_000)).isFalse() }
        assertThat(guard.onLocalSkip(queueSize = 3_000)).isTrue()
        assertThat(guard.consecutiveLocalSkipCount).isEqualTo(10)
    }

    @Test
    fun localSkips_aQueueShorterThanTheLimitStillStopsWhenEverySongFailed() {
        val guard = StreamErrorCascadeGuard(threshold = 3, localSkipLimit = 10)
        assertThat(guard.onLocalSkip(queueSize = 1)).isTrue()
    }

    @Test
    fun localSkipLimit_defaultsToTen() {
        val guard = StreamErrorCascadeGuard()
        repeat(StreamErrorCascadeGuard.LOCAL_SKIP_LIMIT - 1) { assertThat(guard.onLocalSkip(queueSize = 500)).isFalse() }
        assertThat(guard.onLocalSkip(queueSize = 500)).isTrue()
    }

    @Test
    fun firstNoticeInRun_onceUntilSomethingPlaysOrTheUserActs() {
        val guard = StreamErrorCascadeGuard()
        assertThat(guard.firstNoticeInRun()).isTrue()
        assertThat(guard.firstNoticeInRun()).isFalse()
        assertThat(guard.firstNoticeInRun()).isFalse()
        guard.onPlaybackStarted()
        assertThat(guard.firstNoticeInRun()).isTrue()
        guard.onUserTransport()
        assertThat(guard.firstNoticeInRun()).isTrue()
    }

    @Test
    fun onPlayAgain_startsOverAfterAHaltOnly() {
        val guard = StreamErrorCascadeGuard(threshold = 3)
        assertThat(guard.onError("a")).isEqualTo(StreamErrorCascadeGuard.Verdict.RetrySameItem)
        assertThat(guard.onError("a")).isEqualTo(StreamErrorCascadeGuard.Verdict.Recover)
        guard.onPlayAgain() // in the middle of a run: the song doesn't get its retry back, the count goes on
        assertThat(guard.onError("a")).isEqualTo(StreamErrorCascadeGuard.Verdict.Recover)
        assertThat(guard.onError(null)).isEqualTo(StreamErrorCascadeGuard.Verdict.Halt(3))

        guard.onPlayAgain()
        assertThat(guard.consecutiveErrorCount).isEqualTo(0)
        assertThat(guard.onError(null)).isEqualTo(StreamErrorCascadeGuard.Verdict.Recover)
    }

    @Test
    fun localSkipLimitZero_rejected() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            StreamErrorCascadeGuard(localSkipLimit = 0)
        }
    }

    @Test
    fun thresholdZero_rejected() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            StreamErrorCascadeGuard(threshold = 0)
        }
    }
}
