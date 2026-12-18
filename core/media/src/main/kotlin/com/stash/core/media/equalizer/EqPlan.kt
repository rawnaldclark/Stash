package com.stash.core.media.equalizer

/**
 * The equalizer worked out for the playback thread: the twelve filters' gains (the ten bands as solved from their
 * sliders, [EqMath.solve], then Bass and Treble) and the pre-gain in front of them, from one [EqState]. Immutable.
 *
 * **Why it is built ahead.** The solve is eight rounds of the curve at ten points, and the compare level the curve
 * at 120: thousands of sines, cosines and logarithms, milliseconds on a slow phone. Under a dragged band a new
 * [EqState] comes with every event, and a few milliseconds of that on the audio thread, every 10 to 16 ms, risks an
 * underrun. So it is worked out where the settings change ([EqController.plan], on a background thread) and the
 * playback thread ([com.stash.core.media.equalizer.dsp.FloatDspChain]) only reads finished numbers: no solve,
 * nothing allocated.
 *
 * **No pre-gain for the boosts** (the shared spec of 12-17): the curve plays as set, louder where it boosts, and the
 * limiter behind it takes what would go over full scale. The pre-gain is 0 dB except while comparing.
 *
 * **Hold to compare** ([comparing]): the filters go flat and the pre-gain becomes the compare level
 * ([EqMath.compareLevelDb], the loudness the curve plays at, −12 to +12 dB, usually above 0). The chain moves there as
 * it moves to any other settings (the same glides, the same order), so the flat song plays at the equalized song's
 * loudness, through the same limiter, and letting go comes back the same way.
 */
class EqPlan private constructor(
    /** The settings it was worked out from (as the output hears them: off where a DAC keeps bit-perfect). */
    val state: EqState,
    /** "Hold to compare" is held: the filters are flat and the pre-gain is [compareLevelDb]. */
    val comparing: Boolean,
    private val filters: DoubleArray,
    /** The pre-gain, in dB, at every rate: 0, or while comparing the compare level. */
    val preGainDb: Double,
    /** The level the song plays at while comparing, in dB (−12 to +12; 0 when the curve shapes nothing). */
    val compareLevelDb: Double,
) {
    /**
     * The settings' curve shapes the sound: the equalizer is on and a band, Bass or Treble is away from 0 dB. True while
     * comparing too: what the limiter and its delay follow is the settings, never a moment's hold.
     */
    val shapes: Boolean = !EqMath.curveIsFlat(state)

    /** Filter [i]'s gain, in dB: the ten bands (solved), then Bass, then Treble; 0 when off or comparing. */
    fun filterDb(i: Int): Double = filters[i]

    companion object {
        /** The equalizer off: nothing shaped, no pre-gain. */
        val OFF: EqPlan = of(EqState())

        /** Works [state] out (the solve and the compare level: call it off the playback thread), [comparing] or not. */
        fun of(state: EqState, comparing: Boolean = false): EqPlan {
            val filters = DoubleArray(EqMath.FILTERS)
            if (EqMath.curveIsFlat(state)) return EqPlan(state, comparing, filters, 0.0, 0.0)
            val solved = EqMath.solve(state.bands.toDoubleArray())
            val level = EqMath.compareLevelDb(EqMath.filtersOf(solved, state.bass, state.treble))
            if (comparing) return EqPlan(state, true, filters, level, level)
            solved.copyInto(filters)
            filters[EqMath.BASS_FILTER] = state.bass
            filters[EqMath.TREBLE_FILTER] = state.treble
            return EqPlan(state, false, filters, 0.0, level)
        }
    }
}
