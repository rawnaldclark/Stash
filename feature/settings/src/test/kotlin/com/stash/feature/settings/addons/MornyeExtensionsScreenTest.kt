package com.stash.feature.settings.addons

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.google.common.truth.Truth.assertThat
import com.stash.core.mornye.MornyeAccess
import com.stash.core.mornye.MornyeExtension
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Settings › Add-ons › Mornye extensions, drawn with the real strings: the one switch, Verify again, Forget, the notice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h2400dp")
class MornyeExtensionsScreenTest {
    @get:Rule val rule = createComposeRule()

    private fun extension(access: MornyeAccess, lossless: Boolean = false, enabled: Boolean = true) = MornyeExtension(
        key = "jio", name = "jio", displayName = "Jio", version = "1.0", description = "Finds songs.", enabled = enabled,
        playable = true, methods = listOf("searchTracks"), repository = "official", installedAt = 1,
        settings = JsonArray(emptyList()),
        qualityOptions = if (lossless) Json.parseToJsonElement("""[{"id":"FLAC","label":"FLAC"}]""") else JsonArray(emptyList()),
        globalActions = JsonArray(emptyList()), access = access,
    )

    private val verified = MornyeAccess("verification", verified = true, missing = emptyList(), ready = true)
    private val unverified = MornyeAccess("verification", verified = false, missing = emptyList(), ready = false)

    private fun show(
        x: MornyeExtension,
        open: Boolean = false,
        replaced: androidx.compose.runtime.MutableState<Boolean> = androidx.compose.runtime.mutableStateOf(false),
        onSwitched: (String, Boolean) -> Unit = { _, _ -> },
        onVerify: (String) -> Unit = {},
        onSignOut: (String) -> Unit = {},
        onResetSeen: () -> Unit = {},
    ) = rule.setContent {
        MaterialTheme {
            MornyeExtensionsContent(
                ui = MornyeExtensionsViewModel.Ui(loaded = true, installed = listOf(x)),
                panel = if (open) MornyeExtensionsViewModel.Panel(key = x.key, loading = false, access = x.access) else null,
                keyWasReplaced = replaced.value, onBack = {}, onSwitched = onSwitched, onVerify = onVerify, onUpdate = { _, _ -> },
                onTogglePanel = {}, onRemove = {}, onInstall = { _, _ -> }, onFromFile = {}, onRefresh = {},
                onAddRepository = {}, onRemoveRepository = {}, onEdit = { _, _ -> }, onSave = {}, onAction = {},
                onEditForm = { _, _ -> }, onSubmitForm = {}, onSignOut = onSignOut, onResetSeen = onResetSeen,
            )
        }
    }

    @Test fun `an extension that needs verifying has its Verify button and one switch that can switch it off`() {
        val switched = mutableListOf<Boolean>()
        show(extension(unverified), onSwitched = { _, on -> switched += on })
        rule.onNodeWithTag("mornye_verify_jio").assertExists()
        rule.onNodeWithTag("mornye_switch_jio").assertIsOn().performClick()
        assertThat(switched).containsExactly(false)
    }

    @Test fun `a verified extension offers Verify again and Forget`() {
        val forgotten = mutableListOf<String>()
        show(extension(verified), open = true, onSignOut = { forgotten += it })
        rule.onNodeWithText("Verify again").performScrollTo().assertExists()
        rule.onNodeWithText("Forget").performScrollTo().performClick()
        assertThat(forgotten).containsExactly("jio")
    }

    @Test fun `only a lossless extension says it keeps songs`() {
        show(extension(verified, lossless = false), open = true)
        rule.onNodeWithText("Plays songs, and keeps them when you download.").assertDoesNotExist()
    }

    @Test fun `a lossless extension says it keeps songs`() {
        show(extension(verified, lossless = true), open = true)
        rule.onNodeWithText("Plays songs, and keeps them when you download.").performScrollTo().assertExists()
    }

    @Test fun `the reset notice is a dialog that says OK once`() {
        var seen = 0
        val replaced = androidx.compose.runtime.mutableStateOf(true)
        show(extension(verified), replaced = replaced, onResetSeen = { seen++; replaced.value = false })
        rule.onNodeWithText("Extension sign-ins were reset").assertExists()
        rule.onNodeWithTag("mornye_reset_ok").performClick()
        assertThat(seen).isEqualTo(1)
        rule.onNodeWithText("Extension sign-ins were reset").assertDoesNotExist()
    }
}
