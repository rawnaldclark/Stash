package com.stash.core.media.radio

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.radio.RadioSeed
import com.stash.core.model.RadioStartResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * A radio button with "Start radio right away" off and on ([OneTapRadio]). The presses run on the test's own
 * scheduler, in its background scope, which [runCurrent] runs (advanceUntilIdle leaves background work alone):
 * nothing here waits on a clock or a thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OneTapRadioTest {

    private var atOnce = false
    private val sheets = mutableListOf<Pair<RadioPick, Boolean>>()
    private val starts = mutableListOf<Pair<RadioSeed, Boolean>>()
    private val told = mutableListOf<RadioStartResult>()
    private var answer: suspend () -> RadioStartResult = { RadioStartResult.Started }

    private fun TestScope.radio() = OneTapRadio(
        scope = backgroundScope,
        atOnce = { atOnce },
        openSheet = { from, keepCurrent -> sheets += from to keepCurrent },
        start = { seed, keepCurrent -> starts += seed to keepCurrent; answer() },
        tell = { told += it },
    )

    private val song = RadioPick.Song("Alison", "Slowdive", ytVideoId = "v1", artUrl = "art")
    private val artist = RadioPick.Artist("Slowdive", ytBrowseId = "UC1")
    private val playlist = RadioPick.Playlist(4L, "Shoegaze")

    @Test fun `off, a press opens the sheet on what was pressed and starts nothing`() = runTest {
        val radio = radio()

        radio.press(song, keepCurrent = true)
        runCurrent()

        assertThat(sheets).containsExactly(song to true)
        assertThat(starts).isEmpty()
        assertThat(radio.starting.value).isFalse()
    }

    @Test fun `on, a song starts its song radio at once, keeping the playing song when it is the one`() = runTest {
        atOnce = true
        val radio = radio()

        radio.press(song, keepCurrent = true)
        runCurrent()

        assertThat(starts).containsExactly(RadioSeed.Song("Alison", "Slowdive", "v1") to true)
        assertThat(sheets).isEmpty()
        assertThat(told).isEmpty()
    }

    @Test fun `on, an artist starts its artist radio at once`() = runTest {
        atOnce = true
        val radio = radio()

        radio.press(artist, keepCurrent = false)
        runCurrent()

        assertThat(starts).containsExactly(RadioSeed.Artist("Slowdive", "UC1") to false)
        assertThat(sheets).isEmpty()
    }

    @Test fun `on, a playlist still opens the sheet, where a playlist station is made`() = runTest {
        atOnce = true
        val radio = radio()

        radio.press(playlist, keepCurrent = false)
        runCurrent()

        assertThat(sheets).containsExactly(playlist to false)
        assertThat(starts).isEmpty()
    }

    @Test fun `a station that didn't start says why, each way it can fail`() = runTest {
        atOnce = true
        val radio = radio()
        val failures = listOf(RadioStartResult.NoStation, RadioStartResult.DownloadMode, RadioStartResult.PlayerNotReady)

        for (failure in failures) {
            answer = { failure }
            radio.press(song, keepCurrent = false)
            runCurrent()
        }

        assertThat(told).containsExactlyElementsIn(failures).inOrder()
        assertThat(radio.starting.value).isFalse()
    }

    @Test fun `a start that throws is told as no station, and the button works again`() = runTest {
        atOnce = true
        val radio = radio()
        answer = { throw IllegalStateException("engine") }

        radio.press(song, keepCurrent = false)
        runCurrent()

        assertThat(told).containsExactly(RadioStartResult.NoStation)
        answer = { RadioStartResult.Started }
        radio.press(artist, keepCurrent = false)
        runCurrent()
        assertThat(starts).hasSize(2)
    }

    @Test fun `while the station is built it shows as starting and further presses do nothing`() = runTest {
        atOnce = true
        val radio = radio()
        val built = CompletableDeferred<RadioStartResult>()
        answer = { built.await() }

        radio.press(song, keepCurrent = true)
        runCurrent()
        assertThat(radio.starting.value).isTrue()

        radio.press(artist, keepCurrent = false) // a second button, while the first station builds
        radio.press(song, keepCurrent = true) // the same one again
        runCurrent()
        assertThat(starts).hasSize(1)
        assertThat(sheets).isEmpty()

        built.complete(RadioStartResult.Started)
        runCurrent()
        assertThat(radio.starting.value).isFalse()
        assertThat(told).isEmpty()

        radio.press(artist, keepCurrent = false) // and once it is built, a press starts again
        runCurrent()
        assertThat(starts).hasSize(2)
    }

    @Test fun `two presses in one frame start one station`() = runTest {
        atOnce = true
        val radio = radio()

        radio.press(song, keepCurrent = false)
        radio.press(song, keepCurrent = false) // before the first has run at all
        runCurrent()

        assertThat(starts).hasSize(1)
    }

    @Test fun `a switch that can't be read is off, so the sheet opens`() = runTest {
        val radio = OneTapRadio(
            scope = backgroundScope,
            atOnce = { throw java.io.IOException("store") },
            openSheet = { from, keepCurrent -> sheets += from to keepCurrent },
            start = { seed, keepCurrent -> starts += seed to keepCurrent; RadioStartResult.Started },
            tell = { told += it },
        )

        radio.press(song, keepCurrent = false)
        runCurrent()

        assertThat(sheets).containsExactly(song to false)
        assertThat(starts).isEmpty()
    }

    @Test fun `each pick becomes the seed the sheet would make for it alone`() {
        assertThat(song.toSeed()).isEqualTo(RadioSeed.Song("Alison", "Slowdive", "v1"))
        assertThat(RadioPick.Song("Alison", "Slowdive").toSeed()).isEqualTo(RadioSeed.Song("Alison", "Slowdive", null))
        assertThat(artist.toSeed()).isEqualTo(RadioSeed.Artist("Slowdive", "UC1"))
        assertThat(playlist.toSeed()).isNull()
    }
}
