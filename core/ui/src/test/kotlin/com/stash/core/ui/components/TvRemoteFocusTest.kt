package com.stash.core.ui.components

import android.app.Application
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.semantics.SemanticsActions
import androidx.test.core.app.ApplicationProvider
import com.stash.core.ui.theme.StashTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What a TV changes, and that a phone keeps what it had: the remote's highlight and the sliders' up and down. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TvRemoteFocusTest {

    @get:Rule
    val rule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun onTv() = shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)

    @Test fun `a phone is no TV`() = assertFalse(app.isTv())

    @Test fun `leanback makes a TV`() {
        onTv()
        assertTrue(app.isTv())
    }

    private fun ripple(): RippleConfiguration? {
        var seen: RippleConfiguration? = null
        rule.setContent { StashTheme(darkTheme = true) { seen = LocalRippleConfiguration.current } }
        rule.waitForIdle()
        return seen
    }

    @Test fun `a phone keeps Material's own ripple`() = assertEquals(RippleConfiguration(), ripple())

    @Test fun `a focused button stands out on a TV`() {
        onTv()
        assertEquals(0.3f, ripple()?.rippleAlpha?.focusedAlpha)
    }

    @Test fun `down on a slider moves on to the next control on a TV and leaves the value alone`() {
        onTv()
        var value by mutableFloatStateOf(0.5f)
        rule.setContent {
            StashTheme(darkTheme = true) {
                Column {
                    Slider(value = value, onValueChange = { value = it }, modifier = Modifier.testTag("slider").tvSliderNavigation())
                    Button(onClick = {}, modifier = Modifier.testTag("next")) { Text("Next") }
                }
            }
        }
        rule.onNodeWithTag("slider").performSemanticsAction(SemanticsActions.RequestFocus)
        rule.onNodeWithTag("slider").performKeyInput { pressKey(Key.DirectionDown) }
        rule.onNodeWithTag("next").assertIsFocused()
        assertEquals(0.5f, value)
    }
}
