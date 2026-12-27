package com.stash.feature.library.record

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.stash.core.ui.ambient.rememberReducedMotion

/** New mix and Stash Bot are dark in every theme, like the full-art player: the listener's covers are their color. */
internal val Ink = Color(0xFF050508)
internal val Paper = Color.White
internal fun paper(alpha: Float) = Color.White.copy(alpha = alpha)
internal val Sheet = Color(0xFF101016)
internal val Soft = paper(0.72f)

/** Under words that lie on the record, so they read on any groove. */
internal val Smoke = Color(0xC71B1B22)

/** Where the record stands on a screen, and how big: it is drawn once at [size] and moved and scaled from there. */
internal data class RecordPlace(
    /** The record's own size. */
    val size: Dp,
    /** Where its middle is, from the top of the screen. */
    val center: Dp,
    val scale: Float,
    /** Where the words under it start. */
    val words: Dp,
    /** How far its middle is right of the screen's. */
    val shift: Dp = 0.dp,
)

/**
 * The stage of a screen [width] by [height] whose words and buttons need [need] of its height: the record gets the rest, between
 * [LEAST] and [MOST], and runs off the top and the sides rather than shrink. The same on a small phone, over the keyboard and
 * on a tablet.
 */
internal fun placeFor(width: Dp, height: Dp, need: Dp, least: Dp = LEAST): RecordPlace {
    val words = (height - need).coerceIn(least, MOST)
    val size = minOf(width * WIDE, MOST * TALL)
    val scale = minOf(1f, words * TALL / size)
    return RecordPlace(size = size, center = words * MIDDLE, scale = scale, words = words)
}

private val LEAST = 176.dp
private val MOST = 400.dp
private const val WIDE = 1.165f
private const val TALL = 1.5f
private const val MIDDLE = .53f

/** How the record moves from one place to the next. */
internal val StageEasing = CubicBezierEasing(.5f, 0f, .2f, 1f)
internal const val STAGE_MS = 900

/** Puts the record in its [place]; it glides when the place changes, and moves along with [scrolled] (px). */
@Composable
internal fun BoxScope.OnStage(place: RecordPlace, scrolled: () -> Float = { 0f }, content: @Composable (Modifier) -> Unit) {
    val ms = if (rememberReducedMotion()) 0 else STAGE_MS
    val y by animateDpAsState(place.center, tween(ms, easing = StageEasing), label = "record")
    val x by animateDpAsState(place.shift, tween(ms, easing = StageEasing), label = "recordAside")
    val scale by animateFloatAsState(place.scale, tween(ms, easing = StageEasing), label = "recordSize")
    content(
        Modifier.align(Alignment.TopCenter).graphicsLayer {
            translationX = x.toPx()
            translationY = (y - place.size / 2).toPx() - scrolled()
            scaleX = scale
            scaleY = scale
        },
    )
}

/** Two pools of the covers' own colors behind the record, fading to black down the screen. Plain gradients, so every phone has them. */
@Composable
internal fun Wash(colors: List<Color>, modifier: Modifier = Modifier) {
    val ms = if (rememberReducedMotion()) 0 else 1_200
    val a by animateColorAsState(colors.getOrNull(0) ?: Color(0xFF3A3A44), tween(ms), label = "washA")
    val b by animateColorAsState(colors.getOrNull(1) ?: colors.getOrNull(0) ?: Color(0xFF2C2C34), tween(ms), label = "washB")
    Canvas(modifier.fillMaxSize().background(Ink)) {
        fun pool(color: Color, at: Offset, radius: Float, strength: Float) = drawRect(
            Brush.radialGradient(0f to color.copy(alpha = strength), .55f to color.copy(alpha = strength * .38f), 1f to Color.Transparent, center = at, radius = radius),
        )
        val w = size.width
        pool(a, Offset(w * .12f, w * .16f), w * .95f, .55f)
        pool(b, Offset(w * .98f, w * .5f), w * .85f, .42f)
        drawRect(Brush.verticalGradient(0f to Ink.copy(alpha = .1f), .4f to Ink.copy(alpha = .5f), .68f to Ink))
    }
}

/** The record melts into the dark where the words start. */
@Composable
internal fun BoxScope.Dusk(words: Dp, alpha: Float = 1f) {
    val shown by animateFloatAsState(alpha, tween(600), label = "dusk")
    val at by animateDpAsState(words, tween(if (rememberReducedMotion()) 0 else STAGE_MS, easing = StageEasing), label = "duskAt")
    Box(
        Modifier.align(Alignment.TopCenter).fillMaxWidth().height(230.dp).graphicsLayer { this.alpha = shown; translationY = (at - 120.dp).toPx() }
            .background(Brush.verticalGradient(0f to Color.Transparent, .56f to Ink.copy(alpha = .93f), .7f to Ink)),
    )
    Box(
        Modifier.align(Alignment.TopCenter).fillMaxSize().graphicsLayer { this.alpha = shown; translationY = (at + 100.dp).toPx() }.background(Ink),
    )
}

/** Keeps the top bar readable once the page has scrolled under it. */
@Composable
internal fun BoxScope.Veil(alpha: () -> Float) {
    Box(
        Modifier.align(Alignment.TopCenter).fillMaxWidth().height(128.dp).graphicsLayer { this.alpha = alpha() }
            .background(Brush.verticalGradient(0f to Ink.copy(alpha = .95f), .5f to Ink.copy(alpha = .82f), 1f to Color.Transparent)),
    )
}
