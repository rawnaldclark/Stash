package com.stash.core.ui.caratulas

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import kotlin.math.abs
import kotlinx.coroutines.delay

/**
 * The one reusable cover-transition component: when [target] changes — the next song's cover —
 * the new content replaces the old over [durationMs] with the selected [transition]'s effect,
 * played forward or mirrored by the direction the song change went ([CaratulasDirection]). One
 * global transition for every surface that calls this; there is no per-surface choice.
 *
 * The whole hand-over runs on ONE explicit progress `Animatable` — no `AnimatedContent` and its
 * per-child transition state anywhere — so a rapid burst of skips never
 * leaves a face half-guessed at its start value: on interruption the current hand-over lands
 * first, and the next restarts from a clean, flat state.
 *
 * The duration is always passed in by the caller (already resolved to the animation's own time —
 * two thirds of the crossfade's, or the 2 s default without it — by
 * `com.stash.core.data.prefs.CaratulasTransitionSync`); nothing here stores or fetches it. With
 * [active] false the content swaps at once, without animation. Everything is Compose animation on
 * the device: no network, nothing remote, no bitmaps leave this box.
 *
 * The EARLY hand-over ([earlyTarget], the crossfade sync, punto 1): while an audio crossfade's
 * blend is running, the caller offers the arriving song's cover BEFORE the player's metadata
 * swaps, and the box treats it as the real target — the transition then starts inside the
 * outgoing track's last seconds and its midpoint lands on the blend's own midpoint, instead of
 * firing late, after the outgoing song's time had already run out. When the metadata catches up
 * with the same key, the hand-over simply finishes: nothing restarts, and a burst of skips or a
 * manual Next/Prev collapses the same way — one animation, never a duplicate or a misaligned one.
 *
 * Rapid skips are handled before the swap even starts:
 *  - a *debounce* ([CARATULAS_DEBOUNCE_MS]) holds a burst of song changes for a quiet window,
 *    so the hand-over plays ONCE — from the cover on screen to the last-chosen song — instead of
 *    restarting mid-flight on every tap;
 *  - [CaratulasSwapMemory] keeps a fixed-size, in-memory-only history of the recent covers (and
 *    the direction their hand-overs ran): nothing accumulates without bound, and nothing touches
 *    the permanent storage with these frequent changes.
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
 * composables. Every family mirrors its geometry when the song change went backward, and a
 * pair block (punto 2) plays the member its direction chose, its own forward variant. One
 * easing curve, applied ONCE (by the progress tween) in both directions — the compuestos no
 * longer ease the eased value again, which stalled the second half of every loop.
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
    earlyTarget: Any? = null,
    content: @Composable (Any?) -> Unit,
) {
    // The effective key this box hands over to: the caller's early offer during a running blend,
    // else the metadata's own. Every state below keys off this one value.
    val effectiveTarget = earlyTarget ?: target
    if (!active || durationMs <= 0L) {
        Box(modifier) { content(effectiveTarget) }
        return
    }

    // The debounce: a quiet window of CARATULAS_DEBOUNCE_MS after the last song change. Each new
    // key restarts the wait (the LaunchedEffect relaunches), so a burst of skips collapses into
    // ONE hand-over — no mid-flight restarts, no flicker between half-landed faces.
    var debounced by remember { mutableStateOf(effectiveTarget) }
    LaunchedEffect(effectiveTarget) {
        if (effectiveTarget != debounced) {
            delay(CARATULAS_DEBOUNCE_MS)
            debounced = effectiveTarget
        }
    }

    val memory = remember { CaratulasSwapMemory() }
    var settled by remember { mutableStateOf(effectiveTarget) }
    var arriving by remember { mutableStateOf<Any?>(null) }
    var forward by remember { mutableStateOf(true) }
    // The queue position: the caller's own when it passes one, the app-root Local otherwise,
    // kept live so the effect always reads the latest one.
    val liveIndex by rememberUpdatedState(queueIndex ?: LocalCaratulasQueueIndex.current)
    var lastStep by remember { mutableStateOf<Int?>(liveIndex) }
    val progress = remember { Animatable(0f) }
    val path = remember { Path() }

    LaunchedEffect(debounced, durationMs, transition) {
        // The value this effect's hand-over runs for, captured first: when a faster song
        // interrupts mid-swap, the cancelled effect's finally still lands ITS key, not the
        // newer one — the interrupted face settles, then the next hand-over restarts clean.
        val to = debounced
        if (to == settled) return@LaunchedEffect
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
        progress.snapTo(0f)
        try {
            progress.animateTo(1f, tween(durationMs.toInt().coerceIn(1, 12_000), easing = FastOutSlowInEasing))
        } finally {
            settled = to
            arriving = null
            progress.snapTo(0f)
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
 */
private fun faceGeometry(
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
 * Draws the content through the compuesto's animated windows, at the draw level. [p] already
 * carries the hand-over's easing (the tween eased it): easing it again here would SQUARE the
 * curve — the second half of every cycle crawled at a near-flat slope and read as a hitch right
 * before the loop restarted. One easing, the same in both directions, the same curve the pushed
 * and swung faces ride. [forward] plays the wipe the way it came on a backward change: the
 * mosaic's tiles in reverse order, the strips wiping the other way, the blinds mirrored, the
 * corner reveal opening from the opposite corner.
 */
private fun ContentDrawScope.drawCompound(
    type: CaratulasTransition,
    p: Float,
    forward: Boolean,
    path: Path,
) {
    // drawContent() must dispatch on THIS ContentDrawScope: the clip blocks below shadow it
    // with their own plain DrawScope receiver, so the call is captured here once and the
    // blocks invoke the capture instead.
    val drawCover = { drawContent() }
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
            path.rewind()
            if (forward) {
                path.moveTo(0f, 0f)
                path.lineTo(p * size.width, 0f)
                path.lineTo(0f, p * size.height)
            } else {
                // Coming back, the reveal opens from the opposite corner.
                path.moveTo(size.width, size.height)
                path.lineTo(size.width * (1f - p), size.height)
                path.lineTo(size.width, size.height * (1f - p))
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
            // Six vertical strips, each wiping downward, staggered; upward coming back.
            val cw = size.width / 6f
            for (i in 0 until 6) {
                val tp = staggered(i, 6, p)
                if (tp <= 0f) continue
                if (forward) {
                    clipRect(i * cw, 0f, (i + 1) * cw, size.height * tp) { drawCover() }
                } else {
                    clipRect(i * cw, size.height * (1f - tp), (i + 1) * cw, size.height) { drawCover() }
                }
            }
        }
        CaratulasTransition.FRANJAS -> {
            // Five horizontal strips, each wiping rightward, staggered; leftward coming back.
            val rh = size.height / 5f
            for (i in 0 until 5) {
                val tp = staggered(i, 5, p)
                if (tp <= 0f) continue
                if (forward) {
                    clipRect(0f, i * rh, size.width * tp, (i + 1) * rh) { drawCover() }
                } else {
                    clipRect(size.width * (1f - tp), i * rh, size.width, (i + 1) * rh) { drawCover() }
                }
            }
        }
        CaratulasTransition.PERSIANA -> {
            // Eight blind slats, alternating the wipe's side; backward flips which slats start
            // from which side.
            val rh = size.height / 8f
            for (i in 0 until 8) {
                val tp = staggered(i, 8, p)
                if (tp <= 0f) continue
                val leftFirst = if (forward) i % 2 == 0 else i % 2 == 1
                val left = if (leftFirst) 0f else size.width * (1f - tp)
                val right = if (leftFirst) size.width * tp else size.width
                clipRect(left, i * rh, right, (i + 1) * rh) { drawCover() }
            }
        }
        else -> drawContent()
    }
}
