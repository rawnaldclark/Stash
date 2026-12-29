package com.stash.feature.nowplaying.session

import android.accessibilityservice.AccessibilityServiceInfo
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.media.listen.SessionRole
import com.stash.core.model.listen.RoomMember
import com.stash.core.model.listen.ServerMessage
import com.stash.core.model.listen.SessionInfo
import com.stash.core.model.share.SharedTrack
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.R
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A session with TalkBack on. A finger exploring the screen gets whatever has semantics on top where it touches, so
 * nothing of the session's may lie over the player's buttons with any, not even ones that say nothing (seen on a phone on
 * 2026-12-27: in a session every one of the player's buttons was silent, though a swipe still reached them).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE) // the room's own shape, which a touch is measured against
class SessionTalkBackTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val privateRoom = ListenTogetherState.InRoom(
        code = "R2YHWS55",
        url = "https://example.invalid/l/R2YHWS55",
        myId = "me",
        isHost = true,
        hostId = "me",
        members = listOf(RoomMember("me", "Rawn"), RoomMember("mia", "Mia")),
        suggestions = emptyList(),
        track = SharedTrack("Xtal", "Aphex Twin"),
        livelyRoom = true,
    )
    private val publicRoom = privateRoom.copy(session = SessionInfo(station = "st", listeners = 3), role = SessionRole.HOST)

    private val reactions = MutableSharedFlow<ServerMessage.Reaction>(extraBufferCapacity = 8)
    private lateinit var ui: SessionUiState
    private lateinit var screen: View

    /** Set each time a face is placed: it asks where the cover is. */
    private var facePlaced = false

    /** What the finger rests on: the semantics id Compose gave, null for nothing. */
    private var found: Int? = null

    /** The session's layer over a player that is one big button, with a screen reader on. [over]: something on top of both. */
    private fun show(room: ListenTogetherState.InRoom, over: @Composable () -> Unit = {}) {
        // Before the content: Compose reads which screen readers are on as its view comes up.
        val manager = shadowOf(rule.activity.getSystemService(AccessibilityManager::class.java))
        manager.setEnabledAccessibilityServiceList(listOf(AccessibilityServiceInfo()))
        manager.setEnabled(true)
        manager.setTouchExplorationEnabled(true)
        val station = mockk<SessionRoomViewModel>(relaxed = true) {
            every { state } returns MutableStateFlow(SessionRoomViewModel.UiState())
        }
        val life = mockk<SessionLifeViewModel>(relaxed = true) {
            every { feed } returns MutableStateFlow(Feed())
            every { activity } returns MutableStateFlow(ActivityLog())
            every { greet } returns MutableStateFlow(false)
            every { energy } returns MutableStateFlow(0)
        }
        rule.setContent {
            screen = LocalView.current
            ui = rememberSessionUiState()
            StashTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().semantics { contentDescription = PLAYER }.clickable { })
                    SessionLayer(
                        room = room, playing = true, ui = ui, peek = PEEK.dp, navInset = 0.dp, reactions = reactions, animate = true,
                        coverArea = { facePlaced = true; Rect(18f, 80f, 393f, 455f) }, onReact = {},
                        // As the player gives it: its controls' fade and rise, at rest.
                        layer = { alpha = 1f; translationY = 0f },
                        viewModel = station, life = life, recap = mockk(relaxed = true),
                    )
                    over()
                }
            }
        }
        rule.waitForIdle()
        // Compose tells the screen reader what the finger found with an event, which passes through the view around it.
        (screen.parent as View).setAccessibilityDelegate(object : View.AccessibilityDelegate() {
            override fun onRequestSendAccessibilityEvent(host: ViewGroup, child: View, event: AccessibilityEvent): Boolean {
                val id = shadowOf(event).virtualDescendantId
                when (event.eventType) {
                    AccessibilityEvent.TYPE_VIEW_HOVER_ENTER -> found = id
                    AccessibilityEvent.TYPE_VIEW_HOVER_EXIT -> if (found == id) found = null
                }
                return false
            }
        })
    }

    /** A finger at ([x], [y]) with TalkBack on, which Android hands the app as a hover. */
    private fun touch(x: Float, y: Float): Int? {
        val finger = arrayOf(MotionEvent.PointerProperties().also { it.id = 0; it.toolType = MotionEvent.TOOL_TYPE_FINGER })
        val at = arrayOf(MotionEvent.PointerCoords().also { it.x = x; it.y = y })
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_MOVE, 1, finger, at, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        screen.dispatchGenericMotionEvent(event)
        event.recycle()
        return found
    }

    private fun idOf(description: String) = rule.onNodeWithContentDescription(description).fetchSemanticsNode().id

    /** Every touch over the closed room, up to the top of the screen, reaches the player; one on the room doesn't. */
    private fun assertPlayerAnswers() {
        val player = idOf(PLAYER)
        val room = screen.height - PEEK
        val silent = mutableListOf<String>()
        var onRoom: Int? = null
        rule.runOnUiThread {
            for (y in 4 until room.toInt() - 4 step 9) for (x in 4 until screen.width step 9) {
                if (touch(x.toFloat(), y.toFloat()) != player) silent += "$x,$y"
            }
            onRoom = touch(screen.width / 2f, room + 30f)
        }
        assertWithMessage("touches that don't reach the player (${silent.size})").that(silent.take(5)).isEmpty()
        assertThat(onRoom).isNotNull()
        assertThat(onRoom).isNotEqualTo(player)
    }

    @Test fun `in a private session a touch still finds the player's buttons`() {
        show(privateRoom)
        assertPlayerAnswers()
    }

    @Test fun `in a public session a touch still finds the player's buttons`() {
        show(publicRoom)
        assertPlayerAnswers()
    }

    @Test fun `a layer with cleared semantics over the player would silence it, which is what these tests look for`() {
        show(privateRoom) { Box(Modifier.fillMaxSize().clearAndSetSemantics { }) }
        val player = idOf(PLAYER)
        var middle: Int? = null
        rule.runOnUiThread { middle = touch(screen.width / 2f, screen.height / 2f) }
        assertThat(middle).isNotEqualTo(player)
    }

    @Test fun `a face on its way up keeps no button from a touch`() {
        show(privateRoom)
        rule.mainClock.autoAdvance = false
        facePlaced = false
        // One of the plain ones and a big one.
        assertThat(reactions.tryEmit(ServerMessage.Reaction("mia", "k:love"))).isTrue()
        assertThat(reactions.tryEmit(ServerMessage.Reaction("mia", "k:dance"))).isTrue()
        rule.mainClock.advanceTimeBy(800)
        assertThat(facePlaced).isTrue()
        assertPlayerAnswers()
    }

    @Test fun `with the room pulled up a touch over it finds the way to lower it`() {
        show(privateRoom)
        rule.runOnIdle {
            ui.panel.reducedMotion = true
            ui.panel.open()
        }
        val lower = idOf(rule.activity.getString(R.string.room_lower))
        var over: Int? = null
        rule.runOnUiThread { over = touch(screen.width / 2f, 60f) }
        assertThat(over).isEqualTo(lower)
    }

    @Test fun `the invite card says the code once, letter by letter`() {
        var opened = 0
        rule.setContent { StashTheme(darkTheme = true) { InviteCard("R2YHWS55", onClick = { opened++ }) } }
        rule.onNodeWithContentDescription(rule.activity.getString(R.string.invite_card_spoken, spokenCode("R2YHWS55")))
            // TalkBack reads a button's own texts after what the button says: with none, the code isn't read again as a word.
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Text))
            .assertHasClickAction()
            .performClick()
        assertThat(opened).isEqualTo(1)
    }

    /** The open room's row of people says [words], once, and opens the list of everyone. */
    private fun assertPeopleSay(room: ListenTogetherState.InRoom, words: String) {
        var opened = 0
        rule.setContent {
            StashTheme(darkTheme = true) {
                CrowdBand(crowdOf(room, FLOOR_FITS), room.myId, onShowEveryone = { opened++ }, private = room.isPrivate)
            }
        }
        rule.onNode(hasClickAction())
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(words)))
            // "host" on its own, read after the names, sounded as if the listener were the host (heard on a phone on 2026-12-28).
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Text))
            .performClick()
        assertThat(opened).isEqualTo(1)
    }

    /** [privateRoom] as Mia's phone has it: a guest of Rawn's. */
    private val asGuest = privateRoom.copy(myId = "mia", isHost = false)

    @Test fun `the row of people tells a guest who the host is`() = assertPeopleSay(asGuest, "Rawn, host. You")

    @Test fun `the row of people tells the host who is there`() = assertPeopleSay(privateRoom, "You, host. Mia")

    @Test fun `the row of people tells a host alone that nobody is there yet`() =
        assertPeopleSay(privateRoom.copy(members = privateRoom.members.take(1)), "You, host. Waiting for friends to join")

    @Test fun `the row of people says someone for a host without a name`() =
        assertPeopleSay(asGuest.copy(members = listOf(RoomMember("me"), RoomMember("mia", "Mia"))), "Someone, host. You")

    @Test fun `with the host's phone gone the row of people says only who is left`() =
        assertPeopleSay(asGuest.copy(members = listOf(RoomMember("mia", "Mia"), RoomMember("jo", "Jo"))), "You, Jo")

    @Test fun `in a public session the row of people tells a guest the host, the co-hosts and how many more`() {
        val crowd = listOf(RoomMember("me", "Rawn"), RoomMember("lee", "Lee")) +
            (1L..7L).map { RoomMember("g$it", "Guest $it", joinedAt = it) } + RoomMember("mia", "Mia", joinedAt = 8)
        assertPeopleSay(
            publicRoom.copy(
                myId = "mia",
                isHost = false,
                members = crowd,
                session = SessionInfo(station = "st", listeners = 10, cohosts = listOf("lee")),
                role = SessionRole.LISTENER,
            ),
            "Rawn, host. Lee, co-host. You, Guest 1, Guest 2 and 5 more",
        )
    }

    @Test fun `in a public session the row of people tells a co-host which one they are`() =
        assertPeopleSay(
            publicRoom.copy(
                myId = "lee",
                isHost = false,
                members = listOf(RoomMember("me", "Rawn"), RoomMember("lee", "Lee"), RoomMember("mia", "Mia")),
                session = SessionInfo(station = "st", listeners = 3, cohosts = listOf("lee")),
                role = SessionRole.COHOST,
            ),
            "Rawn, host. You, co-host. Mia",
        )

    private companion object {
        const val PLAYER = "The player"
        const val PEEK = RoomPanelMath.PEEK_DP
    }
}
