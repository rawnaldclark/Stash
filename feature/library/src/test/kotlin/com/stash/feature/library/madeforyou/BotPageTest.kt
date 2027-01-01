package com.stash.feature.library.madeforyou

import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.madeforyou.Allowance
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.Opening
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.Version
import com.stash.feature.library.record.Leaving
import com.stash.feature.library.record.cutOff
import com.stash.feature.library.record.nodeOf
import com.stash.feature.library.record.pass
import com.stash.feature.library.record.show
import com.stash.feature.library.record.words
import io.mockk.mockk
import io.mockk.verify
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Stash Bot's page itself: where the keyboard leaves it, where TalkBack stands through a swap and when a song goes, and the largest text (all three from a phone, Dec 27, 2026). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h1800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BotPageTest {

    @get:Rule
    val rule = createComposeRule()

    private val none = ListeningSummary.Tile(0, emptyList())
    private val read = ListeningSummary.Read(
        text = "Library: 100 songs.", songs = 100, liked = 100, plays = 1_000, since = "June",
        forgotten = none, onRepeat = none, skipped = none, artistsLately = emptyList(),
    )
    private val halah = Pick("Halah", "Mazzy Star", "", isNew = false, trackId = 1)
    private val lullaby = Pick("Lullaby", "Low", "", isNew = true)
    private val words = Pick("Words", "Low", "", isNew = true)
    private val alison = Pick("Alison", "Slowdive", "", isNew = true)
    private val made = Version("Low Lamps", "", listOf(halah, lullaby, alison), null)
    private val playlist = MadeForYouUiState(stage = Stage.Result, read = read, allowance = Allowance(3, 5, 0, true), free = true, versions = listOf(made), saved = true)
    private val actions = mockk<BotActions>(relaxed = true)

    @Test fun `the keyboard only says how tall it is while the page is there, and pushes other pages as before`() {
        val page = Leaving()
        page.here = false
        rule.show { page.Page { BotPage(playlist, actions, remember { Pacer(true) }, {}, {}) } }
        val before = page.adjust
        assertThat(before).isNotEqualTo(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        page.here = true
        rule.pass()
        assertThat(page.adjust).isEqualTo(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        page.here = false
        rule.pass()
        assertThat(page.adjust).isEqualTo(before)
    }

    @Test fun `through a swap TalkBack's button is the same one, and says what it does and what came`() {
        var state by mutableStateOf(playlist)
        rule.show { BotPage(state, actions, remember { Pacer(true) }, {}, {}) }
        val button = rule.nodeOf("Swap Lullaby for another song")
        val below = rule.nodeOf("Take out Alison")

        state = playlist.copy(swapping = lullaby.key)
        rule.pass()
        assertThat(rule.nodeOf("Finding another song for Lullaby")).isEqualTo(button)

        state = playlist.copy(versions = listOf(made, made.copy(picks = listOf(halah, words, alison), marks = setOf(words.key))), at = 1, rows = mapOf(words.key to lullaby.key))
        rule.pass()
        assertThat(rule.nodeOf("Swap Words for another song")).isEqualTo(button)
        assertThat(rule.nodeOf("Take out Alison")).isEqualTo(below)
        rule.onNodeWithContentDescription("Swap Words for another song", useUnmergedTree = true).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
    }

    @Test fun `with TalkBack on, its button stays when a song is taken out, and says which song is there now`() {
        val talkBack = shadowOf(RuntimeEnvironment.getApplication().getSystemService(AccessibilityManager::class.java))
        var state by mutableStateOf(playlist)
        rule.show { BotPage(state, actions, remember { Pacer(true) }, {}, {}) }
        // Without TalkBack the row just goes.
        rule.onNodeWithContentDescription("Take out Lullaby", useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnClick)
        verify { actions.drop(lullaby, stay = false) }
        talkBack.setTouchExplorationEnabled(true)
        rule.onNodeWithContentDescription("Take out Lullaby", useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnClick)
        verify { actions.drop(lullaby, stay = true) }

        val button = rule.nodeOf("Take out Lullaby")
        state = playlist.copy(versions = listOf(made.copy(picks = listOf(halah, alison))), rows = mapOf(alison.key to lullaby.key), movedUp = alison.key)
        rule.pass()
        assertThat(rule.nodeOf("Take out Alison")).isEqualTo(button)
        rule.onNodeWithContentDescription("Take out Alison", useUnmergedTree = true).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))

        // And the last one in the list goes: the song before it comes to the button.
        state = playlist.copy(versions = listOf(made.copy(picks = listOf(halah))), rows = mapOf(alison.key to lullaby.key, halah.key to lullaby.key), movedUp = halah.key)
        rule.pass()
        assertThat(rule.nodeOf("Take out Halah")).isEqualTo(button)
    }

    @Test fun `no word is cut off at the largest text`() {
        val ask = MadeForYouUiState(
            stage = Stage.Ask, read = read, allowance = Allowance(3, 5, 0, true), free = true,
            openings = listOf(Opening("What I play after midnight", null, emptyList()), Opening("Liked songs I've never played", null, emptyList())),
        )
        var state by mutableStateOf(playlist)
        rule.show(fontScale = 2f) { BotPage(state, actions, remember { Pacer(true) }, {}, {}) }
        assertThat(rule.words()).containsAtLeast("Ask Stash Bot for a change", "Low Lamps", "Shuffle", "Lullaby")
        assertThat(rule.cutOff()).isEmpty()

        state = playlist.copy(off = true)
        rule.pass()
        assertThat(rule.words()).contains("Turn on Stash Bot to ask for changes.")
        assertThat(rule.cutOff()).isEmpty()

        state = ask
        rule.pass()
        assertThat(rule.words()).containsAtLeast("Say it in your own words", "What I play after midnight", "Surprise me")
        assertThat(rule.cutOff()).isEmpty()
    }
}
