package com.stash.core.media.equalizer.dsp

import kotlin.math.ceil
import kotlin.math.floor

/**
 * The safety net behind the equalizer, bass and loudness: [LookAheadLimiter], with its look-ahead delay brought into
 * the path and taken out of it without a sound.
 *
 * **Why the delay glides.** The limiter sees a peak coming because the audio is held back [LookAheadLimiter.delayFrames]
 * (about 5 ms). Put that delay in under a song that is playing and 5 ms of it would be heard twice; take it out and
 * 5 ms would be skipped: a click, and a jump in time. So the delay is never switched: it is slid. The audio is read
 * from a little further back each frame ([GLIDE_STEP] of a frame, 0.2 %: about 3.5 cents, under what an ear tells
 * from the note, for the 2.5 seconds it takes), between the samples by Lagrange interpolation (up to [HALF_WIDTH]
 * samples either side, as many as are there yet), until it is the limiter's own delay; from that frame on the
 * limiter's output is what plays, the same samples. Going out is the same backwards, once the limiter has let go.
 * There is no click, no skip, and the position the output stage reports (less [latencyFrames]) moves smoothly.
 *
 * **When it is in.** At a stream's first frame (its start, or after a seek: [reset]) it takes its place at once,
 * empty, as Tuning's stage does: the output stage counts its delay in the position and plays its tail out at the end
 * of the stream. Under a stream that is already playing it glides in when it is wanted, and out once it has not been
 * for [HOLD_MS] (a slider dragged through flat does not send it out and back). Not wanted, out, and with no stream
 * start pending, it is not in the path at all: no delay, not a sample touched.
 *
 * While it glides in, the frames it reads are turned down by the gain the limiter has for the frames behind them,
 * and held under the ceiling: the limiter's look-ahead is not yet all there, so that is the net until it is.
 */
internal class GuardStage {
    private enum class Mode { OUT, MOVING, IN }

    val limiter = LookAheadLimiter()

    private var mode = Mode.OUT
    private var channels = 0

    /** The limiter's delay: where the glide in ends. */
    private var full = 0

    /** How far back the audio is read now, in frames (fractional while gliding). */
    private var delay = 0.0
    private var holdFrames = 1
    private var holdLeft = 0

    /** No frame of this stream has gone out yet: the guard may take its place at once. */
    private var atStart = true

    private var ring = FloatArray(0)
    private var ringFrames = 0
    private var ringAt = 0

    private var scratch = FloatArray(0)
    private var gains = FloatArray(0)
    private val weights = DoubleArray(2 * HALF_WIDTH)

    /** Per half-width w, the Lagrange denominators of the nodes −w+1..w: Π over m ≠ j of (j − m). */
    private val denominators: Array<DoubleArray> = Array(HALF_WIDTH + 1) { w ->
        DoubleArray(2 * w) { at ->
            val j = at - w + 1
            var p = 1.0
            for (m in -w + 1..w) if (m != j) p *= (j - m).toDouble()
            p
        }
    }

    /** In the path: delaying, whether limiting or not. */
    val inPath: Boolean get() = mode != Mode.OUT

    /** How far behind the audio coming out is, in whole frames (rounded up while gliding). */
    val latencyFrames: Int
        get() = when (mode) {
            Mode.OUT -> 0
            Mode.IN -> full
            Mode.MOVING -> ceil(delay).toInt()
        }

    fun configure(sampleRate: Int, channels: Int) {
        this.channels = channels
        limiter.configure(sampleRate, channels)
        full = limiter.delayFrames
        holdFrames = (sampleRate.toLong() * HOLD_MS / 1000).toInt().coerceAtLeast(1)
        ringFrames = full + 2 * HALF_WIDTH + 4
        ring = FloatArray(ringFrames * channels)
        reset()
    }

    /** A stream boundary (its start, a seek): empty, out, and free to take its place at the next frame. */
    fun reset() {
        limiter.reset()
        mode = Mode.OUT
        delay = 0.0
        holdLeft = 0
        atStart = true
        clearRing()
    }

    /** Frames of this stream went out without the chain: from here on the delay can only glide in. */
    fun bypassed() {
        atStart = false
    }

    /**
     * Guards the [frames] frames from frame [from] on, in place.
     *
     * @param wanted something upstream can push a peak up (the equalizer shapes the sound, loudness lifts it).
     * @param frozen the stream's tail is being played out: the delay holds where it is, so the tail the output stage
     *   sized from [latencyFrames] carries the last frames out exactly.
     */
    fun process(samples: FloatArray, from: Int, frames: Int, wanted: Boolean, frozen: Boolean = false) {
        if (frames <= 0) return
        if (frozen) {
            when (mode) {
                Mode.OUT -> Unit
                Mode.IN -> {
                    remember(samples, from, frames)
                    limiter.process(samples, frames, channels, from, limit = wanted)
                }
                Mode.MOVING -> glide(samples, from, frames, wanted, up = true, frozen = true)
            }
            return
        }
        val keep = when {
            wanted -> { holdLeft = holdFrames; true }
            holdLeft > 0 -> { holdLeft = (holdLeft - frames).coerceAtLeast(0); true }
            else -> false
        }
        if (atStart) {
            atStart = false
            if (keep) {
                // Nothing of the stream has been heard: in at once, its delay of silence first.
                limiter.reset()
                clearRing()
                delay = full.toDouble()
                mode = Mode.IN
            }
        }
        when (mode) {
            Mode.OUT -> {
                if (!keep) return
                limiter.reset()
                clearRing()
                delay = 0.0
                mode = Mode.MOVING
            }
            Mode.IN -> if (!keep && limiter.isAtRest) {
                delay = full.toDouble()
                mode = Mode.MOVING
            }
            Mode.MOVING -> Unit
        }
        when (mode) {
            Mode.IN -> {
                remember(samples, from, frames)
                limiter.process(samples, frames, channels, from, limit = wanted)
            }
            Mode.MOVING -> glide(samples, from, frames, wanted, up = keep, frozen = false)
            Mode.OUT -> Unit
        }
    }

    /** The glide: each frame read [delay] back, turned down by the limiter's gain, then [delay] moved a step. */
    private fun glide(samples: FloatArray, from: Int, frames: Int, wanted: Boolean, up: Boolean, frozen: Boolean) {
        val count = frames * channels
        if (scratch.size < count) scratch = FloatArray(count)
        if (gains.size < frames) gains = FloatArray(frames)
        val start = from * channels
        samples.copyInto(scratch, 0, start, start + count)
        // The limiter runs on all of it, as it will once in: its output is used from the frame the glide arrives.
        limiter.process(scratch, frames, channels, 0, limit = wanted, gains = gains)
        var i = start
        for (f in 0 until frames) {
            writeFrame(samples, i)
            when (mode) {
                Mode.MOVING -> {
                    read(delay, samples, i, gains[f], clamp = wanted)
                    if (!frozen) {
                        if (up) {
                            delay += GLIDE_STEP
                            if (delay >= full) {
                                delay = full.toDouble()
                                mode = Mode.IN
                            }
                        } else {
                            delay -= GLIDE_STEP
                            if (delay <= 0.0) {
                                delay = 0.0
                                mode = Mode.OUT
                            }
                        }
                    }
                }
                Mode.IN -> scratch.copyInto(samples, i, f * channels, f * channels + channels)
                Mode.OUT -> Unit
            }
            i += channels
        }
    }

    /** The frame [delay] frames behind the one just written, into [out] at [at], times [gain]. */
    private fun read(delay: Double, out: FloatArray, at: Int, gain: Float, clamp: Boolean) {
        val now = ringAt - 1 + ringFrames // the frame just written, kept positive for the modulo
        val k = floor(delay).toInt()
        val mu = delay - k
        if (mu == 0.0) {
            val base = ((now - k) % ringFrames) * channels
            for (c in 0 until channels) out[at + c] = limit(ring[base + c] * gain, clamp)
            return
        }
        // Between the frames k + 1 and k back: Lagrange through w frames on each side, as many as are there.
        val w = minOf(k + 1, HALF_WIDTH)
        val x = 1.0 - mu // the point read, after the frame k + 1 back
        var product = 1.0
        for (m in -w + 1..w) product *= x - m
        val den = denominators[w]
        for (j in -w + 1..w) weights[j + w - 1] = product / ((x - j) * den[j + w - 1])
        val first = now - k - 1 - w + 1 // the node j = −w+1
        for (c in 0 until channels) {
            var sum = 0.0
            for (n in 0 until 2 * w) sum += weights[n] * ring[((first + n) % ringFrames) * channels + c]
            out[at + c] = limit((sum * gain).toFloat(), clamp)
        }
    }

    private fun limit(v: Float, clamp: Boolean): Float =
        if (clamp) v.coerceIn(-LookAheadLimiter.CEILING, LookAheadLimiter.CEILING) else v

    private fun remember(samples: FloatArray, from: Int, frames: Int) {
        var i = from * channels
        repeat(frames) {
            writeFrame(samples, i)
            i += channels
        }
    }

    private fun writeFrame(samples: FloatArray, at: Int) {
        samples.copyInto(ring, ringAt * channels, at, at + channels)
        ringAt = if (ringAt == ringFrames - 1) 0 else ringAt + 1
    }

    private fun clearRing() {
        ring.fill(0f)
        ringAt = 0
    }

    companion object {
        /**
         * How much further back (or less far) the audio is read each frame while the delay glides: 0.2 %, a pitch
         * 3.5 cents off for the 2.5 seconds it takes (5 ms of delay at any rate). Under the 5 to 10 cents an ear
         * tells on a held note; next to a turntable's wow.
         */
        const val GLIDE_STEP = 0.002

        /** How long nothing has to want it before it leaves. */
        const val HOLD_MS = 1_000L

        /** The most samples the interpolation reads on each side of the point. */
        const val HALF_WIDTH = 16
    }
}
