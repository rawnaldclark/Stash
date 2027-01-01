package com.stash.core.ui.covers

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.layer.GraphicsLayer
import com.stash.core.model.CoverTransition
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** How long one cover takes to give way to the next. */
const val COVER_SWAP_MS = 1_000

/** Slow at both ends and the same read backwards, so an animation turned round halfway goes on from where it is. */
val CoverSwapEasing: Easing = CubicBezierEasing(0.45f, 0f, 0.55f, 1f)

/** The turns' virtual camera, in multiples of the density. */
private const val CAMERA_DISTANCE = 16f

/** The blur at its strongest, of the cover's width. */
private const val BLUR = 0.05f

/** Past this a face is edge-on: nothing of it to draw, or its mirrored back. */
private const val EDGE_ON = 89.9f

/**
 * One of a swap's two covers at a moment: where it is, how it is turned. Moves are in the cover's own widths and heights,
 * [blur] from none to the strongest.
 */
data class CoverFace(
    val alpha: Float = 1f,
    val scale: Float = 1f,
    val x: Float = 0f,
    val y: Float = 0f,
    val turnX: Float = 0f,
    val turnY: Float = 0f,
    val pivotX: Float = 0.5f,
    val blur: Float = 0f,
) {
    companion object {
        /** In its place, whole: as a cover stands when nothing moves. */
        val Still = CoverFace()
        private val Hidden = CoverFace(alpha = 0f)

        /**
         * The lower and the upper cover, [q] of the way from the lower one (0) to the upper one (1). Going on to the next
         * song the new cover is the upper one; going back it is the lower one and [q] runs down to 0: the same animation,
         * read backwards.
         */
        fun pair(type: CoverTransition, q: Float): Pair<CoverFace, CoverFace> {
            val p = q.coerceIn(0f, 1f)
            val left = 1f - p
            return when (type) {
                // The lower one stays whole under the one fading in: both half clear would let the page behind through.
                CoverTransition.FADE -> Still to CoverFace(alpha = p)
                CoverTransition.FADE_ZOOM -> Still to CoverFace(alpha = p, scale = 1f + 0.18f * left)
                CoverTransition.FADE_BLUR -> CoverFace(blur = p) to CoverFace(alpha = p, blur = left)

                CoverTransition.PUSH_SIDEWAYS -> CoverFace(x = -p) to CoverFace(x = left)
                CoverTransition.PUSH_UP -> CoverFace(y = -p) to CoverFace(y = left)
                CoverTransition.SLIDE -> Still to CoverFace(x = left)
                CoverTransition.SLIDE_PARALLAX -> CoverFace(x = -p / 3f) to CoverFace(x = left)
                CoverTransition.SLIDE_DIAGONAL -> Still to CoverFace(x = left, y = left)

                // Two sides of one block: they meet at the edge that crosses the cover.
                CoverTransition.CUBE ->
                    turned(CoverFace(x = -p, turnY = -90f * p, pivotX = 1f)) to
                        turned(CoverFace(x = left, turnY = 90f * left, pivotX = 0f))
                CoverTransition.FLIP_SIDEWAYS -> card(180f * p) { CoverFace(turnY = -it) }
                CoverTransition.FLIP_UP -> card(180f * p) { CoverFace(turnX = it) }
                CoverTransition.SPIN -> card(540f * p) { CoverFace(turnY = -it) }

                // The upper one shows through windows that open ([coverWindows]).
                CoverTransition.MOSAIC, CoverTransition.COLUMNS, CoverTransition.STRIPS,
                CoverTransition.BLINDS, CoverTransition.CIRCLE, CoverTransition.CORNER,
                -> Still to Still
            }
        }

        /** A card turned by [angle] with a cover on each side, always the same way round: the side facing away isn't drawn. */
        private fun card(angle: Float, turn: (Float) -> CoverFace): Pair<CoverFace, CoverFace> =
            turned(turn(halfTurns(angle))) to turned(turn(halfTurns(angle - 180f)))

        /** [angle] between -180 and 180. */
        private fun halfTurns(angle: Float): Float = ((angle + 180f).mod(360f)) - 180f

        private fun turned(face: CoverFace) = if (max(abs(face.turnX), abs(face.turnY)) >= EDGE_ON) Hidden else face
    }
}

/** Whether the covers turn in depth: each then carries its own corners, where the others move behind one window. */
internal val CoverTransition.turns: Boolean get() = family == CoverTransition.Family.TURNS

/** [face] on a composable's layer. */
fun GraphicsLayerScope.show(face: CoverFace) {
    alpha = face.alpha
    scaleX = face.scale
    scaleY = face.scale
    translationX = face.x * size.width
    translationY = face.y * size.height
    rotationX = face.turnX
    rotationY = face.turnY
    transformOrigin = TransformOrigin(face.pivotX, 0.5f)
    cameraDistance = CAMERA_DISTANCE * density
    renderEffect = blurOf(face, size.width)
}

/** [face] on a recorded layer [size] large (full art, which draws its pages by hand). */
fun GraphicsLayer.show(face: CoverFace, size: Size, density: Float) {
    alpha = face.alpha
    scaleX = face.scale
    scaleY = face.scale
    translationX = face.x * size.width
    translationY = face.y * size.height
    rotationX = face.turnX
    rotationY = face.turnY
    pivotOffset = Offset(face.pivotX * size.width, size.height / 2f)
    cameraDistance = CAMERA_DISTANCE * density
    renderEffect = blurOf(face, size.width)
}

// Android blurs from 12 on; before, FADE_BLUR is a plain fade.
private fun blurOf(face: CoverFace, width: Float): BlurEffect? {
    val radius = face.blur * BLUR * width
    return if (radius < 0.5f) null else BlurEffect(radius, radius, TileMode.Clamp)
}

/**
 * Draws the upper cover ([draw]) through the pattern's windows, [q] open: nothing at 0, all of it and no windows at 1. The
 * animations without windows draw it whole. The cover's top left is the origin, [area] its size.
 */
fun DrawScope.drawThroughWindows(type: CoverTransition, q: Float, path: Path, area: Size = size, draw: DrawScope.() -> Unit) {
    if (type.family != CoverTransition.Family.PATTERNS || q >= 1f) return draw()
    if (q <= 0f) return
    path.rewind()
    coverWindows(type, q, area, path)
    clipPath(path) { draw() }
}

/** The windows of a pattern [q] open on a cover of [size], added to [path]. Neighbours share whole-pixel edges: no seams. */
internal fun coverWindows(type: CoverTransition, q: Float, size: Size, path: Path) {
    val w = size.width
    val h = size.height
    when (type) {
        CoverTransition.MOSAIC -> for (i in 0 until MOSAIC * MOSAIC) {
            val open = staggered(i, MOSAIC * MOSAIC, q)
            if (open <= 0f) continue
            val cell = Rect(edge(i % MOSAIC, MOSAIC, w), edge(i / MOSAIC, MOSAIC, h), edge(i % MOSAIC + 1, MOSAIC, w), edge(i / MOSAIC + 1, MOSAIC, h))
            val inX = cell.width * (1f - open) / 2f
            val inY = cell.height * (1f - open) / 2f
            path.addRect(Rect(cell.left + inX, cell.top + inY, cell.right - inX, cell.bottom - inY))
        }
        CoverTransition.COLUMNS -> for (i in 0 until COLUMNS) {
            path.addOpen(edge(i, COLUMNS, w), 0f, edge(i + 1, COLUMNS, w), h * staggered(i, COLUMNS, q))
        }
        CoverTransition.STRIPS -> for (i in 0 until STRIPS) {
            path.addOpen(0f, edge(i, STRIPS, h), w * staggered(i, STRIPS, q), edge(i + 1, STRIPS, h))
        }
        // Every slat opens downward from its own top edge, all together.
        CoverTransition.BLINDS -> for (i in 0 until BLINDS) {
            val top = edge(i, BLINDS, h)
            path.addOpen(0f, top, w, top + (edge(i + 1, BLINDS, h) - top) * q)
        }
        CoverTransition.CIRCLE -> path.addOval(Rect(Offset(w / 2f, h / 2f), q * Offset(w, h).getDistance() / 2f))
        // A diagonal edge that crosses from the top left to the bottom right.
        CoverTransition.CORNER -> {
            val reach = 2f * q
            path.moveTo(0f, 0f)
            path.lineTo(w * reach, 0f)
            path.lineTo(0f, h * reach)
            path.close()
        }
        else -> path.addRect(Rect(Offset.Zero, size))
    }
}

private const val MOSAIC = 4
private const val COLUMNS = 6
private const val STRIPS = 5
private const val BLINDS = 8

/** The share of the animation the last window waits for. */
private const val STAGGER = 0.55f

private fun Path.addOpen(left: Float, top: Float, right: Float, bottom: Float) {
    if (right > left && bottom > top) addRect(Rect(left, top, right, bottom))
}

private fun edge(i: Int, count: Int, length: Float): Float = if (i == count) length else (length * i / count).roundToInt().toFloat()

/** How far window [i] of [count] is open: each starts a little after the one before, the last ends with the animation. */
private fun staggered(i: Int, count: Int, q: Float): Float {
    val start = STAGGER * i / (count - 1)
    return ((q - start) / (1f - STAGGER)).coerceIn(0f, 1f)
}

/**
 * Whether going from place [from] in the queue to [to] is going on, not back. The first place is going on from anywhere
 * but the second: a queue starting over, or another one.
 */
fun goesOn(from: Int?, to: Int): Boolean = from == null || to >= from || (to == 0 && from > 1)
