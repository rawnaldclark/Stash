package com.stash.feature.nowplaying.session

import androidx.activity.ComponentActivity
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.model.listen.RoomMember
import com.stash.core.model.share.SharedTrack
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.R
import com.stash.feature.nowplaying.ui.FullArtTheme
import com.stash.feature.nowplaying.ui.NpInkLight
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The colour a session's name is laid out with in the player's top bar, under the real FullArtTheme. A content colour no
 * theme would use stands in for whatever is above the bar: the title must wear Now Playing's ink, never that.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionTopBarTitleTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val room = ListenTogetherState.InRoom(
        code = "R2YHWS55",
        url = "https://example.invalid/l/R2YHWS55",
        myId = "me",
        isHost = false,
        hostId = "mia",
        members = listOf(RoomMember("me", "Rawn"), RoomMember("mia", "Mia")),
        suggestions = emptyList(),
        track = SharedTrack("Xtal", "Aphex Twin"),
    )
    private val contentColor = Color(0xFF123456)
    private val viewModel = mockk<SessionRoomViewModel>(relaxed = true) {
        every { state } returns MutableStateFlow(SessionRoomViewModel.UiState())
    }

    private var appDark by mutableStateOf(true)
    private var fullArt by mutableStateOf(false)

    private fun show() {
        rule.setContent {
            StashTheme(darkTheme = appDark) {
                CompositionLocalProvider(LocalContentColor provides contentColor) {
                    FullArtTheme(on = fullArt) {
                        SessionTopBar(
                            room = room, playing = true, hasSong = true, fullArt = null, dismissDescription = "Close", onDismiss = {},
                            ui = rememberSessionUiState(), onSongOptions = {}, onToggleFullArt = {}, onEnd = {}, viewModel = viewModel,
                        )
                    }
                }
            }
        }
    }

    private fun titleColor(): Color {
        rule.waitForIdle()
        val layouts = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText(rule.activity.getString(R.string.private_hosted, "Mia"), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single().layoutInput.style.color
    }

    @Test
    fun `in the normal layout the title is white in a dark theme and plum-black in a light one`() {
        // Device-visible 2026-11-05: black on the dark ground (1.11:1), because nothing above the sheet gives a colour.
        show()
        assertEquals(Color.White, titleColor())
        appDark = false
        assertEquals(NpInkLight, titleColor())
    }

    @Test
    fun `under the name it says private and how many are here`() {
        show()
        rule.waitForIdle()
        rule.onNodeWithText(rule.activity.getString(R.string.private_mark), useUnmergedTree = true).assertExists()
        rule.onNodeWithText(rule.activity.getString(R.string.private_here, 2), substring = true, useUnmergedTree = true).assertExists()
        // Nobody is on the air here.
        rule.onNodeWithText(rule.activity.getString(R.string.room_live), useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `on Full art the title is white, in a dark app and in a light one`() {
        fullArt = true
        show()
        assertEquals(Color.White, titleColor())
        appDark = false
        assertEquals(Color.White, titleColor())
    }

    @Test
    fun `in a light theme the title follows Full art turning on and off`() {
        appDark = false
        show()
        assertEquals(NpInkLight, titleColor())
        fullArt = true
        assertEquals(Color.White, titleColor())
        fullArt = false
        assertEquals(NpInkLight, titleColor())
    }
}
