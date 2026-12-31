package com.stash.feature.nowplaying.radio

import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextClearance
import com.google.common.truth.Truth.assertThat
import com.stash.core.media.radio.InternetStation
import com.stash.core.media.radio.StationFilter
import com.stash.core.model.Broadcast
import com.stash.core.model.Track
import com.stash.core.ui.components.ListenTogetherRole
import com.stash.core.ui.components.LocalListenTogetherRole
import com.stash.core.ui.components.PlaylistInfo
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.NowPlayingUiState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class LiveRadioScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val first = Track(id = 7, title = "First", artist = "Band")
    private val player = mutableStateOf(NowPlayingUiState(currentTrack = first, userPlaylists = listOf(PlaylistInfo(2, "Keepers", 1))))
    private val role = mutableStateOf(ListenTogetherRole.NONE)
    private val saved = MutableStateFlow<List<InternetStation>>(emptyList())
    private val active = MutableStateFlow<InternetStation?>(null)
    private val mode = MutableStateFlow(true)
    private val vm = mockk<LiveRadioViewModel>(relaxUnitFun = true) {
        every { online } returns mode
        every { messages } returns MutableSharedFlow()
        every { favourites } returns saved
        every { currentStation } returns active
        every { setFavourite(any(), any()) } answers {
            val station = firstArg<InternetStation>()
            saved.value = if (secondArg<Boolean>()) listOf(station) + saved.value
                else saved.value.filterNot { it.url == station.url }
        }
        coEvery { stations(any(), any()) } returns emptyList()
        coEvery { choices(any()) } returns emptyList()
    }

    private fun open() {
        rule.setContent {
            CompositionLocalProvider(LocalListenTogetherRole provides role.value) {
                StashTheme { LiveRadioScreen(player.value, onBack = { backs++ }, viewModel = vm) }
            }
        }
    }

    private var backs = 0

    /** Taps one of the search box's chips, brought into view first: the row scrolls. */
    private fun chip(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()

    @Test fun `the page is stations only, and a tap on one tunes in`() {
        val station = InternetStation("Coast FM", "https://radio.example.org/listen")
        coEvery { vm.stations(StationFilter.NAME, "") } returns listOf(station)
        open()
        rule.onNodeWithText("Coast FM").performClick()
        rule.waitForIdle()
        verify { vm.tuneIn(station) }
        // The song that plays has its own player: nothing about it here
        rule.onNodeWithText("First").assertDoesNotExist()
        rule.onNodeWithContentDescription("Back").performClick()
        rule.runOnIdle { assertThat(backs).isEqualTo(1) }
    }

    @Test fun `the first station's card comes into view above the list it was tapped in`() {
        val stations = List(30) { InternetStation("Station $it", "https://radio.example.org/$it") }
        coEvery { vm.stations(StationFilter.NAME, "") } returns stations
        // Tuning in takes a moment: the station is on only after the tap is over
        open()
        rule.onNodeWithText("Station 2").performClick()
        rule.waitForIdle()
        rule.runOnIdle {
            active.value = stations[2]
            player.value = player.value.copy(currentTrack = null, broadcast = Broadcast("Station 2", null, false))
        }
        rule.waitForIdle()
        rule.onNodeWithText("Find song").assertIsDisplayed()
        rule.onNodeWithContentDescription("Search stations by name").assertIsDisplayed()
    }

    @Test fun `Download mode hides the directory until Online mode is enabled`() {
        mode.value = false
        open()
        rule.onNodeWithText("Live radio needs Online mode.").assertIsDisplayed()
        rule.onNodeWithText("Favourites").assertDoesNotExist()
        coVerify(exactly = 0) { vm.stations(any(), any()) }
        coVerify(exactly = 0) { vm.choices(any()) }
        rule.runOnIdle { mode.value = true }
        rule.onNodeWithText("Popular stations").assertIsDisplayed()
        coVerify { vm.stations(StationFilter.NAME, "") }
        rule.runOnIdle { mode.value = false }
        rule.onNodeWithText("Popular stations").assertDoesNotExist()
    }

    @Test fun `pasting an HTTP stream explains the HTTPS rule`() {
        open()
        rule.onNodeWithContentDescription("Search stations by name").performTextInput("HTTP://radio.example.org/live")
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("Live radio only plays https links", substring = true).assertIsDisplayed()
    }

    @Test fun `the star adds and removes a station without starting playback`() {
        val coast = InternetStation("Coast FM", "https://radio.example.org/live")
        coEvery { vm.stations(StationFilter.NAME, "") } returns listOf(coast)
        open()
        rule.onNodeWithContentDescription("Add Coast FM to Favourites").assertIsOff().performClick()
        rule.onNodeWithContentDescription("Remove Coast FM from Favourites").assertIsOn()
        chip("Favourites")
        rule.onNodeWithText("Coast FM").assertIsDisplayed()
        rule.onNodeWithContentDescription("Remove Coast FM from Favourites").assertIsOn().performClick()
        rule.onNodeWithText("Tap the star beside a station to save it here.").assertIsDisplayed()
        chip("Name")
        rule.onNodeWithContentDescription("Add Coast FM to Favourites").assertIsOff()
        verify(exactly = 0) { vm.tuneIn(any()) }
    }

    @Test fun `favourites search and tune locally even when the directory is unavailable`() {
        val coast = InternetStation("Coast FM", "https://coast.example.org/live", "Jazz", hls = true)
        saved.value = listOf(coast, InternetStation("Other FM", "https://other.example.org/fm"))
        coEvery { vm.stations(StationFilter.NAME, "") } returns null
        open()
        chip("Favourites")
        rule.onNodeWithContentDescription("Search favourite stations").performTextInput("coast")
        rule.onNodeWithText("Other FM").assertDoesNotExist()
        rule.onNodeWithText("Coast FM").performClick()
        rule.waitForIdle()
        verify { vm.tuneIn(coast) }
        coVerify(exactly = 0) { vm.stations(StationFilter.FAVOURITES, any()) }
        coVerify(exactly = 0) { vm.choices(StationFilter.FAVOURITES) }
        chip("Name")
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("coast").assertDoesNotExist()
        coVerify(exactly = 0) { vm.stations(any(), "coast") }
    }

    @Test fun `the same stream stays starred across filters and a namesake stays hollow`() {
        val coast = InternetStation("Coast FM", "https://coast.example.org/live", "Jazz")
        saved.value = listOf(coast)
        coEvery { vm.choices(StationFilter.LANGUAGE) } returns listOf("English")
        coEvery { vm.stations(StationFilter.LANGUAGE, "English") } returns listOf(
            coast.copy(detail = "English"),
            coast.copy(url = "https://other.example.org/live", detail = "English"),
        )
        open()
        chip("Language")
        rule.onNodeWithText("English").performClick()
        rule.onNodeWithContentDescription("Remove Coast FM from Favourites").assertIsOn()
        rule.onNodeWithContentDescription("Add Coast FM to Favourites").assertIsOff()
        chip("Favourites")
        rule.onNodeWithText("Coast FM").assertIsDisplayed()
        rule.onNodeWithText("Jazz").assertIsDisplayed()
    }

    @Test fun `the playing card stars the station independently of track changes`() {
        val coast = InternetStation("Coast FM", "https://radio.example.org/live")
        active.value = coast
        player.value = player.value.copy(currentTrack = null, broadcast = Broadcast("Coast FM", "First", false))
        open()
        rule.onNodeWithContentDescription("Add Coast FM to Favourites").performClick()
        rule.runOnIdle { player.value = player.value.copy(broadcast = Broadcast("Coast FM", "Next", false)) }
        rule.onNodeWithContentDescription("Remove Coast FM from Favourites").assertIsOn()
        verify { vm.setFavourite(coast, true) }
        verify(exactly = 0) { vm.tuneIn(any()) }
    }

    @Test fun `each blank category shows its own choices and tapping one lists matching stations`() {
        val filters = listOf(
            Triple("Genre", StationFilter.GENRE, "Jazz"),
            Triple("Country", StationFilter.COUNTRY, "Canada"),
            Triple("Language", StationFilter.LANGUAGE, "English"),
        )
        coEvery { vm.stations(StationFilter.NAME, "") } returns
            listOf(InternetStation("Popular FM", "https://radio.example.org/top"))
        for ((_, filter, value) in filters) {
            coEvery { vm.choices(filter) } returns listOf(value)
            coEvery { vm.stations(filter, value) } returns
                listOf(InternetStation("$value FM", "https://radio.example.org/$value"))
        }
        open()
        rule.onNodeWithText("Popular FM").assertIsDisplayed()
        for ((label, filter, value) in filters) {
            chip(label)
            rule.onNodeWithText("Popular FM").assertDoesNotExist()
            rule.onNodeWithText(value).assertIsDisplayed().performClick()
            rule.onNodeWithText("$value FM").assertIsDisplayed()
            coVerify(exactly = 0) { vm.stations(filter, "") }
        }
        chip("Name")
        rule.onNodeWithContentDescription("Search stations by name").assertIsFocused()
        rule.onNodeWithText("Popular FM").assertIsDisplayed()
    }

    @Test fun `typing a name and switching filters searches the active field and clearing restores browsing`() {
        coEvery { vm.stations(StationFilter.NAME, "Jazz") } returns listOf(InternetStation("Jazz FM", "https://fm.example.org"))
        coEvery { vm.stations(StationFilter.GENRE, "Jazz") } returns listOf(InternetStation("Blue Note", "https://blue.example.org"))
        coEvery { vm.choices(StationFilter.GENRE) } returns listOf("Rock")
        open()
        chip("Name")
        rule.onNodeWithContentDescription("Search stations by name").assertIsFocused().performTextInput("Jazz")
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("Jazz FM").assertIsDisplayed()
        chip("Genre")
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("Jazz FM").assertDoesNotExist()
        rule.onNodeWithText("Blue Note").assertIsDisplayed()
        rule.onNodeWithContentDescription("Jazz, news, sports…").performTextClearance()
        rule.onNodeWithText("Rock").assertIsDisplayed()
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

    @Test fun `a station that doesn't answer offers itself again, and no song to find`() {
        val coast = InternetStation("Coast FM", "https://radio.example.org/live")
        active.value = coast
        player.value = player.value.copy(currentTrack = null, broadcast = Broadcast("Coast FM", null, true))
        open()
        rule.onNodeWithText("Find song").assertDoesNotExist()
        rule.onNodeWithText("Try again").performClick()
        verify { vm.tuneIn(coast) }
    }

    @Test fun `in someone's session it says so and asks the directory nothing`() {
        role.value = ListenTogetherRole.GUEST
        open()
        rule.onNodeWithText("Leave the session you're in to listen to live radio.").assertIsDisplayed()
        rule.onNodeWithText("Favourites").assertDoesNotExist()
        coVerify(exactly = 0) { vm.stations(any(), any()) }
        coVerify(exactly = 0) { vm.choices(any()) }
    }

    /** The page on a TV, which has no touch: that's what lets a row hold the highlight. */
    private fun openOnTv() {
        shadowOf(rule.activity.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        lateinit var input: InputModeManager
        rule.setContent {
            input = LocalInputModeManager.current
            CompositionLocalProvider(LocalListenTogetherRole provides role.value) {
                StashTheme { LiveRadioScreen(player.value, onBack = { backs++ }, viewModel = vm) }
            }
        }
        rule.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
    }

    @Test fun `on a TV the highlight stays on the station that was picked`() {
        val stations = List(30) { InternetStation("Station $it", "https://radio.example.org/$it") }
        coEvery { vm.stations(StationFilter.NAME, "") } returns stations
        openOnTv()
        rule.onNodeWithText("Station 2").performSemanticsAction(SemanticsActions.RequestFocus).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        verify { vm.tuneIn(stations[2]) }
        rule.runOnIdle {
            active.value = stations[2]
            player.value = player.value.copy(currentTrack = null, broadcast = Broadcast("Station 2", null, false))
        }
        rule.waitForIdle()
        rule.onNode(isFocused()).assertTextContains("Station 2")
    }

    @Test fun `on a TV a picked genre hands the highlight to its first station`() {
        val jazz = List(3) { InternetStation("Jazz $it", "https://radio.example.org/jazz$it") }
        coEvery { vm.choices(StationFilter.GENRE) } returns listOf("Blues", "Jazz")
        coEvery { vm.stations(StationFilter.GENRE, "Jazz") } returns jazz
        openOnTv()
        chip("Genre")
        rule.onNodeWithText("Jazz").performSemanticsAction(SemanticsActions.RequestFocus).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        rule.onNode(isFocused()).assertTextContains("Jazz 0")
    }
}
