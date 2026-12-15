package com.stash.core.media

import androidx.media3.common.MediaItem
import android.os.Looper
import androidx.media3.session.MediaController
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.RadioStartPreference
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.radio.RadioSeed
import com.stash.core.data.radio.RadioSession
import com.stash.core.data.radio.RadioStationGenerator
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.TrackIdentityEvents
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.media.streaming.StreamSourceRegistry
import com.stash.core.media.streaming.StreamUrlCache
import com.stash.core.media.radio.RadioPick
import com.stash.core.media.radio.RadioSheet
import com.stash.core.media.radio.RadioSheetRequest
import com.stash.core.model.RadioStartResult
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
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
