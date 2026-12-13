package com.stash.core.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.stash.core.ui.ambient.rememberLiveReducedMotion
import com.stash.core.ui.theme.StashMotion

/**
 * The like glyph, copied from the desktop app's LikeButton.svelte (the owner's pick, 2026-12-09):
 * a plus inside a circle outline; liked, the circle fills with the accent and the plus turns into
 * a check. All numbers below are the desktop's, in its 24-unit view box.
 */
internal object LikeGlyphSpec {
    const val VIEW_BOX = 24f
    const val CENTER = 12f
    const val RADIUS = 9.2f
    const val CIRCLE_STROKE = 1.8f
    const val MARK_STROKE = 2f

    /** `.lk-k { stroke-dasharray: 14 }`: the check is drawn in by growing this much of its length. */
    const val CHECK_DASH = 14f

    /** Plus arms: `M12 7.6v8.8M7.6 12h8.8`. */
    const val PLUS_NEAR = 7.6f
    const val PLUS_FAR = 16.4f

    /** The check: `M7.8 12.3l2.9 2.9 5.5-6`. */
    val CHECK_POINTS = listOf(7.8f to 12.3f, 10.7f to 15.2f, 16.2f to 9.2f)

    /** The plus turns a quarter as it fades (`rotate(90deg)`). */
    const val PLUS_TURN_DEG = 90f

    /** Check delay when liking (`transition: ... 80ms`). */
    const val CHECK_DELAY_MS = 80

    // The vector forms (notification icon, icon-only call sites): rings and the check as filled shapes,
    // so "liked" can cut the check out of the disc. Radii are the stroke's outer and inner edges.
    private const val OUTER = "M22.1,12 a10.1,10.1 0 1,1 -20.2,0 a10.1,10.1 0 1,1 20.2,0 z"
    private const val INNER = "M20.3,12 a8.3,8.3 0 1,1 -16.6,0 a8.3,8.3 0 1,1 16.6,0 z"
    const val PLUS_PATH =
        "M11,7.6 h2 v3.4 h3.4 v2 h-3.4 v3.4 h-2 v-3.4 h-3.4 v-2 h3.4 z"
    const val CHECK_PATH =
        "M7.093,13.007 L10.732,16.646 L16.937,9.876 L15.463,8.524 L10.668,13.754 L8.507,11.593 Z"
    /** The desktop's `check` icon (icons.ts), a bare check on a 24-unit box. */
    const val TILE_CHECK_PATH =
        "M9 16.17 5.53 12.7a.996.996 0 1 0-1.41 1.41l4.18 4.18c.39.39 1.02.39 1.41 0L20.29 7.71a.996.996 0 1 0-1.41-1.41L9 16.17z"
    const val ADD_PATH = "$OUTER $INNER $PLUS_PATH"
    const val ADDED_PATH = "$OUTER $CHECK_PATH"
}

/**
 * Which way the glyph moves, decided once per toggle. Pure so the rule "animate on a toggle, snap on
 * first draw / a rebind / reduced motion" can be tested without a device.
 */
internal fun likeGlyphShouldAnimate(reducedMotion: Boolean): Boolean = !reducedMotion

/**
 * The plus's two arms as line segments (x0, y0, x1, y1) in pixels for a [unit] pixels per view-box
 * unit (`M12 7.6v8.8M7.6 12h8.8`). The glyph strokes them as ONE path: stroked as two translucent
 * lines the crossing was composited twice and showed as a brighter square in the middle.
 */
internal fun plusArms(unit: Float): List<FloatArray> {
    val a = LikeGlyphSpec.PLUS_NEAR * unit
    val b = LikeGlyphSpec.PLUS_FAR * unit
    val c = LikeGlyphSpec.CENTER * unit
    return listOf(floatArrayOf(c, a, c, b), floatArrayOf(a, c, b, c))
}

/** How much of the check (0..1 of its own length) is drawn at [progress] (0..1 of the dash). */
internal fun checkVisibleFraction(progress: Float, checkLength: Float): Float {
    if (checkLength <= 0f) return 0f
    return (progress.coerceIn(0f, 1f) * LikeGlyphSpec.CHECK_DASH / checkLength).coerceIn(0f, 1f)
}

/** The plain-vector twins of the glyph, for call sites that need an [ImageVector] (they tint it as one colour). */
object LikeIcons {
    /** Plus in a circle outline: "Like". */
    val Add: ImageVector by lazy { build("LikeAdd", LikeGlyphSpec.ADD_PATH) }

    /** Filled circle with the check cut out: "Liked". */
    val Added: ImageVector by lazy { build("LikeAdded", LikeGlyphSpec.ADDED_PATH) }

    /** A plain check (the desktop's Liked Songs tile icon): the Liked Songs collection's emblem, in place of a heart. */
    val Check: ImageVector by lazy { build("LikeCheck", LikeGlyphSpec.TILE_CHECK_PATH) }

    private fun build(name: String, pathData: String): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = LikeGlyphSpec.VIEW_BOX,
            viewportHeight = LikeGlyphSpec.VIEW_BOX,
        ).addPath(
            pathData = PathParser().parsePathString(pathData).toNodes(),
            pathFillType = PathFillType.EvenOdd,
            fill = SolidColor(Color.Black),
        ).build()
}

/**
 * Draws the like glyph at [size] and animates it between its two looks.
 *
 * Nothing plays when the glyph first appears, whatever its state, and nothing plays when [identity]
 * changes (a recycled row now showing another song, or the playing song changing): the state is
 * keyed on [identity], so each new identity starts at rest. Only a change of [liked] under the same
 * identity animates. Under "Remove animations" / Battery Saver it snaps.
 *
 * @param liked      the state to show
 * @param tint       outline and plus colour while not liked
 * @param likedTint  the disc colour (and outline) while liked
 * @param likedInk   the check's colour on the disc
 * @param identity   what the glyph is showing (a track id); a new value resets without animating
 */
@Composable
internal fun LikeGlyph(
    liked: Boolean,
    tint: Color,
    likedTint: Color,
    likedInk: Color,
    size: Dp,
    modifier: Modifier = Modifier,
    identity: Any? = null,
) {
    val still = rememberLiveReducedMotion()
    key(identity) {
        val standard = StashMotion.EaseStandard
        fun <T> spec(ms: Int, delay: Int = 0): FiniteAnimationSpec<T> =
            if (likeGlyphShouldAnimate(still)) tween<T>(ms, delay, standard) else snap()
        val med = StashMotion.DUR_MED_MS
        val short = StashMotion.DUR_SHORT_MS
        val target = if (liked) 1f else 0f

        // `.lk-c`: fill and stroke over --dur-med.
        val fill by animateFloatAsState(target, spec(med), label = "likeFill")
        val outline by animateColorAsState(if (liked) likedTint else tint, spec(med), label = "likeOutline")
        // `.lk-p`: fades over --dur-short, turns over --dur-med.
        val plusAlpha by animateFloatAsState(1f - target, spec(short), label = "likePlusAlpha")
        val plusTurn by animateFloatAsState(target, spec(med), label = "likePlusTurn")
        // `.lk-k`: drawn in over --dur-med after 80ms; drawn back out over --dur-short.
        val check by animateFloatAsState(
            target,
            if (liked) spec(med, LikeGlyphSpec.CHECK_DELAY_MS) else spec(short),
            label = "likeCheck",
        )

        Canvas(modifier.size(size)) {
            val u = this.size.minDimension / LikeGlyphSpec.VIEW_BOX
            val c = Offset(LikeGlyphSpec.CENTER * u, LikeGlyphSpec.CENTER * u)
            val round = { w: Float -> Stroke(w * u, cap = StrokeCap.Round, join = StrokeJoin.Round) }

            if (fill > 0f) drawCircle(likedTint.copy(alpha = likedTint.alpha * fill), LikeGlyphSpec.RADIUS * u, c)
            drawCircle(outline, LikeGlyphSpec.RADIUS * u, c, style = Stroke(LikeGlyphSpec.CIRCLE_STROKE * u))

            if (plusAlpha > 0f) {
                rotate(LikeGlyphSpec.PLUS_TURN_DEG * plusTurn, pivot = c) {
                    val col = outline.copy(alpha = outline.alpha * plusAlpha)
                    // One path, stroked once: no double-blended crossing at the centre.
                    val plus = Path().apply {
                        plusArms(u).forEach { (x0, y0, x1, y1) ->
                            moveTo(x0, y0)
                            lineTo(x1, y1)
                        }
                    }
                    drawPath(plus, col, style = round(LikeGlyphSpec.MARK_STROKE))
                }
            }

            if (check > 0f) {
                val full = Path().apply {
                    val p = LikeGlyphSpec.CHECK_POINTS
                    moveTo(p[0].first * u, p[0].second * u)
                    lineTo(p[1].first * u, p[1].second * u)
                    lineTo(p[2].first * u, p[2].second * u)
                }
                val m = PathMeasure().apply { setPath(full, false) }
                val shown = Path()
                // The dash is in the 24-unit view box; the measured path is in pixels.
                m.getSegment(0f, m.length * checkVisibleFraction(check, m.length / u), shown, true)
                drawPath(shown, likedInk, style = round(LikeGlyphSpec.MARK_STROKE))
            }
        }
    }
}
