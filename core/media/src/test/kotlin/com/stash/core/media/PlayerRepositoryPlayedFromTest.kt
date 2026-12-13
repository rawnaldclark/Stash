package com.stash.core.media

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.TrackIdentityEvents
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_DURATION_MS
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_ID
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.media.streaming.StreamSourceRegistry
import com.stash.core.media.streaming.StreamUrlCache
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaybackSource
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Phone test, 2026-12-10: "In Rainbows" opened from Search (the streamed album page, not saved) and played, and
 * Home's "Your listening" never showed it. The page queues its songs under ids made from their video ids; the
 * player swaps those for library rows (as Search plays are kept), and the listening recorder asks the player what
 * each song it counts is played from under the id the player names it by: the library row's. Each must answer the
 * album, with the id that loads its page again, or the listen is a loose song.
 */
@RunWith(RobolectricTestRunner::class)
class PlayerRepositoryPlayedFromTest {

    private val playbackStateStore: PlaybackStateStore = mockk(relaxed = true)
    private val musicRepository: MusicRepository = mockk {
        every { trackDeletions } returns MutableSharedFlow()
    }
    private val controller: MediaController = mockk(relaxed = true)
    private val streamUrlCache: StreamUrlCache = mockk(relaxUnitFun = true)
    private val trackIdentityEvents: TrackIdentityEvents = mockk {
        every { changes } returns MutableSharedFlow()
    }

    private lateinit var repo: PlayerRepositoryImpl

    @Before
    fun setUp() {
        repo = PlayerRepositoryImpl(
            context = ApplicationProvider.getApplicationContext(),
            playbackStateStore = playbackStateStore,
            musicRepository = musicRepository,
            streamingPreference = mockk<StreamingPreference>(relaxed = true) { coEvery { current() } returns true },
            streamResolver = mockk<StreamSourceRegistry>(relaxed = true),
            streamUrlCache = streamUrlCache,
            connectivity = mockk<ConnectivityMonitor>(relaxed = true),
            trackDao = mockk<TrackDao>(relaxed = true),
            playbackResumer = mockk(relaxed = true),
            radioEngines = radioEngines(mockk(relaxed = true)),
            trackIdentityEvents = trackIdentityEvents,
            playbackSessionBus = PlaybackSessionBus(),
        )
        every { controller.isConnected } returns true
        every { streamUrlCache.get(any()) } returns null
        repo.controllerDeferred = controller
        shadowOf(Looper.getMainLooper()).idle()
        repo.controllerDeferred = controller // the bus's initial "not alive" released the seam
    }

    /** A song as the album page queues it (AlbumDiscoveryViewModel.synthesizeDomainTracks). */
    private fun pageSong(videoId: String, title: String, seconds: Long) = Track(
        id = videoId.hashCode().toLong(),
        title = title,
        artist = "Radiohead",
        album = "In Rainbows",
        durationMs = seconds * 1_000L,
        youtubeId = videoId,
        source = MusicSource.YOUTUBE,
        isStreamable = true,
    )

    @Test
    fun `a streamed album page's songs are played from the album under their library ids`() = runTest {
        // Kept like a Search play: a library row by video id.
        coEvery { musicRepository.ensureTrackPersisted(match { it.youtubeId == "fifteen" }) } returns 901L
        coEvery { musicRepository.ensureTrackPersisted(match { it.youtubeId == "bodysnatchers" }) } returns 902L
        val items = slot<List<MediaItem>>()
        every { controller.setMediaItems(capture(items), any<Int>(), any<Long>()) } returns Unit
        val album = PlaybackSource.Album("In Rainbows", "Radiohead", PlaybackSource.streamedAlbumId("YOUTUBE", "MPREb_inrainbows"))
        val songs = listOf(pageSong("fifteen", "15 Step", 237), pageSong("bodysnatchers", "Bodysnatchers", 242))

        repo.setQueue(songs, 0, album)

        // The recorder's song is the item's: the library row, with its length (its threshold is half of it).
        val extras = items.captured.map { it.mediaMetadata.extras!! }
        assertThat(extras.map { it.getLong(EXTRA_TRACK_ID) }).containsExactly(901L, 902L).inOrder()
        assertThat(extras.map { it.getLong(EXTRA_TRACK_DURATION_MS) }).containsExactly(237_000L, 242_000L).inOrder()
        assertThat(repo.playedFrom(901L)).isEqualTo(album)
        assertThat(repo.playedFrom(902L)).isEqualTo(album)
        // A song the album page didn't queue (one added to the queue later) is not the album's.
        assertThat(repo.playedFrom(555L)).isEqualTo(PlaybackSource.Unknown)
    }

    @Test
    fun `a playlist page only streamed is played from that page`() = runTest {
        coEvery { musicRepository.ensureTrackPersisted(any()) } returns 903L
        val page = PlaybackSource.Album("Coffee Shop Blend", "YouTube Music", PlaybackSource.streamedAlbumId("YOUTUBE_PLAYLIST", "VLRDCLAK5uy_1"))

        repo.setQueue(listOf(pageSong("night-call", "Night Call", 258)), 0, page)

        assertThat(repo.playedFrom(903L)).isEqualTo(page)
    }
}
