package com.stash.core.media.output

import android.media.AudioFormat
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The lines the log and the diagnostics bundle carry for a "my DAC is resampled" report. */
class HiResDiagnosticsTest {

    @Test fun `an entry reads as rate, format, channels with their layout, and the mixer's behaviour`() {
        assertThat(
            HiResDiagnostics.entry(44_100, AudioFormat.ENCODING_PCM_24BIT_PACKED, 2, AudioFormat.CHANNEL_OUT_STEREO, 0, bitPerfect = true),
        ).isEqualTo("44100 Hz · 24-bit packed · 2 ch (layout 0xc) · bit-perfect")
        // Channels named by index, as some USB outputs list them: Stash's track would not equal it.
        assertThat(HiResDiagnostics.entry(48_000, AudioFormat.ENCODING_PCM_16BIT, 2, 0, 0x3, bitPerfect = false))
            .isEqualTo("48000 Hz · 16-bit · 2 ch (by index 0x3) · shared")
        assertThat(HiResDiagnostics.entry(96_000, AudioFormat.ENCODING_PCM_FLOAT, 2, 0, 0, bitPerfect = false))
            .isEqualTo("96000 Hz · float (or 8.24 fixed point) · 2 ch (no layout given) · shared")
        assertThat(HiResDiagnostics.encoding(99)).isEqualTo("encoding 99")
    }

    @Test fun `the track's layout for two channels is front left and right`() {
        assertThat(HiResDiagnostics.trackChannelMask(2)).isEqualTo(AudioFormat.CHANNEL_OUT_STEREO)
        assertThat(HiResDiagnostics.trackChannelMask(1)).isEqualTo(AudioFormat.CHANNEL_OUT_MONO)
        assertThat(HiResDiagnostics.trackChannelMask(9)).isEqualTo(0)
    }

    @Test fun `an empty list, a failed question and a list are told apart`() {
        assertThat(MixerQuery(7, emptyList(), null).summary()).isEqualTo("nothing (an empty list)")
        assertThat(MixerQuery(7, emptyList(), "SecurityException: no").summary())
            .isEqualTo("the question failed (SecurityException: no)")
        assertThat(MixerQuery(7, listOf("a", "b"), null).summary()).isEqualTo("2 configuration(s)")
    }
}
