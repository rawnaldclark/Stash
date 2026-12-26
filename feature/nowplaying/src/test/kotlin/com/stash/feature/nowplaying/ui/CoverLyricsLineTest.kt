package com.stash.feature.nowplaying.ui

import com.google.common.truth.Truth.assertThat
import com.stash.data.lyrics.parser.TtmlGroup
import com.stash.data.lyrics.parser.TtmlLine
import com.stash.data.lyrics.parser.TtmlSyllable
import org.junit.Test

/** How the live line over the cover lights its words (ui/CoverLyricsLine). */
class CoverLyricsLineTest {
    private val dim = COVER_LYRIC_UPCOMING

    @Test fun `before a line starts every word waits`() {
        assertThat(evenWordLights(4, startMs = 10_000, nextMs = 14_000, positionMs = 9_000).toList()).containsExactly(dim, dim, dim, dim)
    }

    @Test fun `words light one after another, the one being sung part way`() {
        // 4 s to the next line, sung over 86 % of it: 860 ms a word.
        val lights = evenWordLights(4, startMs = 10_000, nextMs = 14_000, positionMs = 10_000 + 860 + 430)
        assertThat(lights[0]).isEqualTo(1f)
        assertThat(lights[1]).isWithin(0.01f).of(dim + (1f - dim) * 0.5f)
        assertThat(lights[2]).isEqualTo(dim)
        assertThat(lights[3]).isEqualTo(dim)
    }

    @Test fun `the whole line is lit a little before the next one starts`() {
        assertThat(evenWordLights(3, startMs = 0, nextMs = 4_000, positionMs = 3_500).toList()).containsExactly(1f, 1f, 1f)
    }

    @Test fun `a long gap after a line doesn't slow its words to a crawl`() {
        // 40 s to the next line (a break follows): the line is sung within 8 s, not 34.
        assertThat(evenWordLights(2, startMs = 0, nextMs = 40_000, positionMs = 7_000).toList()).containsExactly(1f, 1f)
    }

    @Test fun `the last line, with no line after it, still lights`() {
        assertThat(evenWordLights(2, startMs = 0, nextMs = null, positionMs = 8_000).toList()).containsExactly(1f, 1f)
    }

    @Test fun `no words, nothing to light`() {
        assertThat(evenWordLights(0, 0, 1_000, 500).toList()).isEmpty()
    }

    @Test fun `word-synced syllables light by their own times`() {
        val line = TtmlLine(
            oppositeAligned = false,
            lead = TtmlGroup(
                listOf(TtmlSyllable("Hel", true, 1_000, 1_200), TtmlSyllable("lo", false, 1_200, 1_600), TtmlSyllable("there", false, 2_000, 2_400)),
                1_000, 2_400,
            ),
            background = emptyList(),
        )
        val lights = syllableLights(line, 1_400)
        assertThat(lights[0]).isEqualTo(1f)
        assertThat(lights[1]).isWithin(0.01f).of(dim + (1f - dim) * 0.5f)
        assertThat(lights[2]).isEqualTo(dim)
    }
}
