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

  @Before fun setUp() {
    Dispatchers.setMain(dispatcher)
    coEvery { store.readDacAnswers() } returns emptyMap()
  }

  @After fun tearDown() { Dispatchers.resetMain() }

  private suspend fun controller(saved: EqState = EqState(), gate: EqDacGate = EqDacGate(store)): EqController {
    coEvery { store.read() } returns saved
    return EqController(store, migration, gate).also { it.awaitInit() }
  }

  private suspend fun EqController.planWhere(test: (EqPlan) -> Boolean): EqPlan =
    withContext(Dispatchers.Default) { withTimeout(10_000) { plan.first(test) } }

  @Test fun `init loads persisted state and exposes it after awaitInit`() = runTest(dispatcher) {
    val ctrl = controller(EqState(on = true, bands = EqLooks.builtIn("vocal")!!.bands, look = "vocal"))
    assertThat(ctrl.state.value.on).isTrue()
    assertThat(ctrl.state.value.look).isEqualTo("vocal")
    coVerify { migration.migrateIfNeeded() }
  }

  @Test fun `setOn flips the switch and persists, debounced`() = runTest(dispatcher) {
    val ctrl = controller()
    ctrl.setOn(true)
    assertThat(ctrl.state.value.on).isTrue()
    coVerify(exactly = 0) { store.write(any()) }
    advanceTimeBy(300)
    coVerify { store.write(match { it.on }) }
  }

  @Test fun `a band snaps to the half dB, stays within 12, and makes the look custom`() = runTest(dispatcher) {
    val ctrl = controller(EqState(on = true))
    ctrl.setBand(3, 2.3)
    assertThat(ctrl.state.value.bands[3]).isEqualTo(2.5)
    assertThat(ctrl.state.value.look).isNull()
    ctrl.setBand(0, 100.0)
    assertThat(ctrl.state.value.bands[0]).isEqualTo(12.0)
    ctrl.setBand(0, -100.0)
    assertThat(ctrl.state.value.bands[0]).isEqualTo(-12.0)
  }

  @Test fun `a band moved away from a look makes it custom, and moved back shows the look again`() = runTest(dispatcher) {
    val ctrl = controller(EqState(on = true))
    ctrl.pickLook("warm")
    ctrl.setBand(0, 2.5)
    assertThat(ctrl.state.value.look).isNull()
    ctrl.setBand(0, 2.0)
    assertThat(ctrl.state.value.look).isEqualTo("warm")
    // Bands dragged onto Flat show Flat, whatever was chosen before.
    ctrl.pickLook("bass")
    for (i in 0 until 10) ctrl.setBand(i, 0.0)
    assertThat(ctrl.state.value.look).isEqualTo(EqLooks.FLAT_ID)
  }

  @Test fun `a band set to what it is leaves the look chosen`() = runTest(dispatcher) {
    val ctrl = controller(EqState(on = true))
    ctrl.pickLook("bass")
    ctrl.setBand(0, 4.6) // 4.5 on the grid: the same
    assertThat(ctrl.state.value.look).isEqualTo("bass")
  }

  @Test fun `Bass and Treble snap within 6 and leave the look`() = runTest(dispatcher) {
    val ctrl = controller(EqState(on = true))
    ctrl.pickLook("warm")
    ctrl.setBass(9.0)
    ctrl.setTreble(-2.2)
    assertThat(ctrl.state.value.bass).isEqualTo(6.0)
    assertThat(ctrl.state.value.treble).isEqualTo(-2.0)
    assertThat(ctrl.state.value.look).isEqualTo("warm")
  }

  @Test fun `a look sets the ten bands only`() = runTest(dispatcher) {
    val ctrl = controller(EqState(on = true, bass = 3.0, treble = -1.5))
    ctrl.pickLook("bright")
    assertThat(ctrl.state.value.bands).containsExactlyElementsIn(EqLooks.builtIn("bright")!!.bands).inOrder()
    assertThat(ctrl.state.value.look).isEqualTo("bright")
    assertThat(ctrl.state.value.bass).isEqualTo(3.0)
    assertThat(ctrl.state.value.treble).isEqualTo(-1.5)
    ctrl.pickLook("no such look")
    assertThat(ctrl.state.value.look).isEqualTo("bright")
  }

  @Test fun `Reset puts bands, Bass and Treble to 0 and the look to Flat`() = runTest(dispatcher) {
    val ctrl = controller(EqState(on = true, bands = List(10) { 3.0 }, bass = 2.0, treble = 2.0, look = null))
    ctrl.reset()
    assertThat(ctrl.state.value.bands).containsExactlyElementsIn(EqState.FLAT)
    assertThat(ctrl.state.value.bass).isEqualTo(0.0)
    assertThat(ctrl.state.value.treble).isEqualTo(0.0)
    assertThat(ctrl.state.value.look).isEqualTo("flat")
    assertThat(ctrl.state.value.on).isTrue()
  }

  @Test fun `save as look - chosen, after the built-ins, a name of at most 24, at most 12`() = runTest(dispatcher) {
    val ctrl = controller(EqState(on = true))
    ctrl.setBand(2, 3.0)
    val saved = ctrl.saveLook("  Late night in the car with the windows down  ")!!
    assertThat(saved.name).isEqualTo("Late night in the car wi")
    assertThat(saved.bands[2]).isEqualTo(3.0)
    assertThat(ctrl.state.value.look).isEqualTo(saved.id)
    assertThat(ctrl.saveLook("   ")).isNull()
    repeat(11) { ctrl.saveLook("Look $it") }
    assertThat(ctrl.state.value.looks).hasSize(12)
    assertThat(ctrl.saveLook("One too many")).isNull()
    assertThat(ctrl.state.value.looks.map { it.id }.toSet()).hasSize(12)
  }

  @Test fun `rename and delete a saved look`() = runTest(dispatcher) {
    val ctrl = controller(EqState(on = true))
    ctrl.setBand(9, -2.0)
    val id = ctrl.saveLook("Car")!!.id
    ctrl.renameLook(id, "Train")
    assertThat(ctrl.state.value.looks.single().name).isEqualTo("Train")
    ctrl.renameLook(id, "  ")
    assertThat(ctrl.state.value.looks.single().name).isEqualTo("Train")
    ctrl.deleteLook(id)
    assertThat(ctrl.state.value.looks).isEmpty()
    assertThat(ctrl.state.value.look).isNull() // the bands stay; they are no look now
    assertThat(ctrl.state.value.bands[9]).isEqualTo(-2.0)
  }

  @Test fun `the plan follows the settings, worked out off the main thread`() = runTest(dispatcher) {
    val ctrl = controller()
    ctrl.setBass(6.0)
    ctrl.setOn(true)
    val want = EqState(on = true, bass = 6.0)
    val plan = ctrl.planWhere { it.state == want }
    assertThat(plan.shapes).isTrue()
    assertThat(plan.filterDb(EqMath.BASS_FILTER)).isEqualTo(6.0)
    assertThat(plan.preGainDb).isEqualTo(0.0) // nothing made quieter for the boost
  }

  @Test fun `hold to compare - the plan goes flat at the compare level, and back on release`() = runTest(dispatcher) {
    val ctrl = controller(EqState(on = true, bands = EqLooks.builtIn("bass")!!.bands, look = "bass"))
    ctrl.planWhere { it.shapes && !it.comparing }
    ctrl.setComparing(true)
    val held = ctrl.planWhere { it.comparing }
    assertThat(held.filterDb(0)).isEqualTo(0.0)
    assertThat(held.preGainDb).isEqualTo(EqMath.compareLevelDb(ctrl.state.value))
    assertThat(held.preGainDb).isGreaterThan(0.0) // the Bass look plays louder: so does the song, held
    ctrl.setComparing(false)
    val back = ctrl.planWhere { !it.comparing }
    assertThat(back.filterDb(0)).isNotEqualTo(0.0)
    // Never kept.
    advanceTimeBy(300)
    coVerify(exactly = 0) { store.write(any()) }
  }

  @Test fun `on a bit-perfect DAC its answer decides what plays - not asked yet, bit-perfect`() = runTest(dispatcher) {
    val gate = EqDacGate(store)
    val ctrl = controller(EqState(on = true, bass = 6.0), gate)
    ctrl.planWhere { it.shapes }
    val dac = BitPerfectDac("usb:KA3", "KA3")
    gate.setDac(dac)
    assertThat(ctrl.planWhere { !it.shapes }.state.on).isFalse()
    assertThat(ctrl.state.value.on).isTrue() // the settings keep their own switch
    gate.answer(dac, useEqualizer = true)
    ctrl.planWhere { it.shapes }
    gate.answer(dac, useEqualizer = false)
    ctrl.planWhere { !it.shapes }
    gate.setDac(null)
    ctrl.planWhere { it.shapes }
  }

  @Test fun `a DAC is kept bit-perfect while the equalizer shapes nothing on it - whatever the reason`() = runTest(dispatcher) {
    val gate = EqDacGate(store)
    val ctrl = controller(EqState(on = true, bass = 6.0), gate)
    suspend fun kept(want: Boolean) = withContext(Dispatchers.Default) { withTimeout(10_000) { ctrl.keepsBitPerfect.first { it == want } } }
    ctrl.planWhere { it.shapes }
    assertThat(ctrl.keepsBitPerfect.value).isFalse() // no DAC
    val dac = BitPerfectDac("usb:KA3", "KA3")
    gate.setDac(dac)
    kept(true) // not asked yet
    gate.answer(dac, useEqualizer = true)
    kept(false) // the equalizer plays there: bit-perfect has stepped aside
    ctrl.setBass(0.0)
    kept(true) // on, and flat
    gate.setDac(null)
    kept(false)
  }

  @Test fun `flush forces immediate persist regardless of debounce`() = runTest(dispatcher) {
    val ctrl = controller()
    ctrl.setOn(true)
    ctrl.flush()
    coVerify { store.write(any()) }
  }
}
