package com.stash.feature.community

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.model.community.CommunityPost
import com.stash.core.model.community.LiveSession
import com.stash.core.model.community.Station
import com.stash.core.ui.ambient.Ground
import com.stash.core.ui.ambient.contrastRatio
import org.junit.Test

/** Front row's rules: its order, its sentences, its words lighting up, and its cover never costing the text its contrast. */
class FrontRowUiTest {
    private fun post(n: Int) = CommunityPost(id = "POST000$n", kind = "playlist", title = "t$n", name = "Maya", count = 4, createdAt = 0, up = 9 - n, down = 0)
    private fun live(id: String, following: Boolean = false, full: Boolean = false, mine: Boolean = false) =
        LiveSession(station = Station(id = id, name = id, following = following, mine = mine), room = "ROOM$id", full = full)

    private fun List<FrontItem>.ids() = map { it.id }

    // -- Who stands in it, and in which order -----------------------------------------------------------------

    @Test fun `a station leads, three posts, the second station, then the rest`() {
        val row = frontRow(List(8) { post(it) }, listOf(live("A"), live("B"), live("C")))
        assertThat(row.ids()).containsExactly("lA", "pPOST0000", "pPOST0001", "pPOST0002", "lB", "pPOST0003", "pPOST0004").inOrder()
    }

    @Test fun `a station you follow leads, whoever is ranked over it`() {
        assertThat(frontRow(listOf(post(0)), listOf(live("A"), live("B", following = true))).ids()).containsExactly("lB", "pPOST0000", "lA").inOrder()
    }

    @Test fun `a full session and your own aren't in it`() {
        assertThat(frontRow(listOf(post(0)), listOf(live("A", full = true), live("B", mine = true), live("C"))).ids()).containsExactly("lC", "pPOST0000").inOrder()
    }

    @Test fun `a quiet week is what there is, and nothing is nothing`() {
        assertThat(frontRow(listOf(post(0)), emptyList()).ids()).containsExactly("pPOST0000")
        assertThat(frontRow(emptyList(), listOf(live("A"))).ids()).containsExactly("lA")
        assertThat(frontRow(emptyList(), emptyList())).isEmpty()
    }

    @Test fun `the page's holds what shows at once`() {
        val row = frontRow(List(8) { post(it) }, listOf(live("A"), live("B")), PAGE_FRONT_POSTS, PAGE_FRONT_LIVE)
        assertThat(row).hasSize(1 + FRONT_NEXT)
    }

    @Test fun `the next three go round, without the one in front`() {
        val row = frontRow(List(5) { post(it) }, emptyList())
        assertThat(row.nextAfter(0).ids()).containsExactly("pPOST0001", "pPOST0002", "pPOST0003").inOrder()
        assertThat(row.nextAfter(4).ids()).containsExactly("pPOST0000", "pPOST0001", "pPOST0002").inOrder()
        // Fewer than three others: each once.
        assertThat(row.take(2).nextAfter(1).ids()).containsExactly("pPOST0000")
        assertThat(row.take(1).nextAfter(0)).isEmpty()
    }

    @Test fun `one that has left the row gives its place to the first`() {
        val row = frontRow(List(3) { post(it) }, emptyList())
        assertThat(row.frontIndex("pPOST0002")).isEqualTo(2)
        assertThat(row.frontIndex("lGONE")).isEqualTo(0)
        assertThat(row.frontIndex(null)).isEqualTo(0)
    }

    @Test fun `it moves on by itself only while nobody and nothing asks it not to`() {
        assertThat(movesOn(size = 3, active = true, still = false, touched = false, talkBack = false)).isTrue()
        assertThat(movesOn(size = 1, active = true, still = false, touched = false, talkBack = false)).isFalse()
        assertThat(movesOn(size = 3, active = false, still = false, touched = false, talkBack = false)).isFalse()
        assertThat(movesOn(size = 3, active = true, still = true, touched = false, talkBack = false)).isFalse()
        assertThat(movesOn(size = 3, active = true, still = false, touched = true, talkBack = false)).isFalse()
        assertThat(movesOn(size = 3, active = true, still = false, touched = false, talkBack = true)).isFalse()
    }

    // -- Sentences --------------------------------------------------------------------------------------------

    @Test fun `a sentence keeps its names apart from its words, in whatever order a language puts them`() {
        assertThat(sentence("%1\$s made %2\$s", "Maya", "Late night drive"))
            .containsExactly(Piece("Maya", true), Piece(" made ", false), Piece("Late night drive", true)).inOrder()
        assertThat(sentence("%2\$s von %1\$s", "Maya", "Late night drive"))
            .containsExactly(Piece("Late night drive", true), Piece(" von ", false), Piece("Maya", true)).inOrder()
        assertThat(sentence("You made %s.", "x")).containsExactly(Piece("You made ", false), Piece("x", true), Piece(".", false)).inOrder()
        // A title that looks like a placeholder stays a title.
        assertThat(sentence("%1\$s made %2\$s", "Maya", "%1\$s").plain()).isEqualTo("Maya made %1\$s")
    }

    // -- Words lighting up ------------------------------------------------------------------------------------

    @Test fun `the words cover the whole sentence, each with the space after it`() {
        val text = "Maya made  Late night"
        val words = wordRanges(text)
        assertThat(words.map { text.substring(it) }).containsExactly("Maya ", "made  ", "Late ", "night").inOrder()
        assertThat(wordRanges("")).isEmpty()
    }

    @Test fun `words light up one after another, and all are lit at the end`() {
        assertThat(wordLight(0, WORD_FIRST_MS.toFloat())).isEqualTo(0f)
        assertThat(wordLight(0, WORD_FIRST_MS + 200f)).isGreaterThan(wordLight(1, WORD_FIRST_MS + 200f))
        val whole = lightMs(6).toFloat()
        for (i in 0 until 6) assertThat(wordLight(i, whole)).isEqualTo(1f)
        assertThat(wordLight(5, whole - 100f)).isLessThan(1f)
        assertThat(lightMs(0)).isEqualTo(0)
    }

    // -- The cover's fade -------------------------------------------------------------------------------------

    private fun List<Pair<Float, Float>>.at(y: Float): Float {
        val i = indexOfLast { it.first <= y }.coerceIn(0, size - 2)
        val (from, a) = this[i]
        val (to, b) = this[i + 1]
        return a + (b - a) * ((y - from) / (to - from))
    }

    @Test fun `the cover is gone at the bottom, and on Home at the top too, and whole in between`() {
        for (top in StageTop.entries) {
            val fade = artFade(height = 408f, textTop = 230f, dp = 1f, top = top)
            assertThat(fade.first().first).isEqualTo(0f)
            assertThat(fade.last()).isEqualTo(1f to 0f)
            assertThat(fade.first().second).isWithin(0.001f).of(top.from)
            assertThat(fade.maxOf { it.second }).isGreaterThan(0.95f)
            assertThat(fade.map { it.first }).isInOrder()
            assertThat(fade.all { it.second in 0f..1f }).isTrue()
        }
        assertThat(artFade(0f, 0f, 1f, StageTop.HEADER)).hasSize(2)
    }

    @Test fun `text on a cover reads over the worst one, a white cover on the dark themes and a black one on the light`() {
        val height = 408f
        for (ground in Ground.entries) {
            val worst = if (ground.isLight) Color.Black else Color.White
            for (lines in 1..3) {
                // As Front row lays it out: the small line, the sentence, what it is, then the buttons, at the bottom.
                val textTop = height - 4 - (18 + 4 + 34 * lines + 4 + 20 + 14 + 52)
                val fade = artFade(height, textTop, dp = 1f, top = StageTop.HEADER)
                fun behind(y: Float) = worst.copy(alpha = fade.at(y / height)).compositeOver(ground.background)
                fun contrast(ink: Color, y: Float) = behind(y).let { contrastRatio(ink.compositeOver(it), it) }
                val where = "$ground, $lines lines"
                assertWithMessage("$where, the small line").that(contrast(ground.text, textTop)).isAtLeast(4.5)
                assertWithMessage("$where, the quiet words").that(contrast(ground.text.copy(alpha = QUIET_WORDS_ALPHA), textTop + 22)).isAtLeast(4.5)
                assertWithMessage("$where, what it is").that(contrast(ground.textSecondary, textTop + 26 + 34 * lines)).isAtLeast(4.5)
            }
        }
    }
}
