package com.stash.core.media

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.prefs.RadioStartPreference
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.radio.RadioSeed
import com.stash.core.data.radio.RadioSession
import com.stash.core.data.radio.RadioStationGenerator
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.TrackIdentityEvents
import com.stash.core.media.radio.InternetStation
import com.stash.core.media.radio.RadioPick
import com.stash.core.media.radio.RadioSheet
import com.stash.core.media.radio.RadioSheetRequest
import com.stash.core.media.service.StashPlaybackService
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.media.streaming.StreamSourceRegistry
import com.stash.core.media.streaming.StreamUrlCache
import com.stash.core.model.PlaybackSource
import com.stash.core.model.RadioStartResult
import com.stash.core.model.RepeatMode
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class PlayerRepositoryRadioTest {

    private val playbackStateStore: PlaybackStateStore = mockk(relaxed = true)
    private val musicRepository: MusicRepository = mockk {
        every { trackDeletions } returns MutableSharedFlow()
    }
    private val streamingPreference: StreamingPreference = mockk(relaxed = true) { coEvery { current() } returns true }
    private val streamResolver: StreamSourceRegistry = mockk()
    private val streamUrlCache: StreamUrlCache = mockk(relaxUnitFun = true)
    private val connectivity: ConnectivityMonitor = mockk(relaxed = true)
    private val trackDao: TrackDao = mockk(relaxed = true)
    private val controller: MediaController = mockk(relaxed = true)
    private val radioGenerator: RadioStationGenerator = mockk()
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
            playbackResumer = PlaybackResumer(playbackStateStore, trackDao),
            radioEngines = radioEngines(radioGenerator),
            trackIdentityEvents = trackIdentityEvents,
            playbackSessionBus = PlaybackSessionBus(),
        )
        // The seam mock must read as CONNECTED or ensureController treats it
        // as a zombie from a stopped service and rebuilds a real one.
        every { controller.isConnected } returns true
        repo.controllerDeferred = controller
    }

    private fun track(id: Long) = Track(id = id, title = "t$id", artist = "a", youtubeId = "v$id", isStreamable = true)

    @org.robolectric.annotation.Config(sdk = [33])
    @Test fun `a paused queue shown before the first Play survives live radio without loading music`() = runTest {
        every { connectivity.isConnected() } returns true
        every { controller.deviceInfo } returns androidx.media3.common.DeviceInfo.Builder(
            androidx.media3.common.DeviceInfo.PLAYBACK_TYPE_LOCAL,
        ).build()
        every { controller.mediaItemCount } returns 0
        every { controller.currentMediaItem } returns null
        coEvery { playbackStateStore.getLastPlaybackState() } returns SavedPlaybackState(
            7L, 12_345L, 0, listOf(7L), true, RepeatMode.ONE, PlaybackSource.Playlist(4L, "Saved"),
        )
        coEvery { trackDao.getByIds(any()) } returns listOf(TrackEntity(id = 7L, title = "Song", artist = "Artist"))
        repo.seedGhostFromPersistedSession()
        val before = repo.playerState.value
        assertThat(before.currentTrack?.id).isEqualTo(7L)
        val result = repo.tuneIn(InternetStation("FM", "https://radio.example.org/live")) as StreamRoutingResult.Item
        every { controller.mediaItemCount } returns 1
        every { controller.currentMediaItem } returns result.mediaItem
        every { controller.mediaMetadata } returns result.mediaItem.mediaMetadata
        repo.updateState(controller)
        assertThat(repo.playerState.value.broadcast?.station).isEqualTo("FM")
        repo.stopBroadcast()
        assertThat(repo.playerState.value).isEqualTo(before)
        verify(exactly = 0) { controller.setMediaItems(any<List<MediaItem>>(), any<Int>(), any<Long>()) }
    }

    @org.robolectric.annotation.Config(sdk = [33])
    @Test fun `retuning keeps the original timeline, exact copy and position and Stop restores paused`() = runTest {
        every { connectivity.isConnected() } returns true
        every { controller.deviceInfo } returns androidx.media3.common.DeviceInfo.Builder(
            androidx.media3.common.DeviceInfo.PLAYBACK_TYPE_LOCAL,
        ).build()
        val music = listOf(track(1), track(2), track(1))
        val source = PlaybackSource.Playlist(8L, "Mix")
        val loaded = slot<List<MediaItem>>()
        every { controller.setMediaItems(capture(loaded), any<Int>(), any<Long>()) } returns Unit
        repo.setQueue(music, startIndex = 2, source = source)
        val items = loaded.captured
        every { controller.mediaItemCount } returns items.size
        every { controller.getMediaItemAt(any()) } answers { items[firstArg()] }
        every { controller.currentMediaItemIndex } returns 2
        every { controller.currentMediaItem } returns items[2]
        every { controller.currentPosition } returns 45_678L
        every { controller.repeatMode } returns Player.REPEAT_MODE_ALL
        for (name in listOf("One", "Two")) {
            val station = InternetStation(name, "https://radio.example.org/$name")
            val live = (repo.tuneIn(station) as StreamRoutingResult.Item).mediaItem
            every { controller.currentMediaItem } returns live
            every { controller.mediaItemCount } returns 1
            every { controller.currentMediaItemIndex } returns 0
            every { controller.currentPosition } returns 0L
            every { controller.mediaMetadata } returns live.mediaMetadata
            repo.updateState(controller)
            assertThat(repo.playerState.value.broadcast?.station).isEqualTo(name)
        }
        // Repeat would offer Next on a station, and connect to a dead one for ever
        verify { controller.repeatMode = Player.REPEAT_MODE_OFF }
        io.mockk.clearMocks(controller, answers = false)
        repo.stopBroadcast()
        verify { controller.playWhenReady = false }
        verify { controller.setMediaItems(items, 2, 45_678L) }
        verify { controller.repeatMode = Player.REPEAT_MODE_ALL }
        verify(exactly = 0) { controller.play() }
        verify(exactly = 0) { controller.clearMediaItems() }
        assertThat(repo.currentQueueTracks.map { it.id }).containsExactly(1L, 2L, 1L).inOrder()
        assertThat(repo.playedFrom(1L)).isEqualTo(source)
    }

    /** Tunes in, and has the controller answer as the player would with the station on it. */
    private suspend fun listenTo(name: String) {
        every { controller.deviceInfo } returns androidx.media3.common.DeviceInfo.Builder(
            androidx.media3.common.DeviceInfo.PLAYBACK_TYPE_LOCAL,
        ).build()
        val live = (repo.tuneIn(InternetStation(name, "https://radio.example.org/$name")) as StreamRoutingResult.Item).mediaItem
        every { controller.currentMediaItem } returns live
        every { controller.mediaItemCount } returns 1
        every { controller.getMediaItemAt(any()) } returns live
        every { controller.currentMediaItemIndex } returns 0
        every { controller.currentPosition } returns 0L
        every { controller.mediaMetadata } returns live.mediaMetadata
        repo.updateState(controller)
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(repo.playerState.value.broadcast?.station).isEqualTo(name)
    }

    /** The app's own start is over (its first word from the service lets go of the controller), and an empty player is connected. */
    private fun started(saved: SavedPlaybackState? = null) {
        coEvery { playbackStateStore.getLastPlaybackState() } returns saved
        every { connectivity.isConnected() } returns true
        every { controller.mediaItemCount } returns 0
        every { controller.currentMediaItem } returns null
        shadowOf(Looper.getMainLooper()).idle()
        repo.controllerDeferred = controller
    }

    @org.robolectric.annotation.Config(sdk = [33])
    @Test fun `a station stops and says why when Stash goes Offline`() = runTest {
        val online = MutableStateFlow(true)
        every { streamingPreference.enabled } returns online
        every { streamingPreference.streamOnCellular } returns flowOf(true)
        every { connectivity.meteredChanges() } returns flowOf(false)
        coEvery { streamingPreference.current() } answers { online.value }
        val said = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { repo.userMessages.collect { said += it } }
        started()
        listenTo("Coast")
        verify(exactly = 0) { controller.stop() }

        online.value = false
        shadowOf(Looper.getMainLooper()).idle()

        verify { controller.stop() }
        verify { controller.clearMediaItems() }
        assertThat(repo.currentStation.value).isNull()
        assertThat(said).containsExactly("Live radio stopped. It needs Online mode.")
    }

    @org.robolectric.annotation.Config(sdk = [33])
    @Test fun `a station stops on mobile data when streaming there is off, and only then`() = runTest {
        val metered = MutableStateFlow(false)
        val allowed = MutableStateFlow(true)
        every { streamingPreference.enabled } returns flowOf(true)
        every { streamingPreference.streamOnCellular } returns allowed
        every { connectivity.meteredChanges() } returns metered
        every { connectivity.isCellular() } answers { metered.value }
        val said = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { repo.userMessages.collect { said += it } }
        started()
        listenTo("Coast")

        metered.value = true
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 0) { controller.stop() }

        allowed.value = false
        shadowOf(Looper.getMainLooper()).idle()
        verify { controller.stop() }
        assertThat(said).containsExactly("Live radio stopped. Streaming on mobile data is off in Settings.")
    }

    @org.robolectric.annotation.Config(sdk = [33])
    @Test fun `a song added while a station plays is refused, not lost`() = runTest {
        val said = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { repo.userMessages.collect { said += it } }
        started()
        listenTo("Coast")

        assertThat(repo.addNext(track(9))).isFalse()
        assertThat(repo.addToQueue(track(9))).isFalse()
        assertThat(repo.addToQueue(listOf(track(9), track(10)))).isFalse()

        // Once, however many songs a selection asks for: each is a toast of its own
        assertThat(said).containsExactly("Stop the station first. Live radio has no queue to add to.")
        assertThat(repo.stationPlays).isTrue()
        verify(exactly = 0) { controller.addMediaItem(any()) }
        verify(exactly = 0) { controller.addMediaItem(any<Int>(), any()) }
        verify(exactly = 0) { controller.addMediaItems(any<List<MediaItem>>()) }
        verify(exactly = 0) { controller.addMediaItems(any<Int>(), any<List<MediaItem>>()) }
    }

    @org.robolectric.annotation.Config(sdk = [33])
    @Test fun `Stop sends the shuffled order ahead of the songs it is for`() = runTest {
        started()
        val loaded = slot<List<MediaItem>>()
        every { controller.setMediaItems(capture(loaded), any<Int>(), any<Long>()) } returns Unit
        repo.setQueue(listOf(track(1), track(2), track(3)), startIndex = 1)
        val items = loaded.captured
        every { controller.mediaItemCount } returns items.size
        every { controller.getMediaItemAt(any()) } answers { items[firstArg()] }
        every { controller.currentMediaItemIndex } returns 1
        every { controller.currentMediaItem } returns items[1]
        every { controller.currentPosition } returns 45_678L
        every { controller.shuffleModeEnabled } returns true
        val walk = listOf(2, 0, 1)
        every { controller.currentTimeline } returns mockk<androidx.media3.common.Timeline>(relaxed = true) {
            every { getFirstWindowIndex(true) } returns walk.first()
            every { getNextWindowIndex(any(), Player.REPEAT_MODE_OFF, true) } answers {
                walk.getOrElse(walk.indexOf(firstArg<Int>()) + 1) { androidx.media3.common.C.INDEX_UNSET }
            }
        }
        listenTo("Coast")

        repo.stopBroadcast()

        io.mockk.verifyOrder {
            controller.shuffleModeEnabled = true
            controller.sendCustomCommand(
                match { it.customAction == StashPlaybackService.COMMAND_SET_SHUFFLE_ORDER },
                match {
                    it.getIntArray(StashPlaybackService.EXTRA_SHUFFLE_ORDER)?.toList() == walk &&
                        it.getBoolean(StashPlaybackService.EXTRA_ORDERS_NEXT_QUEUE)
                },
            )
            controller.setMediaItems(items, 1, 45_678L)
        }
    }

    @org.robolectric.annotation.Config(sdk = [33])
    @Test fun `a song deleted while a station plays doesn't come back with the rest of the music`() = runTest {
        started()
        val loaded = slot<List<MediaItem>>()
        every { controller.setMediaItems(capture(loaded), any<Int>(), any<Long>()) } returns Unit
        repo.setQueue(listOf(track(1), track(2), track(3)), startIndex = 1)
        val items = loaded.captured
        every { controller.mediaItemCount } returns items.size
        every { controller.getMediaItemAt(any()) } answers { items[firstArg()] }
        every { controller.currentMediaItemIndex } returns 1
        every { controller.currentMediaItem } returns items[1]
        every { controller.currentPosition } returns 45_678L
        listenTo("Coast")

        repo.evictFromQueue(setOf(2L)) // the one it was on
        repo.stopBroadcast()

        // The one after it is up, from its beginning
        verify { controller.setMediaItems(listOf(items[0], items[2]), 1, 0L) }
        assertThat(repo.currentQueueTracks.map { it.id }).containsExactly(1L, 3L).inOrder()
    }

    @org.robolectric.annotation.Config(sdk = [33])
    @Test fun `a song edited while a station plays comes back under its new name`() = runTest {
        started()
        val loaded = mutableListOf<List<MediaItem>>()
        every { controller.setMediaItems(capture(loaded), any<Int>(), any<Long>()) } returns Unit
        repo.setQueue(listOf(track(1), track(2)), startIndex = 0)
        val items = loaded.last()
        every { controller.mediaItemCount } returns items.size
        every { controller.getMediaItemAt(any()) } answers { items[firstArg()] }
        every { controller.currentMediaItemIndex } returns 0
        every { controller.currentMediaItem } returns items[0]
        listenTo("Coast")

        coEvery { trackDao.getById(2L) } returns TrackEntity(id = 2L, title = "Renamed", artist = "a")
        repo.showEdited(2L, words = true, cover = false)
        repo.stopBroadcast()

        assertThat(loaded.last().map { it.mediaMetadata.title.toString() }).containsExactly("t1", "Renamed").inOrder()
        assertThat(repo.currentQueueTracks.map { it.title }).containsExactly("t1", "Renamed").inOrder()
    }

    @org.robolectric.annotation.Config(sdk = [33])
    @Test fun `when the player closes behind a paused station, the music it stood in front of shows again`() = runTest {
        coEvery { trackDao.getByIds(any()) } returns listOf(TrackEntity(id = 7L, title = "Song", artist = "Artist"))
        started(SavedPlaybackState(7L, 12_345L, 0, listOf(7L), false, RepeatMode.OFF, PlaybackSource.Playlist(4L, "Saved")))
        listenTo("Coast")

        repo.onSessionAliveChanged(false)

        assertThat(repo.playerState.value.broadcast).isNull()
        assertThat(repo.playerState.value.currentTrack?.id).isEqualTo(7L)
        assertThat(repo.playerState.value.isPlaying).isFalse()
        assertThat(repo.currentStation.value).isNull()
    }

    @org.robolectric.annotation.Config(sdk = [33])
    @Test fun `live titles change in place and the station never becomes a library song`() = runTest {
        every { connectivity.isConnected() } returns true
        every { controller.deviceInfo } returns androidx.media3.common.DeviceInfo.Builder(
            androidx.media3.common.DeviceInfo.PLAYBACK_TYPE_LOCAL,
        ).build()
        every { controller.currentMediaItem } returns null
        val station = InternetStation("Jazz FM", "https://radio.example.org/live", "Jazz", hls = true)
        val result = repo.tuneIn(station) as StreamRoutingResult.Item
        val item = result.mediaItem
        verify { controller.setMediaItem(item) }
        assertThat(item.mediaMetadata.title).isNull()
        every { controller.currentMediaItem } returns item
        every { controller.playerError } returns null
        for (title in listOf("A - First", "B - Next")) {
            val meta = MediaMetadata.Builder().setTitle(title).build()
            every { controller.mediaMetadata } returns meta
            repo.playerListener.onMediaMetadataChanged(meta)
            val state = repo.playerState.value
            assertThat(repo.currentStation.value).isEqualTo(station)
            assertThat(state.broadcast?.station).isEqualTo("Jazz FM")
            assertThat(state.broadcast?.nowPlaying).isEqualTo(title)
            assertThat(state.currentTrack).isNull()
            assertThat(state.queue).isEmpty()
        }
        repo.stopBroadcast()
        assertThat(repo.currentStation.value).isNull()
        verify { controller.clearMediaItems() }
    }

    @org.robolectric.annotation.Config(sdk = [33])
    @Test fun `a live stream respects connectivity, mobile data and Download mode before changing the queue`() = runTest {
        val station = InternetStation("FM", "https://radio.example.org/live")
        every { connectivity.isConnected() } returns false
        assertThat(repo.tuneIn(station)).isEqualTo(StreamRoutingResult.NoConnectivity)
        every { connectivity.isConnected() } returns true
        every { connectivity.isCellular() } returns true
        every { streamingPreference.streamOnCellular } returns flowOf(false)
        assertThat(repo.tuneIn(station)).isEqualTo(StreamRoutingResult.CellularRefused)
        coEvery { streamingPreference.current() } returns false
        assertThat(repo.tuneIn(station)).isEqualTo(StreamRoutingResult.DownloadMode)
        verify(exactly = 0) { controller.setMediaItem(any()) }
    }

    @Test fun `startRadio refuses in Download mode, which plays only what is on the phone`() = runTest {
        // A station is songs found online. (From 2026-09-17 to 2026-10-29 it started anyway.)
        coEvery { streamingPreference.current() } returns false

        val started = repo.startRadio(RadioSeed.Artist("My Bloody Valentine", "id"))

        assertThat(started).isEqualTo(RadioStartResult.DownloadMode)
        assertThat(repo.radioSeedLabel.value).isNull()
        coVerify(exactly = 0) { radioGenerator.start(any()) }
        verify(exactly = 0) { controller.setMediaItems(any<List<MediaItem>>(), any<Int>(), any<Long>()) }
    }

    @Test fun `startRadio returns PlayerNotReady when the controller cannot connect`() = runTest {
        coEvery { streamingPreference.current() } returns true
        // Fresh repo with NO injected controller and a context whose bindService
        // fails: ensureController()'s real build path yields null.
        val deadContext = object : android.content.ContextWrapper(
            ApplicationProvider.getApplicationContext(),
        ) {
            override fun bindService(
                service: android.content.Intent,
                conn: android.content.ServiceConnection,
                flags: Int,
            ): Boolean = false
        }
        val coldRepo = PlayerRepositoryImpl(
            context = deadContext,
            playbackStateStore = playbackStateStore,
            musicRepository = musicRepository,
            streamingPreference = streamingPreference,
            streamResolver = streamResolver,
            streamUrlCache = streamUrlCache,
            connectivity = connectivity,
            trackDao = trackDao,
            playbackResumer = PlaybackResumer(playbackStateStore, trackDao),
            radioEngines = radioEngines(radioGenerator),
            trackIdentityEvents = trackIdentityEvents,
            playbackSessionBus = PlaybackSessionBus(),
        )

        val started = coldRepo.startRadio(RadioSeed.Song("t", "a"))

        assertThat(started).isEqualTo(RadioStartResult.PlayerNotReady)
        coVerify(exactly = 0) { radioGenerator.start(any()) }
    }

    @Test fun `startRadio sets queue, plays, arms, and exposes the seed label`() = runTest {
        coEvery { streamingPreference.current() } returns true
        val session = mockk<RadioSession>(relaxed = true)
        coEvery { radioGenerator.start(any()) } returns (session to listOf(track(1), track(2)))
        val items = slot<List<MediaItem>>()
        every { controller.setMediaItems(capture(items), any<Int>(), any<Long>()) } returns Unit

        val started = repo.startRadio(RadioSeed.Artist("My Bloody Valentine", "id"))

        assertThat(started).isEqualTo(RadioStartResult.Started)
        verify { controller.setMediaItems(any<List<MediaItem>>(), 0, 0L) }
        verify { controller.play() }
        assertThat(repo.radioSeedLabel.value).isEqualTo("My Bloody Valentine")
        // Streaming radio tracks have no filePath — every MediaItem MUST carry a
        // stash-resolve:// placeholder URI, else Media3's DefaultMediaSourceFactory
        // NPEs on the missing localConfiguration and nothing plays (regression guard).
        assertThat(items.captured).hasSize(2)
        items.captured.forEach { item ->
            assertThat(item.localConfiguration?.uri?.scheme).isEqualTo("stash-resolve")
        }
    }

    @Test fun `startRadio returns NoStation when the seed yields an empty batch`() = runTest {
        coEvery { streamingPreference.current() } returns true
        val session = mockk<RadioSession>(relaxed = true)
        coEvery { radioGenerator.start(any()) } returns (session to emptyList())

        assertThat(repo.startRadio(RadioSeed.Song("t", "a"))).isEqualTo(RadioStartResult.NoStation)
        assertThat(repo.radioSeedLabel.value).isNull()
    }

    @Test fun `setQueue disarms the station`() = runTest {
        coEvery { streamingPreference.current() } returns true
        val session = mockk<RadioSession>(relaxed = true)
        coEvery { radioGenerator.start(any()) } returns (session to listOf(track(1)))
        repo.startRadio(RadioSeed.Artist("MBV", "id"))
        assertThat(repo.radioSeedLabel.value).isEqualTo("MBV")

        repo.setQueue(listOf(track(9)))

        assertThat(repo.radioSeedLabel.value).isNull()
    }

    @Test fun `a single-track play disarms the station`() = runTest {
        coEvery { streamingPreference.current() } returns true
        val session = mockk<RadioSession>(relaxed = true)
        coEvery { radioGenerator.start(any()) } returns (session to listOf(track(1)))
        repo.startRadio(RadioSeed.Artist("MBV", "id"))
        coEvery { trackDao.getById(9L) } returns null
        repo.filePathExistsOnDisk = { true }
        every { controller.mediaItemCount } returns 1

        repo.playTrack(track(9).copy(filePath = "/music/t9.flac", isDownloaded = true))
        repo.growRadio()

        assertThat(repo.radioSeedLabel.value).isNull()
        coVerify(exactly = 0) { radioGenerator.nextBatch(any()) }
    }

    @Test fun `startRadio(keepCurrent) splices around the playing track without restarting it`() = runTest {
        // Now Playing "Start radio": keepCurrent=true means the seed IS the playing
        // track. startRadio must NOT setMediaItems/prepare/play (that restarts it) —
        // it keeps the current item playing and splices discoveries around it. The
        // seed is matched by normalized title|artist (NOT videoId), because the
        // playing item and the freshly-resolved seed track may have different ids.
        coEvery { streamingPreference.current() } returns true
        val session = mockk<RadioSession>(relaxed = true)
        // firstBatch has the seed (title/artist match) + one discovery. Give the
        // seed track a DIFFERENT videoId than any id-based guess to prove matching
        // is by title/artist, not id.
        val seedTrack = Track(id = 1L, title = "Pancake", artist = "The Swirlies",
            youtubeId = "freshlySearchedId", isStreamable = true)
        val discovery = Track(id = 2L, title = "Bell", artist = "Slowdive",
            youtubeId = "v2", isStreamable = true)
        coEvery { radioGenerator.start(any()) } returns (session to listOf(seedTrack, discovery))
        // Current item has NO youtube-id extras at all (Spotify-synced case).
        every { controller.currentMediaItem } returns MediaItem.Builder().setMediaId("999").build()
        every { controller.mediaItemCount } returns 3
        every { controller.currentMediaItemIndex } returns 1
        val appended = slot<List<MediaItem>>()
        every { controller.addMediaItems(capture(appended)) } returns Unit

        val started = repo.startRadio(
            RadioSeed.Song("Pancake", "The Swirlies", "v1"), keepCurrent = true,
        )

        assertThat(started).isEqualTo(RadioStartResult.Started)
        // Spliced: removed items after (2..3) and before (0..1) the current one.
        verify { controller.removeMediaItems(2, 3) }
        verify { controller.removeMediaItems(0, 1) }
        // Appended ONLY the discoveries (seed dropped — it's already playing).
        assertThat(appended.captured).hasSize(1)
        // Did NOT tear down / restart the seed track.
        verify(exactly = 0) { controller.setMediaItems(any<List<MediaItem>>(), any<Int>(), any<Long>()) }
        verify(exactly = 0) { controller.play() }
    }

    @Test fun `growRadio appends the next batch while a station is active`() = runTest {
        coEvery { streamingPreference.current() } returns true
        val session = mockk<RadioSession>(relaxed = true)
        coEvery { radioGenerator.start(any()) } returns (session to listOf(track(1)))
        coEvery { radioGenerator.nextBatch(session) } returns listOf(track(2), track(3))
        repo.startRadio(RadioSeed.Artist("MBV", "id"))
        every { controller.mediaItemCount } returns 1 // the station's first song, loaded by startRadio
        every { controller.getMediaItemAt(0) } returns MediaItem.Builder().setMediaId("1").build()

        repo.growRadio()

        coVerify { radioGenerator.nextBatch(session) }
        verify { controller.addMediaItems(any<List<MediaItem>>()) }
    }

    @Test fun `growRadio stops the station when Download mode comes on`() = runTest {
        coEvery { streamingPreference.current() } returns true
        val session = mockk<RadioSession>(relaxed = true)
        coEvery { radioGenerator.start(any()) } returns (session to listOf(track(1)))
        coEvery { radioGenerator.nextBatch(session) } returns listOf(track(2))
        repo.startRadio(RadioSeed.Artist("MBV", "id"))
        every { controller.mediaItemCount } returns 1 // the station's first song, loaded by startRadio
        coEvery { streamingPreference.current() } returns false

        repo.growRadio()

        assertThat(repo.radioSeedLabel.value).isNull()
        verify(exactly = 0) { controller.addMediaItems(any<List<MediaItem>>()) }
    }

    @Test fun `growRadio is a no-op when no station is active`() = runTest {
        repo.growRadio()

        coVerify(exactly = 0) { radioGenerator.nextBatch(any()) }
        verify(exactly = 0) { controller.addMediaItems(any<List<MediaItem>>()) }
    }

    /** A radio / artist-page / YouTube-album track: queued under a hash of its video id, no row. */
    private fun synthetic(videoId: String) = Track(
        id = videoId.hashCode().toLong(), title = "t-$videoId", artist = "a", youtubeId = videoId, isStreamable = true,
    )

    @Test fun `startRadio queues the station under library ids so it resumes after a restart`() = runTest {
        // The saved queue is a list of ids and the cold-start resume drops every id with no
        // `tracks` row: a station queued under its video-id hashes came back as nothing.
        coEvery { streamingPreference.current() } returns true
        val session = mockk<RadioSession>(relaxed = true)
        coEvery { radioGenerator.start(any()) } returns (session to listOf(synthetic("vA"), synthetic("vB")))
        coEvery { musicRepository.ensureTrackPersisted(match { it.youtubeId == "vA" }) } returns 101L
        coEvery { musicRepository.ensureTrackPersisted(match { it.youtubeId == "vB" }) } returns 102L
        val items = slot<List<MediaItem>>()
        every { controller.setMediaItems(capture(items), any<Int>(), any<Long>()) } returns Unit

        repo.startRadio(RadioSeed.Artist("MBV", "id"))

        assertThat(items.captured.map { it.mediaId }).containsExactly("101", "102").inOrder()
        assertThat(repo.currentQueueTracks.map { it.id }).containsExactly(101L, 102L).inOrder()
    }

    @Test fun `growRadio appends the batch under library ids`() = runTest {
        coEvery { streamingPreference.current() } returns true
        val session = mockk<RadioSession>(relaxed = true)
        coEvery { radioGenerator.start(any()) } returns (session to listOf(track(1)))
        coEvery { radioGenerator.nextBatch(session) } returns listOf(synthetic("vC"))
        coEvery { musicRepository.ensureTrackPersisted(match { it.youtubeId == "vC" }) } returns 103L
        repo.startRadio(RadioSeed.Artist("MBV", "id"))
        every { controller.mediaItemCount } returns 1 // the station's first song, loaded by startRadio
        every { controller.getMediaItemAt(0) } returns MediaItem.Builder().setMediaId("1").build()
        val appended = slot<List<MediaItem>>()
        every { controller.addMediaItems(capture(appended)) } returns Unit

        repo.growRadio()

        assertThat(appended.captured.map { it.mediaId }).containsExactly("103")
        assertThat(repo.currentQueueTracks.map { it.id }).containsExactly(1L, 103L).inOrder()
        // A real library id is never re-persisted.
        coVerify(exactly = 0) { musicRepository.ensureTrackPersisted(match { it.id == 1L }) }
    }

    @Test fun `a station still starts when saving a track fails, under its transient id`() = runTest {
        coEvery { streamingPreference.current() } returns true
        val session = mockk<RadioSession>(relaxed = true)
        val t = synthetic("vD")
        coEvery { radioGenerator.start(any()) } returns (session to listOf(t))
        coEvery { musicRepository.ensureTrackPersisted(any()) } throws IllegalStateException("db")
        val items = slot<List<MediaItem>>()
        every { controller.setMediaItems(capture(items), any<Int>(), any<Long>()) } returns Unit

        assertThat(repo.startRadio(RadioSeed.Artist("MBV", "id"))).isEqualTo(RadioStartResult.Started)
        assertThat(items.captured.map { it.mediaId }).containsExactly(t.id.toString())
    }

    @Test fun `setQueue persists synthetic ids and leaves library ids alone`() = runTest {
        // An artist page's or a YouTube album's songs reach setQueue under video-id hashes.
        coEvery { musicRepository.ensureTrackPersisted(match { it.youtubeId == "vE" }) } returns 105L
        val items = slot<List<MediaItem>>()
        every { controller.setMediaItems(capture(items), any<Int>(), any<Long>()) } returns Unit

        repo.setQueue(listOf(track(7), synthetic("vE")), startIndex = 1)

        assertThat(items.captured.map { it.mediaId }).containsExactly("7", "105").inOrder()
        coVerify(exactly = 1) { musicRepository.ensureTrackPersisted(any()) }
    }

    // -- A radio button: the sheet, or with "Start radio right away" on, the station at once -------------------------

    /**
     * The player as the app builds it for a radio button: the sheet's holder and the saved switch. Its own start-up
     * work runs first, on relaxed stores (as PlayerRepositoryAutoplayRadioTest's does), with the service up so the
     * controller stays.
     */
    private fun pressablePlayer(startsAtOnce: Boolean, sheet: RadioSheet): PlayerRepositoryImpl = PlayerRepositoryImpl(
        context = ApplicationProvider.getApplicationContext(),
        playbackStateStore = playbackStateStore,
        musicRepository = mockk(relaxed = true) { every { trackDeletions } returns MutableSharedFlow() },
        streamingPreference = streamingPreference,
        streamResolver = mockk(relaxed = true),
        streamUrlCache = mockk<StreamUrlCache>(relaxUnitFun = true).also { every { it.get(any()) } returns null },
        connectivity = connectivity,
        trackDao = trackDao,
        playbackResumer = PlaybackResumer(playbackStateStore, trackDao),
        radioEngines = radioEngines(radioGenerator),
        trackIdentityEvents = trackIdentityEvents,
        playbackSessionBus = PlaybackSessionBus().apply { onServiceCreated() },
        radioSheet = sheet,
        radioStartPreference = object : RadioStartPreference {
            override val atOnce = flowOf(startsAtOnce)
            override suspend fun setAtOnce(on: Boolean) = Unit
        },
    ).also {
        it.controllerDeferred = controller
        runMain()
        it.controllerDeferred = controller
    }

    /** The player's coroutines run on the main looper: this runs what a press queued there (no clock, no thread). */
    private fun runMain() = shadowOf(Looper.getMainLooper()).idle()

    private val pressed = RadioPick.Song("Alison", "Slowdive", ytVideoId = "v1")

    @Test fun `a radio button opens the sheet when Start radio right away is off`() = runTest {
        val sheet = RadioSheet()
        val player = pressablePlayer(startsAtOnce = false, sheet = sheet)

        player.requestRadio(pressed, keepCurrent = true)
        runMain()

        assertThat(sheet.request.value).isEqualTo(RadioSheetRequest(pressed, keepCurrent = true))
        coVerify(exactly = 0) { radioGenerator.start(any()) }
    }

    @Test fun `with Start radio right away on, a radio button starts the station at once and opens no sheet`() = runTest {
        val sheet = RadioSheet()
        val player = pressablePlayer(startsAtOnce = true, sheet = sheet)
        coEvery { radioGenerator.start(any()) } returns (mockk<RadioSession>(relaxed = true) to listOf(track(1), track(2)))

        player.requestRadio(pressed, keepCurrent = false)
        runMain()

        coVerify(exactly = 1) { radioGenerator.start(RadioSeed.Song("Alison", "Slowdive", "v1")) }
        verify { controller.setMediaItems(any<List<MediaItem>>(), 0, 0L) }
        assertThat(player.radioSeedLabel.value).isEqualTo("Alison")
        assertThat(sheet.request.value).isNull()
        assertThat(player.radioStarting.value).isFalse()
    }

    @Test fun `a station that didn't start is told in a toast, in the sheet's own words`() = runTest {
        val player = pressablePlayer(startsAtOnce = true, sheet = RadioSheet())
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val messages = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { player.userMessages.collect { messages += it } }

        coEvery { streamingPreference.current() } returns false // Download mode plays only what is on the phone
        player.requestRadio(pressed, keepCurrent = false)
        runMain()
        coEvery { streamingPreference.current() } returns true
        coEvery { radioGenerator.start(any()) } returns (mockk<RadioSession>(relaxed = true) to emptyList())
        player.requestRadio(pressed, keepCurrent = false)
        runMain()

        assertThat(messages).containsExactly(
            context.getString(R.string.radio_failed_download_mode),
            context.getString(R.string.radio_failed_no_station),
        ).inOrder()
    }

    @Test fun `with Start radio right away on, a playlist still opens the sheet`() = runTest {
        val sheet = RadioSheet()
        val player = pressablePlayer(startsAtOnce = true, sheet = sheet)
        val playlist = RadioPick.Playlist(3L, "Shoegaze")

        player.requestRadio(playlist, keepCurrent = false)
        runMain()

        assertThat(sheet.request.value).isEqualTo(RadioSheetRequest(playlist))
        coVerify(exactly = 0) { radioGenerator.start(any()) }
    }

    @Test fun `presses while the station is built do nothing, and it shows as starting`() = runTest {
        val sheet = RadioSheet()
        val player = pressablePlayer(startsAtOnce = true, sheet = sheet)
        val built = CompletableDeferred<Pair<RadioSession, List<Track>>>()
        coEvery { radioGenerator.start(any()) } coAnswers { built.await() }

        player.requestRadio(pressed, keepCurrent = false)
        runMain()
        assertThat(player.radioStarting.value).isTrue()
        player.requestRadio(RadioPick.Artist("Slowdive"), keepCurrent = false)
        runMain()
        built.complete(mockk<RadioSession>(relaxed = true) to listOf(track(1)))
        runMain()

        coVerify(exactly = 1) { radioGenerator.start(any()) }
        assertThat(sheet.request.value).isNull()
        assertThat(player.radioStarting.value).isFalse()
    }

    @Test fun `the sheet opens by itself whatever the switch says`() = runTest {
        val sheet = RadioSheet()
        val player = pressablePlayer(startsAtOnce = true, sheet = sheet)

        player.openRadioSheet(pressed, keepCurrent = true)

        assertThat(sheet.request.value).isEqualTo(RadioSheetRequest(pressed, keepCurrent = true))
        coVerify(exactly = 0) { radioGenerator.start(any()) }
    }
}
