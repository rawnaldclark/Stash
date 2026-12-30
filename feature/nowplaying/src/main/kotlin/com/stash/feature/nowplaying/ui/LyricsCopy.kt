package com.stash.feature.nowplaying.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import com.stash.feature.nowplaying.R

/*
 * Copying lyrics out of the lyrics view: the text to put on the clipboard (pure, unit-tested in
 * LyricsCopyTest) and the clipboard call itself.
 *
 * What is copied is what the view shows: plain text lines in order, no timestamps and no word
 * timing, a blank line where the view has a stanza or instrumental break (a run of blanks folds
 * into one), nothing appended.
 *
 * Provider terms: lyrics that carry a credit ([LyricsAttribution], today Spicy Lyrics only) come
 * under that provider's terms (§5, no redistribution; the same reason the app writes them to no
 * file and the cover's live bar doesn't show them), so they are not copyable: [lyricsCopyBlocked].
 * Every other source in the chain (LRCLIB, KuGou, Apple, YT Music, add-ons) has no terms noted in
 * the code that bar copying, and no credit to carry.
 */

/** Nothing to offer for these lyrics (still loading, none, instrumental, an error). */
internal fun lyricsHaveText(state: LyricsViewState): Boolean =
    state is LyricsViewState.Synced || state is LyricsViewState.Plain

/** True when the lyrics' provider's terms do not allow copying them out of the app. */
internal fun lyricsCopyBlocked(state: LyricsViewState): Boolean =
    lyricsHaveText(state) && lyricsAttributionOf(state)?.termsBarCopy == true

/** The whole lyrics as plain text, or null when there is nothing to copy or the provider forbids it. */
internal fun lyricsCopyText(state: LyricsViewState): String? {
    if (!lyricsHaveText(state) || lyricsCopyBlocked(state)) return null
    return tidy(lyricsRows(lyricsBodyFor(state))).takeIf { it.isNotBlank() }
}

/**
 * The rows the lyrics view lists for [body], one text per list item and in the same order, so a
 * list index is a row index. A blank row is a break (the view's ♪ row or interlude dots). A line is
 * copied as shown: the lead line (a line with only an adlib copies the adlib).
 */
internal fun lyricsRows(body: LyricsBody): List<String> = when (body) {
    is LyricsBody.Plain -> body.text.lines()
    is LyricsBody.Lines -> body.lines.map { it.text.trim() }
    is LyricsBody.Words -> ttmlRows(body.lyrics)
    else -> emptyList()
}

/** Which of [lyricsRows] is being sung at [positionMs]; the first in lyrics without times. */
internal fun lyricsRowAt(body: LyricsBody, positionMs: Long): Int = when (body) {
    is LyricsBody.Lines -> currentLineIndex(body.lines, positionMs)
    is LyricsBody.Words -> ttmlRowAt(body.lyrics, positionMs)
    else -> 0
}

/** A continuous run of selected rows, [start]..[end] inclusive. */
internal data class LineRange(val start: Int, val end: Int) {
    operator fun contains(index: Int): Boolean = index in start..end

    /**
     * A tap on [index] while selecting. Outside the range it grows to take the row in; inside it,
     * the nearer end moves to the row (the end, on a tie). The only selected row tapped again
     * leaves selection mode: null.
     */
    fun tapped(index: Int): LineRange? = when {
        index < start -> LineRange(index, end)
        index > end -> LineRange(start, index)
        start == end -> null
        index - start < end - index -> LineRange(index, end)
        else -> LineRange(start, index)
    }

    companion object {
        /** The range between two rows, whichever comes first. */
        fun between(a: Int, b: Int) = LineRange(minOf(a, b), maxOf(a, b))
    }
}

private fun clipped(rows: List<String>, range: LineRange): List<String> {
    val from = range.start.coerceAtLeast(0)
    val to = range.end.coerceAtMost(rows.lastIndex)
    return if (from > to) emptyList() else rows.subList(from, to + 1)
}

/** What Copy puts on the clipboard: the selected rows, a line each, with a blank where the view has a break. */
internal fun selectedText(rows: List<String>, range: LineRange): String = tidy(clipped(rows, range))

/** The "N lines" count: the sung rows in the range (breaks don't count). */
internal fun selectedLineCount(rows: List<String>, range: LineRange): Int =
    clipped(rows, range).count { it.isNotBlank() }

/** Trims every line, folds runs of blanks into one, and drops blanks at the start and end. */
internal fun tidy(lines: List<String>): String {
    val out = ArrayList<String>(lines.size)
    for (raw in lines) {
        val line = raw.trim()
        if (line.isEmpty() && (out.isEmpty() || out.last().isEmpty())) continue
        out += line
    }
    while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.lastIndex)
    return out.joinToString("\n")
}

/**
 * Puts [text] on the clipboard as plain text. Android 13 and later show their own clipboard
 * confirmation, so only older versions get the app's short toast ([toastRes]).
 */
internal fun copyLyricsToClipboard(context: Context, text: String, toastRes: Int) {
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.np_lyrics_clipboard_label), text)) ?: return
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, context.getString(toastRes), Toast.LENGTH_SHORT).show()
    }
}

internal val LYRICS_COPIED_ALL = R.string.np_lyrics_copied_all
internal val LYRICS_COPIED_LINE = R.string.np_lyrics_copied_line
