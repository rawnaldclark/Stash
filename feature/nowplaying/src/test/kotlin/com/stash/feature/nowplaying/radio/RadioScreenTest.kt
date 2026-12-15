package com.stash.feature.nowplaying.radio

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import com.stash.core.media.radio.InternetStation
import com.stash.core.media.radio.StationFilter
import com.stash.core.model.Broadcast
import com.stash.core.model.Track
import com.stash.core.ui.components.PlaylistInfo
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.NowPlayingUiState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class RadioScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val first = Track(id = 7, title = "First", artist = "Band")
    private val player = mutableStateOf(NowPlayingUiState(currentTrack = first, userPlaylists = listOf(PlaylistInfo(2, "Keepers", 1))))
    private val vm = mockk<RadioViewModel>(relaxUnitFun = true) {
        every { library } returns MutableStateFlow(RadioLibrary(emptyList(), emptyList(), emptyList(), emptySet()))
        every { messages } returns MutableSharedFlow()
        coEvery { stations(any(), any()) } returns emptyList()
    }

    private fun open() {
        rule.setContent {
            StashTheme { RadioScreen(player.value, {}, null, { false }, {}, vm) }
        }
    }

    @Test fun `changing tracks while picking a playlist keeps the tapped song`() {
        open()
        rule.onNodeWithContentDescription("Add First to a playlist").performClick()
        rule.runOnIdle { player.value = player.value.copy(currentTrack = first.copy(id = 8, title = "Next")) }
        // The modal sheet lives in a separate window. Exercise its click action directly in Robolectric.
        rule.onNodeWithText("Keepers").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        verify { vm.save(first, RadioSave.Playlist(2)) }
    }

    @Test fun `live radio opens the directory and tuning keeps community hidden when unavailable`() {
        val station = InternetStation("Coast FM", "https://radio.example.org/listen")
        coEvery { vm.stations(StationFilter.NAME, "") } returns listOf(station)
        open()
        rule.onNodeWithText("Live radio").performClick()
        rule.onNodeWithText("Coast FM").performClick()
        rule.waitForIdle()
        verify { vm.tuneIn(station) }
        rule.onNodeWithText("Community sessions").assertDoesNotExist()
    }

    @Test fun `find song searches the captured broadcast title and saves the confirmed version`() {
        player.value = player.value.copy(currentTrack = null, broadcast = Broadcast("FM", "Band - First", false))
        val match = first.copy(id = 0, youtubeId = "recordingId", album = "Debut", durationMs = 205000)
        coEvery { vm.findSong("Band - First") } returns listOf(match)
        open()
        rule.onNodeWithText("Find song").performClick()
        rule.runOnIdle { player.value = player.value.copy(broadcast = Broadcast("FM", "Band - Next", false)) }
        rule.mainClock.advanceTimeBy(800)
        rule.onNodeWithText("Debut", substring = true).assertIsDisplayed()
        rule.onNodeWithContentDescription("Save First to Liked Songs").assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        verify { vm.save(match, RadioSave.Liked) }
    }

    @Test fun `a stream without a title offers manual lookup and playlist selection`() {
        player.value = player.value.copy(currentTrack = null, broadcast = Broadcast("FM", null, false))
        coEvery { vm.findSong("First") } returns listOf(first)
        open()
        rule.onNodeWithText("Find song").performClick()
        rule.onNodeWithContentDescription("Song title or artist").performTextInput("First")
        rule.mainClock.advanceTimeBy(800)
        rule.onNodeWithContentDescription("Add First to a playlist").assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.OnClick)
        rule.onNodeWithText("Keepers").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        verify { vm.save(first, RadioSave.Playlist(2)) }
    }
}
