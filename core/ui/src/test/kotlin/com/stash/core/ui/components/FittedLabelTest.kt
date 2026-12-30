package com.stash.core.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** At the largest text size the tab bar's selected tab read "Settin": the label has to fit its tab whole. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FittedLabelTest {

    @get:Rule val rule = createComposeRule()

    private val style = TextStyle(fontSize = 12.sp, lineHeight = 16.sp)

    /** A tab's place for its label on a 393 dp phone: 72 dp wide, and 24 dp left under the icon. */
    private fun label(fontScale: Float, fitted: Boolean = true): TextLayoutResult {
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(2f, fontScale)) {
                Box(Modifier.sizeIn(maxWidth = 72.dp, maxHeight = 24.dp)) {
                    if (fitted) FittedLabel("Settings", style, Color.White)
                    else Text("Settings", style = style, maxLines = 1, softWrap = false)
                }
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText("Settings").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    @Test fun `without it the largest text size cuts the word`() {
        assertThat(label(fontScale = 2f, fitted = false).hasVisualOverflow).isTrue()
    }

    @Test fun `at the largest text size every letter fits`() {
        val layout = label(fontScale = 2f)
        assertThat(layout.hasVisualOverflow).isFalse()
        assertThat(layout.size.width).isAtMost(144)
        assertThat(layout.size.height).isAtMost(48)
        // As large as the place allows, not the smallest it may be.
        assertThat(layout.size.height).isAtLeast(32)
    }

    @Test fun `at the usual text size it is as large as a plain label`() {
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(2f, 1f)) {
                Column(Modifier.sizeIn(maxWidth = 72.dp)) {
                    FittedLabel("Library", style, Color.White, Modifier.testTag("fitted"))
                    Text("Library", style = style, maxLines = 1, softWrap = false, modifier = Modifier.testTag("plain"))
                }
            }
        }
        val fitted = rule.onNodeWithTag("fitted").fetchSemanticsNode().size
        assertThat(fitted).isEqualTo(rule.onNodeWithTag("plain").fetchSemanticsNode().size)
    }
}
