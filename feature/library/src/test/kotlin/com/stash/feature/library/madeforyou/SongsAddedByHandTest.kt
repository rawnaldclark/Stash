package com.stash.feature.library.madeforyou

import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.madeforyou.Answer
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.MadeForYou
import com.stash.core.data.madeforyou.MadeForYouClient
import com.stash.core.data.madeforyou.PlaylistAnswer
import com.stash.core.data.madeforyou.PlaylistRequest
import com.stash.core.data.madeforyou.SavedPick
import com.stash.core.data.madeforyou.SavedPlaylist
import com.stash.core.data.madeforyou.SavedPlaylists
import com.stash.core.data.madeforyou.WireSong
import com.stash.core.data.prefs.StashBotPreference
import com.stash.core.data.repository.MusicRepositoryImpl
import com.stash.core.data.supporter.OpusPass
import com.stash.core.data.supporter.SupporterRepository
import com.stash.core.data.sync.DownloadJobRegistry
import com.stash.core.model.MusicSource
import io.mockk.coEvery
import io.mockk.mockk
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A song put into a Stash Bot playlist by hand (Save to Playlist, from anywhere in the app) stays in it through everything its page
 * does: the page as the app puts it together, over a real library. Playlist 1 holds "Rain 1" to "Rain 3"; "Rain 5" and up are put in.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class SongsAddedByHandTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var library: StashDatabase
    private lateinit var music: MusicRepositoryImpl
    private lateinit var kept: SavedPlaylists
    private val asked = mutableListOf<PlaylistRequest>()

    /** The bot's answer to a change: the songs of the playlist it names. */
    private var answer: List<String> = emptyList()

    /** Held back until completed, for what happens while a change is being made. */
    private var making: CompletableDeferred<Unit> = CompletableDeferred(Unit)

    /** One thread, as the app's main one: a tap is handled once what was running there has ended, never in the middle of it. */
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    @Before fun setUp() = runBlocking {
        Dispatchers.setMain(main)
        library = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java).allowMainThreadQueries().build()
        for (n in 1..9) {
            library.trackDao().insert(TrackEntity(title = "Rain $n", artist = "Artist", canonicalTitle = "rain $n", canonicalArtist = "artist", isStreamable = true))
        }
        library.playlistDao().insert(PlaylistEntity(name = "Rainy Sunday", source = MusicSource.BOTH, sourceId = MadeForYou.SOURCE_PREFIX + "x"))
        for (n in 1..3) library.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = 1L, trackId = n.toLong(), position = n - 1))
        music = MusicRepositoryImpl(
            context = ApplicationProvider.getApplicationContext(),
            trackDao = library.trackDao(), playlistDao = library.playlistDao(),
            syncHistoryDao = mockk(relaxed = true), downloadQueueDao = mockk(relaxed = true), discoveryQueueDao = mockk(relaxed = true),
            blocklistGuard = mockk(relaxed = true), trackMatcher = mockk(relaxed = true), stashMixRecipeDao = mockk(relaxed = true),
            downloadNetworkPreference = mockk(relaxed = true), streamingPreference = mockk(relaxed = true), libraryScopePreference = mockk(relaxed = true),
            localFileOps = mockk(relaxed = true), syncPreferencesManager = mockk(relaxed = true), singleTrackDownloadEnqueuer = mockk(relaxed = true),
            lastFmRecommendationSource = mockk(relaxed = true), sharedMixDao = library.sharedMixDao(), downloadJobs = DownloadJobRegistry(),
        )
        kept = SavedPlaylists(tmp.newFolder("made"), library.playlistDao().observeIds())
        kept.put(SavedPlaylist(1L, "Rainy Sunday", note = "Slow ones", picks = (1..3).map { SavedPick("Rain $it", "Artist", "why $it", trackId = it.toLong()) }))
    }

    @After fun tearDown() {
        library.close()
        Dispatchers.resetMain()
        main.close()
    }

    private suspend fun page(): MadeForYouViewModel = withContext(Dispatchers.Main) {
        val client = mockk<MadeForYouClient> {
            coEvery { allowance() } returns Answer.Unreachable
            coEvery { playlist(capture(asked), any()) } coAnswers {
                making.await()
                Answer.Ok(PlaylistAnswer(name = "Another name", did = "Done", songs = answer.map { WireSong(it, "Artist", fromLibrary = true) }))
            }
        }
        MadeForYouViewModel(
            made = MadeForYou(client, library.trackDao(), library.playlistDao(), mockk(relaxed = true), music),
            // Enough listening to ask for a change; the summary itself is not looked at here.
            summary = ListeningSummary(library.listeningSummaryDao()),
            supporter = mockk<SupporterRepository> { coEvery { opusPass(any(), any()) } returns OpusPass.None },
            artistImages = library.artistImageDao(),
            music = music,
            savedPlaylists = kept,
            player = mockk(relaxed = true),
            bot = StashBotPreference.Fixed(on = true),
            savedState = SavedStateHandle(mapOf("playlistId" to 1L)),
            context = RuntimeEnvironment.getApplication(),
        )
    }

    private suspend fun MadeForYouViewModel.until(condition: (MadeForYouUiState) -> Boolean) = withTimeout(60_000L) { state.first(condition) }
    private suspend fun MadeForYouViewModel.opened() = also { it.until { s -> s.stage == Stage.Result && s.version != null && s.free } }
    private fun MadeForYouViewModel.shown(): List<String> = state.value.version!!.picks.map { it.title }
    private suspend fun MadeForYouViewModel.tap(what: MadeForYouViewModel.() -> Unit) = withContext(Dispatchers.Main) { what() }
    private suspend fun MadeForYouViewModel.changed(to: List<String>) {
        answer = to
        tap { change("Another order") }
        until { !it.changing && it.making.ready && it.saved && !it.saving }
        tap { openPlaylist() }
    }
    private suspend fun MadeForYouViewModel.saved() = until { it.saved && !it.saving }

    private suspend fun putIn(n: Int) = music.addTrackToPlaylist(n.toLong(), 1L)
    private suspend fun inLibrary(): List<String> = library.playlistDao().getPlaylistWithTracks(1L)!!.tracks.map { it.title }

    @Test fun `a song put in before the page opens is on it, is sent with a change, and stays`() = runBlocking<Unit> {
        putIn(5)
        val page = page().opened()
        assertThat(page.shown()).containsExactly("Rain 1", "Rain 2", "Rain 3", "Rain 5").inOrder()
        assertThat(page.state.value.version!!.picks.map { it.why }).containsExactly("why 1", "why 2", "why 3", "").inOrder()

        page.changed(listOf("Rain 3", "Rain 1", "Rain 2", "Rain 5"))
        assertThat(asked.first().prior.map { it.title to it.fromLibrary }).contains("Rain 5" to true)
        assertThat(inLibrary()).containsExactly("Rain 3", "Rain 1", "Rain 2", "Rain 5").inOrder()

        page.tap { undo() }
        page.saved()
        assertThat(inLibrary()).containsExactly("Rain 1", "Rain 2", "Rain 3", "Rain 5").inOrder()
        assertThat(page().opened().shown()).containsExactly("Rain 1", "Rain 2", "Rain 3", "Rain 5").inOrder()
    }

    @Test fun `one put in while the page is open stays through a song taken out, a change and an undo`() = runBlocking<Unit> {
        val page = page().opened()
        putIn(5)
        page.tap { drop(state.value.version!!.picks.first()) }
        page.saved()
        assertThat(page.shown()).containsExactly("Rain 2", "Rain 3", "Rain 5").inOrder()
        assertThat(inLibrary()).containsExactly("Rain 2", "Rain 3", "Rain 5").inOrder()

        putIn(6)
        page.changed(listOf("Rain 5", "Rain 6", "Rain 3"))
        assertThat(asked.first().prior.map { it.title }).containsExactly("Rain 2", "Rain 3", "Rain 5", "Rain 6").inOrder()
        assertThat(inLibrary()).containsExactly("Rain 5", "Rain 6", "Rain 3").inOrder()

        // Put in after the change: the undo goes back to the songs before it, and keeps this one.
        putIn(7)
        page.tap { undo() }
        page.saved()
        assertThat(inLibrary()).containsExactly("Rain 2", "Rain 3", "Rain 5", "Rain 6", "Rain 7").inOrder()
        assertThat(page.shown()).isEqualTo(inLibrary())
    }

    @Test fun `one put in while the page is open shows on it at once, and after a change that was being made`() = runBlocking<Unit> {
        val page = page().opened()
        putIn(5)
        page.until { it.version!!.picks.size == 4 }
        assertThat(page.shown()).containsExactly("Rain 1", "Rain 2", "Rain 3", "Rain 5").inOrder()

        making = CompletableDeferred()
        answer = listOf("Rain 5", "Rain 3", "Rain 2", "Rain 1")
        page.tap { change("Another order") }
        page.until { it.stage == Stage.Building }
        putIn(6)
        making.complete(Unit)
        page.until { !it.changing && it.making.ready && it.saved && !it.saving }
        // Only the one put in by hand comes on top of the change; what the save itself wrote is not taken for that.
        assertThat(page.shown()).containsExactly("Rain 5", "Rain 3", "Rain 2", "Rain 1", "Rain 6").inOrder()
        assertThat(inLibrary()).isEqualTo(page.shown())
        page.tap { undo() }
        page.saved()
        assertThat(page.shown()).containsExactly("Rain 1", "Rain 2", "Rain 3", "Rain 5", "Rain 6").inOrder()
        assertThat(inLibrary()).isEqualTo(page.shown())
    }

    @Test fun `one put in while a change is being made stays too`() = runBlocking<Unit> {
        making = CompletableDeferred()
        val page = page().opened()
        answer = listOf("Rain 3", "Rain 2", "Rain 1")
        page.tap { change("Another order") }
        page.until { it.stage == Stage.Building }
        putIn(5)
        making.complete(Unit)
        page.until { !it.changing && it.making.ready && it.saved && !it.saving }
        assertThat(inLibrary()).containsExactly("Rain 3", "Rain 2", "Rain 1", "Rain 5").inOrder()
        page.tap { undo() }
        page.saved()
        assertThat(inLibrary()).containsExactly("Rain 1", "Rain 2", "Rain 3", "Rain 5").inOrder()
    }

    @Test fun `a song taken out on the page stays out, until it is put in again by hand`() = runBlocking<Unit> {
        val page = page().opened()
        page.tap { drop(state.value.version!!.picks.first()) }
        page.saved()
        page.changed(listOf("Rain 1", "Rain 3", "Rain 2"))
        assertThat(asked.first().removed.map { it.title }).containsExactly("Rain 1")
        assertThat(inLibrary()).containsExactly("Rain 3", "Rain 2").inOrder()

        putIn(1)
        asked.clear()
        page.changed(listOf("Rain 1", "Rain 3", "Rain 2"))
        assertThat(asked.first().removed).isEmpty()
        assertThat(inLibrary()).containsExactly("Rain 1", "Rain 3", "Rain 2").inOrder()
    }

    @Test fun `a song taken out elsewhere does not come back when the page opens`() = runBlocking<Unit> {
        library.playlistDao().clearPlaylistTracks(1L)
        music.addTracksToPlaylist(listOf(1L, 3L), 1L)
        val page = page().opened()
        assertThat(page.shown()).containsExactly("Rain 1", "Rain 3").inOrder()
        page.tap { drop(state.value.version!!.picks.first()) }
        page.saved()
        assertThat(inLibrary()).containsExactly("Rain 3")
    }
}
