package com.stash.core.media.service

import com.stash.core.media.equalizer.dsp.LookAheadLimiter
import kotlin.math.cos
import kotlin.math.sin

/** (outgoing, incoming) gain for ramp progress [t] in [0,1]; equal-power. */
fun equalPowerVolumes(t: Float): Pair<Float, Float> {
    val c = t.coerceIn(0f, 1f)
    val rad = c * (Math.PI.toFloat() / 2f)
    return cos(rad) to sin(rad)
}

/**
 * [equalPowerVolumes] for two songs that may both play right up to the limiter's ceiling (the volume boost is up, or
 * one of them is turned up). Two peaks that meet half way through an equal-power fade add up to 3 dB over one song's, and
 * Android's mixer clips what goes over full scale. So where the two gains together could take it there, both come down by the same amount, at
 * most 2 dB, half way; the balance between the songs stays as it was.
 */
fun boostedFadeVolumes(t: Float): Pair<Float, Float> {
    val (out, inc) = equalPowerVolumes(t)
    val fit = 1f / ((out + inc) * LookAheadLimiter.CEILING)
    return if (fit >= 1f) out to inc else out * fit to inc * fit
}

/** Slack left on the outgoing song when the fade ends, so it doesn't hit its natural end. */
internal const val CROSSFADE_HANDOFF_MARGIN_MS = 500L

/** A fade that starts late (the next song wasn't ready) and would last less than this is skipped: a hard cut. */
private const val MIN_LATE_FADE_MS = 800L

/**
 * How long the fade that starts now lasts, with [remainingMs] of the song left and [pickedMs] picked in Settings; null when
 * it isn't time yet, or when too little of the song is left to fade.
 *
 * The fade ends [CROSSFADE_HANDOFF_MARGIN_MS] before the song does, so it starts that much earlier than the picked length:
 * it used to start [pickedMs] before the end and lose the margin from its own length, which left a 1 second fade under half
 * a second, always "too short", and so it never faded at all. A look only every 250 ms may still shorten it by that much.
 */
internal fun crossfadeLengthNow(remainingMs: Long, pickedMs: Long): Long? {
    if (remainingMs > pickedMs + CROSSFADE_HANDOFF_MARGIN_MS) return null
    val length = minOf(pickedMs, remainingMs - CROSSFADE_HANDOFF_MARGIN_MS)
    return length.takeIf { it >= minOf(MIN_LATE_FADE_MS, pickedMs / 2) }
}
