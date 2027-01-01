package com.stash.feature.nowplaying.radio

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.google.common.truth.Truth.assertThat
import com.stash.core.media.PlayerRepository
import com.stash.core.media.radio.InternetStation
import com.stash.core.media.radio.RadioFavourites
import com.stash.core.model.Broadcast
import com.stash.core.model.PlayerState
import com.stash.core.ui.theme.StashTheme
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Home's Live radio card: what it says, and that it knows it without asking anyone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class LiveRadioCardTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun `it says what it is, then the listener's own stations, then the one that is on, and opens the page`() {
        val state = mutableStateOf(LiveRadioCardState())
        var opened = 0
        rule.setContent { StashTheme { LiveRadioCard(state.value, onOpen = { opened++ }) } }
        rule.onNodeWithText("Live radio").assertIsDisplayed().assertHasClickAction()
        rule.onNodeWithText("Stations from around the world").assertIsDisplayed()

        rule.runOnIdle { state.value = LiveRadioCardState(favourites = listOf("Coast FM", "City FM")) }
        rule.onNodeWithText("Your stations: Coast FM, City FM").assertIsDisplayed()

        rule.runOnIdle { state.value = state.value.copy(live = Broadcast("Harbour Jazz", "Band - First", false)) }
        rule.onNodeWithText("Harbour Jazz").assertIsDisplayed()
        rule.onNodeWithText("Band - First").assertIsDisplayed()
        rule.onNodeWithText("Your stations", substring = true).assertDoesNotExist()

        rule.onNodeWithText("Harbour Jazz").performClick()
        rule.runOnIdle { assertThat(opened).isEqualTo(1) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `the card follows the player and the saved stations, and an unreadable list leaves it standing`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val playing = MutableStateFlow(PlayerState())
            val saved = MutableStateFlow(listOf("One", "Two", "Three", "Four").map { InternetStation(it, "https://radio.example.org/$it") })
            val player = mockk<PlayerRepository> { every { playerState } returns playing }
            val vm = LiveRadioCardViewModel(player, mockk { every { stations } returns saved })
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
            assertThat(vm.state.value).isEqualTo(LiveRadioCardState(null, listOf("One", "Two", "Three")))
            val live = Broadcast("Harbour Jazz", null, false)
            playing.value = PlayerState(broadcast = live)
            assertThat(vm.state.value.live).isEqualTo(live)

            val broken = mockk<RadioFavourites> { every { stations } returns flow { throw IllegalStateException("bad file") } }
            val without = LiveRadioCardViewModel(player, broken)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { without.state.collect {} }
            assertThat(without.state.value).isEqualTo(LiveRadioCardState(live, emptyList()))
        } finally {
            Dispatchers.resetMain()
        }
    }
}
