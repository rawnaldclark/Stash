package com.stash.core.media.service

import android.content.Context
import android.media.AudioManager
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.test.utils.ExoPlayerTestRunner
import androidx.media3.test.utils.FakeMediaSource
import androidx.media3.test.utils.FakeRenderer
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.media.playTo
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Android silences every output that is there when a call begins, for as long as the call lasts, and leaves alone the ones made
 * during it. So a song the call had paused played on without a sound when the listener pressed Play (measured on a Pixel 5,
 * 12-22). That Play now makes new outputs.
 *
 * What makes one is a seek that resets the audio renderer, as [CrossfadeEngineTuningTest] says: these tests count the resets
 * on two real players, a song playing on one and the next song waiting on the other.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CrossfadeEngineCallTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val audioManager = context.getSystemService(AudioManager::class.java)

    private fun item(id: String) = MediaItem.Builder().setMediaId(id).setUri("stash-test://$id").build()

    /** Ten minutes for any item, so that no song ends however long a busy machine lets it play. [UNSEEKABLE] can't be sought in. */
    private val sources = object : MediaSource.Factory {
        override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider) = this
        override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy) = this
        override fun getSupportedTypes(): IntArray = intArrayOf()
        override fun createMediaSource(mediaItem: MediaItem): MediaSource = FakeMediaSource(
            FakeTimeline(
                FakeTimeline.TimelineWindowDefinition.Builder()
                    .setDurationUs(600_000_000).setSeekable(mediaItem.mediaId != UNSEEKABLE).setMediaItem(mediaItem).build(),
            ),
            ExoPlayerTestRunner.AUDIO_FORMAT,
        )
    }
    private val masterAudio = FakeRenderer(C.TRACK_TYPE_AUDIO)
    private val spareAudio = FakeRenderer(C.TRACK_TYPE_AUDIO)
    private val master = player(masterAudio)
    private val spare = player(spareAudio)
    private val engine = CrossfadeEngine(context, ArrayDeque(listOf(master, spare))::removeFirst, TestScope())

    /** Where the master was sought to. */
    private val seeks = mutableListOf<Long>()

    private fun player(audio: FakeRenderer): ExoPlayer =
        TestExoPlayerBuilder(context).setRenderers(audio).setMediaSourceFactory(sources).build()

    @Before fun aSongPlays() {
        engine.initialize()
        master.addListener(
            object : Player.Listener {
                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int,
                ) {
                    if (reason == Player.DISCONTINUITY_REASON_SEEK) seeks += newPosition.positionMs
                }
            },
        )
        engine.prepareNext(item("next"))
        TestPlayerRunHelper.run(spare).untilState(Player.STATE_READY)
        master.setMediaItem(item("song"))
        master.prepare()
        playTo(master, 10_000)
    }

    @After fun release() = listOf(master, spare).forEach { it.release() }

    private fun settle() = listOf(master, spare).forEach { TestPlayerRunHelper.run(it).untilPendingCommandsAreFullyHandled() }

    /** The phone's own calls, and those of apps that go through its phone service: a music app that asks then has to wait in line. */
    private fun callBegins(loss: Int = AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
        audioManager.mode = AudioManager.MODE_IN_CALL
        shadowOf(audioManager).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_DELAYED)
        engine.focusListener.onAudioFocusChange(loss)
        settle()
        assertThat(master.playWhenReady).isFalse()
    }

    /** The player says so first, then the session, as on the phone. */
    private fun pressPlay() {
        master.play()
        engine.onPlayPauseRequested()
        settle()
        assertThat(master.playWhenReady).isTrue()
    }

    /** How many new outputs [what] makes, for the song and for the next one. */
    private fun newOutputs(what: () -> Unit): Pair<Int, Int> {
        val before = masterAudio.positionResetCount to spareAudio.positionResetCount
        what()
        return masterAudio.positionResetCount - before.first to spareAudio.positionResetCount - before.second
    }

    @Test fun `Play in a call that paused the song makes new outputs, a millisecond back`() {
        callBegins()
        val at = master.currentPosition

        assertThat(newOutputs(::pressPlay)).isEqualTo(1 to 1)

        assertThat(seeks).containsExactly(at - 1)
        assertThat(engine.isNextReady()).isTrue()
        assertThat(newOutputs { playTo(master, master.currentPosition + 2_000) }).isEqualTo(0 to 0) // and it plays on through those
    }

    @Test fun `so does a call that takes the sound for good`() {
        callBegins(loss = AudioManager.AUDIOFOCUS_LOSS)

        assertThat(newOutputs(::pressPlay)).isEqualTo(1 to 1)
    }

    @Test fun `every Play in a call does, since it may be another call by then`() {
        callBegins()
        pressPlay()
        master.pause()
        settle()

        // Paused, Stash isn't in line for the sound: it would hear neither of this call's end nor of the next one's beginning.
        assertThat(newOutputs(::pressPlay)).isEqualTo(1 to 1)
    }

    @Test fun `the phone's mode is enough, should Android refuse Stash the sound or give it`() {
        for (answer in listOf(AudioManager.AUDIOFOCUS_REQUEST_FAILED, AudioManager.AUDIOFOCUS_REQUEST_GRANTED)) {
            callBegins()
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            shadowOf(audioManager).setNextFocusRequestResponse(answer)

            assertThat(newOutputs(::pressPlay)).isEqualTo(1 to 1)
        }
    }

    @Test fun `so is the place in line behind the call, whatever the mode`() {
        callBegins()
        audioManager.mode = AudioManager.MODE_NORMAL

        assertThat(newOutputs(::pressPlay)).isEqualTo(1 to 1)
    }

    @Test fun `a call that ends plays the song on as it was`() {
        callBegins()

        // The mode may go back a moment after the sound does.
        val made = newOutputs {
            engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            settle()
        }

        assertThat(master.playWhenReady).isTrue()
        assertThat(made).isEqualTo(0 to 0)
    }

    @Test fun `a call that ends leaves a song played through it alone`() {
        callBegins()
        pressPlay()

        val made = newOutputs {
            engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            settle()
        }

        assertThat(master.playWhenReady).isTrue()
        assertThat(made).isEqualTo(0 to 0)
    }

    @Test fun `without a call Play changes nothing, after a pause or a voice message`() {
        master.pause()
        settle()
        assertThat(newOutputs(::pressPlay)).isEqualTo(0 to 0)

        engine.focusListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        settle()
        assertThat(newOutputs(::pressPlay)).isEqualTo(0 to 0)

        assertThat(seeks).isEmpty()
    }

    @Test fun `a song picked in the call starts at its start, with the output it makes itself`() {
        callBegins()

        master.setMediaItem(item("picked"))
        master.prepare()
        pressPlay()

        assertThat(seeks).isEmpty()
    }

    @Test fun `a stream that can't be sought in isn't started over`() {
        master.setMediaItem(item(UNSEEKABLE))
        master.prepare()
        playTo(master, 10_000)
        callBegins()

        assertThat(newOutputs(::pressPlay)).isEqualTo(0 to 1)
    }

    @Test fun `a DAC on Stash's own USB driver isn't Android's to silence`() {
        callBegins()
        engine.setHandleAudioBecomingNoisy(false) // what the service does while Stash has the DAC

        assertThat(newOutputs(::pressPlay)).isEqualTo(0 to 0)
    }

    private companion object {
        const val UNSEEKABLE = "of unknown length"
    }
}
