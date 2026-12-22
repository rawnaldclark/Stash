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

    @Test fun `Android's volume left at full - one press down on a quiet DAC is one press down`() {
        assertThat(moved(level = 20, from = 25, to = 24)).isEqualTo(18)
        assertThat(moved(level = 1, from = 25, to = 24)).isEqualTo(1) // only silence is silent
    }

    /** It stood at 12 of 15, for level 32, when the DAC was turned down to 9 from what was heard on the way there. */
    @Test fun `out of step, louder goes as far as the slider went, not to where it stands`() {
        assertThat(moved(level = 9, from = 12, to = 13, top = 15)).isEqualTo(12)
        assertThat(moved(level = 9, from = 12, to = 15, top = 15)).isEqualTo(17)
        // Android kept it lower than the DAC: louder is still louder.
        assertThat(moved(level = 30, from = 9, to = 10, top = 15)).isEqualTo(33)
    }

    /** Android would not go above its "safe" step, 9 here, and stood below the DAC; then it let go, by itself or for them. */
    @Test fun `from far below the DAC, louder is worth where the slider is put or a press, not how far it came`() {
        assertThat(moved(level = 32, from = 0, to = 9, top = 15)).isEqualTo(35)
        assertThat(moved(level = 26, from = 4, to = 11, top = 15)).isEqualTo(29)
        assertThat(moved(level = 26, from = 4, to = 13, top = 15)).isEqualTo(35) // its own step
        assertThat(moved(level = 32, from = 9, to = 12, top = 15)).isEqualTo(32) // now it says what is heard
        for (top in intArrayOf(15, 25, 30, 150)) for (level in 0..DacVolume.TOP) for (from in 0..top) for (to in from + 1..top) {
            val most = maxOf(level + AndroidVolume.press(top), AndroidVolume.levelAt(to, top))
            assertWithMessage("$from to $to of $top at level $level").that(moved(level, from, to, top)).isAtMost(most)
        }
    }

    @Test fun `out of step, quieter is at least as quiet as the slider says`() {
        assertThat(moved(level = 30, from = 9, to = 8, top = 15)).isEqualTo(21)
        assertThat(moved(level = 9, from = 12, to = 11, top = 15)).isEqualTo(6)
        assertThat(moved(level = 9, from = 12, to = 2, top = 15)).isEqualTo(1)
    }

    @Test fun `the volume of another output moves the DAC by one press at a time, whatever it stands at`() {
        assertThat(moved(level = 20, from = 3, to = 4, ofDac = false)).isEqualTo(22)
        assertThat(moved(level = 20, from = 3, to = 25, ofDac = false)).isEqualTo(22)
        assertThat(moved(level = 20, from = 25, to = 3, ofDac = false)).isEqualTo(18)
        assertThat(moved(level = 20, from = 3, to = 4, top = 15, ofDac = false)).isEqualTo(23)
    }

    @Test fun `a step says a level when it stands for it or is the nearest there is`() {
        for (top in tops) for (level in 0..DacVolume.TOP) {
            assertWithMessage("$level of $top").that(AndroidVolume.shows(AndroidVolume.indexAt(level, top), level, top)).isTrue()
        }
        assertThat(AndroidVolume.shows(12, 9, 15)).isFalse()
    }

    @Test fun `a slider goes where it is put`() {
        assertThat(moved(level = 20, from = 13, to = 25)).isEqualTo(DacVolume.TOP)
        assertThat(moved(level = 20, from = 13, to = 5)).isEqualTo(8)
    }
}
