package com.stash.core.ui.icons

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** How the Signal glyph shows a radio ([RadioGlyphState.of]). */
class RadioGlyphStateTest {

    @Test
    fun `no station is off - still, in ink`() {
        val state = RadioGlyphState.of(onAir = false, tuning = false)
        assertThat(state).isEqualTo(RadioGlyphState.OFF)
        assertThat(state.tinted).isFalse()
    }

    @Test
    fun `a station on air is on - still, in the accent`() {
        val state = RadioGlyphState.of(onAir = true, tuning = false)
        assertThat(state).isEqualTo(RadioGlyphState.ON)
        assertThat(state.tinted).isTrue()
    }

    @Test
    fun `tuning is on (the radar sweep is the motion then)`() {
        assertThat(RadioGlyphState.of(onAir = false, tuning = true)).isEqualTo(RadioGlyphState.ON)
        assertThat(RadioGlyphState.of(onAir = true, tuning = true)).isEqualTo(RadioGlyphState.ON)
    }

    @Test
    fun `there is no pulsing state`() {
        assertThat(RadioGlyphState.entries.map { it.name }).containsExactly("OFF", "ON")
    }
}
