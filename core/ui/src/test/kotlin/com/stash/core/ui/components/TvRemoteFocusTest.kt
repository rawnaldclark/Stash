package com.stash.core.ui.components

import android.app.Application
import android.content.pm.PackageManager
import android.view.KeyEvent
import android.view.View
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.TextField
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.activity.ComponentDialog
import androidx.compose.material3.rememberModalBottomSheetState
import com.stash.core.ui.theme.StashTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** What a TV changes, and that a phone keeps what it had: the remote's highlight and the sliders' up and down. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TvRemoteFocusTest {

    @get:Rule
    val rule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun onTv() = shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)

    @Test fun `a phone is no TV`() = assertFalse(app.isTv())

    @Test fun `leanback makes a TV`() {
        onTv()
        assertTrue(app.isTv())
    }

    private fun ripple(): RippleConfiguration? {
        var seen: RippleConfiguration? = null
        rule.setContent { StashTheme(darkTheme = true) { seen = LocalRippleConfiguration.current } }
        rule.waitForIdle()
        return seen
    }

    @Test fun `a phone keeps Material's own ripple`() = assertEquals(RippleConfiguration(), ripple())

    @Test fun `a focused button stands out on a TV`() {
        onTv()
        assertEquals(0.3f, ripple()?.rippleAlpha?.focusedAlpha)
    }

    @Test fun `down on a slider moves on to the next control on a TV and leaves the value alone`() {
        onTv()
        var value by mutableFloatStateOf(0.5f)
        rule.setContent {
            StashTheme(darkTheme = true) {
                Column {
                    Slider(value = value, onValueChange = { value = it }, modifier = Modifier.testTag("slider").tvSliderNavigation())
                    Button(onClick = {}, modifier = Modifier.testTag("next")) { Text("Next") }
                }
            }
        }
        rule.onNodeWithTag("slider").performSemanticsAction(SemanticsActions.RequestFocus)
        rule.onNodeWithTag("slider").performKeyInput { pressKey(Key.DirectionDown) }
        rule.onNodeWithTag("next").assertIsFocused()
        assertEquals(0.5f, value)
    }

    /** The remote starts out on [on]: a TV has no touch, which is what lets a button hold the highlight. */
    private fun start(on: String, content: @Composable () -> Unit) {
        lateinit var input: InputModeManager
        rule.setContent {
            input = LocalInputModeManager.current
            StashTheme(darkTheme = true) { content() }
        }
        rule.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        rule.onNodeWithTag(on).performSemanticsAction(SemanticsActions.RequestFocus)
        rule.onNodeWithTag(on).assertIsFocused()
    }

    private fun press(keys: List<Key>) = rule.onRoot().performKeyInput { keys.forEach { pressKey(it) } }

    private var played = 0
    private var held = 0
    private var downloaded = 0

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun SongRow() {
        Row(
            Modifier.testTag("song").tvInnerButtons().tvFocusRing().combinedClickable(onLongClick = { held++ }) { played++ },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("A song", Modifier.width(200.dp))
            IconButton(onClick = { downloaded++ }, modifier = Modifier.testTag("download")) { Text("D") }
            IconButton(onClick = {}, modifier = Modifier.testTag("menu")) { Text("M") }
        }
    }

    @Test fun `right goes into a song's buttons and left comes back out`() {
        onTv()
        start(on = "song") { SongRow() }
        press(listOf(Key.DirectionRight))
        rule.onNodeWithTag("download").assertIsFocused()
        press(listOf(Key.DirectionRight))
        rule.onNodeWithTag("menu").assertIsFocused()
        press(listOf(Key.DirectionLeft))
        rule.onNodeWithTag("download").assertIsFocused()
        press(listOf(Key.DirectionLeft))
        rule.onNodeWithTag("song").assertIsFocused()
    }

    @Test fun `left from a song's button stops at the song before the side list`() {
        onTv()
        start(on = "song") {
            Row {
                Button(onClick = {}, modifier = Modifier.testTag("tab")) { Text("Tab") }
                SongRow()
            }
        }
        press(listOf(Key.DirectionRight, Key.DirectionLeft))
        rule.onNodeWithTag("song").assertIsFocused()
        press(listOf(Key.DirectionLeft))
        rule.onNodeWithTag("tab").assertIsFocused()
    }

    @Test fun `down from a song's button goes to the next song`() {
        onTv()
        start(on = "song") {
            Column {
                SongRow()
                Button(onClick = {}, modifier = Modifier.testTag("next")) { Text("Next") }
            }
        }
        press(listOf(Key.DirectionRight, Key.DirectionDown))
        rule.onNodeWithTag("next").assertIsFocused()
    }

    @Test fun `holding OK on a song never presses the button inside it`() {
        onTv()
        start(on = "song") { Box(Modifier.tvOkKeys()) { SongRow() } }
        rule.onRoot().performKeyInput {
            keyDown(Key.DirectionCenter)
            advanceEventTime(2_000)
            keyUp(Key.DirectionCenter)
        }
        rule.onNodeWithTag("song").assertIsFocused()
        assertEquals(listOf(1, 0, 0), listOf(held, played, downloaded))
        press(listOf(Key.DirectionCenter))
        assertEquals("a short press still plays", 1, played)
    }

    @Test fun `a song whose menu took the key's release takes the next OK`() {
        onTv()
        val window = object : WindowInfo {
            override var isWindowFocused by mutableStateOf(true)
        }
        start(on = "song") { CompositionLocalProvider(LocalWindowInfo provides window) { Box(Modifier.tvOkKeys()) { SongRow() } } }
        rule.onRoot().performKeyInput {
            keyDown(Key.DirectionCenter)
            advanceEventTime(1_000)
        }
        // The menu is in front: the key comes up there, not here.
        rule.runOnIdle { window.isWindowFocused = false }
        rule.waitForIdle()
        rule.runOnIdle { window.isWindowFocused = true }
        rule.onRoot().performKeyInput { keyUp(Key.DirectionCenter) }
        assertEquals(listOf(1, 0, 0), listOf(held, played, downloaded))
        press(listOf(Key.DirectionCenter))
        rule.onNodeWithTag("song").assertIsFocused()
        assertEquals(1, played)
    }

    @Test fun `a key held since another window doesn't press anything here`() {
        onTv()
        var pressed = 0
        lateinit var view: View
        start(on = "first") {
            view = LocalView.current
            Box(Modifier.tvOkKeys()) { Button(onClick = { pressed++ }, modifier = Modifier.testTag("first")) { Text("Play next") } }
        }
        fun send(action: Int, repeat: Int) = rule.runOnIdle {
            view.dispatchKeyEvent(KeyEvent(0L, 0L, action, KeyEvent.KEYCODE_DPAD_CENTER, repeat))
        }
        send(KeyEvent.ACTION_DOWN, repeat = 12)
        send(KeyEvent.ACTION_UP, repeat = 0)
        rule.runOnIdle { assertEquals(0, pressed) }
        send(KeyEvent.ACTION_DOWN, repeat = 0)
        send(KeyEvent.ACTION_UP, repeat = 0)
        rule.runOnIdle { assertEquals(1, pressed) }
    }

    @Test fun `holding a song opens its menu on a TV`() {
        onTv()
        assertEquals("menu", holding())
    }

    @Test fun `holding a song picks it on a phone`() = assertEquals("pick", holding())

    private fun holding(): String? {
        var did: String? = null
        lateinit var hold: () -> Unit
        rule.setContent { hold = tvMenuOr(hold = { did = "pick" }, menu = { did = "menu" })!! }
        rule.runOnIdle { hold() }
        return did
    }

    @Test fun `OK picks a row up, up and down move it, OK puts it down`() {
        onTv()
        val moves = mutableListOf<Int>()
        start(on = "handle") {
            Column {
                Button(onClick = {}, modifier = Modifier.testTag("above")) { Text("Above") }
                Box(Modifier.testTag("handle").tvReorderHandle { moves += it }.size(48.dp))
                Button(onClick = {}, modifier = Modifier.testTag("next")) { Text("Next") }
            }
        }
        press(listOf(Key.DirectionCenter, Key.DirectionDown, Key.DirectionDown, Key.DirectionUp))
        rule.onNodeWithTag("handle").assertIsFocused()
        assertEquals(listOf(1, 1, -1), moves)
        press(listOf(Key.DirectionCenter, Key.DirectionDown))
        rule.onNodeWithTag("next").assertIsFocused()
        assertEquals(3, moves.size)
    }

    @Test fun `left and right step a drawn slider, and down leaves it`() {
        onTv()
        val steps = mutableListOf<Int>()
        var sent = 0
        start(on = "bar") {
            Column {
                Box(Modifier.testTag("bar").tvStepKeys(onStep = { steps += it }, onDone = { sent++ }).size(200.dp, 24.dp))
                Button(onClick = {}, modifier = Modifier.testTag("next")) { Text("Next") }
            }
        }
        press(listOf(Key.DirectionRight, Key.DirectionRight, Key.DirectionLeft))
        rule.onNodeWithTag("bar").assertIsFocused()
        assertEquals(listOf(1, 1, -1), steps)
        assertEquals(3, sent)
        press(listOf(Key.DirectionDown))
        rule.onNodeWithTag("next").assertIsFocused()
        assertEquals(3, sent)
    }

    @Test fun `a panel over the page takes the highlight and keeps it`() {
        onTv()
        var open by mutableStateOf(false)
        start(on = "page") {
            Column {
                Button(onClick = {}, modifier = Modifier.testTag("page")) { Text("Page") }
                if (open) {
                    Box(Modifier.tvOverlay()) {
                        // The panel's own ground catches touches; it's no stop for the remote.
                        Column(Modifier.testTag("ground").tvSkipped().clickable { }) {
                            Button(onClick = {}, modifier = Modifier.testTag("one")) { Text("One") }
                            Button(onClick = {}, modifier = Modifier.testTag("two")) { Text("Two") }
                        }
                    }
                }
            }
        }
        rule.runOnIdle { open = true }
        rule.waitForIdle()
        rule.onNodeWithTag("one").assertIsFocused()
        press(listOf(Key.DirectionUp))
        rule.onNodeWithTag("one").assertIsFocused()
        press(listOf(Key.DirectionDown, Key.DirectionDown))
        rule.onNodeWithTag("two").assertIsFocused()
    }

    @Test fun `a page is told when the button with the highlight goes away`() {
        onTv()
        var shown by mutableStateOf(true)
        var pageHasIt = false
        start(on = "gone") {
            Box(Modifier.onFocusChanged { pageHasIt = it.hasFocus }) {
                if (shown) Button(onClick = {}, modifier = Modifier.testTag("gone")) { Text("Gone") }
            }
        }
        rule.runOnIdle { assertTrue(pageHasIt) }
        rule.runOnIdle { shown = false }
        rule.runOnIdle { assertFalse(pageHasIt) }
    }

    private var firstShown by mutableStateOf(true)

    /** The app's shape on a TV: tabs on the left, longer than the page beside them. */
    @Composable
    private fun TabsAndPage() {
        val landing = remember { FocusRequester() }
        val page = remember { FocusRequester() }
        var pageHasIt by remember { mutableStateOf(false) }
        Row {
            Column(Modifier.tvSideList(landing, { pageHasIt }) { page.requestFocus(FocusDirection.Enter) }) {
                Button(onClick = {}, modifier = Modifier.testTag("home")) { Text("Home") }
                Button(onClick = {}, modifier = Modifier.testTag("search").focusRequester(landing)) { Text("Search") }
                Button(onClick = {}, modifier = Modifier.testTag("sync")) { Text("Sync") }
            }
            Column(Modifier.focusRequester(page).onFocusChanged { pageHasIt = it.hasFocus }.focusGroup()) {
                if (firstShown) Button(onClick = {}, modifier = Modifier.testTag("first")) { Text("First") }
                Button(onClick = {}, modifier = Modifier.testTag("second")) { Text("Second") }
            }
        }
    }

    @Test fun `left from the page lands on the page's own tab, and up and down stay in the list`() {
        onTv()
        start(on = "first") { TabsAndPage() }
        press(listOf(Key.DirectionLeft))
        rule.onNodeWithTag("search").assertIsFocused()
        press(listOf(Key.DirectionUp))
        rule.onNodeWithTag("home").assertIsFocused()
    }

    @Test fun `down at the end of the page doesn't slip into the tabs`() {
        onTv()
        start(on = "second") { TabsAndPage() }
        press(listOf(Key.DirectionDown))
        rule.onNodeWithTag("second").assertIsFocused()
    }

    @Test fun `a highlight whose button went away goes into the page, not to Home's tab`() {
        onTv()
        start(on = "first") { TabsAndPage() }
        rule.runOnIdle { firstShown = false }
        rule.waitForIdle()
        rule.onNodeWithTag("second").assertIsFocused()
    }

    /** A page's lifecycle, moved by hand as the NavHost moves it. */
    private class Page : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this)
        fun to(state: Lifecycle.State) { lifecycle.currentState = state }
    }

    @Test fun `Back puts the highlight on what was opened`() {
        onTv()
        val page = Page().apply { to(Lifecycle.State.RESUMED) }
        var opened by mutableStateOf(false)
        start(on = "first") {
            val saved = rememberSaveableStateHolder()
            if (opened) {
                Button(onClick = {}, modifier = Modifier.testTag("album")) { Text("Album") }
            } else {
                saved.SaveableStateProvider("home") {
                    CompositionLocalProvider(LocalLifecycleOwner provides page) {
                        Column {
                            listOf("first", "second", "third").forEach { name ->
                                Button(onClick = {}, modifier = Modifier.testTag(name).tvFocusRing()) { Text(name) }
                            }
                        }
                    }
                }
            }
        }
        press(listOf(Key.DirectionDown))
        rule.onNodeWithTag("second").assertIsFocused()
        rule.runOnIdle {
            page.to(Lifecycle.State.STARTED)
            opened = true
        }
        rule.onNodeWithTag("album").performSemanticsAction(SemanticsActions.RequestFocus)
        rule.runOnIdle { opened = false }
        rule.waitForIdle()
        rule.runOnIdle { page.to(Lifecycle.State.RESUMED) }
        rule.onNodeWithTag("second").assertIsFocused()
    }

    /** A list that scrolls under a bar lying over its top or its foot, as a page does under a pinned Back or the mini player. */
    @Composable
    private fun ListUnderBar(bar: Alignment, towards: FocusDirection, pageFirst: Boolean) {
        val page = remember { FocusRequester() }
        Box(Modifier.size(300.dp, 400.dp)) {
            LazyColumn(Modifier.fillMaxSize().tvPage(page)) {
                items(30) { i -> Button(onClick = {}, modifier = Modifier.height(48.dp)) { Text("Row $i") } }
            }
            Button(onClick = {}, modifier = Modifier.align(bar).testTag("bar").tvOverPage(page, towards, pageFirst)) { Text("Bar") }
        }
    }

    @Test fun `down from a Back button over the page goes into the page`() {
        onTv()
        start(on = "bar") { ListUnderBar(Alignment.TopStart, FocusDirection.Down, pageFirst = true) }
        press(listOf(Key.DirectionDown))
        rule.onNode(isFocused()).assertTextContains("Row", substring = true)
    }

    @Test fun `up from the mini player goes into the page`() {
        onTv()
        start(on = "bar") { ListUnderBar(Alignment.BottomStart, FocusDirection.Up, pageFirst = false) }
        press(listOf(Key.DirectionUp))
        rule.onNode(isFocused()).assertTextContains("Row", substring = true)
    }

    @Test fun `a menu taller than the screen scrolls to its last line on a TV`() {
        onTv()
        rule.setContent {
            StashTheme(darkTheme = true) {
                StashModalBottomSheet(onDismissRequest = {}, tvScrolls = true) {
                    Column {
                        repeat(30) { i -> Row(Modifier.fillMaxWidth().height(56.dp).clickable { }) { Text("Line $i") } }
                    }
                }
            }
        }
        rule.onNodeWithText("Line 29").performScrollTo().assertIsDisplayed()
    }

    @Test fun `OK on the X in a search field clears it and goes back to the field`() {
        onTv()
        var words by mutableStateOf("abba")
        start(on = "field") {
            TextField(
                value = words,
                onValueChange = { words = it },
                modifier = Modifier.testTag("field").tvInnerButtons(onInnerOk = { words = "" }),
                trailingIcon = { if (words.isNotEmpty()) IconButton(onClick = {}, modifier = Modifier.testTag("clear")) { Text("X") } },
            )
        }
        press(listOf(Key.DirectionRight))
        rule.onNodeWithTag("clear").assertIsFocused()
        press(listOf(Key.DirectionCenter))
        assertEquals("", words)
        rule.onNodeWithTag("field").assertIsFocused()
    }

    @Test fun `a sign-in page closed puts the highlight back on its account`() {
        onTv()
        var signingIn by mutableStateOf(false)
        var back by mutableStateOf(false)
        start(on = "connect") {
            if (signingIn) {
                Button(onClick = {}, modifier = Modifier.testTag("page")) { Text("Sign in") }
            } else {
                Column {
                    Button(onClick = {}, modifier = Modifier.testTag("first")) { Text("First") }
                    Box(Modifier.tvPutBack(back) { back = false }) {
                        Button(onClick = {}, modifier = Modifier.testTag("connect")) { Text("Connect") }
                    }
                }
            }
        }
        rule.runOnIdle {
            signingIn = true
            back = true
        }
        rule.onNodeWithTag("page").performSemanticsAction(SemanticsActions.RequestFocus)
        rule.runOnIdle { signingIn = false }
        rule.waitForIdle()
        rule.onNodeWithTag("connect").assertIsFocused()
        assertFalse(back)
    }

    @Test fun `Back closes a tall menu on a TV at once, not to half its height`() {
        onTv()
        var closed = 0
        rule.setContent {
            StashTheme(darkTheme = true) {
                StashModalBottomSheet(onDismissRequest = { closed++ }, sheetState = rememberModalBottomSheetState(), tvScrolls = true) {
                    Column {
                        repeat(30) { i -> Row(Modifier.fillMaxWidth().height(56.dp).clickable { }) { Text("Line $i") } }
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertEquals(1, closed)
    }

    private lateinit var words: ScrollState

    /** A page's words, more than fit, with two buttons pinned under them. */
    @Composable
    private fun WordsOverButtons() {
        words = rememberScrollState()
        Column(Modifier.height(300.dp).tvReadsOn(words)) {
            Column(Modifier.weight(1f).verticalScroll(words)) { repeat(20) { Text("Line $it", Modifier.height(20.dp)) } }
            Button(onClick = {}, modifier = Modifier.testTag("yes")) { Text("Yes") }
            Button(onClick = {}, modifier = Modifier.testTag("no")) { Text("No") }
        }
    }

    @Test fun `down reads a page's words to their end before the next button, and up back to their start`() {
        onTv()
        start("yes") { WordsOverButtons() }
        press(listOf(Key.DirectionDown))
        rule.onNodeWithTag("yes").assertIsFocused()
        rule.runOnIdle { assertTrue(words.value > 0) }
        repeat(5) { if (words.canScrollForward) press(listOf(Key.DirectionDown)); rule.waitForIdle() }
        rule.onNodeWithText("Line 19").assertIsDisplayed()
        press(listOf(Key.DirectionDown))
        rule.onNodeWithTag("no").assertIsFocused()
        repeat(5) { if (words.canScrollBackward) press(listOf(Key.DirectionUp)); rule.waitForIdle() }
        rule.runOnIdle { assertEquals(0, words.value) }
        rule.onNodeWithTag("no").assertIsFocused()
    }

    @Test fun `a phone's arrow keys go straight to the next button`() {
        start("yes") { WordsOverButtons() }
        press(listOf(Key.DirectionDown))
        rule.onNodeWithTag("no").assertIsFocused()
    }
}
