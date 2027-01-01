package com.stash.feature.home

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TickerTapeLineTest {

    @get:Rule
    val rule = createComposeRule()

    private val pieces = tickerPieces(
        (1..20).map { TickerSegment.Shoutout("S$it", "$$it", "m$it") } + TickerSegment.Announcement("Buy music"),
    )

    @Test
    fun `the next album's colour lays nothing out again`() {
        var accent by mutableStateOf(Color.Red)
        val tapes = mutableListOf<Tape>()
        val accents = mutableSetOf<Color>()
        rule.setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = accent)) {
                val primary = MaterialTheme.colorScheme.primary
                val tape = rememberTape(pieces, MaterialTheme.typography.labelMedium)
                tapes += tape
                accents += primary
                TapeLine(tape, ink = { primary }, offsetPx = { 0f })
            }
        }
        rule.waitForIdle()
        accent = Color.Blue
        rule.waitForIdle()

        assertThat(accents).containsExactly(Color.Red, Color.Blue)
        // One tape for both colours: the same object, its texts laid out once.
        assertThat(tapes.distinctBy { System.identityHashCode(it) }).hasSize(1)
    }

    @Test
    fun `the pieces stand side by side, and can be read out`() {
        lateinit var tape: Tape
        rule.setContent {
            tape = rememberTape(pieces, MaterialTheme.typography.labelMedium)
            TapeLine(tape, ink = { Color.White }, offsetPx = { 0f })
        }
        var x = 0f
        tape.pieces.forEach {
            assertThat(it.topLeft.x).isEqualTo(x)
            x += it.text.size.width
        }
        assertThat(tape.width).isEqualTo(x.toInt())
        assertThat(tape.height).isGreaterThan(0)
        rule.onNodeWithText("Buy music", substring = true).assertIsDisplayed()
    }
}
