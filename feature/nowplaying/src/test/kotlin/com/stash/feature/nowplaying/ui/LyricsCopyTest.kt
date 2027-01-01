package com.stash.feature.nowplaying.ui

import com.stash.data.lyrics.parser.LrcLine
import com.stash.data.lyrics.parser.TtmlGroup
import com.stash.data.lyrics.parser.TtmlLine
import com.stash.data.lyrics.parser.TtmlLyrics
import com.stash.data.lyrics.parser.TtmlSyllable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LyricsCopyTest {

    private val spicy = LyricsAttribution("Spicy Lyrics", null)

    @Test fun `plain lyrics keep their stanza breaks and lose stray blanks`() {
        val state = LyricsViewState.Plain("\n\nfirst  \r\nsecond\n\n\n\nthird\n\n")
        assertEquals("first\nsecond\n\nthird", lyricsCopyText(state))
    }

    @Test fun `line synced lyrics copy as text without timestamps`() {
        val lines = listOf(LrcLine(1000, "hello"), LrcLine(2500, "world"))
        val state = LyricsViewState.Synced(lines, plainFallback = "")
        assertEquals("hello\nworld", lyricsCopyText(state))
    }

    @Test fun `a long instrumental break stays as one blank line, a short gap does not`() {
        val lines = listOf(
            LrcLine(1_000, "one"), LrcLine(3_000, ""), LrcLine(4_000, "two"),   // 1 s gap: no break
            LrcLine(10_000, "three"), LrcLine(12_000, ""), LrcLine(30_000, "four"), // 18 s: a break
        )
        assertEquals("one\ntwo\nthree\n\nfour", lyricsCopyText(LyricsViewState.Synced(lines, "")))
    }

    @Test fun `word synced lyrics copy their lines, with a blank at an interlude`() {
        fun line(text: String, start: Long, end: Long) = TtmlLine(
            oppositeAligned = false,
            lead = TtmlGroup(listOf(TtmlSyllable(text, false, start, end)), start, end),
            background = emptyList(),
        )
        val ttml = TtmlLyrics(
            listOf(line("hello there", 1_000, 3_000), line("again", 4_000, 6_000), line("much later", 40_000, 42_000)),
            1_000, 42_000,
        )
        val state = LyricsViewState.Synced(emptyList(), "", syllables = ttml)
        assertEquals("hello there\nagain\n\nmuch later", lyricsCopyText(state))
    }

    @Test fun `the row being sung is the one the view lights, breaks counted`() {
        fun rowAt(state: LyricsViewState, ms: Long) = lyricsBodyFor(state).let { lyricsRows(it).getOrNull(lyricsRowAt(it, ms)) }
        val lines = LyricsViewState.Synced(listOf(LrcLine(1_000, "one"), LrcLine(4_000, ""), LrcLine(30_000, "two"), LrcLine(33_000, "three")), "")
        assertEquals(listOf("one", "one", "", "two", "three"), listOf(0L, 3_999L, 20_000L, 30_000L, 90_000L).map { rowAt(lines, it) })
        fun line(text: String, start: Long, end: Long) =
            TtmlLine(false, TtmlGroup(listOf(TtmlSyllable(text, false, start, end)), start, end), emptyList())
        val words = LyricsViewState.Synced(
            emptyList(), "", syllables = TtmlLyrics(listOf(line("first", 10_000, 12_000), line("second", 40_000, 42_000)), 10_000, 42_000),
        )
        assertEquals(listOf("", "first", "", "second"), listOf(2_000L, 11_000L, 20_000L, 41_000L).map { rowAt(words, it) })
        assertEquals("plain", rowAt(LyricsViewState.Plain("plain\nwords"), 60_000L))
    }

    @Test fun `credited lyrics are not copyable`() {
        val synced = LyricsViewState.Synced(listOf(LrcLine(1000, "hello")), "", attribution = spicy)
        val plain = LyricsViewState.Plain("hello", spicy)
        assertNull(lyricsCopyText(synced))
        assertNull(lyricsCopyText(plain))
        assertEquals(true, lyricsCopyBlocked(synced))
        assertEquals(LyricsCopyItem.Blocked, lyricsMenuItemsFor(plain, offsetMs = null, canSaveToFile = false).copy)
    }

    @Test fun `Unison lyrics are copyable, their terms don't bar it`() {
        val unison = LyricsAttribution("Unison", null, providerUrl = "https://unison.betterlyrics.org/song/x", termsBarCopy = false)
        val plain = LyricsViewState.Plain("hello", unison)
        assertEquals("hello", lyricsCopyText(plain))
        assertEquals(false, lyricsCopyBlocked(plain))
    }

    @Test fun `no lyrics, no copy entry`() {
        for (state in listOf(LyricsViewState.Loading, LyricsViewState.None, LyricsViewState.Instrumental, LyricsViewState.Error(true))) {
            assertNull(lyricsCopyText(state))
            assertEquals(LyricsCopyItem.Hidden, lyricsMenuItemsFor(state, offsetMs = null, canSaveToFile = false).copy)
        }
        assertEquals(
            LyricsCopyItem.Available,
            lyricsMenuItemsFor(LyricsViewState.Plain("x"), offsetMs = null, canSaveToFile = false).copy,
        )
    }

    @Test fun `rows follow the list items, plain lines included`() {
        assertEquals(listOf("a", "", "b"), lyricsRows(LyricsBody.Plain("a\r\n\nb")))
        assertEquals(listOf("one", "", "two"), lyricsRows(LyricsBody.Lines(listOf(LrcLine(0, "one"), LrcLine(1, ""), LrcLine(2, " two ")))))
        assertEquals(emptyList<String>(), lyricsRows(LyricsBody.Loading))
    }

    @Test fun `word synced rows match the renderer items, an interlude is a blank row`() {
        fun line(text: String, start: Long, end: Long) = TtmlLine(
            oppositeAligned = false,
            lead = TtmlGroup(listOf(TtmlSyllable(text, false, start, end)), start, end),
            background = emptyList(),
        )
        val ttml = TtmlLyrics(listOf(line("a", 5_000, 6_000), line("b", 7_000, 8_000), line("c", 30_000, 31_000)), 5_000, 31_000)
        // long intro dots, a, b, dots, c
        assertEquals(listOf("", "a", "b", "", "c"), ttmlRows(ttml))
    }

    @Test fun `a tap outside the range grows it to the tapped row`() {
        assertEquals(LineRange(3, 8), LineRange(3, 6).tapped(8))
        assertEquals(LineRange(1, 6), LineRange(3, 6).tapped(1))
    }

    @Test fun `a tap inside the range moves the nearer end`() {
        assertEquals(LineRange(4, 8), LineRange(2, 8).tapped(4))   // nearer the start
        assertEquals(LineRange(2, 6), LineRange(2, 8).tapped(6))   // nearer the end
        assertEquals(LineRange(2, 5), LineRange(2, 8).tapped(5))   // a tie moves the end
        assertEquals(LineRange(3, 6), LineRange(3, 6).tapped(3))   // an end tapped: unchanged
        assertEquals(LineRange(3, 6), LineRange(3, 6).tapped(6))
    }

    @Test fun `tapping the only selected row leaves selection`() {
        assertNull(LineRange(4, 4).tapped(4))
        assertEquals(LineRange(4, 5), LineRange(4, 4).tapped(5))
    }

    @Test fun `a drag range runs either way from where the press began`() {
        assertEquals(LineRange(2, 5), LineRange.between(2, 5))
        assertEquals(LineRange(2, 5), LineRange.between(5, 2))
        assertEquals(true, 3 in LineRange(2, 5))
        assertEquals(false, 6 in LineRange(2, 5))
    }

    private val rows = listOf("one", "two", "", "three", "four", "", "", "five")

    @Test fun `selected text keeps the break between verses inside the range`() {
        assertEquals("two\n\nthree", selectedText(rows, LineRange(1, 3)))
        assertEquals("one\ntwo\n\nthree\nfour\n\nfive", selectedText(rows, LineRange(0, 7)))
    }

    @Test fun `selected text drops a break at either edge of the range`() {
        assertEquals("three", selectedText(rows, LineRange(2, 3)))
        assertEquals("four", selectedText(rows, LineRange(4, 6)))
        assertEquals("three", selectedText(rows, LineRange(3, 3)))
    }

    @Test fun `selected text is clipped to the rows`() {
        assertEquals("five", selectedText(rows, LineRange(6, 40)))
        assertEquals("", selectedText(rows, LineRange(20, 30)))
    }

    @Test fun `the line count leaves breaks out`() {
        assertEquals(5, selectedLineCount(rows, LineRange(0, 7)))
        assertEquals(0, selectedLineCount(rows, LineRange(2, 2)))
        assertEquals(2, selectedLineCount(rows, LineRange(1, 3)))
    }

    @Test fun `selection state follows the rules`() {
        val sel = LyricsSelection(rows)
        assertEquals(false, sel.start(2))             // a break row can't start one
        assertEquals(false, sel.active)
        assertEquals(true, sel.start(3))
        sel.dragTo(1)
        assertEquals(LineRange(1, 3), sel.range)
        sel.dragTo(4)
        assertEquals(LineRange(3, 4), sel.range)
        sel.tap(7)
        assertEquals(LineRange(3, 7), sel.range)
        sel.selectAll()
        assertEquals(LineRange(0, 7), sel.range)
        sel.clear()
        assertEquals(false, sel.active)
        sel.start(0); sel.tap(0)
        assertEquals(false, sel.active)
    }
}
