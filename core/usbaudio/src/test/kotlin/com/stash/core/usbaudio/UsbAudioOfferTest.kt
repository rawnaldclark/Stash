package com.stash.core.usbaudio

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class UsbAudioOfferTest {
    @Test fun `the numbers of the native side read back as settings`() {
        val read = UsbAudioOffer.read(intArrayOf(16, 2, 0, 2, 44100, 48000, 0, 24, 2, 0, 0, 1, 8000, 96000, 32, 2, 1, 0, 0))
        assertThat(read).containsExactly(
            UsbAudioOffer(16, 2, listOf(44100, 48000)),
            UsbAudioOffer(24, 2, emptyList(), listOf(8000..96000)),
            UsbAudioOffer(32, 2, emptyList(), ratesUnknown = true),
        ).inOrder()
        assertThat(read.map { it.mayRunAt(44100) }).containsExactly(true, true, true)
        assertThat(read.map { it.mayRunAt(192000) }).containsExactly(false, false, true).inOrder()
    }

    @Test fun `a DAC with no PCM setting has no offers`() {
        assertThat(UsbAudioOffer.read(IntArray(0))).isEmpty()
    }
}
