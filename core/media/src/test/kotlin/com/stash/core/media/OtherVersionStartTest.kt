package com.stash.core.media

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Where "Find a better match" starts the version picked (PlayerRepository.playOtherVersion). */
class OtherVersionStartTest {

    @Test fun `a version as long or longer goes on from the same place`() {
        assertThat(otherVersionStartMs(positionMs = 92_000, versionDurationMs = 290_000)).isEqualTo(92_000)
        assertThat(otherVersionStartMs(positionMs = 92_000, versionDurationMs = 331_000)).isEqualTo(92_000)
    }

    @Test fun `a shorter version starts two seconds before its end, never past it`() {
        assertThat(otherVersionStartMs(positionMs = 300_000, versionDurationMs = 290_000)).isEqualTo(288_000)
        assertThat(otherVersionStartMs(positionMs = 288_500, versionDurationMs = 290_000)).isEqualTo(288_000)
    }

    @Test fun `an unknown length keeps the position`() {
        assertThat(otherVersionStartMs(positionMs = 92_000, versionDurationMs = 0)).isEqualTo(92_000)
    }

    @Test fun `a version shorter than the margin starts at the top`() {
        assertThat(otherVersionStartMs(positionMs = 5_000, versionDurationMs = 1_500)).isEqualTo(0)
    }

    @Test fun `a negative position reads as the start`() {
        assertThat(otherVersionStartMs(positionMs = -40, versionDurationMs = 290_000)).isEqualTo(0)
    }
}
