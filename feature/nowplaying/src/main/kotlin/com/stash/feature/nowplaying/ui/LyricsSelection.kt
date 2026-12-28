package com.stash.feature.nowplaying.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.R
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/*
 * Selecting a range of lyric lines to copy. [LyricsSelection] is the state (the rows the lyrics
 * view draws, and which of them are selected; the range rules live in LyricsCopy.kt's [LineRange]),
 * [lyricsSelectDrag] the long-press-then-drag gesture over the lyrics list, [lyricRowTouch] each
 * row's tap, and [LyricsSelectionBar] the bar pinned at the bottom while selecting.
 */

/** The selection over one lyrics body: [rows] are its list items in order (a blank row is a break). */
@Stable
internal class LyricsSelection(val rows: List<String>) {
    var range: LineRange? by mutableStateOf(null)
        private set

    /** The row the long-press began on; a drag runs from here. */
    private var dragAnchor = -1

    val active: Boolean get() = range != null

    fun isSelected(index: Int): Boolean = range?.contains(index) == true

    /** Starts at [index] (the long-press). False for a break row: nothing to select there. */
    fun start(index: Int): Boolean {
        if (rows.getOrNull(index).isNullOrBlank()) return false
        dragAnchor = index
        range = LineRange(index, index)
        return true
    }

    /** A tap while selecting: grows or shrinks the range, or leaves selection mode. */
    fun tap(index: Int) {
        range = range?.tapped(index.coerceIn(0, rows.lastIndex))
        if (range == null) dragAnchor = -1
    }

    /** The finger, still down after the long-press, is over [index]. */
    fun dragTo(index: Int) {
        if (dragAnchor < 0) return
        range = LineRange.between(dragAnchor, index.coerceIn(0, rows.lastIndex))
    }

    fun selectAll() {
        if (rows.isNotEmpty()) range = LineRange(0, rows.lastIndex)
    }

    fun clear() {
        range = null
        dragAnchor = -1
    }
}

/** Tap on a row: seeks, or while selecting moves the range. Long-press is offered to TalkBack as an action. */
@Composable
internal fun Modifier.lyricRowTouch(
    selection: LyricsSelection?,
    index: Int,
    rowText: String,
    /** The tap outside selection mode; null where a tap does nothing (plain lyrics have nothing to seek to). */
    onSeek: (() -> Unit)?,
): Modifier {
    val selecting = selection?.active == true
    val selected = selection?.isSelected(index) == true
    val tapLabel = if (selecting) stringResource(R.string.np_lyrics_select_extend) else LYRIC_LINE_CLICK_LABEL
    if (selection == null && onSeek == null) return this
    val pressLabel = stringResource(R.string.np_lyrics_select_action)
    val canStart = selection != null && rowText.isNotBlank()
    return this
        .tvFocusRing(color = npInk())
        .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            enabled = selecting || onSeek != null,
            onClickLabel = tapLabel,
        ) { if (selection != null && selection.active) selection.tap(index) else onSeek?.invoke() }
        .semantics {
            if (canStart) onLongClick(label = pressLabel) { selection?.start(index); true }
            if (selecting) this.selected = selected
        }
}

/**
 * The row's frame: the highlight behind a selected row, inset so it doesn't touch the screen edge,
 * with the text kept at the usual side padding.
 */
internal fun Modifier.lyricRowFrame(look: LyricsLook, selected: Boolean, vertical: Dp = look.lineGap): Modifier {
    val inset = LYRIC_HIGHLIGHT_INSET
    return this
        .padding(horizontal = inset)
        .then(
            if (selected) Modifier.background(look.ink.copy(alpha = SELECTED_FILL_ALPHA), RoundedCornerShape(14.dp))
            else Modifier,
        )
        .padding(horizontal = (look.sidePadding - inset).coerceAtLeast(0.dp), vertical = vertical)
}

/** The ink a selected row's text is drawn in: full, so a line that is normally dimmed stays legible. */
internal fun selectedInk(look: LyricsLook): Color = look.ink

private val LYRIC_HIGHLIGHT_INSET: Dp = 10.dp
private const val SELECTED_FILL_ALPHA = 0.2f

/**
 * Long-press a row to start selecting, keep the finger down and drag to extend the range line by
 * line; near the top or bottom edge the list scrolls under the finger. Works from the Initial
 * pass so that, once the long-press fires, the list's own scroll and the rows' taps see nothing
 * more of this touch. Before the long-press nothing is consumed: a normal scroll or tap goes on as usual.
 */
@Composable
internal fun Modifier.lyricsSelectDrag(listState: LazyListState, selection: LyricsSelection?): Modifier {
    if (selection == null) return this
    val haptics = LocalHapticFeedback.current
    return pointerInput(listState, selection) {
        val edgePx = EDGE_SCROLL_ZONE.toPx()
        val maxStepPx = EDGE_SCROLL_STEP.toPx()
        coroutineScope {
            var pointerY = 0f
            var lastIndex = -1
            var dragging by mutableStateOf(false)

            fun follow() {
                val i = listState.itemIndexAt(pointerY) ?: return
                if (i != lastIndex) {
                    lastIndex = i
                    selection.dragTo(i)
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                }
            }

            // While dragging, a finger in the top or bottom zone scrolls the list a little every frame.
            launch {
                snapshotFlow { dragging }.collectLatest { on ->
                    if (!on) return@collectLatest
                    while (true) {
                        withFrameNanos { }
                        val height = size.height.toFloat()
                        val step = when {
                            pointerY < edgePx -> -maxStepPx * ((edgePx - pointerY) / edgePx).coerceIn(0f, 1f)
                            pointerY > height - edgePx -> maxStepPx * ((pointerY - (height - edgePx)) / edgePx).coerceIn(0f, 1f)
                            else -> 0f
                        }
                        if (step != 0f) {
                            listState.scrollBy(step)
                            follow()
                        }
                    }
                }
            }

            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                // Held still for the long-press time? A move past the slop or a lift is a scroll or a tap.
                val notLongPress = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                    var cancelled = false
                    while (!cancelled) {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                        cancelled = change == null || change.isConsumed || change.changedToUpIgnoreConsumed() ||
                            (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                    }
                    true
                }
                if (notLongPress != null) return@awaitEachGesture
                val startIndex = listState.itemIndexAt(down.position.y) ?: return@awaitEachGesture
                if (!selection.start(startIndex)) return@awaitEachGesture
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                lastIndex = startIndex
                pointerY = down.position.y
                dragging = true
                try {
                    while (true) {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                        change.consume()
                        if (change.changedToUpIgnoreConsumed() || !change.pressed) break
                        pointerY = change.position.y
                        follow()
                    }
                } finally {
                    dragging = false
                }
            }
        }
    }
}

/** The index of the list item under [y] (in the list's own coordinates); above or below all of them, the nearest. */
private fun LazyListState.itemIndexAt(y: Float): Int? {
    val info = layoutInfo
    val items = info.visibleItemsInfo
    if (items.isEmpty()) return null
    // An item's offset is measured from the end of the top content padding.
    val top = items.first().offset + info.beforeContentPadding
    if (y < top) return items.first().index
    return (items.firstOrNull { y < it.offset + info.beforeContentPadding + it.size } ?: items.last()).index
}

private val EDGE_SCROLL_ZONE: Dp = 96.dp
private val EDGE_SCROLL_STEP: Dp = 14.dp

/** The bar pinned under the lyrics while selecting: count, Select all, Copy, and the close button. */
@Composable
internal fun LyricsSelectionBar(selection: LyricsSelection, modifier: Modifier = Modifier) {
    val range = selection.range ?: return
    val context = LocalContext.current
    val count = selectedLineCount(selection.rows, range)
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = StashTheme.extendedColors.elevatedSurface,
        shadowElevation = 8.dp,
        modifier = modifier.padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(start = 4.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = selection::clear) {
                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.np_lyrics_select_close))
            }
            Text(
                text = pluralStringResource(R.plurals.np_lyrics_selected_count, count, count),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier
                    .weight(1f)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
            TextButton(onClick = selection::selectAll) { Text(stringResource(R.string.np_lyrics_select_all)) }
            Spacer(Modifier.width(4.dp))
            val copyDescription = pluralStringResource(R.plurals.np_lyrics_copy_selected_cd, count, count)
            Button(
                onClick = {
                    val text = selectedText(selection.rows, range)
                    if (text.isNotBlank()) {
                        copyLyricsToClipboard(context, text, if (count == 1) LYRICS_COPIED_LINE else LYRICS_COPIED_ALL)
                    }
                    selection.clear()
                },
                enabled = count > 0,
                modifier = Modifier.semantics { contentDescription = copyDescription },
            ) { Text(stringResource(R.string.np_lyrics_select_copy)) }
        }
    }
}
