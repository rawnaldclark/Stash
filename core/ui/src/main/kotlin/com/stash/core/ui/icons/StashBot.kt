package com.stash.core.ui.icons

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.stash.core.ui.ambient.Ground
import com.stash.core.ui.ambient.LocalThemeAccent
import com.stash.core.ui.ambient.rememberLoopsStill
import com.stash.core.ui.ambient.roles
import com.stash.core.ui.ambient.rememberReducedMotion
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

/**
 * Stash Bot: a small, round alien on big white headphones, in the colour of the album playing (see [BotColors.forAccent]).
 *  - [Glyph]: one colour with the eyes cut out, for menus, rows and kickers (16 to 24 dp). Tint it like any icon.
 *  - [StashBotFace]: the drawn face. The small form below 52 dp (band, cups, big eyes; a sparkle and blush from 20 dp,
 *    the ω mouth from 28 dp), the large form from 52 dp (cushions, three sparkles an eye, blush, the notes).
 * All paths are absolute M/L/C/Q/Z: the small form and the glyph on a 24 grid, the large form on a 120 grid.
 */
object StashBot {
    /** The glyph (black; tint it). Opaque paths may overlap: Icon tints the whole cached layer once. */
    val Glyph: ImageVector by lazy {
        ImageVector.Builder(name = "Stash.Bot", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).apply {
            addPath(pathData = addPathNodes(GLYPH_HEAD_EYES), pathFillType = PathFillType.EvenOdd, fill = SolidColor(Color.Black))
            addPath(pathData = addPathNodes(GLYPH_BAND), stroke = SolidColor(Color.Black), strokeLineWidth = 1.5f, strokeLineCap = StrokeCap.Round)
            (GLYPH_CUPS + GLYPH_TIPS).forEach { addPath(pathData = addPathNodes(it), fill = SolidColor(Color.Black)) }
            S_STALKS.forEach { addPath(pathData = addPathNodes(it), stroke = SolidColor(Color.Black), strokeLineWidth = 1.15f, strokeLineCap = StrokeCap.Round) }
        }.build()
    }

    private const val GLYPH_HEAD_EYES = "M12 6.4C17.4 6.4 20.6 9.4 20.6 13.4C20.6 17.4 17.2 20.4 12 20.4C6.8 20.4 3.4 17.4 3.4 13.4C3.4 9.4 6.6 6.4 12 6.4ZM5.33 13.76C5.61 12.04 7.06 10.85 8.59 11.09C10.12 11.33 11.14 12.92 10.87 14.64C10.59 16.36 9.14 17.55 7.61 17.31C6.08 17.07 5.06 15.48 5.33 13.76ZM13.13 14.64C12.86 12.92 13.88 11.33 15.41 11.09C16.94 10.85 18.39 12.04 18.67 13.76C18.94 15.48 17.92 17.07 16.39 17.31C14.86 17.55 13.41 16.36 13.13 14.64Z"
    private const val GLYPH_BAND = "M2.5 13C2.5 7.3 6.7 3.75 12 3.75C17.3 3.75 21.5 7.3 21.5 13"
    private val GLYPH_CUPS = listOf(
        "M0.5 14.3C0.5 12.42 1.71 10.9 3.2 10.9C4.69 10.9 5.9 12.42 5.9 14.3C5.9 16.18 4.69 17.7 3.2 17.7C1.71 17.7 0.5 16.18 0.5 14.3Z",
        "M18.1 14.3C18.1 12.42 19.31 10.9 20.8 10.9C22.29 10.9 23.5 12.42 23.5 14.3C23.5 16.18 22.29 17.7 20.8 17.7C19.31 17.7 18.1 16.18 18.1 14.3Z",
    )
    private val GLYPH_TIPS = listOf(
        "M7.65 2.3C7.65 1.44 8.34 0.75 9.2 0.75C10.06 0.75 10.75 1.44 10.75 2.3C10.75 3.16 10.06 3.85 9.2 3.85C8.34 3.85 7.65 3.16 7.65 2.3Z",
        "M13.25 2.3C13.25 1.44 13.94 0.75 14.8 0.75C15.66 0.75 16.35 1.44 16.35 2.3C16.35 3.16 15.66 3.85 14.8 3.85C13.94 3.85 13.25 3.16 13.25 2.3Z",
    )

    // ── Small form (24) ──
    internal const val S_HEAD = "M12 6.4C17.4 6.4 20.6 9.4 20.6 13.4C20.6 17.4 17.2 20.4 12 20.4C6.8 20.4 3.4 17.4 3.4 13.4C3.4 9.4 6.6 6.4 12 6.4Z"
    internal const val S_BAND = "M2.9 13.6C2.6 7.6 6.7 4.2 12 4.2C17.3 4.2 21.4 7.6 21.1 13.6"
    internal val S_STALKS = listOf(
        "M10.3 6.7L9.4 3.4",
        "M13.7 6.7L14.6 3.4",
    )
    internal val S_TIPS = listOf(
        "M7.65 2.5C7.65 1.64 8.34 0.95 9.2 0.95C10.06 0.95 10.75 1.64 10.75 2.5C10.75 3.36 10.06 4.05 9.2 4.05C8.34 4.05 7.65 3.36 7.65 2.5Z",
        "M13.25 2.5C13.25 1.64 13.94 0.95 14.8 0.95C15.66 0.95 16.35 1.64 16.35 2.5C16.35 3.36 15.66 4.05 14.8 4.05C13.94 4.05 13.25 3.36 13.25 2.5Z",
    )
    internal val S_CUPS = listOf(
        "M0.65 14.2C0.65 12.29 1.88 10.75 3.4 10.75C4.92 10.75 6.15 12.29 6.15 14.2C6.15 16.11 4.92 17.65 3.4 17.65C1.88 17.65 0.65 16.11 0.65 14.2Z",
        "M17.85 14.2C17.85 12.29 19.08 10.75 20.6 10.75C22.12 10.75 23.35 12.29 23.35 14.2C23.35 16.11 22.12 17.65 20.6 17.65C19.08 17.65 17.85 16.11 17.85 14.2Z",
    )
    internal val S_EYES = listOf(
        "M5.38 13.87C5.65 12.18 7.08 11 8.58 11.24C10.09 11.48 11.08 13.04 10.82 14.73C10.55 16.42 9.12 17.6 7.62 17.36C6.11 17.12 5.12 15.56 5.38 13.87Z",
        "M13.18 14.73C12.92 13.04 13.91 11.48 15.42 11.24C16.92 11 18.35 12.18 18.62 13.87C18.88 15.56 17.89 17.12 16.38 17.36C14.88 17.6 13.45 16.42 13.18 14.73Z",
    )
    internal val S_EYE_C = listOf(Offset(8.1f, 14.3f), Offset(15.9f, 14.3f))
    /** Two an eye: the big one (from 20 dp), the small one (from 32 dp). */
    internal val S_SPARKLES = listOf(
        "M6.2 13.15C6.2 12.6 6.67 12.15 7.25 12.15C7.83 12.15 8.3 12.6 8.3 13.15C8.3 13.7 7.83 14.15 7.25 14.15C6.67 14.15 6.2 13.7 6.2 13.15Z",
        "M8.72 15.55C8.72 15.28 8.93 15.07 9.2 15.07C9.47 15.07 9.68 15.28 9.68 15.55C9.68 15.82 9.47 16.03 9.2 16.03C8.93 16.03 8.72 15.82 8.72 15.55Z",
        "M14 13.15C14 12.6 14.47 12.15 15.05 12.15C15.63 12.15 16.1 12.6 16.1 13.15C16.1 13.7 15.63 14.15 15.05 14.15C14.47 14.15 14 13.7 14 13.15Z",
        "M16.52 15.55C16.52 15.28 16.73 15.07 17 15.07C17.27 15.07 17.48 15.28 17.48 15.55C17.48 15.82 17.27 16.03 17 16.03C16.73 16.03 16.52 15.82 16.52 15.55Z",
    )
    internal val S_BLUSH = listOf(
        "M4.1 17.5C4.1 17.01 4.82 16.62 5.7 16.62C6.58 16.62 7.3 17.01 7.3 17.5C7.3 17.99 6.58 18.38 5.7 18.38C4.82 18.38 4.1 17.99 4.1 17.5Z",
        "M16.7 17.5C16.7 17.01 17.42 16.62 18.3 16.62C19.18 16.62 19.9 17.01 19.9 17.5C19.9 17.99 19.18 18.38 18.3 18.38C17.42 18.38 16.7 17.99 16.7 17.5Z",
    )
    internal const val S_MOUTH = "M11 17.35Q11.5 18.25 12 17.55Q12.5 18.25 13 17.35"
    internal val S_HAPPY = listOf(
        "M5.6 15.3Q8.1 12.2 10.6 15.3",
        "M18.4 15.3Q15.9 12.2 13.4 15.3",
    )

    // ── Large form (120) ──
    internal const val L_HEAD = "M60 30C87 30 103 45 103 65C103 85 85 99 60 99C35 99 17 85 17 65C17 45 33 30 60 30Z"
    internal const val L_BAND = "M13.6 66C12 36 33.4 19.6 60 19.6C86.6 19.6 108 36 106.4 66"
    internal val L_STALKS = listOf(
        "M50.6 31.6C49.2 25.6 47.4 19 45.8 13.6",
        "M69.4 31.6C70.8 25.6 72.6 19 74.2 13.6",
    )
    internal val L_TIPS = listOf(
        "M39 10.8C39 7.38 41.78 4.6 45.2 4.6C48.62 4.6 51.4 7.38 51.4 10.8C51.4 14.22 48.62 17 45.2 17C41.78 17 39 14.22 39 10.8Z",
        "M81 10.8C81 7.38 78.22 4.6 74.8 4.6C71.38 4.6 68.6 7.38 68.6 10.8C68.6 14.22 71.38 17 74.8 17C78.22 17 81 14.22 81 10.8Z",
    )
    internal val L_TIP_GLINTS = listOf(
        "M41.11 8.57C41.11 7.47 42 6.58 43.09 6.58C44.19 6.58 45.08 7.47 45.08 8.57C45.08 9.66 44.19 10.55 43.09 10.55C42 10.55 41.11 9.66 41.11 8.57Z",
        "M70.71 8.57C70.71 7.47 71.6 6.58 72.69 6.58C73.79 6.58 74.68 7.47 74.68 8.57C74.68 9.66 73.79 10.55 72.69 10.55C71.6 10.55 70.71 9.66 70.71 8.57Z",
    )
    internal val L_CUSHIONS = listOf(
        "M20 70C20 62.6 22.06 56.6 24.6 56.6C27.14 56.6 29.2 62.6 29.2 70C29.2 77.4 27.14 83.4 24.6 83.4C22.06 83.4 20 77.4 20 70Z",
        "M100 70C100 62.6 97.94 56.6 95.4 56.6C92.86 56.6 90.8 62.6 90.8 70C90.8 77.4 92.86 83.4 95.4 83.4C97.94 83.4 100 77.4 100 70Z",
    )
    internal val L_CUPS = listOf(
        "M2 70C2 60.94 7.64 53.6 14.6 53.6C21.56 53.6 27.2 60.94 27.2 70C27.2 79.06 21.56 86.4 14.6 86.4C7.64 86.4 2 79.06 2 70Z",
        "M118 70C118 60.94 112.36 53.6 105.4 53.6C98.44 53.6 92.8 60.94 92.8 70C92.8 79.06 98.44 86.4 105.4 86.4C112.36 86.4 118 79.06 118 70Z",
    )
    internal val L_PLATES = listOf(
        "M5.4 70C5.4 64.37 8.44 59.8 12.2 59.8C15.96 59.8 19 64.37 19 70C19 75.63 15.96 80.2 12.2 80.2C8.44 80.2 5.4 75.63 5.4 70Z",
        "M114.6 70C114.6 64.37 111.56 59.8 107.8 59.8C104.04 59.8 101 64.37 101 70C101 75.63 104.04 80.2 107.8 80.2C111.56 80.2 114.6 75.63 114.6 70Z",
    )
    internal val L_BLUSH = listOf(
        "M22.4 82.6C22.4 80.39 25.62 78.6 29.6 78.6C33.58 78.6 36.8 80.39 36.8 82.6C36.8 84.81 33.58 86.6 29.6 86.6C25.62 86.6 22.4 84.81 22.4 82.6Z",
        "M97.6 82.6C97.6 80.39 94.38 78.6 90.4 78.6C86.42 78.6 83.2 80.39 83.2 82.6C83.2 84.81 86.42 86.6 90.4 86.6C94.38 86.6 97.6 84.81 97.6 82.6Z",
    )
    internal val L_EYES = listOf(
        "M30.13 66.34C31.18 59.68 36.73 55.04 42.51 55.95C48.29 56.87 52.12 63 51.07 69.66C50.02 76.32 44.47 80.96 38.69 80.05C32.91 79.13 29.08 73 30.13 66.34Z",
        "M68.93 69.66C67.88 63 71.71 56.87 77.49 55.95C83.27 55.04 88.82 59.68 89.87 66.34C90.92 73 87.09 79.13 81.31 80.05C75.53 80.96 69.98 76.32 68.93 69.66Z",
    )
    internal val L_EYE_C = listOf(Offset(40.6f, 68f), Offset(79.4f, 68f))
    /** Three an eye, lit from the upper left in both eyes. */
    internal val L_SPARKLES = listOf(
        "M33 63.2C33 60.99 34.79 59.2 37 59.2C39.21 59.2 41 60.99 41 63.2C41 65.41 39.21 67.2 37 67.2C34.79 67.2 33 65.41 33 63.2Z",
        "M43 72.9C43 71.85 43.85 71 44.9 71C45.95 71 46.8 71.85 46.8 72.9C46.8 73.95 45.95 74.8 44.9 74.8C43.85 74.8 43 73.95 43 72.9Z",
        "M44.4 62.4C44.4 61.79 44.89 61.3 45.5 61.3C46.11 61.3 46.6 61.79 46.6 62.4C46.6 63.01 46.11 63.5 45.5 63.5C44.89 63.5 44.4 63.01 44.4 62.4Z",
        "M71.8 63.2C71.8 60.99 73.59 59.2 75.8 59.2C78.01 59.2 79.8 60.99 79.8 63.2C79.8 65.41 78.01 67.2 75.8 67.2C73.59 67.2 71.8 65.41 71.8 63.2Z",
        "M81.8 72.9C81.8 71.85 82.65 71 83.7 71C84.75 71 85.6 71.85 85.6 72.9C85.6 73.95 84.75 74.8 83.7 74.8C82.65 74.8 81.8 73.95 81.8 72.9Z",
        "M83.2 62.4C83.2 61.79 83.69 61.3 84.3 61.3C84.91 61.3 85.4 61.79 85.4 62.4C85.4 63.01 84.91 63.5 84.3 63.5C83.69 63.5 83.2 63.01 83.2 62.4Z",
    )
    internal const val L_MOUTH = "M54.6 81.2Q57.3 85.4 60 81.8Q62.7 85.4 65.4 81.2"
    internal val L_HAPPY = listOf(
        "M30.4 71.6Q40.6 60 50.8 71.6",
        "M89.6 71.6Q79.4 60 69.2 71.6",
    )
    internal const val L_SMILE = "M54.2 80.8C55 88.6 65 88.6 65.8 80.8C61.9 82.2 58.1 82.2 54.2 80.8Z"
    internal const val NOTE = "M-3.4 1.6C-3.4 -0.6 -0.9 -2.2 1.4 -1.9L1.4 -12.6C4.6 -11.6 7 -9.6 7.2 -6.6C5.8 -8 4.2 -8.8 3.2 -8.9L3.2 0.2C3.2 2.6 0.8 4.2 -1.4 3.9C-2.6 3.7 -3.4 2.8 -3.4 1.6Z"
    internal const val NOTES = "M-6.4 2C-6.4 0 -4.2 -1.5 -2.2 -1.2L-2.2 -11.4L9.4 -14.2L9.4 -1.6C9.4 0.6 7.2 2 5.2 1.7C3.6 1.5 2.8 0.4 3 -0.8C3.3 -2.6 5.6 -3.6 7.6 -3.2L7.6 -9.3L-0.4 -7.4L-0.4 1C-0.4 3.2 -2.6 4.6 -4.6 4.3C-5.7 4.1 -6.4 3.2 -6.4 2Z"
    internal const val STAR = "M0 -7C0.84 -2.24 2.24 -0.84 7 0C2.24 0.84 0.84 2.24 0 7C-0.84 2.24 -2.24 0.84 -7 0C-2.24 -0.84 -0.84 -2.24 0 -7Z"
    /** Idle leans the head this far (degrees), round the chin. */
    internal const val L_TILT = -4f
}

enum class BotMood { Idle, Thinking, Done }

@Immutable
data class BotColors(
    val body: Color, val hi: Color, val lo: Color, val stalk: Color,
    val blush: Color, val blushAlpha: Float, val ink: Color,
    /** The soft dark rim round the silhouette (its alpha), so the bot lifts off a backdrop of its own hue. */
    val halo: Float,
    val plate: Color, val cushion: Color, val phone: Color = Color(0xFFFBFBFD),
) {
    companion object {
        /** The bot in an album's colour. [others]: the cover's other colours (vibrant, muted, dominant), used when the accent is grey. */
        fun forAccent(accent: Color, others: List<Color> = emptyList()): BotColors = BotColorMap.map(accent, others)
    }
}

/**
 * The album's accent, mapped into a pleasant band, in OKLCH (perceptual lightness, chroma, hue):
 *  - lightness 0.775 + (accent − 0.56) × 0.3, held to 0.72..0.82: never muddy, never ghostly, and dark eyes always read;
 *  - chroma × 0.75, held to 0.075..0.125: never grey, never loud;
 *  - a grey, black or white accent (chroma < 0.03) takes the hue of the cover's first coloured colour, or the bot's own mint (165°);
 *  - a purple hue (282..334°) moves to the nearest blue (268°) or pink (348°): there is no purple in Stash;
 *  - at the pale end (lightness ≥ 0.8) the eyes go fully neutral and the rim gets stronger.
 * Every colour that falls outside sRGB loses chroma until it fits. Pure: unit test it on the covers the mockup shows.
 */
internal object BotColorMap {
    private const val L_MIN = 0.72f; private const val L_MAX = 0.82f; private const val L_MID = 0.775f; private const val L_GAIN = 0.3f
    private const val C_MIN = 0.075f; private const val C_MAX = 0.125f; private const val C_GAIN = 0.75f
    private const val GREY_C = 0.03f; private const val MINT_H = 165f; private const val PALE_L = 0.8f

    fun map(accent: Color, others: List<Color>): BotColors {
        val a = oklch(accent)
        var c0 = a[1]
        var h = a[2]
        if (c0 < GREY_C) {
            val o = others.map(::oklch).firstOrNull { it[1] >= GREY_C }
            if (o != null) { h = o[2]; c0 = maxOf(c0, o[1] * 0.6f) } else { h = MINT_H; c0 = 0.09f }
        }
        if (h >= 282f && h < 334f) h = if (h < 308f) 268f else 348f
        val l = (L_MID + (a[0] - 0.56f) * L_GAIN).coerceIn(L_MIN, L_MAX)
        val c = (c0 * C_GAIN).coerceIn(C_MIN, C_MAX)
        val pale = l >= PALE_L
        val warm = h <= 50f || h >= 335f
        return BotColors(
            body = color(l, c, h), hi = color(minOf(0.94f, l + 0.09f), c * 0.6f, h), lo = color(l - 0.15f, c * 1.08f, h), stalk = color(l - 0.07f, c * 1.02f, h),
            blush = if (warm) color(l - 0.08f, minOf(0.17f, c + 0.06f), h) else color(l - 0.04f, 0.13f, 12f), blushAlpha = if (pale) 0.5f else 0.58f,
            ink = if (pale) color(0.17f, 0.012f, h) else color(0.21f, minOf(0.045f, c * 0.4f), h),
            halo = if (pale) 0.34f else 0.26f,
            plate = color(0.9f, 0.018f, h), cushion = color(0.31f, 0.03f, h),
        )
    }

    private fun lin(v: Float) = if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    private fun gam(v: Float) = if (v <= 0.0031308f) 12.92f * v else 1.055f * v.pow(1f / 2.4f) - 0.055f

    /** sRGB colour → [L, C, h°]. */
    fun oklch(c: Color): FloatArray {
        val r = lin(c.red); val g = lin(c.green); val b = lin(c.blue)
        val l = cbrt(0.4122214708f * r + 0.5363325363f * g + 0.0514459929f * b)
        val m = cbrt(0.2119034982f * r + 0.6806995451f * g + 0.1073969566f * b)
        val s = cbrt(0.0883024619f * r + 0.2817188376f * g + 0.6299787005f * b)
        val ll = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s
        val aa = 1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s
        val bb = 0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s
        return floatArrayOf(ll, hypot(aa, bb), ((atan2(bb, aa) * 180f / PI.toFloat()) + 360f) % 360f)
    }

    /** [L, C, h°] → sRGB, lowering the chroma until it fits. */
    fun color(l: Float, c: Float, h: Float): Color {
        var cc = c
        repeat(40) {
            val a = cc * cos(h * PI.toFloat() / 180f); val b = cc * sin(h * PI.toFloat() / 180f)
            val l3 = (l + 0.3963377774f * a + 0.2158037573f * b).pow(3)
            val m3 = (l - 0.1055613458f * a - 0.0638541728f * b).pow(3)
            val s3 = (l - 0.0894841775f * a - 1.2914855480f * b).pow(3)
            val r = 4.0767416621f * l3 - 3.3077115913f * m3 + 0.2309699292f * s3
            val g = -1.2684380046f * l3 + 2.6097574011f * m3 - 0.3413193965f * s3
            val bl = -0.0041960863f * l3 - 0.7034186147f * m3 + 1.7076147010f * s3
            if (listOf(r, g, bl).all { it in -0.0005f..1.0005f }) return Color(gam(r.coerceIn(0f, 1f)), gam(g.coerceIn(0f, 1f)), gam(bl.coerceIn(0f, 1f)))
            cc *= 0.93f
        }
        return Color(gam(l.coerceIn(0f, 1f)), gam(l.coerceIn(0f, 1f)), gam(l.coerceIn(0f, 1f)))
    }
}

private fun p(d: String): Path = PathParser().parsePathString(d).toPath()
private class Paths(large: Boolean) {
    val head = p(if (large) StashBot.L_HEAD else StashBot.S_HEAD)
    val band = p(if (large) StashBot.L_BAND else StashBot.S_BAND)
    val stalks = (if (large) StashBot.L_STALKS else StashBot.S_STALKS).map(::p)
    val tips = (if (large) StashBot.L_TIPS else StashBot.S_TIPS).map(::p)
    val cups = (if (large) StashBot.L_CUPS else StashBot.S_CUPS).map(::p)
    val eyes = (if (large) StashBot.L_EYES else StashBot.S_EYES).map(::p)
    val sparkles = (if (large) StashBot.L_SPARKLES else StashBot.S_SPARKLES).map(::p)
    val blush = (if (large) StashBot.L_BLUSH else StashBot.S_BLUSH).map(::p)
    val happy = (if (large) StashBot.L_HAPPY else StashBot.S_HAPPY).map(::p)
    val mouth = p(if (large) StashBot.L_MOUTH else StashBot.S_MOUTH)
    val tipGlints = if (large) StashBot.L_TIP_GLINTS.map(::p) else emptyList()
    val cushions = if (large) StashBot.L_CUSHIONS.map(::p) else emptyList()
    val plates = if (large) StashBot.L_PLATES.map(::p) else emptyList()
    val smile = if (large) p(StashBot.L_SMILE) else null
    val note = p(StashBot.NOTE)
    val notes = p(StashBot.NOTES)
    val star = p(StashBot.STAR)
}

/**
 * Stash Bot's face. Idle leans its head a little and blinks (140 ms every 5.2 s). Thinking straightens up, glances
 * around (4.8 s), nods on the beat (96 bpm) and a note drifts up beside a cup (large form only). Done: happy closed
 * eyes, an open smile, two hops, a pair of notes and two sparkles. Remove animations: no lean change, nod, glance or
 * drift; Thinking looks up and to the side with one note beside it; Done keeps one sparkle. Battery saver stops every
 * loop (rememberLoopsStill), the blink too.
 */
@Composable
fun StashBotFace(
    mood: BotMood,
    modifier: Modifier = Modifier,
    size: Dp = 56.dp,
    colors: BotColors = rememberBotColors(),
    contentDescription: String? = null,
) {
    val large = size >= 52.dp
    val paths = remember(large) { Paths(large) }
    val reduced = rememberReducedMotion()
    val still = rememberLoopsStill()
    val loop = rememberInfiniteTransition(label = "bot")
    val lid by loop.animateFloat(1f, 1f, infiniteRepeatable(keyframes { durationMillis = 5200; 1f at 4840; 0.08f at 4960; 1f at 5080 }), label = "lid")
    val beat by loop.animateFloat(0f, 1f, infiniteRepeatable(tween(1250, easing = LinearEasing)), label = "beat")
    val lookX by loop.animateFloat(0f, 0f, infiniteRepeatable(keyframes { durationMillis = 4800; 0f at 576; -2.6f at 864; -2.6f at 1824; 2.4f at 2112; 2.4f at 2880; 0.4f at 3168; 0.4f at 4032; 0f at 4320 }), label = "lookX")
    val lookY by loop.animateFloat(0f, 0f, infiniteRepeatable(keyframes { durationMillis = 4800; 0f at 576; 0.8f at 864; 0.8f at 1824; -1.8f at 2112; -1.8f at 2880; -2.4f at 3168; -2.4f at 4032; 0f at 4320 }), label = "lookY")
    val drift by loop.animateFloat(0f, 1f, infiniteRepeatable(tween(3200, easing = LinearEasing)), label = "drift")
    val lean by animateFloatAsState(if (mood == BotMood.Idle && large) StashBot.L_TILT else 0f, tween(if (reduced) 0 else 500), label = "lean")
    val hop = remember { Animatable(1f) }
    LaunchedEffect(mood, reduced) { if (mood == BotMood.Done && !reduced) { hop.snapTo(0f); hop.animateTo(1f, tween(1600, easing = LinearEasing)) } }

    val described = if (contentDescription != null) modifier.semantics { this.contentDescription = contentDescription } else modifier
    Canvas(described.size(size)) {
        val grid = if (large) 120f else 24f
        val u = this.size.minDimension / grid
        val moving = mood == BotMood.Thinking && !still && !reduced
        val k = if (large) 1f else 0.21f
        val look = when {
            mood != BotMood.Thinking -> Offset.Zero
            moving -> Offset(lookX, lookY) * k
            else -> Offset(2f, -2f) * k
        }
        val nod = if (moving && large) abs(sin(2 * PI * beat)).toFloat() * 2.4f else 0f
        val tilt = if (moving && large) (-2.4 * cos(2 * PI * beat)).toFloat() else 0f
        val jump = if (mood == BotMood.Done && large) hopY(hop.value * 1.6f / 1.1f) else 0f
        val shut = if (still && !reduced) 1f else lid
        withTransform({ scale(u, u, pivot = Offset.Zero) }) {
            withTransform({ translate(0f, nod + jump); rotate(tilt + lean, pivot = Offset(60f, 106f)) }) {
                drawBot(paths, colors, large, mood, look, shut, sparkles = if (large) 3 else if (size >= 32.dp) 2 else if (size >= 20.dp) 1 else 0, blush = large || size >= 20.dp, mouth = large || size >= 28.dp)
            }
            if (large) drawNotes(paths, mood, moving, reduced, drift, hop.value)
        }
    }
}

/** Two hops: up 7 at 16 %, down at 34 %, up 4 at 52 %, down at 70 % (in units). */
private fun hopY(t: Float): Float = when {
    t < 0.16f -> -7f * (t / 0.16f)
    t < 0.34f -> -7f * (1 - (t - 0.16f) / 0.18f)
    t < 0.52f -> -4f * ((t - 0.34f) / 0.18f)
    t < 0.70f -> -4f * (1 - (t - 0.52f) / 0.18f)
    else -> 0f
}

private fun DrawScope.drawBot(p: Paths, c: BotColors, large: Boolean, mood: BotMood, look: Offset, shut: Float, sparkles: Int, blush: Boolean, mouth: Boolean) {
    val bandW = if (large) 8f else 1.7f
    val stalkW = if (large) 4.6f else 1.1f
    // The soft rim: the silhouette stroked wide in translucent black under everything, in two passes (a little blur).
    val wide = if (large) 5f else 1.3f
    for ((alpha, share) in listOf(0.55f to 1f, 1f to 0.55f)) {
        val rim = Color.Black.copy(alpha = c.halo * alpha)
        fun ring(path: Path, w: Float) = drawPath(path, rim, style = Stroke(w + wide * share, cap = StrokeCap.Round, join = StrokeJoin.Round))
        ring(p.head, 0f); ring(p.band, bandW); p.cups.forEach { ring(it, 0f) }; p.tips.forEach { ring(it, 0f) }
        if (large) p.stalks.forEach { ring(it, stalkW) }
    }
    val headBrush = if (large) Brush.radialGradient(0f to c.hi, 0.42f to c.body, 1f to c.lo, center = Offset(44f, 40f), radius = 72f)
    else Brush.radialGradient(0f to c.hi, 0.45f to c.body, 1f to c.lo, center = Offset(9f, 8.4f), radius = 14.5f)
    drawPath(p.head, headBrush)
    if (blush) p.blush.forEach { drawPath(it, c.blush.copy(alpha = c.blushAlpha)) }
    drawPath(p.band, c.phone, style = Stroke(bandW, cap = StrokeCap.Round))
    p.cushions.forEach { drawPath(it, c.cushion) }
    // Large cups: white at the top to the plate colour at the bottom of each cup (y 53.6 to 86.4).
    p.cups.forEach { drawPath(it, if (large) Brush.verticalGradient(listOf(Color.White, c.plate), startY = 53.6f, endY = 86.4f) else SolidColor(c.phone)) }
    p.plates.forEach { drawPath(it, c.plate) }
    // The antennae stand in front of the band.
    p.stalks.forEach { drawPath(it, c.stalk, style = Stroke(stalkW, cap = StrokeCap.Round)) }
    p.tips.forEach { drawPath(it, c.body) }
    p.tipGlints.forEach { drawPath(it, c.hi) }
    if (mood == BotMood.Done) {
        p.happy.forEach { drawPath(it, c.ink, style = Stroke(if (large) 5f else 1.3f, cap = StrokeCap.Round)) }
        p.smile?.let { drawPath(it, c.ink) }
    } else {
        val pivots = if (large) StashBot.L_EYE_C else StashBot.S_EYE_C
        val per = p.sparkles.size / 2
        translate(look.x, look.y) {
            p.eyes.forEachIndexed { i, eye ->
                scale(1f, shut, pivot = pivots[i]) {
                    drawPath(eye, c.ink)
                    p.sparkles.subList(i * per, i * per + minOf(per, sparkles)).forEach { drawPath(it, Color.White) }
                }
            }
        }
        if (mouth) drawPath(p.mouth, c.ink, style = Stroke(if (large) 2.7f else 0.55f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

private fun DrawScope.drawNotes(p: Paths, mood: BotMood, moving: Boolean, reduced: Boolean, drift: Float, hop: Float) {
    fun mark(path: Path, from: Offset, to: Offset, t: Float, r0: Float, r1: Float, s0: Float, s1: Float, peak: Float) {
        val a = when { t < 0.16f -> t / 0.16f * peak; t < 0.7f -> peak - (t - 0.16f) / 0.54f * 0.3f * peak; else -> 0.7f * peak * (1 - (t - 0.7f) / 0.3f) }
        val at = from + (to - from) * t
        translate(at.x, at.y) { rotate(r0 + (r1 - r0) * t, pivot = Offset.Zero) { scale(s0 + (s1 - s0) * t, pivot = Offset.Zero) { drawPath(path, Color.White.copy(alpha = a.coerceIn(0f, 1f))) } } }
    }
    when {
        mood == BotMood.Thinking && moving -> {
            mark(p.note, Offset(116f, 50f), Offset(130f, 8f), (drift + 0.875f) % 1f, -12f, 14f, 0.6f, 1f, 0.92f)
            mark(p.note, Offset(4f, 52f), Offset(-10f, 12f), (drift + 0.375f) % 1f, 10f, -14f, 0.6f, 0.95f, 0.85f)
        }
        mood == BotMood.Thinking -> translate(116f, 34f) { rotate(8f, pivot = Offset.Zero) { drawPath(p.note, Color.White.copy(alpha = 0.75f)) } }
        mood == BotMood.Done && reduced -> translate(10f, 18f) { rotate(20f, pivot = Offset.Zero) { drawPath(p.star, Color.White.copy(alpha = 0.9f)) } }
        mood == BotMood.Done && hop < 1f -> {
            mark(p.notes, Offset(98f, 30f), Offset(112f, -10f), hop, -8f, 10f, 0.5f, 1f, 1f)
            mark(p.star, Offset(14f, 22f), Offset(8f, 14f), hop, 0f, 45f, 0.2f, 0.6f, 1f)
            mark(p.star, Offset(22f, 8f), Offset(25f, 1f), (hop - 0.19f).coerceIn(0f, 1f), 0f, 40f, 0.2f, 0.5f, 0.95f)
        }
    }
}

/**
 * The bot in the colour of the album playing: the settled accent the theme wears ([LocalThemeAccent], so it
 * follows Settings > Appearance > Album colours and changes once per album, not per frame), read on the dark
 * ground the mapping was designed on. Nothing playing, or Album colours on Neutral: a grey accent with grey
 * covers, so the bot's own mint.
 */
@Composable
fun rememberBotColors(): BotColors {
    val palette = LocalThemeAccent.current.palette
    return remember(palette) {
        BotColors.forAccent(palette.roles(Ground.DARK).accent, listOf(palette.vib, palette.mut, palette.dom))
    }
}
