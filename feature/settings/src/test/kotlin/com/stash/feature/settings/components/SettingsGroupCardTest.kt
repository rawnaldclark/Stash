package com.stash.feature.settings.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertTopPositionInRootIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.stash.core.ui.theme.StashTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A settings card's dividers: one between two rows, and none for a row with nothing to show. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "mdpi")
class SettingsGroupCardTest {

    @get:Rule
    val rule = createComposeRule()

    private fun row(tag: String): @Composable () -> Unit = { Box(Modifier.fillMaxWidth().height(40.dp).testTag(tag)) }

    private fun card(vararg rows: @Composable () -> Unit) = rule.setContent {
        StashTheme { SettingsGroupCard(modifier = Modifier.testTag("card"), rows = rows.toList()) }
    }

    @Test fun `two rows have one divider between them`() {
        card(row("a"), row("b"))

        rule.onNodeWithTag("b").assertTopPositionInRootIsEqualTo(41.dp)
        rule.onNodeWithTag("card").assertHeightIsEqualTo(81.dp)
    }

    @Test fun `a last row with nothing to show gets no divider`() {
        card(row("a"), row("b"), { Column {} })

        rule.onNodeWithTag("card").assertHeightIsEqualTo(81.dp)
    }

    @Test fun `a row that draws nothing at all gets none either, wherever it is`() {
        card({}, row("a"), {}, row("b"))

        rule.onNodeWithTag("a").assertTopPositionInRootIsEqualTo(0.dp)
        rule.onNodeWithTag("b").assertTopPositionInRootIsEqualTo(41.dp)
        rule.onNodeWithTag("card").assertHeightIsEqualTo(81.dp)
    }

    @Test fun `a card of one row has no divider`() {
        card(row("a"))

        rule.onNodeWithTag("card").assertHeightIsEqualTo(40.dp)
    }
}
