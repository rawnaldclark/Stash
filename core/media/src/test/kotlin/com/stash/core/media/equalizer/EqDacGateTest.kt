package com.stash.core.media.equalizer

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** "Use the equalizer on this DAC?" asked once per DAC, its answer kept ([EqDacGate]). */
@OptIn(ExperimentalCoroutinesApi::class)
class EqDacGateTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = mockk<EqStore>(relaxed = true)
    private val ka3 = BitPerfectDac("usb:FiiO KA3", "FiiO KA3")

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        coEvery { store.readDacAnswers() } returns mapOf("usb:Apple USB-C" to false)
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun `away from a bit-perfect DAC the switch decides - on one, its answer, and not asked yet is bit-perfect`() {
        assertThat(EqDacGate.plays(on = true, dac = null, answer = null)).isTrue()
        assertThat(EqDacGate.plays(on = false, dac = null, answer = true)).isFalse()
        assertThat(EqDacGate.plays(on = true, dac = ka3, answer = null)).isFalse()
        assertThat(EqDacGate.plays(on = true, dac = ka3, answer = false)).isFalse()
        assertThat(EqDacGate.plays(on = false, dac = ka3, answer = true)).isTrue()
    }

    @Test fun `answers are read once, kept by DAC, and written when given`() = runTest(dispatcher) {
        val gate = EqDacGate(store)
        advanceUntilIdle()
        assertThat(gate.answers.value).containsExactly("usb:Apple USB-C", false)
        gate.setDac(ka3)
        assertThat(gate.dac.value).isEqualTo(ka3)
        gate.answer(ka3, useEqualizer = true)
        advanceUntilIdle()
        assertThat(gate.answers.value).containsExactly("usb:Apple USB-C", false, "usb:FiiO KA3", true)
        coVerify { store.writeDacAnswers(mapOf("usb:Apple USB-C" to false, "usb:FiiO KA3" to true)) }
        gate.setDac(null)
        assertThat(gate.dac.value).isNull()
    }
}
