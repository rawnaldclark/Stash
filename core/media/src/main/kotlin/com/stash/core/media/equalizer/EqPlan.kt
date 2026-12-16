package com.stash.core.media.equalizer

/**
 * The equalizer worked out for the playback thread: the twelve filters' gains (the ten bands as solved from their
 * sliders, [EqMath.solve], then Bass and Treble) and the pre-gain in front of them (the room, [EqMath.preGainDb]) for
 * each rate a stream may come at, from one [EqState]. Immutable.
 *
 * **Why it is built ahead.** The solve is eight rounds of the curve at ten points, and the room a search along the
 * curve at four rates (more for a stream at another): hundreds of points each, milliseconds on a slow phone. Under a
 * dragged band a new [EqState] comes with every event, and a few milliseconds of that on the audio thread, every 10 to
 * 16 ms, risks an underrun. So it is worked out where the settings change ([EqController.plan], on a background thread)
 * and the playback thread ([com.stash.core.media.equalizer.dsp.FloatDspChain]) only reads finished numbers: no search,
 * nothing allocated.
 *
 * **Hold to compare** ([comparing]): the filters go flat and the pre-gain becomes the compare level
 * ([EqMath.compareLevelDb], the loudness the curve plays at) in place of the room, at every rate. The chain moves there
 * as it moves to any other settings (the same glides, the same order), so the flat song plays at the equalized song's
 * loudness, and letting go comes back the same way.
 */
class EqPlan private constructor(
    /** The settings it was worked out from (as the output hears them: off where a DAC keeps bit-perfect). */
    val state: EqState,
    /** "Hold to compare" is held: the filters are flat and the pre-gain is [compareLevelDb]. */
    val comparing: Boolean,
    private val filters: DoubleArray,
    /** The pre-gain at each of [PLANNED_RATES], in order. */
    private val preGains: DoubleArray,
    /** The pre-gain at any other rate (see [of]). */
    private val otherPreGain: Double,
    /** The level the song plays at while comparing, in dB (0 or below; 0 when the curve shapes nothing). */
    val compareLevelDb: Double,
) {
    /**
     * The settings' curve shapes the sound: the equalizer is on and a band, Bass or Treble is away from 0 dB. True while
     * comparing too: what the limiter and its delay follow is the settings, never a moment's hold.
     */
    val shapes: Boolean = !EqMath.curveIsFlat(state)

    /** Filter [i]'s gain, in dB: the ten bands (solved), then Bass, then Treble; 0 when off or comparing. */
    fun filterDb(i: Int): Double = filters[i]

    /** The pre-gain, in dB (0 or below), for a stream of [rate] Hz: the room there, or the compare level. A lookup. */
    fun preGainDbAt(rate: Int): Double {
        for (i in PLANNED_RATES.indices) if (PLANNED_RATES[i] == rate) return preGains[i]
        return otherPreGain
    }

    companion object {
        /**
         * The rates worked out ahead: eq.rs's four ([EqMath.RATES], one room for all of them), then the others a
         * file comes at (MP3's and AAC's lower rates, hi-res FLAC's), each with its own room ([EqMath.roomFor]).
         */
        private val PLANNED_RATES = intArrayOf(
            44_100, 48_000, 96_000, 192_000,
            8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 64_000, 88_200, 176_400, 352_800, 384_000,
        )

        /** The equalizer off: nothing shaped, no pre-gain. */
        val OFF: EqPlan = of(EqState())

        /**
         * Works [state] out (the solve and the search: call it off the playback thread), [comparing] or not.
         *
         * At a rate not planned ahead (none a real file comes at) the pre-gain is the largest room any planned rate
         * needs, a [EqMath.MARGIN_DB] more: the same filters drop out there as at a planned rate near it, and the
         * curve that is left peaks within a fraction of a dB of it there. The limiter behind is the net.
         */
        fun of(state: EqState, comparing: Boolean = false): EqPlan {
            val n = PLANNED_RATES.size
            val filters = DoubleArray(EqMath.FILTERS)
            if (EqMath.curveIsFlat(state)) return EqPlan(state, comparing, filters, DoubleArray(n), 0.0, 0.0)
            val solved = EqMath.solve(state.bands.toDoubleArray())
            val bands = EqMath.filtersOf(solved, state.bass, state.treble)
            val room = EqMath.roomDb(bands)
            val level = EqMath.compareLevelDb(bands, room)
            if (comparing) return EqPlan(state, true, filters, DoubleArray(n) { level }, level, level)
            solved.copyInto(filters)
            filters[EqMath.BASS_FILTER] = state.bass
            filters[EqMath.TREBLE_FILTER] = state.treble
            val rooms = DoubleArray(n) { i ->
                val rate = PLANNED_RATES[i].toDouble()
                if (EqMath.RATES.any { it == rate }) return@DoubleArray room
                // EqMath.roomFor, the four rates' room already in hand.
                val peak = EqMath.peakAt(bands, rate)
                if (peak > EqMath.RAISED_ABOVE_DB) maxOf(room, peak + EqMath.MARGIN_DB) else room
            }
            val other = rooms.max().let { if (it > 0.0) it + EqMath.MARGIN_DB else 0.0 }
            return EqPlan(state, false, filters, DoubleArray(n) { cut(rooms[it]) }, cut(other), level)
        }

        /** A room as the pre-gain that makes it: no room is 0, not −0. */
        private fun cut(room: Double): Double = if (room == 0.0) 0.0 else -room
    }
}
