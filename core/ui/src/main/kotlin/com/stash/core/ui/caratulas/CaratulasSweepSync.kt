package com.stash.core.ui.caratulas

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * The sweep's ONE live progress and direction, SHARED between the cover and whatever animates
 * beside it (rama «Transiciones de carátulas 2»): the fullscreen art's blend — the «Mezcla de
 * portada completa», *Arte difuminado* and *Color sólido* — changes its background on the very
 * progress and direction the cover's sweep plays, read straight out of the hand-over box's own
 * `Animatable`, so the cover and the background can never drift apart, hard-cut at the settle,
 * or leave the last track's colors behind: one clock, one direction, one beat.
 *
 * [CaratulasTransitionBox] owns and writes everything here; a surface that wants its background
 * on the same beat creates ONE sync, passes it to the box, and reads [value] (or
 * [blendProgress]) inside its draw scope — a state read, so the background redraws on every
 * frame of the sweep without recomposing anything. [forward] is published beside the progress
 * so a mirroring wash can play the sweep's backward variant; a symmetric dissolve follows the
 * direction through the shared progress itself, which runs back down when the sweep retracts.
 */
@Stable
class CaratulasSweepSync {

    /** The box's own ONE progress, handed out for draw scopes to follow frame by frame. */
    internal var progress: Animatable<Float, AnimationVector1D>? = null

    /** Which way the running sweep plays: its forward variant, or its mirrored one. */
    var forward: Boolean by mutableStateOf(true)
        internal set

    /** The cover the running sweep is revealing; null while the box rests. */
    var arriving: Any? by mutableStateOf(null)
        internal set

    /** The sweep's live progress (0 at rest): reads follow the box's own tween frame by frame. */
    val value: Float get() = progress?.value ?: 0f

    /**
     * The progress a background should draw at: the LIVE sweep while it runs ([arriving] set);
     * and, in the frame or two between the box coming to rest and the surface beneath taking
     * the settled cover over ([CaratulasTransitionBox.onSettled] has fired, the caller has not
     * yet released its hold), the END the sweep landed on — full when it settled on [target]
     * (the cover it was revealing), none when it retracted back home. Never the raw 0 a resting
     * box carries internally, so a background mid-hand-over can't flash the track it just left.
     * An unbound sync (no box publishing yet) answers nothing moving.
     */
    fun blendProgress(settledKey: Any?, target: Any?): Float {
        val progress = progress ?: return 0f
        return when {
            arriving != null -> progress.value
            settledKey != null && settledKey == target -> 1f
            else -> 0f
        }
    }
}
