package com.stash.feature.nowplaying.session

import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Start a session: private unless someone picks public, public only when it can be, and joining by a code. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class StartSessionSheetTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var public by mutableStateOf(PublicStart.READY)
    private var connecting by mutableStateOf(false)
    private var starts = 0
    private var goLives = 0
    private val joined = mutableListOf<String>()

    private fun text(@StringRes id: Int) = rule.activity.getString(id)

    /** [height]: what the keyboard leaves of the screen. */
    private fun show(height: Dp = 891.dp) {
        rule.setContent {
            StashTheme(darkTheme = true) {
                Box(Modifier.height(height)) {
                    StartSessionContent(
                        connecting = connecting, name = "Rawn", onNameChange = {}, public = public,
                        onStart = { starts++ }, onGoLive = { goLives++ }, onJoin = { joined += it },
                    )
                }
            }
        }
    }

    private fun tap(@StringRes id: Int) {
        rule.onNode(hasText(text(id)) and hasClickAction()).performScrollTo().performClick()
        rule.waitForIdle()
    }

    @Test fun `it opens on private, and Start starts one, once`() {
        show()
        rule.onNode(hasText(text(R.string.start_private)) and hasClickAction()).assertIsSelected()
        rule.onNodeWithText(text(R.string.start_name)).assertExists()
        tap(R.string.start_go)
        assertThat(starts).isEqualTo(1)
        assertThat(goLives).isEqualTo(0)
        // While it opens there is nothing to press twice.
        rule.onNodeWithText(text(R.string.start_go)).assertDoesNotExist()
    }

    @Test fun `public leads to Go live, and asks no name here`() {
        show()
        tap(R.string.start_public)
        rule.onNode(hasText(text(R.string.start_public)) and hasClickAction()).assertIsSelected()
        rule.onNodeWithText(text(R.string.start_name)).assertDoesNotExist()
        tap(R.string.go_live_title)
        assertThat(goLives).isEqualTo(1)
        assertThat(starts).isEqualTo(0)
    }

    @Test fun `with Community off, public is there but can't be picked, and says where to turn it on`() {
        public = PublicStart.COMMUNITY_OFF
        show()
        rule.onNode(hasText(text(R.string.start_public)) and hasClickAction()).assertIsNotEnabled()
        rule.onNodeWithText(text(R.string.start_public_community_off), substring = true, useUnmergedTree = true).assertExists()
        tap(R.string.start_go)
        assertThat(starts).isEqualTo(1)
    }

    @Test fun `a choice of public that goes away falls back to private`() {
        show()
        tap(R.string.start_public)
        public = PublicStart.UNAVAILABLE
        rule.waitForIdle()
        rule.onNode(hasText(text(R.string.start_private)) and hasClickAction()).assertIsSelected()
        tap(R.string.start_go)
        assertThat(starts).isEqualTo(1)
        assertThat(goLives).isEqualTo(0)
    }

    @Test fun `a code joins as people write it, and what isn't one says so`() {
        show()
        tap(R.string.start_join)
        val field = rule.onNode(hasSetTextAction() and hasText(text(R.string.start_code)))
        field.performScrollTo().performTextInput("r2yh-ws5")
        tap(R.string.start_join_go)
        rule.onNodeWithText(text(R.string.start_code_wrong), useUnmergedTree = true).assertExists()
        assertThat(joined).isEmpty()
        field.performTextInput("5")
        tap(R.string.start_join_go)
        assertThat(joined).containsExactly("R2YHWS55")
    }

    /** Phones, 2026-12-27: the keyboard half covered the line. Only the field was kept above it. */
    @Test fun `what's wrong with a code comes into view with its field`() {
        show(height = 420.dp)
        tap(R.string.start_join)
        val field = rule.onNode(hasSetTextAction() and hasText(text(R.string.start_code)))
        field.performScrollTo().performTextInput("r2yh")
        field.performImeAction()
        rule.waitForIdle()
        val hint = rule.onNodeWithText(text(R.string.start_code_wrong), useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertThat(hint.bottom.value).isAtMost(420f)
    }
}
