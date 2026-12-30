package com.stash.core.media.equalizer

import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

/**
 * In-memory loudness state held by [LoudnessController].
 *
 * `currentTrackGainDb` is the gain to apply *right now* (after the smoothing
 * ramp has run to completion); `currentTargetGainDb` is what we're ramping
 * toward when a track transition fires.
 *
 * `streams` has streamed songs evened out too, by what their service says of how loud they are ([SongGain.stated]). Off by
 * default, for everyone: a stream then plays as it is, unless its song was measured from a file on the phone. It counts
 * only while `enabled` is on.
 *
 * `boostDb` is the volume boost: how much louder than full volume every song plays, in dB, 0 (off, the default) to
 * [BOOST_MAX_DB]. It has nothing to do with `enabled` (normalization): either works without the other.
 */
@Serializable
data class LoudnessState(
    val enabled: Boolean = true,
    val targetLufs: Float = -14f,
    val currentTrackGainDb: Float = 0f,
    val currentTargetGainDb: Float = 0f,
    val streams: Boolean = false,
    val boostDb: Float = 0f,
) {
    /**
     * What the output plays. A DAC kept bit-perfect gets no volume boost, not even the songs Android wouldn't play
     * bit-perfect there: one song at the DAC's own level and the next one boosted would be a jump in the headphones.
     */
    fun heard(keepsBitPerfect: Boolean): LoudnessState = if (keepsBitPerfect && boostDb != 0f) copy(boostDb = 0f) else this

    companion object {
        /**
         * The most volume boost, in dB: to the ear about twice as loud. Measured on songs from quiet to mastered loud,
         * the limiter behind it stays clean up to here (a full-scale 40 Hz tone at 1.6 % distortion), and past it a song
         * hardly gets louder: the peaks are already as high as they go.
         */
        const val BOOST_MAX_DB = 10f

        /** A boost within its range, in whole dB; anything that isn't a number is off. */
        fun boostWithin(db: Float): Float = if (db.isNaN()) 0f else db.coerceIn(0f, BOOST_MAX_DB).roundToInt().toFloat()
    }
}

/**
 * Compute the per-track gain in dB to reach [target] LUFS, with two safety belts:
 *
 *  1. Hard caps at −15 / +12 dB so a podcast at −40 LUFS doesn't get +26 dB boost.
 *  2. Peak-aware cap so the gain never lifts the track's peak above −1 dBFS; the
 *     the output stage's limiter (FloatDspChain) catches residual peaks from EQ/Bass stages.
 *
 * Returns 0 dB (bypass) when [trackLufs] is null or NaN (un-measured or
 * measurement-failed track).
 */
fun computeGain(
    trackLufs: Float?,
    trackPeakDbfs: Float?,
    target: Float = -14f,
): Float {
    if (trackLufs == null || trackLufs.isNaN()) return 0f
    val raw = target - trackLufs
    val capped = raw.coerceIn(-15f, +12f)
    val peakRoom = if (trackPeakDbfs != null) (-1f) - trackPeakDbfs else Float.MAX_VALUE
    return minOf(capped, peakRoom)
}
