package com.stash.feature.library.madeforyou

import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.madeforyou.Allowance
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.Opening
import com.stash.core.data.madeforyou.OpeningKind
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.Version
import com.stash.feature.library.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The small words of Stash Bot's page. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BotWordsTest {

    private val resources by lazy { RuntimeEnvironment.getApplication().resources }

    @Test fun `about how long that many songs run`() {
        assertThat(span(10, resources)).isEqualTo("37 min")
        assertThat(span(25, resources)).isEqualTo("1 h 32")
        assertThat(span(50, resources)).isEqualTo("3 h 05")
    }

    @Test fun `what is left says who it is for`() {
        assertThat(leftWords(Allowance(left = 3, of = 5, resetsAt = 0, free = true), resources)).isEqualTo("3 of 5 free this week")
        assertThat(leftWords(Allowance(left = 31, of = 40), resources)).isEqualTo("31 left this month")
    }

    @Test fun `only songs that are still in the playlist are counted as new in it`() {
        fun pick(title: String) = Pick(title, "Low", "", isNew = true)
        val v = Version("Low Lamps", "", listOf(pick("Words"), pick("Lullaby")), null, marks = setOf(pick("Words").key, pick("Lullaby").key, pick("Gone").key))
        assertThat(markedWords(v, resources)).isEqualTo("2 songs came in, marked below")
        assertThat(markedWords(v.copy(picks = listOf(pick("Words"))), resources)).isEqualTo("1 song came in, marked below")
        assertThat(markedWords(v.copy(marks = emptySet()), resources)).isNull()
    }

    @Test fun `an opening says what it is about`() {
        fun says(kind: OpeningKind) = openingWords(kind, "Soul", "August", resources)
        assertThat(OpeningKind.entries.map(::says)).containsExactly(
            "What I play after midnight", "Liked songs I've never played", "Soul I haven't touched since August", "Songs I liked and forgot about", "New songs like the ones on repeat",
        ).inOrder()
    }

    @Test fun `a notice says what came of it`() {
        assertThat(resources.getQuantityString(R.plurals.madeforyou_told_made, 25, 25)).isEqualTo("25 songs, made by Stash Bot")
        assertThat(resources.getQuantityString(R.plurals.madeforyou_told_changed, 1, 1)).isEqualTo("1 song, changed as you asked")
    }

    @Test fun `the openings make room for themselves, and step aside once something is typed`() {
        val none = ListeningSummary.Tile(0, emptyList())
        val read = ListeningSummary.Read(text = "Library: 100 songs.", songs = 100, liked = 100, plays = 1_000, since = "June", forgotten = none, onRepeat = none, skipped = none, artistsLately = emptyList())
        val state = MadeForYouUiState(stage = Stage.Ask, read = read, openings = List(3) { Opening("One $it", null, emptyList()) })
        assertThat(askNeed(state) - askNeed(state.copy(ask = "rain"))).isEqualTo(168.dp)
        assertThat(askNeed(state.copy(openings = emptyList()))).isEqualTo(askNeed(state.copy(ask = "rain")))
        assertThat(askNeed(state, text = 2f)).isEqualTo(askNeed(state) * 2) // large text takes its room from the record
    }
}
