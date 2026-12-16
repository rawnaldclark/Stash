package com.stash.core.media.equalizer

import kotlin.math.max

/**
 * The equalizer worked out for the playback thread: the six filters' gains (the five bands, then the bass shelf) and
 * the pre-gain in front of them ([EqMath.preGainDb]: the room and the listener's preamp) for each rate a stream may
 * come at, from one [EqState]. Immutable.
 *
 * **Why it is built ahead.** The room is a search along the curve, at four rates (more for a stream at another):
 * hundreds of points each, milliseconds on a slow phone. Under a dragged slider a new [EqState] comes with every
 * event, and a few milliseconds of that on the audio thread, every 10 to 16 ms, risks an underrun. So it is worked
 * out where the settings change ([EqController.plan], on a background thread) and the playback thread
 * ([com.stash.core.media.equalizer.dsp.FloatDspChain]) only reads finished numbers: no search, nothing allocated.
 */
class EqPlan private constructor(
    /** The settings it was worked out from. */
    val state: EqState,
    private val filters: DoubleArray,
    /** The pre-gain at each of [PLANNED_RATES], in order. */
    private val preGains: DoubleArray,
    /** The pre-gain at any other rate (see [of]). */
    private val otherPreGain: Double,
) {
    /** The curve shapes the sound: the equalizer is on and a band or the bass is away from 0 dB. */
    val shapes: Boolean = filters.any { it != 0.0 }

    /** The listener's own preamp cuts (a positive preamp is never applied). */
    val cuts: Boolean get() = state.enabled && state.preampDb < 0f

    /** Filter [i]'s gain, in dB: 0 to [EqMath.BAND_HZ]'s size − 1 the bands, then the bass shelf; 0 when off. */
    fun filterDb(i: Int): Double = filters[i]

    /** The pre-gain, in dB (0 or below), for a stream of [rate] Hz: [EqMath.preGainDb] at that rate. A lookup. */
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
         * Works [state] out (the search: call it off the playback thread). At a rate not planned ahead the pre-gain
         * is the cut no curve can need more than: each raising filter's whole gain added up, plus [EqMath.MARGIN_DB]
         * (a peak and Android's gentle shelf never rise above their own gain). Quieter than the room there, never louder.
         */
        fun of(state: EqState): EqPlan {
            val n = PLANNED_RATES.size
            val filters = DoubleArray(EqMath.FILTERS)
            if (!state.enabled) return EqPlan(state, filters, DoubleArray(n), 0.0)
            for (i in EqMath.BAND_HZ.indices) filters[i] = state.gainsDb.getOrElse(i) { 0f }.toDouble()
            filters[EqMath.FILTERS - 1] = state.bassBoostDb.toDouble()
            val preamp = state.preampDb.toDouble()
            if (EqMath.curveIsFlat(state)) {
                val gain = minOf(preamp, 0.0)
                return EqPlan(state, filters, DoubleArray(n) { gain }, gain)
            }
            val bands = EqMath.bandsOf(state.gainsDb, state.bassBoostDb)
            val room = EqMath.roomDb(bands, preamp)
            val gains = DoubleArray(n) { i ->
                val rate = PLANNED_RATES[i].toDouble()
                if (EqMath.RATES.any { it == rate }) return@DoubleArray cut(room)
                // EqMath.roomFor, the four rates' room already in hand.
                val peak = EqMath.peakAt(bands, rate)
                cut(if (peak > EqMath.RAISED_ABOVE_DB) max(room, peak + EqMath.MARGIN_DB) else room)
            }
            var raised = 0.0
            for (db in filters) if (db > 0.0) raised += db
            val bound = if (raised > EqMath.RAISED_ABOVE_DB) raised + EqMath.MARGIN_DB else 0.0
            return EqPlan(state, filters, gains, cut(maxOf(bound, room)))
        }

        /** A room as the pre-gain that makes it: no room is 0, not −0. */
        private fun cut(room: Double): Double = if (room == 0.0) 0.0 else -room
    }
}
