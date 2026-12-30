package com.stash.core.media

import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.session.MediaController
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.prefs.AutoplayRadioPreference
import com.stash.core.data.radio.RadioSession
import com.stash.core.data.radio.RadioStationGenerator
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.TrackIdentityEvents
import com.stash.core.media.diagnostics.PlaybackDiagnosticsLog
import com.stash.core.media.listen.ListenTogetherController
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_STREAM_ORIGIN
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_ID
import com.stash.core.media.streaming.StreamUrlCache
import com.stash.core.model.PlaybackSource
import com.stash.core.model.RepeatMode
import com.stash.core.model.Track
import com.google.common.truth.Truth.assertThat
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class PlayerRepositoryListenTogetherTest {
    private val playbackStateStore: PlaybackStateStore = mockk(relaxed = true)
    private val musicRepository: MusicRepository = mockk { every { trackDeletions } returns MutableSharedFlow() }
    private val streamUrlCache: StreamUrlCache = mockk<StreamUrlCache>(relaxUnitFun = true).also { every { it.get(any()) } returns null }
    private val controller: MediaController = mockk(relaxed = true) { every { isConnected } returns true }
    private val playbackResumer: PlaybackResumer = mockk(relaxed = true)
    private val radioGenerator: RadioStationGenerator = mockk { coEvery { start(any()) } returns (mockk<RadioSession>() to emptyList()) }
    private val trackIdentityEvents: TrackIdentityEvents = mockk { every { changes } returns MutableSharedFlow() }
    private val together = ListenTogetherController(ApplicationProvider.getApplicationContext())
    private val log = PlaybackDiagnosticsLog()

    private val autoplayOn = object : AutoplayRadioPreference {
        override val enabled = flowOf(true)
        override suspend fun setEnabled(value: Boolean) = Unit
    }

    private fun item(id: Long): MediaItem = MediaItem.Builder()
        .setMediaId(id.toString())
        .setUri("https://example.test/$id")
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle("T$id").setArtist("A")
                .setExtras(Bundle().apply { putLong(EXTRA_TRACK_ID, id) }).build(),
        )
        .build()

    private fun build(
        autoplay: AutoplayRadioPreference = AutoplayRadioPreference.Off,
        connectivity: com.stash.core.media.streaming.ConnectivityMonitor = mockk(relaxed = true),
        streamOnCellular: Boolean = true,
    ): PlayerRepositoryImpl {
        val repo = PlayerRepositoryImpl(
            context = ApplicationProvider.getApplicationContext(),
            playbackStateStore = playbackStateStore,
            musicRepository = musicRepository,
            streamingPreference = mockk<com.stash.core.data.prefs.StreamingPreference>(relaxed = true) {
                coEvery { current() } returns true
                every { this@mockk.streamOnCellular } returns flowOf(streamOnCellular)
            },
            streamResolver = mockk(),
            streamUrlCache = streamUrlCache,
            connectivity = connectivity,
            trackDao = mockk(relaxed = true),
            playbackResumer = playbackResumer,
            radioEngines = radioEngines(radioGenerator),
            trackIdentityEvents = trackIdentityEvents,
            playbackSessionBus = PlaybackSessionBus(),
            autoplayRadioPreference = autoplay,
            listenTogether = together,
            diagnosticsLog = log,
        )
        repo.controllerDeferred = controller
        shadowOf(Looper.getMainLooper()).idle()
        // The session-bus collector's initial "not alive" releases the seam; re-seat it (see PlayerRepositoryIdleResumeTest).
        repo.controllerDeferred = controller
        clearMocks(playbackStateStore, playbackResumer, answers = false)
        return repo
    }

    /** The one-song player a session leaves behind, playing. */
    private fun sessionPlayer() {
        every { controller.mediaItemCount } returns 1
        every { controller.getMediaItemAt(0) } returns item(99)
        every { controller.currentMediaItem } returns item(99)
        every { controller.currentMediaItemIndex } returns 0
        every { controller.isPlaying } returns true
    }

    @Test fun `outside a session a refresh saves the queue, which is what the gate must stop`() {
        val repo = build()
        sessionPlayer()
        repo.updateState(controller)
        shadowOf(Looper.getMainLooper()).idle()
        coVerify { playbackStateStore.saveQueue(listOf(99L), any(), any(), any()) }
    }

    @Test fun `during a session the one-song player is never saved over the user's queue`() {
        val repo = build()
        sessionPlayer()
        together.setActive(true)
        repo.updateState(controller)
        shadowOf(Looper.getMainLooper()).idle()
        coVerify(exactly = 0) { playbackStateStore.saveQueue(any(), any(), any(), any()) }
        coVerify(exactly = 0) { playbackStateStore.savePosition(any(), any(), any()) }
    }

    @Test fun `during a session autoplay radio stays out of it`() {
        val repo = build(autoplay = autoplayOn)
        together.setActive(true)
        sessionPlayer()
        repo.updateState(controller)
        shadowOf(Looper.getMainLooper()).idle()
        coVerify(exactly = 0) { radioGenerator.start(any()) }
    }

    @Test fun `without a session the same last song would have started autoplay radio`() {
        val repo = build(autoplay = autoplayOn)
        sessionPlayer()
        repo.updateState(controller)
        shadowOf(Looper.getMainLooper()).idle()
        coVerify(exactly = 1) { radioGenerator.start(any()) }
    }

    @Test fun `on mobile data with Stream on cellular off autoplay radio builds no station`() {
        val cellular = mockk<com.stash.core.media.streaming.ConnectivityMonitor>(relaxed = true) { every { isCellular() } returns true }
        val repo = build(autoplay = autoplayOn, connectivity = cellular, streamOnCellular = false)
        sessionPlayer()
        repo.updateState(controller)
        shadowOf(Looper.getMainLooper()).idle()
        coVerify(exactly = 0) { radioGenerator.start(any()) }
    }

    @Test fun `on mobile data with Stream on cellular on autoplay radio still starts`() {
        val cellular = mockk<com.stash.core.media.streaming.ConnectivityMonitor>(relaxed = true) { every { isCellular() } returns true }
        val repo = build(autoplay = autoplayOn, connectivity = cellular, streamOnCellular = true)
        sessionPlayer()
        repo.updateState(controller)
        shadowOf(Looper.getMainLooper()).idle()
        coVerify(exactly = 1) { radioGenerator.start(any()) }
    }

    // ── Whose queue is playing: what Stash adds to its own by itself must not reach a friend's session (phones, 2026-12-27) ──

    private val artist = PlaybackSource.Artist("Radiohead")

    private suspend fun PlayerRepositoryImpl.playArtist() =
        setQueue(listOf(Track(id = 1, title = "15 Step", artist = "Radiohead", youtubeId = "fifteen", isStreamable = true)), 0, artist)

    private fun enterRoom(isHost: Boolean) {
        together.publish(
            ListenTogetherState.InRoom(
                code = "R2YHWS55", url = "https://stashfm.app/l/R2YHWS55", myId = "me", isHost = isHost,
                hostId = if (isHost) "me" else "maya", members = emptyList(), suggestions = emptyList(),
            ),
        )
        together.setActive(true)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `in someone else's session, the queue this phone started isn't the one playing`() = runTest {
        val repo = build()
        repo.playArtist()
        assertThat(repo.queueReplaced(artist)).isFalse()
        enterRoom(isHost = false)
        assertThat(repo.queueReplaced(artist)).isTrue()
        // Handed the room later: it is still the queue Maya's session has, not the artist's.
        enterRoom(isHost = true)
        assertThat(repo.queueReplaced(artist)).isTrue()
    }

    @Test fun `joining someone's session is enough, before the room has let this phone in`() = runTest {
        val repo = build()
        repo.playArtist()
        together.publish(ListenTogetherState.Connecting(hosting = false))
        together.setActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(repo.queueReplaced(artist)).isTrue() // an add now would wait and go in with the welcome
    }

    @Test fun `a guest who plays an artist, which the session refuses, starts no queue to add to`() = runTest {
        val repo = build()
        enterRoom(isHost = false)
        repo.playArtist()
        assertThat(repo.queueReplaced(artist)).isTrue()
    }

    @Test fun `a session of one's own goes on with the queue it was started from, and with what the host plays in it`() = runTest {
        val repo = build()
        repo.playArtist()
        enterRoom(isHost = true)
        assertThat(repo.queueReplaced(artist)).isFalse()
        val other = PlaybackSource.Artist("Aphex Twin")
        repo.setQueue(listOf(Track(id = 2, title = "Xtal", artist = "Aphex Twin", youtubeId = "xtal", isStreamable = true)), 0, other)
        assertThat(repo.queueReplaced(other)).isFalse()
        assertThat(repo.queueReplaced(artist)).isTrue() // and an earlier artist's albums stay out of it, as anywhere
    }

    @Test fun `in someone else's session nothing says it plays from this phone's own mix`() = runTest {
        val repo = build()
        repo.playArtist()
        sessionPlayer()
        repo.updateState(controller)
        assertThat(repo.playerState.value.source).isEqualTo(artist)
        enterRoom(isHost = false)
        // At once, not with the room's first song: whoever asks in between would add to the room.
        assertThat(repo.playerState.value.source).isEqualTo(PlaybackSource.Unknown)
        repo.updateState(controller)
        assertThat(repo.playerState.value.source).isEqualTo(PlaybackSource.Unknown)
    }

    @Test fun `after the session the phone's own queue is back, and is the artist's again`() = runTest {
        val repo = build()
        coEvery { playbackResumer.buildResumePlan() } returns PlaybackResumer.ResumePlan(
            tracks = listOf(TrackEntity(id = 1, title = "15 Step", artist = "Radiohead")),
            startIndex = 0, positionMs = 0L, isShuffled = false, repeatMode = RepeatMode.OFF, source = artist,
        )
        every { controller.mediaItemCount } returns 0
        repo.playArtist()
        enterRoom(isHost = false)
        together.setActive(false)
        together.publish(ListenTogetherState.Idle)
        val deadline = System.currentTimeMillis() + 5_000
        while (together.restorePending && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertThat(repo.queueReplaced(artist)).isFalse()
    }

    @Test fun `during a session next-track prefetch does nothing`() = runTest {
        val repo = build()
        together.setActive(true)
        repo.prefetchNextTrack()
        verify(exactly = 0) { controller.nextMediaItemIndex }
    }

    @Test fun `when a session ends the saved queue comes back paused and unprepared`() {
        val plan = PlaybackResumer.ResumePlan(
            tracks = listOf(TrackEntity(id = 1, title = "15 Step", artist = "Radiohead"), TrackEntity(id = 2, title = "Reckoner", artist = "Radiohead")),
            startIndex = 1, positionMs = 44_000L, isShuffled = false, repeatMode = RepeatMode.OFF, source = PlaybackSource.Unknown,
        )
        build()
        coEvery { playbackResumer.buildResumePlan() } returns plan
        every { controller.mediaItemCount } returns 0
        together.setActive(true)
        together.setActive(false)
        // setQueueInternal builds the items on Dispatchers.IO, so one idle() returns before setMediaItems.
        val deadline = System.currentTimeMillis() + 5_000
        while (together.restorePending && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        verify { controller.setMediaItems(any<List<MediaItem>>(), 1, 44_000L) }
        verify(exactly = 0) { controller.prepare() }
        verify(exactly = 0) { controller.play() }
        assertThat(together.restorePending).isFalse()
    }

    @Test fun `between the end of a session and the restore, the session's song is never saved`() {
        val repo = build()
        coEvery { playbackResumer.buildResumePlan() } returns null
        sessionPlayer()
        together.setActive(true)
        together.setActive(false) // the restore is queued on the main looper, not run yet
        assertThat(together.restorePending).isTrue()
        repo.updateState(controller)
        shadowOf(Looper.getMainLooper()).idle()
        coVerify(exactly = 0) { playbackStateStore.saveQueue(any(), any(), any(), any()) }
        coVerify(exactly = 0) { playbackStateStore.savePosition(any(), any(), any()) }
        assertThat(together.restorePending).isFalse() // cleared even when nothing was saved to put back
        repo.updateState(controller)
        shadowOf(Looper.getMainLooper()).idle()
        coVerify { playbackStateStore.saveQueue(listOf(99L), any(), any(), any()) }
    }

    @Test fun `during a session the host's Next and Previous reach the session, even on a one-song player`() = runTest {
        val repo = build()
        sessionPlayer()
        every { controller.hasNextMediaItem() } returns false
        every { controller.hasPreviousMediaItem() } returns false
        together.setActive(true)
        repo.skipNext()
        repo.skipPrevious()
        // ListenTogetherPlayer turns these into onNext/onPrevious for the room (Task 17).
        verify(exactly = 1) { controller.seekToNext() }
        verify(exactly = 1) { controller.seekToPrevious() }
        verify(exactly = 0) { controller.seekToNextMediaItem() }
    }

    private val plan = PlaybackResumer.ResumePlan(
        tracks = listOf(TrackEntity(id = 1, title = "15 Step", artist = "Radiohead"), TrackEntity(id = 2, title = "Reckoner", artist = "Radiohead")),
        startIndex = 1, positionMs = 44_000L, isShuffled = false, repeatMode = RepeatMode.OFF, source = PlaybackSource.Unknown,
    )

    /** Ends a session and waits out the restore (setQueueInternal builds its items on Dispatchers.IO). */
    private fun endSessionAndRestore() {
        together.setActive(true)
        together.setActive(false)
        val deadline = System.currentTimeMillis() + 5_000
        while (together.restorePending && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `a paused restore is never prepared or played, even by the defensive prepare on a transition`() {
        val repo = build()
        coEvery { playbackResumer.buildResumePlan() } returns plan
        every { controller.mediaItemCount } returns 0
        var playWhenReady = true // what the session left behind
        every { controller.playWhenReady } answers { playWhenReady }
        every { controller.playWhenReady = any() } answers { playWhenReady = firstArg() }
        endSessionAndRestore()
        verifyOrder {
            controller.playWhenReady = false
            controller.setMediaItems(any<List<MediaItem>>(), 1, 44_000L)
        }
        // setMediaItems on an IDLE player fires a PLAYLIST_CHANGED transition.
        every { controller.playbackState } returns Player.STATE_IDLE
        every { controller.currentMediaItem } returns item(2)
        repo.playerListener.onMediaItemTransition(item(2), Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
        verify(exactly = 0) { controller.prepare() }
        verify(exactly = 0) { controller.play() }
        verify(exactly = 0) { controller.nextMediaItemIndex } // and no prefetch resolved the next song
    }

    @Test fun `a restore that throws does not stop the next session's restore`() {
        build()
        coEvery { playbackResumer.buildResumePlan() } throws IllegalStateException("db gone") andThen plan
        every { controller.mediaItemCount } returns 0
        endSessionAndRestore()
        assertThat(together.restorePending).isFalse()
        endSessionAndRestore()
        verify { controller.setMediaItems(any<List<MediaItem>>(), 1, 44_000L) }
    }

    @Test fun `a restore still building when a new session starts leaves the new session alone`() {
        build()
        val gate = CompletableDeferred<PlaybackResumer.ResumePlan?>()
        coEvery { playbackResumer.buildResumePlan() } coAnswers { gate.await() }
        together.setActive(true)
        together.setActive(false)
        shadowOf(Looper.getMainLooper()).idle() // the restore is now waiting on the plan
        together.setActive(true) // a new session starts
        gate.complete(plan)
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 0) { controller.setMediaItems(any<List<MediaItem>>(), any<Int>(), any<Long>()) }
        verify(exactly = 0) { controller.shuffleModeEnabled = any() }
        assertThat(together.restorePending).isFalse() // not stuck: `active` guards the saves now
        assertThat(together.active.value).isTrue()
    }

    @Test fun `during a session a playback error does not auto-skip or retry`() {
        val repo = build()
        sessionPlayer()
        val error = PlaybackException("boom", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        together.setActive(true)
        repo.playerListener.onPlayerError(error)
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 0) { controller.prepare() }
        verify(exactly = 0) { controller.seekToNextMediaItem() }
        // Once the session is gone (quiet end, no restore) the same error is retried.
        together.setActive(false, restore = false)
        repo.playerListener.onPlayerError(error)
        shadowOf(Looper.getMainLooper()).idle()
        verify(atLeast = 1) { controller.prepare() }
    }

    // ── The diagnostics bundle's "Recent playback errors": every onPlayerError, with the branch taken ──

    @Test fun `a streaming error is recorded for the diagnostics bundle, without its title or url`() {
        val repo = build()
        val url = "https://rr3---sn-4g5e6nsz.googlevideo.com/videoplayback?ip=203.0.113.7&sig=SECRET"
        every { controller.currentMediaItem } returns MediaItem.Builder()
            .setMediaId("42")
            .setUri(url)
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle("Secret Song").setArtist("Some Artist")
                    .setExtras(
                        Bundle().apply {
                            putLong(EXTRA_TRACK_ID, 42L)
                            putString(EXTRA_STREAM_ORIGIN, "youtube")
                        },
                    ).build(),
            )
            .build()
        // What ExoPlayer raises for a 403: the cause carries the full URL in its DataSpec.
        val forbidden = HttpDataSource.InvalidResponseCodeException(
            403, "Forbidden", null, emptyMap(), DataSpec(Uri.parse(url)), ByteArray(0),
        )

        repo.playerListener.onPlayerError(
            PlaybackException("Source error", forbidden, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS),
        )

        val e = log.recentErrors().single()
        assertThat(e.trackId).isEqualTo(42L)
        assertThat(e.code).isEqualTo("ERROR_CODE_IO_BAD_HTTP_STATUS")
        assertThat(e.httpStatus).isEqualTo(403)
        assertThat(e.branch).isEqualTo("STREAMING_CASCADE → RetrySameItem")
        assertThat(e.origin).isEqualTo("youtube")
        assertThat(e.scheme).isEqualTo("https")
        assertThat(e.toString()).doesNotContain("Secret Song")
        assertThat(e.toString()).doesNotContain("googlevideo")
    }

    @Test fun `during a session a playback error is still recorded, as left to the session`() {
        val repo = build()
        sessionPlayer()
        together.setActive(true)

        repo.playerListener.onPlayerError(
            PlaybackException("boom", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED),
        )

        val e = log.recentErrors().single()
        assertThat(e.trackId).isEqualTo(99L)
        assertThat(e.branch).isEqualTo("LISTEN_TOGETHER (left to the session)")
    }

    @Test fun `during a session the radio grower adds nothing`() = runTest {
        val repo = build()
        val station = listOf(plan.tracks[0].toDomain())
        coEvery { radioGenerator.start(any()) } returns (mockk<RadioSession>() to station)
        coEvery { radioGenerator.nextBatch(any()) } returns station
        repo.startRadio(com.stash.core.data.radio.RadioSeed.Artist("Radiohead"), keepCurrent = false)
        together.setActive(true)
        sessionPlayer() // one song left: the grower would fire
        repo.updateState(controller)
        shadowOf(Looper.getMainLooper()).idle()
        coVerify(exactly = 0) { radioGenerator.nextBatch(any()) }
        together.setActive(false, restore = false)
        repo.updateState(controller)
        shadowOf(Looper.getMainLooper()).idle()
        coVerify(atLeast = 1) { radioGenerator.nextBatch(any()) }
    }

    @Test fun `during a session the queue sheet shows the session's song, not the user's own queue`() {
        val repo = build()
        repo.currentQueueTracks = listOf(
            TrackEntity(id = 99, title = "T99", artist = "A").toDomain(),
            TrackEntity(id = 100, title = "T100", artist = "A").toDomain(),
        )
        sessionPlayer()
        repo.updateState(controller)
        assertThat(repo.playerState.value.queue.map { it.id }).containsExactly(99L, 100L).inOrder() // outside a session
        together.setActive(true)
        repo.updateState(controller)
        assertThat(repo.playerState.value.queue.map { it.id }).containsExactly(99L)
    }

    @Test fun `a guest's Play next before the first song arrives reaches the room as a Play next, not a song to start`() = runTest {
        val repo = build()
        every { controller.mediaItemCount } returns 0
        together.setActive(true)
        assertThat(repo.addNext(com.stash.core.model.Track(id = 7, title = "Xtal", artist = "Aphex Twin", isStreamable = true))).isTrue()
        // ListenTogetherPlayer hands the item to the session; the tag is how it knows Play next from Add to queue.
        verify(exactly = 1) { controller.addMediaItem(match<MediaItem> { PlayNext.isTagged(it) }) }
        verify(exactly = 0) { controller.prepare() }
        verify(exactly = 0) { controller.play() }
    }

    @Test fun `outside a session the same Play next on an empty player starts the song, untagged`() = runTest {
        val repo = build()
        every { controller.mediaItemCount } returns 0
        repo.addNext(com.stash.core.model.Track(id = 7, title = "Xtal", artist = "Aphex Twin", isStreamable = true))
        verify(exactly = 1) { controller.addMediaItem(match<MediaItem> { !PlayNext.isTagged(it) }) }
        verify(exactly = 1) { controller.play() }
    }

    @Test fun `in a session a pick from Up next is passed on, and starts nothing by itself`() = runTest {
        val repo = build()
        sessionPlayer()
        repo.updateState(controller)
        together.setActive(true)
        repo.skipToQueueIndex(0)
        verify(exactly = 1) { controller.seekToDefaultPosition(0) }
        verify(exactly = 0) { controller.play() }
    }
}
