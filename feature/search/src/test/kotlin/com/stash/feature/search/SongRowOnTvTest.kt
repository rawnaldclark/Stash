package com.stash.feature.search

import android.app.Application
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.core.app.ApplicationProvider
import com.stash.core.ui.components.tvOkKeys
import com.stash.core.ui.theme.StashTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A search result under a TV's remote. Holding OK on one used to download it: the key slid onto the button inside the row. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SongRowOnTvTest {

    @get:Rule
    val rule = createComposeRule()

    private var played = 0
    private var downloaded = 0

    private fun show() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        lateinit var input: InputModeManager
        rule.setContent {
            input = LocalInputModeManager.current
            StashTheme(darkTheme = true) {
                Box(Modifier.tvOkKeys()) {
                    SongRow(
                        item = SearchResultItem(videoId = "v1", title = "A song", artist = "Someone", durationSeconds = 200.0),
                        isDownloading = false,
                        isDownloaded = false,
                        isPreviewLoading = false,
                        isPreviewPlaying = false,
                        onPlay = { played++ },
                        onStopPreview = {},
                        onDownload = { downloaded++ },
                    )
                }
            }
        }
        rule.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        rule.onNodeWithTag("SongRow").performSemanticsAction(SemanticsActions.RequestFocus)
        rule.onNodeWithTag("SongRow").assertIsFocused()
    }

    @Test
    fun `holding OK opens the menu and downloads nothing`() {
        show()
        rule.onNodeWithTag("SongRow").performKeyInput {
            keyDown(Key.DirectionCenter)
            advanceEventTime(1_500)
        }
        rule.waitForIdle()
        rule.onNodeWithText("Play next").assertIsDisplayed()
        assertEquals(0, downloaded)
        assertEquals(0, played)
    }

    @Test
    fun `right and OK download the song`() {
        show()
        rule.onNodeWithTag("SongRow").performKeyInput {
            pressKey(Key.DirectionRight)
            pressKey(Key.DirectionCenter)
        }
        assertEquals(1, downloaded)
        assertEquals(0, played)
    }
}
