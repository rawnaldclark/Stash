package com.stash.feature.library.madeforyou

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.madeforyou.Allowance
import com.stash.core.data.madeforyou.Answer
import com.stash.core.data.madeforyou.ListeningSummary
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
import com.stash.core.model.Track
import com.stash.core.media.PlayerRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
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

/**
 * Stash Bot off until someone turns it on, and no server called for it before that; and changing a playlist, which anyone can
 * do once it is on, supporter or not.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StashBotOnOffTest {

    private val none = ListeningSummary.Tile(0, emptyList())
    private val listening = ListeningSummary.Read(
        text = "Library: 100 songs.", songs = 100, liked = 100, plays = 1_000, since = "June",
        forgotten = none, onRepeat = none, skipped = none, artistsLately = emptyList(),
    )
    private val halah = Pick("Halah", "Mazzy Star", "", isNew = false, trackId = 1)
    private val left = Allowance(left = 3, of = 7, resetsAt = 1_767_571_200, free = true)

    private val made = mockk<MadeForYou> {
        coEvery { allowance() } returns Answer.Ok(left)
        coEvery { make(any(), any(), any(), any(), any()) } returns Answer.Ok(Version("Low Lamps", "", listOf(halah), left))
        coEvery { change(any(), any(), any(), any(), any(), any()) } returns Answer.Ok(Version("Another name", "Added one", listOf(halah, halah.copy(title = "Alison")), left))
        coEvery { keep(any(), any(), any()) } returns 7L
        coEvery { tracks(any()) } returns listOf(Track(id = 1, title = "Halah", artist = "Mazzy Star"))
    }
    private val supporter = mockk<SupporterRepository>()
    private val saved = mutableListOf<SavedPlaylist>()
    private val player = mockk<PlayerRepository>(relaxed = true)

    /** The page, as Home opens it for a playlist saved earlier ([opened]), or to make one. */
    private fun page(bot: StashBotPreference, opened: SavedPlaylist? = null, pass: OpusPass = OpusPass.None): MadeForYouViewModel {
        coEvery { supporter.opusPass(any(), any()) } returns pass
        return MadeForYouViewModel(
            made = made,
            summary = mockk<ListeningSummary> { coEvery { read(any()) } returns listening },
            supporter = supporter,
            artistImages = mockk<ArtistImageDao> { every { observeAll() } returns flowOf(emptyList()) },
            music = mockk<MusicRepository> { every { getAllPlaylists() } returns flowOf(emptyList()) },
            savedPlaylists = mockk<SavedPlaylists> {
                coEvery { recentSongs(any(), any(), any(), any()) } returns emptyList()
                coEvery { recentNotes(any(), any()) } returns emptyList()
                coEvery { put(capture(saved)) } returns Unit
                coEvery { get(7L) } returns opened
            },
            player = player,
            bot = bot,
            savedState = SavedStateHandle(if (opened != null) mapOf("playlistId" to 7L) else emptyMap()),
            context = RuntimeEnvironment.getApplication(),
        )
    }

    private val lamps = SavedPlaylist(7L, "Low Lamps", picks = listOf(SavedPick("Halah", "Mazzy Star", trackId = 1)), free = true)

    @Before fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun tearDown() = Dispatchers.resetMain()

    private suspend fun MadeForYouViewModel.until(condition: (MadeForYouUiState) -> Boolean) = withTimeout(60_000L) { state.first(condition) }

    private fun nothingAsked() {
        coVerify(exactly = 0) { supporter.opusPass(any(), any()) }
        coVerify(exactly = 0) { made.allowance() }
    }

    @Test fun `off, it opens with the question and asks no server anything until the yes`() = runBlocking<Unit> {
        val bot = StashBotPreference.Fixed()
        val page = page(bot)
        page.until { it.stage != Stage.Loading }
        assertThat(page.state.value.stage).isEqualTo(Stage.TurnOn)
        nothingAsked()
        // Not now: it stays off, and the next time it opens it asks again.
        val again = page(bot)
        assertThat(again.until { it.stage != Stage.Loading }.stage).isEqualTo(Stage.TurnOn)
        nothingAsked()
        again.viewModelScope.cancel() // left, as the app leaves it

        page.turnOn()
        val on = page.until { it.stage == Stage.Ask && !it.turningOn }
        assertThat(bot.current()).isTrue()
        assertThat(on.off).isFalse()
        assertThat(on.free).isTrue()
        assertThat(on.allowance).isEqualTo(left)
        coVerify(exactly = 1) { made.allowance() }

        // From then on it opens as it always did.
        assertThat(page(bot).until { it.stage != Stage.Loading }.stage).isEqualTo(Stage.Ask)
    }

    @Test fun `a supporter is asked too`() = runBlocking<Unit> {
        val page = page(StashBotPreference.Fixed(), pass = OpusPass.Ok("pass"))
        assertThat(page.until { it.stage != Stage.Loading }.stage).isEqualTo(Stage.TurnOn)
        nothingAsked()
        page.turnOn()
        assertThat(page.until { it.stage == Stage.Ask && !it.turningOn }.free).isFalse()
    }

    @Test fun `a saved playlist opens and plays with it off, and a change asks to turn it on`() = runBlocking<Unit> {
        val page = page(StashBotPreference.Fixed(), opened = lamps)
        val open = page.until { it.stage == Stage.Result }
        assertThat(open.version?.name).isEqualTo("Low Lamps")
        assertThat(open.off).isTrue()
        page.play()
        coVerify(timeout = 10_000) { player.setQueue(any(), any(), any()) }
        nothingAsked()

        page.askToTurnOn()
        assertThat(page.state.value.stage).isEqualTo(Stage.TurnOn)
        // Not now goes back to the playlist.
        page.leaveOffer()
        assertThat(page.state.value.stage).isEqualTo(Stage.Result)
        nothingAsked()

        page.askToTurnOn()
        page.turnOn()
        val on = page.until { it.stage == Stage.Result && !it.turningOn }
        assertThat(on.off).isFalse()
        assertThat(on.version?.name).isEqualTo("Low Lamps")
    }

    @Test fun `turned off in Settings while the page is open, a change asks to turn it on again`() = runBlocking<Unit> {
        coEvery { made.change(any(), any(), any(), any(), any(), any()) } returns Answer.Off
        val page = page(StashBotPreference.Fixed(on = true), opened = lamps)
        page.until { it.stage == Stage.Result && it.allowance != null }
        page.change("Longer")
        page.until { it.stage == Stage.TurnOn }
        page.leaveOffer()
        assertThat(page.state.value.stage).isEqualTo(Stage.Result)
        assertThat(page.state.value.off).isTrue()
        assertThat(page.state.value.version?.name).isEqualTo("Low Lamps")
    }

    @Test fun `turned off or on in Settings, a page that is open goes along`() = runBlocking<Unit> {
        val bot = StashBotPreference.Fixed(on = true)
        val playlist = page(bot, opened = lamps)
        playlist.until { it.stage == Stage.Result && it.free }
        val ask = page(bot)
        ask.until { it.stage == Stage.Ask && it.allowance != null }

        bot.setEnabled(false)
        // The playlist stays, with the row that offers to turn it on in place of the change box; the ask is the question.
        val off = playlist.until { it.off }
        assertThat(off.stage).isEqualTo(Stage.Result)
        assertThat(off.version?.name).isEqualTo("Low Lamps")
        assertThat(ask.until { it.off }.stage).isEqualTo(Stage.TurnOn)

        bot.setEnabled(true)
        val on = playlist.until { !it.off && it.offerFrom == null }
        assertThat(on.stage).isEqualTo(Stage.Result)
        assertThat(on.version?.name).isEqualTo("Low Lamps")
        assertThat(on.free).isTrue()
        assertThat(ask.until { it.stage == Stage.Ask }.off).isFalse()
    }

    @Test fun `someone who is not a supporter changes a playlist made earlier, and it is saved`() = runBlocking<Unit> {
        val page = page(StashBotPreference.Fixed(on = true), opened = lamps)
        page.until { it.stage == Stage.Result && it.free }
        page.change("Longer")
        page.until { it.making.ready && it.saved }
        page.openPlaylist()
        val s = page.state.value
        assertThat(s.stage).isEqualTo(Stage.Result)
        assertThat(s.version?.name).isEqualTo("Low Lamps")
        assertThat(s.version?.picks?.map { it.title }).containsExactly("Halah", "Alison").inOrder()
        assertThat(s.version?.did).isEqualTo("“Longer”: added one")
        assertThat(saved.last().picks.map { it.title }).containsExactly("Halah", "Alison").inOrder()
        // And it can be taken back
        page.undo()
        assertThat(page.state.value.version?.picks?.map { it.title }).containsExactly("Halah")
    }

    @Test fun `a playlist says who made the version shown, a supporter's model or the free one`() = runBlocking<Unit> {
        // Made while they supported Stash; changed after that lapsed.
        val page = page(StashBotPreference.Fixed(on = true), opened = lamps.copy(free = false))
        page.until { it.stage == Stage.Result && it.free }
        assertThat(page.state.value.version?.free).isFalse()
        page.change("Longer")
        page.until { it.making.ready && it.saved }
        assertThat(page.state.value.version?.free).isTrue()
        assertThat(saved.last().free).isTrue()
        page.undo()
        assertThat(page.state.value.version?.free).isFalse()
    }

    @Test fun `with the week used up a change says so on the playlist, which stays as it was`() = runBlocking<Unit> {
        coEvery { made.change(any(), any(), any(), any(), any(), any()) } returns Answer.AllowanceUsed(left.copy(left = 0))
        val page = page(StashBotPreference.Fixed(on = true), opened = lamps)
        page.until { it.stage == Stage.Result && it.free }
        page.change("Longer")
        val s = page.until { it.message != null }
        assertThat(s.stage).isEqualTo(Stage.Result)
        assertThat(s.message).startsWith("That's all the changes for this week. More on January 5")
        assertThat(s.version?.picks?.map { it.title }).containsExactly("Halah")
        assertThat(s.changing).isFalse()
    }

    @Test fun `a playlist made now is marked as made without cloud songs, and an older one is not by a change`() = runBlocking<Unit> {
        val new = page(StashBotPreference.Fixed(on = true))
        new.until { it.stage == Stage.Ask }
        new.make(surprise = true)
        new.until { it.saved }
        assertThat(saved.last().withoutCloud).isTrue()

        val old = page(StashBotPreference.Fixed(on = true), opened = lamps)
        old.until { it.stage == Stage.Result && it.free }
        old.change("Longer")
        old.until { it.making.ready && it.saved }
        assertThat(saved.last().withoutCloud).isFalse()
    }
}
