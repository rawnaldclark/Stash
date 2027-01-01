package com.stash.feature.library.mixbuilder

import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.data.mix.MixRecipeForm
import com.stash.feature.library.record.Leaving
import com.stash.feature.library.record.cutOff
import com.stash.feature.library.record.pass
import com.stash.feature.library.record.show
import com.stash.feature.library.record.words
import io.mockk.mockk
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** New mix's page itself: where the keyboard leaves it, and the largest text (both from a phone, Dec 27, 2026). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h1800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MixBuilderPageTest {

    @get:Rule
    val rule = createComposeRule()

    private val actions = mockk<MixBuilderActions>(relaxed = true)
    private val start = MixBuilderUiState(
        form = MixRecipeForm(discoveryRatio = .5f, genreTags = setOf("dream pop")),
        tiles = listOf("dream pop" to 186, "trip-hop" to 94, "soul" to 1121, "psychedelic rock" to 0).map { (tag, songs) -> GenreTile(tag, songs, emptyList()) },
        fit = LibraryFit(186, emptyList()),
    )

    @Test fun `the keyboard only says how tall it is while the page is there`() {
        val page = Leaving()
        page.here = false
        rule.show { page.Page { MixBuilderPage(start, actions, {}, {}, {}, {}) } }
        val before = page.adjust
        assertThat(before).isNotEqualTo(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        page.here = true
        rule.pass()
        assertThat(page.adjust).isEqualTo(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        page.here = false
        rule.pass()
        assertThat(page.adjust).isEqualTo(before)
    }

    @Test fun `no word is cut off at the largest text, on any question or on the made mix`() {
        var state by mutableStateOf(start)
        rule.show(fontScale = 2f) { MixBuilderPage(state, actions, {}, {}, {}, {}) }
        val says = mapOf(
            MixStep.Genre to listOf("Psychedelic rock", "1,121 of yours", "All genres"),
            MixStep.Feel to listOf("Melancholy", "Energetic"),
            MixStep.When to listOf("Any time", "90s", "Exact years"),
            MixStep.Songs to listOf("Make the mix", "Most played", "Liked", "40 songs"),
        )
        for (step in MixStep.entries) {
            state = start.copy(step = step)
            rule.pass()
            assertWithMessage("$step").that(rule.words()).containsAtLeastElementsIn(says.getValue(step))
            assertWithMessage("$step").that(rule.cutOff()).isEmpty()
        }
        val songs = listOf("Halah", "Words", "Alison").mapIndexed { i, t -> MadeSong(i.toLong(), t, "Low", null, isNew = i == 2) }
        state = start.copy(made = MadeMix(recipeId = 1, name = "Dream pop Mix", moods = emptyList(), length = 40, playlistId = 9, songs = songs, done = true))
        rule.pass()
        assertThat(rule.words()).containsAtLeast("Dream pop Mix", "Shuffle", "Share", "All 3 that fit, of 40 · 1 new to you · refreshes on its own")
        assertThat(rule.cutOff()).isEmpty()
        // As long as it was asked to be: it says so, whether the search behind it is over or not.
        state = start.copy(made = state.made!!.copy(length = 3, done = false))
        rule.pass()
        assertThat(rule.words()).contains("3 songs · 1 new to you · refreshes on its own")
        assertThat(rule.cutOff()).isEmpty()
        state = start.copy(made = state.made!!.copy(length = 40))
        // Made in airplane mode: with songs of theirs, and with none that fit.
        for ((has, says) in listOf(songs.take(2) to "2 songs from your library · the rest once you're online", emptyList<MadeSong>() to "Change the picks")) {
            state = start.copy(made = state.made!!.copy(songs = has, done = false, waits = true))
            rule.pass()
            assertThat(rule.words()).contains(says)
            assertThat(rule.cutOff()).isEmpty()
        }
    }
}
