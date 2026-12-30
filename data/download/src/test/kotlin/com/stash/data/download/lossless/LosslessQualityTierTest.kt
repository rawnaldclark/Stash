package com.stash.data.download.lossless

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class LosslessQualityTierTest {

    private fun held(rateHz: Int) = LosslessQualityTier.entries.filter { it.holds(rateHz) }

    @Test fun `each tier holds the rates up to its own, and Max every rate`() {
        val (cd, hiRes48, hiRes, max) = LosslessQualityTier.entries
        assertThat(held(44_100)).containsExactly(cd, hiRes48, hiRes, max)
        assertThat(held(48_000)).containsExactly(hiRes48, hiRes, max)
        assertThat(held(88_200)).containsExactly(hiRes, max)
        assertThat(held(96_000)).containsExactly(hiRes, max)
        assertThat(held(176_400)).containsExactly(max)
        assertThat(held(384_000)).containsExactly(max)
    }

    @Test fun `a DAC's match is the best it plays in full`() {
        assertThat(LosslessQualityTier.forDac(44_100)).isEqualTo(LosslessQualityTier.CD)
        assertThat(LosslessQualityTier.forDac(48_000)).isEqualTo(LosslessQualityTier.HI_RES_48)
        assertThat(LosslessQualityTier.forDac(88_200)).isEqualTo(LosslessQualityTier.HI_RES_48)
        assertThat(LosslessQualityTier.forDac(96_000)).isEqualTo(LosslessQualityTier.HI_RES)
        assertThat(LosslessQualityTier.forDac(192_000)).isEqualTo(LosslessQualityTier.MAX)
        assertThat(LosslessQualityTier.forDac(768_000)).isEqualTo(LosslessQualityTier.MAX)
        assertThat(LosslessQualityTier.forDac(16_000)).isEqualTo(LosslessQualityTier.CD)
    }

    /** `tier > CD` decides who is asked first; the names are what a phone has saved. */
    @Test fun `the order is by quality and the names stay`() {
        assertThat(LosslessQualityTier.entries.map { it.name }).containsExactly("CD", "HI_RES_48", "HI_RES", "MAX").inOrder()
        assertThat(LosslessQualityTier.entries.map { it.maxRateHz }).isInStrictOrder()
    }
}
