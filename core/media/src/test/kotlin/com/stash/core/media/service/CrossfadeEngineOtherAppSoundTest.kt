package com.stash.core.media.service

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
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
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Settings › Playback › When another app plays sound. Three kinds of loss reach the engine: one that
 * only asks for room (directions, a tone), one that asks for silence for a while (a call), and one
 * for good (another player). The choice decides the first; the other two always stop the music.
 */
@RunWith(RobolectricTestRunner::class) // ExoPlayer's static init reads Build fields
class CrossfadeEngineOtherAppSoundTest {

    private val requests = mutableListOf<AudioFocusRequest>()
    private val audioManager = mockk<AudioManager>(relaxed = true) {
        every { requestAudioFocus(capture(requests)) } returns AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }
    private val context = mockk<Context> {
        every { getSystemService(Context.AUDIO_SERVICE) } returns audioManager
    }

    private var masterPlayWhenReady = true
    private var masterVolume = 1f
    private val masterListeners = mutableListOf<Player.Listener>()
    private val master = mockk<ExoPlayer>(relaxed = true) {
        every { addListener(capture(masterListeners)) } just runs
        every { playWhenReady } answers { masterPlayWhenReady }
        every { playWhenReady = any() } answers { masterPlayWhenReady = firstArg() }
        every { volume } answers { masterVolume }
        every { volume = any() } answers { masterVolume = firstArg() }
    }
    private val spare = mockk<ExoPlayer>(relaxed = true)

    /** An engine whose master is playing and holds focus, with [choice] already made. */
    private fun engine(scope: CoroutineScope, choice: OtherAppSound = OtherAppSound.LOWER): CrossfadeEngine {
        val players = ArrayDeque(listOf(master, spare))
        val engine = CrossfadeEngine(context, { players.removeFirst() }, scope).also { it.initialize() }
        engine.otherAppSound = choice
        masterListeners.forEach { it.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) }
        return engine
    }

    private fun CrossfadeEngine.hears(change: Int) = focusListener.onAudioFocusChange(change)

    // ── Lower Stash (how it has always been) ────────────────────────────────

    @Test fun `lower - directions make the music quieter and it comes back`() = runTest {
        val engine = engine(backgroundScope)

        engine.hears(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertThat(masterVolume).isEqualTo(0.2f)
        assertThat(masterPlayWhenReady).isTrue()

        engine.hears(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(masterVolume).isEqualTo(1f)
    }

    @Test fun `lower - the request leaves the lowering to Android`() = runTest {
        engine(backgroundScope)

        assertThat(requests.single().willPauseWhenDucked()).isFalse()
    }

    // ── Pause Stash ─────────────────────────────────────────────────────────

    @Test fun `pause - directions pause the music and it plays again after`() = runTest {
        val engine = engine(backgroundScope, OtherAppSound.PAUSE)

        engine.hears(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertThat(masterPlayWhenReady).isFalse()
        assertThat(masterVolume).isEqualTo(1f)

        engine.hears(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(masterPlayWhenReady).isTrue()
    }

    @Test fun `pause - music that was already paused stays paused after directions`() = runTest {
        val engine = engine(backgroundScope, OtherAppSound.PAUSE)
        masterPlayWhenReady = false

        engine.hears(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        engine.hears(AudioManager.AUDIOFOCUS_GAIN)

        assertThat(masterPlayWhenReady).isFalse()
    }

    @Test fun `pause - the request asks Android not to lower the music itself`() = runTest {
        engine(backgroundScope, OtherAppSound.PAUSE)

        assertThat(requests.single().willPauseWhenDucked()).isTrue()
    }

    // ── Keep playing ────────────────────────────────────────────────────────

    @Test fun `keep - directions change nothing`() = runTest {
        val engine = engine(backgroundScope, OtherAppSound.KEEP)

        engine.hears(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)

        assertThat(masterPlayWhenReady).isTrue()
        assertThat(masterVolume).isEqualTo(1f)
        assertThat(requests.single().willPauseWhenDucked()).isTrue()
    }

    @Test fun `keep - a call still pauses the music, and its end brings it back`() = runTest {
        val engine = engine(backgroundScope, OtherAppSound.KEEP)

        engine.hears(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertThat(masterPlayWhenReady).isFalse()
        engine.hears(AudioManager.AUDIOFOCUS_GAIN)

        assertThat(masterPlayWhenReady).isTrue()
        assertThat(masterVolume).isEqualTo(1f)
    }

    @Test fun `keep - another player taking over still stops the music`() = runTest {
        val engine = engine(backgroundScope, OtherAppSound.KEEP)

        engine.hears(AudioManager.AUDIOFOCUS_LOSS)

        assertThat(masterPlayWhenReady).isFalse()
    }

    // ── Changing the choice while music plays ───────────────────────────────

    @Test fun `a new choice while playing asks for focus again, its way`() = runTest {
        val engine = engine(backgroundScope)

        engine.otherAppSound = OtherAppSound.KEEP

        assertThat(requests.map { it.willPauseWhenDucked() }).containsExactly(false, true).inOrder()
        verify(exactly = 1) { audioManager.abandonAudioFocusRequest(requests.first()) }
        assertThat(masterPlayWhenReady).isTrue()
    }

    @Test fun `pause and keep share a request`() = runTest {
        val engine = engine(backgroundScope, OtherAppSound.PAUSE)

        engine.otherAppSound = OtherAppSound.KEEP

        assertThat(requests).hasSize(1)
    }

    @Test fun `a new choice during directions waits for them to end`() = runTest {
        val engine = engine(backgroundScope)
        engine.hears(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)

        engine.otherAppSound = OtherAppSound.PAUSE
        // Asking now would cut the directions off.
        assertThat(requests).hasSize(1)

        engine.hears(AudioManager.AUDIOFOCUS_GAIN)
        assertThat(requests.map { it.willPauseWhenDucked() }).containsExactly(false, true).inOrder()
        assertThat(masterVolume).isEqualTo(1f)
    }

    @Test fun `a new choice while paused asks for nothing`() = runTest {
        val engine = engine(backgroundScope)
        masterPlayWhenReady = false
        masterListeners.forEach { it.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) }

        engine.otherAppSound = OtherAppSound.KEEP

        assertThat(requests).hasSize(1)
    }
}
