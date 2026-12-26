package com.stash.core.media.output

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class DacRatesTest {

    @Test fun `the highest rate Android lists counts, in whatever order they come`() {
        assertThat(DacRates.of(" KA13 ", intArrayOf(96_000, 192_000, 44_100, 48_000))).isEqualTo(DacRates("KA13", 192_000))
        assertThat(DacRates.of("USB-C to 3.5mm", intArrayOf(48_000))).isEqualTo(DacRates("USB-C to 3.5mm", 48_000))
    }

    @Test fun `no rates listed says nothing about the DAC`() {
        assertThat(DacRates.of("KA13", intArrayOf())).isNull()
    }

    @Test fun `a DAC without a name is still a DAC`() {
        assertThat(DacRates.of(null, intArrayOf(96_000))).isEqualTo(DacRates("USB DAC", 96_000))
        assertThat(DacRates.of("  ", intArrayOf(96_000))!!.name).isEqualTo("USB DAC")
    }

    @Test fun `Android's own words before the name are left out`() {
        assertThat(DacRates.of("USB-Audio -  USB Audio", intArrayOf(48_000))!!.name).isEqualTo("USB Audio")
        assertThat(DacRates.of("USB-Audio - KA13", intArrayOf(48_000))!!.name).isEqualTo("KA13")
        assertThat(DacRates.of("USB-Audio -", intArrayOf(48_000))!!.name).isEqualTo("USB DAC")
    }
}
