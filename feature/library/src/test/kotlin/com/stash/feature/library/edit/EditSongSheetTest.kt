package com.stash.feature.library.edit

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.stash.core.model.Track
import com.stash.core.ui.theme.StashTheme
import com.stash.data.download.files.CoverChoice
import com.stash.data.download.files.SongEditor
import io.mockk.coEvery
import io.mockk.mockk
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Edit details on the screen: Save doesn't scroll away, and closing the sheet doesn't lose what was typed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h851dp")
class EditSongSheetTest {

    @get:Rule
    val rule = createComposeRule()

    private val song = Track(id = 7, title = "Paper Lanterns (Official Video)", artist = "MiraVEVO", isDownloaded = true)
    private val details = SongEditor.Details(song, edited = true, hasFile = true)

    /** The room a phone has left above its keyboard; the covers row alone pushes the last fields out of it. */
    @Test fun `Save stays in reach with the covers and the keyboard on screen`() {
        val covers = OtherCovers.Found(listOf(CoverChoice("night", "Night Market"), CoverChoice("day", "Day Market")))
        rule.setContent {
            StashTheme {
                Box(Modifier.height(340.dp)) {
                    EditSongContent(EditForm(details, title = "Paper Lanterns", others = covers), {}, {}, {}, {}, {}, {}, {}, {}, {}, {})
                }
            }
        }
        rule.onNodeWithText("Put the original back").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Save").assertIsDisplayed().assertIsEnabled()
    }

    @Test fun `closing the sheet with a change on it asks first`() {
        val editor = mockk<SongEditor>()
        coEvery { editor.details(song) } returns details
        val viewModel = EditSongViewModel(editor, mockk(), mockk())
        rule.setContent { StashTheme { EditSongHost(viewModel) {} } }
        rule.runOnIdle { viewModel.open(song) }

        rule.onNodeWithContentDescription("Title").performTextReplacement("Paper Lanterns")
        closeSheet()
        rule.onNodeWithText("Discard your changes?").assertIsDisplayed()
        rule.onNodeWithContentDescription("Title").assertDoesNotExist()

        tap("Keep editing")
        rule.onNodeWithText("Discard your changes?").assertDoesNotExist()
        rule.onNodeWithContentDescription("Title").assertTextContains("Paper Lanterns")

        closeSheet()
        tap("Discard")
        rule.onNodeWithContentDescription("Title").assertDoesNotExist()
        assertThat(viewModel.form.value).isNull()

        // Nothing changed: it closes without a word.
        rule.runOnIdle { viewModel.open(song) }
        closeSheet()
        rule.onNodeWithText("Discard your changes?").assertDoesNotExist()
        assertThat(viewModel.form.value).isNull()
    }

    /** A tap beside the sheet: Material hides it, then asks to close it, as it does after a drag down. */
    private fun closeSheet() {
        rule.onNodeWithContentDescription("Close sheet").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
    }

    /** A semantic click: Robolectric's pointer events never reach a dialog's window. */
    private fun tap(button: String) {
        rule.onNodeWithText(button).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
    }
}
