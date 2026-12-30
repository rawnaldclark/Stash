package com.stash.core.media.equalizer.dsp

import kotlin.math.PI
import kotlin.math.sin

/**
 * The safety net behind the equalizer, bass and loudness: [LookAheadLimiter], its look-ahead delay in the path or out
 * of it as the settings say.
 *
 * **The settings decide, never the song.** The limiter sees a peak coming because the audio is held back
 * [LookAheadLimiter.delayFrames] (about 5 ms), so having it in the path moves the audio. It is in while something the
 * listener turned on can push a peak up ([FloatDspChain] says what: a curve that shapes the sound, loudness
 * normalization switched on, since any song may be lifted, the volume boost), and that does not change from one song to
 * the next: at a gapless join the delay stays where it is, whatever the next song's loudness gain. Whether the limiter
 * limits (`limit`) does follow the song (a lift, a curve), and costs nothing to change: the delay is the same either way.
 *
 * **At a stream's first frame** (its start, after a seek: [reset]) it takes its place at once, empty, as Tuning's
 * stage does: the output stage counts its delay in the position and plays its tail out at the end of the stream.
 *
 * **Under a playing stream**, only when the listener changes a setting, the delay goes in or out by a crossfade:
 * [FADE_MS] from the audio as it comes to the audio delayed (in), or back (out), equal-power and eased (the weights
 * are sin and cos of a smoothstep). Going in, the limiter is first filled for its delay while the audio still plays
 * as it comes ([Mode.FILL]); the fade then repeats 5 ms of it, going out skips 5 ms, both under the fade. Why a fade
 * and not a glide of the delay (reading a little further back each frame, as this stage did before): a glide is a
 * change of pitch for as long as it lasts (3.5 cents for 2.5 s at 0.2 %, or a faster, larger bend), and a pitch drift
 * is what this player's listeners hear first: Tuning is theirs. The fade moves no pitch at all. What it costs is
 * 15 ms in which the two copies 5 ms apart are mixed: a comb filter for a moment (a pure tone near 100 Hz, where the
 * copies are opposite, dips there; noise and music stay within about a dB in 2 ms windows), and no click: eased, its
 * 4 kHz high-pass residue under a 97 to 220 Hz tone is 5e-6 of a 0.25 tone (the glide's was 3e-6, a delay switched
 * in at once 0.19; eq-calc, eqcal/xfade2.py). It happens when the listener has just touched a setting, whose own
 * change of sound it sits under; a song joining the next never brings it.
 *
 * It goes out once it has not been wanted for [HOLD_MS] (a slider dragged through flat does not send it out and back)
 * and the limiter has let go. Out, and with no stream start pending, it is not in the path at all: no delay, not a
 * sample touched.
 *
 * While it fills and fades, the audio as it comes has not been through the limiter: while `limit`, what plays is held
 * under the ceiling there, the net until the limiter's is.
 */
internal class GuardStage {
    private enum class Mode { OUT, FILL, FADE_IN, IN, FADE_OUT }

    val limiter = LookAheadLimiter()

    private var mode = Mode.OUT
    private var channels = 0

    /** The limiter's delay: how long it fills before the fade in. */
    private var full = 0
    private var fadeFrames = 1

    /** Frames into the fill or the fade. */
    private var at = 0
    private var holdFrames = 1
    private var holdLeft = 0

    /** No frame of this stream has gone out yet: the guard may take its place at once. */
    private var atStart = true

    /** The delayed copy's weight, frame k of a fade in: sin(π/2 · smoothstep((k + ½) / [fadeFrames])). */
    private var rise = FloatArray(1)

    /** Where the limiter's output is made during a fade, [CHUNK] frames at a time: sized once, never on a change. */
    private var scratch = FloatArray(0)

    /** In the path: delaying, whether limiting or not. */
    val inPath: Boolean get() = mode != Mode.OUT

    /**
     * The limiter itself takes the next frame, with its look-ahead: it is in, or a stream's first frame is next (where
     * it takes its place at once). Not while it fills or fades: there the audio as it comes plays too, and only a
     * hard clamp holds it under the ceiling. [FloatDspChain] holds a boost back until this is so.
     */
    val ready: Boolean get() = mode == Mode.IN || atStart

    /** How far behind the audio coming out is, in frames: the limiter's delay from the fill on (5 ms early). */
    val latencyFrames: Int get() = if (mode == Mode.OUT) 0 else full

    fun configure(sampleRate: Int, channels: Int) {
        this.channels = channels
        limiter.configure(sampleRate, channels)
        full = limiter.delayFrames
        holdFrames = (sampleRate.toLong() * HOLD_MS / 1000).toInt().coerceAtLeast(1)
        fadeFrames = (sampleRate.toLong() * FADE_MS / 1000).toInt().coerceAtLeast(1)
        rise = FloatArray(fadeFrames) { k ->
            val t = (k + 0.5) / fadeFrames
            sin(PI / 2 * t * t * (3.0 - 2.0 * t)).toFloat()
        }
        scratch = FloatArray(CHUNK * channels)
        reset()
    }

    /** A stream boundary (its start, a seek): empty, out, and free to take its place at the next frame. */
    fun reset() {
        limiter.reset()
        mode = Mode.OUT
        at = 0
        holdLeft = 0
        atStart = true
    }

    /** Frames of this stream went out without the chain: from here on the delay can only fade in. */
    fun bypassed() {
        atStart = false
    }

    /**
     * Guards the [frames] frames from frame [from] on, in place.
     *
     * @param wanted the settings want the limiter in the path (see the class comment): never a song's own gain.
     * @param limit the limiter limits: something can push this song's peaks up now. Never moves the delay.
     * @param frozen the stream's tail is being played out: nothing starts and a fade in flight holds where it is, so
     *   the tail the output stage sized from [latencyFrames] carries the last frames out.
     */
    fun process(samples: FloatArray, from: Int, frames: Int, wanted: Boolean, limit: Boolean, frozen: Boolean = false) {
        if (frames <= 0) return
        if (!frozen) {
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
                    mode = Mode.IN
                }
            }
            when (mode) {
                Mode.OUT -> if (keep) {
                    limiter.reset()
                    mode = Mode.FILL
                    at = 0
                }
                Mode.IN -> if (!keep && limiter.isAtRest) {
                    mode = Mode.FADE_OUT
                    at = 0
                }
                // A fade under way runs to its end. The hold outlasts a fade in; a fade out wanted back finishes, then
                // fades in again (turned around half way, the weights would turn a corner: eq-calc hears a click there).
                Mode.FILL, Mode.FADE_IN, Mode.FADE_OUT -> Unit
            }
        }
        when (mode) {
            Mode.OUT -> Unit
            Mode.IN -> limiter.process(samples, frames, channels, from, limit = limit)
            else -> fade(samples, from, frames, limit, frozen)
        }
    }

    /** The fill and the fades, [CHUNK] frames at a time; once in or out, the rest as [process] plays it. */
    private fun fade(samples: FloatArray, from: Int, frames: Int, limit: Boolean, frozen: Boolean) {
        var done = 0
        while (done < frames) {
            when (mode) {
                Mode.IN -> {
                    limiter.process(samples, frames - done, channels, from + done, limit = limit)
                    return
                }
                Mode.OUT -> return
                else -> Unit
            }
            val n = minOf(CHUNK, frames - done)
            fadeChunk(samples, from + done, n, limit, frozen)
            done += n
        }
    }

    /** The limiter runs on a copy (its output is the delayed audio), mixed with the audio as it comes. */
    private fun fadeChunk(samples: FloatArray, from: Int, frames: Int, limit: Boolean, frozen: Boolean) {
        val count = frames * channels
        val start = from * channels
        samples.copyInto(scratch, 0, start, start + count)
        limiter.process(scratch, frames, channels, 0, limit = limit)
        var i = start
        var j = 0
        for (f in 0 until frames) {
            when (mode) {
                Mode.FILL -> {
                    if (limit) for (c in 0 until channels) samples[i + c] = clamp(samples[i + c])
                    if (!frozen && ++at == full) {
                        mode = Mode.FADE_IN
                        at = 0
                    }
                }
                Mode.FADE_IN, Mode.FADE_OUT -> {
                    val k = if (mode == Mode.FADE_IN) at else fadeFrames - 1 - at
                    val delayed = rise[k]
                    val now = rise[fadeFrames - 1 - k] // cos of the same angle: the two powers add to 1
                    for (c in 0 until channels) {
                        val v = now * samples[i + c] + delayed * scratch[j + c]
                        samples[i + c] = if (limit) clamp(v) else v
                    }
                    if (!frozen && ++at == fadeFrames) mode = if (mode == Mode.FADE_IN) Mode.IN else Mode.OUT
                }
                Mode.IN -> scratch.copyInto(samples, i, j, j + channels)
                Mode.OUT -> Unit
            }
            i += channels
            j += channels
        }
    }

    private fun clamp(v: Float): Float = v.coerceIn(-LookAheadLimiter.CEILING, LookAheadLimiter.CEILING)

    companion object {
        /** How long the crossfade in or out takes. */
        const val FADE_MS = 15L

        /** How long nothing has to want it before it leaves. */
        const val HOLD_MS = 1_000L

        /** The most frames a fade mixes at a time. */
        private const val CHUNK = 256
    }
}
