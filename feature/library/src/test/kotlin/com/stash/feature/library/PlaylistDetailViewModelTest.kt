package com.stash.feature.library

import androidx.lifecycle.SavedStateHandle
import com.stash.core.data.db.dao.DiscoveryQueueDao
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.repository.DownloadRequestResult
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.stub
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * Pins the batch-action contract added in Task 5 of the multi-select redesign:
 * each batch method wraps the existing single-track path — Queue uses the batch
 * [PlayerRepository.addToQueue] overload (single call), Play Next loops
 * [PlayerRepository.addNext], and download/remove/save/delete loop the
 * per-id [MusicRepository] calls.
 *
 * Mirrors the harness in [LikedSongsDetailViewModelTest]: StandardTestDispatcher
 * + Dispatchers.setMain/resetMain, runTest{}, mockito-kotlin, runCurrent().
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistDetailViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun `an active follow exposes read-only state with the sharer's name`() = runTest {
        val shared = mock<com.stash.core.data.share.SharedMixRepository> {
            on { observe(any()) } doReturn flowOf(
                com.stash.core.data.db.entity.SharedMixEntity(
                    1, "Kx7Qa2pL", com.stash.core.data.db.entity.SharedMixEntity.ROLE_FOLLOWER, name = "Ambient", sharedBy = "Rawn",
                ),
            )
        }
        val vm = buildVm(sharedMixRepository = shared)
        backgroundScope.launch { vm.follow.collect {} }
        runCurrent()
        val f = checkNotNull(vm.follow.value)
        assertEquals(true, f.readOnly)
        assertEquals("Rawn", f.sharedBy)
    }

    @Test fun `a follow whose owner stopped sharing is an ordinary editable playlist`() = runTest {
        val shared = mock<com.stash.core.data.share.SharedMixRepository> {
            on { observe(any()) } doReturn flowOf(
                com.stash.core.data.db.entity.SharedMixEntity(
                    1, "Kx7Qa2pL", com.stash.core.data.db.entity.SharedMixEntity.ROLE_FOLLOWER, name = "Ambient",
                    status = com.stash.core.data.db.entity.SharedMixEntity.STATUS_REMOVED,
                ),
            )
        }
        val vm = buildVm(sharedMixRepository = shared)
        backgroundScope.launch { vm.follow.collect {} }
        runCurrent()
        assertEquals(false, checkNotNull(vm.follow.value).readOnly)
    }

    @Test fun `a rename in the database reaches the header`() = runTest {
        val live = MutableStateFlow<com.stash.core.model.Playlist?>(null)
        val music = musicRepoMock().stub {
            on { observePlaylist(any()) } doReturn live
            onBlocking { getPlaylistWithTracks(1L) } doReturn
                com.stash.core.model.Playlist(id = 1L, name = "Ambient", source = com.stash.core.model.MusicSource.BOTH)
        }
        val vm = buildVm(musicRepository = music)
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        assertEquals("Ambient", vm.uiState.value.playlist?.name)
        live.value = com.stash.core.model.Playlist(id = 1L, name = "Sleep", source = com.stash.core.model.MusicSource.BOTH, syncEnabled = true)
        runCurrent()
        assertEquals("Sleep", vm.uiState.value.playlist?.name)
        assertEquals(true, vm.uiState.value.playlist?.syncEnabled)
    }

    @Test fun `the stopped-sharing notice shows once when the follow flips while the screen is open`() = runTest {
        val row = MutableStateFlow(
            com.stash.core.data.db.entity.SharedMixEntity(1, "Kx7Qa2pL", com.stash.core.data.db.entity.SharedMixEntity.ROLE_FOLLOWER, name = "Ambient"),
        )
        val shared = mock<com.stash.core.data.share.SharedMixRepository> {
            on { observe(any()) } doReturn row
            onBlocking { consumeRemovedNotice(1L) } doReturn "Rawn stopped sharing this mix. You keep your copy."
        }
        val vm = buildVm(sharedMixRepository = shared)
        val messages = collectMessages(vm)
        assertEquals(emptyList<String>(), messages)
        val removed = row.value.copy(status = com.stash.core.data.db.entity.SharedMixEntity.STATUS_REMOVED, noticePending = true)
        row.value = removed
        runCurrent()
        row.value = removed.copy(missingCount = 1) // an unrelated re-emit with the flag still set
        runCurrent()
        assertEquals(listOf("Rawn stopped sharing this mix. You keep your copy."), messages)
        org.mockito.kotlin.verifyBlocking(shared, org.mockito.kotlin.times(1)) { consumeRemovedNotice(1L) }
    }

    // ── The page's Download button (#474) ──────────────────────────────

    @Test fun `stream-only mode shows the button on only for a kept playlist`() = runTest {
        assertEquals(false, downloadButton(playlist(syncEnabled = true), streamOnly = true)?.on)
        assertEquals(true, downloadButton(playlist(keepOffline = true), streamOnly = true)?.on)
    }

    @Test fun `download mode also shows on for a playlist the Sync tab downloads`() = runTest {
        assertEquals(true, downloadButton(playlist(syncEnabled = true), streamOnly = false)?.on)
        assertEquals(true, downloadButton(playlist(keepOffline = true), streamOnly = false)?.on)
        assertEquals(false, downloadButton(playlist(), streamOnly = false)?.on)
    }

    @Test fun `imported mixes and playlists get the button, system mixes do not`() = runTest {
        assertEquals(false, downloadButton(playlist(type = com.stash.core.model.PlaylistType.DAILY_MIX))?.on)
        assertEquals(false, downloadButton(playlist(type = com.stash.core.model.PlaylistType.CUSTOM))?.on)
        assertEquals(null, downloadButton(playlist(type = com.stash.core.model.PlaylistType.STASH_MIX)))
        assertEquals(null, downloadButton(playlist(type = com.stash.core.model.PlaylistType.DOWNLOADS_MIX)))
        assertEquals(null, downloadButton(playlist(type = com.stash.core.model.PlaylistType.LIKED_SONGS)))
    }

    @Test fun `a read-only followed mix has its button in the follow block, on with Download this mix`() = runTest {
        val follower = com.stash.core.data.db.entity.SharedMixEntity(
            1, "Kx7Qa2pL", com.stash.core.data.db.entity.SharedMixEntity.ROLE_FOLLOWER, name = "Ambient",
        )
        assertEquals(DownloadButtonState(on = false, downloaded = 0, total = 0, followed = true), downloadButton(playlist(), shared = follower))
        // Its switch is sync_enabled, in Stream-only mode too.
        assertEquals(true, downloadButton(playlist(syncEnabled = true), streamOnly = true, shared = follower)?.on)
        // Once the owner stops sharing it is an ordinary playlist, with the page's own button.
        val removed = follower.copy(status = com.stash.core.data.db.entity.SharedMixEntity.STATUS_REMOVED)
        assertEquals(DownloadButtonState(on = false, downloaded = 0, total = 0, followed = false), downloadButton(playlist(), shared = removed))
    }

    @Test fun `the button says Download, then Downloading n of m, then Downloaded`() = runTest {
        val someMissing = listOf(track(1L, downloaded = true), track(2L), track(3L))
        assertEquals("Download", downloadButton(playlist(), tracks = someMissing)?.label)

        val downloading = checkNotNull(downloadButton(playlist(keepOffline = true), tracks = someMissing))
        assertEquals(DownloadButtonState(on = true, downloaded = 1, total = 3), downloading)
        assertEquals(false, downloading.complete)
        assertEquals("Downloading 1 of 3", downloading.label)

        val allThere = listOf(track(1L, downloaded = true), track(2L, downloaded = true))
        val done = checkNotNull(downloadButton(playlist(keepOffline = true), tracks = allThere))
        assertEquals(true, done.complete)
        assertEquals("Downloaded", done.label)
    }

    @Test fun `a song that won't download leaves the count, so a finished playlist says Downloaded`() = runTest {
        // 12 songs: 11 downloaded, 1 given up (failed, cancelled or its match dismissed).
        val tracks = (1L..12L).map { track(it, downloaded = it <= 11) }
        val button = checkNotNull(downloadButton(playlist(keepOffline = true), tracks = tracks, givenUp = listOf(12L)))
        assertEquals(DownloadButtonState(on = true, downloaded = 11, total = 11), button)
        assertEquals("Downloaded", button.label)
    }

    @Test fun `a given-up song leaves the total, a pending one still counts`() = runTest {
        // 12 songs: 10 downloaded, 1 given up, 1 pending (say, waiting for Wi-Fi).
        val tracks = (1L..12L).map { track(it, downloaded = it <= 10) }
        val button = checkNotNull(downloadButton(playlist(keepOffline = true), tracks = tracks, givenUp = listOf(11L)))
        assertEquals("Downloading 10 of 11", button.label)
    }

    @Test fun `the list, the download button and the build state share one tracks query`() = runTest {
        // Each used to subscribe on its own: three Room observers and three full conversions of
        // the playlist per tracks write.
        val music = musicRepoMock().stub {
            on { getSongsByPlaylist(any()) } doReturn flowOf(listOf(track(1L, downloaded = true), track(2L)))
            on { getShownTracksByPlaylist(any()) } doReturn flowOf(listOf(track(1L, downloaded = true), track(2L)))
            onBlocking { getPlaylistWithTracks(1L) } doReturn playlist(keepOffline = true)
        }
        val vm = buildVm(musicRepository = music)
        backgroundScope.launch { vm.uiState.collect {} }
        backgroundScope.launch { vm.downloadButton.collect {} }
        backgroundScope.launch { vm.buildState.collect {} }
        advanceTimeBy(1_000)
        runCurrent()

        verify(music, org.mockito.kotlin.times(1)).getSongsByPlaylist(1L)
        // The list is that query too, not a second build of it (review on #815).
        verify(music, org.mockito.kotlin.never()).getShownTracksByPlaylist(any())
        assertEquals(listOf(1L, 2L), vm.uiState.value.tracks.map { it.id })
        assertEquals(DownloadButtonState(on = true, downloaded = 1, total = 2), vm.downloadButton.value)
    }

    @Test fun `the counts cover the whole playlist while a search filter is active`() = runTest {
        val music = musicRepoMock().stub {
            on { getSongsByPlaylist(any()) } doReturn flowOf(listOf(track(1L, downloaded = true), track(2L), track(3L)))
            on { getShownTracksByPlaylist(any()) } doReturn flowOf(listOf(track(1L, downloaded = true), track(2L), track(3L)))
            onBlocking { getPlaylistWithTracks(1L) } doReturn playlist(keepOffline = true)
        }
        val vm = buildVm(musicRepository = music)
        backgroundScope.launch { vm.uiState.collect {} }
        backgroundScope.launch { vm.downloadButton.collect {} }
        vm.toggleSearch()
        vm.onSearchQueryChanged("Track 2")
        advanceTimeBy(1_000) // past the filter's debounce
        runCurrent()
        assertEquals(listOf(2L), vm.uiState.value.tracks.map { it.id }) // the list is filtered...
        assertEquals(DownloadButtonState(on = true, downloaded = 1, total = 3), vm.downloadButton.value) // ...the button is not
    }

    @Test fun `a tap turns a playlist's download on or off, and says what happened`() = runTest {
        val someMissing = listOf(track(1L, downloaded = true), track(2L), track(3L))
        val allThere = listOf(track(1L, downloaded = true))
        // Off: on, with the number of songs still to come. On: off, keeping what's downloaded.
        assertEquals(true to "Downloading 2 songs", tapPlaylist(playlist(), someMissing))
        assertEquals(false to "Stopped. Downloaded songs stay on your phone.", tapPlaylist(playlist(keepOffline = true), someMissing))
        assertEquals(true to "Every song is already on your phone.", tapPlaylist(playlist(), allThere))
    }

    @Test fun `on with songs missing and none on its way, the button offers them instead of saying Downloading`() = runTest {
        // Clear queue stopped them, say: nothing of the playlist is queued or running.
        val someMissing = listOf(track(1L, downloaded = true), track(2L), track(3L))
        val stalled = checkNotNull(downloadButton(playlist(keepOffline = true), tracks = someMissing, queued = false))
        assertEquals(true, stalled.stalled)
        assertEquals("Download 2 more", stalled.label)
        // In Download mode a synced playlist is on too.
        val synced = downloadButton(playlist(syncEnabled = true), streamOnly = false, tracks = someMissing, queued = false)
        assertEquals("Download 2 more", synced?.label)
        // While one of them is queued or running (a Pause included), it still says Downloading.
        assertEquals("Downloading 1 of 3", downloadButton(playlist(keepOffline = true), tracks = someMissing)?.label)
        // Off, or every song there: as before.
        assertEquals("Download", downloadButton(playlist(), tracks = someMissing, queued = false)?.label)
        val allThere = listOf(track(1L, downloaded = true))
        assertEquals("Downloaded", downloadButton(playlist(keepOffline = true), tracks = allThere, queued = false)?.label)
    }

    @Test fun `a tap on Download n more queues the songs and stays on, and Turn off turns it off`() = runTest {
        val someMissing = listOf(track(1L, downloaded = true), track(2L), track(3L))
        // Not off: in Download mode off would also have switched the playlist's sync off.
        assertEquals(true to "Downloading 2 songs", tapPlaylist(playlist(keepOffline = true), someMissing, queued = false))
        assertEquals(true to "Downloading 2 songs", tapPlaylist(playlist(syncEnabled = true), someMissing, queued = false, streamOnly = false))
        assertEquals(
            false to "Stopped. Downloaded songs stay on your phone.",
            tapPlaylist(playlist(keepOffline = true), someMissing, queued = false) { turnDownloadOff() },
        )
        // While songs are on their way, a tap turns it off, as it always has.
        assertEquals(false to "Stopped. Downloaded songs stay on your phone.", tapPlaylist(playlist(keepOffline = true), someMissing, queued = true))
    }

    @Test fun `a tap on a followed mix's Download n more queues through the shared-mix repository`() = runTest {
        val follower = com.stash.core.data.db.entity.SharedMixEntity(
            1, "Kx7Qa2pL", com.stash.core.data.db.entity.SharedMixEntity.ROLE_FOLLOWER, name = "Ambient",
        )
        val shared = mock<com.stash.core.data.share.SharedMixRepository> { on { observe(any()) } doReturn flowOf(follower) }
        val music = musicRepoMock().stub {
            onBlocking { getPlaylistWithTracks(1L) } doReturn playlist(syncEnabled = true)
            on { getSongsByPlaylist(any()) } doReturn flowOf(listOf(track(1L, downloaded = true), track(2L)))
            onBlocking { countSongsToQueue(1L) } doReturn 1
        }
        val vm = buildVm(musicRepository = music, sharedMixRepository = shared, downloadQueueDao = nothingQueued())
        backgroundScope.launch { vm.downloadButton.collect {} }
        runCurrent()
        assertEquals("Download 1 more", vm.downloadButton.value?.label)
        vm.toggleDownload()
        runCurrent()
        org.mockito.kotlin.verifyBlocking(shared) { setDownload(1L, true) }
    }

    /**
     * Review of #873, R2-2: the offer is what a tap really queues. A song whose copy on the phone a
     * tap links instead (or anything else the Download skips) left it at "Download 1 more" for good,
     * and each tap said "Downloading 1 song" while queueing nothing.
     */
    @Test fun `the offer counts only the songs a tap would queue, and with none the playlist reads Downloaded`() = runTest {
        val someMissing = listOf(track(1L, downloaded = true), track(2L), track(3L))
        val one = checkNotNull(downloadButton(playlist(keepOffline = true), tracks = someMissing, queued = false, toQueue = 1))
        assertEquals("Download 1 more", one.label)

        val none = checkNotNull(downloadButton(playlist(keepOffline = true), tracks = someMissing, queued = false, toQueue = 0))
        assertEquals(false, none.stalled)
        assertEquals("Downloaded", none.label)
    }

    @Test fun `a SoundCloud preview never downloads, so it leaves the count`() = runTest {
        val tracks = listOf(track(1L, downloaded = true), track(2L), track(3L, preview = true))
        assertEquals("Downloading 1 of 2", downloadButton(playlist(keepOffline = true), tracks = tracks)?.label)
        assertEquals("Download 1 more", downloadButton(playlist(keepOffline = true), tracks = tracks, queued = false)?.label)
    }

    @Test fun `a tap's message counts what it queued, and says so when that is nothing`() = runTest {
        val someMissing = listOf(track(1L, downloaded = true), track(2L), track(3L))
        assertEquals(true to "Downloading 1 song", tapPlaylist(playlist(keepOffline = true), someMissing, queued = false, queuedByTap = 1))
        assertEquals(true to "Nothing more to download.", tapPlaylist(playlist(keepOffline = true), someMissing, queued = false, queuedByTap = 0))
        assertEquals(true to "Nothing more to download.", tapPlaylist(playlist(), someMissing, queuedByTap = 0))
    }

    /**
     * Review of #873, R2-5: the switch lands before the rows (a query per song), and meanwhile the
     * button read "Download 2 more" with "Turn off" beside it.
     */
    @Test fun `while a tap is still filing its rows the button reads Downloading, with no Turn off`() = runTest {
        val live = MutableStateFlow<com.stash.core.model.Playlist?>(playlist())
        val queuedFlow = MutableStateFlow(false)
        val filed = kotlinx.coroutines.CompletableDeferred<Unit>()
        val music = musicRepoMock().stub {
            on { observePlaylist(any()) } doReturn live
            onBlocking { getPlaylistWithTracks(1L) } doReturn playlist()
            on { getSongsByPlaylist(any()) } doReturn flowOf(listOf(track(1L, downloaded = true), track(2L), track(3L)))
            onBlocking { countSongsToQueue(1L) } doReturn 2
            onBlocking { setPlaylistDownload(any(), any()) } doSuspendableAnswer {
                live.value = playlist(keepOffline = true) // the switch, written first
                filed.await()
                queuedFlow.value = true // the rows
                2
            }
        }
        val vm = buildVm(
            musicRepository = music,
            downloadQueueDao = mock {
                on { observeGivenUpTrackIds(any()) } doReturn flowOf(emptyList())
                on { observeHasQueuedSongs(any()) } doReturn queuedFlow
            },
        )
        backgroundScope.launch { vm.downloadButton.collect {} }
        runCurrent()
        assertEquals("Download", vm.downloadButton.value?.label)

        vm.toggleDownload()
        runCurrent()
        assertEquals(true, vm.downloadButton.value?.on)
        assertEquals(false, vm.downloadButton.value?.stalled)
        assertEquals("Downloading 1 of 3", vm.downloadButton.value?.label)

        filed.complete(Unit)
        runCurrent()
        assertEquals(false, vm.downloadButton.value?.stalled)
        assertEquals("Downloading 1 of 3", vm.downloadButton.value?.label)
    }

    @Test fun `a tap on a followed mix's button goes through the shared-mix repository`() = runTest {
        val follower = com.stash.core.data.db.entity.SharedMixEntity(
            1, "Kx7Qa2pL", com.stash.core.data.db.entity.SharedMixEntity.ROLE_FOLLOWER, name = "Ambient",
        )
        for (wasOn in listOf(false, true)) {
            val shared = mock<com.stash.core.data.share.SharedMixRepository> { on { observe(any()) } doReturn flowOf(follower) }
            val music = musicRepoMock().stub { onBlocking { getPlaylistWithTracks(1L) } doReturn playlist(syncEnabled = wasOn) }
            val vm = buildVm(musicRepository = music, sharedMixRepository = shared)
            backgroundScope.launch { vm.downloadButton.collect {} }
            runCurrent()
            vm.toggleDownload()
            runCurrent()
            org.mockito.kotlin.verifyBlocking(shared) { setDownload(1L, !wasOn) }
            org.mockito.kotlin.verifyBlocking(music, org.mockito.kotlin.never()) { setPlaylistDownload(any(), any()) }
        }
    }

    @Test fun `the button follows the playlist row live`() = runTest {
        val live = MutableStateFlow<com.stash.core.model.Playlist?>(null)
        val music = musicRepoMock().stub {
            on { observePlaylist(any()) } doReturn live
            onBlocking { getPlaylistWithTracks(1L) } doReturn playlist()
        }
        val vm = buildVm(musicRepository = music)
        backgroundScope.launch { vm.downloadButton.collect {} }
        runCurrent()
        assertEquals(false, vm.downloadButton.value?.on)
        live.value = playlist(keepOffline = true)
        runCurrent()
        assertEquals(true, vm.downloadButton.value?.on)
    }

    @Test fun `a failed tap says so`() = runTest {
        val music = musicRepoMock().stub {
            onBlocking { getPlaylistWithTracks(1L) } doReturn playlist()
            onBlocking { setPlaylistDownload(any(), any()) } doThrow RuntimeException("db")
        }
        val vm = buildVm(musicRepository = music)
        backgroundScope.launch { vm.downloadButton.collect {} }
        val messages = collectMessages(vm)
        vm.toggleDownload()
        runCurrent()
        assertEquals(listOf("Couldn't change that. Try again."), messages)
    }

    private fun playlist(
        type: com.stash.core.model.PlaylistType = com.stash.core.model.PlaylistType.CUSTOM,
        syncEnabled: Boolean = false,
        keepOffline: Boolean = false,
    ) = com.stash.core.model.Playlist(
        id = 1L, name = "Release Radar", source = com.stash.core.model.MusicSource.SPOTIFY,
        type = type, syncEnabled = syncEnabled, keepOffline = keepOffline,
    )

    /**
     * The page's button for [playlist] holding [tracks], in the given mode: null = no button.
     * [givenUp]: the songs that won't download unless the user acts (failed, cancelled, dismissed).
     * [toQueue]: what a tap would queue ([MusicRepository.countSongsToQueue]); every missing song by default.
     */
    private fun kotlinx.coroutines.test.TestScope.downloadButton(
        playlist: com.stash.core.model.Playlist,
        streamOnly: Boolean = true,
        shared: com.stash.core.data.db.entity.SharedMixEntity? = null,
        tracks: List<Track> = emptyList(),
        givenUp: List<Long> = emptyList(),
        queued: Boolean = true,
        toQueue: Int = missing(tracks, givenUp),
    ): DownloadButtonState? {
        val music = musicRepoMock().stub {
            onBlocking { getPlaylistWithTracks(1L) } doReturn playlist
            on { getSongsByPlaylist(any()) } doReturn flowOf(tracks)
            on { getShownTracksByPlaylist(any()) } doReturn flowOf(tracks)
            onBlocking { countSongsToQueue(1L) } doReturn toQueue
        }
        val vm = buildVm(
            musicRepository = music,
            streamingPreference = mock {
                onBlocking { current() } doReturn streamOnly
                on { enabled } doReturn flowOf(streamOnly)
            },
            sharedMixRepository = mock { on { observe(any()) } doReturn flowOf(shared) },
            downloadQueueDao = mock {
                on { observeGivenUpTrackIds(1L) } doReturn flowOf(givenUp)
                on { observeHasQueuedSongs(1L) } doReturn flowOf(queued)
            },
        )
        backgroundScope.launch { vm.downloadButton.collect {} }
        runCurrent()
        return vm.downloadButton.value
    }

    /**
     * One tap on [playlist]'s button: the value it wrote through setPlaylistDownload, and the message.
     * [queuedByTap]: how many songs setPlaylistDownload queued; every missing song by default.
     */
    private fun kotlinx.coroutines.test.TestScope.tapPlaylist(
        playlist: com.stash.core.model.Playlist,
        tracks: List<Track>,
        queued: Boolean = true,
        streamOnly: Boolean = true,
        queuedByTap: Int = missing(tracks),
        tap: PlaylistDetailViewModel.() -> Unit = { toggleDownload() },
    ): Pair<Boolean, String> {
        val music = musicRepoMock().stub {
            onBlocking { getPlaylistWithTracks(1L) } doReturn playlist
            on { getSongsByPlaylist(any()) } doReturn flowOf(tracks)
            on { getShownTracksByPlaylist(any()) } doReturn flowOf(tracks)
            onBlocking { countSongsToQueue(1L) } doReturn missing(tracks)
            onBlocking { setPlaylistDownload(any(), any()) } doReturn queuedByTap
        }
        val vm = buildVm(
            musicRepository = music,
            streamingPreference = mock {
                onBlocking { current() } doReturn streamOnly
                on { enabled } doReturn flowOf(streamOnly)
            },
            downloadQueueDao = if (queued) songsQueued() else nothingQueued(),
        )
        backgroundScope.launch { vm.downloadButton.collect {} }
        val messages = collectMessages(vm)
        vm.tap()
        runCurrent()
        val written = org.mockito.kotlin.argumentCaptor<Boolean>()
        org.mockito.kotlin.verifyBlocking(music) { setPlaylistDownload(eq(1L), written.capture()) }
        return written.allValues.single() to messages.single()
    }

    @Test fun `unfollow runs onDone only when it succeeds`() = runTest {
        val shared = mock<com.stash.core.data.share.SharedMixRepository> { on { observe(any()) } doReturn flowOf(null) }
        val vm = buildVm(sharedMixRepository = shared)
        var done = 0
        vm.unfollow { done++ }
        runCurrent()
        assertEquals(1, done)
        org.mockito.kotlin.verifyBlocking(shared) { unfollow(1L) }

        val failing = mock<com.stash.core.data.share.SharedMixRepository> {
            on { observe(any()) } doReturn flowOf(null)
            onBlocking { unfollow(any()) } doThrow RuntimeException("db")
        }
        val vm2 = buildVm(sharedMixRepository = failing)
        val messages = collectMessages(vm2)
        vm2.unfollow { done++ }
        runCurrent()
        assertEquals(1, done)
        assertEquals(listOf("Couldn't unfollow this mix. Try again."), messages)
    }

    @Test
    fun playSelectedNext_loops_addNext_per_track() = runTest {
        val playerRepo = playerRepoMock()
        val vm = buildVm(playerRepository = playerRepo)
        val tracks = listOf(track(1L), track(2L), track(3L))

        vm.playSelectedNext(tracks)
        runCurrent()

        tracks.forEach { t -> verify(playerRepo).addNext(t) }
    }

    @Test
    fun addSelectedToQueue_uses_batch_overload() = runTest {
        val playerRepo = playerRepoMock()
        val vm = buildVm(playerRepository = playerRepo)
        val tracks = listOf(track(1L), track(2L))

        vm.addSelectedToQueue(tracks)
        runCurrent()

        // batch overload, single call
        verify(playerRepo).addToQueue(tracks)
    }

    @Test
    fun downloadSelected_queues_each_id() = runTest {
        val musicRepo = musicRepoMock()
        val vm = buildVm(musicRepository = musicRepo)
        val ids = listOf(1L, 2L, 3L)

        val messages = collectMessages(vm)
        vm.downloadSelected(ids)
        runCurrent()

        ids.forEach { id -> verify(musicRepo).queueDownload(id) }
        assertEquals(listOf("Queued 3 songs for download."), messages)
    }

    @Test
    fun removeDownloadsForSelected_removes_each_id() = runTest {
        val musicRepo = musicRepoMock()
        val vm = buildVm(musicRepository = musicRepo)
        val ids = listOf(1L, 2L)

        val messages = collectMessages(vm)
        vm.removeDownloadsForSelected(ids)
        runCurrent()

        ids.forEach { id -> verify(musicRepo).removeDownload(id) }
        assertEquals(listOf("Removed downloads for 2 songs."), messages)
    }

    @Test
    fun saveSelectedToPlaylist_adds_each_id_to_target() = runTest {
        val musicRepo = musicRepoMock()
        val vm = buildVm(musicRepository = musicRepo)
        val ids = listOf(1L, 2L)
        val targetPlaylistId = 99L

        vm.saveSelectedToPlaylist(ids, targetPlaylistId)
        runCurrent()

        verify(musicRepo).addTracksToPlaylist(ids, targetPlaylistId)
    }

    @Test
    fun createPlaylistAndAddTracks_creates_once_then_adds_each_to_new_id() = runTest {
        val musicRepo = musicRepoMock()
        val newPlaylistId = 99L
        whenever(musicRepo.createPlaylistWithTracks(eq("My Mix"), any())).thenReturn(newPlaylistId)
        val vm = buildVm(musicRepository = musicRepo)
        val ids = listOf(1L, 2L, 3L)

        vm.createPlaylistAndAddTracks("My Mix", ids)
        runCurrent()

        // The playlist is created exactly once with the given name…
        verify(musicRepo).createPlaylistWithTracks("My Mix", ids)
    }

    @Test
    fun deleteSelected_removes_each_from_playlist_and_emits_rollup() = runTest {
        val musicRepo = musicRepoMock()
        val vm = buildVm(musicRepository = musicRepo)
        val tracks = listOf(track(1L), track(2L), track(3L))

        val messages = collectMessages(vm)
        vm.deleteSelected(tracks, alsoBlacklist = false)
        runCurrent()

        tracks.forEach { t ->
            verify(musicRepo).removeTrackFromPlaylistAndMaybeDelete(
                trackId = eq(t.id),
                fromPlaylistId = any(),
                alsoBlacklist = eq(false),
            )
        }
        assertEquals(listOf("Removed 3 songs."), messages)
    }

    @Test
    fun deleteSelected_with_blacklist_emits_blocked_rollup() = runTest {
        val musicRepo = musicRepoMock()
        // Every cascade reports a blacklisted destroy.
        whenever(
            musicRepo.removeTrackFromPlaylistAndMaybeDelete(any(), any(), eq(true)),
        ).thenReturn(
            MusicRepository.CascadeRemovalSummary(
                deleted = 1, keptProtected = 0, keptElsewhere = 0, blacklisted = 1,
            ),
        )
        val vm = buildVm(musicRepository = musicRepo)
        val tracks = listOf(track(1L), track(2L))

        val messages = collectMessages(vm)
        vm.deleteSelected(tracks, alsoBlacklist = true)
        runCurrent()

        tracks.forEach { t ->
            verify(musicRepo).removeTrackFromPlaylistAndMaybeDelete(
                trackId = eq(t.id),
                fromPlaylistId = any(),
                alsoBlacklist = eq(true),
            )
        }
        assertEquals(listOf("Removed 2 songs. Blocked from future syncs."), messages)
    }

    @Test
    fun downloadSelected_isolates_per_item_failure() = runTest {
        val musicRepo = musicRepoMock()
        // Second item throws; first and third must still be attempted.
        whenever(musicRepo.queueDownload(eq(2L)))
            .thenThrow(RuntimeException("boom"))
        val vm = buildVm(musicRepository = musicRepo)
        val ids = listOf(1L, 2L, 3L)

        val messages = collectMessages(vm)
        vm.downloadSelected(ids)
        runCurrent()

        // All three repo calls happened despite the middle one throwing.
        verify(musicRepo).queueDownload(1L)
        verify(musicRepo).queueDownload(2L)
        verify(musicRepo).queueDownload(3L)
        // Roll-up reflects only the two that succeeded.
        assertEquals(listOf("Queued 2 songs for download."), messages)
    }

    @Test
    fun downloadSelected_counts_only_true_queue_results() = runTest {
        val musicRepo = musicRepoMock()
        whenever(musicRepo.queueDownload(eq(2L))).thenReturn(false)
        val vm = buildVm(musicRepository = musicRepo)

        val messages = collectMessages(vm)
        vm.downloadSelected(listOf(1L, 2L, 3L))
        runCurrent()

        assertEquals(listOf("Queued 2 songs for download."), messages)
    }

    @Test
    fun queueDownload_reports_when_single_item_was_not_queued() = runTest {
        val musicRepo = musicRepoMock()
        whenever(musicRepo.requestDownload(eq(1L))).thenReturn(DownloadRequestResult.NOT_QUEUED)
        val vm = buildVm(musicRepository = musicRepo)

        val messages = collectMessages(vm)
        vm.queueDownload(1L)
        runCurrent()

        assertEquals(listOf("Couldn't queue download."), messages)
    }

    /** A song already on the phone as another row is not downloaded twice, and the tap says so. */
    @Test
    fun queueDownload_says_when_the_song_is_already_on_the_phone() = runTest {
        val musicRepo = musicRepoMock()
        whenever(musicRepo.requestDownload(eq(1L))).thenReturn(DownloadRequestResult.ALREADY_ON_PHONE)
        val vm = buildVm(musicRepository = musicRepo)

        val messages = collectMessages(vm)
        vm.queueDownload(1L)
        runCurrent()

        assertEquals(listOf("Already on your phone."), messages)
    }

    @Test
    fun downloadSelected_rethrows_cancellation_and_aborts_batch() = runTest {
        val musicRepo = musicRepoMock()
        // The FIRST item's repo call is cancelled. The batch methods re-throw
        // CancellationException (instead of swallowing it as a per-item failure),
        // so the loop must abort: later items are never attempted and no roll-up
        // is emitted. A swallowed cancellation would continue the loop and emit
        // "Queued N songs for download." — this test pins the re-throw branch.
        whenever(musicRepo.queueDownload(eq(1L)))
            .thenThrow(kotlinx.coroutines.CancellationException("cancelled"))
        val vm = buildVm(musicRepository = musicRepo)
        val ids = listOf(1L, 2L, 3L)

        val messages = collectMessages(vm)
        vm.downloadSelected(ids)
        runCurrent()

        // First item was attempted (and cancelled); the later items were NOT,
        // proving cancellation propagated rather than being absorbed.
        verify(musicRepo).queueDownload(1L)
        verify(musicRepo, org.mockito.kotlin.never()).queueDownload(2L)
        verify(musicRepo, org.mockito.kotlin.never()).queueDownload(3L)
        // No roll-up message: the batch aborted before any emit.
        assertEquals(emptyList<String>(), messages)
    }

    // ------------------------------------------------------------------
    // Sort, name, and a playlist with nothing in it
    // ------------------------------------------------------------------

    private val mine = com.stash.core.model.Playlist(
        id = 1L, name = "Road trip", source = com.stash.core.model.MusicSource.BOTH, sourceId = "custom_1",
    )

    /** In the playlist's own order. */
    private val songs = listOf(
        Track(id = 3L, title = "Charlie", artist = "Zed", playCount = 1, isDownloaded = true),
        Track(id = 1L, title = "alpha", artist = "ABBA", playCount = 7),
        Track(id = 2L, title = "Bravo", artist = "Drake", isDownloaded = true),
    )

    private fun libraryWith(tracks: List<Track>, playlist: com.stash.core.model.Playlist = mine) = musicRepoMock().stub {
        on { getSongsByPlaylist(any()) } doReturn flowOf(tracks)
        on { observePlaylist(any()) } doReturn flowOf(playlist)
        onBlocking { getPlaylistWithTracks(1L) } doReturn playlist
    }

    private fun orderDaoMock(): com.stash.core.data.db.dao.PlaylistOrderDao = mock {
        on { observeIsCustom(any()) } doReturn flowOf(false)
        on { observeWhenAdded(1L) } doReturn flowOf(
            listOf(3L, 1L, 2L).mapIndexed { i, id -> com.stash.core.data.db.dao.PlaylistSongAdded(id, addedAt = 100L + i, position = i) },
        )
    }

    private fun sortStore(saved: SortOrder? = null): LibraryPreferencesStore = mock {
        onBlocking { getPlaylistSort("custom_1") } doReturn saved
    }

    private fun PlaylistDetailViewModel.shownIds() = uiState.value.tracks.map { it.id }

    @Test
    fun the_page_lists_and_plays_in_the_order_picked_and_saves_it() = runTest {
        val store = sortStore()
        val player = playerRepoMock()
        val vm = buildVm(playerRepository = player, musicRepository = libraryWith(songs), orderDao = orderDaoMock(), libraryPreferencesStore = store)
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        assertEquals(SortOrder.PLAYLIST_ORDER, vm.uiState.value.sortOrder)
        assertEquals(listOf(3L, 1L, 2L), vm.shownIds())

        for ((order, ids) in mapOf(
            SortOrder.ALPHABETICAL to listOf(1L, 2L, 3L),
            SortOrder.MOST_PLAYED to listOf(1L, 3L, 2L),
            SortOrder.RECENT to listOf(2L, 1L, 3L),
            SortOrder.PLAYLIST_ORDER to listOf(3L, 1L, 2L),
            SortOrder.ARTIST to listOf(1L, 2L, 3L),
        )) {
            vm.setSortOrder(order)
            runCurrent()
            assertEquals("$order", order, vm.uiState.value.sortOrder)
            assertEquals("$order", ids, vm.shownIds())
            org.mockito.kotlin.verifyBlocking(store) { setPlaylistSort("custom_1", order) }
        }

        vm.playAll()
        runCurrent()
        val queued = org.mockito.kotlin.argumentCaptor<List<Track>>()
        org.mockito.kotlin.verifyBlocking(player) { setQueue(queued.capture(), eq(0), any()) }
        assertEquals(listOf(1L, 2L, 3L), queued.firstValue.map { it.id })
    }

    @Test
    fun the_page_opens_in_the_saved_order_never_showing_another_first() = runTest {
        val vm = buildVm(
            musicRepository = libraryWith(songs), orderDao = orderDaoMock(), libraryPreferencesStore = sortStore(SortOrder.RECENT),
        )
        val seen = mutableListOf<List<Long>>()
        backgroundScope.launch { vm.uiState.collect { if (!it.isLoading) seen += it.tracks.map { t -> t.id } } }
        runCurrent()
        assertEquals(listOf(listOf(2L, 1L, 3L)), seen.distinct())
    }

    @Test
    fun an_unreadable_sort_opens_the_page_in_the_playlists_own_order() = runTest {
        val store = mock<LibraryPreferencesStore> { onBlocking { getPlaylistSort(any()) } doThrow IllegalStateException("corrupt") }
        val vm = buildVm(musicRepository = libraryWith(songs), libraryPreferencesStore = store)
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        assertEquals(listOf(3L, 1L, 2L), vm.shownIds())
    }

    @Test
    fun edit_order_goes_back_to_the_playlists_own_order() = runTest {
        val store = sortStore(SortOrder.ALPHABETICAL)
        val vm = buildVm(musicRepository = libraryWith(songs), libraryPreferencesStore = store)
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        assertEquals(listOf(1L, 2L, 3L), vm.shownIds())
        vm.startEditOrder()
        runCurrent()
        assertEquals(true, vm.editingOrder.value)
        assertEquals(listOf(3L, 1L, 2L), vm.shownIds())
        org.mockito.kotlin.verifyBlocking(store) { setPlaylistSort("custom_1", SortOrder.PLAYLIST_ORDER) }
    }

    @Test
    fun a_saved_album_keeps_its_own_order_whatever_was_saved() = runTest {
        val album = mine.copy(sourceId = "album:qobuz:1")
        val store = mock<LibraryPreferencesStore> { onBlocking { getPlaylistSort(any()) } doReturn SortOrder.ALPHABETICAL }
        val vm = buildVm(musicRepository = libraryWith(songs, album), libraryPreferencesStore = store)
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        assertEquals(listOf(3L, 1L, 2L), vm.shownIds())
    }

    @Test
    fun no_songs_means_the_playlist_is_empty_not_that_download_mode_hides_them() = runTest {
        val empty = buildVm(musicRepository = libraryWith(emptyList()))
        backgroundScope.launch { empty.uiState.collect {} }
        val hidden = buildVm(
            musicRepository = libraryWith(listOf(track(1L))),
            streamingPreference = mock {
                onBlocking { current() } doReturn false
                on { enabled } doReturn flowOf(false)
            },
        )
        backgroundScope.launch { hidden.uiState.collect {} }
        runCurrent()
        assertEquals(true, empty.uiState.value.noSongs)
        assertEquals(emptyList<Long>(), hidden.shownIds())
        assertEquals(false, hidden.uiState.value.noSongs)
    }

    /** "Play my own files first" and the page's sort together: Download mode lists what those files play, in the order picked. */
    @Test
    fun download_mode_sorts_the_songs_that_play_from_the_listeners_own_files() = runTest {
        val index = com.stash.core.data.library.OwnFileIndex(
            listOf(3L, 1L).map { com.stash.core.data.db.dao.OwnFile("content://$it", "Track $it", "Artist", 0L, "flac", 0L) },
        )
        val vm = buildVm(
            musicRepository = libraryWith(listOf(track(3L), track(1L), track(2L))),
            streamingPreference = mock {
                onBlocking { current() } doReturn false
                on { enabled } doReturn flowOf(false)
            },
            libraryPreferencesStore = sortStore(SortOrder.ALPHABETICAL),
            ownFiles = mock { on { this.index } doReturn kotlinx.coroutines.flow.MutableStateFlow(index) },
        )
        backgroundScope.launch { vm.uiState.collect {} }
        // The files are matched off the main thread, so this waits for them.
        val shown = vm.uiState.first { it.tracks.isNotEmpty() }
        assertEquals(listOf(1L, 3L), shown.tracks.map { it.id })
        assertEquals(SortOrder.ALPHABETICAL, shown.sortOrder)
    }

    @Test
    fun a_rename_goes_to_the_library_and_a_refusal_says_so() = runTest {
        val music = libraryWith(songs).stub {
            onBlocking { renamePlaylist(1L, "Summer") } doReturn true
            onBlocking { renamePlaylist(1L, "Nope") } doReturn false
        }
        val vm = buildVm(musicRepository = music)
        val messages = collectMessages(vm)
        vm.renamePlaylist("Summer")
        runCurrent()
        org.mockito.kotlin.verifyBlocking(music) { renamePlaylist(1L, "Summer") }
        assertEquals(emptyList<String>(), messages)
        vm.renamePlaylist("Nope")
        runCurrent()
        assertEquals(listOf("Couldn't rename this playlist. Try again."), messages)
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun track(id: Long, downloaded: Boolean = false, preview: Boolean = false) =
        Track(id = id, title = "Track $id", artist = "Artist", isDownloaded = downloaded, soundCloudPreview = preview)

    /** Every song a tap would queue: not on the phone, not given up, not a preview. */
    private fun missing(tracks: List<Track>, givenUp: List<Long> = emptyList()) =
        tracks.count { !it.isDownloaded && it.id !in givenUp && !it.soundCloudPreview }

    /** A queue DAO where one of the playlist's songs is waiting or running. */
    private fun songsQueued(): com.stash.core.data.db.dao.DownloadQueueDao = mock {
        on { observeGivenUpTrackIds(any()) } doReturn flowOf(emptyList())
        on { observeHasQueuedSongs(any()) } doReturn flowOf(true)
    }

    /** A queue DAO where none of the playlist's songs is waiting or running (Clear queue stopped them). */
    private fun nothingQueued(): com.stash.core.data.db.dao.DownloadQueueDao = mock {
        on { observeGivenUpTrackIds(any()) } doReturn flowOf(emptyList())
        on { observeHasQueuedSongs(any()) } doReturn flowOf(false)
    }

    /**
     * Collects [PlaylistDetailViewModel.userMessages] into a list for the life
     * of the test. Mirrors the flow-collection harness in
     * [LikedSongsDetailViewModelTest] / [MixOfflineTapGuardTest].
     */
    private fun kotlinx.coroutines.test.TestScope.collectMessages(
        vm: PlaylistDetailViewModel,
    ): List<String> {
        val messages = mutableListOf<String>()
        backgroundScope.launch { vm.userMessages.collect { messages.add(it) } }
        runCurrent()
        return messages
    }

    private fun playerRepoMock(): PlayerRepository = mock {
        MutableStateFlow(PlayerState()).let { s -> on { playerState } doReturn s; on { shownState } doReturn s }
    }

    private fun musicRepoMock(): MusicRepository = mock {
        on { getSongsByPlaylist(any()) } doReturn flowOf(emptyList())
        on { getShownTracksByPlaylist(any()) } doReturn flowOf(emptyList())
        on { observePlaylist(any()) } doReturn flowOf(null)
        on { getPickablePlaylists() } doReturn flowOf(emptyList())
        onBlocking { queueDownload(any()) } doReturn true
        onBlocking { requestDownload(any()) } doReturn DownloadRequestResult.QUEUED
        onBlocking {
            removeTrackFromPlaylistAndMaybeDelete(any(), any(), any())
        } doReturn MusicRepository.CascadeRemovalSummary(
            deleted = 0, keptProtected = 0, keptElsewhere = 0, blacklisted = 0,
        )
    }

    /**
     * Builds a [PlaylistDetailViewModel] for tests. Collaborators default to
     * plain mocks with the minimum stubs needed for the VM's eager
     * `userPlaylists` field and `init`/`stateIn` flows to start up without
     * NPEs. Tests pass in their own configured repo mock when they verify
     * against it.
     */
    private fun buildVm(
        playerRepository: PlayerRepository = playerRepoMock(),
        musicRepository: MusicRepository = musicRepoMock(),
        playlistImageHelper: PlaylistImageHelper = mock(),
        streamingPreference: StreamingPreference = mock {
            onBlocking { current() } doReturn true
            on { enabled } doReturn flowOf(true)
        },
        connectivityMonitor: ConnectivityMonitor = mock(),
        recipeDao: StashMixRecipeDao = mock {
            on { observeAll() } doReturn flowOf(emptyList())
        },
        discoveryQueueDao: DiscoveryQueueDao = mock {
            on { observeNonFailedCountsByRecipe() } doReturn flowOf(emptyList())
        },
        savedStateHandle: SavedStateHandle = SavedStateHandle(mapOf("playlistId" to 1L)),
        sharedMixRepository: com.stash.core.data.share.SharedMixRepository = mock {
            on { observe(any()) } doReturn flowOf(null)
        },
        // Songs on their way unless a test says otherwise: the button then works as it always has.
        downloadQueueDao: com.stash.core.data.db.dao.DownloadQueueDao = mock {
            on { observeGivenUpTrackIds(any()) } doReturn flowOf(emptyList())
            on { observeHasQueuedSongs(any()) } doReturn flowOf(true)
        },
        orderDao: com.stash.core.data.db.dao.PlaylistOrderDao = mock { on { observeIsCustom(any()) } doReturn flowOf(false) },
        libraryPreferencesStore: LibraryPreferencesStore? = null,
        ownFiles: com.stash.core.data.library.OwnFiles? = null,
    ): PlaylistDetailViewModel = PlaylistDetailViewModel(
        savedStateHandle = savedStateHandle,
        musicRepository = musicRepository,
        playerRepository = playerRepository,
        playlistImageHelper = playlistImageHelper,
        streamingPreference = streamingPreference,
        connectivityMonitor = connectivityMonitor,
        recipeDao = recipeDao,
        discoveryQueueDao = discoveryQueueDao,
        sharedMixRepository = sharedMixRepository,
        downloadQueueDao = downloadQueueDao,
        orderDao = orderDao,
        libraryPreferencesStore = libraryPreferencesStore,
        ownFiles = ownFiles,
    ).apply { sortDispatcher = dispatcher }
}
