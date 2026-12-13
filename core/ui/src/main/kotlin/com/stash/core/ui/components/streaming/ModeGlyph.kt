package com.stash.core.ui.components.streaming

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.stash.core.ui.ambient.rememberLiveReducedMotion
import com.stash.core.ui.components.LikeGlyphSpec
import com.stash.core.ui.theme.StashMotion

/**
 * The Online / Offline marks, drawn by hand on a 24-unit grid in the like glyph's style (owner's pick
 * "A", 2026-12-12): Online is a globe (a ring, a meridian lens and an equator, all 1.8 strokes);
 * Offline is the globe filled into a disc with a down arrow in the disc's ink. Round caps and joins.
 */
internal object ModeGlyphSpec {
    const val VIEW_BOX = 24f
    const val RING_STROKE = LikeGlyphSpec.CIRCLE_STROKE
    const val ARROW_STROKE = LikeGlyphSpec.MARK_STROKE

    /** The ring's centre line (`LikeGlyphSpec.RADIUS`); the disc is its outer edge. */
    const val RING_RADIUS = LikeGlyphSpec.RADIUS
    const val DISC_RADIUS = 10.1f

    const val LENS = "M12 2.8c-2.4 2.5-3.8 5.7-3.8 9.2s1.4 6.7 3.8 9.2c2.4-2.5 3.8-5.7 3.8-9.2S14.4 5.3 12 2.8z"
    const val EQUATOR = "M2.8 12h18.4"
    const val RING = "M21.2 12a9.2 9.2 0 1 1-18.4 0 9.2 9.2 0 1 1 18.4 0z"
    const val DISC = "M22.1 12a10.1 10.1 0 1 1-20.2 0 10.1 10.1 0 1 1 20.2 0z"

    /** The arrow is two strokes drawn in as one: shaft, then head. */
    const val ARROW_SHAFT = "M12 7.4v8.7"
    const val ARROW_HEAD = "M8.5 12.6 12 16.1l3.5-3.5"

    /** The arrow cut out of the disc, for the single-tint vector twin (even-odd). */
    const val ARROW_OUTLINE =
        "M11 7.4a1 1 0 0 1 2 0V13.686L14.793 11.893A1 1 0 0 1 16.207 13.307L12.707 16.807A1 1 0 0 1 11.293 16.807" +
            "L7.793 13.307A1 1 0 0 1 9.207 11.893L11 13.686Z"

    /** The meridian and equator turn a quarter and shrink to this as they fade (like the like glyph's plus). */
    const val LINES_TURN_DEG = 90f
    const val LINES_END_SCALE = 0.6f

    /** The picker tile's tick: `M7.8 12.3l2.9 2.9 5.5-6`, stroke 2.4. */
    const val TICK = "M7.8 12.3l2.9 2.9 5.5-6"
    const val TICK_STROKE = 2.4f
}

/**
 * Plain-vector twins of the marks for call sites that tint one colour (the picker's tiles).
 * Online is the three strokes; Offline is the disc with the arrow cut out of it.
 */
object ModeIcons {
    val Online: ImageVector by lazy {
        ImageVector.Builder(
            name = "ModeOnline",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = ModeGlyphSpec.VIEW_BOX,
            viewportHeight = ModeGlyphSpec.VIEW_BOX,
        ).apply {
            for (d in listOf(ModeGlyphSpec.RING, ModeGlyphSpec.LENS, ModeGlyphSpec.EQUATOR)) {
                addPath(
                    pathData = PathParser().parsePathString(d).toNodes(),
                    stroke = SolidColor(Color.Black),
                    strokeLineWidth = ModeGlyphSpec.RING_STROKE,
                    strokeLineCap = StrokeCap.Round,
                    strokeLineJoin = StrokeJoin.Round,
                )
            }
        }.build()
    }

    val Offline: ImageVector by lazy {
        ImageVector.Builder(
            name = "ModeOffline",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = ModeGlyphSpec.VIEW_BOX,
            viewportHeight = ModeGlyphSpec.VIEW_BOX,
        ).addPath(
            pathData = PathParser().parsePathString(ModeGlyphSpec.DISC + " " + ModeGlyphSpec.ARROW_OUTLINE).toNodes(),
            pathFillType = PathFillType.EvenOdd,
            fill = SolidColor(Color.Black),
        ).build()
    }
}

/**
 * Draws the mode mark at [size] and morphs it between the two looks.
 *
 * To Offline: the ring's colour goes to the disc's and the disc fades in (260 ms); the meridian and
 * equator fade (180 ms) as they turn 90 degrees and shrink to 0.6 (260 ms); the arrow draws in over
 * 260 ms after an 80 ms delay. Back to Online it runs the other way (arrow out in 180 ms). Nothing plays
 * when the glyph first appears, and everything snaps under "Remove animations" / Battery Saver.
 *
 * @param offline  the state to show
 * @param tint     the globe's colour while Online
 * @param disc     the disc's colour while Offline
 * @param ink      the arrow's colour on the disc
 */
@Composable
internal fun ModeGlyph(
    offline: Boolean,
    tint: Color,
    disc: Color,
    ink: Color,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val still = rememberLiveReducedMotion()
    val standard = StashMotion.EaseStandard
    fun <T> spec(ms: Int, delay: Int = 0): FiniteAnimationSpec<T> =
        if (still) snap() else tween(ms, delay, standard)
    val med = StashMotion.DUR_MED_MS
    val short = StashMotion.DUR_SHORT_MS
    val target = if (offline) 1f else 0f

    val fill by animateFloatAsState(target, spec(med), label = "modeDisc")
    val ring by animateColorAsState(if (offline) disc else tint, spec(med), label = "modeRing")
    val linesAlpha by animateFloatAsState(1f - target, spec(short, if (offline) 0 else LikeGlyphSpec.CHECK_DELAY_MS), label = "modeLinesAlpha")
    val linesTurn by animateFloatAsState(target, spec(med, if (offline) 0 else LikeGlyphSpec.CHECK_DELAY_MS), label = "modeLinesTurn")
    val arrow by animateFloatAsState(
        target,
        if (offline) spec(med, LikeGlyphSpec.CHECK_DELAY_MS) else spec(short),
        label = "modeArrow",
    )

    val lens = remember { PathParser().parsePathString(ModeGlyphSpec.LENS).toPath() }
    val equator = remember { PathParser().parsePathString(ModeGlyphSpec.EQUATOR).toPath() }
    val shaft = remember { PathParser().parsePathString(ModeGlyphSpec.ARROW_SHAFT).toPath() }
    val head = remember { PathParser().parsePathString(ModeGlyphSpec.ARROW_HEAD).toPath() }

    Canvas(modifier.size(size)) {
        val u = this.size.minDimension / ModeGlyphSpec.VIEW_BOX
        val c = Offset(ModeGlyphSpec.VIEW_BOX / 2f * u, ModeGlyphSpec.VIEW_BOX / 2f * u)

        if (fill > 0f) drawCircle(disc.copy(alpha = disc.alpha * fill), ModeGlyphSpec.DISC_RADIUS * u, c)
        drawCircle(ring, ModeGlyphSpec.RING_RADIUS * u, c, style = Stroke(ModeGlyphSpec.RING_STROKE * u))

        if (linesAlpha > 0f) {
            val col = tint.copy(alpha = tint.alpha * linesAlpha)
            val s = 1f - (1f - ModeGlyphSpec.LINES_END_SCALE) * linesTurn
            withTransform({
                rotate(ModeGlyphSpec.LINES_TURN_DEG * linesTurn, pivot = c)
                scale(s, s, pivot = c)
            }) {
                scale(u, u, pivot = Offset.Zero) {
                    val stroke = Stroke(ModeGlyphSpec.RING_STROKE, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    drawPath(lens, col, style = stroke)
                    drawPath(equator, col, style = stroke)
                }
            }
        }

        if (arrow > 0f) {
            val shown = Path()
            // Shaft then head, each trimmed by the same fraction so the two read as one stroke drawn in.
            for (part in listOf(shaft, head)) {
                val m = PathMeasure().apply { setPath(part, false) }
                m.getSegment(0f, m.length * arrow, shown, true)
            }
            scale(u, u, pivot = Offset.Zero) {
                drawPath(
                    shown,
                    ink,
                    style = Stroke(ModeGlyphSpec.ARROW_STROKE, cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
    }
}
