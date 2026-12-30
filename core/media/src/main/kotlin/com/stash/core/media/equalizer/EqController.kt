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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch

/**
 * The single writer of [EqState]. The Sound sheet calls it; the output stage's
 * [com.stash.core.media.equalizer.dsp.FloatDspChain] reads [plan] on every buffer: the same settings worked out into
 * finished numbers ([EqPlan]: the bands' gains solved, the compare level found) on a background thread, so the playback thread
 * never does either.
 *
 * What plays is [heard]: the settings with the switch as the output has it ([EqDacGate]: on a DAC that can play
 * bit-perfect, its own answer). "Hold to compare" ([setComparing]) is held here too, never kept.
 *
 * The saved settings are read (after [EqMigration] brings older ones to v2) off the constructor: until they land, the
 * equalizer is off, which a DSP stage that reads [plan] per buffer takes within one buffer. Persistence is debounced
 * 200 ms so a dragged band doesn't flood DataStore; [flush] is called from app `onPause` to force an immediate write.
 */
@Singleton
class EqController @Inject constructor(
    private val store: EqStore,
    private val migration: EqMigration,
    private val dacGate: EqDacGate,
) {
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _state = MutableStateFlow(EqState())

    /** The settings, as the Sound sheet shows and edits them. */
    val state: StateFlow<EqState> = _state.asStateFlow()

    private val _comparing = MutableStateFlow(false)

    /** "Hold to compare" is held. */
    val comparing: StateFlow<Boolean> = _comparing.asStateFlow()

    private val _heard = MutableStateFlow(EqState())

    /** The settings as the output plays them: [state] with its switch as [EqDacGate.plays] has it. */
    val heard: StateFlow<EqState> = _heard.asStateFlow()

    private val _plan = MutableStateFlow(EqPlan.OFF)

    /**
     * [heard] worked out for playback ([EqPlan.of]: the solve and the compare level), comparing or not, on a background
     * thread, a few milliseconds behind it. A run of changes (a dragged band) is worked out as fast as it can be: the
     * latest each time, the ones that came meanwhile skipped.
     */
    val plan: StateFlow<EqPlan> = _plan.asStateFlow()

    private val _keepsBitPerfect = MutableStateFlow(false)

    /**
     * The music goes to a DAC that can play bit-perfect, and nothing of the equalizer's takes that from it: whatever else
     * could shape the sound leaves it alone there ([LoudnessState.heard]).
     */
    val keepsBitPerfect: StateFlow<Boolean> = _keepsBitPerfect.asStateFlow()

    private var pendingWrite: Job? = null
    @Volatile private var initDone = false

    init {
        scope.launch {
            migration.migrateIfNeeded()
            _state.value = store.read()
            initDone = true
        }
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            combine(_state, _comparing, dacGate.dac, dacGate.answers) { s, held, dac, answers ->
                val heard = s.copy(on = EqDacGate.plays(s.on, dac, dac?.let { answers[it.key] }))
                Triple(heard, held, dac != null)
            }.conflate().collect { (heard, held, onDac) ->
                _heard.value = heard
                val plan = EqPlan.of(heard, comparing = held)
                _keepsBitPerfect.value = onDac && !plan.shapes
                _plan.value = plan
            }
        }
    }

    /** Test helper. */
    internal suspend fun awaitInit() {
        while (!initDone) delay(1)
    }

    fun setOn(on: Boolean) = update { it.copy(on = on) }

    /**
     * Band [index] to [db] (to the 0.5 dB grid, within ±12). A band that moves makes the look custom (no look chosen),
     * unless the bands land exactly on a look ([EqLooks.shown]); the same value again (a drag inside one step) leaves it.
     */
    fun setBand(index: Int, db: Double) = update { s ->
        val v = EqState.bandsWithin(listOf(db)).first()
        if (s.bands[index] == v) return@update s
        val bands = s.bands.toMutableList().also { it[index] = v }
        s.copy(bands = bands, look = EqLooks.shown(bands, s.look, s.looks))
    }

    /** Bass to [db] (to the 0.5 dB grid, within ±6). The look stays: a look is the ten bands only. */
    fun setBass(db: Double) = update { it.copy(bass = EqState.toneWithin(db)) }

    /** Treble to [db] (to the 0.5 dB grid, within ±6). */
    fun setTreble(db: Double) = update { it.copy(treble = EqState.toneWithin(db)) }

    /** The look [id] (built in or saved): its ten bands; Bass and Treble stay. An unknown id changes nothing. */
    fun pickLook(id: String) = update { s ->
        val look = EqLooks.find(id, s.looks) ?: return@update s
        s.copy(bands = EqState.bandsWithin(look.bands), look = id)
    }

    /** Bands, Bass and Treble to 0; the look Flat. */
    fun reset() = update { it.copy(bands = EqState.FLAT, bass = 0.0, treble = 0.0, look = EqLooks.FLAT_ID) }

    /**
     * Saves the ten bands as a look named [name] (trimmed, at most [EqLooks.NAME_MAX] characters) and chooses it.
     * Null, and nothing saved, for a blank name or when [EqLooks.MAX_SAVED] are saved already.
     */
    fun saveLook(name: String): Look? {
        val clean = name.trim().take(EqLooks.NAME_MAX)
        val s = _state.value
        if (clean.isEmpty() || s.looks.size >= EqLooks.MAX_SAVED) return null
        var id = "u_" + System.currentTimeMillis()
        while (s.looks.any { it.id == id } || EqLooks.builtIn(id) != null) id += "_"
        val look = Look(id, clean, s.bands)
        update { it.copy(looks = it.looks + look, look = id) }
        return look
    }

    /** Renames the saved look [id] to [name] (trimmed, at most [EqLooks.NAME_MAX]); a blank name changes nothing. */
    fun renameLook(id: String, name: String) = update { s ->
        val clean = name.trim().take(EqLooks.NAME_MAX)
        if (clean.isEmpty()) s else s.copy(looks = s.looks.map { if (it.id == id) it.copy(name = clean) else it })
    }

    /** Deletes the saved look [id]. Chosen, the bands stay as they are and the look is what they show ([EqLooks.shown]). */
    fun deleteLook(id: String) = update { s ->
        val looks = s.looks.filterNot { it.id == id }
        s.copy(looks = looks, look = if (s.look == id) EqLooks.shown(s.bands, null, looks) else s.look)
    }

    /** "Hold to compare": [held] while the finger is down. Never kept. */
    fun setComparing(held: Boolean) {
        _comparing.value = held
    }

    /** Force an immediate persist — call from app pause/stop. */
    suspend fun flush() {
        pendingWrite?.cancel()
        store.write(_state.value)
    }

    private fun update(transform: (EqState) -> EqState) {
        val before = _state.value
        val after = transform(before)
        if (after == before) return
        _state.value = after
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
