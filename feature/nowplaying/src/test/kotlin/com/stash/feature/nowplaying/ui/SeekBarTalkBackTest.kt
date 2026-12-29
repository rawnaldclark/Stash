package com.stash.feature.nowplaying.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import com.google.common.truth.Truth.assertThat
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.progressFraction
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the seek bar tells a screen reader while a song plays. Each change is an event to TalkBack, and on a phone
 * (2026-12-28) one a frame, from the bar's glide, left every other button of the player unheard under a finger.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SeekBarTalkBackTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var position by mutableLongStateOf(60_000L)

    /** The position a screen reader is given right now, as a fraction of the track. */
    private fun said(): Float =
        rule.onNodeWithContentDescription("Playback position").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current

    @Test
    fun `while a song plays the position is told once a second, not on every frame of the glide`() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            StashTheme(darkTheme = true) {
                GlowingProgressBar(
                    progress = { progressFraction(position, TRACK_MS) }, accentColor = { Color.Magenta }, elapsedMs = { position },
                    totalMs = TRACK_MS, onSeek = {},
                )
            }
        }
        rule.mainClock.advanceTimeBy(500)
        val told = mutableListOf(said())
        // Two seconds of a song: the player reports every 250 ms, and the bar glides between.
        repeat(8) {
            position += 250L
            repeat(15) {
                rule.mainClock.advanceTimeByFrame()
                told += said()
            }
        }
        assertThat(told.distinct()).containsExactly(0.25f, 61_000f / TRACK_MS, 62_000f / TRACK_MS).inOrder()
    }

    private companion object {
        const val TRACK_MS = 240_000L
    }
}
