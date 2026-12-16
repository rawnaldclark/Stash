package com.stash.feature.nowplaying.ui

import androidx.compose.ui.geometry.Rect
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/** The shortest and longest a page stays behind the controls in full art while a song plays. */
internal const val FULL_ART_MIN_HOLD_MS = 10_000L
internal const val FULL_ART_MAX_HOLD_MS = 40_000L

/** The hold when the song's length isn't known (a live stream): the pages go round at this pace. */
internal const val FULL_ART_UNKNOWN_HOLD_MS = 20_000L

/** The art's height in full art at most, of the screen's: the controls sit over its lower part. */
internal const val FULL_ART_MAX_HEIGHT = 0.62f

/**
 * How the song paces the pages in full art: which page each stretch of the song shows ([pages],
 * indexes into the album's pages, in order) and how long each stretch is ([holdMs]). The stretches
 * share the song evenly, so the last page ends with the song. [endless] when the song's length
 * isn't known: the pages then go round for as long as it plays.
 */
internal data class FullArtSchedule(val pages: List<Int>, val holdMs: Long, val endless: Boolean = false) {
    /** The stretch playing at [positionMs]: past the last one only when [endless]. */
    fun segmentAt(positionMs: Long): Int {
        val segment = (positionMs.coerceAtLeast(0L) / holdMs).toInt()
        return if (endless) segment else segment.coerceAtMost(pages.size - 1)
    }

    /** The page stretch [segment] shows. */
    fun pageAt(segment: Int): Int = pages[segment.mod(pages.size)]
}

/**
 * The pages for a song of [durationMs] over an album of [pageCount] pages: each page held
 * between [FULL_ART_MIN_HOLD_MS] and [FULL_ART_MAX_HOLD_MS]. A long song goes round the pages as
 * many times as that takes; a short one shows the first pages it has time for (the front and the
 * back first). An unknown length goes round at [FULL_ART_UNKNOWN_HOLD_MS].
 */
internal fun fullArtSchedule(durationMs: Long, pageCount: Int, cycle: Boolean = true): FullArtSchedule {
    // Cycle album art off: the page shown stays the whole song (one stretch, never past it); a swipe still turns it
    if (!cycle) return FullArtSchedule(listOf(0), if (durationMs > 0L) durationMs else FULL_ART_UNKNOWN_HOLD_MS)
    val count = pageCount.coerceAtLeast(1)
    if (durationMs <= 0L) return FullArtSchedule((0 until count).toList(), FULL_ART_UNKNOWN_HOLD_MS, endless = true)
    val pages = if (durationMs / count < FULL_ART_MIN_HOLD_MS) {
        (0 until (durationMs / FULL_ART_MIN_HOLD_MS).toInt().coerceIn(1, count)).toList()
    } else {
        val rounds = ceil(durationMs.toDouble() / (count * FULL_ART_MAX_HOLD_MS)).toInt().coerceAtLeast(1)
        List(rounds * count) { it % count }
    }
    return FullArtSchedule(pages, (durationMs / pages.size).coerceAtLeast(1L))
}

/** Slow at both ends. */
internal fun easeInOutSine(p: Float): Float = (0.5 - 0.5 * cos(PI * p.coerceIn(0f, 1f))).toFloat()

/** A page of [pageW] x [pageH] filling a [boxW] x [boxH] box, centred and cropped. */
internal fun coverCrop(pageW: Float, pageH: Float, boxW: Float, boxH: Float): Rect {
    val scale = max(boxW / pageW, boxH / pageH)
    val w = pageW * scale
    val h = pageH * scale
    val left = (boxW - w) / 2f
    val top = (boxH - h) / 2f
    return Rect(left, top, left + w, top + h)
}

/**
 * The art's box in full art on a [viewW] x [viewH] screen at [zoom] (a square cover that many
 * screen widths across): as tall as that square, up to [FULL_ART_MAX_HEIGHT] of the screen. The
 * second value is the zoom left over past that height, which scales the page up inside the box.
 */
internal fun fullArtBox(viewW: Float, viewH: Float, zoom: Float): Pair<Rect, Float> {
    val height = min(zoom * viewW, FULL_ART_MAX_HEIGHT * viewH).coerceAtLeast(1f)
    return Rect(0f, 0f, viewW, height) to max(1f, zoom * viewW / height)
}

/**
 * A page of [pageW] x [pageH] filling a [boxW] x [boxH] box, scaled up by [zoom] past filling it
 * and centred, then panned across what the crop hides, [elapsedS] seconds into its time on
 * screen: along the side it overflows most, from one edge toward the other ([direction] 1 left to
 * right, -1 back), at [speedPxPerS] eased in and out, then resting. A crop too wide to cross
 * within [holdS] at that speed is crossed through its middle, so the pan never hurries.
 */
internal fun panCrop(
    pageW: Float,
    pageH: Float,
    boxW: Float,
    boxH: Float,
    elapsedS: Float,
    direction: Int,
    holdS: Float,
    speedPxPerS: Float,
    zoom: Float = 1f,
): Rect {
    val filled = coverCrop(pageW, pageH, boxW, boxH)
    val w = filled.width * zoom
    val h = filled.height * zoom
    val crop = Rect((boxW - w) / 2f, (boxH - h) / 2f, (boxW + w) / 2f, (boxH + h) / 2f)
    val horizontal = crop.width - boxW >= crop.height - boxH
    val overflow = if (horizontal) crop.width - boxW else crop.height - boxH
    if (overflow <= 0.5f || speedPxPerS <= 0f) return crop
    val travel = min(overflow, speedPxPerS * holdS)
    val e = easeInOutSine(elapsedS / max(0.001f, travel / speedPxPerS))
    val along = (overflow - travel) / 2f + travel * (if (direction > 0) e else 1f - e)
    return if (horizontal) {
        Rect(-along, crop.top, -along + crop.width, crop.bottom)
    } else {
        Rect(crop.left, -along, crop.right, -along + crop.height)
    }
}

/** Full art's shade under the top row: how dark (black's alpha) at the top of the screen, and how far down it runs. */
internal const val TOP_SHADE = 0.38f
internal const val TOP_SHADE_DP = 170f

/**
 * The shade under a top row that carries small type (a session's station name and its LIVE line): this dark from
 * the top of the screen to the row's foot. White type, the row's quieter line (white at two thirds) and LIVE's
 * pink all keep 4.5:1 on it over a white page, where [TOP_SHADE], made for the row's icons, leaves them about 2:1.
 */
internal const val TOP_SHADE_TEXT = 0.72f

/** The top row under the status bar: its 48 dp of buttons and the 4 dp above and below them. */
internal const val TOP_ROW_DP = 56f

/** The row's two lines of type at font scale 1 (24 sp and 16 sp): past the buttons' 48 dp, large text makes the row taller. */
private const val TOP_ROW_TYPE_SP = 40f

/** How far below the row the type's shade runs out. */
internal const val TOP_SHADE_FALL_DP = 104f
private const val TOP_SHADE_FALL_STEPS = 6

/**
 * Full art's shade under the top row, in black: [heightDp] tall from the top of the screen, as [stops] of how far
 * down it (0 to 1) and how dark there.
 */
internal class TopShade(val heightDp: Float, val stops: List<Pair<Float, Float>>) {
    /** How dark [dp] below the top of the screen. */
    fun alphaAt(dp: Float): Float {
        val at = (dp / heightDp).coerceIn(0f, 1f)
        val next = stops.indexOfFirst { it.first >= at }.coerceAtLeast(1)
        val (a, b) = stops[next - 1] to stops[next]
        val span = b.first - a.first
        return if (span <= 0f) b.second else a.second + (b.second - a.second) * ((at - a.first) / span).coerceIn(0f, 1f)
    }
}

/**
 * The shade under the top row on a screen whose status bar is [statusBarDp] tall. Under the player's own row of
 * icons, [TOP_SHADE] falling away over [TOP_SHADE_DP]. With [text] in the row, [TOP_SHADE_TEXT] held through the
 * status bar and the row (taller at a large [fontScale]), then eased out over [TOP_SHADE_FALL_DP] so it ends
 * without an edge.
 */
internal fun topShade(statusBarDp: Float, text: Boolean, fontScale: Float = 1f): TopShade {
    if (!text) return TopShade(TOP_SHADE_DP, listOf(0f to TOP_SHADE, 1f to 0f))
    val row = max(TOP_ROW_DP, TOP_ROW_DP - 48f + TOP_ROW_TYPE_SP * fontScale)
    val hold = statusBarDp.coerceAtLeast(0f) + row
    val height = hold + TOP_SHADE_FALL_DP
    val fall = (0..TOP_SHADE_FALL_STEPS).map { i ->
        val p = i / TOP_SHADE_FALL_STEPS.toFloat()
        // Slow at both ends: down by smoothstep.
        (hold + TOP_SHADE_FALL_DP * p) / height to TOP_SHADE_TEXT * (1f - p * p * (3f - 2f * p))
    }
    return TopShade(height, listOf(0f to TOP_SHADE_TEXT) + fall)
}

/** [a] to [b] by [t]. */
internal fun lerpRect(a: Rect, b: Rect, t: Float): Rect = Rect(
    a.left + (b.left - a.left) * t,
    a.top + (b.top - a.top) * t,
    a.right + (b.right - a.right) * t,
    a.bottom + (b.bottom - a.bottom) * t,
)
