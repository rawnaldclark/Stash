package com.stash.feature.nowplaying.ui

import android.app.Application
import android.content.pm.PackageManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.stash.core.ui.theme.StashTheme
import com.stash.data.download.matching.ManualMatch
import com.stash.data.download.matching.ManualSearch
import com.stash.data.download.matching.ResyncCandidate
import com.stash.feature.nowplaying.BetterMatchViewModel
import com.stash.feature.nowplaying.R
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Where "Find a better match" has its search field: a TV's keyboard hides what's low on the screen, and stays up while typing.
 * And its first highlight: the versions come after the sheet, which opened with nothing to stand on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp")
class BetterMatchOnTvTest {

    @get:Rule
    val rule = createComposeRule()

    private val found = MutableStateFlow<ManualSearch?>(null)

    private fun open(tv: Boolean): Application {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, tv)
        val version = ManualMatch(
            candidate = ResyncCandidate(videoId = "a", title = "The album version", artist = "Radiohead", thumbnailUrl = null, durationSeconds = 290.0),
            isSong = true,
        )
        val viewModel = mockk<BetterMatchViewModel>(relaxed = true) {
            every { song } returns MutableStateFlow(null)
            every { search } returns found
            every { previewing } returns MutableStateFlow(null)
            every { previewLoadingId } returns MutableStateFlow(null)
            every { picking } returns MutableStateFlow(null)
            every { canRestoreOriginal } returns MutableStateFlow(false)
        }
        // A remote's mode, for the sheet's own window too: a row takes no highlight in a finger's.
        InstrumentationRegistry.getInstrumentation().setInTouchMode(!tv)
        rule.setContent { StashTheme(darkTheme = true) { BetterMatchSheet(viewModel, accent = Color.White, onDismiss = {}) } }
        rule.waitForIdle()
        found.value = ManualSearch(trackId = 1L, query = "", results = listOf(version))
        rule.waitForIdle()
        return app
    }

    /** Whether the search field is over the first version. */
    private fun fieldIsFirst(tv: Boolean): Boolean {
        val app = open(tv)
        val field = rule.onNodeWithText(app.getString(R.string.better_match_search_hint)).getUnclippedBoundsInRoot()
        return field.top < rule.onNodeWithText("The album version", substring = true).getUnclippedBoundsInRoot().top
    }

    @Test
    fun `on a TV the search field is over the versions`() = assertTrue(fieldIsFirst(tv = true))

    @Test
    fun `on a phone it stays under them`() = assertFalse(fieldIsFirst(tv = false))

    @Test
    fun `on a TV the first version has the highlight as soon as it's there`() {
        open(tv = true)
        rule.onNodeWithText("The album version", substring = true).assertIsFocused()
    }
}
