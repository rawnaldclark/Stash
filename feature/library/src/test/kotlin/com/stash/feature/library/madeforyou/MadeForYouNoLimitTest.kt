package com.stash.feature.library.madeforyou

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.madeforyou.Answer
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.MadeForYou
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.SavedPlaylists
import com.stash.core.data.madeforyou.Version
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.supporter.OpusPass
import com.stash.core.data.supporter.SupporterRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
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

/**
 * The page while the Worker sets no limit for each person (infra/ai-playlists, AI_UNLIMITED_UNTIL): its answers carry no
 * allowance, so there is no counter to show, and nothing in the app stops a playlist, for a supporter or not.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MadeForYouNoLimitTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val none = ListeningSummary.Tile(0, emptyList())
    private val listening = ListeningSummary.Read(
        text = "Library: 100 songs.", songs = 100, liked = 100, plays = 1_000, since = "June",
        forgotten = none, onRepeat = none, skipped = none, artistsLately = emptyList(),
    )

    // What MadeForYouClient makes of `{"allowance":null}`, and a playlist that came without one.
    private val made = mockk<MadeForYou> {
        coEvery { allowance() } returns Answer.Failed
        coEvery { make(any(), any(), any(), any(), any()) } returns Answer.Ok(Version("Low Lamps", "", listOf(Pick("Halah", "Mazzy Star", "", isNew = false, trackId = 1)), null))
        coEvery { keep(any(), any(), any()) } returns 1L
    }

    @Before fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun page(pass: OpusPass) = MadeForYouViewModel(
        made = made,
        summary = mockk<ListeningSummary> { coEvery { read(any()) } returns listening },
        supporter = mockk<SupporterRepository> { coEvery { opusPass(any(), any()) } returns pass },
        artistImages = mockk<ArtistImageDao> { every { observeAll() } returns flowOf(emptyList()) },
        music = mockk<MusicRepository> { every { getAllPlaylists() } returns flowOf(emptyList()) },
        savedPlaylists = mockk<SavedPlaylists> {
            coEvery { recentSongs(any(), any(), any()) } returns emptyList()
            coEvery { recentNotes(any()) } returns emptyList()
            coEvery { put(any()) } returns Unit
        },
        player = mockk(relaxed = true),
        savedState = SavedStateHandle(),
        context = context,
    )

    /** Makes [times] playlists one after another, going back to the ask after each. */
    private suspend fun MadeForYouViewModel.makes(times: Int) = repeat(times) {
        make(surprise = true)
        val s = withTimeout(60_000L) { state.first { it.saved } }
        assertThat(s.stage).isEqualTo(Stage.Building)
        assertThat(s.version?.name).isEqualTo("Low Lamps")
        assertThat(s.allowance).isNull()
        backToAsk()
    }

    @Test fun `a listener who is not a supporter gets the ask, no counter, and playlist after playlist`() = runBlocking<Unit> {
        val page = page(OpusPass.None)
        val s = withTimeout(60_000L) { page.state.first { it.stage != Stage.Loading } }
        assertThat(s.free).isTrue()
        assertThat(s.stage).isEqualTo(Stage.First)
        assertThat(s.allowance).isNull()
        page.gotIt()
        page.makes(9)
        coVerify(exactly = 9) { made.make(any(), any(), any(), any(), any()) }
    }

    @Test fun `a supporter gets the ask, no counter, and playlist after playlist`() = runBlocking<Unit> {
        val page = page(OpusPass.Ok("pass"))
        val s = withTimeout(60_000L) { page.state.first { it.stage != Stage.Loading } }
        assertThat(s.free).isFalse()
        assertThat(s.stage).isEqualTo(Stage.First)
        assertThat(s.allowance).isNull()
        page.gotIt()
        page.makes(9)
        coVerify(exactly = 9) { made.make(any(), any(), any(), any(), any()) }
    }
}
