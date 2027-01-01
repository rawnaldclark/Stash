package com.stash.core.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import com.stash.core.ui.theme.StashTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A question with more to say than the phone is tall: every word can be reached, and the buttons stay where they are. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h480dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StashAlertDialogTest {

    @get:Rule val rule = createComposeRule()

    private fun ask(lines: Int) = rule.setContent {
        StashTheme {
            StashAlertDialog(
                onDismissRequest = {},
                title = { Text("Delete \"Road trip\"?") },
                text = {
                    Column {
                        repeat(lines) { Text("Line $it of what goes and what stays.") }
                        Text("Unblock in Settings later.")
                    }
                },
                confirmButton = { TextButton(onClick = {}) { Text("Delete & Block") } },
                dismissButton = { TextButton(onClick = {}) { Text("Cancel") } },
            )
        }
    }

    @Test fun `the last words can be scrolled to, with both buttons still there`() {
        ask(lines = 40)
        rule.onNodeWithText("Unblock in Settings later.").assertIsNotDisplayed()
        rule.onNodeWithText("Unblock in Settings later.").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Delete & Block").assertIsDisplayed()
        rule.onNodeWithText("Cancel").assertIsDisplayed()
    }

    @Test fun `a short question shows all of it at once`() {
        ask(lines = 1)
        rule.onNodeWithText("Unblock in Settings later.").assertIsDisplayed()
        rule.onNodeWithText("Delete & Block").assertIsDisplayed()
    }
}
