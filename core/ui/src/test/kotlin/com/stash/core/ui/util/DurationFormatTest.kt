package com.stash.core.ui.util

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class DurationFormatTest {

    /** A mix's new songs come without a length: their rows read "0:00" until they had played. */
    @Test fun `a length that isn't known is left out`() {
        assertThat(songLengthText(0)).isEmpty()
        assertThat(songLengthText(-1)).isEmpty()
        assertThat(songLengthText(222_000)).isEqualTo("3:42")
        assertThat(songLengthText(3_785_000)).isEqualTo("1:03:05")
    }
}
