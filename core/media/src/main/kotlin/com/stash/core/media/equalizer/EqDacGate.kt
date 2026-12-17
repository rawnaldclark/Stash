package com.stash.core.media.equalizer

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * A USB DAC the music goes to now that can play it bit-perfect: Hi-Res output is set to Bit-perfect and the DAC
 * offers a bit-perfect mixer. [key] is what its answer is kept under (its product name: two of the same DAC share one).
 */
data class BitPerfectDac(val key: String, val name: String)

/**
 * "Use the equalizer on this DAC?" (the shared spec §4): a DAC that can play bit-perfect is asked once, and its answer
 * kept, by DAC; the Sound sheet's switch changes it while that DAC is in use.
 *
 * - **Use equalizer**: the equalizer plays on that DAC, so bit-perfect steps aside for it, as it does for Tuning
 *   ([com.stash.core.media.output.HiResOutputController] plans rate matching; the signal path says why).
 * - **Keep bit-perfect**: the equalizer is off on that DAC; the songs reach it untouched.
 * - **Not asked yet**: bit-perfect, as before this question existed, until it is answered.
 *
 * Everywhere else the equalizer's own switch decides ([plays]). Which DAC is in reach is told by the output side
 * ([setDac], from [com.stash.core.media.output.HiResOutputController]), which knows the route and the mode; the
 * equalizer side ([EqController]) only reads it, so neither depends on the other.
 */
@Singleton
class EqDacGate @Inject constructor(private val store: EqStore) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _dac = MutableStateFlow<BitPerfectDac?>(null)

    /** The DAC in reach now that can play bit-perfect, or null. */
    val dac: StateFlow<BitPerfectDac?> = _dac.asStateFlow()

    private val _answers = MutableStateFlow<Map<String, Boolean>>(emptyMap())

    /** Each DAC's answer by its key: true "Use equalizer", false "Keep bit-perfect"; absent, not asked yet. */
    val answers: StateFlow<Map<String, Boolean>> = _answers.asStateFlow()

    init {
        // An answer given before the store was read (it never is, but) wins over the stored one.
        scope.launch { val stored = store.readDacAnswers(); _answers.update { stored + it } }
    }

    /** The output side: the DAC in reach now, or null (none, or it can't play bit-perfect, or the mode isn't Bit-perfect). */
    fun setDac(dac: BitPerfectDac?) {
        _dac.value = dac
    }

    /** [dac]'s answer: [useEqualizer] true "Use equalizer", false "Keep bit-perfect". Kept. */
    fun answer(dac: BitPerfectDac, useEqualizer: Boolean) {
        _answers.update { it + (dac.key to useEqualizer) }
        scope.launch { store.writeDacAnswers(_answers.value) }
    }

    companion object {
        /**
         * Whether the equalizer plays: its switch [on], or, on a bit-perfect [dac], that DAC's [answer] (not asked
         * yet: no, bit-perfect as before).
         */
        fun plays(on: Boolean, dac: BitPerfectDac?, answer: Boolean?): Boolean = if (dac == null) on else answer == true
    }
}
