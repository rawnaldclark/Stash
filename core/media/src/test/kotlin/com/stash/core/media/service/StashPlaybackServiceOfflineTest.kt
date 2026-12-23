package com.stash.core.media.service

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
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
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.media.cast.CastMedia
import com.stash.core.media.listen.ListenTogetherController
import com.stash.core.media.tidal.TidalApp
import com.stash.core.media.tidal.TidalAppRemote
import com.stash.core.media.tidal.TidalNow
import com.stash.core.media.tidal.TidalSession
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * Offline is switched on while the phone's Tidal app plays for Stash. The service is never created, as in [CastLocksTest]: it
 * gets a real player and a Tidal app that starts whatever it is asked for, and the two private steps are called by name, as
 * its watchers in onCreate call them. That Offline also keeps the next songs from Tidal is TidalAppTest's.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StashPlaybackServiceOfflineTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val service = Robolectric.buildService(StashPlaybackService::class.java).get()

    private val sources = object : MediaSource.Factory {
        override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider) = this
        override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy) = this
        override fun getSupportedTypes(): IntArray = intArrayOf()
        override fun createMediaSource(mediaItem: MediaItem): MediaSource = FakeMediaSource(
            FakeTimeline(FakeTimeline.TimelineWindowDefinition.Builder().setDurationUs(600_000_000).setMediaItem(mediaItem).build()),
            ExoPlayerTestRunner.AUDIO_FORMAT,
        )
    }
    private val players = mutableListOf<ExoPlayer>()
    private fun player(): ExoPlayer = TestExoPlayerBuilder(context).setRenderers(FakeRenderer(C.TRACK_TYPE_AUDIO))
        .setMediaSourceFactory(sources).build().also { players += it }

    private val engine = CrossfadeEngine(context, ::player, TestScope()).also { it.initialize() }
    private val master get() = engine.masterPlayer

    private val tidal = object : TidalSession {
        var closed = false
        override var now: TidalNow? = TidalNow(null, null, null, 0, TidalNow.State.STOPPED, 0, 0)
        override var onChange: (() -> Unit)? = null
        override var keepButtons = false
        override suspend fun open() = true
        override fun playSong(title: String, artist: String, album: String?) = plays(TidalNow.State.PLAYING, title)
        override fun play() = plays(TidalNow.State.PLAYING, now?.title)
        override fun pause() = plays(TidalNow.State.PAUSED, now?.title)
        override fun seekTo(positionMs: Long) = Unit
        override fun close() { closed = true }

        private fun plays(state: TidalNow.State, title: String?) {
            now = TidalNow("TRACK::$title", title, "Artist", 60_000, state, 0, SystemClock.elapsedRealtime())
            onChange?.invoke()
        }
    }

    @Before fun setUp() {
        service.tidalApp = mockk<TidalApp>(relaxed = true) {
            every { wants(any()) } returns true
            coEvery { mayStream() } returns true
            every { mediaFor(any(), any()) } answers {
                CastMedia(secondArg(), "", "", firstArg<MediaItem>().mediaMetadata.title?.toString(), "Artist", null, null, 60_000)
            }
            every { remote(any()) } answers { TidalAppRemote(tidal, firstArg(), { _, _ -> true }, SystemClock::elapsedRealtime) }
        }
        service.listenTogetherController = mockk<ListenTogetherController> { every { active } returns MutableStateFlow(false) }
        service.hiResOutputController = mockk(relaxed = true) // no DAC
        service.browserOutputs = mockk(relaxed = true)
        service.castDevices = mockk(relaxed = true)
        service.playbackDiagnosticsLog = mockk(relaxed = true)
        service.discordRpcCoordinator = mockk(relaxed = true)
        service.trackDao = mockk(relaxed = true)
        ReflectionHelpers.setField(service, "crossfadeEngine", engine)
        master.setMediaItems(listOf(song("a"), song("b")))
        master.prepare()
    }

    @After fun release() = players.forEach { it.release() }

    private fun song(title: String) = MediaItem.Builder().setMediaId(title).setUri("stash-resolve://$title")
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist("Artist").build()).build()

    private fun call(step: String) {
        ReflectionHelpers.callInstanceMethod<Unit>(service, step)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun tidalPlaysTheSong() {
        master.playWhenReady = true
        call("maybePlayInTidal")
        assertThat(tidal.now!!.state).isEqualTo(TidalNow.State.PLAYING)
        assertThat(master.playbackState).isEqualTo(Player.STATE_IDLE) // the phone's own player only holds the queue
    }

    @Test fun `Offline stops Tidal, and the phone's own player has the queue again and goes on`() {
        tidalPlaysTheSong()

        call("dropStreamsForDownloadMode")

        assertThat(tidal.now!!.state).isEqualTo(TidalNow.State.PAUSED)
        assertThat(tidal.closed).isTrue()
        assertThat(master.currentMediaItem!!.mediaId).isEqualTo("a")
        assertThat(master.playWhenReady).isTrue()
        assertThat(master.playbackState).isNotEqualTo(Player.STATE_IDLE)
    }

    @Test fun `a song paused in Tidal stays paused`() {
        tidalPlaysTheSong()
        ReflectionHelpers.getField<Player>(service, "castPlayer").pause()
        shadowOf(Looper.getMainLooper()).idle()

        call("dropStreamsForDownloadMode")

        assertThat(tidal.closed).isTrue()
        assertThat(master.playWhenReady).isFalse()
    }
}
