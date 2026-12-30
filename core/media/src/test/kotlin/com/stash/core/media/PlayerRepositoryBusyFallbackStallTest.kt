package com.stash.core.media

import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.TrackIdentityEvents
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_STREAM_ORIGIN
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_ID
import com.stash.core.media.streaming.BusyLookAhead
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.media.streaming.StreamUrl
import com.stash.core.media.streaming.StreamUrlCache
import com.stash.core.media.streaming.busyTimeOverAt
import com.stash.core.media.streaming.isPutBack
import com.stash.core.media.streaming.stashResolveUri
import com.stash.core.model.Track
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * #1014 (Galaxy S24 FE, 0.9.126): Tidal's relay was busy for 30 s, the song fell back to YouTube
 * "for this play only", and YouTube delivered slower than the song played. The song stalled every
 * few seconds for as long as it played, well after Tidal served again (the next song's look-ahead
 * got Tidal FLAC 30 s in), and Previous only started the same stream over. Closing and reopening
 * the app (a fresh resolve: Tidal FLAC) was the only way out.
 *
 * A stall on such a fallback once the busy time is over now resolves the song again from where it
 * is ([PlayerRepositoryImpl.resolveAgainIfBusyFallbackStalls]); nothing else changes.
 */
@RunWith(RobolectricTestRunner::class)
class PlayerRepositoryBusyFallbackStallTest {

    private val musicRepository: MusicRepository = mockk { every { trackDeletions } returns MutableSharedFlow() }
    private val trackIdentityEvents: TrackIdentityEvents = mockk { every { changes } returns MutableSharedFlow() }
    private val controller: MediaController = mockk(relaxed = true) { every { isConnected } returns true }
    private val connectivity: ConnectivityMonitor = mockk(relaxed = true)
    private val cache = StreamUrlCache()
    private lateinit var repo: PlayerRepositoryImpl

    private val song = Track(id = 2799L, title = "Aquatic", artist = "Artist", durationMs = 240_000L, isStreamable = true)
    private val next = Track(id = 633L, title = "Next", artist = "Artist", durationMs = 200_000L, isStreamable = true)
    private val fallbackUrl = "https://rr1.googlevideo.example/videoplayback?id=2799"
    private val stalledAtMs = 95_000L

    /** The player's queue: index 0 plays. Every replace lands here, in order in [swaps]. */
    private val slots = mutableListOf<MediaItem>()
    private val swaps = mutableListOf<Pair<Int, MediaItem>>()

    private fun extras(id: Long, origin: String? = null) = Bundle().apply {
        putLong(EXTRA_TRACK_ID, id)
        origin?.let { putString(EXTRA_STREAM_ORIGIN, it) }
    }

    /** A queued song as the player shows it while a resolve-first source plays a progressive child: its placeholder. */
    private fun placeholderSlot(track: Track) = MediaItem.Builder()
        .setMediaId(track.id.toString())
        .setUri(stashResolveUri(track.id, title = track.title, artist = track.artist, durationMs = track.durationMs))
        .setMediaMetadata(MediaMetadata.Builder().setExtras(extras(track.id)).build())
        .build()

    /** A tapped song: the resolve's link set in its slot. */
    private fun urlSlot(track: Track, url: String, origin: String = "youtube") = MediaItem.Builder()
        .setMediaId(track.id.toString())
        .setUri(url)
        .setMediaMetadata(MediaMetadata.Builder().setExtras(extras(track.id, origin)).build())
        .build()

    /** A downloaded song: its file. */
    private fun fileSlot(track: Track) = MediaItem.Builder()
        .setMediaId(track.id.toString())
        .setUri("file:///storage/emulated/0/Music/${track.id}.flac")
        .setMediaMetadata(MediaMetadata.Builder().setExtras(extras(track.id)).build())
        .build()

    /** YouTube served [track] because Tidal was busy until [busyUntilMs] (wall clock). */
    private fun busyFallback(busyUntilMs: Long?, url: String = fallbackUrl) = StreamUrl(
        url = url,
        expiresAtMs = System.currentTimeMillis() + 6 * 3_600_000L,
        codec = "opus",
        bitrateKbps = 160,
        origin = "youtube",
        losslessBusyUntilMs = busyUntilMs,
    )

    private val busyOverMs get() = System.currentTimeMillis() - 10_000L
    private val busyOnMs get() = System.currentTimeMillis() + 20_000L

    @Before
    fun setUp() {
        repo = PlayerRepositoryImpl(
            context = ApplicationProvider.getApplicationContext(),
            playbackStateStore = mockk(relaxed = true),
            musicRepository = musicRepository,
            streamingPreference = mockk(relaxed = true),
            streamResolver = mockk(relaxed = true),
            streamUrlCache = cache,
            connectivity = connectivity,
            trackDao = mockk(relaxed = true),
            playbackResumer = mockk(relaxed = true),
            radioEngines = radioEngines(mockk(relaxed = true)),
            trackIdentityEvents = trackIdentityEvents,
            playbackSessionBus = PlaybackSessionBus(),
        )
        repo.controllerDeferred = controller
        shadowOf(Looper.getMainLooper()).idle()
        // The session-bus collector's initial "not alive" releases the seam; re-seat it (see PlayerRepositoryIdleResumeTest).
        repo.controllerDeferred = controller
        repo.currentQueueTracks = listOf(song, next)
        every { connectivity.isConnected() } returns true
        every { controller.currentMediaItemIndex } returns 0
        every { controller.mediaItemCount } answers { slots.size }
        every { controller.getMediaItemAt(any()) } answers { slots[firstArg()] }
        every { controller.currentMediaItem } answers { slots[0] }
        every { controller.playWhenReady } returns true
        every { controller.currentPosition } returns stalledAtMs
        every { controller.replaceMediaItem(any(), any()) } answers {
            swaps += firstArg<Int>() to secondArg<MediaItem>()
            slots[firstArg()] = secondArg()
        }
        clearMocks(controller, answers = false) // what the setup's own idle called is not the test's
    }

    /** The song plays (READY), then stalls (BUFFERING), as the player reports it. */
    private fun playsThenStalls() {
        repo.playerListener.onPlaybackStateChanged(Player.STATE_READY)
        repo.playerListener.onPlaybackStateChanged(Player.STATE_BUFFERING)
    }

    /**
     * The replaces that put a slot back to be resolved again. Not the quality stamp's: it replaces the
     * song playing with its own URI and the cached stream's codec and origin (metadata only).
     */
    private val putBacks get() = swaps.filter { it.second.localConfiguration?.uri?.isPutBack() == true }

    private fun assertResolvedAgainFromWhereItWas() {
        assertThat(putBacks.map { it.first }).containsExactly(0)
        val putBack = putBacks.single().second
        assertThat(putBack.localConfiguration?.uri?.isPutBack()).isTrue()
        assertThat(putBack.mediaMetadata.extras?.getLong(EXTRA_TRACK_ID)).isEqualTo(song.id)
        assertThat(putBack.mediaMetadata.extras?.getString(EXTRA_STREAM_ORIGIN)).isNull()
        // The fallback's link is not read again by the new source: it resolves afresh.
        assertThat(cache.get(song.id)).isNull()
        verifyOrder {
            controller.replaceMediaItem(0, any())
            controller.seekTo(0, stalledAtMs)
            controller.prepare()
        }
        verify(exactly = 0) { controller.seekToNextMediaItem() }
    }

    /** The same stream plays on: no slot put back (a stamp may still have replaced its metadata), no seek, no prepare. */
    private fun assertLeftAlone() {
        assertThat(putBacks).isEmpty()
        verify(exactly = 0) { controller.seekTo(any<Int>(), any<Long>()) }
        verify(exactly = 0) { controller.prepare() }
    }

    // ------------------------------------------------------------------------------------- resolved again

    @Test
    fun `issue 1014 - a busy fallback that stalls after the busy time is over is resolved again from where it was`() {
        slots += listOf(placeholderSlot(song), placeholderSlot(next))
        cache.put(song.id, busyFallback(busyOverMs))

        playsThenStalls()

        assertResolvedAgainFromWhereItWas()
    }

    @Test
    fun `a tapped song whose slot holds the busy fallback's own link is resolved again too`() {
        slots += urlSlot(song, fallbackUrl)
        cache.put(song.id, busyFallback(busyOverMs))

        playsThenStalls()

        assertResolvedAgainFromWhereItWas()
    }

    @Test
    fun `a song moved onto while already playing (read ahead, gapless) counts its first stall`() {
        slots += placeholderSlot(song)
        cache.put(song.id, busyFallback(busyOverMs))
        every { controller.playbackState } returns Player.STATE_READY
        repo.playerListener.onMediaItemTransition(slots[0], Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)

        repo.playerListener.onPlaybackStateChanged(Player.STATE_BUFFERING)

        assertResolvedAgainFromWhereItWas()
    }

    @Test
    fun `one stall resolves it once - the put-back song's own first load is not another stall`() {
        slots += placeholderSlot(song)
        cache.put(song.id, busyFallback(busyOverMs))
        playsThenStalls()
        // The put-back source loads; even were the old link somehow cached again, it has not played yet.
        cache.put(song.id, busyFallback(busyOverMs))

        repo.playerListener.onPlaybackStateChanged(Player.STATE_BUFFERING)

        assertThat(putBacks).hasSize(1)
        verify(exactly = 1) { controller.prepare() }
    }

    // ------------------------------------------------------------------------------------- left alone

    @Test
    fun `while the lossless source is still busy a stall is left alone - it would only answer busy`() {
        slots += placeholderSlot(song)
        cache.put(song.id, busyFallback(busyOnMs))

        playsThenStalls()

        assertLeftAlone()
        assertThat(cache.get(song.id)).isNotNull()
    }

    @Test
    fun `a song's first load is not a stall`() {
        slots += placeholderSlot(song)
        cache.put(song.id, busyFallback(busyOverMs))
        repo.playerListener.onMediaItemTransition(slots[0], Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)

        repo.playerListener.onPlaybackStateChanged(Player.STATE_BUFFERING)

        assertLeftAlone()
    }

    /** The listener drags to another place in the song playing: the player says so, then loads from there. */
    private fun seeks() {
        val here = Player.PositionInfo(null, 0, slots[0], null, 0, 20_000L, 20_000L, -1, -1)
        val there = Player.PositionInfo(null, 0, slots[0], null, 0, stalledAtMs, stalledAtMs, -1, -1)
        repo.playerListener.onPositionDiscontinuity(here, there, Player.DISCONTINUITY_REASON_SEEK)
        repo.playerListener.onPlaybackStateChanged(Player.STATE_BUFFERING)
    }

    @Test
    fun `loading from where the listener dragged to is not a stall - the same stream goes on from there`() {
        slots += placeholderSlot(song)
        cache.put(song.id, busyFallback(busyOverMs))
        repo.playerListener.onPlaybackStateChanged(Player.STATE_READY)

        seeks()

        assertLeftAlone()
        assertThat(cache.get(song.id)).isNotNull()
    }

    @Test
    fun `once it has played from there, a stall counts again`() {
        slots += placeholderSlot(song)
        cache.put(song.id, busyFallback(busyOverMs))
        repo.playerListener.onPlaybackStateChanged(Player.STATE_READY)
        seeks()

        playsThenStalls()

        assertResolvedAgainFromWhereItWas()
    }

    @Test
    fun `a stall on a stream that is not a busy fallback is left alone`() {
        slots += placeholderSlot(song)
        cache.put(song.id, busyFallback(busyUntilMs = null)) // YouTube because Tidal has no version of it

        playsThenStalls()

        assertLeftAlone()
    }

    @Test
    fun `a paused song that buffers is left alone`() {
        slots += placeholderSlot(song)
        cache.put(song.id, busyFallback(busyOverMs))
        every { controller.playWhenReady } returns false

        playsThenStalls()

        assertLeftAlone()
    }

    @Test
    fun `offline, a stall is the network's - left alone`() {
        slots += placeholderSlot(song)
        cache.put(song.id, busyFallback(busyOverMs))
        every { connectivity.isConnected() } returns false

        playsThenStalls()

        assertLeftAlone()
    }

    @Test
    fun `a downloaded song is never put back, whatever the cache holds for it`() {
        slots += fileSlot(song)
        cache.put(song.id, busyFallback(busyOverMs))

        playsThenStalls()

        assertLeftAlone()
    }

    @Test
    fun `a slot holding another link than the cached fallback is left alone`() {
        slots += urlSlot(song, "https://tidal.example/2799.flac", origin = "tidal")
        cache.put(song.id, busyFallback(busyOverMs))

        playsThenStalls()

        assertLeftAlone()
    }

    // ------------------------------------------------------------------------------------- the busy time

    @Test
    fun `the busy time is over only past the relay's time and the grace`() {
        val until = 1_000_000L
        val fallback = busyFallback(until)
        assertThat(fallback.busyTimeOverAt(until)).isFalse()
        assertThat(fallback.busyTimeOverAt(until + BusyLookAhead.GRACE_MS - 1)).isFalse()
        assertThat(fallback.busyTimeOverAt(until + BusyLookAhead.GRACE_MS)).isTrue()
        assertThat(busyFallback(busyUntilMs = null).busyTimeOverAt(Long.MAX_VALUE)).isFalse()
    }
}
