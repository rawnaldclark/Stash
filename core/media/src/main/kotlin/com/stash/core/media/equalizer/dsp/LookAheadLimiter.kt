package com.stash.core.media.equalizer.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The one limiter of the chain, behind Tuning and behind the equalizer, bass and loudness: it sees a peak coming and
 * has the gain down by the time the peak arrives, so nothing is clipped, and it looks between the samples, so what
 * the DAC rebuilds stays under the ceiling too.
 *
 * Why a look-ahead. A pitch shift that keeps the tempo moves every partial's phase, and a loud master is loud
 * because its peaks were flattened with the phases as they were: shifted, the peaks grow back. On real masters that
 * is 2 to 5 dB over where they were (true peak up to +5.8 dBFS on the loudest of the songs measured), on every drum
 * hit. The zero-latency limiter that was there before (a tanh soft clipper) let the first half millisecond of each
 * of those through its clipper, and its gain then dipped and came back over 80 ms, several times a second. That was
 * the squash. Behind the equalizer the room ([com.stash.core.media.equalizer.EqMath.preGainDb]) keeps the boosts
 * under the ceiling, so there this limiter is a safety net that next to never acts.
 *
 * How this one works, per frame:
 *  1. the peak of the frame, all channels together, between the samples too ([OVERSAMPLE_UP_TO_HZ]);
 *  2. the gain that peak needs, held by two envelopes: a fast one that drops at once and comes back in
 *     [FAST_RELEASE_MS] (one hit, one short dip), and a slow one that sinks only under hits that keep coming and
 *     comes back in [SLOW_RELEASE_MS] (a loud passage is turned down a little and left there, instead of being
 *     dipped at every hit);
 *  3. the lowest of that over the next [LOOK_AHEAD_MS], smoothed by two running means: the gain glides down over
 *     the look-ahead and is at its lowest exactly on the peak.
 * The audio is delayed by [delayFrames] to make room for that; frames out are frames in.
 *
 * Under the ceiling it is a delay and nothing else, bit for bit.
 */
internal class LookAheadLimiter {
    /** How far the output is behind the input; 0 until [configure]. */
    var delayFrames = 0
        private set

    private var channels = 0
    private var half = 1
    private var window = 2
    private var detectDelay = 0
    private var phases = 0
    private var taps: Array<FloatArray> = emptyArray()

    private var history = FloatArray(0)
    private var historyAt = 0
    private var sinceLoud = 0

    private var line = FloatArray(0)
    private var lineAt = 0

    /** Per frame in [line]: whether it went in to be limited (only those are held to the ceiling on the way out). */
    private var lineLimited = BooleanArray(0)

    // The lowest of the last `window` envelopes: values that can still become the lowest, oldest first.
    private var queueValue = FloatArray(0)
    private var queueFrame = LongArray(0)
    private var queueHead = 0
    private var queueCount = 0
    private var frame = 0L

    private var meanA = FloatArray(0)
    private var meanB = FloatArray(0)
    private var meanAt = 0
    private var sumA = 0.0
    private var sumB = 0.0

    // In double: a float envelope a thousandth under 1 stops moving (its step falls under half the last bit),
    // and the limiter would never quite let go again.
    private var fast = 1.0
    private var slow = 1.0
    private var fastRelease = 0.0
    private var slowAttack = 0.0
    private var slowRelease = 0.0

    /** Frames since the envelope last asked for any reduction; [REST] once the means have been put back to 1. */
    private var atRest = REST
    private var rest = 0

    /** Frames still to be limited after `limit` went false: those already in the detector. */
    private var limitBehind = 0

    /** Nothing is being reduced anywhere in reach: what comes out is what went in, delayed, bit for bit. */
    val isAtRest: Boolean get() = atRest == REST

    /** Frames that came out turned down since [configure] (tests: "the limiter stayed idle"). */
    internal var reducedFrames = 0L
        private set

    fun configure(sampleRate: Int, channels: Int) {
        this.channels = channels
        half = (sampleRate * LOOK_AHEAD_MS / 1000f / 2f).roundToInt().coerceAtLeast(2)
        window = 2 * half
        phases = when {
            sampleRate <= OVERSAMPLE_UP_TO_HZ -> 4
            sampleRate <= 2 * OVERSAMPLE_UP_TO_HZ -> 2
            else -> 1
        }
        detectDelay = if (phases > 1) TAPS / 2 else 0
        taps = Array(phases) { p -> interpolator(p.toDouble() / phases) }
        history = FloatArray(channels * TAPS)
        delayFrames = window - 1 + detectDelay
        rest = window + 2 * half
        line = FloatArray(delayFrames * channels)
        lineLimited = BooleanArray(delayFrames)
        queueValue = FloatArray(window)
        queueFrame = LongArray(window)
        meanA = FloatArray(half)
        meanB = FloatArray(half)
        fastRelease = coefficient(FAST_RELEASE_MS, sampleRate)
        slowAttack = coefficient(SLOW_ATTACK_MS, sampleRate)
        slowRelease = coefficient(SLOW_RELEASE_MS, sampleRate)
        reducedFrames = 0L
        reset()
    }

    /** Back to empty: the next [delayFrames] out are silence. */
    fun reset() {
        history.fill(0f)
        historyAt = 0
        sinceLoud = TAPS
        line.fill(0f)
        lineLimited.fill(false)
        lineAt = 0
        queueHead = 0
        queueCount = 0
        frame = 0L
        meanA.fill(1f)
        meanB.fill(1f)
        meanAt = 0
        sumA = half.toDouble()
        sumB = half.toDouble()
        fast = 1.0
        slow = 1.0
        atRest = REST
        limitBehind = 0
    }

    /**
     * Limits the [frames] frames from frame [from] on, in place (each comes out [delayFrames] later).
     *
     * @param limit false: the frames going in now ask for no reduction, whatever their peaks (they are not
     *   shifted, so nothing grew). The frames already inside still come out as they were limited, the gain lets
     *   go as it would after one hit ([FAST_RELEASE_MS], the slow stage too: about half a second from a deep
     *   reduction) and the new frames are only turned down by it, never held to the ceiling; once it is all the
     *   way back they go through untouched, bit for bit.
     * @param gains when given, the gain each frame came out with (1 at rest), from index 0: what a delay that is
     *   still gliding into place applies to the frames it reads ([GuardStage]).
     */
    fun process(
        samples: FloatArray,
        frames: Int,
        channels: Int,
        from: Int = 0,
        limit: Boolean = true,
        gains: FloatArray? = null,
    ) {
        if (channels != this.channels || delayFrames == 0) return
        var i = from * channels
        for (f in 0 until frames) {
            val peak = peakBehind(samples, i)
            // The peak looked at is [detectDelay] frames behind the frame going in: so is the say on limiting it.
            val honour = when {
                limit -> { limitBehind = detectDelay; true }
                limitBehind > 0 -> { limitBehind--; true }
                else -> false
            }
            val envelope = envelope(if (honour) peak else 0f, letGo = !honour)

            // The lowest envelope of the last `window` frames: the one too old goes, then all that this one undercuts.
            if (queueCount > 0 && queueFrame[queueHead] <= frame - window) {
                queueHead = (queueHead + 1) % window
                queueCount--
            }
            while (queueCount > 0 && queueValue[(queueHead + queueCount - 1) % window] >= envelope) queueCount--
            val tail = (queueHead + queueCount) % window
            queueValue[tail] = envelope
            queueFrame[tail] = frame
            queueCount++
            frame++
            val lowest = queueValue[queueHead]

            val gain: Float
            if (lowest >= 1f) {
                if (atRest < REST) atRest++
            } else {
                atRest = 0
            }
            if (atRest >= rest) {
                // Nothing to reduce anywhere in reach: exactly 1, and the running means exactly full again.
                if (atRest < REST) {
                    atRest = REST
                    meanA.fill(1f)
                    meanB.fill(1f)
                    sumA = half.toDouble()
                    sumB = half.toDouble()
                }
                gain = 1f
            } else {
                sumA += lowest - meanA[meanAt]
                meanA[meanAt] = lowest
                val a = (sumA / half).toFloat()
                sumB += a - meanB[meanAt]
                meanB[meanAt] = a
                gain = (sumB / half).toFloat().coerceAtMost(1f)
            }
            meanAt = (meanAt + 1) % half
            if (gains != null) gains[f] = if (atRest == REST) 1f else gain
            if (atRest != REST && gain < 1f) reducedFrames++

            val slot = lineAt / channels
            val clamp = lineLimited[slot]
            lineLimited[slot] = limit
            for (c in 0 until channels) {
                val at = lineAt + c
                val delayed = line[at]
                line[at] = samples[i + c]
                // At rest the sample goes out as it came in. Otherwise the clamp only ever takes off the last bit of
                // a rounding: the gain is already where it has to be. A frame that went in not to be limited is
                // never clamped: while the gain lets go it is only turned down, as smoothly as the gain moves.
                samples[i + c] = when {
                    atRest == REST -> delayed
                    clamp -> (delayed * gain).coerceIn(-CEILING, CEILING)
                    else -> delayed * gain
                }
            }
            lineAt += channels
            if (lineAt >= line.size) lineAt = 0
            i += channels
        }
    }

    /**
     * Takes the frame at [at] into the history and returns the peak around the frame [detectDelay] back: that
     * sample, and the three (or one) points the DAC will draw between it and the next.
     */
    private fun peakBehind(samples: FloatArray, at: Int): Float {
        var peak = 0f
        var loud = false
        for (c in 0 until channels) {
            var v = samples[at + c]
            if (!v.isFinite()) {
                v = 0f
                samples[at + c] = 0f
            }
            if (phases == 1) {
                val a = abs(v)
                if (a > peak) peak = a
                continue
            }
            val base = c * TAPS
            history[base + historyAt] = v
            if (abs(v) > INTERPOLATE_ABOVE) loud = true
        }
        if (phases == 1) return peak
        if (loud) sinceLoud = 0 else if (sinceLoud < TAPS) sinceLoud++
        for (c in 0 until channels) {
            val base = c * TAPS
            val a = abs(history[base + (historyAt + TAPS - detectDelay) % TAPS])
            if (a > peak) peak = a
            // Between the samples only where the samples are near the ceiling: twelve quiet samples can't add up to it.
            if (sinceLoud >= TAPS) continue
            for (p in 1 until phases) {
                val t = taps[p]
                var v = 0f
                var k = historyAt
                for (n in 0 until TAPS) {
                    v += t[n] * history[base + k]
                    k = if (k == 0) TAPS - 1 else k - 1
                }
                v = abs(v)
                if (v > peak) peak = v
            }
        }
        historyAt = if (historyAt == TAPS - 1) 0 else historyAt + 1
        return peak
    }

    /** @param letGo nothing is being limited any more: the slow stage comes back as fast as the fast one. */
    private fun envelope(peak: Float, letGo: Boolean = false): Float {
        val needed = if (peak > CEILING) (CEILING / peak).toDouble() else 1.0
        fast = minOf(needed, fast + (1.0 - fast) * fastRelease)
        if (needed >= 1.0 && fast > ALMOST_ONE) fast = 1.0
        slow += (fast - slow) * (if (fast < slow) slowAttack else if (letGo) fastRelease else slowRelease)
        if (slow > ALMOST_ONE && fast == 1.0) slow = 1.0
        return minOf(fast, slow).toFloat()
    }

    private fun coefficient(ms: Float, sampleRate: Int): Double = 1.0 - exp(-1.0 / (sampleRate * ms / 1000.0))

    /** A windowed sinc that reads the signal [fraction] of a sample after the sample [TAPS]/2 back. */
    private fun interpolator(fraction: Double): FloatArray {
        val t = DoubleArray(TAPS)
        var sum = 0.0
        for (n in 0 until TAPS) {
            // Tap n multiplies the sample n back; the point read is TAPS/2 - fraction back.
            val d = n - (TAPS / 2 - fraction)
            val sinc = if (d == 0.0) 1.0 else sin(PI * d) / (PI * d)
            val hann = 0.5 + 0.5 * cos(PI * d / (TAPS / 2.0))
            t[n] = sinc * hann.coerceAtLeast(0.0)
            sum += t[n]
        }
        return FloatArray(TAPS) { (t[it] / sum).toFloat() }
    }

    companion object {
        /** −1 dBFS, true peak: the room the equalizer keeps ([com.stash.core.media.equalizer.EqMath.MARGIN_DB]). */
        const val CEILING = 0.891f

        /**
         * How far ahead the peak is seen, and so how long the gain takes to come down: long enough that the dip
         * has no edge to hear (5 ms is a 200 Hz half-wave), short next to the pitch stage's own 200 ms.
         */
        const val LOOK_AHEAD_MS = 5f

        /** One hit's dip is over in about this: inside the ear's masking after a transient. */
        const val FAST_RELEASE_MS = 50f

        /** Hits have to keep coming for about this long before the slow stage takes them on. */
        const val SLOW_ATTACK_MS = 80f

        /** The slow stage lets go over this: no breathing between the hits of a loud passage. */
        const val SLOW_RELEASE_MS = 800f

        /** Up to 48 kHz the peaks between samples are looked for at four times the rate, up to 96 kHz at twice, above not. */
        const val OVERSAMPLE_UP_TO_HZ = 48_000

        private const val TAPS = 12

        /** Half the ceiling: under it for [TAPS] samples running, the interpolator is not run. */
        private const val INTERPOLATE_ABOVE = CEILING / 2f

        private const val ALMOST_ONE = 0.99999
        private const val REST = Int.MAX_VALUE
    }
}

/**
 * How far the level is taken down while Tuning is shifting, before the limiter: the same for every song, so the
 * loudness of one song against the next is what it was (and what loudness normalisation made it).
 *
 * Why 3 dB. Shifted, the peaks of the 19 real masters measured grew by up to 5.4 dB (true peak up to +5.8 dBFS).
 * With no room, limiting that takes over 1 dB off the loudest of them most of the time; with 3 dB, 6.7 % of the
 * time on the loudest and next to never on the median song; 4 dB would make it 1 %, 2 dB 38 %.
 */
internal const val TUNED_HEADROOM_DB = 3f

/** [TUNED_HEADROOM_DB] as a gain. */
internal val TUNED_ROOM: Float = FloatDspChain.dbToLinear(-TUNED_HEADROOM_DB)
