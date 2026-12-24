package com.stash.feature.library.madeforyou

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.madeforyou.Answer
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.MadeForYou
import com.stash.core.data.madeforyou.MadePlaylistDeletes
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.SavedPick
import com.stash.core.data.madeforyou.SavedPlaylist
import com.stash.core.data.madeforyou.SavedPlaylists
import com.stash.core.data.madeforyou.Version
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.supporter.OpusPass
import com.stash.core.data.supporter.SupporterRepository
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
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
import org.robolectric.annotation.Config

/** On a playlist's own page: deleting it, and the menu a press and hold on one of its songs opens. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MadeForYouMenuTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val none = ListeningSummary.Tile(0, emptyList())
    private val listening = ListeningSummary.Read(
        text = "Library: 100 songs.", songs = 100, liked = 100, plays = 1_000, since = "June",
        forgotten = none, onRepeat = none, skipped = none, artistsLately = emptyList(),
    )
    private val halah = Pick("Halah", "Mazzy Star", "", isNew = false, trackId = 1)
    private val track = Track(id = 1, title = "Halah", artist = "Mazzy Star")

    private val made = mockk<MadeForYou> {
        coEvery { allowance() } returns Answer.Failed
        coEvery { make(any(), any(), any(), any(), any()) } returns Answer.Ok(Version("Low Lamps", "", listOf(halah), null))
        coEvery { keep(any(), any(), any()) } returns 7L
        coEvery { tracks(any()) } returns listOf(track)
    }
    private val deletes = mockk<MadePlaylistDeletes> {
        coEvery { prepare() } returns Unit
        every { goesEverywhere(7L) } returns true
        coEvery { delete(7L) } returns true
    }

    @Before fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun tearDown() = Dispatchers.resetMain()

    /** The page, as Home opens it for a saved playlist ([opened]), or for a new one. */
    private fun page(opened: Boolean) = MadeForYouViewModel(
        made = made,
        summary = mockk<ListeningSummary> { coEvery { read(any()) } returns listening },
        supporter = mockk<SupporterRepository> { coEvery { opusPass(any(), any()) } returns OpusPass.None },
        artistImages = mockk<ArtistImageDao> { every { observeAll() } returns flowOf(emptyList()) },
        music = mockk<MusicRepository> { every { getAllPlaylists() } returns flowOf(emptyList()) },
        savedPlaylists = mockk<SavedPlaylists> {
            coEvery { recentSongs(any(), any(), any()) } returns emptyList()
            coEvery { recentNotes(any()) } returns emptyList()
            coEvery { put(any()) } returns Unit
            coEvery { get(7L) } returns SavedPlaylist(7L, "Low Lamps", picks = listOf(SavedPick("Halah", "Mazzy Star", trackId = 1)))
        },
        player = mockk(relaxed = true),
        savedState = SavedStateHandle(if (opened) mapOf("playlistId" to 7L) else emptyMap()),
        context = context,
        deletes = deletes,
    )

    private suspend fun MadeForYouViewModel.until(condition: (MadeForYouUiState) -> Boolean) = withTimeout(60_000L) { state.first(condition) }

    @Test fun `deleting a playlist opened from Home asks first, then closes the page`() = runBlocking<Unit> {
        val page = page(opened = true)
        page.until { it.stage == Stage.Result && it.saved }
        page.askDelete()
        assertThat(page.until { it.deleteAsked != null }.deleteAsked).isEqualTo(DeleteAsked("Low Lamps", everywhere = true))
        page.closeDelete()
        coVerify(exactly = 0) { deletes.delete(any()) }
        assertThat(page.state.value.gone).isFalse()
        page.askDelete()
        page.until { it.deleteAsked != null }
        page.delete()
        assertThat(page.until { it.gone }.deleteAsked).isNull()
        coVerify(exactly = 1) { deletes.delete(7L) }
        // Nothing done on the page while it closes saves the playlist again
        page.drop(halah)
        coVerify(exactly = 0) { made.keep(any(), any(), any()) }
    }

    @Test fun `deleting one just made waits for its save, and goes back to the ask`() = runBlocking<Unit> {
        val saved = CompletableDeferred<Long>()
        coEvery { made.keep(any(), any(), any()) } coAnswers { saved.await() }
        val page = page(opened = false)
        page.until { it.stage != Stage.Loading }
        page.gotIt()
        page.make(surprise = true)
        page.until { it.making.ready }
        page.openPlaylist()
        page.delete()
        coVerify(exactly = 0) { deletes.delete(any()) }
        saved.complete(7L)
        val after = page.until { it.stage == Stage.Ask }
        assertThat(after.versions).isEmpty()
        assertThat(after.gone).isFalse()
        assertThat(after.message).contains("Low Lamps")
        coVerify(exactly = 1) { deletes.delete(7L) }
    }

    @Test fun `a delete that fails says so and keeps the playlist`() = runBlocking<Unit> {
        coEvery { deletes.delete(7L) } returns false
        val page = page(opened = true)
        page.until { it.stage == Stage.Result && it.saved }
        page.delete()
        val after = page.until { it.message != null }
        assertThat(after.gone).isFalse()
        assertThat(after.version?.name).isEqualTo("Low Lamps")
    }

    @Test fun `a press and hold on a song opens the app's song menu for it`() = runBlocking<Unit> {
        val page = page(opened = true)
        page.until { it.stage == Stage.Result && it.saved }
        page.openMenu(page.state.value.version!!.picks.single())
        assertThat(page.until { it.menu != null }.menu?.track).isEqualTo(track)
        page.closeMenu()
        assertThat(page.state.value.menu).isNull()
    }
}
