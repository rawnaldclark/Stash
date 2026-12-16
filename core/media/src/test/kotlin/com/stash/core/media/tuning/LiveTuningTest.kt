package com.stash.core.media.tuning

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** What is kept of a song measured while it plays, for its next play ([LiveTuning]). It never moves the play itself. */
class LiveTuningTest {

    private fun reading(cents: Double, confidence: Double, seconds: Double) = TuningMonitor.Reading(cents, confidence, seconds)

    @Test fun `nothing is kept before the reading rests on a minute of the song`() {
        val live = LiveTuning()
        assertThat(live.on(reading(21.0, 1.0, 12.0))).isNull()
        assertThat(live.on(reading(21.0, 1.0, 56.0))).isNull()
    }

    @Test fun `a sure reading on a minute of the song is kept, once`() {
        val live = LiveTuning()
        live.on(reading(21.7, 0.9, 12.0))
        assertThat(live.on(reading(21.9, 1.0, 60.0))).isEqualTo(LiveTuning.Stored(21.9f, 1.0f))
        assertThat(live.on(reading(21.8, 1.0, 64.0))).isNull()
        assertThat(live.on(reading(15.0, 0.8, 120.0))).isNull()
    }

    @Test fun `a reading that is not sure at a minute waits until it is`() {
        val live = LiveTuning()
        assertThat(live.on(reading(3.0, 0.3, 60.0))).isNull()
        assertThat(live.on(reading(-4.7, 0.9, 76.0))).isEqualTo(LiveTuning.Stored(-4.7f, 0.9f))
    }

    @Test fun `a song skipped before a minute keeps nothing`() {
        val live = LiveTuning()
        val kept = listOf(12.0, 16.0, 40.0, 56.0).mapNotNull { live.on(reading(5.0, 1.0, it)) }
        assertThat(kept).isEmpty()
    }

    @Test fun `a song with nothing to read is kept as that after two minutes, once`() {
        val live = LiveTuning()
        assertThat(live.on(reading(28.6, 0.02, 60.0))).isNull()
        assertThat(live.on(reading(28.6, 0.02, 120.0))).isEqualTo(LiveTuning.Stored(28.6f, 0.02f))
        assertThat(live.on(reading(28.6, 0.02, 124.0))).isNull()
    }
}
