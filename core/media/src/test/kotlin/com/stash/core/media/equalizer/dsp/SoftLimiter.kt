package com.stash.core.media.equalizer.dsp

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.tanh

/*
 * The limiter the chain had before [LookAheadLimiter] took its place behind the equalizer (stash-eq v1):
 * kept here only as the baseline [TunedHeadroomProof] measures "as it was" against. Not in the app.
 */

/**
 * Zero-latency peak limiter: a stereo-linked gain envelope (fast attack, slow
 * release) followed by a soft clipper whose ceiling is below 0 dBFS.
 *
 * The envelope does the work on sustained overs (a +12 dB bass boost);
 * the clipper rounds off the first few transient samples the envelope hasn't
 * caught yet — gently, from −1 dBFS up, and never past [CEILING]. Below the
 * threshold it is the identity, bit for bit.
 *
 * No lookahead means no delay line, so no audio is held back at end of stream
 * and no silence is inserted after a seek.
 */
internal class SoftLimiter {
    private var gain = 1f
    private var attack = 0f
    private var release = 0f

    /** True while gain reduction is still releasing. */
    val isEngaged: Boolean get() = gain < 1f - 1e-6f

    fun configure(sampleRate: Int) {
        attack = coeff(ATTACK_MS, sampleRate)
        release = coeff(RELEASE_MS, sampleRate)
        reset()
    }

    fun reset() { gain = 1f }

    fun process(samples: FloatArray, frames: Int, channels: Int) {
        var i = 0
        for (f in 0 until frames) {
            var peak = 0f
            for (c in 0 until channels) {
                val v = samples[i + c]
                if (!v.isFinite()) samples[i + c] = 0f
                else { val a = abs(v); if (a > peak) peak = a }
            }
            val target = if (peak > THRESHOLD) THRESHOLD / peak else 1f
            gain += (target - gain) * (if (target < gain) attack else release)
            if (gain > 1f) gain = 1f
            for (c in 0 until channels) {
                samples[i] = softClip(samples[i] * gain)
                i++
            }
        }
    }

    private fun coeff(ms: Float, sampleRate: Int): Float =
        1f - exp(-1f / (sampleRate * ms / 1000f))

    companion object {
        /** −1 dBFS: where gain reduction and the soft knee begin. */
        const val THRESHOLD = 0.891f

        /**
         * The knee's asymptote, ≈ −0.18 dBFS. Strictly below full scale even
         * after float rounding (tanh saturates to exactly 1f for large inputs,
         * so an asymptote AT 1.0 would be reached), with a little margin for
         * inter-sample peaks in the DAC's reconstruction filter.
         */
        const val CEILING = 0.98f
        const val ATTACK_MS = 0.5f
        const val RELEASE_MS = 80f

        /**
         * Identity up to [THRESHOLD]; above it a tanh knee that meets the line
         * with slope 1 and approaches [CEILING].
         */
        fun softClip(x: Float): Float {
            val a = abs(x)
            if (a <= THRESHOLD) return x
            val headroom = CEILING - THRESHOLD
            val y = THRESHOLD + headroom * tanh((a - THRESHOLD) / headroom)
            return if (x < 0f) -y else y
        }
    }
}
