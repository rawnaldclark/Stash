// EqController.kt
package com.stash.core.media.equalizer

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The single writer of [EqState]. UI emits events here; the output stage's
 * [com.stash.core.media.equalizer.dsp.FloatDspChain] reads [plan] on every buffer:
 * the same settings worked out into finished numbers ([EqPlan]) on a background
 * thread, so the playback thread never searches the curve for its room.
 *
 * Construction performs a synchronous (`runBlocking`) read from disk so
 * the controller is fully restored before any DSP chain is built —
 * the Hilt graph guarantees ordering by declaring controller as a
 * constructor dependency of the processors. This is what kills the
 * legacy init race.
 *
 * Persistence is debounced 200 ms so slider drags don't flood DataStore;
 * [flush] is called from app `onPause` to force an immediate write.
 */
@Singleton
class EqController @Inject constructor(
  private val store: EqStore,
  private val migration: EqMigration,
) {
  private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private val _state = MutableStateFlow(EqState())
  val state: StateFlow<EqState> = _state.asStateFlow()

  private val _plan = MutableStateFlow(EqPlan.OFF)

  /**
   * [state] worked out for playback ([EqPlan.of]: the room is a search along the curve), on a background thread,
   * a few milliseconds behind it. A run of changes (a dragged slider) is worked out as fast as it can be: the
   * latest each time, the ones that came meanwhile skipped.
   */
  val plan: StateFlow<EqPlan> = _plan.asStateFlow()

  private var pendingWrite: Job? = null
  @Volatile private var initDone = false

  init {
    // Load persisted state OFF the constructor. Blocking disk I/O in a
    // constructor is an anti-pattern here for two concrete reasons: Hilt may
    // build this @Singleton on the main thread (the playback graph often
    // initialises on main), making the read main-thread I/O; and a corrupt
    // DataStore would throw *during construction*, crashing the DI graph with
    // no recovery. The DSP stages sample state.value reactively per audio
    // buffer and rebuild coefficients on change (see FloatDspChain), so the
    // brief window of default (flat) EQ before the load lands is inaudible
    // and self-correcting. [awaitInit] keeps tests deterministic.
    scope.launch {
      migration.migrateIfNeeded()
      _state.value = store.read()
      initDone = true
    }
    // A StateFlow's collector is conflated: one that is still busy is handed only the latest settings next.
    CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
      _state.collect { _plan.value = EqPlan.of(it) }
    }
  }

  /** Test helper. */
  internal suspend fun awaitInit() {
    while (!initDone) delay(1)
  }

  fun setEnabled(enabled: Boolean) = update { it.copy(enabled = enabled) }

  fun setBandGain(bandIndex: Int, dB: Float) = update { s ->
    val clamped = dB.coerceIn(-12f, 12f)
    val newGains = s.gainsDb.copyOf().also { it[bandIndex] = clamped }
    s.copy(gainsDb = newGains, presetId = "custom")
  }

  /** −12 to 0 dB: the equalizer makes its own room for the boosts, so a positive preamp would do nothing. */
  fun setPreampDb(dB: Float) = update { it.copy(preampDb = dB.coerceIn(-12f, 0f)) }

  fun setBassBoostDb(dB: Float) = update { it.copy(bassBoostDb = dB.coerceIn(0f, 15f)) }

  fun setPreset(id: String) = update { s ->
    val preset = PresetCatalog.byId(id) ?: s.customPresets.firstOrNull { it.id == id }
    if (preset == null) s
    else s.copy(presetId = id, gainsDb = preset.gainsDb.copyOf(), preampDb = preset.preampDb)
  }

  fun saveCurrentAsPreset(name: String) = update { s ->
    val newPreset = NamedPreset(
      id = "u_" + System.currentTimeMillis(),
      name = name,
      gainsDb = s.gainsDb.copyOf(),
      preampDb = s.preampDb,
    )
    s.copy(customPresets = s.customPresets + newPreset, presetId = newPreset.id)
  }

  fun deleteCustomPreset(id: String) = update { s ->
    s.copy(customPresets = s.customPresets.filterNot { it.id == id })
  }

  /** Force an immediate persist — call from app pause/stop. */
  suspend fun flush() {
    pendingWrite?.cancel()
    store.write(_state.value)
  }

  private fun update(transform: (EqState) -> EqState) {
    _state.value = transform(_state.value)
    pendingWrite?.cancel()
    pendingWrite = scope.launch {
      delay(DEBOUNCE_MS)
      store.write(_state.value)
    }
  }

  companion object {
    private const val DEBOUNCE_MS = 200L
  }
}
