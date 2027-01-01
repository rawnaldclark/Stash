package com.stash.core.media

import android.os.Bundle
import android.os.Looper
import android.os.RemoteException
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.prefs.AutoplayRadioPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.TrackIdentityEvents
import com.stash.core.media.diagnostics.PlaybackDiagnosticsLog
import com.stash.core.media.listen.ListenTogetherController
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_ID
import com.stash.core.media.streaming.StreamUrlCache
import com.stash.core.media.streaming.YouTubeSearchRefusedException
import com.stash.core.model.Track
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * YouTube refuses this phone's searches, and no other source has the song (Pixel 5, 2026-12-29: minutes of silence, no
 * word, and tried again even when paused). The queue moves on at once and says why, a run of such songs stops, and a paused
 * player leaves the song as it is.
 */
@RunWith(RobolectricTestRunner::class)
class PlayerRepositorySearchRefusedTest {
    private val musicRepository: MusicRepository = mockk { every { trackDeletions } returns MutableSharedFlow() }
    private val streamUrlCache: StreamUrlCache = mockk<StreamUrlCache>(relaxUnitFun = true).also { every { it.get(any()) } returns null }
    private val controller: MediaController = mockk(relaxed = true) { every { isConnected } returns true }
    private val trackIdentityEvents: TrackIdentityEvents = mockk { every { changes } returns MutableSharedFlow() }

    private val messages = mutableListOf<String>()
    private var collector: Job? = null

    /** The queue the mock controller plays, the song it is on, and whether it should be playing. */
    private var items: List<MediaItem> = emptyList()
    private var index = 0
    private var playing = true

    @After fun tearDown() {
        collector?.cancel()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun song(id: Long): MediaItem = MediaItem.Builder()
        .setMediaId(id.toString())
        .setUri("stash-resolve://track/$id")
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle("T$id").setArtist("A")
                .setExtras(Bundle().apply { putLong(EXTRA_TRACK_ID, id) }).build(),
        )
        .build()

    private fun build(songs: Int, playWhenReady: Boolean = true): PlayerRepositoryImpl {
        items = (1L..songs).map(::song)
        index = 0
        playing = playWhenReady
        val repo = PlayerRepositoryImpl(
            context = ApplicationProvider.getApplicationContext(),
            playbackStateStore = mockk(relaxed = true),
            musicRepository = musicRepository,
            streamingPreference = mockk(relaxed = true) { coEvery { current() } returns true },
            streamResolver = mockk(),
            streamUrlCache = streamUrlCache,
            connectivity = mockk(relaxed = true),
            trackDao = mockk(relaxed = true),
            playbackResumer = mockk(relaxed = true),
            radioEngines = radioEngines(mockk()),
            trackIdentityEvents = trackIdentityEvents,
            playbackSessionBus = PlaybackSessionBus(),
            autoplayRadioPreference = AutoplayRadioPreference.Off,
            listenTogether = ListenTogetherController(ApplicationProvider.getApplicationContext()),
            diagnosticsLog = PlaybackDiagnosticsLog(),
        )
        repo.controllerDeferred = controller
        idle()
        // The session-bus collector's initial "not alive" releases the seam; re-seat it (see PlayerRepositoryIdleResumeTest).
        repo.controllerDeferred = controller
        every { controller.mediaItemCount } answers { items.size }
        every { controller.getMediaItemAt(any()) } answers { items[firstArg()] }
        every { controller.currentMediaItem } answers { items.getOrNull(index) }
        every { controller.currentMediaItemIndex } answers { index }
        every { controller.hasNextMediaItem() } answers { index < items.lastIndex }
        every { controller.seekToNextMediaItem() } answers { index++ }
        every { controller.playWhenReady } answers { playing }
        every { controller.pause() } answers { playing = false }
        every { controller.play() } answers { playing = true }
        every { controller.playbackState } returns Player.STATE_IDLE
        every { controller.setMediaItems(any<List<MediaItem>>(), any<Int>(), any<Long>()) } answers {
            items = firstArg()
            index = secondArg()
        }
        every { controller.seekToDefaultPosition(any<Int>()) } answers { index = firstArg() }
        every { controller.nextMediaItemIndex } returns C.INDEX_UNSET // nothing is looked up ahead here
        clearMocks(controller, answers = false)
        collector = CoroutineScope(Dispatchers.Main).launch { repo.userMessages.collect { messages += it } }
        idle()
        return repo
    }

    /** The song shown can't be found; [cause] as the session sends it on. */
    private fun PlayerRepositoryImpl.refused(cause: Throwable = YouTubeSearchRefusedException(index + 1L)) {
        playerListener.onPlayerError(PlaybackException("Source error", cause, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        idle()
    }

    private val stopped = "YouTube isn't answering searches. Try again in a few minutes."

    @Test fun `the song is skipped at once, and the listener is told why once`() {
        val repo = build(songs = 4)

        // Known by its words too, which is all the session keeps of it.
        repo.refused(RemoteException(YouTubeSearchRefusedException(1L).message))

        assertThat(index).isEqualTo(1)
        verify(exactly = 0) { controller.seekTo(any<Int>(), any<Long>()) } // not the same song again
        assertThat(playing).isTrue()
        assertThat(messages).containsExactly("YouTube isn't answering searches. Skipped “T1”.")

        repo.refused()
        assertThat(index).isEqualTo(2)
        assertThat(messages).hasSize(1)
    }

    @Test fun `a run of three stops the music and says so`() {
        val repo = build(songs = 9)

        repeat(3) { repo.refused() }

        assertThat(index).isEqualTo(2)
        assertThat(playing).isFalse()
        assertThat(messages.last()).isEqualTo(stopped)
        assertThat(repo.streamingHaltedEvents.replayCache).isEmpty()
    }

    /** Songs 1 to [songs] as a list on a page shows them: streamed, none on the phone. */
    private fun list(songs: Int) = (1L..songs).map { Track(id = it, title = "T$it", artist = "A", isStreamable = true) }

    /** The music stopped after three refused songs. */
    private fun PlayerRepositoryImpl.stopAfterThree() {
        repeat(3) { refused() }
        assertThat(playing).isFalse()
        messages.clear()
    }

    /** A tap on song [at] of [list], or Play All. */
    private suspend fun PlayerRepositoryImpl.tap(songs: Int, at: Int) {
        setQueue(list(songs), startIndex = at)
        idle()
        controllerDeferred = controller
        assertThat(index).isEqualTo(at)
        assertThat(playing).isTrue()
    }

    @Test fun `a tap in a list after the stop starts the count over`() = runTest {
        val repo = build(songs = 9)
        repo.stopAfterThree()

        repo.tap(songs = 4, at = 1)
        repo.refused()

        // On to the next song, which may have a match kept: not stopped at once (Pixel 5, 2026-12-29).
        assertThat(index).isEqualTo(2)
        assertThat(playing).isTrue()
        assertThat(messages).containsExactly("YouTube isn't answering searches. Skipped “T2”.")

        // The rule itself stands: three in a row stop the music.
        repeat(2) { repo.refused() }
        assertThat(index).isEqualTo(3)
        assertThat(playing).isFalse()
        assertThat(messages.last()).isEqualTo(stopped)
    }

    @Test fun `a tap in a list while songs are being skipped starts the count over too`() = runTest {
        val repo = build(songs = 9)
        repeat(2) { repo.refused() }

        repo.tap(songs = 4, at = 0)
        repo.refused()

        assertThat(index).isEqualTo(1)
        assertThat(playing).isTrue()
    }

    @Test fun `a pick from Up next plays at once - after a stop, and while the music is paused`() = runTest {
        val repo = build(songs = 9)
        repo.stopAfterThree()

        repo.skipToQueueIndex(5)
        idle()
        assertThat(index).isEqualTo(5)
        assertThat(playing).isTrue()

        playing = false
        repo.skipToQueueIndex(7)
        idle()
        assertThat(index).isEqualTo(7)
        assertThat(playing).isTrue()
    }

    @Test fun `a pick from Up next starts the count over`() = runTest {
        val repo = build(songs = 9)
        repeat(2) { repo.refused() }

        repo.skipToQueueIndex(5)
        idle()
        assertThat(index).isEqualTo(5)
        repo.refused()

        assertThat(index).isEqualTo(6)
        assertThat(playing).isTrue()
    }

    @Test fun `Play on the notification after the stop starts the count over, going on in the middle of a run does not`() {
        val repo = build(songs = 9)
        repo.stopAfterThree()

        playing = true
        repo.playerListener.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
        repo.refused()
        assertThat(index).isEqualTo(3)
        assertThat(playing).isTrue()

        repo.refused()
        repo.playerListener.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
        repo.refused()
        assertThat(playing).isFalse()
    }

    @Test fun `both messages fit the two lines a toast shows`() {
        val long = UnplayableMessages.searchRefused("The Decline of Western Civilization, Part II: The Metal Years")
        assertThat(long).isEqualTo("YouTube isn't answering searches. Skipped “The Decline of Western…”.")
        assertThat(UnplayableMessages.searchRefused(" ")).isEqualTo("YouTube isn't answering searches. Skipped a song.")
        // An emoji is never cut in half.
        assertThat(UnplayableMessages.searchRefused("a".repeat(22) + "\uD83C\uDFB5 and more")).contains("“" + "a".repeat(22) + "…”")
        for (message in listOf(long, stopped)) {
            val (reason, rest) = message.split(". ", limit = 2)
            assertThat(reason.length).isAtMost(37)
            assertThat(rest.length).isAtMost(37)
        }
    }

    @Test fun `the queue's last song stops the music and says so`() {
        val repo = build(songs = 1)

        repo.refused()

        verify(exactly = 1) { controller.stop() }
        assertThat(messages).containsExactly(stopped)
    }

    @Test fun `a paused player leaves the song as it is and doesn't try again`() {
        val repo = build(songs = 4, playWhenReady = false)

        repeat(2) { repo.refused() }

        assertThat(index).isEqualTo(0)
        verify(exactly = 0) { controller.prepare() }
        verify(exactly = 0) { controller.play() }
        assertThat(messages).isEmpty()
    }
}
