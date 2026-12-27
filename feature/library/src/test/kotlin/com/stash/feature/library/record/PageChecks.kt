package com.stash.feature.library.record

import android.app.Activity
import android.view.WindowManager
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density

/** Shows a page. Its record turns for ever, so the clock is moved by hand. */
internal fun ComposeContentTestRule.show(fontScale: Float = 1f, page: @Composable () -> Unit) {
    mainClock.autoAdvance = false
    setContent {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) { MaterialTheme { page() } }
    }
    pass()
}

internal fun ComposeContentTestRule.pass(ms: Long = 2_000) {
    waitForIdle()
    mainClock.advanceTimeBy(ms)
    waitForIdle()
}

/** A page that can go away again, and what its window does when the keyboard comes up. */
internal class Leaving {
    var here by mutableStateOf(true)
    private lateinit var activity: Activity

    val adjust: Int get() = activity.window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST

    @Composable
    fun Page(page: @Composable () -> Unit) {
        activity = LocalContext.current as Activity
        if (here) page()
    }
}

private fun ComposeContentTestRule.texts(): List<TextLayoutResult> =
    onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes().mapNotNull { node ->
        val into = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(into)
        into.firstOrNull()
    }

/** Every text on the page, in words. */
internal fun ComposeContentTestRule.words(): List<String> = texts().map { it.layoutInput.text.text }

/**
 * The texts that don't fit the room they have: cut off below, ended with "…", or with a word broken in two. Not `hasVisualOverflow`:
 * the layout read here is made anew over the whole width there is, so on Android every text shorter than that says it overflows.
 */
internal fun ComposeContentTestRule.cutOff(): List<String> = texts().filter { it.didOverflowHeight || it.breaksAWord() }.map { it.layoutInput.text.text }

private fun TextLayoutResult.breaksAWord(): Boolean {
    val text = layoutInput.text.text
    return (0 until lineCount - 1).map { getLineEnd(it) }.any { it in 1 until text.length && text[it - 1].isLetter() && text[it].isLetter() }
}

/** The node TalkBack stands on for [label]: the same number is the same node. */
internal fun ComposeContentTestRule.nodeOf(label: String): Int = onNodeWithContentDescription(label, useUnmergedTree = true).fetchSemanticsNode().id
