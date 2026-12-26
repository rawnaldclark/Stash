package com.stash.core.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.radio.RadioSeed
import com.stash.core.model.RadioStartResult
import com.stash.core.model.Track
import com.stash.core.media.radio.RadioPick
import io.mockk.coEvery
import io.mockk.every
import io.mockk.slot
import io.mockk.verify
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Library's Start radio actions ([PlayerRadioStarter]): the seeds they start and the lines they show. */
@RunWith(RobolectricTestRunner::class)
class RadioStarterTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val player = mockk<PlayerRepository>()
    private val starter = PlayerRadioStarter(player, context)

    private val song = Track(id = 7L, title = "Starting Over", artist = "LSD and the Search for God", youtubeId = "yt123")

    @Test
    fun `a song's menu opens the Start a radio sheet on that song`() = runTest {
        val from = slot<RadioPick>()
        every { player.requestRadio(capture(from), any()) } returns Unit

        assertThat(starter.fromSong(song)).isNull() // the sheet says itself why a station didn't start

        assertThat(from.captured).isEqualTo(RadioPick.Song("Starting Over", "LSD and the Search for God", "yt123", null))
        coVerify(exactly = 0) { player.startRadio(any(), any()) }
    }

    @Test
    fun `the Library's tuning indicator follows a station the player starts at once`() {
        val starting = MutableStateFlow(false)
        every { player.radioStarting } returns starting

        assertThat(starter.tuning.value).isFalse()
        starting.value = true // "Start radio right away": the station is being built
        assertThat(starter.tuning.value).isTrue()
    }

    @Test
    fun `the artist page opens the sheet on the artist by name`() = runTest {
        val from = slot<RadioPick>()
        every { player.requestRadio(capture(from), any()) } returns Unit

        assertThat(starter.fromArtist("  Slowdive ")).isNull()

        assertThat(from.captured).isEqualTo(RadioPick.Artist("Slowdive"))
    }

    @Test
    fun `a blank artist opens nothing`() = runTest {
        assertThat(starter.fromArtist("  ")).isNull()
        verify(exactly = 0) { player.requestRadio(any(), any()) }
    }

    @Test
    fun `every start result is mapped`() {
        val all = listOf(RadioStartResult.Started, RadioStartResult.PlayerNotReady, RadioStartResult.NoStation, RadioStartResult.DownloadMode)
        assertThat(all.map { RadioStarter.failureMessage(it) == null }).containsExactly(true, false, false, false).inOrder()
    }
}
