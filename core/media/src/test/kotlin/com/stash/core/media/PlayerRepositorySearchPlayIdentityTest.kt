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
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_STREAM_SONG_MS
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_DURATION_MS
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_ID
import com.stash.core.media.streaming.AddonStreamCheck
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.media.streaming.StreamSourceRegistry
import com.stash.core.media.streaming.StreamUrl
import com.stash.core.media.streaming.StreamUrlCache
import com.stash.core.model.TrackItem
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * A track played from the Search tab used to be queued under a hash of its
 * video id — an identity that lived only in memory. The persisted queue then
 * held an id no library row answers to, so no resume path (the Resume
 * shortcut, the idle-resume play, the cold-start ghost of #462) could rebuild
 * a Search-started queue, and none of the per-row bookkeeping (art upgrades,
 * quality stamps, "now playing" markers) could find it either.
 *
 * Queue additions already solve this with [MusicRepository.ensureTrackPersisted]
 * (dedup by video id / Spotify URI / canonical identity, else insert). A Search
 * play must take the same road.
 */
@RunWith(RobolectricTestRunner::class)
class PlayerRepositorySearchPlayIdentityTest {

    private val playbackStateStore: PlaybackStateStore = mockk(relaxed = true)
    private val musicRepository: MusicRepository = mockk {
        every { trackDeletions } returns MutableSharedFlow()
    }
    private val streamingPreference: StreamingPreference = mockk(relaxed = true)
    private val streamResolver: StreamSourceRegistry = mockk()
    private val streamUrlCache: StreamUrlCache = mockk(relaxUnitFun = true)
    private val connectivity: ConnectivityMonitor = mockk(relaxed = true)
    private val trackDao: TrackDao = mockk(relaxed = true)
    private val controller: MediaController = mockk(relaxed = true)
    private val playbackResumer: PlaybackResumer = mockk(relaxed = true)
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
            streamingPreference = streamingPreference,
            streamResolver = streamResolver,
            streamUrlCache = streamUrlCache,
            connectivity = connectivity,
            trackDao = trackDao,
            playbackResumer = playbackResumer,
            radioEngines = radioEngines(mockk(relaxed = true)),
            trackIdentityEvents = trackIdentityEvents,
            playbackSessionBus = PlaybackSessionBus(),
        )
        every { controller.isConnected } returns true
        every { controller.mediaItemCount } returns 0
        every { streamUrlCache.get(any()) } returns null
        repo.controllerDeferred = controller
        shadowOf(Looper.getMainLooper()).idle()
        repo.controllerDeferred = controller // the bus's initial "not alive" released the seam
    }

    @Test
    fun `a search-tab play is queued under its persisted library id`() = runTest {
        coEvery { musicRepository.ensureTrackPersisted(any()) } returns 531L
        coEvery { streamingPreference.current() } returns true
        every { streamingPreference.streamOnCellular } returns flowOf(true)
        every { connectivity.isConnected() } returns true
        every { connectivity.isCellular() } returns false
        coEvery { streamResolver.resolve(any(), any(), any()) } returns StreamUrl(
            url = "https://cdn.example/reckoner?etsp=42",
            expiresAtMs = 42_000L,
        )
        val queued = slot<MediaItem>()
        every { controller.setMediaItem(capture(queued)) } just Runs
        val item = TrackItem(
            videoId = "_uofQD-N6UI", title = "Reckoner", artist = "Radiohead",
            durationSeconds = 290.0, thumbnailUrl = null, album = "In Rainbows",
        )

        val result = repo.playFromStream(item)

        assertThat(result).isInstanceOf(StreamRoutingResult.Item::class.java)
        assertThat(queued.captured.mediaId).isEqualTo("531")
        assertThat(queued.captured.mediaMetadata.extras?.getLong(EXTRA_TRACK_ID)).isEqualTo(531L)
        coVerify(exactly = 1) {
            musicRepository.ensureTrackPersisted(match { it.youtubeId == "_uofQD-N6UI" && it.title == "Reckoner" && it.id == 0L })
        }
    }

    /**
     * Shook Ones' top card is the 4:25 music video, and a tap landed on the library's mix row.
     * The played row defaulted to a Spotify row's trust in its length, so Tidal picked the 4:49
     * compilation edit over the 5:26 album cut, and the edit's cover replaced the row's because
     * the swap judged the video's thumbnail rather than the row's art.
     */
    @Test
    fun `a music video tapped in Search plays as a YouTube video, over the library row's art`() = runTest {
        coEvery { musicRepository.ensureTrackPersisted(any()) } returns 18205L
        coEvery { trackDao.getById(18205L) } returns com.stash.core.data.db.entity.TrackEntity(
            id = 18205L, title = "Shook Ones, Pt. II", artist = "Mobb Deep",
            albumArtUrl = "https://lastfm.example/reminisce.jpg", explicit = true,
        )
        coEvery { streamingPreference.current() } returns true
        every { streamingPreference.streamOnCellular } returns flowOf(true)
        every { connectivity.isConnected() } returns true
        every { connectivity.isCellular() } returns false
        val played = slot<com.stash.core.data.db.entity.TrackEntity>()
        coEvery { streamResolver.resolve(capture(played), any(), any()) } returns StreamUrl(
            url = "https://cdn.example/shook-ones",
            expiresAtMs = 42_000L,
            coverArtUrl = "https://resources.tidal.example/pizza-king.jpg",
        )
        val item = TrackItem(
            videoId = "yoYZf-lBF_U", title = "Shook Ones, Pt. II", artist = "Mobb Deep",
            durationSeconds = 265.0, thumbnailUrl = "https://i.ytimg.com/vi/yoYZf-lBF_U/hqdefault.jpg",
            musicVideoType = "OMV",
        )

        repo.playFromStream(item)

        assertThat(played.captured.source).isEqualTo(com.stash.core.model.MusicSource.YOUTUBE)
        assertThat(played.captured.musicVideoType).isEqualTo("OMV")
        assertThat(played.captured.explicit).isTrue()
        assertThat(played.captured.albumArtUrl).isEqualTo("https://lastfm.example/reminisce.jpg")
        coVerify(exactly = 0) { trackDao.updateAlbumArtUrl(any(), any()) }
    }

    /**
     * #888 phone run 3b: "Feel Good Inc." tapped in Search with an add-on that serves a 10 s stub first.
     * The result carried no length, so the item had none and the add-on check's length rule was
     * skipped: the stub played to its end. The library row knows the song is 3:42.
     */
    @Test
    fun `a search result with no length plays with the library row's, and the add-on check judges a stub by it`() = runTest {
        coEvery { musicRepository.ensureTrackPersisted(any()) } returns 10_000_330L
        coEvery { trackDao.getById(10_000_330L) } returns com.stash.core.data.db.entity.TrackEntity(
            id = 10_000_330L, title = "Feel Good Inc.", artist = "Gorillaz", durationMs = 222_640L,
        )
        coEvery { streamingPreference.current() } returns true
        every { streamingPreference.streamOnCellular } returns flowOf(true)
        every { connectivity.isConnected() } returns true
        every { connectivity.isCellular() } returns false
        val asked = slot<com.stash.core.data.db.entity.TrackEntity>()
        coEvery { streamResolver.resolve(capture(asked), any(), any()) } returns StreamUrl(
            url = "https://media.liar.example/stub", expiresAtMs = Long.MAX_VALUE, codec = "flac",
            origin = "addon:p5-liar", songMs = 180_000L,
        )
        val queued = slot<MediaItem>()
        every { controller.setMediaItem(capture(queued)) } just Runs
        val item = TrackItem(videoId = "HyHNuVaZJ-k", title = "Feel Good Inc.", artist = "Gorillaz", durationSeconds = 0.0, thumbnailUrl = null)

        repo.playFromStream(item)

        val extras = queued.captured.mediaMetadata.extras!!
        assertThat(extras.getLong(EXTRA_TRACK_DURATION_MS)).isEqualTo(222_640L)
        val claim = AddonStreamCheck.claimOf(queued.captured)!!
        assertThat(claim.songMs).isEqualTo(222_640L)
        assertThat(AddonStreamCheck.verdict(claim.statedLossless, listOf("audio/flac"), 10_000L, claim.songMs)).isEqualTo(AddonStreamCheck.Why.LENGTH)
        // The stream's own word rides along as a stream stamp, behind the row's...
        assertThat(extras.getLong(EXTRA_STREAM_SONG_MS)).isEqualTo(180_000L)
        // ...and the resolve still asked with the result's own (none): matching is as it was.
        assertThat(asked.captured.durationMs).isEqualTo(0L)
    }

    /** Pixel 5, 2026-12-29: Videotape, downloaded, was streamed again for 15.6 s of waiting. */
    @Test
    fun `a downloaded song tapped in Search plays its file, also with no internet`() = runTest {
        downloaded(youtubeId = "_uofQD-N6UI", durationMs = 290_000L)
        every { connectivity.isConnected() } returns false
        val queued = slot<MediaItem>()
        every { controller.setMediaItem(capture(queued)) } just Runs

        val result = repo.playFromStream(tapped("_uofQD-N6UI", seconds = 290.0))

        assertThat(result).isInstanceOf(StreamRoutingResult.Item::class.java)
        assertThat(queued.captured.mediaId).isEqualTo("531")
        assertThat(queued.captured.localConfiguration!!.uri.toString()).isEqualTo("file:///music/reckoner.flac")
        coVerify(exactly = 0) { streamResolver.resolve(any(), any(), any()) }
    }

    @Test
    fun `another upload of the downloaded song plays the file, another cut of it does not`() = runTest {
        downloaded(youtubeId = "_uofQD-N6UI", durationMs = 290_000L)
        streams()
        val queued = mutableListOf<MediaItem>()
        every { controller.setMediaItem(capture(queued)) } just Runs

        repo.playFromStream(tapped("another-upl", seconds = 292.0))
        repo.playFromStream(tapped("music-video", seconds = 240.0))

        assertThat(queued.map { it.localConfiguration!!.uri.scheme }).containsExactly("file", "https").inOrder()
    }

    @Test
    fun `a downloaded song whose file is gone is streamed`() = runTest {
        downloaded(youtubeId = "_uofQD-N6UI", durationMs = 290_000L)
        repo.filePathExistsOnDisk = { false }
        streams()
        val queued = slot<MediaItem>()
        every { controller.setMediaItem(capture(queued)) } just Runs

        repo.playFromStream(tapped("_uofQD-N6UI", seconds = 290.0))

        assertThat(queued.captured.localConfiguration!!.uri.scheme).isEqualTo("https")
    }

    private fun tapped(videoId: String, seconds: Double) = TrackItem(
        videoId = videoId, title = "Reckoner", artist = "Radiohead", durationSeconds = seconds, thumbnailUrl = null, album = "In Rainbows",
    )

    /** The library's row for the song, with its file on the phone. */
    private fun downloaded(youtubeId: String, durationMs: Long) {
        repo.filePathExistsOnDisk = { it == "/music/reckoner.flac" }
        coEvery { musicRepository.ensureTrackPersisted(any()) } returns 531L
        coEvery { trackDao.getById(531L) } returns com.stash.core.data.db.entity.TrackEntity(
            id = 531L, title = "Reckoner", artist = "Radiohead", album = "In Rainbows", durationMs = durationMs,
            isDownloaded = true, filePath = "/music/reckoner.flac", youtubeId = youtubeId,
        )
    }

    private fun streams() {
        coEvery { streamingPreference.current() } returns true
        every { streamingPreference.streamOnCellular } returns flowOf(true)
        every { connectivity.isConnected() } returns true
        every { connectivity.isCellular() } returns false
        coEvery { streamResolver.resolve(any(), any(), any()) } returns StreamUrl(url = "https://cdn.example/reckoner", expiresAtMs = 42_000L)
    }
}
