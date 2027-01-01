package com.stash.core.model

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class QualityTierTest {

    @Test fun `every step there is comes back by its name`() {
        QualityTier.entries.forEach { assertThat(QualityTier.fromName(it.name)).isEqualTo(it) }
    }

    /** What 0.9.130 and older saved, and what a backup made there brings along. */
    @Test fun `a step that went reads as the nearest one`() {
        assertThat(QualityTier.fromName("BEST")).isEqualTo(QualityTier.MAX)
        assertThat(QualityTier.fromName("HIGH")).isEqualTo(QualityTier.MAX)
    }

    @Test fun `no choice, or one nothing knows, is the best there is`() {
        assertThat(QualityTier.fromName(null)).isEqualTo(QualityTier.MAX)
        assertThat(QualityTier.fromName("ULTRA")).isEqualTo(QualityTier.MAX)
    }

    @Test fun `the size a step names is its rate over a minute`() {
        QualityTier.entries.forEach {
            assertThat(it.sizeMbPerMinute).isWithin(0.01f).of(it.bitrateKbps * 60 / 8 / 1000f)
        }
    }
}
