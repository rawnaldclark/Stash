package com.stash.feature.settings

import android.net.Uri
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.data.db.BackupImportResult
import com.stash.core.data.db.BackupImportScope
import com.stash.core.data.db.DatabaseBackupManager
import com.stash.core.data.db.RestoreUndoneException
import com.stash.core.data.prefs.HomeSectionsPreference
import com.stash.core.data.prefs.StartTab
import com.stash.core.data.sync.DownloadQueueResumer
import com.stash.core.data.sync.ResumeTrigger
import com.stash.data.download.files.LibrarySizeHolder
import com.stash.data.download.lossless.LosslessAvailability
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.qbdlx.QbdlxCredentialStore
import com.stash.core.data.discord.DiscordRpcCoordinator
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Focused coverage of the lossless Settings wiring: the "no lossless path
 * configured" badge. The rest of this 30-dependency ViewModel is exercised via
 * its Compose screen + the per-pref unit tests.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val losslessPrefs = mockk<LosslessSourcePreferences>(relaxed = true)
    private val qbdlxStore = mockk<QbdlxCredentialStore>(relaxed = true)
    private val librarySizeHolder = mockk<LibrarySizeHolder>(relaxed = true)

    private val autoplayRadioPreference = mockk<com.stash.core.data.prefs.AutoplayRadioPreference>(relaxed = true)
    private val homeSectionsPreference = mockk<HomeSectionsPreference>(relaxed = true)
    private val radioEnginePreference = mockk<com.stash.core.data.prefs.RadioEnginePreference>(relaxed = true)
    private val radioStartPreference = mockk<com.stash.core.data.prefs.RadioStartPreference>(relaxed = true)
    private val radioDepthPreference = mockk<com.stash.core.data.prefs.RadioDepthPreference>(relaxed = true)
    private val storagePreference = mockk<com.stash.core.data.prefs.StoragePreference>(relaxed = true)

    private val likePreferences = mockk<com.stash.core.data.prefs.LikePreferences>(relaxed = true)

    private var themePreference: com.stash.core.data.prefs.ThemePreference = mockk(relaxed = true)

    private val tokenManager = mockk<com.stash.core.auth.TokenManager>(relaxed = true)
    private val spotifyAccounts = mockk<com.stash.core.auth.spotify.SpotifyAccounts>(relaxed = true)
    private val likeCoordinator = mockk<com.stash.core.data.social.LikeCoordinator>(relaxed = true)
    private val syncStateManager = com.stash.core.data.sync.SyncStateManager()
    private var syncPreferences: com.stash.core.data.sync.SyncPreferencesManager = mockk(relaxed = true)
    private val spotifyAccountDao = mockk<com.stash.core.data.db.dao.SpotifyAccountDao>(relaxed = true)
    private val spotifyExtraAccountRemover = mockk<com.stash.core.data.sync.SpotifyExtraAccountRemover>(relaxed = true)

    private val backups = mockk<DatabaseBackupManager>(relaxed = true)
    private val downloadQueueResumer = mockk<DownloadQueueResumer>(relaxed = true)

    private fun newVm(
        losslessConfigured: Boolean = true,
        rows: List<com.stash.data.download.lossless.RoutingRow> = emptyList(),
        probe: com.stash.data.download.lossless.SourceProbe = mockk(relaxed = true),
    ) = SettingsViewModel(
        appContext = mockk(relaxed = true),
        tokenManager = tokenManager,
        spotifyAccounts = spotifyAccounts,
        musicRepository = mockk(relaxed = true),
        librarySizeHolder = librarySizeHolder,
        qualityPreference = mockk(relaxed = true),
        themePreference = themePreference,
        storagePreference = storagePreference,
        downloadNetworkPreference = mockk(relaxed = true),
        moveLibraryCoordinator = mockk(relaxed = true),
        reorganizeLibraryCoordinator = mockk(relaxed = true),
        youTubeCookieHelper = mockk(relaxed = true),
        lastFmApiClient = mockk(relaxed = true),
        lastFmSessionPreference = mockk(relaxed = true),
        lastFmCredentials = mockk(relaxed = true),
        listeningEventDao = mockk(relaxed = true),
        lastFmScrobbler = mockk(relaxed = true),
        youTubeHistoryPreference = mockk(relaxed = true),
        stashMixPreference = mockk(relaxed = true),
        youTubeHistoryScrobbler = mockk(relaxed = true),
        youTubeScrobblerState = mockk(relaxed = true),
        losslessPrefs = losslessPrefs,
        streamingQualityPrefs = mockk(relaxed = true),
        qbdlxCredentialStore = qbdlxStore,
        losslessAvailability = mockk<LosslessAvailability> {
            every { anySourceConfigured } returns flowOf(losslessConfigured)
            every { routingRows } returns flowOf(rows)
        },
        qobuzAccountConnector = mockk(relaxed = true),
        sourceProbe = probe,
        likePreferences = likePreferences,
        trackDao = mockk(relaxed = true),
        settingsDeepLinkController = mockk(relaxed = true),
        crashFileStore = mockk(relaxed = true),
        streamingPreference = mockk(relaxed = true),
        crossfadePreference = mockk(relaxed = true),
        autoplayRadioPreference = autoplayRadioPreference,
        radioEnginePreference = radioEnginePreference,
        radioEngines = com.stash.core.data.radio.RadioEngines(emptySet(), radioEnginePreference),
        radioStartPreference = radioStartPreference,
        radioDepthPreference = radioDepthPreference,
        headphonePreference = mockk(relaxed = true),
        otherAppSoundPreference = mockk(relaxed = true),
        databaseBackupManager = backups,
        sleepTimerController = mockk(relaxed = true),
        homeDiscoveryPreference = mockk(relaxed = true),
        nowPlayingPreference = mockk(relaxed = true),
        homeSectionsPreference = homeSectionsPreference,
        listenBrainzPreference = mockk(relaxed = true),
        listenBrainzApiClient = mockk(relaxed = true),
        listenSinkCoordinator = mockk(relaxed = true),
        listenSubmissionDao = mockk(relaxed = true),
        lastFmRecommendationSource = mockk(relaxed = true),
        discordRpcCoordinator = mockk(relaxed = true),
        syncStateManager = syncStateManager,
        likeCoordinator = likeCoordinator,
        syncPreferences = syncPreferences,
        spotifyAccountDao = spotifyAccountDao,
        spotifyExtraAccountRemover = spotifyExtraAccountRemover,
        downloadQueueResumer = downloadQueueResumer,
    )

    // -- Lossy fallback ------------------------------------------------------

    /** Switching it on put the waiting songs back in the queue, and nothing ran until "Resume downloads". */
    @Test fun `switching the lossy fallback on starts the songs it put back in the queue`() = runTest {
        newVm().onYoutubeFallbackChanged(true)
        advanceUntilIdle()

        coVerifyOrder {
            losslessPrefs.setYoutubeFallbackEnabled(true)
            downloadQueueResumer.resume(ResumeTrigger.AUTO)
        }
    }

    @Test fun `switching it off starts nothing`() = runTest {
        newVm().onYoutubeFallbackChanged(false)
        advanceUntilIdle()

        coVerify { losslessPrefs.setYoutubeFallbackEnabled(false) }
        coVerify(exactly = 0) { downloadQueueResumer.resume(any(), any(), any()) }
    }

    // -- Display size (UI scale) ---------------------------------------------

    @Test fun `the UI scale starts at the applied scale, not 1_00, before the store answers`() {
        // A store that hasn't emitted yet: the first frame must still show the real scale.
        themePreference = mockk(relaxed = true) {
            every { uiScaleNow } returns 1.3f
            every { uiScale } returns kotlinx.coroutines.flow.emptyFlow()
        }

        assertThat(newVm().uiScale.value).isEqualTo(1.3f)
    }

    @Test fun `an off-grid snapshot seeds as a value the slider can show`() {
        themePreference = mockk(relaxed = true) {
            every { uiScaleNow } returns 0.5f
            every { uiScale } returns kotlinx.coroutines.flow.emptyFlow()
        }

        assertThat(newVm().uiScale.value).isEqualTo(0.85f)
    }

    @Test fun `the store's value replaces the seed once it lands`() = runTest {
        themePreference = mockk(relaxed = true) {
            every { uiScaleNow } returns 1.3f
            every { uiScale } returns flowOf(1.1f)
        }
        val vm = newVm()
        val job = launch { vm.uiScale.collect {} }
        advanceUntilIdle()

        assertThat(vm.uiScale.value).isEqualTo(1.1f)
        job.cancel()
    }

    @Test fun `committing a scale hands it to the store`() = runTest {
        val vm = newVm()

        vm.onUiScaleChanged(1.25f)
        advanceUntilIdle()

        coVerify(exactly = 1) { themePreference.setUiScale(1.25f) }
    }

    @Test fun `refreshStorageUsage requests a fresh filesystem calculation`() {
        val vm = newVm()

        vm.refreshStorageUsage()

        verify(exactly = 1) { librarySizeHolder.refresh() }
    }

    @Test fun `qbdlxExpired is true when no lossless path is configured`() = runTest {
        val vm = newVm(losslessConfigured = false)
        // WhileSubscribed: the flow only runs while collected.
        val job = launch { vm.qbdlxExpired.collect {} }
        advanceUntilIdle()
        assertThat(vm.qbdlxExpired.value).isTrue()
        job.cancel()
    }

    @Test fun `qbdlxExpired is false once any lossless path is configured`() = runTest {
        val vm = newVm(losslessConfigured = true)
        val job = launch { vm.qbdlxExpired.collect {} }
        advanceUntilIdle()
        assertThat(vm.qbdlxExpired.value).isFalse()
        job.cancel()
    }

    // -- Autoplay radio toggle (2026-09-07) --------------------------------------------

    @Test
    fun `toggling autoplay radio persists the choice`() = runTest {
        newVm().onAutoplayRadioToggle(true)
        advanceUntilIdle()
        coVerify { autoplayRadioPreference.setEnabled(true) }
    }

    @Test
    fun `song tap radio reflects the stored choice and toggles separately from autoplay`() = runTest {
        every { autoplayRadioPreference.songTapRadio } returns flowOf(true)
        val vm = newVm()
        assertThat(vm.songTapRadio.value).isFalse()
        val job = launch { vm.songTapRadio.collect {} }
        advanceUntilIdle()
        assertThat(vm.songTapRadio.value).isTrue()
        vm.onSongTapRadioToggle(false)
        advanceUntilIdle()
        coVerify { autoplayRadioPreference.setSongTapRadio(false) }
        coVerify(exactly = 0) { autoplayRadioPreference.setEnabled(any()) }
        job.cancel()
    }

    // -- Radio engine (2026-11-15) -------------------------------------------------------

    @Test
    fun `choosing a radio engine persists the choice`() = runTest {
        newVm().onRadioEngineChange(com.stash.core.data.radio.RadioEngineId.STASH)
        advanceUntilIdle()
        coVerify { radioEnginePreference.setEngine(com.stash.core.data.radio.RadioEngineId.STASH) }
    }

    // -- Start radio right away, and the reach (2026-12-14) ----------------------------------

    @Test
    fun `Start radio right away is off until it is turned on, and turning it on is saved`() = runTest {
        io.mockk.every { radioStartPreference.atOnce } returns flowOf(false)
        val vm = newVm()
        assertThat(vm.radioStartAtOnce.value).isFalse()

        vm.onRadioStartAtOnceToggle(true)
        advanceUntilIdle()

        coVerify { radioStartPreference.setAtOnce(true) }
    }

    @Test
    fun `the reach shows the saved choice and a new one is saved`() = runTest {
        io.mockk.every { radioDepthPreference.depths } returns flowOf(com.stash.core.data.radio.v2.RadioDepth.FAR)
        val vm = newVm()
        backgroundScope.launch { vm.radioReach.collect {} }
        advanceUntilIdle()
        assertThat(vm.radioReach.value).isEqualTo(com.stash.core.data.radio.v2.RadioDepth.FAR)

        vm.onRadioReachChange(com.stash.core.data.radio.v2.RadioDepth.CLOSE)
        advanceUntilIdle()

        coVerify { radioDepthPreference.setDepth(com.stash.core.data.radio.v2.RadioDepth.CLOSE) }
    }

    // -- Open Stash on (#428) ------------------------------------------------------------

    @Test
    fun `choosing a start tab stores it and the screen shows it`() = runTest {
        val stored = MutableStateFlow(StartTab.HOME)
        every { homeSectionsPreference.startTab } returns stored
        coEvery { homeSectionsPreference.setStartTab(any()) } coAnswers { stored.value = firstArg() }
        val vm = newVm()
        val job = launch { vm.startTab.collect {} }
        advanceUntilIdle()
        assertThat(vm.startTab.value).isEqualTo(StartTab.HOME)

        vm.onStartTabChanged(StartTab.LIBRARY)
        advanceUntilIdle()

        coVerify(exactly = 1) { homeSectionsPreference.setStartTab(StartTab.LIBRARY) }
        assertThat(vm.startTab.value).isEqualTo(StartTab.LIBRARY)
        job.cancel()
    }

    // -- Home layout: a drag's drop, and TalkBack's one-place moves -----------------------------

    @Test
    fun `a dropped home section is saved once, to the row it was dropped on`() = runTest {
        val vm = newVm()
        vm.onHomeSectionDropped(com.stash.core.data.prefs.HomeSection.RADIOS, to = 0)
        vm.onHomeSectionMoved(com.stash.core.data.prefs.HomeSection.DISCOVER, up = false)
        advanceUntilIdle()
        coVerify(exactly = 1) { homeSectionsPreference.move(com.stash.core.data.prefs.HomeSection.RADIOS, to = 0) }
        coVerify(exactly = 1) { homeSectionsPreference.move(com.stash.core.data.prefs.HomeSection.DISCOVER, up = false) }
    }

    // -- Restore: folder re-grant (A9) ---------------------------------------------------

    /** How often the app was restarted, and what was said over other apps. */
    private var restarts = 0
    private val toldElsewhere = mutableListOf<String>()

    private fun vmToRestoreIn() = newVm().apply {
        restartProcess = { restarts++ }
        tellElsewhere = { toldElsewhere += it }
    }

    /**
     * After a full restore the files are already swapped under the live Room and
     * DataStore singletons. Cancelling the folder picker used to return to
     * Settings with no restart, and backing out of Settings during the
     * "Restarting..." message cancelled the restart with the ViewModel.
     */
    @Test
    fun `cancelling the restore folder re-grant still restarts, even once the screen is gone`() = runTest {
        val vm = vmToRestoreIn()

        vm.onRestoreFolderRegrantResult(null)
        vm.viewModelScope.cancel() // the user leaves Settings during the message
        advanceUntilIdle()

        assertThat(restarts).isEqualTo(1)
    }

    /**
     * The picked folder must never go through the stale in-memory DataStore: its
     * edit would write pre-restore values back over the restored prefs file.
     */
    @Test
    fun `a re-granted folder restarts without writing through the stale storage prefs`() = runTest {
        val vm = vmToRestoreIn()

        vm.onRestoreFolderRegrantResult(mockk<android.net.Uri>(relaxed = true))
        advanceUntilIdle()

        assertThat(restarts).isEqualTo(1)
        coVerify(exactly = 0) { storagePreference.setExternalTreeUri(any()) }
    }

    // -- Restore: to its end and to the restart, whatever becomes of the screen (#1130) -------

    private val backup = mockk<Uri>()
    private val folder = mockk<Uri>()

    /** Chosen and confirmed on the screen, which is in front for a VM that has been [look]ed at. */
    private fun SettingsViewModel.restore(scope: BackupImportScope = BackupImportScope.EVERYTHING_REPLACE) {
        onScreenOpened()
        onImportDatabase(backup)
        onConfirmImportDatabase(scope)
    }

    /** The restore that ends as [end] says, when the test says. */
    private fun restoreEnds(): CompletableDeferred<Result<BackupImportResult>> =
        CompletableDeferred<Result<BackupImportResult>>().also { end -> coEvery { backups.importDatabase(any(), any()) } coAnswers { end.await() } }

    private fun restored(folder: Uri? = null) = Result.success(BackupImportResult(restoredTreeUri = folder, requiresRestart = true))

    /** The screen is in front: it collects the folder it may have to ask for only then. */
    private fun TestScope.look(vm: SettingsViewModel): Job = backgroundScope.launch { vm.restoredFolderToAskFor.collect {} }

    /** What the system does with it once the screen is closed for good, or its activity is taken down. */
    private fun SettingsViewModel.letGo() = ViewModelStore().also { it.put("vm", this) }.clear()

    @Test fun `a restore runs to its restart after its screen is closed`() = runTest {
        val end = restoreEnds()
        val vm = vmToRestoreIn()
        vm.restore()
        runCurrent()

        vm.onScreenClosed(comesBack = false)
        vm.letGo()
        advanceUntilIdle()
        assertThat(restarts).isEqualTo(0)
        end.complete(restored())
        advanceUntilIdle()

        assertThat(restarts).isEqualTo(1)
        assertThat(toldElsewhere).containsExactly("Database imported. Restarting...")
    }

    @Test fun `a merge ends with its screen, and restarts nothing`() = runTest {
        var ended = false
        coEvery { backups.importDatabase(any(), BackupImportScope.LIBRARY_MERGE) } coAnswers { try { awaitCancellation() } finally { ended = true } }
        val vm = vmToRestoreIn()
        vm.restore(BackupImportScope.LIBRARY_MERGE)
        runCurrent()
        assertThat(ended).isFalse()

        vm.letGo()
        advanceUntilIdle()

        assertThat(ended).isTrue()
        assertThat(restarts).isEqualTo(0)
    }

    @Test fun `a merge that is done only tells what it added`() = runTest {
        val end = restoreEnds()
        val vm = vmToRestoreIn()
        look(vm)
        vm.restore(BackupImportScope.LIBRARY_MERGE)

        end.complete(Result.success(BackupImportResult(restoredTreeUri = null, requiresRestart = false, addedTracks = 2)))
        advanceUntilIdle()
        assertThat((vm.databaseBackupState as DatabaseBackupState.Success).message).contains("2 new tracks")
        vm.onDismissDatabaseBackupStatus()
        advanceUntilIdle()

        assertThat(vm.databaseBackupState).isEqualTo(DatabaseBackupState.Idle)
        assertThat(restarts).isEqualTo(0)
    }

    /** The library was closed for it: this app keeps nothing any more, no play, like or download. */
    @Test fun `a restore that was undone says so, and restarts once that can be read`() = runTest {
        val end = restoreEnds()
        val vm = vmToRestoreIn()
        look(vm)
        vm.restore()

        end.complete(Result.failure(RestoreUndoneException()))
        advanceTimeBy(5_000)
        runCurrent()

        val said = (vm.databaseBackupState as DatabaseBackupState.Error).message
        assertThat(said).contains("Your library is as it was")
        assertThat(said).contains("restarts")
        assertThat(restarts).isEqualTo(0)
        assertThat(toldElsewhere).isEmpty()
        advanceUntilIdle()
        assertThat(restarts).isEqualTo(1)
    }

    @Test fun `OK under the message restarts at once`() = runTest {
        val end = restoreEnds()
        val vm = vmToRestoreIn()
        vm.onDismissDatabaseBackupStatus() // of an export before it
        vm.restore()
        end.complete(Result.failure(RestoreUndoneException()))
        runCurrent()
        assertThat(restarts).isEqualTo(0)

        vm.onDismissDatabaseBackupStatus()
        runCurrent()
        assertThat(restarts).isEqualTo(1)
        advanceUntilIdle()
        assertThat(restarts).isEqualTo(1)
    }

    /** Taps beside the dialog do nothing while it says "Importing"; the next one must not take the message away unread. */
    @Test fun `a tap beside the message, or Back, doesn't restart the app before it could be read`() = runTest {
        val end = restoreEnds()
        val vm = vmToRestoreIn()
        look(vm)
        vm.restore()
        runCurrent()
        vm.onDismissDatabaseBackupStatus(byButton = false)
        assertThat(vm.databaseBackupState).isEqualTo(DatabaseBackupState.Importing)

        end.complete(Result.failure(RestoreUndoneException()))
        runCurrent()
        vm.onDismissDatabaseBackupStatus(byButton = false)
        runCurrent()
        assertThat(vm.databaseBackupState).isInstanceOf(DatabaseBackupState.Error::class.java)
        assertThat(restarts).isEqualTo(0)

        advanceUntilIdle()
        assertThat(restarts).isEqualTo(1)
    }

    @Test fun `a restore that failed before anything was closed restarts nothing`() = runTest {
        val end = restoreEnds()
        val vm = vmToRestoreIn()
        look(vm)
        vm.restore()

        end.complete(Result.failure(IllegalStateException("The selected file is not a valid Stash backup.")))
        advanceUntilIdle()
        assertThat(vm.databaseBackupState).isEqualTo(DatabaseBackupState.Error("The selected file is not a valid Stash backup."))
        vm.onDismissDatabaseBackupStatus(byButton = false)
        assertThat(vm.databaseBackupState).isEqualTo(DatabaseBackupState.Idle)
        advanceUntilIdle()

        assertThat(restarts).isEqualTo(0)
        assertThat(toldElsewhere).isEmpty()
    }

    @Test fun `a failure is told also when the screen is gone`() = runTest {
        val end = restoreEnds()
        val vm = vmToRestoreIn()
        vm.restore()
        vm.onScreenClosed(comesBack = false)

        end.complete(Result.failure(IllegalStateException("not a backup")))
        advanceUntilIdle()

        assertThat(toldElsewhere).containsExactly("not a backup")
        assertThat(restarts).isEqualTo(0)
    }

    @Test fun `the restored folder is asked for once, and the answer restarts`() = runTest {
        val end = restoreEnds()
        val vm = vmToRestoreIn()
        look(vm)
        vm.restore()

        end.complete(restored(folder))
        advanceUntilIdle()
        assertThat(vm.restoredFolderToAskFor.value).isEqualTo(folder)
        assertThat(vm.databaseBackupState).isEqualTo(DatabaseBackupState.Idle)
        vm.onRestoredFolderAsked()
        advanceUntilIdle()
        assertThat(vm.restoredFolderToAskFor.value).isNull()
        assertThat(restarts).isEqualTo(0) // the picker is open

        vm.onRestoreFolderRegrantResult(folder)
        advanceUntilIdle()
        assertThat(restarts).isEqualTo(1)
    }

    /** When the screen is closed, seen from the restore: while it runs, once it waits to ask, and with the picker open. */
    private enum class Closed { WHILE_IT_RUNS, BEFORE_IT_ASKS, WHILE_IT_ASKS }

    private fun TestScope.closeDuringARestore(at: Closed, close: SettingsViewModel.() -> Unit) {
        restarts = 0
        toldElsewhere.clear()
        val end = restoreEnds()
        val vm = vmToRestoreIn()
        vm.restore()
        runCurrent()
        if (at == Closed.WHILE_IT_RUNS) vm.close()
        end.complete(restored(folder))
        runCurrent()
        if (at == Closed.BEFORE_IT_ASKS) vm.close()
        if (at == Closed.WHILE_IT_ASKS) {
            vm.onRestoredFolderAsked()
            vm.close()
        }
        advanceTimeBy(60_000)
        runCurrent()
    }

    @Test fun `a restore whose folder nobody can be asked about any more restarts without it`() = runTest {
        for (at in Closed.entries) {
            closeDuringARestore(at) { onScreenClosed(comesBack = false) }

            assertWithMessage("$at").that(restarts).isEqualTo(1)
            assertWithMessage("$at").that(toldElsewhere.single()).contains("Choose your library folder again in Library & Storage")
        }
    }

    /** A rotation: the same view model, and the screen drawn anew is the one that asks, or gets the picker's answer. */
    @Test fun `a screen that is drawn anew is waited for`() = runTest {
        for (at in Closed.entries) {
            closeDuringARestore(at) { onScreenClosed(comesBack = true) }
            advanceUntilIdle()

            assertWithMessage("$at").that(restarts).isEqualTo(0)
        }
    }

    /**
     * "Don't keep activities": the view model goes as well. The next one gets the open picker's answer, but it doesn't know about
     * a question that hasn't been asked. And there is no next one when the app is swiped away behind the picker.
     */
    @Test fun `an activity taken down by the system leaves only the open picker waiting`() = runTest {
        for (at in Closed.entries) {
            closeDuringARestore(at) { onScreenClosed(comesBack = true); letGo() }

            assertWithMessage("$at").that(restarts).isEqualTo(if (at == Closed.WHILE_IT_ASKS) 0 else 1)
            advanceUntilIdle()
            assertWithMessage("$at, and in the end").that(restarts).isEqualTo(1)
        }
    }

    @Test fun `a screen that was left and opened again can be asked in`() = runTest {
        val end = restoreEnds()
        val vm = vmToRestoreIn()
        vm.restore()
        runCurrent()
        vm.onScreenClosed(comesBack = false)
        vm.onScreenOpened()

        end.complete(restored(folder))
        advanceUntilIdle()

        assertThat(vm.restoredFolderToAskFor.value).isEqualTo(folder)
        assertThat(restarts).isEqualTo(0)
    }

    @Test fun `turning on Last_fm loves needs no unofficial-endpoint warning`() = runTest {
        val vm = newVm()

        vm.onMirrorToggleRequested(com.stash.core.data.social.Destination.LAST_FM, true)
        advanceUntilIdle()

        coVerify { likePreferences.setMirrorLikesLastFm(true) }
        assertThat(vm.uiState.value.pendingMirrorWarning).isNull()
    }

    @Test fun `turning on Spotify likes waits for the warning`() = runTest {
        val vm = newVm()

        vm.onMirrorToggleRequested(com.stash.core.data.social.Destination.SPOTIFY, true)
        advanceUntilIdle()

        coVerify(exactly = 0) { likePreferences.setMirrorLikesSpotify(any()) }
    }

    // -- Spotify account-swap guard ------------------------------------------
    // A sign-in as another Spotify account used to replace the connected one silently.

    private fun spotifySessionExpired() = syncStateManager.onAuthExpiryProbed(
        com.stash.core.data.sync.AuthExpiryState(spotifyExpired = true, youtubeExpired = false),
    )

    @Test fun `a sign-in as another Spotify account is refused with both names, and nothing else moves`() = runTest {
        spotifySessionExpired()
        coEvery { spotifyAccounts.connectSpotifyWithCookie("sam-cookie", "") } returns
            com.stash.core.auth.model.SpotifyConnectResult.DifferentAccount(connectedName = "Rawn", attemptedName = "Sam")
        val vm = newVm()

        // The card's Reconnect: the WebView hands over the cookie it captured.
        vm.onSpotifyWebLoginCookieExtracted("sam-cookie")
        advanceUntilIdle()

        assertThat(vm.spotifyAccountMismatch.value).isEqualTo(SpotifyAccountMismatch("Rawn", "Sam"))
        // Rawn's session still needs Rawn's sign-in: Reconnect stays offered, his likes keep waiting.
        assertThat(syncStateManager.authExpiry.value.spotifyExpired).isTrue()
        coVerify(exactly = 0) { likeCoordinator.retry(any()) }
    }

    @Test fun `two Spotify accounts with one display name - the message doesn't name the other`() = runTest {
        coEvery { spotifyAccounts.connectSpotifyWithCookie(any(), any()) } returns
            com.stash.core.auth.model.SpotifyConnectResult.DifferentAccount(connectedName = "Rawn", attemptedName = " rawn")
        val vm = newVm()

        vm.onConnectSpotifyWithCookie("sam-cookie", "")
        advanceUntilIdle()

        assertThat(vm.spotifyAccountMismatch.value).isEqualTo(SpotifyAccountMismatch("Rawn", attemptedName = null))
    }

    @Test fun `the connected Spotify account signing in again connects as before`() = runTest {
        spotifySessionExpired()
        coEvery { spotifyAccounts.connectSpotifyWithCookie("rawn-cookie", "") } returns
            com.stash.core.auth.model.SpotifyConnectResult.Connected
        val vm = newVm()

        vm.onSpotifyWebLoginCookieExtracted("rawn-cookie")
        advanceUntilIdle()

        assertThat(vm.spotifyAccountMismatch.value).isNull()
        assertThat(syncStateManager.authExpiry.value.spotifyExpired).isFalse()
        coVerify(exactly = 1) { likeCoordinator.retry(com.stash.core.data.social.Destination.SPOTIFY) }
    }

    @Test fun `an invalid Spotify cookie is not an account mismatch`() = runTest {
        spotifySessionExpired()
        coEvery { spotifyAccounts.connectSpotifyWithCookie(any(), any()) } returns
            com.stash.core.auth.model.SpotifyConnectResult.Invalid
        val vm = newVm()

        vm.onConnectSpotifyWithCookie("bad-cookie", "")
        advanceUntilIdle()

        assertThat(vm.spotifyAccountMismatch.value).isNull()
        assertThat(syncStateManager.authExpiry.value.spotifyExpired).isTrue()
        coVerify(exactly = 0) { likeCoordinator.retry(any()) }
    }

    @Test fun `Cancel drops a Spotify sign-in still being checked`() = runTest {
        var dropped = false
        coEvery { spotifyAccounts.connectSpotifyWithCookie(any(), any()) } coAnswers {
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                dropped = true
            }
        }
        spotifySessionExpired()
        val vm = newVm()
        vm.onConnectSpotifyWithCookie("rawn-cookie", "")
        advanceUntilIdle()

        vm.onDismissSpotifyCookieDialog()
        advanceUntilIdle()

        assertThat(dropped).isTrue()
        // Nothing connected, so nothing is settled.
        assertThat(syncStateManager.authExpiry.value.spotifyExpired).isTrue()
        assertThat(vm.spotifyAccountMismatch.value).isNull()
        coVerify(exactly = 0) { likeCoordinator.retry(any()) }
    }

    @Test fun `the Disconnect confirmation knows when Spotify syncs in Refresh mode`() = runTest {
        syncPreferences = mockk(relaxed = true) {
            every { spotifySyncMode } returns flowOf(com.stash.core.model.SyncMode.REFRESH)
        }
        val vm = newVm()
        val job = launch { vm.spotifyRefreshMode.collect {} }
        advanceUntilIdle()

        assertThat(vm.spotifyRefreshMode.value).isTrue()
        job.cancel()
    }

    @Test fun `in Accumulate mode the Disconnect confirmation stays as it was`() = runTest {
        syncPreferences = mockk(relaxed = true) {
            every { spotifySyncMode } returns flowOf(com.stash.core.model.SyncMode.ACCUMULATE)
        }
        val vm = newVm()
        val job = launch { vm.spotifyRefreshMode.collect {} }
        advanceUntilIdle()

        assertThat(vm.spotifyRefreshMode.value).isFalse()
        job.cancel()
    }

    @Test fun `dismissing the Spotify account message clears it`() = runTest {
        coEvery { spotifyAccounts.connectSpotifyWithCookie(any(), any()) } returns
            com.stash.core.auth.model.SpotifyConnectResult.DifferentAccount(connectedName = "Rawn", attemptedName = "Sam")
        val vm = newVm()
        vm.onConnectSpotifyWithCookie("sam-cookie", "")
        advanceUntilIdle()

        vm.onDismissSpotifyAccountMismatch()

        assertThat(vm.spotifyAccountMismatch.value).isNull()
    }

    // -- Other Spotify accounts (plan 2026-11-04 §3.4/§3.5) --------------------------------------

    private fun otherAccount(id: Long, userId: String, label: String) =
        com.stash.core.data.db.entity.SpotifyAccountEntity(id = id, userId = userId, label = label, addedAt = id)

    /**
     * A cookie that signs in as [userId] (null: Spotify didn't say whose). [ValidatedSpotifySignIn]
     * can only be made by core:auth.
     */
    private fun signedInAs(userId: String?, isMain: Boolean? = false): com.stash.core.auth.model.SpotifyCookieCheck.Valid {
        val signIn = mockk<com.stash.core.auth.model.ValidatedSpotifySignIn> {
            every { account } returns userId?.let { com.stash.core.auth.spotify.SpotifyProfile(it, it.replaceFirstChar { c -> c.uppercase() }) }
        }
        return com.stash.core.auth.model.SpotifyCookieCheck.Valid(signIn, isMain)
    }

    @Test fun `a Connect as one of the other accounts is refused, and nothing is connected`() = runTest {
        coEvery { spotifyAccountDao.count() } returns 1
        coEvery { spotifyAccounts.validateSpotifyCookie("sam-cookie") } returns signedInAs("sam")
        coEvery { spotifyAccountDao.findByAccount("sam") } returns otherAccount(4, "sam", "Sam")
        val vm = newVm()

        vm.onConnectSpotifyWithCookie("sam-cookie", "")
        advanceUntilIdle()

        assertThat(vm.spotifyAlreadyOtherAccount.value).isEqualTo("Sam")
        coVerify(exactly = 0) { spotifyAccounts.connectSpotifyWithCookie(any(), any()) }
        coVerify(exactly = 0) { likeCoordinator.retry(any()) }

        vm.onDismissSpotifyAlreadyOtherAccount()
        assertThat(vm.spotifyAlreadyOtherAccount.value).isNull()
    }

    @Test fun `with other accounts, a Connect as a new account connects from the one check`() = runTest {
        coEvery { spotifyAccountDao.count() } returns 1
        val check = signedInAs("rawn", isMain = true)
        coEvery { spotifyAccounts.validateSpotifyCookie("rawn-cookie") } returns check
        coEvery { spotifyAccountDao.findByAccount("rawn") } returns null
        coEvery { spotifyAccounts.connectSpotifyWithSignIn(any(), any()) } returns
            com.stash.core.auth.model.SpotifyConnectResult.Connected
        val vm = newVm()

        vm.onConnectSpotifyWithCookie("rawn-cookie", "")
        advanceUntilIdle()

        assertThat(vm.spotifyAlreadyOtherAccount.value).isNull()
        // One token exchange: the check's. A second one (a 429 away from "invalid") is never made.
        coVerify(exactly = 1) { spotifyAccounts.validateSpotifyCookie(any()) }
        coVerify(exactly = 1) { spotifyAccounts.connectSpotifyWithSignIn(check.signIn, "") }
        coVerify(exactly = 0) { spotifyAccounts.connectSpotifyWithCookie(any(), any()) }
        coVerify(exactly = 1) { likeCoordinator.retry(com.stash.core.data.social.Destination.SPOTIFY) }
    }

    @Test fun `with other accounts, a sign-in Spotify didn't name still connects, as the guard lets it`() = runTest {
        coEvery { spotifyAccountDao.count() } returns 1
        val check = signedInAs(null, isMain = null)
        coEvery { spotifyAccounts.validateSpotifyCookie(any()) } returns check
        coEvery { spotifyAccounts.connectSpotifyWithSignIn(any(), any()) } returns
            com.stash.core.auth.model.SpotifyConnectResult.Connected
        val vm = newVm()

        vm.onConnectSpotifyWithCookie("rawn-cookie", "Rawn's phone")
        advanceUntilIdle()

        coVerify(exactly = 0) { spotifyAccountDao.findByAccount(any()) }
        coVerify(exactly = 1) { spotifyAccounts.connectSpotifyWithSignIn(check.signIn, "Rawn's phone") }
        assertThat(vm.spotifyAlreadyOtherAccount.value).isNull()
    }

    @Test fun `with other accounts, the checked sign-in as a different account is still refused`() = runTest {
        coEvery { spotifyAccountDao.count() } returns 1
        coEvery { spotifyAccounts.validateSpotifyCookie(any()) } returns signedInAs("kim", isMain = false)
        coEvery { spotifyAccountDao.findByAccount("kim") } returns null
        coEvery { spotifyAccounts.connectSpotifyWithSignIn(any(), any()) } returns
            com.stash.core.auth.model.SpotifyConnectResult.DifferentAccount(connectedName = "Rawn", attemptedName = "Kim")
        val vm = newVm()

        vm.onConnectSpotifyWithCookie("kim-cookie", "")
        advanceUntilIdle()

        assertThat(vm.spotifyAccountMismatch.value).isEqualTo(SpotifyAccountMismatch("Rawn", "Kim"))
        coVerify(exactly = 0) { likeCoordinator.retry(any()) }
    }

    @Test fun `with no other accounts, the Connect isn't checked first`() = runTest {
        coEvery { spotifyAccountDao.count() } returns 0
        coEvery { spotifyAccounts.connectSpotifyWithCookie(any(), any()) } returns
            com.stash.core.auth.model.SpotifyConnectResult.Connected
        val vm = newVm()

        vm.onConnectSpotifyWithCookie("rawn-cookie", "")
        advanceUntilIdle()

        coVerify(exactly = 0) { spotifyAccounts.validateSpotifyCookie(any()) }
        coVerify(exactly = 1) { spotifyAccounts.connectSpotifyWithCookie("rawn-cookie", "") }
    }

    @Test fun `with other accounts, a cookie that doesn't sign in connects nothing`() = runTest {
        coEvery { spotifyAccountDao.count() } returns 2
        coEvery { spotifyAccounts.validateSpotifyCookie(any()) } returns com.stash.core.auth.model.SpotifyCookieCheck.Invalid
        val vm = newVm()

        vm.onConnectSpotifyWithCookie("bad-cookie", "")
        advanceUntilIdle()

        coVerify(exactly = 0) { spotifyAccounts.connectSpotifyWithCookie(any(), any()) }
        assertThat(vm.spotifyAlreadyOtherAccount.value).isNull()
    }

    @Test fun `Disconnect with other accounts removes each of them, then the connected one`() = runTest {
        coEvery { spotifyAccountDao.getAll() } returns listOf(otherAccount(2, "sam", "Sam"), otherAccount(5, "alex", "Alex"))
        coEvery { spotifyExtraAccountRemover.remove(2) } returns com.stash.core.data.sync.SpotifyAccountRemoval.Removed(3)
        // Removed a moment before (a second tap): counts as removed.
        coEvery { spotifyExtraAccountRemover.remove(5) } returns com.stash.core.data.sync.SpotifyAccountRemoval.NotFound
        val vm = newVm()

        vm.onDisconnectSpotify()
        advanceUntilIdle()

        io.mockk.coVerifyOrder {
            spotifyExtraAccountRemover.remove(2)
            spotifyExtraAccountRemover.remove(5)
            spotifyAccounts.clearSpotifyAuth()
        }
        assertThat(vm.spotifyDisconnectStopped.value).isNull()
    }

    @Test fun `with no other accounts, Disconnect is as before`() = runTest {
        coEvery { spotifyAccountDao.getAll() } returns emptyList()
        val vm = newVm()

        vm.onDisconnectSpotify()
        advanceUntilIdle()

        coVerify(exactly = 0) { spotifyExtraAccountRemover.remove(any()) }
        coVerify(exactly = 1) { spotifyAccounts.clearSpotifyAuth() }
    }

    @Test fun `Disconnect stops at an other account that won't sign out, the connected one included`() = runTest {
        coEvery { spotifyAccountDao.getAll() } returns listOf(otherAccount(2, "sam", "Sam"), otherAccount(5, "alex", "Alex"))
        coEvery { spotifyExtraAccountRemover.remove(2) } returns com.stash.core.data.sync.SpotifyAccountRemoval.SignInNotForgotten
        val vm = newVm()

        vm.onDisconnectSpotify()
        advanceUntilIdle()

        assertThat(vm.spotifyDisconnectStopped.value).isEqualTo(SpotifyDisconnectStopped("Sam"))
        coVerify(exactly = 0) { spotifyExtraAccountRemover.remove(5) }
        coVerify(exactly = 0) { spotifyAccounts.clearSpotifyAuth() }
        coVerify(exactly = 0) { tokenManager.clearAuth(any()) }

        vm.onDismissSpotifyDisconnectStopped()
        assertThat(vm.spotifyDisconnectStopped.value).isNull()
    }

    @Test fun `Disconnect stops when removing an other account fails part way`() = runTest {
        coEvery { spotifyAccountDao.getAll() } returns listOf(otherAccount(2, "sam", "Sam"))
        coEvery { spotifyExtraAccountRemover.remove(2) } throws IllegalStateException("disk full")
        val vm = newVm()

        vm.onDisconnectSpotify()
        advanceUntilIdle()

        assertThat(vm.spotifyDisconnectStopped.value).isEqualTo(SpotifyDisconnectStopped("Sam"))
        coVerify(exactly = 0) { spotifyAccounts.clearSpotifyAuth() }
        coVerify(exactly = 0) { tokenManager.clearAuth(any()) }
    }

    @Test fun `Disconnect with the accounts unreadable disconnects nothing`() = runTest {
        coEvery { spotifyAccountDao.getAll() } throws IllegalStateException("locked")
        val vm = newVm()

        vm.onDisconnectSpotify()
        advanceUntilIdle()

        assertThat(vm.spotifyDisconnectStopped.value).isEqualTo(SpotifyDisconnectStopped(null))
        coVerify(exactly = 0) { spotifyAccounts.clearSpotifyAuth() }
        coVerify(exactly = 0) { tokenManager.clearAuth(any()) }
    }

    @Test fun `Check again records a result for every routing row`() = runTest {
        val rows = listOf(
            com.stash.data.download.lossless.RoutingRow(
                "qobuz", "Your Qobuz account", "connected",
                com.stash.data.download.lossless.RoutingState.CONNECTED,
            ),
        )
        val probe = mockk<com.stash.data.download.lossless.SourceProbe> {
            coEvery { probeAll(rows) } returns mapOf("qobuz" to com.stash.data.download.lossless.ProbeState.Ready)
        }
        val vm = newVm(rows = rows, probe = probe)
        val job = launch { vm.losslessRouting.collect {} }
        advanceUntilIdle()

        vm.onCheckSources()
        advanceUntilIdle()

        assertThat(vm.sourceProbeResults.value)
            .containsExactly("qobuz", com.stash.data.download.lossless.ProbeState.Ready)
        assertThat(vm.sourceProbing.value).isFalse()
        job.cancel()
    }
}
