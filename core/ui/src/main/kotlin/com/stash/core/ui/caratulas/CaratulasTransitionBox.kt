package com.stash.core.ui.caratulas

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The one reusable cover-transition component: when [target] changes — the next song's cover —
 * the new content replaces the old over [durationMs] with the selected [transition]'s effect,
 * played forward or mirrored by the direction the song change went ([CaratulasDirection]). One
 * global transition for every surface that calls this; there is no per-surface choice.
 *
 * The hand-over is fully decoupled from the audio crossfade (rama «Transiciones de carátulas
 * 2»): a TRACK CHANGE alone fires it — manual (Next/Prev) or automatic (a track ends and the
 * next one starts) — the same while the player plays and while it sits paused. Nothing of the
 * blend's time, state, duration or activation reaches this box; the duration the caller passes
 * is the hand-over's own fixed one — the 2 seconds every surface plays, at one steady pace.
 *
 * The whole hand-over runs on ONE explicit progress `Animatable` — no `AnimatedContent` and its
 * per-child transition state anywhere — driven by ONE tween that is never restarted mid-flight
 * (the «tirón y otro tirón» fix): when a newer target lands while this one is still revealing,
 * the motion CARRIES ON to its end and only the cover being revealed switches — one continuous
 * sweep from the cover on screen to the last-chosen song, never a restart from zero on every
 * tap. A change back to the cover already on screen RETRACTS the partial reveal at the same
 * pace instead of hard-cutting it, and a burst of skips collapses into one hand-over:
 *
 *  - a *debounce* ([CARATULAS_DEBOUNCE_MS]) holds a burst of song changes for a quiet window,
 *    so the hand-over plays ONCE — from the cover on screen to the last-chosen song — instead
 *    of restarting mid-flight on every tap. A box composed LATE — the fullscreen art's overlay,
 *    which waits for the arriving page's bitmap — passes its own [settledKey] and
 *    [settledQueueIndex] so its FIRST hand-over still knows where it came from and which way
 *    the song change went; [onSettled] tells that caller when the box has come to rest, so the
 *    surface beneath can take the settled cover over with no seam;
 *  - [CaratulasSwapMemory] keeps a fixed-size, in-memory-only history of the recent covers (and
 *    the direction their hand-overs ran): nothing accumulates without bound, and nothing touches
 *    the permanent storage with these frequent changes.
 *
 * With [active] false the content swaps at once, without animation. Everything is Compose
 * animation on the device: no network, nothing remote, no bitmaps leave this box.
 *
 * Direction: [queueIndex] is the caller's queue position of the arriving song when it knows one
 * (the picker's preview drives its own); every surface inside the app reads
 * [LocalCaratulasQueueIndex] instead — provided once at the app's root, no threading per caller —
 * and the box compares it with the last seen one. Without it, the memory infers it — a cover
 * that returns to a recent place in the history is a backward skip. Neither says anything, and
 * the forward variant plays.
 *
 * The families route to their geometry: fundidos and desplazamientos drive per-face alpha,
 * scale, translation and blur from the single progress; the 3D swings hand both faces over
 * edge-on with no blank frame (the cube on its restored two-door 90° roll); the compuestos
 * draw the arriving cover through animated shapes (tiles, strips, blinds, circles) clipped at
 * the draw level — one content instance, drawn through up to nine windows, never nine
 * composables. The compuestos' ENDS are seam-free by construction (the Venetian-blinds fix):
 * at full progress the arriving cover draws UNCLIPPED and at zero progress nothing draws at
 * all, and every abutting slat, strip and row clips at a pixel-snapped SHARED edge, so no
 * sub-pixel seam can hang open for the settled cover to peek through. Every family mirrors
 * its geometry when the song change went backward, and a pair block (punto 2) plays the
 * member its direction chose, its own forward variant. One easing curve, applied ONCE (by
 * the progress tween) in both directions — the compuestos no longer ease the eased value
 * again, which stalled the second half of every loop.
 *
 * The box CLIPS to its own bounds (punto 3): a pushed, sliding or swinging face can never
 * draw over the lyrics or any view outside the box — the outgoing cover leaves cleanly
 * through the box's edge, in the layer order the renderer had before the regression.
 */
@Composable
fun CaratulasTransitionBox(
    target: Any?,
    transition: CaratulasTransition,
    durationMs: Long,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    queueIndex: Int? = null,
    /**
     * The cover the box starts out settled on, when it is composed AFTER a change already
     * happened: the fullscreen art's overlay passes the page it is holding, so its first
     * hand-over plays from there to [target] instead of landing settled on the new song with
     * nothing to animate. The default settles straight onto [target]. Only the FIRST
     * composition reads it: the box owns its settled state from there on.
     */
    settledKey: Any? = target,
    /**
     * The queue position [settledKey] was last seen at, when the caller knows it: the first
     * hand-over's direction resolves from it, since the box composed late would otherwise
     * only ever see the position the change already left behind.
     */
    settledQueueIndex: Int? = null,
    /**
     * Told the key the box has come to rest on — after a sweep completes, and after a change
     * back home retracts its partial reveal. A caller that holds its own content underneath
     * (the fullscreen art) takes the settled cover over at exactly this moment, with the
     * box's own final frame already identical to what it hands back — never a seam.
     */
    onSettled: ((Any?) -> Unit)? = null,
    /**
     * Where this box's ONE live progress and direction are published, for a surface that
     * animates its background on the very same beat (the blend integration, rama
     * «Transiciones de carátulas 2»): the fullscreen art's «Mezcla de portada completa»
     * reads it and dissolves its background with the sweep — never a second clock. Null
     * (the default, and every surface without a background) changes nothing.
     */
    sync: CaratulasSweepSync? = null,
    content: @Composable (Any?) -> Unit,
) {
    if (!active || durationMs <= 0L) {
        Box(modifier) { content(target) }
        return
    }

    // The debounce: a quiet window of CARATULAS_DEBOUNCE_MS after the last song change. Each new
    // key restarts the wait (the LaunchedEffect relaunches), so a burst of skips collapses into
    // ONE hand-over — no mid-flight restarts, no flicker between half-landed faces.
    var debounced by remember { mutableStateOf(target) }
    LaunchedEffect(target) {
        if (target != debounced) {
            delay(CARATULAS_DEBOUNCE_MS)
            debounced = target
        }
    }

    val memory = remember { CaratulasSwapMemory() }
    var settled by remember { mutableStateOf(settledKey) }
    var arriving by remember { mutableStateOf<Any?>(null) }
    var forward by remember { mutableStateOf(true) }
    // The queue position: the caller's own when it passes one, the app-root Local otherwise,
    // kept live so the effect always reads the latest one.
    val liveIndex by rememberUpdatedState(queueIndex ?: LocalCaratulasQueueIndex.current)
    // A box composed late starts from the position its settled cover was last seen at, so the
    // very first hand-over resolves its direction the same way a long-lived surface would.
    var lastStep by remember { mutableStateOf<Int?>(settledQueueIndex ?: liveIndex) }
    val currentOnSettled by rememberUpdatedState(onSettled)
    val progress = remember { Animatable(0f) }
    val path = remember { Path() }
    // The shared source is handed the box's own progress Animatable — the very object the
    // tween drives — so whatever reads the sync follows the sweep frame by frame through a
    // state read, with no second clock and nothing to drift apart.
    val currentSync by rememberUpdatedState(sync)
    SideEffect { currentSync?.progress = progress }

    // ONE driver coroutine for the box's whole life (keyed only on what defines the animation
    // itself — the duration and the transition — never on the target): it waits for the next
    // track change, plays one tween for it, and never restarts that tween mid-flight. A newer
    // target arriving while the sweep runs only switches the cover the sweep is revealing.
    LaunchedEffect(durationMs, transition) {
        while (true) {
            val to = snapshotFlow { debounced }.first { it != settled }
            // Local copies of the two positions (delegated state can't smart-cast): the arriving
            // song's, and the last hand-over's.
            val step = liveIndex
            val previous = lastStep
            val direction = when {
                step != null && previous != null && step != previous ->
                    if (step > previous) CaratulasDirection.FORWARD else CaratulasDirection.BACKWARD
                else -> memory.directionFor(to) ?: CaratulasDirection.FORWARD
            }
            forward = direction == CaratulasDirection.FORWARD
            lastStep = step
            memory.record(settled)
            arriving = to
            currentSync?.forward = forward
            currentSync?.arriving = to
            progress.snapTo(0f)
            var showing = to
            var cameHome = false
            coroutineScope {
                val animation = launch {
                    progress.animateTo(
                        1f,
                        tween(durationMs.toInt().coerceIn(1, 12_000), easing = FastOutSlowInEasing),
                    )
                }
                val retargets = launch {
                    snapshotFlow { debounced }.collect { newer ->
                        when {
                            newer == showing -> Unit
                            // The listener went back to the cover already on screen: the partial
                            // reveal retracts instead of hard-cutting (the sweep below reads
                            // cameHome and eases the progress back out).
                            newer == settled -> {
                                cameHome = true
                                animation.cancel()
                            }
                            // A newer song while this sweep still runs: the COVER the sweep draws
                            // switches at once, but the motion itself never restarts — the reveal
                            // simply continues onto the last-chosen song. No second tirón.
                            else -> {
                                showing = newer
                                arriving = newer
                                currentSync?.arriving = newer
                            }
                        }
                    }
                }
                animation.join()
                retargets.cancel()
            }
            if (cameHome) {
                // Retrace the way it came, at the same pace, over the fraction of the sweep it
                // had reached — back to the settled cover with no hard cut, then wait quietly.
                val retractMs = (durationMs * progress.value).toLong().coerceIn(1L, durationMs)
                try {
                    progress.animateTo(0f, tween(retractMs.toInt().coerceIn(1, 12_000), easing = FastOutSlowInEasing))
                } finally {
                    arriving = null
                    progress.snapTo(0f)
                    currentSync?.arriving = null
                }
                // The box has come to rest where it started: a caller holding the content
                // underneath takes it back at this exact moment, its own final frame matching.
                currentOnSettled?.invoke(settled)
                continue
            }
            settled = showing
            arriving = null
            progress.snapTo(0f)
            currentSync?.arriving = null
            currentOnSettled?.invoke(showing)
        }
    }

    Box(modifier.clipToBounds()) {
        if (transition.family == CaratulasFamily.COMPUESTOS) {
            content(settled)
            val key = arriving
            if (key != null) {
                Box(
                    Modifier
                        .matchParentSize()
                        .drawWithContent { drawCompound(transition, progress.value, forward, path) },
                ) { content(key) }
            }
        } else {
            SwapFace(transition, forward, progress, outgoing = true) { content(settled) }
            val key = arriving
            if (key != null) {
                SwapFace(transition, forward, progress, outgoing = false) { content(key) }
            }
        }
    }
}

/**
 * Which way the song change went. The pairs play their forward variant advancing ([FORWARD]) and
 * their mirrored one going back ([BACKWARD]): a push left exits to the left going forward and to
 * the right coming back; the 3D swings invert; the compuestos retrace their wipe.
 */
enum class CaratulasDirection { FORWARD, BACKWARD }

/**
 * The quiet window a burst of skips waits before the hand-over starts: short enough not to delay
 * a single, deliberate skip's feel, long enough that two or three taps in a row land as one
 * transition from the cover on screen to the song that stuck.
 */
internal const val CARATULAS_DEBOUNCE_MS = 150L

/**
 * The hand-over history's fixed size: a short list of recent covers, in memory only. Enough for
 * the direction inference to see a skip back over the last few songs; small enough that keeping
 * it can never grow without bound.
 */
internal const val CARATULAS_MEMORY_CAPACITY = 8

/**
 * The strongest blur the hand-over rides, in pixels ([CaratulasTransition.FUNDIDO_DESENFOQUE]).
 */
private const val CARATULAS_BLUR_MAX_RADIUS = 20f

/** Whole-pixel quantisation of the blur radius, so the cache below stays tiny. */
private const val CARATULAS_BLUR_RADIUS_STEPS = 20

/**
 * The blur effects a face rides, cached by whole-pixel radius: a [BlurEffect] built every frame
 * allocates on the UI thread through the whole hand-over — the preview loop's own hitch in the
 * second half of each cycle — so each radius is built once and reused. Graphics layers draw on
 * the UI thread, single-threaded, so the cache needs no synchronisation.
 */
private val blurEffectsByRadius = arrayOfNulls<BlurEffect>(CARATULAS_BLUR_RADIUS_STEPS + 1)

/** The cached [BlurEffect] for a radius, built on first use; null below the visible threshold. */
private fun blurEffect(radius: Float): BlurEffect? {
    val whole = radius.toInt().coerceIn(0, CARATULAS_BLUR_RADIUS_STEPS)
    if (whole <= 0) return null
    return blurEffectsByRadius[whole]
        ?: BlurEffect(whole.toFloat(), whole.toFloat(), TileMode.Decal).also { blurEffectsByRadius[whole] = it }
}

/**
 * The hand-over history, in memory only, fixed size ([capacity]): the covers the surface played
 * lately, in order — the last hand-overs that ran, kept as a short buffer. Never persisted, so
 * frequent song changes never touch the permanent storage; never unbounded, so a long listening
 * session can not accumulate anything.
 *
 * [directionFor] reads it back: a cover returning to a place strictly before the latest one is a
 * skip backward (the listener went back); a cover the history never saw, or the latest one
 * again, says nothing — the caller's queue position decides, or the forward variant plays.
 */
internal class CaratulasSwapMemory(private val capacity: Int = CARATULAS_MEMORY_CAPACITY) {
    private val keys = ArrayDeque<Any?>(capacity)

    /** Records a cover the surface settled on; a repeat of the latest one is not a change. */
    fun record(key: Any?) {
        if (keys.lastOrNull() != key) {
            keys.addLast(key)
            while (keys.size > capacity) keys.removeFirst()
        }
    }

    /** The fixed capacity, so tests can see the buffer never grows past it. */
    fun capacityBound(): Int = capacity

    /** How many covers the history holds right now — for the tests' eviction checks. */
    fun size(): Int = keys.size

    /**
     * The direction a change to [key] went, as the history sees it: BACKWARD when the cover
     * returns to a place strictly before the latest one, else null (a new cover, or the latest
     * cover again — nothing the history can tell).
     */
    fun directionFor(key: Any?): CaratulasDirection? {
        if (keys.size < 2) return null
        val last = keys.size - 1
        val at = keys.indexOfFirst { it == key }
        return if (at in 0 until last) CaratulasDirection.BACKWARD else null
    }
}

/** One face of the hand-over (the settled one, or the arriving one), driven by the one progress. */
@Composable
private fun SwapFace(
    type: CaratulasTransition,
    forward: Boolean,
    progress: Animatable<Float, AnimationVector1D>,
    outgoing: Boolean,
    content: @Composable () -> Unit,
) {
    Box(
        Modifier.graphicsLayer {
            faceGeometry(this, type, forward, outgoing, progress.value)
        },
    ) { content() }
}

/** The cube's hinge: the shared vertical edge both faces swing around — right going forward, left coming back. */
private val CubePivotForward = TransformOrigin(1f, 0.5f)

/** The cube's hinge coming back: the same shared edge, mirrored. */
private val CubePivotBackward = TransformOrigin(0f, 0.5f)

/** The cube's restored swing (punto 4): each face turns the edge's full 90°, the two crossing at the middle. */
private const val CUBE_SWING_DEG = 90f

/**
 * The per-face geometry, read from the single progress [p] inside the graphics layer (a layer
 * update per frame — the composition never rebuilds). [p] already carries the hand-over's easing
 * (the tween applies [FastOutSlowInEasing] before the layer reads it). [outgoing] is the settled
 * face leaving, `false` the arriving one taking over. [forward] mirrors the whole geometry for a
 * backward song change: every push, slide, swing and wipe retraces the way it came.
 *
 * Public because the fullscreen art's blend rides the very SAME geometry (the sync, rama
 * «Transiciones de carátulas 2» v5): the background the expanded cover melts into — *Arte
 * difuminado* and *Color sólido* — draws its two sides through THIS function, on the very
 * progress and direction the box publishes, so whatever the selected animation does — a fade,
 * a push, a slide, a 3D swing — the blurred layer executes EXACTLY the animation the sharp
 * layer does, by construction: one function, one clock, one geometry, nothing to drift apart.
 * The compuestos never route through here (they reveal through [drawCompoundWindows], which
 * the blend rides the same way); and at [p] 0 the outgoing geometry is the identity on every
 * family, so a side drawn through it at rest is exactly the resting picture.
 */
fun faceGeometry(
    s: GraphicsLayerScope,
    type: CaratulasTransition,
    forward: Boolean,
    outgoing: Boolean,
    p: Float,
) {
    // A pair block (punto 2) resolves to the member its direction plays BEFORE any geometry:
    // the member then plays its own forward variant — the pairing carries the direction, so
    // no extra mirroring stacks on top of it.
    val effective = type.member(forward)
    if (effective != type) {
        faceGeometry(s, effective, forward = true, outgoing, p)
        return
    }
    val w = s.size.width
    val h = s.size.height
    val sign = if (forward) 1f else -1f
    when (type) {
        CaratulasTransition.FUNDIDO -> {
            s.alpha = if (outgoing) 1f - p else p
            // Going back, the pair's complement (the other fundido of the pair): the leaving
            // cover grows as it fades, the arriving one settling plain — the mirrored feel of
            // Fundido zoom's forward, where the arriving one settles instead.
            if (!forward && outgoing) {
                s.scaleX = 1f + 0.12f * p
                s.scaleY = 1f + 0.12f * p
            }
        }
        CaratulasTransition.FUNDIDO_ZOOM -> {
            s.alpha = if (outgoing) 1f - p else p
            if (forward) {
                // Forward: the arriving cover settles in (1.12 → 1) over the leaving one
                // shrinking away (1 → 0.90).
                if (outgoing) {
                    s.scaleX = 1f - 0.10f * p
                    s.scaleY = 1f - 0.10f * p
                } else {
                    val scale = 1.12f - 0.12f * p
                    s.scaleX = scale
                    s.scaleY = scale
                }
            } else {
                // Coming back: the opposite behaviour, coherently — the arriving cover grows in
                // (0.90 → 1) while the leaving one recedes growing (1 → 1.12).
                if (outgoing) {
                    s.scaleX = 1f + 0.12f * p
                    s.scaleY = 1f + 0.12f * p
                } else {
                    val scale = 0.90f + 0.10f * p
                    s.scaleX = scale
                    s.scaleY = scale
                }
            }
        }
        CaratulasTransition.FUNDIDO_DESENFOQUE -> {
            s.alpha = if (outgoing) 1f - p else p
            // Both faces ride the SAME progress — the leaving one blurs out as it fades, the
            // arriving one clears as it lands — so the blur is a deterministic curve of the
            // hand-over, never a spring that keeps wobbling after the fade. The effect clears
            // on zero (below half a pixel blurEffect returns none): the settled cover is
            // crisp, the blur can never stay stuck on it, and no BlurEffect is built per frame.
            val radius = if (outgoing) CARATULAS_BLUR_MAX_RADIUS * p else CARATULAS_BLUR_MAX_RADIUS * (1f - p)
            s.renderEffect = blurEffect(radius)
        }
        CaratulasTransition.EMPUJE_IZQUIERDA -> {
            s.translationX = if (outgoing) -sign * w * p else sign * w * (1f - p)
        }
        CaratulasTransition.EMPUJE_DERECHA -> {
            s.translationX = if (outgoing) sign * w * p else -sign * w * (1f - p)
        }
        CaratulasTransition.EMPUJE_ARRIBA -> {
            s.translationY = if (outgoing) -sign * h * p else sign * h * (1f - p)
        }
        CaratulasTransition.EMPUJE_ABAJO -> {
            s.translationY = if (outgoing) sign * h * p else -sign * h * (1f - p)
        }
        CaratulasTransition.DIAPOSITIVA -> {
            s.alpha = if (outgoing) 1f - p else p
            s.translationX = if (outgoing) -sign * (w / 6f) * p else sign * (w / 3f) * (1f - p)
        }
        CaratulasTransition.DIAPOSITIVA_PARALAJE -> {
            s.alpha = if (outgoing) 1f - p else p
            // Both faces ride the same direction of travel — the arriving one the whole width,
            // the leaving one a quarter of it — the parallax; mirrored coming back.
            s.translationX = if (outgoing) sign * (w / 4f) * p else sign * w * (1f - p)
        }
        CaratulasTransition.DIAPOSITIVA_DIAGONAL -> {
            s.alpha = if (outgoing) 1f - p else p
            if (outgoing) {
                s.translationX = -sign * (w / 8f) * p
                s.translationY = -sign * (h / 8f) * p
            } else {
                s.translationX = sign * (w / 3f) * (1f - p)
                s.translationY = sign * (h / 4f) * (1f - p)
            }
        }
        CaratulasTransition.CUBO -> {
            // The cube restored (punto 4) to the roll that read cleanest — the two-door 90°
            // swing of the previous engine: the outgoing face hinges on the box's right border
            // and swings INTO its edge, the arriving one hinges on that SAME edge and swings
            // out of the depth, so both faces cross visibly at the middle of the turn (the
            // polish over the old version). The hand-off lands edge-on at the half, with a
            // hair of overlap (90.5°, not 90°) so the seam never shows a blank sliver, and a
            // face past its edge never shows its mirrored back. Mirrored coming back.
            s.cameraDistance = 64f * s.density
            if (outgoing) {
                s.transformOrigin = if (forward) CubePivotForward else CubePivotBackward
                val angle = -sign * CUBE_SWING_DEG * p
                s.rotationY = angle
                s.alpha = if (abs(angle) > 90.5f) 0f else 1f
            } else {
                s.transformOrigin = if (forward) CubePivotBackward else CubePivotForward
                val angle = sign * CUBE_SWING_DEG * (1f - p)
                s.rotationY = angle
                s.alpha = if (abs(angle) > 90.5f) 0f else 1f
            }
        }
        CaratulasTransition.VOLTEO_HORIZONTAL -> {
            // The card flip: both faces pivot at the centre and swing to the edge — the plain
            // mirror-free flip — handing over edge-on at the half; mirrored coming back.
            val angle = sign * 180f * (if (outgoing) p else 1f - p)
            s.rotationY = angle
            s.cameraDistance = 64f * s.density
            s.alpha = if (abs(angle) > 90.5f) 0f else 1f
        }
        CaratulasTransition.VOLTEO_VERTICAL -> {
            val angle = sign * 180f * (if (outgoing) p else 1f - p)
            s.rotationX = angle
            s.cameraDistance = 64f * s.density
            s.alpha = if (abs(angle) > 90.5f) 0f else 1f
        }
        CaratulasTransition.ROTACION_360 -> {
            // The full spin: the arriving cover truly turns a full circle — from edge-on through
            // flat (its mirrored back, what a spinning card really shows) and back to flat — one
            // continuous direction, never a pair of opposite spins that fight each other. The
            // leaving one quarter-turns away, fading to nothing by the spin's half.
            s.cameraDistance = 64f * s.density
            if (outgoing) {
                s.rotationY = -sign * 90f * p
                s.alpha = (1f - 2f * p).coerceIn(0f, 1f)
            } else {
                s.rotationY = sign * (90f - 450f * p)
            }
        }
        // The compuestos never route through here — they render through drawCompound.
        else -> {
            s.alpha = if (outgoing) 1f - p else p
        }
    }
}

/** One tile's own progress: each starts a little after the one before, windows overlapping. */
private fun staggered(index: Int, count: Int, p: Float): Float {
    val stagger = 0.6f
    val start = stagger * index / count
    return ((p - start) / (1f - stagger)).coerceIn(0f, 1f)
}

/**
 * Draws [drawCover] through the compuesto's animated windows, at the draw level — the one
 * geometry shared by everything that reveals on the sweep's beat. [p] already carries the
 * hand-over's easing (the tween eased it): easing it again here would SQUARE the curve — the
 * second half of every cycle crawled at a near-flat slope and read as a hitch right before the
 * loop restarted. One easing, the same in both directions, the same curve the pushed and swung
 * faces ride. [forward] plays the wipe the way it came on a backward change: the mosaic's tiles
 * in reverse order, the strips wiping the other way, the blinds mirrored, the corner reveal
 * sweeping from the opposite corner — its FULL inverse, the same quality the forward one has.
 *
 * Public because the background rides it too (v4, background-driven, rama «Transiciones de
 * carátulas 2»): the fullscreen art's blend — the «Mezcla de portada completa» — draws its
 * arriving page through THESE very windows, on the very progress and direction the cover's
 * sweep publishes, so a Corner reveal or a Mosaic wipes the background in perfect lockstep
 * with the cover — the background can never lead the wipe, lag behind it, or hard-cut at a
 * hand-off. The same seam-free ends serve both sides: at full progress the content draws
 * unclipped and at zero progress nothing draws at all.
 */
fun DrawScope.drawCompoundWindows(
    type: CaratulasTransition,
    p: Float,
    forward: Boolean,
    path: Path,
    drawCover: () -> Unit,
) {
    // The sweep's two ENDS are seam-free by construction (the Venetian-blinds fix): at full
    // progress the arriving cover draws UNCLIPPED — one whole frame, every slat, strip, tile
    // and window gone, so no clipping edge can leak a hairline of the cover underneath — and
    // at zero progress nothing draws at all, the settled cover plain on screen. The same
    // guarantee serves the retracted reveal coming home: the blinds fold away to nothing.
    if (p >= 1f) {
        drawCover()
        return
    }
    if (p <= 0f) return
    when (type) {
        CaratulasTransition.REVELADO_CIRCULAR -> {
            val r = p * size.width.coerceAtLeast(size.height)
            val oval = Rect(
                left = size.width / 2f - r,
                top = size.height / 2f - r,
                right = size.width / 2f + r,
                bottom = size.height / 2f + r,
            )
            path.rewind()
            path.addOval(oval)
            clipPath(path) { drawCover() }
        }
        CaratulasTransition.REVELADO_ESQUINA -> {
            // The corner reveal, both directions of the SAME quality (rama «Transiciones de
            // carátulas 2»): a wedge whose hypotenuse sweeps the WHOLE square — from one
            // corner, across to the far one — covering the entire cover by the sweep's end.
            // Forward it opens from the top-left; going back, from the bottom-right corner,
            // the exact mirrored sweep — neither the old half-cover wedge that ended in a
            // pop, nor a lopsided «tirón y otro tirón».
            path.rewind()
            val t = (2f * p).coerceIn(0f, 2f)
            if (forward) {
                if (t <= 1f) {
                    path.moveTo(0f, 0f)
                    path.lineTo(t * size.width, 0f)
                    path.lineTo(0f, t * size.height)
                } else {
                    path.moveTo(0f, 0f)
                    path.lineTo(size.width, 0f)
                    path.lineTo(size.width, (t - 1f) * size.height)
                    path.lineTo((t - 1f) * size.width, size.height)
                    path.lineTo(0f, size.height)
                }
            } else {
                if (t <= 1f) {
                    path.moveTo(size.width, size.height)
                    path.lineTo(size.width * (1f - t), size.height)
                    path.lineTo(size.width, size.height * (1f - t))
                } else {
                    path.moveTo(size.width, size.height)
                    path.lineTo(0f, size.height)
                    path.lineTo(0f, (2f - t) * size.height)
                    path.lineTo((2f - t) * size.width, 0f)
                    path.lineTo(size.width, 0f)
                }
            }
            path.close()
            clipPath(path) { drawCover() }
        }
        CaratulasTransition.MOSAICO -> {
            // Nine tiles in reading order, each growing from its own centre; backward plays
            // them in reverse — the wipe retraces the way it came.
            val cw = size.width / 3f
            val ch = size.height / 3f
            for (slot in 0 until 9) {
                val phase = if (forward) slot else 8 - slot
                val tp = staggered(phase, 9, p)
                if (tp <= 0f) continue
                val w = cw * tp
                val h = ch * tp
                val left = (slot % 3) * cw + (cw - w) / 2f
                val top = (slot / 3) * ch + (ch - h) / 2f
                clipRect(left, top, left + w, top + h) { drawCover() }
            }
        }
        CaratulasTransition.FRAGMENTOS -> {
            // Six vertical strips, each wiping downward, staggered; upward coming back. The
            // columns clip at pixel-snapped SHARED edges, so no sub-pixel seam can open
            // between two abutting strips.
            val cols = 6
            val cw = size.width / cols
            for (i in 0 until cols) {
                val tp = staggered(i, cols, p)
                if (tp <= 0f) continue
                val leftEdge = if (i == 0) 0f else (i * cw).roundToInt().toFloat()
                val rightEdge = if (i == cols - 1) size.width else ((i + 1) * cw).roundToInt().toFloat()
                if (forward) {
                    clipRect(leftEdge, 0f, rightEdge, size.height * tp) { drawCover() }
                } else {
                    clipRect(leftEdge, size.height * (1f - tp), rightEdge, size.height) { drawCover() }
                }
            }
        }
        CaratulasTransition.FRANJAS -> {
            // Five horizontal strips, each wiping rightward, staggered; leftward coming back.
            // The rows clip at pixel-snapped SHARED edges, the same seam-free guarantee the
            // blinds carry.
            val rows = 5
            val rh = size.height / rows
            for (i in 0 until rows) {
                val tp = staggered(i, rows, p)
                if (tp <= 0f) continue
                val top = if (i == 0) 0f else (i * rh).roundToInt().toFloat()
                val bottom = if (i == rows - 1) size.height else ((i + 1) * rh).roundToInt().toFloat()
                if (forward) {
                    clipRect(0f, top, size.width * tp, bottom) { drawCover() }
                } else {
                    clipRect(size.width * (1f - tp), top, size.width, bottom) { drawCover() }
                }
            }
        }
        CaratulasTransition.PERSIANA -> {
            // Eight blind slats, alternating the wipe's side; backward flips which slats start
            // from which side. The rows clip at PIXEL-SNAPPED SHARED edges: two abutting slats
            // clip at the very same row, so the rasteriser's conservative snap can never open
            // a gap between them — the residual hairline the settled cover used to peek
            // through near the sweep's end, forward and backward alike, is gone by
            // construction, and the sweep's own ends (above) leave no clipping behind at all.
            val rows = 8
            val rh = size.height / rows
            for (i in 0 until rows) {
                val tp = staggered(i, rows, p)
                if (tp <= 0f) continue
                val leftFirst = if (forward) i % 2 == 0 else i % 2 == 1
                val top = if (i == 0) 0f else (i * rh).roundToInt().toFloat()
                val bottom = if (i == rows - 1) size.height else ((i + 1) * rh).roundToInt().toFloat()
                // A slat at its own end spans the full width, so its arrival leaves no edge
                // on the far side either (a clip at a fractional size.width would snap
                // inward and leave a hairline column).
                val left = if (leftFirst || tp >= 1f) 0f else size.width * (1f - tp)
                val right = if (!leftFirst || tp >= 1f) size.width else size.width * tp
                clipRect(left, top, right, bottom) { drawCover() }
            }
        }
        else -> drawCover()
    }
}

/**
 * The box's own wrapper: its content is what the windows reveal. drawContent() must dispatch on
 * THIS ContentDrawScope — the clip blocks inside shadow it with their own plain DrawScope
 * receiver — so the call is captured here once, as a plain lambda, and handed down.
 */
private fun ContentDrawScope.drawCompound(
    type: CaratulasTransition,
    p: Float,
    forward: Boolean,
    path: Path,
) = drawCompoundWindows(type, p, forward, path) { drawContent() }
