package com.stash.feature.community

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.model.community.CommunityPost
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.community.sessions.RecentRecapsViewModel
import com.stash.feature.community.sessions.SessionsViewModel
import com.stash.feature.community.sessions.UpcomingViewModel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Community page composed and scrolled: its chips are one row, wherever the page stands. At mdpi, a pixel is a dp. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CommunityScreenTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val hour = 3_600_000L
    private val now = System.currentTimeMillis()
    private val posts = List(40) {
        CommunityPost(id = "POST%04d".format(it), kind = if (it % 2 == 0) "playlist" else "song", title = "Pick $it", name = "Maya", count = 12, createdAt = now - (it + 1) * hour, up = 60 - it, down = 0)
    }

    private fun posts(shown: List<CommunityPost>) = mockk<CommunityViewModel>(relaxed = true) {
        every { state } returns MutableStateFlow(CommunityViewModel.UiState(tab = CommunityViewModel.Tab.ALL, posts = shown))
    }

    /**
     * The page, with a status bar [bar] high: under it, or, [framed] as the app does it (StashScaffold), below it, with
     * the bar's room already taken.
     */
    private fun show(bar: Int = STATUS_BAR, framed: Boolean = false) {
        val everyone = posts(posts)
        val yours = posts(emptyList())
        val sessions = mockk<SessionsViewModel>(relaxed = true) {
            every { state } returns MutableStateFlow(SessionsViewModel.UiState(on = true))
            every { room } returns MutableStateFlow(ListenTogetherState.Idle)
        }
        val front = mockk<FrontRowViewModel>(relaxed = true) {
            every { state } returns MutableStateFlow(FrontRowViewModel.UiState())
            every { listened } returns MutableStateFlow(emptyMap())
        }
        val recent = mockk<RecentRecapsViewModel>(relaxed = true) { every { recaps } returns MutableStateFlow(emptyList()) }
        val upcoming = mockk<UpcomingViewModel>(relaxed = true) { every { this@mockk.upcoming } returns MutableStateFlow(emptyList()) }
        rule.setContent {
            val page = @Composable {
                CommunityScreen(
                    mine = false, onBack = {}, onOpenPost = {}, onPost = {},
                    viewModel = everyone, mineModel = yours, sessions = sessions, front = front, recent = recent, upcomingModel = upcoming,
                )
            }
            StashTheme(darkTheme = true) {
                if (framed) {
                    Scaffold { inner -> Box(Modifier.fillMaxSize().padding(inner).consumeWindowInsets(inner)) { page() } }
                } else {
                    page()
                }
            }
        }
        rule.runOnUiThread {
            val page = rule.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            val bars = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, bar, 0, 0)).build()
            ViewCompat.dispatchApplyWindowInsets(page, bars)
        }
        rule.waitForIdle()
    }

    /** Where the first chip is. Every row of chips has one, so more than one of them is two rows at once. */
    private fun chip(at: String): Rect {
        val found = rule.onAllNodesWithText("Everything").fetchSemanticsNodes().filter { it.boundsInRoot.height > 0f }
        assertWithMessage("rows of chips $at").that(found).hasSize(1)
        return found.single().boundsInRoot
    }

    /** Drags the page by [by] a frame, [frames] times, and says where the first chip was in each. */
    private fun drag(by: Float, frames: Int): List<Rect> {
        val list = rule.onNode(hasScrollToIndexAction())
        rule.mainClock.autoAdvance = false
        list.performTouchInput { down(center) }
        val seen = List(frames) { frame ->
            list.performTouchInput { moveBy(Offset(0f, by)) }
            rule.mainClock.advanceTimeByFrame()
            chip("after $frame moves of $by")
        }
        // Stopped before it's let go, so nothing is flung on.
        rule.mainClock.advanceTimeBy(400)
        list.performTouchInput { move(300); up() }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        return seen
    }

    private fun moves(each: List<Float>) {
        assertThat(each.min()).isAtLeast(0f)
        assertThat(each.max()).isAtMost(13f)
    }

    @Test fun `there is one row of chips all the way up to the status bar, and back down`() {
        show()
        val home = chip("before the page moves")
        val up = drag(by = -12f, frames = 90)

        // They go up with the page, never further in one move than the page itself, and then stay under the status bar.
        moves((listOf(home) + up).zipWithNext { a, b -> a.top - b.top })
        val stuck = up.last()
        assertThat(stuck.top).isAtLeast(STATUS_BAR.toFloat())
        assertThat(stuck.top).isAtMost(STATUS_BAR + 20f)
        assertThat(up.takeLast(10).map { it.top }.toSet()).hasSize(1)
        // Back has come in beside them: they made room for it.
        assertThat(chip("at the top").left).isGreaterThan(home.left + 20f)
        rule.onAllNodesWithContentDescription("Back").assertCountEquals(1)

        val down = drag(by = 12f, frames = 100)
        moves(down.zipWithNext { a, b -> b.top - a.top })
        val back = chip("back where it was")
        assertThat(back.left).isWithin(0.5f).of(home.left)
        assertThat(back.top).isWithin(0.5f).of(home.top)
    }

    /** Where the last line of Front row is: the second one of "Post something". */
    private fun lastLine(): Rect =
        rule.onAllNodesWithText("A song or one of your playlists", useUnmergedTree = true).fetchSemanticsNodes().single().boundsInRoot

    /** Scrolls the page up, and says how far under Front row's last line the chips were in each frame, until it's at [bar]. */
    private fun gaps(bar: Int): List<Float> {
        val list = rule.onNode(hasScrollToIndexAction())
        rule.mainClock.autoAdvance = false
        list.performTouchInput { down(center) }
        val seen = mutableListOf<Float>()
        for (frame in 0 until 400) {
            list.performTouchInput { moveBy(Offset(0f, -3f)) }
            rule.mainClock.advanceTimeByFrame()
            val line = lastLine()
            // Its bounds end where the page does, so only a line that's whole counts, with room for the chips below it.
            if (line.top <= bar) break
            if (line.bottom < 840f) seen += chip("after $frame moves").top - line.bottom
        }
        list.performTouchInput { up() }
        return seen
    }

    @Test fun `in the app's frame the chips are under Post something, not over it`() {
        // A tall one, as over a camera in the screen: taller than the room there is between the two.
        val bar = 72
        show(bar, framed = true)
        val seen = gaps(bar)
        assertThat(seen.size).isGreaterThan(50)
        assertWithMessage("the least room under the line").that(seen.min()).isAtLeast(8f)
        assertWithMessage("the most room under the line").that(seen.max()).isAtMost(48f)
    }

    @Test fun `in the app's frame there is one row of chips too, and it stays right below the clock`() {
        show(framed = true)
        val home = chip("before the page moves")
        val up = drag(by = -12f, frames = 90)
        moves((listOf(home) + up).zipWithNext { a, b -> a.top - b.top })
        assertThat(up.last().top).isAtLeast(STATUS_BAR.toFloat())
        assertThat(up.last().top).isAtMost(STATUS_BAR + 20f)
        assertThat(up.takeLast(10).map { it.top }.toSet()).hasSize(1)
        val down = drag(by = 12f, frames = 100)
        moves(down.zipWithNext { a, b -> b.top - a.top })
        assertThat(chip("back where it was").top).isWithin(0.5f).of(home.top)
    }

    /** How bright the brightest of the page's pixels is in [place]. */
    private fun brightest(place: Rect): Int {
        lateinit var drawn: Bitmap
        rule.runOnUiThread {
            val view = rule.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            drawn = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(drawn))
        }
        return (place.top.toInt() until place.bottom.toInt()).maxOf { y ->
            (place.left.toInt() until place.right.toInt()).maxOf { x -> Color.red(drawn.getPixel(x, y)) }
        }
    }

    @Test fun `the chips never cover the end of Front row while they come up`() {
        // A tall one, as over a camera in the screen: the chips are nearly there while the last line is still under it.
        val bar = 72
        show(bar)
        val list = rule.onNode(hasScrollToIndexAction())
        rule.mainClock.autoAdvance = false
        list.performTouchInput { down(center) }
        var ink = 0
        var near = 0
        var underTheClock = false
        for (frame in 0 until 400) {
            list.performTouchInput { moveBy(Offset(0f, -3f)) }
            rule.mainClock.advanceTimeByFrame()
            val line = lastLine()
            underTheClock = line.top < bar
            if (underTheClock) break
            val close = line.top < bar + 45
            // Drawn once where nothing is near it yet, and then all the way up.
            if (line.bottom > 880f || (ink > 0 && !close)) continue
            val now = brightest(line)
            if (ink == 0) ink = now
            if (close) near++
            assertWithMessage("the line's ink, ${line.top.toInt()} from the top").that(now).isAtLeast(ink * 9 / 10)
        }
        list.performTouchInput { up() }
        assertThat(underTheClock).isTrue()
        assertThat(near).isGreaterThan(10)
        assertThat(ink).isGreaterThan(90)
    }

    @Test fun `a chip at the top still changes the list, and stays there`() {
        show()
        drag(by = -12f, frames = 90)
        val before = chip("at the top")
        rule.onNodeWithText("New").performClick()
        rule.waitForIdle()
        val new = rule.onAllNodesWithText("New").fetchSemanticsNodes().single { SemanticsProperties.Selected in it.config }
        assertThat(new.config.getOrNull(SemanticsProperties.Selected)).isTrue()
        assertThat(chip("on another list").top).isEqualTo(before.top)
        rule.onNodeWithText("Everything").assertIsDisplayed()
    }

    private companion object {
        const val STATUS_BAR = 24
    }
}
