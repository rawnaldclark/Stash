package com.stash.core.usbaudio

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

class UsbAudioStatsTest {
    /** Position by position, as `mod stat` in jni/src/session.rs numbers them. */
    @Test fun `every number is read from the position the driver writes it at`() {
        val values = LongArray(UsbAudioStats.LENGTH) { (it + 1) * 100L }
        val stats = UsbAudioStats.from(values)
        assertThat(stats.framesPlayed).isEqualTo(100)
        assertThat(stats.silenceFrames).isEqualTo(200)
        assertThat(stats.framesInFlight).isEqualTo(300)
        assertThat(stats.framesDiscarded).isEqualTo(400)
        assertThat(stats.underruns).isEqualTo(500)
        assertThat(stats.underrunFrames).isEqualTo(600)
        assertThat(stats.lostPackets).isEqualTo(700)
        assertThat(stats.transfersCompleted).isEqualTo(800)
        assertThat(stats.feedbackReports).isEqualTo(900)
        assertThat(stats.feedbackIgnored).isEqualTo(1000)
        assertThat(stats.deviceRateMilliHz).isEqualTo(1100)
        assertThat(stats.packetsOk).isEqualTo(1200)
        assertThat(stats.packetsFailed).isEqualTo(1300)
        assertThat(stats.transferErrors).isEqualTo(1400)
        assertThat(stats.lastErrorStatus).isEqualTo(1500)
        assertThat(stats.lastFeedbackRaw).isEqualTo(1600)
        assertThat(stats.queuedBytes).isEqualTo(1700)
        assertThat(stats.bitPerfect).isTrue()
    }

    @Test fun `the numbers of a device that was just opened`() {
        // What Shared::new publishes: zeros, with -1 for the rate and the feedback report.
        val values = LongArray(UsbAudioStats.LENGTH).also {
            it[10] = -1
            it[15] = -1
        }
        val stats = UsbAudioStats.from(values)
        assertThat(stats.deviceRateHz).isNull()
        assertThat(stats.lastFeedbackRaw).isEqualTo(-1)
        assertThat(stats.bitPerfect).isFalse()
    }

    @Test fun `the rate comes out in hertz`() {
        val values = LongArray(UsbAudioStats.LENGTH).also { it[10] = 44_100_123 }
        assertThat(UsbAudioStats.from(values).deviceRateHz).isWithin(1e-9).of(44100.123)
    }

    @Test fun `a newer library with more numbers is read, an older one with fewer is refused`() {
        val longer = LongArray(UsbAudioStats.LENGTH + 3) { 7 }
        assertThat(UsbAudioStats.from(longer).queuedBytes).isEqualTo(7)
        assertThrows(IllegalArgumentException::class.java) { UsbAudioStats.from(LongArray(UsbAudioStats.LENGTH - 1)) }
    }
}
