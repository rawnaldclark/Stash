package com.stash.feature.home

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import com.stash.core.data.madeforyou.BotNow
import com.stash.core.data.madeforyou.BotRun
import com.stash.core.data.madeforyou.MadeForYou
import com.stash.core.data.madeforyou.MadePlaylistDeletes
import com.stash.core.data.prefs.StashBotPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.MusicSource
import com.stash.core.model.Playlist
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A press and hold on a playlist Stash Bot made, on Home: the menu Home's other cards have, with Delete, which asks first
 * and says when the playlist goes from every device. The card that starts a new playlist has no menu.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h851dp")
class OpusRailMenuTest {

    @get:Rule
    val rule = createComposeRule()

    private val playlists = MutableStateFlow(
        listOf(Playlist(id = 7, name = "Low Lamps", source = MusicSource.BOTH, sourceId = MadeForYou.SOURCE_PREFIX + "a1", trackCount = 25)),
    )
    private val making = MutableStateFlow<BotNow?>(null)
    private val bot = StashBotPreference.Fixed()
    private var asked = 0
    private val everywhere = " on all your devices."
    private var goesEverywhere = false
    private val deletes: MadePlaylistDeletes by lazy {
        mock {
            on { goesEverywhere(7L) } doReturn goesEverywhere
            onBlocking { delete(7L) } doReturn true
        }
    }
    private val opened = mutableListOf<Long>()
    private val played = mutableListOf<Long>()
    private val shared = mutableListOf<Long>()

    private fun show() {
        val music = mock<MusicRepository> { on { getAllPlaylists() } doReturn playlists }
        val run = mock<BotRun> { on { now } doReturn making }
        val model = OpusRailViewModel(music, run, bot, deletes)
        rule.setContent {
            MaterialTheme {
                OpusRail(onNew = { asked++ }, onOpen = { opened += it }, onPlay = { played += it }, onShare = { shared += it }, viewModel = model)
            }
        }
        rule.waitForIdle()
    }

    private fun holdCard() {
        rule.onNode(hasText("Low Lamps") and hasClickAction()).performTouchInput { longClick() }
        rule.waitForIdle()
    }

    /** A semantic click: Robolectric's pointer events never reach a sheet's or a dialog's window. */
    private fun tap(row: String) {
        rule.onNodeWithText(row).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
    }

    @Test fun `a press and hold opens the menu, and a tap still opens the playlist`() {
        show()
        holdCard()
        listOf("Open", "Play All", "Share playlist", "Delete playlist").forEach { rule.onNodeWithText(it).assertIsDisplayed() }
        assertEquals("a press and hold doesn't open it", emptyList<Long>(), opened)
        tap("Play All")
        assertEquals(listOf(7L), played)
        rule.onNodeWithText("Delete playlist").assertDoesNotExist()
        rule.onNode(hasText("Low Lamps") and hasClickAction()).performClick()
        rule.waitForIdle()
        assertEquals(listOf(7L), opened)
        holdCard()
        tap("Share playlist")
        assertEquals(listOf(7L), shared)
    }

    @Test fun `Delete asks first, and Cancel keeps the playlist`() {
        show()
        holdCard()
        tap("Delete playlist")
        rule.onNodeWithText("Delete “Low Lamps”?").assertIsDisplayed()
        rule.onNodeWithText(everywhere, substring = true).assertDoesNotExist()
        tap("Cancel")
        rule.onNodeWithText("Delete “Low Lamps”?").assertDoesNotExist()
        verifyBlocking(deletes, never()) { delete(any()) }
        holdCard()
        tap("Delete playlist")
        tap("Delete")
        verifyBlocking(deletes) { delete(7L) }
    }

    @Test fun `it says when the playlist goes from every device`() {
        goesEverywhere = true
        show()
        holdCard()
        tap("Delete playlist")
        rule.onNodeWithText(everywhere, substring = true).assertIsDisplayed()
    }

    @Test fun `the card that starts a new playlist has no menu`() {
        show()
        rule.onNode(hasText("New playlist") and hasClickAction()).assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
        assertNull(opened.firstOrNull())
    }

    @Test fun `before the first playlist it has a card of its own, that opens it`() {
        playlists.value = emptyList()
        show()
        rule.onNodeWithText("New playlist").assertDoesNotExist()
        rule.onNode(hasText("Stash Bot") and hasClickAction()).performClick()
        rule.waitForIdle()
        assertEquals(1, asked)
    }

    @Test fun `turned off in Settings, it has no card, and its playlists stay`() {
        runBlocking { bot.setEnabled(false) }
        val had = playlists.value
        playlists.value = emptyList()
        show()
        rule.onNodeWithText("Stash Bot").assertDoesNotExist()
        playlists.value = had
        rule.waitForIdle()
        rule.onNodeWithText("Stash Bot").assertIsDisplayed()
    }

    @Test fun `what it is making stands in the rail, and a tap goes back to it`() {
        making.value = BotNow("rainy Sunday", got = 7, of = 25)
        show()
        rule.onNodeWithText("Making it, 7 of 25").assertIsDisplayed()
        rule.onNode(hasText("rainy Sunday") and hasClickAction()).performClick()
        rule.waitForIdle()
        assertEquals(1, asked)
        assertEquals(emptyList<Long>(), opened)
        making.value = null
        rule.waitForIdle()
        rule.onNodeWithText("rainy Sunday").assertDoesNotExist()
    }
}
