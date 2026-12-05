package com.stash.core.media

import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.prefs.AutoplayRadioPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.TrackIdentityEvents
import com.stash.core.media.diagnostics.PlaybackDiagnosticsLog
import com.stash.core.media.listen.ListenTogetherController
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_ID
import com.stash.core.media.streaming.StreamUrlCache
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * A song that fails while the player is paused (an offline phone whose paused stream drops) is handled by the player's
 * usual rules for a failed song (the same song tried again, then the next one), but it never starts playback by itself:
 * paused stays paused. While playing, the recovery plays on as it always did.
 */
@RunWith(RobolectricTestRunner::class)
class PlayerRepositoryPausedErrorTest {
    private val musicRepository: MusicRepository = mockk { every { trackDeletions } returns MutableSharedFlow() }
    private val streamUrlCache: StreamUrlCache = mockk<StreamUrlCache>(relaxUnitFun = true).also { every { it.get(any()) } returns null }
    private val controller: MediaController = mockk(relaxed = true) { every { isConnected } returns true }
    private val trackIdentityEvents: TrackIdentityEvents = mockk { every { changes } returns MutableSharedFlow() }

    private val streamError = PlaybackException("Source error", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
    private val fileError = PlaybackException("Source error", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)

    private fun streamed(id: Long): MediaItem = item(id, "stash-resolve://track/$id")

    private fun downloaded(id: Long): MediaItem = item(id, "content://example.test/$id")

    private fun item(id: Long, uri: String): MediaItem = MediaItem.Builder()
        .setMediaId(id.toString())
        .setUri(uri)
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle("T$id").setArtist("A")
                .setExtras(Bundle().apply { putLong(EXTRA_TRACK_ID, id) }).build(),
        )
        .build()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** A two-song queue on its first song, [current], with the play/pause intent [playing]. */
    private fun build(current: MediaItem, playing: Boolean): PlayerRepositoryImpl {
        val repo = PlayerRepositoryImpl(
            context = ApplicationProvider.getApplicationContext(),
            playbackStateStore = mockk(relaxed = true),
            musicRepository = musicRepository,
            streamingPreference = mockk(relaxed = true),
            streamResolver = mockk(),
            streamUrlCache = streamUrlCache,
            // Offline (a relaxed mock says not connected): a failed download is never retried as a stream.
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
        every { controller.mediaItemCount } returns 2
        every { controller.getMediaItemAt(0) } returns current
        every { controller.currentMediaItem } returns current
        every { controller.currentMediaItemIndex } returns 0
        every { controller.hasNextMediaItem() } returns true
        every { controller.playbackState } returns Player.STATE_IDLE
        every { controller.playWhenReady } returns playing
        clearMocks(controller, answers = false)
        return repo
    }

    private fun verifyNeverStarted() {
        verify(exactly = 0) { controller.play() }
        verify(exactly = 0) { controller.setPlayWhenReady(true) }
    }

    @Test fun `a paused stream that fails is tried again without starting playback`() {
        val repo = build(streamed(1), playing = false)
        repo.playerListener.onPlayerError(streamError)
        idle()
        verify(exactly = 1) { controller.prepare() }
        verify(exactly = 0) { controller.seekToNextMediaItem() }
        verifyNeverStarted()
    }

    @Test fun `a paused stream that fails again moves on to the next song and stays paused`() {
        val repo = build(streamed(1), playing = false)
        repeat(2) { repo.playerListener.onPlayerError(streamError) }
        idle()
        verify(exactly = 1) { controller.seekToNextMediaItem() }
        verifyNeverStarted()
    }

    @Test fun `a paused download that fails offline moves on to the next song and stays paused`() {
        val repo = build(downloaded(1), playing = false)
        repo.playerListener.onPlayerError(fileError)
        idle()
        verify(exactly = 1) { controller.seekToNextMediaItem() }
        verifyNeverStarted()
    }

    @Test fun `a playing stream that fails is tried again and plays on, as before`() {
        val repo = build(streamed(1), playing = true)
        repo.playerListener.onPlayerError(streamError)
        idle()
        verify(exactly = 1) { controller.prepare() }
        verify(exactly = 1) { controller.play() }
    }

    @Test fun `a playing stream that fails again moves on to the next song and plays it, as before`() {
        val repo = build(streamed(1), playing = true)
        repeat(2) { repo.playerListener.onPlayerError(streamError) }
        idle()
        verify(exactly = 1) { controller.seekToNextMediaItem() }
        verify(exactly = 2) { controller.play() }
    }

    @Test fun `a playing download that fails offline moves on to the next song and plays it, as before`() {
        val repo = build(downloaded(1), playing = true)
        repo.playerListener.onPlayerError(fileError)
        idle()
        verify(exactly = 1) { controller.seekToNextMediaItem() }
        verify(exactly = 1) { controller.play() }
    }
}
