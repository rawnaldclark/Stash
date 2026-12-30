package com.stash.feature.community

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp

/*
 * What Community does at the phone's largest text sizes: nothing here changes how it looks at the normal one.
 */

/** From this text size on, what stands beside a row's words goes under them: a name needs the whole width. */
internal const val LARGE_TEXT = 1.5f

/**
 * A title with its buttons beside it, [back] before it. When the text is so large that the title would be cut, it gets a
 * line of its own: under the buttons on a page (with a way [back]), over them in a section.
 */
@Composable
internal fun TitleBar(
    title: @Composable () -> Unit,
    buttons: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    back: @Composable () -> Unit = {},
) {
    Layout(contents = listOf(back, title, buttons), modifier = modifier) { (backs, titles, sides), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val width = constraints.maxWidth
        val before = backs.firstOrNull()?.measure(loose)
        val side = sides.single().measure(loose)
        val beside = (width - (before?.width ?: 0) - side.width).coerceAtLeast(0)
        val alone = titles.single().maxIntrinsicWidth(Constraints.Infinity) > beside
        val indent = if (alone && before != null) TITLE_INDENT.roundToPx() else 0
        val name = titles.single().measure(loose.copy(maxWidth = if (alone) (width - indent).coerceAtLeast(0) else beside))
        val bar = maxOf(before?.height ?: 0, side.height, if (alone) 0 else name.height)
        layout(width, if (alone) bar + name.height else bar) {
            val barY = if (alone && before == null) name.height else 0
            before?.placeRelative(0, barY + (bar - before.height) / 2)
            side.placeRelative(width - side.width, barY + (bar - side.height) / 2)
            when {
                !alone -> name.placeRelative(before?.width ?: 0, (bar - name.height) / 2)
                before == null -> name.placeRelative(0, 0)
                else -> name.placeRelative(indent, bar)
            }
        }
    }
}

/** From the edge of a page's title bar to a title on its own line: with the bar's own 4 dp and the title's, the page's 20. */
private val TITLE_INDENT = 12.dp

/**
 * [text] in a style its longest word fits the width in, so a long name isn't cut in two at a large text size: [style]
 * itself when it does, else as much smaller as it takes, down to the normal text size at the least.
 */
@Composable
internal fun WholeWords(text: AnnotatedString, style: TextStyle, content: @Composable (TextStyle) -> Unit) {
    val density = LocalDensity.current
    if (density.fontScale <= 1f) {
        content(style)
        return
    }
    val measurer = rememberTextMeasurer()
    BoxWithConstraints {
        val room = constraints.maxWidth
        val fitted = remember(text, style, room, density, measurer) {
            style.fitting(measurer.measure(text, style).multiParagraph.minIntrinsicWidth, room, density)
        }
        content(fitted)
    }
}

/** [this], or as much smaller as a word [widest] px wide needs to fit [room], never below its size at the normal text size. */
internal fun TextStyle.fitting(widest: Float, room: Int, density: Density): TextStyle {
    if (widest <= room || widest <= 0f) return this
    // In px and back: at a large text size the phone makes big text grow less than small text.
    val size = with(density) {
        val now = fontSize.toPx()
        // A hair under, so rounding never tips the word over the edge.
        (now * room / widest * 0.98f).coerceAtLeast(minOf(now, fontSize.value.dp.toPx())).toSp()
    }
    return copy(fontSize = size, lineHeight = size * (lineHeight.value / fontSize.value))
}
