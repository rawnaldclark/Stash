package com.stash.core.ui.icons

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Stash's radio glyph, "Signal": a solid dot (the seed a station grows from) with two open arcs on
 * each side, mirrored, the signal going out both ways: "((.))", the broadcast mark YouTube Music uses
 * for Start radio (Material's "sensors"). It replaces the old one-sided mark on every Start radio
 * entry point. Drawn on the tab icons' grid (24 units, 1.5 stroke, round caps), so it sits with them.
 *
 *  - [Icon]: the still glyph, for menu rows and anywhere an [ImageVector] is wanted.
 *  - [RadioSignalGlyph]: the drawn one. Still in the caller's ink when no station is on; in the album
 *    accent while one is. It never pulses.
 */
object RadioSignal {

    /** The still glyph (black; tint it like any icon). */
    val Icon: ImageVector by lazy {
        ImageVector.Builder(
            name = "Stash.RadioSignal",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = GRID,
            viewportHeight = GRID,
        ).apply {
            addPath(pathData = addPathNodes(DOT_PATH), fill = SolidColor(Color.Black))
            ARC_PATHS.forEach { d ->
                addPath(
                    pathData = addPathNodes(d),
                    stroke = SolidColor(Color.Black),
                    strokeLineWidth = STROKE,
                    strokeLineCap = StrokeCap.Round,
                    strokeLineJoin = StrokeJoin.Round,
                )
            }
        }.build()
    }

    // The geometry, in grid units. The arcs are centred on the dot and open ±45° to its left and
    // right; the dot sits at the centre of the 24-unit box (x 3.9..20.1 with the stroke).
    internal const val GRID = 24f
    internal const val STROKE = 1.5f
    internal const val DOT_X = 12f
    internal const val DOT_Y = 12f
    internal const val DOT_R = 2.25f
    internal val ARC_RADII = floatArrayOf(5.25f, 9f)
    internal const val ARC_HALF_SWEEP = 45f

    private const val DOT_PATH = "M12,12m-2.25,0a2.25,2.25 0 1,0 4.5,0a2.25,2.25 0 1,0 -4.5,0"

    // cos 45° x r from the dot: r 5.25 → 3.712, r 9 → 6.364. Right arcs sweep clockwise, left
    // arcs counter-clockwise, so the two sides mirror.
    private val ARC_PATHS = listOf(
        "M15.712,8.288A5.25,5.25 0 0,1 15.712,15.712",
        "M8.288,8.288A5.25,5.25 0 0,0 8.288,15.712",
        "M18.364,5.636A9,9 0 0,1 18.364,18.364",
        "M5.636,5.636A9,9 0 0,0 5.636,18.364",
    )
}

/**
 * How the Signal glyph shows a radio. Pure; see RadioGlyphStateTest. The glyph never animates: a
 * station on air is still, in the album accent (the radar sweep around it is the tuning signal).
 */
enum class RadioGlyphState {
    /** No station: still, in the caller's ink. */
    OFF,

    /** A station is on air (playing or paused) or is still tuning: still, in the album accent. */
    ON,
    ;

    /** Wears the album accent. */
    val tinted: Boolean get() = this != OFF

    companion object {
        /**
         * @param onAir a station is on air (PlayerRepository.radioSeedLabel != null).
         * @param tuning a station is being built (the radar sweep spins around the glyph meanwhile).
         */
        fun of(onAir: Boolean, tuning: Boolean): RadioGlyphState = if (onAir || tuning) ON else OFF
    }
}

/**
 * The Signal glyph, [size] square. [tint] is the colour to draw in: the caller's ink for
 * [RadioGlyphState.OFF], the album accent otherwise (see [RadioGlyphState.tinted]); callers that
 * already animate their icon tint pass that.
 */
@Composable
fun RadioSignalGlyph(
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    contentDescription: String? = null,
) {
    val described = if (contentDescription != null) {
        modifier.semantics { this.contentDescription = contentDescription }
    } else {
        modifier
    }
    Canvas(described.size(size)) { drawSignal(tint) }
}

/** Draws the glyph scaled to the canvas: the dot and two mirrored arcs on each side. */
private fun DrawScope.drawSignal(tint: Color) {
    val unit = size.minDimension / RadioSignal.GRID
    val center = Offset(RadioSignal.DOT_X * unit, RadioSignal.DOT_Y * unit)
    val stroke = RadioSignal.STROKE * unit
    drawCircle(color = tint, radius = RadioSignal.DOT_R * unit, center = center)
    RadioSignal.ARC_RADII.forEach { r ->
        val radius = r * unit
        val topLeft = Offset(center.x - radius, center.y - radius)
        val arcSize = Size(radius * 2, radius * 2)
        // Right side opens around 0, left side around 180 degrees.
        listOf(-RadioSignal.ARC_HALF_SWEEP, 180f - RadioSignal.ARC_HALF_SWEEP).forEach { start ->
            drawArc(
                color = tint,
                startAngle = start,
                sweepAngle = RadioSignal.ARC_HALF_SWEEP * 2,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
        }
    }
}
