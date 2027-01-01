package com.stash.feature.library.madeforyou

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.madeforyou.Answer
import com.stash.core.data.madeforyou.Brief
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.MadeForYou
import com.stash.core.data.madeforyou.Opening
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.SavedPlaylist
import com.stash.core.data.madeforyou.SavedPlaylists
import com.stash.core.data.madeforyou.SwapSongs
import com.stash.core.data.madeforyou.Version
import com.stash.core.data.madeforyou.WireSong
import com.stash.core.data.prefs.StashBotPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.supporter.OpusPass
import com.stash.core.data.supporter.SupporterRepository
import com.stash.core.model.MusicSource
import com.stash.core.model.Playlist
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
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

/** What the page does with a playlist besides asking for one: swapping a song, leaving artists out, its length, the openings. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BotSessionTest {

    private val none = ListeningSummary.Tile(0, emptyList())
    private val listening = ListeningSummary.Read(
        text = "Library: 100 songs.", songs = 100, liked = 100, plays = 1_000, since = "June",
        forgotten = none, onRepeat = none, skipped = none, artistsLately = emptyList(),
    )

    private fun mine(title: String, id: Long) = Pick(title, "Mazzy Star", "", isNew = false, trackId = id)
    private fun new(title: String, artist: String = "Low") = Pick(title, artist, "", isNew = true)

    private val halah = mine("Halah", 1)
    private val lullaby = new("Lullaby")
    private val spareOne = new("Words", "Grouper")
    private val spareTwo = new("Myth", "Beach House")

    private val briefs = mutableListOf<Brief>()
    private val taken = mutableListOf<List<Pick>>()
    private val made = mockk<MadeForYou> {
        coEvery { allowance() } returns Answer.Failed
        coEvery { make(any(), capture(briefs), any(), any(), any()) } returns Answer.Ok(Version("Low Lamps", "", listOf(halah, lullaby), null))
        coEvery { change(any(), any(), any(), any(), capture(taken), any()) } returns Answer.Ok(Version("Other", "Done", listOf(halah, spareTwo), null))
        coEvery { keep(any(), any(), any()) } returns 1L
        coEvery { spares(any(), any(), any()) } returns listOf(spareOne, spareTwo)
    }
    private val store = mutableListOf<SavedPlaylist>()
    private val playlists = MutableStateFlow<List<Playlist>>(emptyList())
    private val swaps = mockk<SwapSongs> { coEvery { own(any(), any(), any(), any()) } returns mine("Fade Into You", 2) }
    private val midnight = Opening("What I play after midnight", null, listOf(WireSong("Roads", "Portishead", fromLibrary = true, trackId = 9)))

    @Before fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun tearDown() = Dispatchers.resetMain()

    private suspend fun page(): BotSession = BotSession(
        context = RuntimeEnvironment.getApplication(),
        made = made,
        summary = mockk { coEvery { read(any()) } returns listening },
        supporter = mockk<SupporterRepository> { coEvery { opusPass(any(), any()) } returns OpusPass.None },
        artistImages = mockk<ArtistImageDao> { every { observeAll() } returns flowOf(emptyList()) },
        music = mockk<MusicRepository> {
            every { getAllPlaylists() } returns playlists
            every { getTracksByPlaylist(any()) } returns flowOf(emptyList())
            coEvery { getPlaylistWithTracks(any()) } returns null
        },
        savedPlaylists = mockk<SavedPlaylists> {
            coEvery { recentSongs(any(), any(), any(), any()) } returns emptyList()
            coEvery { recentNotes(any(), any()) } returns emptyList()
            coEvery { put(capture(store)) } returns Unit
        },
        player = mockk(relaxed = true),
        bot = StashBotPreference.Fixed(on = true),
        scope = pageScope(),
        openings = mockk { coEvery { read(any(), any()) } returns listOf(midnight) },
        swaps = swaps,
    ).also { it.until { s -> s.stage == Stage.Ask && s.read != null && s.openings.isNotEmpty() } }

    private suspend fun BotSession.until(condition: (MadeForYouUiState) -> Boolean) = withTimeout(60_000L) { state.first(condition) }
    private suspend fun BotSession.madeOne() = also {
        make(surprise = true)
        until { it.saved }
        openPlaylist()
        assertThat(state.value.stage).isEqualTo(Stage.Result)
    }
    private fun BotSession.shown() = state.value.version!!.picks.map { it.title }

    @Test fun `a new song is swapped for one already looked up, marked, and can be undone, and nobody is asked`() = runBlocking<Unit> {
        val page = page().madeOne()
        page.swap(lullaby)
        page.until { it.at == 1 && it.saved }
        assertThat(page.shown()).containsExactly("Halah", "Words").inOrder()
        assertThat(page.state.value.version!!.marks).containsExactly(spareOne.key)
        assertThat(markedWords(page.state.value.version!!, RuntimeEnvironment.getApplication().resources)).isEqualTo("1 song came in, marked below")
        assertThat(page.state.value.version!!.did).isEqualTo("Words took the place of Lullaby.")
        // The one that went out doesn't come back by itself.
        page.swap(spareOne)
        page.until { it.at == 2 && it.saved }
        assertThat(page.shown()).containsExactly("Halah", "Myth").inOrder()

        page.undo()
        page.undo()
        page.until { it.saved }
        assertThat(page.shown()).containsExactly("Halah", "Lullaby").inOrder()
        assertThat(markedWords(page.state.value.version!!, RuntimeEnvironment.getApplication().resources)).isNull()
        coVerify(exactly = 1) { made.make(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { made.change(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { made.spares(any(), any(), any()) }
    }

    @Test fun `one of their own is swapped for another of their own`() = runBlocking<Unit> {
        val page = page().madeOne()
        page.swap(halah)
        page.until { it.at == 1 }
        assertThat(page.shown()).containsExactly("Fade Into You", "Lullaby").inOrder()
    }

    @Test fun `with nothing to swap in, the playlist stays and it says so`() = runBlocking<Unit> {
        coEvery { made.spares(any(), any(), any()) } returns emptyList()
        coEvery { swaps.own(any(), any(), any(), any()) } returns null
        val page = page().madeOne()
        page.swap(lullaby)
        page.until { it.message != null }
        assertThat(page.shown()).containsExactly("Halah", "Lullaby").inOrder()
        assertThat(page.state.value.swapping).isNull()
    }

    @Test fun `a change marks what came in, and is told what was taken out`() = runBlocking<Unit> {
        val page = page().madeOne()
        page.swap(lullaby)
        page.until { it.at == 1 && it.saved }
        page.change("dreamier")
        page.until { it.at == 2 && it.saved }
        assertThat(taken.single().map { it.title }).containsExactly("Lullaby")
        assertThat(page.state.value.version!!.marks).containsExactly(spareTwo.key)
        assertThat(page.state.value.version!!.name).isEqualTo("Low Lamps")
    }

    @Test fun `a change that can't go out leaves its words on the line, to ask again`() = runBlocking<Unit> {
        coEvery { made.change(any(), any(), any(), any(), any(), any()) } returns Answer.Unreachable
        val page = page().madeOne()
        page.setDraft("slower, and no drums")
        page.change(page.state.value.draft)
        page.until { it.message != null }
        assertThat(page.state.value.stage).isEqualTo(Stage.Result)
        assertThat(page.state.value.changing).isFalse()
        assertThat(page.state.value.draft).isEqualTo("slower, and no drums")

        // Back online, it is made, and the line is empty again.
        coEvery { made.change(any(), any(), any(), any(), any(), any()) } returns Answer.Ok(Version("Other", "Done", listOf(halah, spareTwo), null))
        page.change(page.state.value.draft)
        page.until { it.at == 1 && it.saved }
        assertThat(page.state.value.draft).isEmpty()
    }

    @Test fun `one of the four changes leaves what is typed on the line alone`() = runBlocking<Unit> {
        coEvery { made.change(any(), any(), any(), any(), any(), any()) } returns Answer.Unreachable
        val page = page().madeOne()
        page.setDraft("more piano")
        page.change("Longer")
        page.until { it.message != null }
        assertThat(page.state.value.draft).isEqualTo("more piano")
    }

    @Test fun `a change that is stopped gives its words back too`() = runBlocking<Unit> {
        coEvery { made.change(any(), any(), any(), any(), any(), any()) } coAnswers { awaitCancellation() }
        val page = page().madeOne()
        page.setDraft("more piano")
        page.change(page.state.value.draft)
        page.until { it.stage == Stage.Building }
        assertThat(page.state.value.draft).isEmpty()
        page.backToAsk()
        page.until { it.stage == Stage.Result }
        assertThat(page.state.value.draft).isEqualTo("more piano")
    }

    @Test fun `renamed in the Library, a page that is already open has the new name, and a change keeps it`() = runBlocking<Unit> {
        val page = page().madeOne()
        assertThat(page.state.value.version!!.name).isEqualTo("Low Lamps")
        playlists.value = listOf(Playlist(id = 1, name = "Rainy Sunday", source = MusicSource.BOTH), Playlist(id = 2, name = "Another", source = MusicSource.BOTH))
        page.until { it.version?.name == "Rainy Sunday" }
        page.change("dreamier")
        page.until { it.at == 1 && it.saved }
        assertThat(page.state.value.version!!.name).isEqualTo("Rainy Sunday")
    }

    @Test fun `a song swapped in stands on the row of the one it took the place of`() = runBlocking<Unit> {
        val page = page().madeOne()
        val rows = page.state.value.rowKeys
        page.swap(lullaby)
        page.until { it.at == 1 && it.saved }
        assertThat(page.shown()).containsExactly("Halah", "Words").inOrder()
        assertThat(page.state.value.rowKeys).isEqualTo(rows)
        page.swap(spareOne)
        page.until { it.at == 2 && it.saved }
        assertThat(page.state.value.rowKeys).isEqualTo(rows)
    }

    @Test fun `with TalkBack on, the song after one taken out moves onto its row, and after the last one the song before`() = runBlocking<Unit> {
        val page = page().madeOne()
        val (first, second) = page.state.value.rowKeys
        page.drop(halah, stay = true)
        assertThat(page.shown()).containsExactly("Lullaby")
        assertThat(page.state.value.rowKeys).containsExactly(first)
        assertThat(page.state.value.movedUp).isEqualTo(lullaby.key)

        val other = page().madeOne()
        other.drop(lullaby, stay = true)
        assertThat(other.state.value.rowKeys).containsExactly(second)
        assertThat(other.state.value.movedUp).isEqualTo(halah.key)
        // Without TalkBack the row goes with its song, and the others close the gap.
        val plain = page().madeOne()
        plain.drop(halah)
        assertThat(plain.state.value.rowKeys).containsExactly(second)
        assertThat(plain.state.value.movedUp).isNull()
    }

    @Test fun `no two rows have one key, also when the first song is back beside the one that took its place`() {
        val state = MadeForYouUiState(versions = listOf(Version("Low Lamps", "", listOf(spareOne, lullaby, spareTwo), null)), rows = mapOf(spareOne.key to lullaby.key, spareTwo.key to lullaby.key))
        assertThat(state.rowKeys.toSet()).hasSize(3)
    }

    @Test fun `artists left out go with the request, and are kept with the playlist and its spare songs`() = runBlocking<Unit> {
        val page = page()
        page.toggleLeaveOut("Drake")
        page.toggleLeaveOut("The Weeknd")
        page.toggleLeaveOut("drake") // any spelling lets them back in
        assertThat(page.state.value.leaveOut).containsExactly("The Weeknd")
        page.madeOne()
        assertThat(briefs.single().avoid).containsExactly("The Weeknd")
        assertThat(store.last().avoid).containsExactly("The Weeknd")
        assertThat(store.last().spares.map { it.title }).containsExactly("Words", "Myth").inOrder()
    }

    @Test fun `the length goes by fives, from 10 to 50`() = runBlocking<Unit> {
        val page = page()
        assertThat(page.state.value.count).isEqualTo(25)
        page.more()
        assertThat(page.state.value.count).isEqualTo(30)
        repeat(9) { page.more() }
        assertThat(page.state.value.count).isEqualTo(50)
        repeat(12) { page.fewer() }
        assertThat(page.state.value.count).isEqualTo(10)
    }

    @Test fun `an opening asked for in its own words brings its songs along, and other words don't`() = runBlocking<Unit> {
        val page = page()
        page.setAsk("What I play after midnight")
        page.make()
        page.until { it.saved }
        assertThat(briefs.last().around.single().name).isEqualTo("What I play after midnight")
        assertThat(briefs.last().around.single().songs.map { it.title }).containsExactly("Roads")
        page.backToAsk()
        page.setAsk("What I play after midnight, but louder")
        page.make()
        page.until { it.saved && briefs.size == 2 }
        assertThat(briefs.last().around).isEmpty()
    }
}
