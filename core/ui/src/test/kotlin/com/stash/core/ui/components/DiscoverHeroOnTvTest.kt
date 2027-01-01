package com.stash.core.ui.components

import android.app.Application
import android.content.pm.PackageManager
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.core.app.ApplicationProvider
import com.stash.core.ui.theme.StashTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Home's Daily Discover card under a TV's remote, which opened the card and never got to Play and "+" on it. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h800dp")
class DiscoverHeroOnTvTest {

    @get:Rule
    val rule = createComposeRule()

    private val did = mutableListOf<String>()

    private fun press(keys: List<Key>) = rule.onRoot().performKeyInput { keys.forEach { pressKey(it) } }

    @Test
    fun `right goes to Play, down to the plus, and left comes back to the card`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        lateinit var input: InputModeManager
        rule.setContent {
            input = LocalInputModeManager.current
            StashTheme(darkTheme = true) {
                DiscoverHeroCard(
                    label = "Updated daily",
                    title = "Daily Discover",
                    subtitle = "30 songs",
                    artUrl = null,
                    onPlay = { did += "play" },
                    onOpen = { did += "open" },
                    onCreateMix = { did += "new mix" },
                    modifier = Modifier.testTag("card"),
                )
            }
        }
        rule.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        rule.onNodeWithTag("card").performSemanticsAction(SemanticsActions.RequestFocus)
        rule.onNodeWithTag("card").assertIsFocused()

        press(listOf(Key.DirectionRight))
        rule.onNodeWithContentDescription("Play Daily Discover").assertIsFocused()
        press(listOf(Key.DirectionCenter, Key.DirectionDown))
        rule.onNodeWithContentDescription("Create a mix").assertIsFocused()
        press(listOf(Key.DirectionCenter, Key.DirectionUp))
        rule.onNodeWithContentDescription("Play Daily Discover").assertIsFocused()
        press(listOf(Key.DirectionLeft))
        rule.onNodeWithTag("card").assertIsFocused()
        press(listOf(Key.DirectionCenter))
        assertEquals(listOf("play", "new mix", "open"), did)
    }
}
