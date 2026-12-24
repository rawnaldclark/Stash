package com.stash.feature.home

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.stash.core.data.prefs.DISCOVER_CARD_KEY
import com.stash.core.model.MusicSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The order of the cards at the top of Home, Daily Discover and the listener's mixes, and the sheet that changes it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h851dp")
class HeroCardsTest {

    @get:Rule
    val rule = createComposeRule()

    private fun mix(id: Long, title: String) = HomeMix(id = id, title = title, artUrl = null, source = MusicSource.BOTH, trackCount = 10)
    private val calm = mix(3, "Calm")
    private val finds = mix(1, "Last.fm finds")
    private val run = mix(2, "Run")

    private fun keys(order: List<String>, discover: Boolean = true, mixes: List<HomeMix> = listOf(calm, finds, run)) =
        orderedHeroCards(discover, mixes, order).map { it.key }

    @Test fun `until they're reordered, Daily Discover leads and the mixes keep theirs`() {
        assertEquals(listOf(DISCOVER_CARD_KEY, "3", "1", "2"), keys(emptyList()))
        assertEquals(listOf("3", "1", "2"), keys(emptyList(), discover = false))
    }

    @Test fun `a saved order is followed, a mix made since comes last, and one that's gone leaves no gap`() {
        assertEquals(listOf("1", DISCOVER_CARD_KEY, "2", "3"), keys(listOf("1", "99", DISCOVER_CARD_KEY, "2")))
    }

    @Test fun `Daily Discover leads an order saved while it wasn't on Home`() {
        assertEquals(listOf(DISCOVER_CARD_KEY, "2", "3", "1"), keys(listOf("2", "3", "1")))
    }

    @Test fun `moving a card closes the others up behind it`() {
        val cards = listOf("a", "b", "c", "d")
        assertEquals(listOf("b", "c", "a", "d"), movedCard(cards, "a", 2))
        assertEquals(listOf("d", "a", "b", "c"), movedCard(cards, "d", 0))
        assertEquals(cards, movedCard(cards, "b", 1))
    }

    @Test fun `the sheet lists the cards, and TalkBack moves one a place at a time`() {
        var order by mutableStateOf(emptyList<String>())
        rule.setContent {
            MaterialTheme {
                ReorderCardsSheet(
                    cards = orderedHeroCards(discover = true, mixes = listOf(calm, finds), order = order),
                    discoverTitle = "Daily Discover",
                    onReorder = { order = it },
                    onDismiss = {},
                )
            }
        }
        rule.waitForIdle()
        listOf("Reorder cards", "Daily Discover", "Calm", "Last.fm finds").forEach { rule.onNodeWithText(it).assertIsDisplayed() }
        // The ends have one way to go
        assertEquals(listOf("Move Daily Discover down"), actionsOf("Daily Discover"))
        assertEquals(listOf("Move Calm up", "Move Calm down"), actionsOf("Calm"))
        move("Last.fm finds", "Move Last.fm finds up")
        assertEquals(listOf(DISCOVER_CARD_KEY, "1", "3"), order)
        move("Last.fm finds", "Move Last.fm finds up")
        assertEquals(listOf("1", DISCOVER_CARD_KEY, "3"), order)
        assertEquals(listOf("Move Last.fm finds down"), actionsOf("Last.fm finds"))
    }

    private fun actions(card: String) =
        rule.onNodeWithText(card).fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty()

    private fun actionsOf(card: String) = actions(card).map { it.label }

    private fun move(card: String, label: String) {
        val action = actions(card).single { it.label == label }
        rule.runOnUiThread { assertTrue(action.action()) }
        rule.waitForIdle()
    }
}
