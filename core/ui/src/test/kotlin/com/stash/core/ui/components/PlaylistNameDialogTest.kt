package com.stash.core.ui.components

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.google.common.truth.Truth.assertThat
import com.stash.core.ui.theme.StashTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Naming a playlist, new or old: typing replaces the old name, a blank one can't be saved, a long one stops at the limit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaylistNameDialogTest {

    @get:Rule
    val rule = createComposeRule()

    private val saved = mutableListOf<String>()

    private fun show(initial: String = "") = rule.setContent {
        StashTheme {
            PlaylistNameDialog(title = "Rename Playlist", confirmLabel = "Rename", initialName = initial, onConfirm = { saved += it }, onDismiss = {})
        }
    }

    @Test
    fun theOldNameIsSelected_soTypingReplacesIt() {
        show("Road trip")
        rule.onNode(hasSetTextAction()).performTextInput(" Summer ")
        rule.onNodeWithText("Rename").performSemanticsAction(SemanticsActions.OnClick)
        assertThat(saved).containsExactly("Summer")
    }

    @Test
    fun aBlankNameCantBeSaved() {
        show("Road trip")
        rule.onNodeWithText("Rename").assertIsEnabled()
        rule.onNode(hasSetTextAction()).performTextClearance()
        rule.onNodeWithText("Rename").assertIsNotEnabled()
        rule.onNode(hasSetTextAction()).performTextInput("   ")
        rule.onNodeWithText("Rename").assertIsNotEnabled()
    }

    @Test
    fun aPastedNameStopsAtTheLimit() {
        show()
        rule.onNode(hasSetTextAction()).performTextReplacement("x".repeat(PLAYLIST_NAME_MAX + 50))
        rule.onNodeWithText("Rename").performSemanticsAction(SemanticsActions.OnClick)
        assertThat(saved.single()).hasLength(PLAYLIST_NAME_MAX)
    }
}
