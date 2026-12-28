package com.stash.feature.nowplaying.radio

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.stash.core.media.radio.InternetStation
import com.stash.core.media.radio.StationFilter
import com.stash.core.model.Broadcast
import com.stash.core.ui.components.SectionHeader
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.NowPlayingUiState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Draws the Live radio card and page to pictures beside the test results. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LiveRadioPicturesTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun picture(name: String, dark: Boolean = true, content: @Composable () -> Unit) {
        rule.setContent {
            StashTheme(darkTheme = dark) { Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() } }
        }
        rule.waitForIdle()
        rule.runOnUiThread {
            val view = rule.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
            File("build/test-results/testDebugUnitTest/pictures").apply { mkdirs() }.resolve("$name.png")
                .outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private val harbour = InternetStation("Harbour Jazz", "https://radio.example.org/1", "Jazz · Portugal · AAC")
    private val list = listOf(
        harbour,
        InternetStation("City Lights FM", "https://radio.example.org/2", "Pop · United Kingdom · MP3"),
        InternetStation("Radio Nord Klassik", "https://radio.example.org/3", "Classical · Germany · AAC+"),
        InternetStation("The Late Desk", "https://radio.example.org/4", "Talk · United States · MP3"),
        InternetStation("Onda Marina", "https://radio.example.org/5", "House · Spain · AAC"),
        InternetStation("Green Hill Folk", "https://radio.example.org/6", "Folk · Ireland · OGG"),
    )

    @Composable private fun Cards() = Column {
        val m = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)
        SectionHeader("Made for you")
        LiveRadioCard(LiveRadioCardState(), {}, m)
        LiveRadioCard(LiveRadioCardState(favourites = listOf("Harbour Jazz", "City Lights FM", "Onda Marina")), {}, m)
        LiveRadioCard(LiveRadioCardState(live = Broadcast("Harbour Jazz", "Nine Lanterns - Slow Tide", false)), {}, m)
        SectionHeader("Radios")
    }

    @Test fun `cards dark`() = picture("cards-dark") { Cards() }
    @Test fun `cards light`() = picture("cards-light", dark = false) { Cards() }

    @Composable private fun Page(live: Broadcast?) {
        val vm = mockk<LiveRadioViewModel>(relaxUnitFun = true) {
            every { online } returns MutableStateFlow(true)
            every { messages } returns MutableSharedFlow()
            every { favourites } returns MutableStateFlow(listOf(harbour))
            every { currentStation } returns MutableStateFlow(if (live != null) harbour else null)
            coEvery { stations(StationFilter.NAME, "") } returns list
        }
        LiveRadioScreen(NowPlayingUiState(broadcast = live), onBack = {}, viewModel = vm)
    }

    @Test fun `page dark`() = picture("page-dark") { Page(Broadcast("Harbour Jazz", "Nine Lanterns - Slow Tide", false)) }
    @Test fun `page light`() = picture("page-light", dark = false) { Page(null) }
}
