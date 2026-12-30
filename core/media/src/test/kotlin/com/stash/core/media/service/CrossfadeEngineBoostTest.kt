package com.stash.core.media.service

import android.content.Context
import android.media.AudioManager
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import com.google.common.truth.Truth.assertThat
import com.stash.core.media.equalizer.dsp.LookAheadLimiter
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * With the volume boost up both songs of a fade may play right up to the limiter's ceiling, and Android's mixer clips
 * their sum: the fade then leaves room for two such peaks at once. Without it the fade is the equal-power one as ever.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class) // ExoPlayer's static init reads Build fields
class CrossfadeEngineBoostTest {
    private val context = mockk<Context> {
        every { getSystemService(Context.AUDIO_SERVICE) } returns mockk<AudioManager>(relaxed = true)
    }
    private val nextItem = MediaItem.Builder().setMediaId("next").build()
    private var outgoing = 1f
    private var incoming = 0f
    private val master = mockk<ExoPlayer>(relaxed = true) {
        every { nextMediaItemIndex } returns 1
        every { getMediaItemAt(1) } returns nextItem
        every { volume = any() } answers { outgoing = firstArg() }
    }
    private val spare = mockk<ExoPlayer>(relaxed = true) {
        every { mediaItemCount } returns 1
        every { isPlaying } returns true
        every { currentMediaItem } returns nextItem
        every { volume = any() } answers { incoming = firstArg() }
    }

    /** The two volumes half way through a 2 s fade. */
    private fun halfWay(boosted: Boolean): Pair<Float, Float> {
        runTest {
            val engine = CrossfadeEngine(context, ArrayDeque(listOf(master, spare))::removeFirst, backgroundScope)
            engine.initialize()
            engine.boosted = { boosted }
            engine.performTransition(fadeMs = 2_000L) {}
            runCurrent()
            advanceTimeBy(1_001)
            runCurrent()
        }
        return outgoing to incoming
    }

    @Test fun `it says which two songs a fade plays`() = runTest {
        val playing = MediaItem.Builder().setMediaId("playing").build()
        every { master.currentMediaItem } returns playing
        val engine = CrossfadeEngine(context, ArrayDeque(listOf(master, spare))::removeFirst, backgroundScope)
        assertThat(engine.fadingItems()).isEmpty()
        engine.initialize()
        assertThat(engine.fadingItems()).containsExactly(playing, nextItem)
    }

    @Test fun `without a boost the fade is equal power`() {
        val (out, inc) = halfWay(boosted = false)
        assertThat(out * out + inc * inc).isWithin(1e-3f).of(1f)
        assertThat(out).isWithin(0.03f).of(inc)
    }

    @Test fun `boosted, the two songs' peaks fit under full scale together`() {
        val (out, inc) = halfWay(boosted = true)
        assertThat((out + inc) * LookAheadLimiter.CEILING).isWithin(1e-3f).of(1f)
        assertThat(out).isWithin(0.03f).of(inc)
    }
}
