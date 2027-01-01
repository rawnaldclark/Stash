package com.stash.core.media.service

import android.content.Context
import android.os.Looper
import androidx.annotation.OptIn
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
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.LyricsEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.data.lyrics.LyricsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** [CarLyrics] on a real ExoPlayer, with the events the playback service gets from it. The sources are fakes, a minute each. */
@OptIn(UnstableApi::class)
@RunWith(org.robolectric.ParameterizedRobolectricTestRunner::class)
@Config(sdk = [33])
class CarLyricsPlayerTest(private val run: Int) {
    companion object { @JvmStatic @org.robolectric.ParameterizedRobolectricTestRunner.Parameters(name = "{0}") fun runs() = (1..20).map { arrayOf<Any>(it) } }

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(Dispatchers.Main)

    /** The sources the player asked for: one per song, unless a write was not taken in place. */
    private var built = 0
    private val factory = object : MediaSource.Factory {
        override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider) = this
        override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy) = this
        override fun getSupportedTypes(): IntArray = intArrayOf()
        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            built++
            return FakeMediaSource(
                FakeTimeline(FakeTimeline.TimelineWindowDefinition.Builder().setDurationUs(60_000_000).setMediaItem(mediaItem).build()),
                ExoPlayerTestRunner.AUDIO_FORMAT,
            ).apply { setCanUpdateMediaItems(true) }
        }
    }

    /** As the service does: what Discord was last told, and how often it was told since. */
    private var told: List<String?>? = null
    private var tellings = 0
    private var newWords = 0

    private val player: ExoPlayer = TestExoPlayerBuilder(context).setMediaSourceFactory(factory).build()

    private val lyrics = mockk<LyricsRepository> {
        coEvery { get(7) } returns LyricsEntity(7, null, "[00:01.00]one\n[00:05.00]two\n[00:09.00]three", false, null, "test", null, 0)
        every { observeSyncOffsetMs(7) } returns flowOf(null)
    }
    private val tracks = mockk<TrackDao> { coEvery { getById(7) } returns TrackEntity(id = 7, title = "Song", artist = "Artist") }
    private val car = CarLyrics(context, scope, lyrics, tracks, { player }, {})

    private fun pass(ms: Long = 600) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun line() = player.currentMediaItem!!.mediaMetadata.subtitle?.toString()

    @Before fun song() {
        val words = MediaMetadata.Builder().setTitle("Song").setArtist("Artist").setAlbumTitle("Album").build()
        player.setMediaItem(MediaItem.Builder().setMediaId("7").setUri("https://cdn.example/7").setMediaMetadata(words).build())
        player.prepare()
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_READY)
        told = discordWords(player.currentMediaItem)
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (!events.contains(Player.EVENT_MEDIA_METADATA_CHANGED) || events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) return
                newWords++
                if (discordWords(player.currentMediaItem) != told) {
                    told = discordWords(player.currentMediaItem)
                    tellings++
                }
            }
        })
    }

    @After fun release() {
        scope.cancel()
        player.release()
    }

    @Test fun `the sung line goes up in place, and Discord is not told the song again`() {
        car.onCarConnected("car")
        pass()
        assertThat(line()).isNull() // nothing is sung yet
        val shown = listOf(1_500L, 6_000L, 9_500L).map { player.seekTo(it); pass(); line() }
        assertThat(shown).containsExactly("one", "two", "three").inOrder()

        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_READY) // it plays on after the last jump, from the same source
        val meta = player.currentMediaItem!!.mediaMetadata
        assertThat(meta.title.toString() to meta.artist.toString()).isEqualTo("Song" to "Artist")
        assertThat(built).isEqualTo(1)
        assertThat(newWords).isAtLeast(1) // the player may report two changes as one
        assertThat(tellings).isEqualTo(0)
    }

    @Test fun `switched off, or with the car gone, the line comes down`() {
        car.onCarConnected("car")
        pass()
        player.seekTo(1_500)
        pass()
        assertThat(line()).isEqualTo("one")

        car.enabled = false
        assertThat(line()).isNull()
        car.enabled = true
        assertThat(line()).isEqualTo("one")

        car.onCarDisconnected("car")
        assertThat(line()).isNull()
        player.seekTo(6_000)
        pass()
        assertThat(line()).isNull()
        assertThat(built).isEqualTo(1)
    }
}
