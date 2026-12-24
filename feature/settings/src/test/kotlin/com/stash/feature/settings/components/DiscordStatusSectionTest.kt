package com.stash.feature.settings.components

import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.prefs.DiscordStatusLine
import com.stash.core.data.prefs.DiscordStatusOptions
import com.stash.core.data.prefs.DiscordStatusVerb
import com.stash.feature.settings.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Discord card's rows as drawn: what they say now, and what choosing sends back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiscordStatusSectionTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val verbs = mutableListOf<DiscordStatusVerb>()
    private val lines = mutableListOf<DiscordStatusLine>()
    private val titles = mutableListOf<String>()

    private fun show(options: DiscordStatusOptions = DiscordStatusOptions()) = rule.setContent {
        DiscordStatusSection(options, onVerb = { verbs += it }, onLine = { lines += it }, onTitle = { titles += it })
    }

    private fun text(id: Int, vararg args: Any) = rule.onNodeWithText(context.getString(id, *args))

    @Test fun `untouched, it reads Listening to Stash`() {
        show()
        text(R.string.settings_discord_status_listening).assertExists()
        text(R.string.settings_discord_status_title_default).assertExists()
    }

    @Test fun `each choice says how the status will read, and picking one sends it back`() {
        show(DiscordStatusOptions(verb = DiscordStatusVerb.PLAYING, title = "my records"))
        text(R.string.settings_discord_status_line).performClick()
        text(R.string.settings_discord_status_reads_playing, "my records").assertExists()
        text(
            R.string.settings_discord_status_reads_playing,
            context.getString(R.string.settings_discord_status_example_song),
        ).performSemanticsAction(SemanticsActions.OnClick)
        rule.runOnIdle { assertThat(lines).containsExactly(DiscordStatusLine.SONG) }
    }

    @Test fun `the title reaches the caller on Save, not while it is typed`() {
        show(DiscordStatusOptions(title = "my records"))
        rule.onNodeWithText("my records").performClick()
        val field = rule.onNodeWithTag(DISCORD_TITLE_FIELD_TAG).assertTextContains("my records")
        field.performTextReplacement("the good stuff")
        assertThat(titles).isEmpty()
        text(R.string.settings_save).performClick()
        rule.runOnIdle { assertThat(titles).containsExactly("the good stuff") }
    }
}
