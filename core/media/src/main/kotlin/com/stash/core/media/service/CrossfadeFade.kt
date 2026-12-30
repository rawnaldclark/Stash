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

/** Inputs to the [shouldArm] decision, evaluated each position-poll tick. */
data class ArmInputs(
    val enabled: Boolean,
    val repeatOne: Boolean,
    val hasResolvedNext: Boolean,
    val remainingMs: Long,
    val trackDurationMs: Long,
    val crossfadeMs: Long,
)

/** Arm the fade only when every condition holds (see spec §Trigger). */
fun shouldArm(i: ArmInputs): Boolean =
    i.enabled &&
        !i.repeatOne &&
        i.hasResolvedNext &&
        i.trackDurationMs > 2 * i.crossfadeMs &&
        i.remainingMs in 1..i.crossfadeMs
