package com.stash.feature.nowplaying

import android.content.Context
import app.cash.turbine.test
import app.cash.turbine.testIn
import app.cash.turbine.turbineScope
import com.stash.core.data.lossless.LosslessUpgrader
import com.stash.core.data.prefs.NowPlayingPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.social.LikeCoordinator
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlayerState
import com.stash.core.model.RadioStartResult
import com.stash.core.model.Track
import com.stash.core.model.UpgradeResult
import com.stash.core.model.shownArt
import com.stash.core.model.shownTitle
import com.stash.data.lyrics.LyricsRepository
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.ArtistSummary
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.slot
import io.mockk.verify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * v0.9.18 Task 3 — first tests in :feature:nowplaying.
 *
 * Two test classes, two concerns:
 *  - [NowPlayingViewModelSnackbarCopyTest] pins the pure
 *    [snackbarCopyFor] helper, which maps every UpgradeResult variant
 *    to its user-facing snackbar string.
 *  - [NowPlayingViewModelFindInFlacTest] exercises the
 *    [NowPlayingViewModel.findInFlacForCurrentTrack] action end-to-end,
 *    asserting the "Looking for FLAC…" → result-snackbar emission
 *    sequence and the no-op-when-already-FLAC guard.
 *
 * Snackbar emissions go through [NowPlayingViewModel.userMessages],
 * a `MutableSharedFlow<String>` with `extraBufferCapacity = 1` and
 * `BufferOverflow.DROP_OLDEST`. Two `tryEmit` calls in a row therefore
 * race the collector — without an active subscriber draining the
 * buffer between emits, the first message is dropped. Turbine's
 * `awaitItem()` parks on the channel between emits and gives us the
 * full transcript.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NowPlayingViewModelSnackbarCopyTest {

    private val resources: android.content.res.Resources by lazy { RuntimeEnvironment.getApplication().resources }

    @Test fun `Upgraded maps to "Upgraded to FLAC"`() {
        assertEquals("Upgraded to FLAC", snackbarCopyFor(UpgradeResult.Upgraded, resources))
    }

    @Test fun `NoMatch maps to "No lossless match found"`() {
        assertEquals("No lossless match found", snackbarCopyFor(UpgradeResult.NoMatch, resources))
    }

    @Test fun `Error maps to "Couldn't check lossless sources"`() {
        assertEquals("Couldn't check lossless sources", snackbarCopyFor(UpgradeResult.Error, resources))
    }
}

/**
 * Pins [overlayDisplayTrack] — the codec-badge overlay decision. A
 * streaming MediaItem carries the real served format (codec/bit-depth) in
 * its extras; the displayed Track must adopt it instead of the stale Room
 * `file_format` ("opus") that synced-but-not-downloaded rows keep forever.
 *
 * The bug this guards against: antra plays its lossless FLAC from a LOCAL
 * cache file (`file://`), so the player's `isStreaming` flag — which is
 * `true` only for http(s) URIs — is false, and the overlay was skipped,
 * leaving a real 24-bit FLAC mislabeled "OPUS". The fix keys the overlay
 * on the MediaItem actually carrying a stream origin, not the URI scheme.
 */
class NowPlayingCodecOverlayTest {

    private fun streamTrack(
        id: Long = 1L,
        fileFormat: String,
        origin: String?,
        bits: Int? = null,
        youtubeId: String? = null,
    ) = Track(
        id = id,
        title = "t",
        artist = "a",
        fileFormat = fileFormat,
        bitsPerSample = bits,
        streamOrigin = origin,
        youtubeId = youtubeId,
    )

    @Test fun `antra file-stream overlays FLAC even though isStreaming is false`() {
        // antra serves a file:// FLAC, so the player reports isStreaming=false.
        val base = streamTrack(fileFormat = "opus", origin = null) // stale Room row
        val streamFormat = streamTrack(fileFormat = "flac", origin = "antra", bits = 24)

        val result = overlayDisplayTrack(
            isHttpStreaming = false,
            streamFormat = streamFormat,
            baseTrack = base,
        )

        assertEquals("flac", result?.fileFormat)
        assertEquals(24, result?.bitsPerSample)
        assertEquals("antra", result?.streamOrigin)
    }

    /**
     * A YouTube stream whose real codec IS "opus" must still overlay.
     *
     * The old guard was `fileFormat != "opus"`, written when "opus" only ever
     * appeared as the Room default for a never-downloaded row. Once the YouTube
     * client chain settled on itag 251 the served codec genuinely IS opus, so
     * that test rejected the true format as "not real" and skipped the whole
     * overlay — taking [Track.streamOrigin] with it. Now Playing therefore
     * showed a bare "OPUS" and never "· via YT", for every YouTube track.
     *
     * The value can't separate "unset default" from "genuinely Opus"; the
     * origin can, which is what this pins.
     */
    @Test fun `youtube opus stream still overlays so the via-YT origin survives`() {
        val base = streamTrack(fileFormat = "opus", origin = null) // stale Room row
        val streamFormat = streamTrack(fileFormat = "opus", origin = "youtube")

        val result = overlayDisplayTrack(
            isHttpStreaming = true,
            streamFormat = streamFormat,
            baseTrack = base,
        )

        assertEquals("opus", result?.fileFormat)
        // The assertion that actually fails against the old guard.
        assertEquals("youtube", result?.streamOrigin)
    }

    /** The Tidal origin must reach the display track: it is what names "Tidal" in Now Playing. */
    @Test fun `tidal stream overlays its origin for the service label`() {
        val base = streamTrack(fileFormat = "opus", origin = null)
        val streamFormat = streamTrack(fileFormat = "aac", origin = "tidal")

        val result = overlayDisplayTrack(isHttpStreaming = true, streamFormat = streamFormat, baseTrack = base)

        assertEquals("tidal", result?.streamOrigin)
        assertEquals("Tidal", com.stash.core.media.streaming.StreamService.displayName(result?.streamOrigin))
    }

    @Test fun `http stream still overlays FLAC`() {
        val base = streamTrack(fileFormat = "opus", origin = null)
        val streamFormat = streamTrack(fileFormat = "flac", origin = "kennyy", bits = 24)

        val result = overlayDisplayTrack(
            isHttpStreaming = true,
            streamFormat = streamFormat,
            baseTrack = base,
        )

        assertEquals("flac", result?.fileFormat)
    }

    @Test fun `downloaded track is not overlaid (no stream origin, not http)`() {
        // A local downloaded FLAC: the active MediaItem carries no stream
        // codec, so streamFormat defaults to opus/no-origin. Must keep the
        // Room row's real format untouched.
        val base = streamTrack(id = 5L, fileFormat = "flac", origin = null)
        val streamFormat = streamTrack(id = 5L, fileFormat = "opus", origin = null)

        val result = overlayDisplayTrack(
            isHttpStreaming = false,
            streamFormat = streamFormat,
            baseTrack = base,
        )

        assertEquals("flac", result?.fileFormat) // unchanged base, no overlay
        assertEquals(base, result)
    }

    @Test fun `no overlay when stream format itself is opus`() {
        // A YouTube-fallback stream genuinely IS opus — don't fabricate FLAC.
        val base = streamTrack(fileFormat = "opus", origin = null)
        val streamFormat = streamTrack(fileFormat = "opus", origin = "youtube")

        val result = overlayDisplayTrack(
            isHttpStreaming = true,
            streamFormat = streamFormat,
            baseTrack = base,
        )

        assertEquals("opus", result?.fileFormat)
    }

    /**
     * While a catalog's audio plays, Now Playing draws the catalog's words and cover, but the song stays the
     * row: its id and YouTube id (what the like state, sharing, the menu and the queue key on) and its own
     * title, artist and cover. Only [Track.playingAs] rides over it.
     */
    @Test fun `a catalog shown while it plays rides over the row, which keeps its identity`() {
        val row = Track(
            id = 7L, title = "Song (Official Video)", artist = "ArtistVEVO", album = "",
            albumArtUrl = "https://i.ytimg.com/vi/abc/hqdefault.jpg", youtubeId = "abc", fileFormat = "opus",
        )
        val catalog = com.stash.core.model.CatalogDetails("Song (Live)", "Artist", "Live at Wembley", "https://tidal/cover.jpg")
        val fromPlayer = streamTrack(id = 7L, fileFormat = "flac", origin = "tidal", bits = 16, youtubeId = "abc")
            .copy(playingAs = catalog)

        val result = overlayDisplayTrack(isHttpStreaming = true, streamFormat = fromPlayer, baseTrack = row)!!

        assertEquals(7L, result.id)
        assertEquals("abc", result.youtubeId)
        assertEquals("Song (Official Video)", result.title)
        assertEquals("ArtistVEVO", result.artist)
        assertEquals("https://i.ytimg.com/vi/abc/hqdefault.jpg", result.albumArtUrl)
        assertEquals(catalog, result.playingAs)
        // What the screen draws: the catalog's own words for the audio heard, the live version named as such.
        assertEquals("Song (Live)", result.shownTitle)
        assertEquals("https://tidal/cover.jpg", result.shownArt)
        assertEquals("flac", result.fileFormat)
    }

    @Test fun `a downloaded catalog file's words ride over its row too, with the row's own format`() {
        // A marked FLAC (no stream origin): the format is the row's truth, the words the file's catalog.
        val row = Track(id = 9L, title = "song", artist = "artist", fileFormat = "flac", isDownloaded = true)
        val catalog = com.stash.core.model.CatalogDetails("Song", "Artist", "Album")
        val fromPlayer = streamTrack(id = 9L, fileFormat = "opus", origin = null).copy(playingAs = catalog)

        val result = overlayDisplayTrack(isHttpStreaming = false, streamFormat = fromPlayer, baseTrack = row)!!

        assertEquals(row.copy(playingAs = catalog), result)
    }

    @Test fun `another song's shown words never ride over the row`() {
        val row = Track(id = 9L, title = "mine", artist = "me")
        val other = streamTrack(id = 10L, fileFormat = "flac", origin = "tidal")
            .copy(playingAs = com.stash.core.model.CatalogDetails("Theirs", "Them"))

        assertEquals(row, overlayDisplayTrack(isHttpStreaming = true, streamFormat = other, baseTrack = row))
    }

    @Test fun `null base track returns null`() {
        assertEquals(
            null,
            overlayDisplayTrack(
                isHttpStreaming = false,
                streamFormat = streamTrack(fileFormat = "flac", origin = "antra"),
                baseTrack = null,
            ),
        )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NowPlayingViewModelFindInFlacTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val playerStateFlow = MutableStateFlow(PlayerState())
    private val positionFlow = MutableStateFlow(0L)

    private val playerRepository: PlayerRepository = mockk(relaxed = true) {
        every { playerState } returns playerStateFlow
        every { currentPosition } returns positionFlow
    }
    private val musicRepository: MusicRepository = mockk(relaxed = true) {
        every { observeTrackById(any()) } returns flowOf(null)
        every { getPickablePlaylists() } returns flowOf(emptyList())
    }
    private val likeCoordinator: LikeCoordinator = mockk(relaxed = true) {
        every { mirrorFailures } returns MutableSharedFlow()
    }
    private val upgrader: LosslessUpgrader = mockk()
    // v0.9.36 Task 12 — Now Playing now depends on the lyrics repository
    // (for the lyrics sheet) and an application Context (used as a
    // sink for WorkManager.getInstance on the priority-fetch path).
    // These tests don't exercise either surface, so a relaxed mock for
    // both is enough to satisfy the constructor.
    private val lyricsRepository: LyricsRepository = mockk(relaxed = true)
    private val appContext: Context get() = RuntimeEnvironment.getApplication()

    private fun newViewModel(
        nowPlayingPreference: NowPlayingPreference = mockk(relaxed = true),
    ): NowPlayingViewModel = NowPlayingViewModel(
        playerRepository = playerRepository,
        musicRepository = musicRepository,
        likeCoordinator = likeCoordinator,
        losslessUpgrader = upgrader,
        lyricsRepository = lyricsRepository,
        lyricsPreference = mockk(relaxed = true),
        nowPlayingPreference = nowPlayingPreference,
        lyricsSidecarWriter = mockk(relaxed = true),
        appContext = appContext,
        sleepTimerController = mockk(relaxed = true),
        ytMusicApiClient = mockk(relaxed = true),
    )

    private val nonFlacTrack = Track(
        id = 42L,
        title = "song",
        artist = "artist",
        fileFormat = "opus",
    )
    private val flacTrack = nonFlacTrack.copy(id = 99L, fileFormat = "flac")

    @Test fun `cold persisted false stays unloaded until preference emits`() = runTest(dispatcher) {
        val releasePreference = CompletableDeferred<Unit>()
        val preference = mockk<NowPlayingPreference> {
            every { ambientStyle } returns kotlinx.coroutines.flow.flowOf(com.stash.core.data.prefs.AmbientStyle.SOFT_GLOW)
            every { pinnedActions } returns kotlinx.coroutines.flow.flowOf(com.stash.core.data.prefs.NowPlayingAction.DefaultPins)
            every { cycleAlbumArt } returns kotlinx.coroutines.flow.flowOf(false)
            every { fullArt } returns kotlinx.coroutines.flow.flowOf(false)
            every { fullArtZoom } returns kotlinx.coroutines.flow.flowOf(1.4f)
            every { coverTransition } returns kotlinx.coroutines.flow.flowOf(null)
            every { fullArtPan } returns kotlinx.coroutines.flow.flowOf(com.stash.core.data.prefs.FullArtPan.NORMAL)
            every { fullArtBlend } returns kotlinx.coroutines.flow.flowOf(com.stash.core.data.prefs.FullArtBlend.BLURRED)
            every { titleAlign } returns kotlinx.coroutines.flow.flowOf(com.stash.core.data.prefs.NpTitleAlign.CENTER)
            every { titleButton } returns kotlinx.coroutines.flow.flowOf(com.stash.core.data.prefs.TitleButton.SLEEP_TIMER)
            every { ambientAnimationEnabled } returns flow {
                releasePreference.await()
                emit(false)
            }
        }
        val vm = newViewModel(preference)

        vm.ambientAnimationEnabled.test {
            assertEquals(null, awaitItem())
            releasePreference.complete(Unit)
            assertEquals(false, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    /**
     * The action's body emits "Looking for FLAC…", calls `upgradeToLossless`,
     * then emits the result. Because [NowPlayingViewModel.userMessages] is a
     * `MutableSharedFlow` with `extraBufferCapacity = 1` and `DROP_OLDEST`,
     * these two `tryEmit` calls must be separated by a real suspension —
     * otherwise the second one races the collector and overwrites the first.
     *
     * In production this naturally happens: `LosslessUpgrader.upgradeToLossless`
     * does network I/O and DB work, so the coroutine yields well before the
     * second emit. In the JVM test we stub the call with `coAnswers { yield() }`
     * to reproduce that yield without modeling the full pipeline.
     */
    private fun stubUpgrade(result: UpgradeResult) {
        coEvery { upgrader.upgradeToLossless(any()) } coAnswers {
            yield()
            result
        }
    }

    @Test fun `Find in FLAC finishes after the user leaves Now Playing`() = runTest(dispatcher) {
        // Leaving Now Playing clears its entry-scoped ViewModel; the upgrade (resolve + download,
        // inline) used to run in viewModelScope and was cancelled mid-download.
        val gate = CompletableDeferred<Unit>()
        var finished = false
        coEvery { upgrader.upgradeToLossless(any()) } coAnswers {
            gate.await()
            finished = true
            UpgradeResult.Upgraded
        }
        playerStateFlow.value = playerStateFlow.value.copy(currentTrack = nonFlacTrack)
        val store = androidx.lifecycle.ViewModelStore()
        val vm = newViewModel()
        store.put("now-playing", vm)
        advanceUntilIdle()

        vm.findInFlacForCurrentTrack()
        store.clear() // swipe Now Playing away mid-upgrade
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(true, finished)
    }

    @Test fun `findInFlacForCurrentTrack happy path emits looking then upgraded`() = runTest(dispatcher) {
        stubUpgrade(UpgradeResult.Upgraded)
        playerStateFlow.value = playerStateFlow.value.copy(currentTrack = nonFlacTrack)
        val vm = newViewModel()
        advanceUntilIdle()

        vm.userMessages.test {
            vm.findInFlacForCurrentTrack()
            assertEquals("Looking for FLAC\u2026", awaitItem())
            assertEquals("Upgraded to FLAC", awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test fun `findInFlacForCurrentTrack no-match path`() = runTest(dispatcher) {
        stubUpgrade(UpgradeResult.NoMatch)
        playerStateFlow.value = playerStateFlow.value.copy(currentTrack = nonFlacTrack)
        val vm = newViewModel()
        advanceUntilIdle()

        vm.userMessages.test {
            vm.findInFlacForCurrentTrack()
            assertEquals("Looking for FLAC\u2026", awaitItem())
            assertEquals("No lossless match found", awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test fun `findInFlacForCurrentTrack error path`() = runTest(dispatcher) {
        stubUpgrade(UpgradeResult.Error)
        playerStateFlow.value = playerStateFlow.value.copy(currentTrack = nonFlacTrack)
        val vm = newViewModel()
        advanceUntilIdle()

        vm.userMessages.test {
            vm.findInFlacForCurrentTrack()
            assertEquals("Looking for FLAC\u2026", awaitItem())
            assertEquals("Couldn't check lossless sources", awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test fun `findInFlacForCurrentTrack no-op when current track is FLAC`() = runTest(dispatcher) {
        playerStateFlow.value = playerStateFlow.value.copy(currentTrack = flacTrack)
        val vm = newViewModel()
        advanceUntilIdle()

        vm.userMessages.test {
            vm.findInFlacForCurrentTrack()
            advanceUntilIdle()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }

        coVerify(exactly = 0) { upgrader.upgradeToLossless(any()) }
    }
}

/**
 * v0.9.52: the heart routes through LikeCoordinator (local + optional
 * external mirroring) instead of the local-only repository.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingViewModelLikeRoutingTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val playerStateFlow = MutableStateFlow(PlayerState())
    private val positionFlow = MutableStateFlow(0L)

    private val playerRepository: PlayerRepository = mockk(relaxed = true) {
        every { playerState } returns playerStateFlow
        every { currentPosition } returns positionFlow
    }
    private val musicRepository: MusicRepository = mockk(relaxed = true) {
        every { observeTrackById(any()) } returns flowOf(null)
        every { getPickablePlaylists() } returns flowOf(emptyList())
    }
    private val likeCoordinator: LikeCoordinator = mockk(relaxed = true) {
        every { mirrorFailures } returns MutableSharedFlow()
    }
    private val upgrader: LosslessUpgrader = mockk(relaxed = true)
    private val lyricsRepository: LyricsRepository = mockk(relaxed = true)
    private val appContext: Context get() = RuntimeEnvironment.getApplication()

    private fun newViewModel(): NowPlayingViewModel = NowPlayingViewModel(
        playerRepository = playerRepository,
        musicRepository = musicRepository,
        likeCoordinator = likeCoordinator,
        losslessUpgrader = upgrader,
        lyricsRepository = lyricsRepository,
        lyricsPreference = mockk(relaxed = true),
        nowPlayingPreference = mockk(relaxed = true),
        lyricsSidecarWriter = mockk(relaxed = true),
        appContext = appContext,
        sleepTimerController = mockk(relaxed = true),
        ytMusicApiClient = mockk(relaxed = true),
    )

    private val unlikedTrack = Track(id = 42L, title = "song", artist = "artist", stashLikedAt = null)
    private val likedTrack = unlikedTrack.copy(stashLikedAt = 123L)

    @Test fun `onLikeTap routes through LikeCoordinator with resolved id and new state`() =
        runTest(dispatcher) {
            coEvery { musicRepository.ensureTrackPersisted(any()) } returns 42L
            playerStateFlow.value = playerStateFlow.value.copy(currentTrack = unlikedTrack)
            val vm = newViewModel()
            advanceUntilIdle()

            vm.onLikeTap()
            advanceUntilIdle()

            coVerify { likeCoordinator.setLiked(42L, true) }
        }

    @Test fun `onLikeTap on a liked track requests un-like`() = runTest(dispatcher) {
        coEvery { musicRepository.ensureTrackPersisted(any()) } returns 42L
        playerStateFlow.value = playerStateFlow.value.copy(currentTrack = likedTrack)
        val vm = newViewModel()
        advanceUntilIdle()

        vm.onLikeTap()
        advanceUntilIdle()

        coVerify { likeCoordinator.setLiked(42L, false) }
    }
}

/**
 * Tap on the Now Playing track block → resolve the playing artist's NAME to
 * a YT browseId and emit a one-shot [ArtistNavTarget] carrying the current
 * album as `focusAlbum`. Resolve miss/failure → snackbar, no nav. No-op when
 * nothing is playing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NowPlayingViewModelTrackTapTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val playerStateFlow = MutableStateFlow(PlayerState())
    private val positionFlow = MutableStateFlow(0L)

    private val playerRepository: PlayerRepository = mockk(relaxed = true) {
        every { playerState } returns playerStateFlow
        every { currentPosition } returns positionFlow
    }
    private val musicRepository: MusicRepository = mockk(relaxed = true) {
        every { observeTrackById(any()) } returns flowOf(null)
        every { getPickablePlaylists() } returns flowOf(emptyList())
    }
    private val likeCoordinator: LikeCoordinator = mockk(relaxed = true) {
        every { mirrorFailures } returns MutableSharedFlow()
    }
    private val upgrader: LosslessUpgrader = mockk(relaxed = true)
    private val lyricsRepository: LyricsRepository = mockk(relaxed = true)
    private val appContext: Context get() = RuntimeEnvironment.getApplication()

    private fun newViewModel(api: YTMusicApiClient): NowPlayingViewModel = NowPlayingViewModel(
        playerRepository = playerRepository,
        musicRepository = musicRepository,
        likeCoordinator = likeCoordinator,
        losslessUpgrader = upgrader,
        lyricsRepository = lyricsRepository,
        lyricsPreference = mockk(relaxed = true),
        nowPlayingPreference = mockk(relaxed = true),
        lyricsSidecarWriter = mockk(relaxed = true),
        appContext = appContext,
        sleepTimerController = mockk(relaxed = true),
        ytMusicApiClient = api,
    )

    @Test fun `startRadioFromCurrent seeds a song radio from the playing track`() = runTest(dispatcher) {
        // A youtubeId-bearing track makes liveTrackFlow fall through to a
        // by-youtubeId Room lookup; stub it so the combine can populate currentTrack.
        every { musicRepository.observeTrackByYoutubeId(any()) } returns flowOf(null)
        // Explicit result — a relaxed-mock RadioStartResult matches no branch
        // of the VM's exhaustive when.
        coEvery { playerRepository.startRadio(any(), any()) } returns RadioStartResult.Started
        playerStateFlow.value = playerStateFlow.value.copy(
            currentTrack = Track(id = 7L, title = "song", artist = "artist", youtubeId = "vid42"),
        )
        val vm = newViewModel(mockk(relaxed = true))
        advanceUntilIdle()

        vm.startRadioFromCurrent()
        advanceUntilIdle()

        val seedSlot = slot<com.stash.core.data.radio.RadioSeed>()
        // keepCurrent MUST be true — the seed is the currently-playing track, so
        // the player keeps it playing instead of restarting it.
        coVerify { playerRepository.startRadio(capture(seedSlot), keepCurrent = true) }
        val seed = seedSlot.captured as com.stash.core.data.radio.RadioSeed.Song
        assertEquals("song", seed.title)
        assertEquals("artist", seed.artist)
        assertEquals("vid42", seed.ytVideoId)
    }

    @Test fun `the radio button opens the Start a radio sheet on the playing song`() = runTest(dispatcher) {
        every { musicRepository.observeTrackByYoutubeId(any()) } returns flowOf(null)
        playerStateFlow.value = playerStateFlow.value.copy(
            currentTrack = Track(id = 7L, title = "song", artist = "artist", youtubeId = "vid42"),
        )
        val vm = newViewModel(mockk(relaxed = true))
        advanceUntilIdle()

        vm.openRadioSheet()

        val from = slot<com.stash.core.media.radio.RadioPick>()
        // keepCurrent: the seed is the song playing, so the station carries on from where it is.
        io.mockk.verify { playerRepository.requestRadio(capture(from), keepCurrent = true) }
        val song = from.captured as com.stash.core.media.radio.RadioPick.Song
        assertEquals("song", song.title)
        assertEquals("artist", song.artist)
        assertEquals("vid42", song.ytVideoId)
        // The sheet starts the station; the button itself starts nothing.
        coVerify(exactly = 0) { playerRepository.startRadio(any(), any()) }
    }

    @Test fun `Radio options opens the sheet on the playing song even when the button would skip it`() = runTest(dispatcher) {
        every { musicRepository.observeTrackByYoutubeId(any()) } returns flowOf(null)
        playerStateFlow.value = playerStateFlow.value.copy(
            currentTrack = Track(id = 7L, title = "song", artist = "artist", youtubeId = "vid42"),
        )
        val vm = newViewModel(mockk(relaxed = true))
        advanceUntilIdle()

        vm.openRadioOptions()

        val from = slot<com.stash.core.media.radio.RadioPick>()
        io.mockk.verify { playerRepository.openRadioSheet(capture(from), keepCurrent = true) }
        assertEquals(com.stash.core.media.radio.RadioPick.Song("song", "artist", "vid42"), from.captured)
        io.mockk.verify(exactly = 0) { playerRepository.requestRadio(any(), any()) }
    }

    @Test fun `Radio options is offered only while Start radio right away is on`() = runTest(dispatcher) {
        val saved = MutableStateFlow(false)
        val vm = NowPlayingViewModel(
            playerRepository = playerRepository,
            musicRepository = musicRepository,
            likeCoordinator = likeCoordinator,
            losslessUpgrader = upgrader,
            lyricsRepository = lyricsRepository,
            lyricsPreference = mockk(relaxed = true),
            nowPlayingPreference = mockk(relaxed = true),
            lyricsSidecarWriter = mockk(relaxed = true),
            appContext = appContext,
            sleepTimerController = mockk(relaxed = true),
            ytMusicApiClient = mockk(relaxed = true),
            radioStartPreference = object : com.stash.core.data.prefs.RadioStartPreference {
                override val atOnce = saved
                override suspend fun setAtOnce(on: Boolean) { saved.value = on }
            },
        )
        backgroundScope.launch { vm.radioStartsAtOnce.collect {} }
        advanceUntilIdle()
        assertEquals(false, vm.radioStartsAtOnce.value)

        saved.value = true
        advanceUntilIdle()

        assertEquals(true, vm.radioStartsAtOnce.value)
    }

    @Test fun `the radar sweep follows a station the player is starting at once`() = runTest(dispatcher) {
        val starting = MutableStateFlow(false)
        every { playerRepository.radioStarting } returns starting
        val vm = newViewModel(mockk(relaxed = true))

        assertEquals(false, vm.radioStarting.value)
        starting.value = true
        assertEquals(true, vm.radioStarting.value)
    }

    @Test fun `stopRadio delegates to the player`() = runTest(dispatcher) {
        val vm = newViewModel(mockk(relaxed = true))
        vm.stopRadio()
        verify { playerRepository.stopRadio() }
    }

    @Test fun `onTrackInfoTapped emits nav target with focusAlbum on resolve success`() =
        runTest(dispatcher) {
            val api = mockk<YTMusicApiClient>()
            coEvery { api.resolveArtist(any()) } returns
                ArtistSummary(id = "UC123", name = "My Bloody Valentine", avatarUrl = "http://a")
            playerStateFlow.value = playerStateFlow.value.copy(
                currentTrack = Track(id = 1L, title = "Sometimes", artist = "My Bloody Valentine", album = "Loveless"),
            )
            val vm = newViewModel(api)
            advanceUntilIdle()

            vm.artistNavEvents.test {
                vm.onTrackInfoTapped()
                val target = awaitItem()
                assertEquals("UC123", target.artistId)
                assertEquals("My Bloody Valentine", target.name)
                assertEquals("Loveless", target.focusAlbum)
                cancelAndIgnoreRemainingEvents()
            }
        }

    /** Blinding Lights tapped in Search: Last.fm filled the row's album as "Now 35" by Various Artists. */
    @Test fun `onTrackInfoTapped opens the song's artist, not its compilation's Various Artists`() =
        runTest(dispatcher) {
            val api = mockk<YTMusicApiClient>()
            coEvery { api.resolveArtist(any()) } returns
                ArtistSummary(id = "UC0WP5P-ufpRfjbNrmOWwLBQ", name = "The Weeknd", avatarUrl = "http://a")
            playerStateFlow.value = playerStateFlow.value.copy(
                currentTrack = Track(
                    id = 20023L, title = "Blinding Lights", artist = "The Weeknd",
                    album = "Now 35", albumArtist = "Various Artists",
                ),
            )
            val vm = newViewModel(api)
            advanceUntilIdle()

            vm.artistNavEvents.test {
                vm.onTrackInfoTapped()
                assertEquals("The Weeknd", awaitItem().name)
                cancelAndIgnoreRemainingEvents()
            }
            coVerify(exactly = 1) { api.resolveArtist("The Weeknd") }
        }

    @Test fun `onTrackInfoTapped emits toast and no nav on null resolve`() =
        runTest(dispatcher) {
            val api = mockk<YTMusicApiClient>()
            coEvery { api.resolveArtist(any()) } returns null
            playerStateFlow.value = playerStateFlow.value.copy(
                currentTrack = Track(id = 1L, title = "x", artist = "Nobody", album = ""),
            )
            val vm = newViewModel(api)
            advanceUntilIdle()

            // Assert BOTH halves of this test's name: the toast fires AND no
            // artistNavEvent is emitted on a failed resolve.
            turbineScope {
                val nav = vm.artistNavEvents.testIn(backgroundScope)
                val msgs = vm.userMessages.testIn(backgroundScope)
                vm.onTrackInfoTapped()
                assertEquals("Couldn't find this artist", msgs.awaitItem())
                nav.expectNoEvents()
                nav.cancel()
                msgs.cancel()
            }
        }

    @Test fun `onTrackInfoTapped is a no-op when nothing is playing`() =
        runTest(dispatcher) {
            val api = mockk<YTMusicApiClient>(relaxed = true)
            val vm = newViewModel(api)
            advanceUntilIdle()

            vm.onTrackInfoTapped()
            advanceUntilIdle()

            coVerify(exactly = 0) { api.resolveArtist(any()) }
        }
}

/**
 * [NowPlayingViewModel.startRadioFromCurrent] tuning state + per-cause
 * messages (spec 2026-07-22 §1): each [RadioStartResult] failure gets its
 * own snackbar, Started stays silent, and [NowPlayingViewModel.radioTuning]
 * gates re-entrant taps while the station build is in flight.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NowPlayingViewModelRadioTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val playerStateFlow = MutableStateFlow(PlayerState())
    private val positionFlow = MutableStateFlow(0L)

    private val playerRepository: PlayerRepository = mockk(relaxed = true) {
        every { playerState } returns playerStateFlow
        every { currentPosition } returns positionFlow
        every { radioSeedLabel } returns MutableStateFlow(null)
    }
    private val musicRepository: MusicRepository = mockk(relaxed = true) {
        every { observeTrackById(any()) } returns flowOf(null)
        every { observeTrackByYoutubeId(any()) } returns flowOf(null)
        every { getPickablePlaylists() } returns flowOf(emptyList())
    }
    private val likeCoordinator: LikeCoordinator = mockk(relaxed = true) {
        every { mirrorFailures } returns MutableSharedFlow()
    }

    private val appContext: Context get() = RuntimeEnvironment.getApplication()

    /** VM with a youtubeId-bearing track already playing. */
    private fun playingVm(): NowPlayingViewModel {
        playerStateFlow.value = playerStateFlow.value.copy(
            currentTrack = Track(id = 7L, title = "song", artist = "artist", youtubeId = "vid42"),
        )
        return NowPlayingViewModel(
            playerRepository = playerRepository,
            musicRepository = musicRepository,
            likeCoordinator = likeCoordinator,
            losslessUpgrader = mockk(relaxed = true),
            lyricsRepository = mockk(relaxed = true),
            lyricsPreference = mockk(relaxed = true),
            nowPlayingPreference = mockk(relaxed = true),
            lyricsSidecarWriter = mockk(relaxed = true),
            appContext = appContext,
            sleepTimerController = mockk(relaxed = true),
            ytMusicApiClient = mockk(relaxed = true),
        )
    }

    @Test fun `startRadio maps each failure to its own message and toggles tuning`() =
        runTest(dispatcher) {
            val vm = playingVm()
            advanceUntilIdle()

            vm.userMessages.test {
                coEvery { playerRepository.startRadio(any(), any()) } returns
                    RadioStartResult.PlayerNotReady
                vm.startRadioFromCurrent()
                advanceUntilIdle()
                assertEquals(
                    appContext.getString(com.stash.core.media.R.string.radio_failed_player_not_ready),
                    awaitItem(),
                )

                coEvery { playerRepository.startRadio(any(), any()) } returns
                    RadioStartResult.NoStation
                vm.startRadioFromCurrent()
                advanceUntilIdle()
                assertEquals(
                    appContext.getString(com.stash.core.media.R.string.radio_failed_no_station),
                    awaitItem(),
                )

                coEvery { playerRepository.startRadio(any(), any()) } returns
                    RadioStartResult.DownloadMode
                vm.startRadioFromCurrent()
                advanceUntilIdle()
                assertEquals(
                    appContext.getString(com.stash.core.media.R.string.radio_failed_download_mode),
                    awaitItem(),
                )

                coEvery { playerRepository.startRadio(any(), any()) } returns
                    RadioStartResult.Started
                vm.startRadioFromCurrent()
                advanceUntilIdle()
                // Started emits no message; tuning returned to false.
                assertEquals(false, vm.radioTuning.value)
                expectNoEvents()
            }
        }

    @Test fun `taps while tuning are ignored`() = runTest(dispatcher) {
        val vm = playingVm()
        advanceUntilIdle()

        val gate = CompletableDeferred<RadioStartResult>()
        coEvery { playerRepository.startRadio(any(), any()) } coAnswers { gate.await() }

        vm.startRadioFromCurrent() // suspends inside the repo call; tuning stays true
        assertEquals(true, vm.radioTuning.value)
        vm.startRadioFromCurrent() // ignored — still tuning
        gate.complete(RadioStartResult.Started)
        advanceUntilIdle()

        assertEquals(false, vm.radioTuning.value)
        coVerify(exactly = 1) { playerRepository.startRadio(any(), any()) }
    }
}

/**
 * Play/pause keys on the player's intent (playWhenReady), not isPlaying: while a stream buffers
 * Media3 reports isPlaying=false with playWhenReady=true, and a toggle on isPlaying sent the tap
 * to play() — a no-op — so a stalled stream could not be paused.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingViewModelPlayPauseTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val playerStateFlow = MutableStateFlow(PlayerState())

    private val playerRepository: PlayerRepository = mockk(relaxed = true) {
        every { playerState } returns playerStateFlow
        every { currentPosition } returns MutableStateFlow(0L)
    }
    private val musicRepository: MusicRepository = mockk(relaxed = true) {
        every { observeTrackById(any()) } returns flowOf(null)
        every { observeTrackByYoutubeId(any()) } returns flowOf(null)
    }

    private fun newViewModel(): NowPlayingViewModel = NowPlayingViewModel(
        playerRepository = playerRepository,
        musicRepository = musicRepository,
        likeCoordinator = mockk(relaxed = true) { every { mirrorFailures } returns MutableSharedFlow() },
        losslessUpgrader = mockk(relaxed = true),
        lyricsRepository = mockk(relaxed = true),
        lyricsPreference = mockk(relaxed = true),
        nowPlayingPreference = mockk(relaxed = true),
        lyricsSidecarWriter = mockk(relaxed = true),
        appContext = RuntimeEnvironment.getApplication(),
        sleepTimerController = mockk(relaxed = true),
        ytMusicApiClient = mockk(relaxed = true),
    )

    private val track = Track(id = 7L, title = "song", artist = "artist")

    @Test fun `a tap while buffering pauses`() = runTest(dispatcher) {
        playerStateFlow.value = PlayerState(
            currentTrack = track, isPlaying = false, isBuffering = true, playWhenReady = true,
        )
        val vm = newViewModel()
        advanceUntilIdle()

        vm.onPlayPauseClick()
        advanceUntilIdle()

        coVerify(exactly = 1) { playerRepository.pause() }
        coVerify(exactly = 0) { playerRepository.play() }
    }

    @Test fun `a tap while paused plays`() = runTest(dispatcher) {
        playerStateFlow.value = PlayerState(currentTrack = track, isPlaying = false, playWhenReady = false)
        val vm = newViewModel()
        advanceUntilIdle()

        vm.onPlayPauseClick()
        advanceUntilIdle()

        coVerify(exactly = 1) { playerRepository.play() }
        coVerify(exactly = 0) { playerRepository.pause() }
    }
}

/**
 * A radio/search/queue stream plays under a transient `videoId.hashCode()` id with no library
 * row. Save to Playlist, Flag and Delete used that raw id: the writes found no row and silently
 * did nothing, while Flag and Delete still toasted success. They now persist first (as Like and
 * Download do), and a delete with nothing to delete says so.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NowPlayingViewModelTransientTrackTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val stream = Track(id = "vid42".hashCode().toLong(), title = "song", artist = "artist", youtubeId = "vid42")
    private val playerStateFlow = MutableStateFlow(PlayerState(currentTrack = stream))

    private val playerRepository: PlayerRepository = mockk(relaxed = true) {
        every { playerState } returns playerStateFlow
        every { currentPosition } returns MutableStateFlow(0L)
    }
    private val musicRepository: MusicRepository = mockk(relaxed = true) {
        // No row by id or by YouTube id: a stream not in the library.
        every { observeTrackById(any()) } returns flowOf(null)
        every { observeTrackByYoutubeId(any()) } returns flowOf(null)
        coEvery { ensureTrackPersisted(any()) } returns 900L
        coEvery { createPlaylist(any()) } returns 55L
    }

    private fun newViewModel(): NowPlayingViewModel = NowPlayingViewModel(
        playerRepository = playerRepository,
        musicRepository = musicRepository,
        likeCoordinator = mockk(relaxed = true) { every { mirrorFailures } returns MutableSharedFlow() },
        losslessUpgrader = mockk(relaxed = true),
        lyricsRepository = mockk(relaxed = true),
        lyricsPreference = mockk(relaxed = true),
        nowPlayingPreference = mockk(relaxed = true),
        lyricsSidecarWriter = mockk(relaxed = true),
        appContext = RuntimeEnvironment.getApplication(),
        sleepTimerController = mockk(relaxed = true),
        ytMusicApiClient = mockk(relaxed = true),
    )

    @Test fun `save to playlist persists the stream and adds its real id`() = runTest(dispatcher) {
        val vm = newViewModel()
        advanceUntilIdle()

        vm.userMessages.test {
            vm.saveTrackToPlaylist(stream, playlistId = 7L)
            advanceUntilIdle()
            assertEquals("Saved to playlist.", awaitItem())
        }
        coVerify { musicRepository.addTrackToPlaylist(900L, 7L) }
        coVerify(exactly = 0) { musicRepository.addTrackToPlaylist(stream.id, any()) }
    }

    @Test fun `new playlist gets the persisted id, not an empty list`() = runTest(dispatcher) {
        val vm = newViewModel()
        advanceUntilIdle()

        vm.createPlaylistAndAddTrack("Road trip", stream)
        advanceUntilIdle()

        coVerify { musicRepository.addTrackToPlaylist(900L, 55L) }
    }

    @Test fun `a failed persist says so and creates nothing`() = runTest(dispatcher) {
        coEvery { musicRepository.ensureTrackPersisted(any()) } throws IllegalStateException("db")
        val vm = newViewModel()
        advanceUntilIdle()

        vm.userMessages.test {
            vm.createPlaylistAndAddTrack("Road trip", stream)
            advanceUntilIdle()
            assertEquals("Couldn't create the playlist.", awaitItem())
        }
        coVerify(exactly = 0) { musicRepository.createPlaylist(any()) }
    }

    @Test fun `flag targets the persisted row`() = runTest(dispatcher) {
        val vm = newViewModel()
        advanceUntilIdle()

        vm.flagCurrentTrackAsWrongMatch()
        advanceUntilIdle()

        coVerify { musicRepository.setMatchFlagged(900L, true) }
    }

    @Test fun `flag goes straight to the fix on the persisted row, no toast pointing to Sync`() = runTest(dispatcher) {
        val vm = newViewModel()
        advanceUntilIdle()

        turbineScope {
            val fixes = vm.matchFixEvents.testIn(backgroundScope)
            val messages = vm.userMessages.testIn(backgroundScope)
            vm.flagCurrentTrackAsWrongMatch()
            advanceUntilIdle()

            // The persisted id, not the stream's transient one: Failed Matches lists the row by it.
            assertEquals(900L, fixes.awaitItem())
            messages.expectNoEvents()
            fixes.cancelAndIgnoreRemainingEvents()
            messages.cancelAndIgnoreRemainingEvents()
        }
        coVerify { musicRepository.setMatchFlagged(900L, true) }
    }

    @Test fun `a flag that couldn't be saved opens nothing and says so`() = runTest(dispatcher) {
        coEvery { musicRepository.ensureTrackPersisted(any()) } throws IllegalStateException("db")
        val vm = newViewModel()
        advanceUntilIdle()

        turbineScope {
            val fixes = vm.matchFixEvents.testIn(backgroundScope)
            val messages = vm.userMessages.testIn(backgroundScope)
            vm.flagCurrentTrackAsWrongMatch()
            advanceUntilIdle()

            assertEquals("Couldn't flag this song.", messages.awaitItem())
            fixes.expectNoEvents()
            fixes.cancelAndIgnoreRemainingEvents()
            messages.cancelAndIgnoreRemainingEvents()
        }
        coVerify(exactly = 0) { musicRepository.setMatchFlagged(any(), any()) }
    }

    @Test fun `delete of a stream not in the library does nothing and says so`() = runTest(dispatcher) {
        val vm = newViewModel()
        advanceUntilIdle()

        vm.userMessages.test {
            vm.deleteCurrentTrack(alsoBlock = false)
            advanceUntilIdle()
            assertEquals("This song isn't in your library, so there's nothing to delete.", awaitItem())
        }
        coVerify(exactly = 0) { playerRepository.skipNext() }
        coVerify(exactly = 0) { musicRepository.deleteTrack(any()) }
    }

    @Test fun `block persists the stream so the block has an identity`() = runTest(dispatcher) {
        val vm = newViewModel()
        advanceUntilIdle()

        vm.userMessages.test {
            vm.deleteCurrentTrack(alsoBlock = true)
            advanceUntilIdle()
            assertEquals("Blocked from future syncs.", awaitItem())
        }
        coVerify { musicRepository.blacklistTrack(900L) }
    }
}

/**
 * The 250ms position tick lives in its own StateFlow, not in [NowPlayingUiState]: as a uiState
 * field it re-ran all of Now Playing and the app-wide MiniPlayer four times a second.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingViewModelPositionTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val positionFlow = MutableStateFlow(0L)
    private val playerRepository: PlayerRepository = mockk(relaxed = true) {
        every { playerState } returns MutableStateFlow(
            PlayerState(currentTrack = Track(id = 7L, title = "song", artist = "artist"), isPlaying = true, durationMs = 200_000L),
        )
        every { currentPosition } returns positionFlow
    }

    private fun newViewModel(): NowPlayingViewModel = NowPlayingViewModel(
        playerRepository = playerRepository,
        musicRepository = mockk(relaxed = true) {
            every { observeTrackById(any()) } returns flowOf(null)
            every { observeTrackByYoutubeId(any()) } returns flowOf(null)
        },
        likeCoordinator = mockk(relaxed = true) { every { mirrorFailures } returns MutableSharedFlow() },
        losslessUpgrader = mockk(relaxed = true),
        lyricsRepository = mockk(relaxed = true),
        lyricsPreference = mockk(relaxed = true),
        nowPlayingPreference = mockk(relaxed = true),
        lyricsSidecarWriter = mockk(relaxed = true),
        appContext = RuntimeEnvironment.getApplication(),
        sleepTimerController = mockk(relaxed = true),
        ytMusicApiClient = mockk(relaxed = true),
    )

    @Test fun `position ticks move positionMs without re-emitting uiState`() = runTest(dispatcher) {
        val vm = newViewModel()
        advanceUntilIdle()
        val positions = mutableListOf<Long>()
        backgroundScope.launch { vm.positionMs.collect { positions += it } }
        advanceUntilIdle()

        vm.uiState.test {
            awaitItem() // the settled state
            positionFlow.value = 250L
            positionFlow.value = 500L
            advanceUntilIdle()
            expectNoEvents()
        }
        assertEquals(500L, positions.last())
        assertEquals(0.0025f, progressFraction(500L, 200_000L), 0.00001f)
        assertEquals(0f, progressFraction(500L, 0L), 0f)
    }
}

/**
 * The queue sheet's Undo after a swipe-remove: the song goes back on the row it left, as its
 * library row (the sheet's rows are the player's slim copies, with no file path, which would come
 * back as streams), and never at or before the song that is playing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NowPlayingViewModelQueueUndoTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    // dateAdded pinned: it defaults to the current time, so two track(7) calls a millisecond
    // apart were different songs to an equality check.
    private fun track(id: Long) = Track(id = id, title = "T$id", artist = "A", dateAdded = 0L)
    private val queue = (1L..5L).map(::track)
    private val downloaded = Track(id = 4L, title = "T4", artist = "A", isDownloaded = true, filePath = "/music/4.flac")
    private val playerStateFlow = MutableStateFlow(PlayerState(currentTrack = queue[1], queue = queue, currentIndex = 1))

    private val playerRepository: PlayerRepository = mockk(relaxed = true) {
        every { playerState } returns playerStateFlow
        every { currentPosition } returns MutableStateFlow(0L)
        coEvery { insertInQueue(any(), any()) } returns true
    }
    private val musicRepository: MusicRepository = mockk(relaxed = true) {
        every { observeTrackById(any()) } returns flowOf(null)
        every { observeTrackById(4L) } returns flowOf(downloaded)
        every { observeTrackByYoutubeId(any()) } returns flowOf(null)
    }

    private fun newViewModel(): NowPlayingViewModel = NowPlayingViewModel(
        playerRepository = playerRepository,
        musicRepository = musicRepository,
        likeCoordinator = mockk(relaxed = true) { every { mirrorFailures } returns MutableSharedFlow() },
        losslessUpgrader = mockk(relaxed = true),
        lyricsRepository = mockk(relaxed = true),
        lyricsPreference = mockk(relaxed = true),
        nowPlayingPreference = mockk(relaxed = true),
        lyricsSidecarWriter = mockk(relaxed = true),
        appContext = RuntimeEnvironment.getApplication(),
        sleepTimerController = mockk(relaxed = true),
        ytMusicApiClient = mockk(relaxed = true),
    )

    @Test fun `undo puts the library row back on the row it left`() = runTest(dispatcher) {
        val vm = newViewModel()
        advanceUntilIdle()

        vm.onRestoreToQueue(3, track(4))
        advanceUntilIdle()

        coVerify(exactly = 1) { playerRepository.insertInQueue(3, downloaded) }
    }

    @Test fun `a song not in the library goes back as it was`() = runTest(dispatcher) {
        val vm = newViewModel()
        advanceUntilIdle()

        val song = track(7)
        vm.onRestoreToQueue(2, song)
        advanceUntilIdle()

        coVerify(exactly = 1) { playerRepository.insertInQueue(2, song) }
    }

    @Test fun `undo after playback moved past the row puts the song next`() = runTest(dispatcher) {
        val vm = newViewModel()
        advanceUntilIdle()
        playerStateFlow.value = playerStateFlow.value.copy(currentTrack = queue[3], currentIndex = 3)
        advanceUntilIdle()

        val song = track(7)
        vm.onRestoreToQueue(2, song)
        advanceUntilIdle()

        coVerify(exactly = 1) { playerRepository.insertInQueue(4, song) }
    }

    @Test fun `a refused undo says so`() = runTest(dispatcher) {
        coEvery { playerRepository.insertInQueue(any(), any()) } returns false
        val vm = newViewModel()
        advanceUntilIdle()

        vm.userMessages.test {
            vm.onRestoreToQueue(3, track(7))
            assertEquals("Couldn't put that song back in the queue.", awaitItem())
        }
    }
}

/**
 * The Full art toggle. Before the preference has answered, Now Playing shows the standard layout,
 * so the button offers "on" and a tap turns it on (flipping the stored default would turn it off).
 * After, it turns the stored layout over in one write: two quick taps used to read the same copy
 * and write the same value.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingViewModelFullArtToggleTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    /** What DataStore holds for full_art: null is unset, which reads as on. */
    private var stored: Boolean? = null

    private fun preference(answered: kotlinx.coroutines.flow.Flow<Boolean>): NowPlayingPreference = mockk(relaxed = true) {
        every { fullArt } returns answered
        coEvery { setFullArt(any()) } answers { stored = firstArg() }
        coEvery { toggleFullArt() } answers { stored = !(stored ?: true) }
    }

    private fun newViewModel(preference: NowPlayingPreference): NowPlayingViewModel = NowPlayingViewModel(
        playerRepository = mockk(relaxed = true) {
            every { playerState } returns MutableStateFlow(PlayerState())
            every { currentPosition } returns MutableStateFlow(0L)
        },
        musicRepository = mockk(relaxed = true) {
            every { observeTrackById(any()) } returns flowOf(null)
            every { observeTrackByYoutubeId(any()) } returns flowOf(null)
        },
        likeCoordinator = mockk(relaxed = true) { every { mirrorFailures } returns MutableSharedFlow() },
        losslessUpgrader = mockk(relaxed = true),
        lyricsRepository = mockk(relaxed = true),
        lyricsPreference = mockk(relaxed = true),
        nowPlayingPreference = preference,
        lyricsSidecarWriter = mockk(relaxed = true),
        appContext = RuntimeEnvironment.getApplication(),
        sleepTimerController = mockk(relaxed = true),
        ytMusicApiClient = mockk(relaxed = true),
    )

    @Test fun `a tap before the preference has answered turns full art on, as the button offers`() = runTest(dispatcher) {
        // The screen is collecting, but DataStore hasn't answered: it shows the standard layout.
        val preference = preference(MutableSharedFlow())
        val vm = newViewModel(preference)
        backgroundScope.launch { vm.fullArt.collect {} }
        assertEquals(null, vm.fullArt.value)

        vm.onToggleFullArt()
        advanceUntilIdle()

        assertEquals("on, not the stored default flipped off", true, stored)
        coVerify(exactly = 0) { preference.toggleFullArt() }
    }

    @Test fun `two quick taps once the preference has answered are two flips of what is stored`() = runTest(dispatcher) {
        val preference = preference(MutableStateFlow(true))
        val vm = newViewModel(preference)
        backgroundScope.launch { vm.fullArt.collect {} }
        assertEquals(true, vm.fullArt.value)

        vm.onToggleFullArt()
        vm.onToggleFullArt()
        advanceUntilIdle()

        coVerify(exactly = 2) { preference.toggleFullArt() }
        assertEquals("off, then on again", true, stored)
    }
}
