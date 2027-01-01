package com.stash.core.ui.covers

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.stash.core.model.CoverTransition
import kotlinx.coroutines.CompletableDeferred
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CoverSwapTest {
    @get:Rule val compose = createComposeRule()

    private var cover by mutableStateOf("a")
    private var song by mutableStateOf<Any?>(0)
    private var place by mutableStateOf(0)
    private var animate by mutableStateOf(true)
    private var transition by mutableStateOf<CoverTransition?>(CoverTransition.PUSH_SIDEWAYS)
    private lateinit var state: CoverSwapState
    private var built = mutableListOf<String>()
    private var ready: suspend (Any?) -> Unit = {}

    private fun start() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            state = rememberCoverSwapState(cover, song, place, transition, animate) { ready(it) }
            CoverSwap(state, transition, RectangleShape, Modifier.size(100.dp)) { c, m ->
                remember { built += c as String }
                Box(m)
            }
        }
        compose.mainClock.advanceTimeByFrame()
    }

    private fun to(next: String, at: Int) {
        cover = next
        song = at
        place = at
        frames()
    }

    /** What was set is composed, and its effects have begun: the clock is the test's own, so nothing else tells Compose. */
    private fun frames() {
        Snapshot.sendApplyNotifications()
        repeat(2) { compose.mainClock.advanceTimeByFrame() }
    }

    private fun after(ms: Long) = compose.mainClock.advanceTimeBy(ms)

    @Test fun `the next cover comes in over a second and is never built twice`() {
        start()
        to("b", 1)
        after(500)
        assertThat(state.swap).isEqualTo(Swap(lower = "a", upper = "b", on = true))
        assertThat(state.done.value).isWithin(0.1f).of(0.5f)
        after(600)
        assertThat(state.swap).isNull()
        assertThat(state.settled).isEqualTo("b")
        assertThat(built).containsExactly("a", "b").inOrder()
    }

    @Test fun `going back reads the animation backwards`() {
        place = 4
        song = 4
        start()
        to("z", 3)
        after(100)
        val swap = state.swap!!
        assertThat(swap).isEqualTo(Swap(lower = "z", upper = "a", on = false))
        // Hardly begun: nearly all of the way at the upper, old cover.
        assertThat(state.between(swap)).isGreaterThan(0.9f)
    }

    @Test fun `a newer cover takes the new one's place and the movement carries on`() {
        start()
        to("b", 1)
        after(500)
        val at = state.done.value
        to("c", 2)
        assertThat(state.swap).isEqualTo(Swap("a", "c", on = true))
        assertThat(state.done.value).isAtLeast(at)
        after(600)
        assertThat(state.settled).isEqualTo("c")
    }

    @Test fun `the old cover again goes back the way it came`() {
        start()
        to("b", 1)
        after(400)
        val at = state.done.value
        to("a", 0)
        after(100)
        assertThat(state.swap).isEqualTo(Swap("a", "b", on = true))
        assertThat(state.done.value).isLessThan(at)
        after(600)
        assertThat(state.swap).isNull()
        assertThat(state.settled).isEqualTo("a")
    }

    @Test fun `a swipe brings its own cover in, at once`() {
        start()
        animate = false
        frames()
        to("b", 1)
        // The swipe is over: nothing plays after it.
        animate = true
        frames()
        after(50)
        assertThat(state.swap).isNull()
        assertThat(state.settled).isEqualTo("b")
        assertThat(built).containsExactly("a", "b").inOrder()
        // And the song after it is animated from there.
        to("c", 2)
        after(100)
        assertThat(state.swap).isEqualTo(Swap("b", "c", on = true))
    }

    @Test fun `off, covers change as they always did`() {
        transition = null
        start()
        to("b", 1)
        assertThat(state.swap).isNull()
        assertThat(state.settled).isEqualTo("b")
    }

    @Test fun `the old cover waits for the new picture, but not for ever`() {
        val picture = CompletableDeferred<Unit>()
        ready = { picture.await() }
        start()
        to("b", 1)
        after(300)
        assertThat(state.swap).isNull()
        assertThat(built).containsExactly("a")
        after(600)
        assertThat(state.swap).isEqualTo(Swap("a", "b", on = true))
    }

    @Test fun `the same song's cover from another address moves nothing`() {
        start()
        to("b", 1)
        after(1100)
        assertThat(state.settled).isEqualTo("b")
        to("b, bigger", 1)
        assertThat(state.swap).isNull()
        assertThat(state.settled).isEqualTo("b, bigger")
        // The next song is animated from it.
        to("c", 2)
        after(100)
        assertThat(state.swap).isEqualTo(Swap("b, bigger", "c", on = true))
    }

    @Test fun `another address halfway in takes over without a jump`() {
        start()
        to("b", 1)
        after(500)
        val at = state.done.value
        to("b, bigger", 1)
        assertThat(state.swap).isEqualTo(Swap("a", "b, bigger", on = true))
        assertThat(state.done.value).isAtLeast(at)
        after(600)
        assertThat(state.settled).isEqualTo("b, bigger")
    }

    @Test fun `a picture still loading stops nothing and leaves nothing empty`() {
        start()
        to("b", 1)
        after(500)
        val picture = CompletableDeferred<Unit>()
        ready = { picture.await() }
        val at = state.done.value
        to("b, bigger", 1)
        after(200)
        assertThat(state.swap).isEqualTo(Swap("a", "b", on = true))
        assertThat(state.done.value).isGreaterThan(at + 0.1f)
        after(400)
        // Settled, with the picture it has: the other address is shown once its picture is there.
        assertThat(state.swap).isNull()
        assertThat(state.settled).isEqualTo("b")
        assertThat(built).containsExactly("a", "b").inOrder()
        picture.complete(Unit)
        frames()
        after(50)
        assertThat(state.swap).isNull()
        assertThat(state.settled).isEqualTo("b, bigger")
        assertThat(built).containsExactly("a", "b", "b, bigger").inOrder()
    }

    @Test fun `a list played from the top, over another list's top, is a new song`() {
        start()
        song = "other"
        cover = "b"
        frames()
        after(100)
        assertThat(state.swap).isEqualTo(Swap("a", "b", on = true))
    }

    @Test fun `the first song is simply there`() {
        song = null
        start()
        to("b", 0)
        assertThat(state.swap).isNull()
        assertThat(state.settled).isEqualTo("b")
    }

    @Test fun `songs of one album move nothing, and count for the next one's way`() {
        start()
        to("a", 1)
        to("a", 2)
        assertThat(state.swap).isNull()
        to("z", 1)
        after(100)
        assertThat(state.swap!!.on).isFalse()
    }
}
