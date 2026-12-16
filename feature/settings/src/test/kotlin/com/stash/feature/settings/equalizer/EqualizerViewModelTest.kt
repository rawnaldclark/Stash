// EqualizerViewModelTest.kt
package com.stash.feature.settings.equalizer

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.audio.LoudnessProgressStore
import com.stash.core.media.equalizer.EqController
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.LoudnessController
import com.stash.core.media.equalizer.LoudnessState
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EqualizerViewModelTest {
  private val dispatcher = StandardTestDispatcher()

  @Before fun setUp() { Dispatchers.setMain(dispatcher) }
  @After fun tearDown() { Dispatchers.resetMain() }

  private val state = MutableStateFlow(EqState())
  private val ctrl = mockk<EqController>(relaxed = true).also {
    every { it.state } returns state
  }

  private val loudnessState = MutableStateFlow(LoudnessState())
  private val loudnessCtrl = mockk<LoudnessController>(relaxed = true).also {
    every { it.state } returns loudnessState
  }

  private val progressFlow = MutableStateFlow(LoudnessProgressStore.Snapshot())
  private val progressStore = mockk<LoudnessProgressStore>(relaxed = true).also {
    every { it.flow } returns progressFlow
  }

  private val firstRunFlow = MutableStateFlow(false)
  private val firstRunStore = mockk<LoudnessFirstRunStore>(relaxed = true).also {
    every { it.noticeShownFlow } returns firstRunFlow
  }

  private fun newVm() = EqualizerViewModel(ctrl, loudnessCtrl, progressStore, firstRunStore)

  @Test fun `state flow forwards to UI state`() = runTest {
    val vm = newVm()
    state.value = EqState(enabled = true, presetId = "rock")
    advanceUntilIdle()
    assertThat(vm.uiState.value.enabled).isTrue()
    assertThat(vm.uiState.value.activePresetId).isEqualTo("rock")
  }

  @Test fun `a positive preamp saved before reads as 0 - the slider only cuts`() = runTest {
    val vm = newVm()
    state.value = EqState(enabled = true, preampDb = 6f)
    advanceUntilIdle()
    assertThat(vm.uiState.value.preampDb).isEqualTo(0f)
    state.value = EqState(enabled = true, preampDb = -4.5f)
    advanceUntilIdle()
    assertThat(vm.uiState.value.preampDb).isEqualTo(-4.5f)
  }

  @Test fun `onToggle calls controller setEnabled`() {
    val vm = newVm()
    vm.onToggle(true)
    verify { ctrl.setEnabled(true) }
  }

  @Test fun `onBandChanged calls controller setBandGain`() {
    val vm = newVm()
    vm.onBandChanged(2, 4.5f)
    verify { ctrl.setBandGain(2, 4.5f) }
  }

  @Test fun `loudness ui state combines controller and progress store`() = runTest {
    val vm = newVm()
    loudnessState.value = LoudnessState(enabled = false)
    progressFlow.value = LoudnessProgressStore.Snapshot(remaining = 7, total = 20)
    // WhileSubscribed flow needs an active collector to emit; .first() subscribes.
    val emitted = vm.loudnessUiState.first { it.backfillTotal == 20 }
    assertThat(emitted.enabled).isFalse()
    assertThat(emitted.backfillRemaining).isEqualTo(7)
    assertThat(emitted.backfillTotal).isEqualTo(20)
  }

  @Test fun `the line under the curve names the room the boosts take - and only when the room is what plays`() {
    val bass = floatArrayOf(5f, 3f, 0f, 0f, 0f)
    assertThat(roomLineDb(EqState(enabled = true, gainsDb = bass))).isWithin(1e-6).of(6.224089230775205)
    // A preamp cut inside the room changes nothing: the room is what plays.
    assertThat(roomLineDb(EqState(enabled = true, gainsDb = bass, preampDb = -3f))).isWithin(1e-6).of(6.224089230775205)
    // A deeper cut of the listener's own plays instead, and its slider says so: no line.
    assertThat(roomLineDb(EqState(enabled = true, gainsDb = bass, preampDb = -8f))).isEqualTo(0.0)
    // Nothing raised, or off: no room, no line.
    assertThat(roomLineDb(EqState(enabled = true, gainsDb = floatArrayOf(-3f, 0f, 0f, 0f, -6f)))).isEqualTo(0.0)
    assertThat(roomLineDb(EqState(enabled = false, gainsDb = bass))).isEqualTo(0.0)
  }

  @Test fun `the room line follows the curve`() = runTest {
    val vm = newVm()
    state.value = EqState(enabled = true, bassBoostDb = 15f)
    assertThat(vm.roomLineDb.first { it > 0.0 }).isWithin(1e-6).of(16.0)
  }

  @Test fun `onLoudnessToggle calls loudness controller setEnabled`() {
    val vm = newVm()
    vm.onLoudnessToggle(false)
    verify { loudnessCtrl.setEnabled(false) }
  }
}
