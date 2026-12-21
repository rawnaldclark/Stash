package com.stash.core.media.output.usb

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test

/** Android's media volume as the DAC's volume control, for every number of steps a phone may have. */
class AndroidVolumeTest {
    private val tops = 1..160

    private fun moved(level: Int, from: Int, to: Int, top: Int = 25, ofDac: Boolean = true) =
        AndroidVolume.moved(level, VolumeMove(from, to, top, ofDac))

    @Test fun `the ends are the ends, and only silence is silent`() {
        for (top in tops) {
            assertThat(AndroidVolume.levelAt(0, top)).isEqualTo(0)
            assertThat(AndroidVolume.levelAt(top, top)).isEqualTo(DacVolume.TOP)
            assertThat(AndroidVolume.levelAt(1, top)).isAtLeast(1)
            assertThat(AndroidVolume.indexAt(0, top)).isEqualTo(0)
            assertThat(AndroidVolume.indexAt(1, top)).isAtLeast(1)
            assertThat(AndroidVolume.indexAt(DacVolume.TOP, top)).isEqualTo(top)
        }
    }

    @Test fun `showing a level Android's own step stands for leaves the slider where it is`() {
        for (top in 1..DacVolume.TOP) for (index in 0..top) {
            assertWithMessage("$index of $top").that(AndroidVolume.indexAt(AndroidVolume.levelAt(index, top), top)).isEqualTo(index)
        }
    }

    /** What the listener does: Stash shows the DAC's level, then a key is pressed. */
    @Test fun `from any level each press of a key is heard, up to the top and down to silence`() {
        for (top in 2..DacVolume.TOP) for (start in 0..DacVolume.TOP) {
            var level = start
            var index = AndroidVolume.indexAt(level, top)
            while (index < top) {
                val next = moved(level, index, ++index, top)
                assertWithMessage("up to $index of $top from level $start").that(next).isGreaterThan(level)
                level = next
            }
            assertThat(level).isEqualTo(DacVolume.TOP)

            level = start
            index = AndroidVolume.indexAt(level, top)
            while (index > 0) {
                val next = moved(level, index, --index, top)
                if (level > 1) assertWithMessage("down to $index of $top from level $start").that(next).isLessThan(level)
                level = next
            }
            assertThat(level).isEqualTo(0)
        }
    }

    @Test fun `quieter is never louder and louder never quieter, wherever Android's volume stands`() {
        for (top in intArrayOf(15, 25, 30, 150)) for (level in 0..DacVolume.TOP) for (from in 0..top) for (to in 0..top) {
            for (ofDac in listOf(true, false)) {
                val next = moved(level, from, to, top, ofDac)
                assertThat(next).isIn(0..DacVolume.TOP)
                if (to < from) assertThat(next).isAtMost(level)
                if (to > from) assertThat(next).isAtLeast(level)
                if (to == 0) assertThat(next).isEqualTo(0)
            }
        }
    }

    @Test fun `Android's volume left at full - one press down on a quiet DAC is one level down`() {
        assertThat(moved(level = 20, from = 25, to = 24)).isEqualTo(19)
    }

    @Test fun `the volume of another output moves the DAC by one level at a time, whatever it stands at`() {
        assertThat(moved(level = 20, from = 3, to = 4, ofDac = false)).isEqualTo(21)
        assertThat(moved(level = 20, from = 3, to = 25, ofDac = false)).isEqualTo(21)
        assertThat(moved(level = 20, from = 25, to = 3, ofDac = false)).isEqualTo(19)
    }

    @Test fun `a slider goes where it is put`() {
        assertThat(moved(level = 20, from = 13, to = 25)).isEqualTo(DacVolume.TOP)
        assertThat(moved(level = 20, from = 13, to = 5)).isEqualTo(8)
    }
}
