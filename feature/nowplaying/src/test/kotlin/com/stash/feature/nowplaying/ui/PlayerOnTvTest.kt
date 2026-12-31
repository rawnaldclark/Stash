package com.stash.feature.nowplaying.ui

import android.app.Application
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.stash.core.ui.theme.StashTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The player under a TV's remote: the seek bar takes the arrows, and the lyrics never carry the highlight off the screen. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayerOnTvTest {

    @get:Rule
    val rule = createComposeRule()

    @Before
    fun onTv() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
    }

    private fun show(content: @Composable () -> Unit) {
        lateinit var input: InputModeManager
        rule.setContent {
            input = LocalInputModeManager.current
            StashTheme(darkTheme = true) { content() }
        }
        rule.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
    }

    private fun focus(tag: String) {
        rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.RequestFocus)
        rule.onNodeWithTag(tag).assertIsFocused()
    }

    @Test
    fun `down reaches the seek bar, right goes on 10 seconds, down leaves it`() {
        val seeks = mutableListOf<Long>()
        show {
            Column {
                Button(onClick = {}, modifier = Modifier.testTag("above")) { Text("Above") }
                GlowingProgressBar(
                    progress = { 0.25f },
                    accentColor = { Color.White },
                    elapsedMs = { 50_000L },
                    totalMs = 200_000L,
                    onSeek = { seeks += it },
                )
                Button(onClick = {}, modifier = Modifier.testTag("below")) { Text("Below") }
            }
        }
        focus("above")
        rule.onRoot().performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.DirectionRight)
        }
        rule.runOnIdle { assertEquals(listOf(60_000L), seeks) }
        rule.onRoot().performKeyInput { pressKey(Key.DirectionDown) }
        rule.onNodeWithTag("below").assertIsFocused()
        assertEquals(1, seeks.size)
    }

    @Test
    fun `lyrics left alone hand the highlight to the player before they move on`() {
        val live = mutableIntStateOf(0)
        val play = FocusRequester()
        val remote = LyricsRemote { play.requestFocus() }
        show {
            val list = rememberLazyListState()
            Column {
                FollowLiveLine(list, live, itemCount = 40, remote = remote)
                Box(Modifier.height(200.dp).watchedBy(remote)) {
                    LazyColumn(state = list) {
                        items(40) { i -> Button(onClick = {}, modifier = Modifier.height(50.dp).testTag("line $i")) { Text("$i") } }
                    }
                }
                Button(onClick = {}, modifier = Modifier.testTag("play").focusRequester(play)) { Text("Play") }
            }
        }
        focus("line 1")
        // Long ago: the five seconds of quiet are over by the time the next line comes.
        rule.runOnIdle { remote.lastKeyAt = 1L }
        rule.runOnIdle { live.intValue = 9 }
        rule.waitForIdle()
        rule.onNodeWithTag("play").assertIsFocused()
        assertFalse(remote.inside)
        rule.onNodeWithTag("line 9").assertExists()
    }
}
