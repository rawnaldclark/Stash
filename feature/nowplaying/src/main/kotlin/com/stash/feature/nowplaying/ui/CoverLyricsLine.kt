package com.stash.feature.nowplaying.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.data.lyrics.parser.LrcLine
import com.stash.data.lyrics.parser.TtmlLine

/** How bright a word still to be sung is; a sung one is 1. */
internal const val COVER_LYRIC_UPCOMING = 0.38f

/** A line-synced line has no word times: its words light evenly over this much of the line, at most [COVER_LINE_MAX_MS]. */
private const val COVER_LINE_SUNG_PART = 0.86f
private const val COVER_LINE_MAX_MS = 8_000L

/**
 * How bright each of a line-synced line's [words] words is at [positionMs]: sung ones 1, the one being sung part way,
 * the rest [COVER_LYRIC_UPCOMING]. The line runs from [startMs] to the next line's start ([nextMs], null for the last).
 * There are no word times, so the words share the line evenly: every song then moves the same way, whichever timing it has.
 */
internal fun evenWordLights(words: Int, startMs: Long, nextMs: Long?, positionMs: Long): FloatArray {
    if (words <= 0) return FloatArray(0)
    val span = ((nextMs ?: (startMs + COVER_LINE_MAX_MS)) - startMs).coerceIn(1L, COVER_LINE_MAX_MS) * COVER_LINE_SUNG_PART
    val at = ((positionMs - startMs) / span).coerceIn(0f, 1f) * words
    return FloatArray(words) { i ->
        COVER_LYRIC_UPCOMING + (1f - COVER_LYRIC_UPCOMING) * (at - i).coerceIn(0f, 1f)
    }
}

/** A word-synced line's syllables at [positionMs], each from [COVER_LYRIC_UPCOMING] to 1 over its own time. */
internal fun syllableLights(line: TtmlLine, positionMs: Long): FloatArray {
    val syllables = line.lead.syllables
    return FloatArray(syllables.size) { i ->
        val s = syllables[i]
        val sung = ((positionMs - s.startMs).toFloat() / (s.endMs - s.startMs).coerceAtLeast(1L)).coerceIn(0f, 1f)
        COVER_LYRIC_UPCOMING + (1f - COVER_LYRIC_UPCOMING) * sung
    }
}

private fun lit(parts: List<String>, glued: (Int) -> Boolean, lights: FloatArray, ink: Color): AnnotatedString = buildAnnotatedString {
    parts.forEachIndexed { i, part ->
        withStyle(SpanStyle(color = ink.copy(alpha = lights.getOrElse(i) { 1f }))) { append(part) }
        if (i < parts.lastIndex && !glued(i)) append(' ')
    }
}

/** The live line during an instrumental break. */
private const val COVER_BREAK = -1

/**
 * The live lyrics line on the player (Settings' live lyrics, design C of 12-19): the line being sung, large, over the
 * bottom of the cover and right above the title, its words lighting as they are sung. Word-synced lyrics light by their
 * own times, line-synced ones evenly across the line. An instrumental break shows the ♪ row, as the lyrics view does.
 *
 * It keeps two lines' height whatever the line's length, so the player under it never moves between lines.
 * A tap opens the lyrics view.
 */
@Composable
internal fun CoverLyricsLine(
    mode: LiveBarMode.Live,
    currentPositionMs: () -> Long,
    isPlaying: Boolean,
    playbackSpeed: Float,
    ink: Color,
    alignStart: Boolean,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val clock = rememberSmoothPositionMs(currentPositionMs(), isPlaying, playbackSpeed)
    val style = MaterialTheme.typography.headlineMedium.copy(
        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
        lineHeight = 34.sp,
        // Over the cover: a soft dark edge, so a light cover never swallows the words.
        shadow = Shadow(color = Color.Black.copy(alpha = if (ink.red + ink.green + ink.blue > 1.5f) 0.55f else 0f), offset = Offset(0f, 2f), blurRadius = 18f),
    )
    val twoLines = with(LocalDensity.current) { (style.lineHeight * 2).toDp() }
    val align = if (alignStart) Alignment.BottomStart else Alignment.BottomCenter
    val textAlign = if (alignStart) TextAlign.Start else TextAlign.Center
    val ttml = mode.syllables?.lines
    val index by remember(mode) {
        derivedStateOf {
            if (ttml != null) {
                if (ttmlBreakAt(ttml, clock.value) != null) COVER_BREAK else activeLineIndex(ttml, clock.value)
            } else {
                currentLineIndex(mode.lines, clock.value).let { if (mode.lines.getOrNull(it)?.text.isNullOrBlank()) COVER_BREAK else it }
            }
        }
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = twoLines)
            .tvFocusRingAround(corner = 8.dp, color = Color.White)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = androidx.compose.ui.res.stringResource(com.stash.feature.nowplaying.R.string.np_open_lyrics),
                onClick = onTap,
            ),
        contentAlignment = align,
    ) {
        AnimatedContent(
            targetState = index,
            transitionSpec = {
                (fadeIn(tween(260)) + slideInVertically(tween(260)) { it / 4 })
                    .togetherWith(fadeOut(tween(200)) + slideOutVertically(tween(200)) { -it / 4 })
            },
            contentAlignment = align,
            label = "coverLyric",
        ) { shown ->
            if (shown == COVER_BREAK) {
                InstrumentalBreakNotes(
                    style = style,
                    color = ink,
                    live = true,
                    progress = {
                        if (ttml != null) {
                            ttmlBreakAt(ttml, clock.value)?.progress(clock.value)
                        } else {
                            instrumentalBreakAt(mode.lines, currentLineIndex(mode.lines, clock.value))?.progress(clock.value)
                        }
                    },
                    spacing = 14.dp,
                    modifier = Modifier.fillMaxWidth(),
                    alignment = if (alignStart) Alignment.Start else Alignment.CenterHorizontally,
                )
            } else {
                val pos = clock.value // read here: only this line's text follows the clock
                val text = if (ttml != null) {
                    val line = ttml.getOrNull(shown)
                    val syllables = line?.lead?.syllables.orEmpty()
                    if (line == null || syllables.isEmpty()) AnnotatedString("") else {
                        lit(syllables.map { it.text }, { syllables[it].partOfWord }, syllableLights(line, pos), ink)
                    }
                } else {
                    val line: LrcLine? = mode.lines.getOrNull(shown)
                    val words = line?.text?.trim()?.split(Regex("\\s+")).orEmpty().filter { it.isNotEmpty() }
                    val next = mode.lines.drop(shown + 1).firstOrNull()?.timestampMs
                    lit(words, { false }, evenWordLights(words.size, line?.timestampMs ?: 0L, next, pos), ink)
                }
                Text(
                    text = text,
                    style = style,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = textAlign,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
