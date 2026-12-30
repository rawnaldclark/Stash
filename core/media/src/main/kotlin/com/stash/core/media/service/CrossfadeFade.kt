package com.stash.core.media.service

import kotlin.math.cos
import kotlin.math.sin

/** (outgoing, incoming) gain for ramp progress [t] in [0,1]; equal-power. */
fun equalPowerVolumes(t: Float): Pair<Float, Float> {
    val c = t.coerceIn(0f, 1f)
    val rad = c * (Math.PI.toFloat() / 2f)
    return cos(rad) to sin(rad)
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
