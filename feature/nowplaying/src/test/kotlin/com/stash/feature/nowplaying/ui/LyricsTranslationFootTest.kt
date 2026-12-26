package com.stash.feature.nowplaying.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.stash.data.lyrics.translate.LyricsTranslation
import com.stash.data.lyrics.translate.TranslationProblem
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the lyrics page says about a translation, and what it asks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w400dp-h800dp-mdpi")
class LyricsTranslationFootTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var translation by mutableStateOf<LyricsTranslation>(LyricsTranslation.None)
    private var justAsked by mutableStateOf(false)
    private val done = mutableListOf<String>()

    private fun show(translation: LyricsTranslation, justAsked: Boolean = false) {
        this.translation = translation
        this.justAsked = justAsked
        rule.setContent {
            Box(Modifier.requiredSize(400.dp, 700.dp)) {
                LyricsTranslationFoot(
                    translation = this@LyricsTranslationFootTest.translation,
                    justAsked = this@LyricsTranslationFootTest.justAsked,
                    sources = listOf("es", "pt"),
                    actions = LyricsTranslationActions(
                        onDownload = { from, to -> done += "download $from $to" },
                        onCancelDownload = { from, to -> done += "cancel $from $to" },
                        onRetry = { done += "retry ${it.problem}" },
                        onChooseLanguage = { done += "choose $it" },
                        onAnswered = { done += "answered"; this@LyricsTranslationFootTest.justAsked = false },
                    ),
                    ink = Color.White,
                )
            }
        }
        rule.waitForIdle()
    }

    private val needed = LyricsTranslation.NeedsDownload("es", "en", 26_200_000)

    @Test fun `turning it on asks before anything is downloaded`() {
        show(needed, justAsked = true)
        rule.onNodeWithText("Translate from Spanish?").assertIsDisplayed()
        assertThat(done).containsExactly("answered")
        rule.onNodeWithText("Download").performClick()
        rule.runOnIdle { assertThat(done).containsExactly("answered", "download es en").inOrder() }
        rule.onNodeWithText("Translate from Spanish?").assertDoesNotExist()
    }

    @Test fun `a later song only offers, and asks when tapped`() {
        show(needed)
        rule.onNodeWithText("Translate from Spanish?").assertDoesNotExist()
        rule.onNodeWithText("Translate from Spanish", substring = true).performClick()
        rule.onNodeWithText("Translate from Spanish?").assertIsDisplayed()
        rule.onNodeWithText("Not now").performClick()
        rule.runOnIdle { assertThat(done).isEmpty() }
    }

    @Test fun `a download can be stopped, and a failure tried again`() {
        show(LyricsTranslation.Downloading("es", "en", 12_000_000, 26_200_000))
        rule.onNodeWithText("Cancel").performClick()
        rule.runOnIdle { translation = LyricsTranslation.Failed("es", "en", TranslationProblem.DOWNLOAD) }
        rule.onNodeWithText("Couldn't download Spanish. Try again").performClick()
        rule.runOnIdle { assertThat(done).containsExactly("cancel es en", "retry DOWNLOAD").inOrder() }
    }

    @Test fun `lyrics already in your language say nothing unless you just asked`() {
        show(LyricsTranslation.SameLanguage("en"))
        rule.onNodeWithText("These lyrics are already in English").assertDoesNotExist()
    }

    @Test fun `a translation stands under its line`() {
        val look = LyricsLook(
            fontSize = androidx.compose.ui.unit.TextUnit(24f, androidx.compose.ui.unit.TextUnitType.Sp),
            bright = Color.White, dim = Color.Gray, ink = Color.White,
            sidePadding = 24.dp, lineGap = 4.dp, anchor = 40.dp, bottomRoom = 400.dp,
        )
        rule.setContent {
            Box(Modifier.requiredSize(400.dp, 700.dp)) {
                LyricsPlainRenderer("Te espero junto al mar\nLa la la", look, translated = mapOf("Te espero junto al mar" to "I'll wait for you by the sea"))
            }
        }
        rule.onNodeWithText("I'll wait for you by the sea", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("La la la", useUnmergedTree = true).assertIsDisplayed()
    }
}
