package com.stash.feature.nowplaying.listen

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.stash.core.ui.theme.StashTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Phones, 2026-12-27: at the largest text, the letters slid out of the circles that show who's in a session. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FaceLettersTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun `a face's letters stay the size of their circle at the largest text`() {
        rule.setContent {
            StashTheme(darkTheme = true) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                    PersonAvatar("maya", "Maya Lopez", 28.dp)
                }
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText("ML").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val laidOut = layouts.single().layoutInput
        val (letters, line) = with(laidOut.density) { laidOut.style.fontSize.toDp() to laidOut.style.lineHeight.toDp() }
        assertThat(letters.value).isWithin(0.1f).of(28 * 0.4f)
        assertThat(line.value).isAtMost(28f)
    }
}
