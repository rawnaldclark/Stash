package com.stash.feature.nowplaying.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.stash.core.ui.theme.StashTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The time bar while one song's lyrics give way to the next one's. The lyrics line under the player used to go away while the
 * next song's were looked up, and the time bar moved with it, so a tap in a new song's first second could fall beside it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TimeBarStaysPutTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var lyrics by mutableStateOf<LyricsViewState>(LyricsViewState.Plain("the song before"))
    private val seeks = mutableListOf<Long>()

    private fun show() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            StashTheme(darkTheme = true) {
                Column(Modifier.size(360.dp, 600.dp).testTag("player")) {
                    // As the player lays it out: the bar in what the lyrics line leaves.
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
                        GlowingProgressBar(
                            progress = { 0f }, accentColor = { Color.Magenta }, elapsedMs = { 0L }, totalMs = 240_000L,
                            onSeek = { seeks += it },
                        )
                    }
                    LiveLyricsBar(
                        state = lyrics, currentPositionMs = { 0L }, accentColor = Color.Magenta, liveEnabled = false, onTap = {},
                    )
                }
            }
        }
        rule.mainClock.advanceTimeBy(1_000)
    }

    /** The clock stands still, so the new state has to be handed on by hand. */
    private fun lyricsAre(now: LyricsViewState) = rule.runOnUiThread {
        lyrics = now
        Snapshot.sendApplyNotifications()
    }

    private fun barTop(): Float = rule.onNodeWithContentDescription("Playback position").fetchSemanticsNode().boundsInRoot.top

    @Test
    fun `it stays where it is while the next song's lyrics are looked up, and a tap there is heard`() {
        show()
        val place = rule.onNodeWithContentDescription("Playback position").fetchSemanticsNode().boundsInRoot
        rule.onNodeWithText("View lyrics ♪").assertExists()
        lyricsAre(LyricsViewState.Loading)
        repeat(10) {
            rule.mainClock.advanceTimeBy(100)
            assertThat(barTop()).isEqualTo(place.top)
        }
        rule.onNodeWithText("View lyrics ♪").assertDoesNotExist()

        rule.onNodeWithTag("player").performTouchInput { down(Offset(width / 2f, place.center.y)); up() }
        rule.mainClock.advanceTimeBy(500)
        assertThat(seeks).containsExactly(120_000L)

        lyricsAre(LyricsViewState.Plain("this song"))
        repeat(6) {
            rule.mainClock.advanceTimeBy(100)
            assertThat(barTop()).isEqualTo(place.top)
        }
        rule.onNodeWithText("View lyrics ♪").assertExists()
    }

    @Test
    fun `a song without lyrics gives the place up`() {
        show()
        val before = barTop()
        lyricsAre(LyricsViewState.Loading)
        rule.mainClock.advanceTimeBy(500)
        lyricsAre(LyricsViewState.None)
        rule.mainClock.advanceTimeBy(1_000)
        assertThat(barTop()).isGreaterThan(before)
    }
}
