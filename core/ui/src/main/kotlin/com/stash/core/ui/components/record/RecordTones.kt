package com.stash.core.ui.components.record

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.stash.core.ui.ambient.AmbientPalette
import com.stash.core.ui.ambient.PaletteCache
import com.stash.core.ui.icons.BotColorMap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/** A song that is in the mix but has no cover to take a color from. */
val PlainGroove = Color(0xFFB9B9C2)

/** A cover's color as a groove: its own hue, light enough to read on black vinyl and never a neon. */
fun grooveTone(palette: AmbientPalette): Color = grooveTone(palette.vib)

internal fun grooveTone(color: Color): Color {
    val (l, c, h) = BotColorMap.oklch(color)
    return BotColorMap.color(l.coerceIn(.64f, .84f), c.coerceAtMost(.16f), h)
}

/**
 * [count] grooves in these colors, side by side by hue so the record has bands and not noise. A color used more than once gets a
 * shade lighter or darker each time, so two grooves of one album are still two grooves.
 */
fun grooveBands(colors: List<Color>, count: Int): List<Color> {
    if (colors.isEmpty()) return List(count) { PlainGroove }
    return List(count) { shade(colors[it % colors.size], it) }.sortedBy(::hueOrder)
}

/** Groove [index] of a playlist in its own order: the song's color, a shade apart from its neighbours'. */
fun shade(color: Color, index: Int): Color {
    val k = 1f + ((index * 7) % 5 - 2) * .06f
    return Color((color.red * k).coerceIn(0f, 1f), (color.green * k).coerceIn(0f, 1f), (color.blue * k).coerceIn(0f, 1f))
}

/** Reds first, then round the wheel; greys last. */
private fun hueOrder(c: Color): Float {
    val (_, chroma, hue) = BotColorMap.oklch(c)
    return if (chroma < .02f) 400f + c.red else (hue + 340f) % 360f
}

/** The groove color of [cover] if it has been read already. */
fun peekTone(cover: String): Color? = PaletteCache.peek(cover)?.let(::grooveTone)

suspend fun loadTone(context: Context, cover: String): Color? = PaletteCache.load(context, cover)?.let(::grooveTone)

/** The groove colors of [covers], a few at a time. One that can't be read, or takes too long (a slow network), is left out. */
suspend fun loadTones(context: Context, covers: List<String>): Map<String, Color> = coroutineScope {
    covers.distinct().chunked(READ_TOGETHER).flatMap { some ->
        some.map { cover -> async { withTimeoutOrNull(READ_MS) { loadTone(context, cover) }?.let { cover to it } } }.awaitAll().filterNotNull()
    }.toMap()
}

/**
 * The groove colors of [covers] (cover to color), handed over together, so a record is cut once in its own colors and not again
 * for each cover that comes in. While a changed list is read, the last one's stay, so the record doesn't go dark in between.
 */
@Composable
fun rememberCoverTones(covers: List<String>): Map<String, Color> {
    val context = LocalContext.current
    val known = remember(covers) { covers.mapNotNull { cover -> peekTone(cover)?.let { cover to it } }.toMap() }
    val all = known.size == covers.toSet().size
    var tones by remember { mutableStateOf(known) }
    LaunchedEffect(covers) { tones = if (all) known else loadTones(context, covers) }
    return if (all) known else tones
}

/**
 * The groove color of each song of a list that grows, by its cover: null until the cover is read (a groove is cut in its own color,
 * not in grey first), and plain for a song with no cover, or with one that can't be read.
 */
@Composable
fun rememberSongTones(covers: List<String?>): List<Color?> {
    val context = LocalContext.current
    val read = remember { mutableStateMapOf<String, Color>() }
    LaunchedEffect(covers) {
        for (some in covers.filterNotNull().distinct().filter { it !in read }.chunked(READ_TOGETHER)) {
            val tones = loadTones(context, some)
            some.forEach { read[it] = tones[it] ?: PlainGroove }
        }
    }
    return covers.map { cover -> if (cover == null) PlainGroove else read[cover] ?: peekTone(cover) }
}

private const val READ_TOGETHER = 8
private const val READ_MS = 2_500L
