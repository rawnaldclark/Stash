package com.stash.feature.community

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.google.common.truth.Truth.assertThat
import com.stash.core.model.community.CommunityPost
import com.stash.core.model.community.LiveSession
import com.stash.core.model.community.Station
import com.stash.core.model.share.SharedTrack
import com.stash.core.ui.theme.StashTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Front row composed: what each tap does, and that it moves on by itself until someone touches it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h900dp")
class FrontRowTest {
    @get:Rule
    val rule = createComposeRule()

    private val now = 1_000_000_000L
    private val hour = 3_600_000L
    private val did = mutableListOf<String>()

    private fun post(id: String, title: String, name: String, kind: String = "playlist", heard: Boolean = false) =
        CommunityPost(id = id, kind = kind, title = title, name = name, count = 12, artist = "Laura Misch", createdAt = now - 2 * hour, up = 7, down = 0, heard = heard)

    private val drive = post("AAAAAAAA", "Late night drive", "Maya")
    private val climb = post("BBBBBBBB", "Climb", "Sam", kind = "song", heard = true)
    private val slow = post("CCCCCCCC", "Slow mornings", "Ines")
    private val jo = LiveSession(Station(id = "SSSSSSSS", name = "Night shift", hostName = "Jo"), room = "ROOM0001", track = SharedTrack("Let It Happen", "Tame Impala"), listeners = 3)

    private var items by mutableStateOf<List<FrontItem>>(emptyList())
    private var state by mutableStateOf(FrontRowViewModel.UiState())

    private val actions = CommunityActions(
        openPost = { did += "open ${it.id}" },
        play = { did += "play ${it.id}" },
        save = { did += "save ${it.id}" },
        vote = { p, v -> did += "vote ${p.id} $v" },
        wake = { did += "wake ${it.id}" },
        openStation = { did += "station ${it.id}" },
        tuneIn = { did += "tune in ${it.station.id}" },
        follow = { did += "follow ${it.id}" },
    )

    private fun show(vararg shown: FrontItem) {
        items = shown.toList()
        rule.setContent {
            StashTheme(darkTheme = true) {
                FrontRow(items, now, state, emptyMap(), tuningIn = null, actions = actions, top = StageTop.HEADER, onPost = { did += "post" }) { Text("Community") }
            }
        }
    }

    @Test fun `the one in front plays, saves and opens from where it stands`() {
        show(FrontItem.Post(drive), FrontItem.Post(climb))
        rule.onNodeWithText("Maya made Late night drive").assertIsDisplayed()
        rule.onNodeWithText("Playlist · 12 songs").assertIsDisplayed()
        rule.onNodeWithContentDescription("Play").performClick()
        rule.onNodeWithContentDescription("Save a copy").performClick()
        rule.onNodeWithText("7 votes").performClick()
        rule.onNodeWithText("Maya made Late night drive").performClick()
        assertThat(did).containsExactly("play AAAAAAAA", "save AAAAAAAA", "wake AAAAAAAA", "open AAAAAAAA").inOrder()
        state = state.copy(current = drive.id, playing = true)
        rule.onNodeWithContentDescription("Pause").assertIsDisplayed()
    }

    @Test fun `one that waits comes to the front on a tap, and nothing plays by it`() {
        show(FrontItem.Post(drive), FrontItem.Post(climb), FrontItem.Post(slow))
        rule.onNodeWithText("Sam posted Climb").performClick()
        rule.waitForIdle()
        assertThat(did).isEmpty()
        // Climb is in front now: its own artist under it, and Late night drive waits last.
        rule.onNodeWithContentDescription("Play").performClick()
        assertThat(did).containsExactly("play BBBBBBBB")
        rule.onNodeWithText("Maya made Late night drive").assertIsDisplayed()
    }

    @Test fun `a station in front is tuned in to, followed and opened`() {
        show(FrontItem.Live(jo), FrontItem.Post(drive))
        rule.onNodeWithText("Jo is live, playing Let It Happen").performClick()
        rule.onNodeWithContentDescription("Tune in").performClick()
        rule.onNodeWithContentDescription("Follow").performClick()
        assertThat(did).containsExactly("station SSSSSSSS", "tune in SSSSSSSS", "follow SSSSSSSS").inOrder()
    }

    @Test fun `left alone it moves on, and once touched it stays`() {
        rule.mainClock.autoAdvance = false
        show(FrontItem.Post(drive), FrontItem.Post(climb), FrontItem.Post(slow))
        rule.mainClock.advanceTimeBy(FRONT_EVERY_MS + 3_000)
        rule.onNodeWithContentDescription("Play").performClick()
        rule.mainClock.advanceTimeBy(100)
        assertThat(did).containsExactly("play BBBBBBBB")
        rule.mainClock.advanceTimeBy(3 * FRONT_EVERY_MS)
        rule.onNodeWithContentDescription("Play").performClick()
        rule.mainClock.advanceTimeBy(100)
        assertThat(did).containsExactly("play BBBBBBBB", "play BBBBBBBB")
    }

    @Test fun `a short row ends with a way to post, and one that empties is gone`() {
        show(FrontItem.Post(drive))
        rule.onNodeWithText("Post something").performClick()
        assertThat(did).containsExactly("post")
        items = emptyList()
        rule.onAllNodesWithText("Maya made Late night drive").assertCountEquals(0)
    }

    @Test fun `the one in front taken down leaves the first in its place`() {
        show(FrontItem.Post(drive), FrontItem.Post(climb), FrontItem.Post(slow))
        rule.onNodeWithText("Ines made Slow mornings").performClick()
        rule.waitForIdle()
        items = listOf(FrontItem.Post(drive), FrontItem.Post(climb))
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Play").performClick()
        assertThat(did).containsExactly("play AAAAAAAA")
    }

    @Test @Config(qualifiers = "w1000dp-h700dp")
    fun `on a wide screen the cover, the sentence and the next ones stand side by side`() {
        show(FrontItem.Post(drive), FrontItem.Post(climb), FrontItem.Post(slow))
        rule.onNodeWithText("Maya made Late night drive").assertIsDisplayed()
        rule.onNodeWithText("Sam posted Climb").assertIsDisplayed()
        rule.onNodeWithContentDescription("Play").performClick()
        assertThat(did).containsExactly("play AAAAAAAA")
    }
}
