package com.stash.feature.home

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** "Delete mix" on Home asks first, as every other playlist's delete does, and says that the songs stay. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h851dp")
class DeleteMixDialogTest {

    @get:Rule
    val rule = createComposeRule()

    private val taps = mutableListOf<String>()

    private fun show() {
        rule.setContent {
            MaterialTheme { DeleteMixDialog("Night drive", onDelete = { taps += "delete" }, onDismiss = { taps += "keep" }) }
        }
        rule.waitForIdle()
    }

    /** A semantic click: Robolectric's pointer events never reach a dialog's window. */
    private fun tap(button: String) {
        rule.onNodeWithText(button).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
    }

    @Test fun `it names the mix and says what stays`() {
        show()
        rule.onNodeWithText("Delete “Night drive”?").assertIsDisplayed()
        rule.onNodeWithText("Your songs, downloads and listening history stay.", substring = true).assertIsDisplayed()
        rule.onNodeWithText("on all your devices", substring = true).assertDoesNotExist()
    }

    @Test fun `Cancel keeps the mix and Delete deletes it`() {
        show()
        tap("Cancel")
        assertEquals(listOf("keep"), taps)
        tap("Delete")
        assertEquals(listOf("keep", "delete"), taps)
    }
}
