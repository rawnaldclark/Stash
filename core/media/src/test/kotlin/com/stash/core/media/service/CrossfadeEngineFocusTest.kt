package com.stash.core.media.service

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.prefs.OtherAppSound
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A call (a transient focus loss) pauses the music and its end resumes it,
 * but only what the call itself paused. A pause that lands during the call
 * (the sleep timer, a headset button) is a no-op on the already-paused player,
 * so ExoPlayer reports nothing, and the call's end used to undo it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class) // ExoPlayer's static init reads Build fields
class CrossfadeEngineFocusTest {

    private val audioManager = mockk<AudioManager>(relaxed = true) {
        every { requestAudioFocus(any<AudioFocusRequest>()) } returns AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }
    private val context = mockk<Context> {
        every { getSystemService(Context.AUDIO_SERVICE) } returns audioManager
    }
    private val next = MediaItem.Builder().setMediaId("b").build()

    /** The master's real playWhenReady, so the engine reads back what it (or the "listener") set. */
    private var masterPlayWhenReady = true
    private val masterListeners = mutableListOf<Player.Listener>()
    private val master = mockk<ExoPlayer>(relaxed = true) {
        every { addListener(capture(masterListeners)) } just runs
        every { playWhenReady } answers { masterPlayWhenReady }
        every { playWhenReady = any() } answers { masterPlayWhenReady = firstArg() }
        every { mediaItemCount } returns 2
        every { getMediaItemAt(0) } returns MediaItem.Builder().setMediaId("a").build()
        every { getMediaItemAt(1) } returns next
        every { currentMediaItemIndex } returns 0
        every { nextMediaItemIndex } returns 1
    }
    private val spare = mockk<ExoPlayer>(relaxed = true) {
        every { mediaItemCount } returns 1
        every { currentMediaItem } returns next
        every { isPlaying } returns true
        every { playWhenReady } returns true
    }

    /** An engine whose master is playing and holds focus. */
    private fun engine(scope: CoroutineScope): CrossfadeEngine {
        val players = ArrayDeque(listOf(master, spare))
        val engine = CrossfadeEngine(context, { players.removeFirst() }, scope).also { it.initialize() }
        masterListeners.forEach { it.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) }
        return engine
    }

    @Test fun `a crossfade swap keeps focus without asking again`() = runTest {
        val engine = engine(backgroundScope)
        engine.performTransition(fadeMs = 100) {}
        advanceTimeBy(100)
        runCurrent()

        assertThat(engine.masterPlayer).isSameInstanceAs(spare)
        verify(exactly = 1) { audioManager.requestAudioFocus(any<AudioFocusRequest>()) }
        verify(exactly = 0) { audioManager.abandonAudioFocusRequest(any()) }
    }

    @Test fun `a crossfade that ends during directions lets them speak on`() = runTest {
        val engine = engine(backgroundScope)
        engine.performTransition(fadeMs = 100) {}
        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        advanceTimeBy(100)
        runCurrent()

        assertThat(engine.masterPlayer).isSameInstanceAs(spare)
        // Asking now would take the sound from the navigation app mid-sentence.
        verify(exactly = 1) { audioManager.requestAudioFocus(any<AudioFocusRequest>()) }
    }

    @Test fun `the call ending resumes what the call paused`() = runTest {
        val engine = engine(backgroundScope)

        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertThat(masterPlayWhenReady).isFalse()
        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)

        assertThat(masterPlayWhenReady).isTrue()
    }

    @Test fun `a pause during the call stays paused when it ends`() = runTest {
        val engine = engine(backgroundScope)

        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        engine.onPlayPauseRequested() // the sleep timer's pause, a no-op on the paused player
        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)

        assertThat(masterPlayWhenReady).isFalse()
        verify(exactly = 0) { master.playWhenReady = true }
        // Paused for good, so focus goes back: a later nav prompt can't "resume" it either.
        verify { audioManager.abandonAudioFocusRequest(any()) }
    }

    @Test fun `a song already paused when the call comes stays paused after it`() = runTest {
        val engine = engine(backgroundScope)
        masterPlayWhenReady = false // paused, as ExoPlayer reports a no-op pause: without an event

        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)

        verify(exactly = 0) { master.playWhenReady = true }
    }

    @Test fun `a play or pause outside a call changes nothing`() = runTest {
        val engine = engine(backgroundScope)

        engine.onPlayPauseRequested()

        assertThat(masterPlayWhenReady).isTrue()
        verify(exactly = 0) { audioManager.abandonAudioFocusRequest(any()) }
    }

    @Test fun `a pause during a call mid-fade keeps the outgoing song, paused`() = runTest {
        var swapped: ExoPlayer? = null
        val engine = engine(backgroundScope)
        engine.performTransition(fadeMs = 2_000L) { swapped = it }
        runCurrent()
        advanceTimeBy(500)

        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        engine.onPlayPauseRequested()
        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        advanceTimeBy(10_000)
        runCurrent()

        assertThat(swapped).isNull()
        assertThat(engine.isTransitioning()).isFalse()
        verify { spare.stop() }
        verify(exactly = 0) { master.playWhenReady = true }
        // Started once by the fade itself; the call's end didn't start it again.
        verify(exactly = 1) { spare.playWhenReady = true }
    }

    @Test fun `a manual play during an active call plays without granted focus`() = runTest {
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returnsMany listOf(
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED, // initial playback
            AudioManager.AUDIOFOCUS_REQUEST_FAILED,  // user presses play during the call
        )
        val engine = engine(backgroundScope)

        // The call takes focus for good.
        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertThat(masterPlayWhenReady).isFalse()

        // User presses play while the call is still active: the system denies the
        // focus request, but the deliberate play still goes through.
        masterPlayWhenReady = true
        masterListeners.forEach { it.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) }
        assertThat(masterPlayWhenReady).isTrue()
        verify(exactly = 2) { audioManager.requestAudioFocus(any<AudioFocusRequest>()) }
        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(any()) } // permanent focus loss
    }

    @Test fun `a manual play during a transient call loss plays through the call`() = runTest {
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returnsMany listOf(
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED, // initial playback
            AudioManager.AUDIOFOCUS_REQUEST_FAILED,  // user presses play during the call
        )
        val engine = engine(backgroundScope)

        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertThat(masterPlayWhenReady).isFalse()

        // User presses play while the call still owns focus. The player listener
        // asks the system again before the session callback reports the tap.
        masterPlayWhenReady = true
        masterListeners.forEach { it.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) }
        engine.onPlayPauseRequested()

        // The system still denies focus, but the user's play stands.
        assertThat(masterPlayWhenReady).isTrue()
        verify(exactly = 2) { audioManager.requestAudioFocus(any<AudioFocusRequest>()) }
        verify(exactly = 0) { audioManager.abandonAudioFocusRequest(any()) }
    }

    @Test fun `played through a call, the music is an ordinary player again when it ends`() = runTest {
        val requests = mutableListOf<AudioFocusRequest>()
        every { audioManager.requestAudioFocus(capture(requests)) } returnsMany listOf(
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED, // initial playback
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED, // user presses play during the call: Stash is in line behind it
        )
        val engine = engine(backgroundScope)
        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        pressPlay(engine)
        assertThat(masterPlayWhenReady).isTrue()
        assertThat(requests.last().acceptsDelayedFocusGain()).isTrue()

        // The call ends, then directions come: they lower the music, and it comes back.
        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(masterPlayWhenReady).isTrue()
        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        verify { master.volume = 0.2f }
        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(masterPlayWhenReady).isTrue()

        // A pause gives focus back: once for the call's loss, once now.
        masterPlayWhenReady = false
        masterListeners.forEach { it.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) }
        verify(exactly = 2) { audioManager.abandonAudioFocusRequest(any()) }
    }

    @Test fun `a play during a call that came mid-fade goes on with the outgoing song`() = runTest {
        every { audioManager.requestAudioFocus(any<AudioFocusRequest>()) } returnsMany listOf(
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED, // initial playback
            AudioManager.AUDIOFOCUS_REQUEST_FAILED,  // user presses play during the call
        )
        var swapped: ExoPlayer? = null
        val engine = engine(backgroundScope)
        engine.performTransition(fadeMs = 2_000L) { swapped = it }
        runCurrent()
        advanceTimeBy(500)

        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        pressPlay(engine)
        advanceTimeBy(10_000)
        runCurrent()

        // The incoming, paused by the call, isn't promoted: that would be silence at the seam.
        assertThat(swapped).isNull()
        assertThat(engine.isTransitioning()).isFalse()
        verify { spare.stop() }
        assertThat(masterPlayWhenReady).isTrue()
    }

    @Test fun `a new choice for other apps' sound made during a call holds after it`() = runTest {
        val requests = mutableListOf<AudioFocusRequest>()
        every { audioManager.requestAudioFocus(capture(requests)) } returnsMany listOf(
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED, // initial playback
            AudioManager.AUDIOFOCUS_REQUEST_FAILED,  // user presses play during the call
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED, // after the call
        )
        val engine = engine(backgroundScope)
        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        engine.otherAppSound = OtherAppSound.KEEP
        pressPlay(engine)

        // Refused, Android still has the old request: the new one is asked for when the sound is back.
        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)

        assertThat(requests.map { it.willPauseWhenDucked() }).containsExactly(false, true, true).inOrder()
        assertThat(masterPlayWhenReady).isTrue()
    }

    /** A tap on play: the player reports it first, then the session. */
    private fun pressPlay(engine: CrossfadeEngine) {
        masterPlayWhenReady = true
        masterListeners.forEach { it.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) }
        engine.onPlayPauseRequested()
    }

    @Test fun `a play that regains focus keeps it after the session reports the tap`() = runTest {
        val engine = engine(backgroundScope)

        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        masterPlayWhenReady = true
        masterListeners.forEach { it.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) }
        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        engine.onPlayPauseRequested()

        assertThat(masterPlayWhenReady).isTrue()
        verify(exactly = 2) { audioManager.requestAudioFocus(any<AudioFocusRequest>()) }
        verify(exactly = 0) { audioManager.abandonAudioFocusRequest(any()) }
    }
}
