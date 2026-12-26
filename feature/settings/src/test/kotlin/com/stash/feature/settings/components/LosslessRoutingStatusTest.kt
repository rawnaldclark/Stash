package com.stash.feature.settings.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.google.common.truth.Truth.assertThat
import com.stash.data.download.lossless.PlayOrder
import com.stash.data.download.lossless.RoutingRow
import com.stash.data.download.lossless.RoutingState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Settings › Lossless sources' routing rows and their Change order button (#1112): the rows are in
 * the play order, which is dragged on Settings › Add-ons, so the button takes the listener there
 * whenever more than one path is set up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LosslessRoutingStatusTest {

    @get:Rule
    val rule = createComposeRule()

    private val qobuz = RoutingRow(PlayOrder.QOBUZ, "Your Qobuz account", "listener@example.com", RoutingState.CONNECTED)
    private val qobuzNone = RoutingRow(PlayOrder.QOBUZ, "Your Qobuz account", "not connected", RoutingState.NOT_CONFIGURED)
    private val tidal = RoutingRow(PlayOrder.TIDAL, "Tidal", "configured", RoutingState.CONFIGURED)
    private val tidalOff = RoutingRow(PlayOrder.TIDAL, "Tidal", "switched off", RoutingState.NOT_CONFIGURED)
    private val addon = RoutingRow(PlayOrder.addonKey("hifi"), "Hi-Fi Relay", "add-on", RoutingState.CONFIGURED)

    @Test fun `two paths set up can be put in order`() {
        assertThat(canChangeOrder(listOf(qobuz, tidal))).isTrue()
        assertThat(canChangeOrder(listOf(qobuzNone, tidal, addon))).isTrue()
    }

    @Test fun `one path set up has nothing to be put ahead of`() {
        assertThat(canChangeOrder(listOf(qobuzNone, tidal))).isFalse()
        assertThat(canChangeOrder(listOf(qobuz, tidalOff))).isFalse()
        assertThat(canChangeOrder(emptyList())).isFalse()
    }

    private fun show(rows: List<RoutingRow>, onChangeOrder: (() -> Unit)?) = rule.setContent {
        MaterialTheme {
            LosslessRoutingStatus(rows = rows, probe = emptyMap(), checking = false, onCheck = {}, onChangeOrder = onChangeOrder)
        }
    }

    @Test fun `Change order shows with a connected Qobuz account and Tidal, and opens the play order`() {
        var opened = 0
        show(listOf(qobuz, tidal)) { opened++ }
        rule.onNodeWithText("Your Qobuz account").assertExists()
        rule.onNodeWithText("Check again").assertExists()
        rule.onNodeWithText("Change order").performClick()
        assertThat(opened).isEqualTo(1)
    }

    @Test fun `no Change order when only Tidal is set up`() {
        show(listOf(qobuzNone, tidal)) {}
        rule.onNodeWithText("Check again").assertExists()
        rule.onNodeWithText("Change order").assertDoesNotExist()
    }

    @Test fun `no Change order when the page gives nowhere to go`() {
        show(listOf(qobuz, tidal), onChangeOrder = null)
        rule.onNodeWithText("Change order").assertDoesNotExist()
    }
}
