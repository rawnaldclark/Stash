package com.stash.feature.settings.equalizer

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.google.common.truth.Truth.assertThat
import com.stash.core.ui.theme.StashTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The switch for streamed songs, under Loudness normalization's: off for everyone, and without that one it does nothing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h800dp")
class StreamLoudnessRowTest {
    @get:Rule val rule = createComposeRule()

    private var state by mutableStateOf(LoudnessUiState())
    private val chosen = mutableListOf<Boolean>()

    private fun show() = rule.setContent {
        StashTheme(darkTheme = true) { StreamLoudnessRow(state = state, onChange = { chosen += it }) }
    }

    @Test fun `off until someone turns it on, by a tap anywhere on the row`() {
        show()
        rule.onNode(isToggleable()).assertIsOff().assertIsEnabled()
        rule.onNodeWithText("Streamed songs play at a consistent volume too. Loud ones get quieter.").assertIsDisplayed()
        rule.onNodeWithText("Even out streamed songs").performClick()
        assertThat(chosen).containsExactly(true)
        state = state.copy(streams = true)
        rule.onNode(isToggleable()).assertIsOn()
    }

    @Test fun `without Loudness normalization it shows off, says what it needs and can't be moved`() {
        state = LoudnessUiState(enabled = false, streams = true)
        show()
        rule.onNode(isToggleable()).assertIsOff().assertIsNotEnabled()
        rule.onNodeWithText("Turn on Loudness normalization first.").assertIsDisplayed()
        rule.onNodeWithText("Even out streamed songs").performClick()
        assertThat(chosen).isEmpty()
        // What was chosen for streams comes back with it.
        state = state.copy(enabled = true)
        rule.onNode(isToggleable()).assertIsOn()
    }
}
