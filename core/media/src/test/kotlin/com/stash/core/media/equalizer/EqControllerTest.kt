// EqControllerTest.kt
package com.stash.core.media.equalizer

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EqControllerTest {
  private val store = mockk<EqStore>(relaxed = true)
  private val migration = mockk<EqMigration>(relaxed = true)

  // Shared between Dispatchers.Main and runTest so the controller's async
  // init (init { scope.launch { ... } } on Main) is advanced by the same
  // scheduler the test drives — otherwise awaitInit() would never complete.
  private val dispatcher = StandardTestDispatcher()

  @OptIn(ExperimentalCoroutinesApi::class)
  @Before fun setUp() { Dispatchers.setMain(dispatcher) }

  @OptIn(ExperimentalCoroutinesApi::class)
  @After fun tearDown() { Dispatchers.resetMain() }

  @Test fun `init loads persisted state and exposes it after awaitInit`() = runTest(dispatcher) {
    coEvery { store.read() } returns EqState(enabled = true, presetId = "rock")
    val ctrl = EqController(store, migration)
    ctrl.awaitInit()
    assertThat(ctrl.state.value.enabled).isTrue()
    assertThat(ctrl.state.value.presetId).isEqualTo("rock")
  }

  @Test fun `setEnabled flips the flag and triggers persist`() = runTest(dispatcher) {
    coEvery { store.read() } returns EqState()
    val ctrl = EqController(store, migration)
    ctrl.awaitInit()
    ctrl.setEnabled(true)
    assertThat(ctrl.state.value.enabled).isTrue()
    advanceTimeBy(300)
    coVerify { store.write(match { it.enabled == true }) }
  }

  @Test fun `setBandGain clamps to spec range`() = runTest(dispatcher) {
    coEvery { store.read() } returns EqState()
    val ctrl = EqController(store, migration)
    ctrl.awaitInit()
    ctrl.setBandGain(0, 100f)
    assertThat(ctrl.state.value.gainsDb[0]).isEqualTo(12f)
    ctrl.setBandGain(0, -100f)
    assertThat(ctrl.state.value.gainsDb[0]).isEqualTo(-12f)
  }

  @Test fun `setPreampDb only cuts - -12 to 0 dB, since the equalizer makes its own room`() = runTest(dispatcher) {
    coEvery { store.read() } returns EqState()
    val ctrl = EqController(store, migration)
    ctrl.awaitInit()
    ctrl.setPreampDb(6f)
    assertThat(ctrl.state.value.preampDb).isEqualTo(0f)
    ctrl.setPreampDb(-20f)
    assertThat(ctrl.state.value.preampDb).isEqualTo(-12f)
    ctrl.setPreampDb(-3.5f)
    assertThat(ctrl.state.value.preampDb).isEqualTo(-3.5f)
  }

  @Test fun `the plan follows the settings, worked out off the main thread`() = runTest(dispatcher) {
    coEvery { store.read() } returns EqState()
    val ctrl = EqController(store, migration)
    ctrl.awaitInit()
    val bass = EqState(enabled = true, bassBoostDb = 9f)
    ctrl.setBassBoostDb(9f)
    ctrl.setEnabled(true)
    val plan = withContext(Dispatchers.Default) {
      withTimeout(10_000) { ctrl.plan.first { it.state == bass } }
    }
    assertThat(plan.shapes).isTrue()
    assertThat(plan.preGainDbAt(48_000)).isWithin(1e-9).of(EqMath.preGainDb(bass, 48_000))
  }

  @Test fun `setPreset updates gains from catalog`() = runTest(dispatcher) {
    coEvery { store.read() } returns EqState()
    val ctrl = EqController(store, migration)
    ctrl.awaitInit()
    ctrl.setPreset("rock")
    val expected = PresetCatalog.byId("rock")!!.gainsDb
    assertThat(ctrl.state.value.gainsDb.contentEquals(expected)).isTrue()
    assertThat(ctrl.state.value.presetId).isEqualTo("rock")
  }

  @Test fun `flush forces immediate persist regardless of debounce`() = runTest(dispatcher) {
    coEvery { store.read() } returns EqState()
    val ctrl = EqController(store, migration)
    ctrl.awaitInit()
    ctrl.setEnabled(true)
    ctrl.flush()
    coVerify { store.write(any()) }
  }
}
