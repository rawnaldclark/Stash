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
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performScrollToIndex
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

    private fun posts(vararg p: CommunityPost) = mockk<CommunityViewModel>(relaxed = true) {
        every { state } returns MutableStateFlow(CommunityViewModel.UiState(tab = CommunityViewModel.Tab.ALL, posts = p.toList()))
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

    @Test fun home() {
        val a = posts(drive, climb, white, dark); val s = sessions(); val f = front(FrontRowViewModel.UiState(current = drive.id, playing = true), mapOf(drive.id to CommunityListenTracker.Listened(14_000)))
        show { Home(a, s, f) }
        snap("home-dark")
        rule.mainClock.advanceTimeBy(4_200)
        settle(400)
        snap("home-dark-moving")
        settle(3_000)
        snap("home-dark-next")
    }

    @Test fun homeLiveLight() {
        val a = posts(drive, climb, white, dark); val s = sessions(jo, lou); val f = front()
        show(dark = false) { Home(a, s, f) }
        snap("home-live-light")
    }

    @Test fun homeWhiteCover() {
        val a = posts(white, drive); val s = sessions(); val f = front()
        show { Home(a, s, f) }
        snap("home-white-dark")
    }

    @Test fun homeBlackCoverLight() {
        val a = posts(dark, drive); val s = sessions(); val f = front()
        show(dark = false) { Home(a, s, f) }
        snap("home-black-light")
    }

    @Test fun homeBigFont() {
        val a = posts(white, drive, climb, dark); val s = sessions(); val f = front()
        show(font = 1.6f) { Home(a, s, f) }
        snap("home-bigfont")
    }

    @Test @Config(qualifiers = "w1000dp-h600dp-mdpi") fun homeWide() {
        val a = posts(drive, climb, white, dark); val s = sessions(); val f = front()
        show { Home(a, s, f) }
        snap("home-wide")
    }

    @Test fun page() {
        val a = posts(white, drive, climb, dark, old); val s = sessions(jo)
        show { Page(a, s) }
        snap("page-dark")
        rule.onAllNodes(hasScrollToIndexAction())[0].performScrollToIndex(2)
        settle(800)
        snap("page-pinned")
    }

    @Test fun pageLive() {
        val a = posts(climb, white, drive); val s = sessions(jo, lou, following = listOf(Station(id = "SSSSSSS3", name = "Vinyl hour", following = true)), mine = Station(id = "MMMMMMMM", name = "Rawn's room", mine = true))
        show(amoled = true) { Page(a, s, live = true) }
        rule.onAllNodes(hasScrollToIndexAction())[0].performScrollToIndex(1)
        settle(800)
        snap("page-live-amoled")
    }

    @Test fun pageLight() {
        val a = posts(climb, white, drive, dark, old); val s = sessions()
        show(dark = false) { Page(a, s) }
        snap("page-light")
    }

    @Test fun postPlaylist() {
        val songs = listOf("Hide To Seek" to "pink", "Let It Happen" to "gold", "Bloom" to "teal", "Pink Moon" to "white").map { (t, c) -> SharedTrack(t, "Someone", artUrl = art(c)) }
        val vm = mockk<CommunityPostViewModel>(relaxed = true) {
            every { state } returns MutableStateFlow(CommunityPostViewModel.UiState.Loaded(white.copy(tracks = songs)))
            every { related } returns MutableStateFlow(emptyList())
            every { openingArtist } returns MutableStateFlow(false)
            every { listened } returns MutableStateFlow(emptyMap())
        }
        show { CommunityPostScreen({}, {}, {}, { _, _, _ -> }, vm) }
        snap("post-playlist-white-dark")
    }

    @Test fun postSong() {
        val vm = mockk<CommunityPostViewModel>(relaxed = true) {
            every { state } returns MutableStateFlow(CommunityPostViewModel.UiState.Loaded(climb.copy(track = SharedTrack("Hide To Seek", "Laura Misch", artUrl = art("pink")))))
            every { related } returns MutableStateFlow(listOf(drive, white, dark))
            every { openingArtist } returns MutableStateFlow(false)
            every { listened } returns MutableStateFlow(emptyMap())
        }
        show(dark = false) { CommunityPostScreen({}, {}, {}, { _, _, _ -> }, vm) }
        snap("post-song-light")
    }

    private fun station(station: Station, live: StationLive?) = mockk<StationViewModel>(relaxed = true) {
        every { state } returns MutableStateFlow(StationViewModel.UiState.Loaded(station, live))
        every { message } returns MutableStateFlow(null)
    }

    @Test fun stationLive() {
        val vm = station(jo.station, StationLive(jo.room, jo.track, jo.listeners, crowd = jo.crowd)); val s = sessions()
        show { StationScreen({}, {}, {}, vm, s) }
        snap("station-live")
    }

    @Test fun stationOff() {
        val vm = station(jo.station, null); val s = sessions()
        show(dark = false) { StationScreen({}, {}, {}, vm, s) }
        snap("station-off-light")
    }

    @Test fun invite() {
        show { CommunityInvite(CommunityHostViewModel.Played("Hide To Seek", art("pink")), {}, {}) }
        snap("invite")
    }

    @Test fun loadingAndEmpty() {
        val a = mockk<CommunityViewModel>(relaxed = true) { every { state } returns MutableStateFlow(CommunityViewModel.UiState()) }
        val s = sessions(); val f = front()
        show { Home(a, s, f) }
        snap("home-loading")
    }

    @Test fun emptyHome() {
        val a = posts(); val s = sessions(); val f = front()
        show { Home(a, s, f) }
        snap("home-empty")
    }
}
