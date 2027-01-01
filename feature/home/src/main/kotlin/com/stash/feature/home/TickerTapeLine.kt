package com.stash.feature.home

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints

/** A [TickerPiece] laid out, and where it stands on the tape. */
internal class TapePiece(val text: TextLayoutResult, val ink: TickerInk, val topLeft: Offset)

/** The tape laid out once, without its colours. */
@Immutable
internal class Tape(val pieces: List<TapePiece>, val width: Int, val height: Int, val spoken: String)

/**
 * [pieces] laid out side by side on one baseline.
 *
 * Nothing here knows a colour, and nothing may: the theme's colours change with every album, and as one string with its
 * colours in it the tape was laid out anew each time, every supporter of it. That froze the whole app for about 0.2 s on
 * a Pixel 5 at every new song, under the open player too (2027-01-01).
 */
@Composable
internal fun rememberTape(pieces: List<TickerPiece>, style: TextStyle): Tape {
    val measurer = rememberTextMeasurer(cacheSize = 0)
    return remember(pieces, style, measurer) {
        // The separator and the announcements come round many times.
        val laid = HashMap<TickerPiece, TextLayoutResult>()
        val texts = pieces.map { piece ->
            laid.getOrPut(piece) {
                measurer.measure(
                    text = piece.text,
                    style = when (piece.ink) {
                        TickerInk.NAME -> style.copy(fontWeight = FontWeight.SemiBold)
                        TickerInk.MESSAGE -> style.copy(fontStyle = FontStyle.Italic)
                        TickerInk.ANNOUNCEMENT, TickerInk.SEPARATOR -> style
                    },
                    softWrap = false,
                    maxLines = 1,
                )
            }
        }
        val baseline = texts.maxOfOrNull { it.firstBaseline } ?: 0f
        var x = 0
        var height = 0f
        val placed = pieces.mapIndexed { i, piece ->
            val text = texts[i]
            val top = baseline - text.firstBaseline
            height = maxOf(height, top + text.size.height)
            TapePiece(text, piece.ink, Offset(x.toFloat(), top)).also { x += text.size.width }
        }
        Tape(placed, width = x, height = kotlin.math.ceil(height).toInt(), spoken = pieces.joinToString("") { it.text })
    }
}

/**
 * [tape] twice in a row, for a seamless wrap, moved left by [offsetPx]. Colours are read as it is drawn and the offset as
 * its layer moves: neither lays anything out.
 */
@Composable
internal fun TapeLine(
    tape: Tape,
    ink: (TickerInk) -> Color,
    offsetPx: () -> Float,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier
            .semantics { text = AnnotatedString(tape.spoken) }
            .wrapContentWidth(align = AbsoluteAlignment.Left, unbounded = true)
            .graphicsLayer { translationX = -offsetPx() }
            .drawBehind {
                repeat(2) { copy ->
                    val start = Offset((copy * tape.width).toFloat(), 0f)
                    tape.pieces.forEach { drawText(it.text, color = ink(it.ink), topLeft = start + it.topLeft) }
                }
            }
            .layout { measurable, _ ->
                val nothing = measurable.measure(Constraints.fixed(0, 0))
                layout(tape.width * 2, tape.height) { nothing.place(0, 0) }
            },
    )
}
