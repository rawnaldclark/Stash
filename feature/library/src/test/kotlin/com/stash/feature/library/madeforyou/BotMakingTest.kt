package com.stash.feature.library.madeforyou

import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.madeforyou.Answer
import com.stash.core.data.madeforyou.BotRun
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.Live
import com.stash.core.data.madeforyou.MadeForYou
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.SavedPick
import com.stash.core.data.madeforyou.SavedPlaylist
import com.stash.core.data.madeforyou.SavedPlaylists
import com.stash.core.data.madeforyou.Version
import com.stash.core.data.prefs.StashBotPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.supporter.OpusPass
import com.stash.core.data.supporter.SupporterRepository
import com.stash.core.data.sync.SyncNotificationManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/** A playlist goes on being made when its page is left, and is there, told once, when the listener comes back. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BotMakingTest {

    private val none = ListeningSummary.Tile(0, emptyList())
    private val listening = ListeningSummary.Read(
        text = "Library: 100 songs.", songs = 100, liked = 100, plays = 1_000, since = "June",
        forgotten = none, onRepeat = none, skipped = none, artistsLately = emptyList(),
    )
    private val halah = Pick("Halah", "Mazzy Star", "", isNew = false, trackId = 1, art = "halah.jpg")

    /** The Worker's answer, held back until a test gives it. */
    private var answer = CompletableDeferred<Answer<Version>>()
    private val made = mockk<MadeForYou> {
        coEvery { allowance() } returns Answer.Failed
        coEvery { make(any(), any(), any(), any(), any()) } coAnswers {
            arg<(Live) -> Unit>(4)(Live.Landed(halah, ""))
            answer.await()
        }
        coEvery { keep(any(), any(), any()) } returns 1L
        coEvery { spares(any(), any(), any()) } returns emptyList()
    }
    private val kept = mockk<SavedPlaylists> {
        coEvery { recentSongs(any(), any(), any(), any()) } returns emptyList()
        coEvery { recentNotes(any(), any()) } returns emptyList()
        coEvery { put(any()) } returns Unit
        coEvery { get(5L) } returns SavedPlaylist(5L, "Rainy Sunday", picks = listOf(SavedPick("Alison", "Slowdive")))
    }
    private val music = mockk<MusicRepository> {
        every { getAllPlaylists() } returns flowOf(emptyList())
        every { getTracksByPlaylist(any()) } returns flowOf(emptyList())
        coEvery { getPlaylistWithTracks(any()) } returns null
    }
    private val told = mockk<SyncNotificationManager>(relaxed = true)
    private val run = BotRun(ApplicationProvider.getApplicationContext(), told)
    private lateinit var making: BotMaking

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        making = BotMaking(
            context = RuntimeEnvironment.getApplication(),
            made = made,
            summary = mockk { coEvery { read(any()) } returns listening },
            supporter = mockk<SupporterRepository> { coEvery { opusPass(any(), any()) } returns OpusPass.None },
            artistImages = mockk<ArtistImageDao> { every { observeAll() } returns flowOf(emptyList()) },
            music = music, savedPlaylists = kept, player = mockk(relaxed = true), bot = StashBotPreference.Fixed(on = true),
            deletes = mockk(relaxed = true), radioStarter = mockk(relaxed = true),
            openings = mockk { coEvery { read(any(), any()) } returns emptyList() }, swaps = mockk(relaxed = true), run = run,
        )
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private suspend fun BotSession.until(condition: (MadeForYouUiState) -> Boolean) = withTimeout(60_000L) { state.first(condition) }

    /** A page in front of the listener, ready to be asked. */
    private suspend fun page(playlistId: Long? = null, ask: String = ""): BotSession {
        val s = making.open(playlistId, ask)
        making.shown(s, visible = true)
        s.until { it.stage != Stage.Loading && it.read != null }
        return s
    }

    /** Leaves the page, as the listener does. */
    private fun BotSession.leave() {
        making.shown(this, visible = false)
        making.left(this)
    }

    private val lamps = Answer.Ok(Version("Low Lamps", "", listOf(halah), null))
    private fun toldNothing() = verify(exactly = 0) { told.showStashBot(any(), any(), any()) }

    @Test fun `left while it is made, it goes on, is told once, and the next page has it`() = runBlocking<Unit> {
        val first = page()
        first.setAsk("rainy Sunday")
        first.make()
        val now = run.now.value!!
        assertThat(listOf(now.title, now.got, now.of, now.covers)).isEqualTo(listOf("rainy Sunday", 1, 25, listOf("halah.jpg")))
        first.leave()
        assertThat(run.now.value).isNotNull()

        answer.complete(lamps)
        withTimeout(60_000L) { run.now.first { it == null } }
        verify(exactly = 1) { told.showStashBot("“Low Lamps” is ready", "1 song, made by Stash Bot", 1L) }
        coVerify(exactly = 1) { made.keep("Low Lamps", listOf(halah), null) }

        val back = page()
        assertThat(back).isSameInstanceAs(first)
        assertThat(back.state.value.stage).isEqualTo(Stage.Result)
        verify(exactly = 1) { told.cancelStashBot() }
        // Seen now: the page after that starts with a new ask.
        back.leave()
        val next = page()
        assertThat(next).isNotSameInstanceAs(first)
        assertThat(next.state.value.stage).isEqualTo(Stage.Ask)
    }

    @Test fun `come back while it is at work, the same making is there, and it is not told when it ends in front of them`() = runBlocking<Unit> {
        val first = page()
        first.make(surprise = true)
        first.leave()
        val back = page()
        assertThat(back).isSameInstanceAs(first)
        assertThat(back.state.value.stage).isEqualTo(Stage.Building)
        answer.complete(lamps)
        back.until { it.saved }
        assertThat(run.now.value).isNull()
        toldNothing()
    }

    @Test fun `with the app put away on its page, it is told too`() = runBlocking<Unit> {
        val page = page()
        page.make(surprise = true)
        making.shown(page, visible = false)
        answer.complete(lamps)
        page.until { it.saved }
        verify(exactly = 1) { told.showStashBot(any(), any(), 1L) }
        making.shown(page, visible = true)
        assertThat(page.state.value.stage).isEqualTo(Stage.Result)
    }

    @Test fun `one playlist at a time, and the other page says which is being made`() = runBlocking<Unit> {
        val first = page()
        first.setAsk("rainy Sunday")
        first.make()
        first.leave()
        val other = page(playlistId = 5L)
        assertThat(other).isNotSameInstanceAs(first)
        other.change("slower at the end")
        assertThat(other.state.value.message).contains("still making “rainy Sunday”")
        assertThat(other.state.value.stage).isEqualTo(Stage.Result)
        coVerify(exactly = 0) { made.change(any(), any(), any(), any(), any(), any()) }
        // Looking at another playlist meanwhile loses nothing.
        other.leave()
        assertThat(page()).isSameInstanceAs(first)
    }

    @Test fun `words that come from New mix while it is at work wait on its line`() = runBlocking<Unit> {
        val first = page()
        first.make(surprise = true)
        first.leave()
        val back = page(ask = "songs for a long drive home")
        assertThat(back).isSameInstanceAs(first)
        assertThat(back.state.value.ask).isEqualTo("songs for a long drive home")
        assertThat(back.state.value.message).contains("still on this one")
        assertThat(back.working).isTrue()
    }

    @Test fun `if it can't be made while they are away, that is told, and the page says why`() = runBlocking<Unit> {
        val first = page()
        first.setAsk("rainy Sunday")
        first.make()
        first.leave()
        answer.complete(Answer.Unreachable)
        withTimeout(60_000L) { run.now.first { it == null } }
        verify(exactly = 1) { told.showStashBot("Stash Bot couldn't finish", match { "connection" in it }, 0L) }
        val back = page()
        assertThat(back.state.value.stage).isEqualTo(Stage.Ask)
        assertThat(back.state.value.ask).isEqualTo("rainy Sunday") // nothing to type again
        assertThat(back.state.value.message).contains("connection")
    }

    @Test fun `put away on its page when it fails, they still read why once they are back`() = runBlocking<Unit> {
        val page = page()
        page.make(surprise = true)
        making.shown(page, visible = false)
        answer.complete(Answer.Unreachable)
        page.until { it.message != null }
        page.dismissMessage() // the page takes its messages away by itself after a while
        making.shown(page, visible = true)
        assertThat(page.state.value.message).contains("connection")
    }

    @Test fun `Stop ends it, and nothing is told`() = runBlocking<Unit> {
        val page = page()
        page.make(surprise = true)
        page.backToAsk()
        assertThat(run.now.value).isNull()
        assertThat(page.working).isFalse()
        page.leave()
        toldNothing()
        coVerify(exactly = 0) { made.keep(any(), any(), any()) }
    }

    @Test fun `much later, or with something new to say, Stash Bot starts with a new ask`() = runBlocking<Unit> {
        for (later in listOf(true, false)) {
            answer = CompletableDeferred()
            val first = page()
            first.make(surprise = true)
            first.leave()
            answer.complete(lamps)
            withTimeout(60_000L) { run.now.first { it == null } }
            if (later) ShadowSystemClock.advanceBy(Duration.ofMinutes(31))
            val next = page(ask = if (later) "" else "something loud")
            assertThat(next).isNotSameInstanceAs(first)
            assertThat(next.state.value.stage).isEqualTo(Stage.Ask)
            next.leave()
        }
    }

    @Test fun `open twice, it stays for the page that is left`() = runBlocking<Unit> {
        val one = page()
        one.make(surprise = true)
        val two = page()
        assertThat(two).isSameInstanceAs(one)
        making.left(one)
        answer.complete(lamps)
        two.until { it.saved }
        toldNothing()
        two.setAsk("still open")
        assertThat(two.state.value.ask).isEqualTo("still open")
    }
}
