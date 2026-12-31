package com.stash.core.media.service

import android.content.Context
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.test.utils.ExoPlayerTestRunner
import androidx.media3.test.utils.FakeMediaSource
import androidx.media3.test.utils.FakeRenderer
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.media.radio.BroadcastSessionPlayer
import com.stash.core.media.radio.InternetStation
import com.stash.core.media.radio.mediaItem
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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
 * What the media session shows as live stations and music come and go on the phone's player. The service is never created,
 * as in [StashPlaybackServiceOfflineTest]: its listener's step is called by name after each change, as the listener does.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StashPlaybackServiceStationTest {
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

    private var shown: Player = master
    private val session = mockk<MediaLibrarySession>(relaxed = true) {
        every { player } answers { shown }
        every { player = any() } answers { shown = firstArg() }
    }

    @Before fun setUp() {
        ReflectionHelpers.setField(service, "crossfadeEngine", engine)
        ReflectionHelpers.setField(service, "mediaSession", session)
    }

    @After fun release() = players.forEach { it.release() }

    private fun song(title: String) = MediaItem.Builder().setMediaId(title).setUri("stash-resolve://$title")
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist("Artist").build()).build()

    private fun plays(vararg items: MediaItem) {
        master.setMediaItems(items.toList())
        master.prepare()
        ReflectionHelpers.callInstanceMethod<Unit>(service, "followStation")
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `songs never touch the session's player`() {
        plays(song("a"), song("b"))
        plays(song("c"))
        assertThat(shown).isSameInstanceAs(master)
        verify(exactly = 0) { session.player = any() }
    }

    @Test fun `a station shows its name, and the music after it is the phone's own player again`() {
        plays(song("a"), song("b"))
        plays(InternetStation("Harbour Jazz", "https://radio.example.org/live").mediaItem())
        val station = shown
        assertThat(station).isInstanceOf(BroadcastSessionPlayer::class.java)
        assertThat(station.mediaMetadata.title).isEqualTo("Harbour Jazz")

        plays(song("a"), song("b"))
        assertThat(shown).isSameInstanceAs(master)
        // It let go: nothing but the session's own player follows the music
        assertThat(station.mediaItemCount).isEqualTo(0)

        // The next station is the same one player, not one more each time
        plays(InternetStation("City FM", "https://city.example.org/live").mediaItem())
        assertThat(shown).isSameInstanceAs(station)
        assertThat(shown.mediaMetadata.title).isEqualTo("City FM")
    }

    @Test fun `a speaker or a room that has the session keeps it`() {
        val room = player()
        shown = room
        plays(InternetStation("Harbour Jazz", "https://radio.example.org/live").mediaItem())
        assertThat(shown).isSameInstanceAs(room)
    }
}
