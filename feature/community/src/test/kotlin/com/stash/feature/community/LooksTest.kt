package com.stash.feature.community

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.util.Base64
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.request.ImageResult
import coil3.request.SuccessResult
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.model.community.CommunityPost
import com.stash.core.model.community.CrowdFace
import com.stash.core.model.community.LiveSession
import com.stash.core.model.community.Station
import com.stash.core.model.community.StationLive
import com.stash.core.model.share.SharedTrack
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.community.sessions.RecentRecapsViewModel
import com.stash.feature.community.sessions.SessionsViewModel
import com.stash.feature.community.sessions.StationScreen
import com.stash.feature.community.sessions.StationViewModel
import com.stash.feature.community.sessions.UpcomingViewModel
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** TEMPORARY: draws the screens and prints them into the log, to be looked at. Not for the pull request. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w384dp-h840dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LooksTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val hour = 3_600_000L
    private val now = System.currentTimeMillis()
    private fun art(n: String) = "https://i.scdn.co/image/$n"

    private fun post(id: String, title: String, name: String, art: String, kind: String = "playlist", hours: Long = 5, up: Int = 12, heard: Boolean = false, mine: Boolean = false, artist: String? = null) =
        CommunityPost(id = id, kind = kind, title = title, name = name, count = 42, covers = listOf(art(art), art("teal"), art("pink"), art("white")), art = art(art).takeIf { kind == "song" }, artist = artist, createdAt = now - hours * hour, up = up, down = 1, heard = heard, mine = mine)

    private val drive = post("AAAAAAAA", "Late night drive", "Maya", "teal", hours = 74, up = 24)
    private val climb = post("BBBBBBBB", "Hide To Seek", "Sam", "pink", kind = "song", artist = "Laura Misch", up = 18, heard = true)
    private val white = post("CCCCCCCC", "Songs for a slow Sunday morning with the windows open", "Ines", "white", up = 11)
    private val dark = post("DDDDDDDD", "Rainy window", "Theo", "black", kind = "mix", hours = 30, up = 9)
    private val old = post("EEEEEEEE", "Road trip 2026", "Ana", "gold", hours = 24 * 12, up = 40)
    private val old2 = post("FFFFFFFF", "Bloom", "Kofi", "teal", kind = "song", artist = "The Paper Kites", hours = 24 * 9, up = 3, mine = true)
    private val jo = LiveSession(Station(id = "SSSSSSS1", name = "Night shift", hostName = "Jo", vibe = "Quiet ones after midnight", followers = 31, up = 9), room = "ROOM0001", track = SharedTrack("Let It Happen", "Tame Impala", artUrl = art("gold")), listeners = 14, crowd = listOf(CrowdFace("J", "a"), CrowdFace("M", "b"), CrowdFace("K", "c")))
    private val lou = jo.copy(station = Station(id = "SSSSSSS2", name = "Lou's attic", hostName = "Lou", up = 4), room = "ROOM0002", track = SharedTrack("Pink Moon", "Nick Drake", artUrl = art("pink")), listeners = 2)

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    @Before fun covers() {
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(rule.activity).components {
                add(object : Interceptor {
                    override suspend fun intercept(chain: Interceptor.Chain): ImageResult =
                        SuccessResult(image = cover(chain.request.data.toString().substringAfterLast('/')).asImage(), request = chain.request, dataSource = DataSource.MEMORY)
                })
            }.build(),
        )
    }

    private fun cover(name: String): Bitmap {
        val (a, b, c) = when (name) {
            "teal" -> Triple(0xFF0E4A56, 0xFF35B7A8, 0xFFF2E3B3)
            "pink" -> Triple(0xFFB23A6B, 0xFFF4A6B8, 0xFF3A1230)
            "gold" -> Triple(0xFFB5651D, 0xFFF3C35B, 0xFF5B1F1F)
            "black" -> Triple(0xFF000000, 0xFF0A0A0A, 0xFF3A3A3A)
            else -> Triple(0xFFFFFFFF, 0xFFFFFFFF, 0xFFE2E2E2)
        }
        val s = 600f
        val bmp = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, s, s, a.toInt(), b.toInt(), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, s, s, p)
        p.shader = null
        p.color = c.toInt()
        canvas.drawCircle(300f, 270f, 130f, p)
        canvas.drawRect(80f, 460f, 520f, 480f, p)
        canvas.drawRect(80f, 500f, 380f, 512f, p)
        return bmp
    }

    private fun settle(ms: Long = 4_000) {
        repeat(8) {
            Thread.sleep(40)
            rule.mainClock.advanceTimeBy(ms / 8)
            rule.runOnIdle { }
        }
    }

    private fun snap(name: String) {
        lateinit var bmp: Bitmap
        rule.runOnUiThread {
            val view = rule.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP).chunked(3000).forEachIndexed { i, part -> println("LOOK|$name|$i|$part") }
    }

    private fun show(dark: Boolean = true, amoled: Boolean = false, font: Float = 1f, content: @Composable () -> Unit) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            StashTheme(darkTheme = dark, amoled = amoled) {
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground, LocalDensity provides Density(LocalDensity.current.density, font)) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() }
                }
            }
        }
        settle()
    }

    private fun posts(vararg p: CommunityPost, tab: CommunityViewModel.Tab = CommunityViewModel.Tab.HOME) = mockk<CommunityViewModel>(relaxed = true) {
        every { state } returns MutableStateFlow(CommunityViewModel.UiState(tab = tab, posts = p.toList()))
    }

    private fun sessions(vararg live: LiveSession, following: List<Station> = emptyList(), mine: Station? = null, tuningIn: String? = null) = mockk<SessionsViewModel>(relaxed = true) {
        every { state } returns MutableStateFlow(SessionsViewModel.UiState(on = true, live = live.toList(), following = following, mine = mine, tuningIn = tuningIn))
        every { room } returns MutableStateFlow(ListenTogetherState.Idle)
    }

    private fun front(state: FrontRowViewModel.UiState = FrontRowViewModel.UiState(), heard: Map<String, CommunityListenTracker.Listened> = emptyMap()) = mockk<FrontRowViewModel>(relaxed = true) {
        every { this@mockk.state } returns MutableStateFlow(state)
        every { listened } returns MutableStateFlow(heard)
    }

    @Composable
    private fun Home(posts: CommunityViewModel, sessions: SessionsViewModel, front: FrontRowViewModel) = Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        CommunitySection(onOpenPost = {}, onSeeAll = {}, onPost = {}, viewModel = posts, sessions = sessions, front = front)
    }

    @Composable
    private fun Page(posts: CommunityViewModel, sessions: SessionsViewModel, live: Boolean = false) = CommunityScreen(
        mine = false, onBack = {}, onOpenPost = {}, onPost = {}, live = live,
        viewModel = posts, mineModel = posts(old2), sessions = sessions, front = front(),
        recent = mockk<RecentRecapsViewModel>(relaxed = true) { every { recaps } returns MutableStateFlow(emptyList()) },
        upcomingModel = mockk<UpcomingViewModel>(relaxed = true) { every { upcoming } returns MutableStateFlow(emptyList()) },
    )

    private fun pull(by: Float, frames: Int) {
        val list = rule.onNode(androidx.compose.ui.test.hasScrollToIndexAction())
        repeat(frames) {
            list.performTouchInput { moveBy(androidx.compose.ui.geometry.Offset(0f, by)) }
            rule.mainClock.advanceTimeByFrame()
        }
    }

    private fun chipsTop() = rule.onAllNodesWithText("Everything").fetchSemanticsNodes().first().boundsInRoot.top

    private fun chips(dark: Boolean, name: String) {
        val more = List(30) { listOf(drive, climb, white, this.dark, old2)[it % 5].copy(id = "MORE%04d".format(it), mine = false, title = listOf("Road trip 2026", "Bloom", "Rainy window", "Sunday slow", "After hours")[it % 5], createdAt = now - (it + 6) * hour, up = 8) }
        val a = posts(drive, climb, white, this.dark, *more.toTypedArray(), tab = CommunityViewModel.Tab.ALL); val s = sessions()
        show(dark = dark) { Page(a, s) }
        rule.runOnUiThread {
            val page = rule.activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(page, androidx.core.view.WindowInsetsCompat.Builder().setInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars(), androidx.core.graphics.Insets.of(0, 72, 0, 0)).build())
        }
        settle(1_000)
        snap("chips-$name-0-home")
        rule.onNode(androidx.compose.ui.test.hasScrollToIndexAction()).performTouchInput { down(center) }
        pull(-20f, 4)
        while (chipsTop() > 150f) pull(-20f, 1)
        snap("chips-$name-1-near")
        while (chipsTop() > 100f) pull(-8f, 1)
        snap("chips-$name-2-nearer")
        while (rule.onAllNodesWithContentDescription("Back").fetchSemanticsNodes().isEmpty()) pull(-4f, 1)
        snap("chips-$name-3-arrives")
        pull(-4f, 6)
        snap("chips-$name-4-makes-room")
        pull(-10f, 30)
        snap("chips-$name-5-stays")
    }

    @Test fun slide() {
        val a = posts(drive, climb, white, tab = CommunityViewModel.Tab.ALL); val s = sessions()
        show { Page(a, s) }
        rule.mainClock.advanceTimeBy(2_950)
        repeat(8) { i -> settle(120); snap("slide-$i") }
    }

    @Test fun chipsDark() = chips(true, "dark")

    @Test fun chipsLight() = chips(false, "light")
}
