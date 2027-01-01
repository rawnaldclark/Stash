package com.stash.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.auth.TokenManager
import com.stash.core.auth.model.AuthService
import com.stash.core.auth.model.AuthState
import com.stash.core.auth.model.SpotifyConnectResult
import com.stash.core.auth.youtube.YouTubeCookieHelper
import android.content.Context
import android.net.Uri
import android.widget.Toast
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.diagnostics.CrashFileStore
import com.stash.core.data.prefs.DownloadNetworkPreference
import com.stash.core.data.prefs.LikePreferences
import com.stash.core.data.social.Destination
import com.stash.core.data.prefs.QualityPreference
import com.stash.core.data.prefs.StartTab
import com.stash.core.data.prefs.StoragePreference
import com.stash.core.data.prefs.ThemePreference
import com.stash.core.data.prefs.YouTubeHistoryPreference
import com.stash.core.data.youtube.YouTubeHistoryScrobbler
import com.stash.core.data.youtube.YouTubeScrobblerHealth
import com.stash.core.data.youtube.YouTubeScrobblerState
import com.stash.core.data.sync.workers.StashDiscoveryWorker
import com.stash.core.data.sync.workers.TagEnrichmentWorker
import com.stash.core.model.DownloadNetworkMode
import com.stash.core.model.UiScale
import dagger.hilt.android.qualifiers.ApplicationContext
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmCredentials
import com.stash.core.data.lastfm.LastFmScrobbler
import com.stash.core.data.lastfm.LastFmSession
import com.stash.core.data.lastfm.LastFmSessionPreference
import com.stash.core.data.db.BackupImportResult
import com.stash.core.data.db.BackupImportScope
import com.stash.core.data.db.DatabaseBackupManager
import com.stash.core.data.db.RestoreUndoneException
import com.stash.core.data.db.dao.ListeningEventDao
import com.stash.data.download.shrink.ShrinkLevel
import com.stash.data.download.YtCookieFiles
import com.stash.data.download.files.LibrarySizeBreakdown
import com.stash.data.download.files.LibrarySizeHolder
import com.stash.data.download.files.MoveLibraryCoordinator
import com.stash.data.download.files.MoveLibraryState
import com.stash.data.download.files.ReorganizeLibraryCoordinator
import com.stash.data.download.files.ReorganizeLibraryState
import com.stash.data.download.lossless.LosslessAvailability
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.ProbeState
import com.stash.data.download.lossless.RoutingRow
import com.stash.data.download.lossless.RoutingState
import com.stash.data.download.lossless.SourceProbe
import com.stash.data.download.lossless.qbdlx.QbdlxCredentialStore
import com.stash.data.download.lossless.qbdlx.QobuzAccountConnector
import com.stash.data.download.lossless.qbdlx.QobuzLoginResult
import com.stash.data.download.prefs.StreamingQualityPreferences
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.QualityTier
import com.stash.core.model.ThemeMode
import com.stash.core.model.shownArt
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/** Shown when a connect call failed with an error (e.g. the sign-in could not be stored) rather than a rejection. */
private const val CONNECT_SAVE_FAILED =
    "Couldn't finish connecting on this device. Please try again."

/** How long the message that a restore is done stands before the app restarts. */
private const val RESTORED_MESSAGE_MS = 1_500L

/** The same when it didn't go through: three sentences nobody expects, to be read to the end. */
private const val UNDONE_RESTORE_MESSAGE_MS = 8_000L

/** How long the picker for the restored folder is waited for once the screen that opened it is gone. */
private const val PICKER_ALONE_MS = 5 * 60_000L

/** Shown in the Spotify paste dialog when the cookie gives no signed-in session. */
private const val SPOTIFY_COOKIE_INVALID = "Invalid or expired sp_dc cookie. Please try again."

/**
 * ViewModel for the Settings screen.
 *
 * Orchestrates Spotify sp_dc cookie auth, YouTube Music cookie auth, quality selection,
 * and library storage stats. Both Spotify and YouTube use a cookie-paste flow where
 * the user copies cookies from their browser.
 *
 * Audio quality changes are persisted to DataStore via [QualityPreference] so they
 * survive app restarts and are picked up by the download pipeline.
 *
 * Equalizer state is managed by [com.stash.feature.settings.equalizer.SoundViewModel] on the Sound sheet;
 * this ViewModel owns no EQ methods.
 */

/**
 * One row of the Radio engine picker: an engine this build has, and whether it can serve
 * right now. `available` false means the row is shown but not selectable, with a hint to
 * connect the service first — which is better than hiding it, because a listener who expects
 * the option needs to know why it isn't there yet.
 */
data class RadioEngineOption(
    val id: com.stash.core.data.radio.RadioEngineId,
    val available: Boolean,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val tokenManager: TokenManager,
    private val spotifyAccounts: com.stash.core.auth.spotify.SpotifyAccounts,
    private val musicRepository: MusicRepository,
    private val librarySizeHolder: LibrarySizeHolder,
    private val qualityPreference: QualityPreference,
    private val themePreference: ThemePreference,
    private val sleepTimerController: com.stash.core.media.SleepTimerController,
    private val storagePreference: StoragePreference,
    private val downloadNetworkPreference: DownloadNetworkPreference,
    private val moveLibraryCoordinator: MoveLibraryCoordinator,
    private val reorganizeLibraryCoordinator: ReorganizeLibraryCoordinator,
    private val youTubeCookieHelper: YouTubeCookieHelper,
    private val discordRpcCoordinator: com.stash.core.data.discord.DiscordRpcCoordinator,
    private val lastFmApiClient: LastFmApiClient,
    private val lastFmSessionPreference: LastFmSessionPreference,
    private val lastFmCredentials: LastFmCredentials,
    private val listeningEventDao: ListeningEventDao,
    private val lastFmScrobbler: LastFmScrobbler,
    private val youTubeHistoryPreference: YouTubeHistoryPreference,
    private val stashMixPreference: com.stash.core.data.prefs.StashMixPreference,
    private val homeDiscoveryPreference: com.stash.core.data.prefs.HomeDiscoveryPreference,
    private val nowPlayingPreference: com.stash.core.data.prefs.NowPlayingPreference,
    private val homeSectionsPreference: com.stash.core.data.prefs.HomeSectionsPreference,
    private val youTubeHistoryScrobbler: YouTubeHistoryScrobbler,
    private val youTubeScrobblerState: YouTubeScrobblerState,
    private val losslessPrefs: LosslessSourcePreferences,
    private val streamingQualityPrefs: StreamingQualityPreferences,
    private val qbdlxCredentialStore: QbdlxCredentialStore,
    private val losslessAvailability: LosslessAvailability,
    private val sourceProbe: SourceProbe,
    private val qobuzAccountConnector: QobuzAccountConnector,
    private val likePreferences: LikePreferences,
    private val trackDao: TrackDao,
    private val settingsDeepLinkController: com.stash.core.data.navigation.SettingsDeepLinkController,
    private val crashFileStore: CrashFileStore,
    private val streamingPreference: com.stash.core.data.prefs.StreamingPreference,
    private val crossfadePreference: com.stash.core.data.prefs.CrossfadePreference,
    private val autoplayRadioPreference: com.stash.core.data.prefs.AutoplayRadioPreference,
    private val radioEnginePreference: com.stash.core.data.prefs.RadioEnginePreference,
    private val radioEngines: com.stash.core.data.radio.RadioEngines,
    private val radioStartPreference: com.stash.core.data.prefs.RadioStartPreference,
    private val radioDepthPreference: com.stash.core.data.prefs.RadioDepthPreference,
    private val headphonePreference: com.stash.core.data.prefs.HeadphonePreference,
    private val otherAppSoundPreference: com.stash.core.data.prefs.OtherAppSoundPreference,
    private val databaseBackupManager: DatabaseBackupManager,
    private val listenBrainzPreference: com.stash.core.data.listenbrainz.ListenBrainzPreference,
    private val listenBrainzApiClient: com.stash.core.data.listenbrainz.ListenBrainzApiClient,
    private val listenSinkCoordinator: com.stash.core.data.listen.ListenSinkCoordinator,
    private val listenSubmissionDao: com.stash.core.data.db.dao.ListenSubmissionDao,
    /**
     * Issue #255 — Last.fm-as-a-source lifecycle. Connect/disconnect
     * reconcile the "Recommended by Last.fm" recipe so the Sync-tab
     * source card appears (or disappears) immediately, not next launch.
     */
    private val lastFmRecommendationSource: com.stash.core.data.mix.LastFmRecommendationSource,
    /**
     * Which connected accounts the last sync found signed out, so Accounts can
     * offer Reconnect on that card; a fresh sign-in or a disconnect clears the
     * source's flag (see [SyncStateManager.clearAuthExpiry]).
     */
    private val syncStateManager: com.stash.core.data.sync.SyncStateManager,
    /** The line under each "Like on … too" switch, and its "tap to retry". */
    private val likeCoordinator: com.stash.core.data.social.LikeCoordinator,
    private val syncPreferences: com.stash.core.data.sync.SyncPreferencesManager,
    /**
     * The other Spotify accounts (plan 2026-11-04 §3): a Connect as one of them is refused, and
     * Disconnect removes them all first. core:auth can't see them, so both checks live here.
     */
    private val spotifyAccountDao: com.stash.core.data.db.dao.SpotifyAccountDao,
    private val spotifyExtraAccountRemover: com.stash.core.data.sync.SpotifyExtraAccountRemover,
    /** Starts the songs that stop waiting for lossless when the lossy fallback is switched on. */
    private val downloadQueueResumer: com.stash.core.data.sync.DownloadQueueResumer,
) : ViewModel() {

    // ── ListenBrainz ────────────────────────────────────────────────────────
    //
    // Exposed as standalone StateFlows rather than threaded through the big
    // combine(...) below. That combine no longer uses numeric indices (see
    // [Values]), but it is still dozens of sources feeding one monolithic UiState, and
    // ListenBrainz belongs to one screen — keeping it separate is the right shape
    // regardless.

    private val _listenBrainzTokenInput = MutableStateFlow("")
    val listenBrainzTokenInput: StateFlow<String> = _listenBrainzTokenInput

    /** Transient states the persisted prefs cannot express (validating / failed). */
    private val _listenBrainzTransient =
        MutableStateFlow<com.stash.feature.settings.components.ListenBrainzState?>(null)

    private val _isListenBrainzDraining = MutableStateFlow(false)
    val isListenBrainzDraining: StateFlow<Boolean> = _isListenBrainzDraining

    /**
     * Outstanding listens for ListenBrainz. Depends on the connect cutoff, so it
     * has to be resolved per emission — see ListenSubmissionDao.pendingCountFor.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val listenBrainzPending: kotlinx.coroutines.flow.Flow<Int> =
        listenBrainzPreference.connectedAtMs.flatMapLatest { since ->
            if (since == null) {
                kotlinx.coroutines.flow.flowOf(0)
            } else {
                listenSubmissionDao.pendingCountFor(
                    com.stash.core.data.listenbrainz.ListenBrainzSink.TARGET_ID,
                    sinceMs = since,
                )
            }
        }

    val listenBrainzState: StateFlow<com.stash.feature.settings.components.ListenBrainzState> =
        combine(
            listenBrainzPreference.token,
            listenBrainzPreference.nowPlayingEnabled,
            listenBrainzPending,
            _listenBrainzTransient,
        ) { token, nowPlaying, pending, transient ->
            when {
                // A transient state only survives while disconnected; once a token
                // is stored the real state wins so a stale error cannot mask a
                // working connection.
                token == null && transient != null -> transient
                token == null -> com.stash.feature.settings.components.ListenBrainzState.Disconnected
                else -> com.stash.feature.settings.components.ListenBrainzState.Connected(
                    pendingListens = pending,
                    nowPlayingEnabled = nowPlaying,
                )
            }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = com.stash.feature.settings.components.ListenBrainzState.Disconnected,
        )

    val mirrorLikesLastFm: StateFlow<Boolean> =
        likePreferences.mirrorLikesLastFm.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    // ── Like mirroring status ──────────────────────────────────────────────
    //
    // Standalone flows, like ListenBrainz's: they belong to the account cards
    // alone, and the outbox they read changes on its own schedule.

    val likeStatusSpotify: StateFlow<com.stash.core.data.social.LikeMirrorStatus> = likeStatus(Destination.SPOTIFY)
    val likeStatusYtMusic: StateFlow<com.stash.core.data.social.LikeMirrorStatus> = likeStatus(Destination.YT_MUSIC)
    val likeStatusLastFm: StateFlow<com.stash.core.data.social.LikeMirrorStatus> = likeStatus(Destination.LAST_FM)

    private fun likeStatus(destination: Destination) = likeCoordinator.status(destination).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = com.stash.core.data.social.LikeMirrorStatus.UP_TO_DATE,
    )

    /** "Tap to retry" under a like switch: what's waiting for [destination] goes again now. */
    fun onRetryLikeMirror(destination: Destination) {
        viewModelScope.launch { likeCoordinator.retry(destination) }
    }

    /**
     * A sign-in to [destination] just succeeded: what its old sign-in held back (and anything parked there) goes again now.
     * Bookkeeping: a failure here never fails the sign-in.
     */
    private suspend fun retryLikesAfterSignIn(destination: Destination) {
        try {
            likeCoordinator.retry(destination)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("SettingsVM", "couldn't retry likes for $destination after sign-in", e)
        }
    }

    /**
     * Issue #112 — submit only the primary artist to Last.fm. Exposed as its
     * own flow rather than folded into the main `combine`, which is index-based
     * (`values[N]`) and would need every downstream index shifted.
     */
    val scrobbleFirstArtistOnly: StateFlow<Boolean> =
        lastFmSessionPreference.firstArtistOnly.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    fun onScrobbleFirstArtistOnlyChanged(enabled: Boolean) {
        viewModelScope.launch { lastFmSessionPreference.setFirstArtistOnly(enabled) }
    }

    fun onListenBrainzTokenChange(value: String) {
        _listenBrainzTokenInput.value = value
        // Clear a previous failure as soon as the user edits — leaving the error up
        // while they retype reads as if the new token already failed.
        if (_listenBrainzTransient.value is com.stash.feature.settings.components.ListenBrainzState.Error) {
            _listenBrainzTransient.value = null
        }
    }

    /**
     * Validates before storing, so a mistyped token fails here rather than being
     * saved and silently never scrobbling.
     */
    fun onConnectListenBrainz() {
        val token = _listenBrainzTokenInput.value.trim()
        if (token.isBlank()) return
        _listenBrainzTransient.value = com.stash.feature.settings.components.ListenBrainzState.Validating
        viewModelScope.launch {
            val valid = runCatching { listenBrainzApiClient.validateToken(token) }.getOrDefault(false)
            if (valid) {
                _listenBrainzTransient.value = if (savedLogin { listenBrainzPreference.connect(token, System.currentTimeMillis()) }) {
                    _listenBrainzTokenInput.value = ""
                    null
                } else {
                    com.stash.feature.settings.components.ListenBrainzState.Error(CONNECT_SAVE_FAILED)
                }
            } else {
                _listenBrainzTransient.value =
                    com.stash.feature.settings.components.ListenBrainzState.Error(
                        "That token didn't work. Copy it again from listenbrainz.org/profile.",
                    )
            }
        }
    }

    /** Runs [save], which seals a login before storing it: false when this phone's Keystore would not (nothing was stored). */
    private suspend fun savedLogin(save: suspend () -> Unit): Boolean = try {
        save()
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        // Never the exception's text: it could quote the login.
        android.util.Log.w("SettingsVM", "sign-in not saved: ${e.javaClass.simpleName}")
        false
    }

    fun onDisconnectListenBrainz() {
        viewModelScope.launch {
            listenBrainzPreference.clear()
            // Drop this destination's submission rows too, so reconnecting later
            // starts clean instead of inheriting stale attempt counts.
            runCatching {
                listenSubmissionDao.clearTarget(
                    com.stash.core.data.listenbrainz.ListenBrainzSink.TARGET_ID,
                )
            }
            _listenBrainzTransient.value = null
        }
    }

    fun onListenBrainzNowPlayingToggle(enabled: Boolean) {
        viewModelScope.launch { listenBrainzPreference.setNowPlayingEnabled(enabled) }
    }

    fun onSyncListenBrainzNow() {
        if (_isListenBrainzDraining.value) return
        _isListenBrainzDraining.value = true
        viewModelScope.launch {
            runCatching { listenSinkCoordinator.drainAll() }
            _isListenBrainzDraining.value = false
        }
    }

    /**
     * Live streaming-mode flag (Online vs Offline). Mirrors what the
     * Home top-bar chip reads from the same [streamingPreference] —
     * Settings is the canonical home for this preference; the chip is
     * the quick-access surface. Both end up writing through
     * [MusicRepository.applyStreamingMode].
     */
    val streamingEnabled: kotlinx.coroutines.flow.StateFlow<Boolean> =
        streamingPreference.enabled.stateIn(
            scope = viewModelScope,
            started = kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    /**
     * Flip streaming mode from the Settings tab. Routes through the
     * repository so workers + prefs stay in sync — same path as
     * [HomeViewModel.onStreamingToggle], minus the first-time
     * disclosure dialog (a user opening Settings is already deliberate;
     * we don't need the educational popup here).
     */
    fun onStreamingToggle(enabled: Boolean) {
        if (enabled == streamingEnabled.value) return
        viewModelScope.launch {
            musicRepository.applyStreamingMode(enabled = enabled)
        }
    }

    /**
     * Live "stream on cellular" preference. Surfaced as a switch in the
     * Settings Playback section; PlayerRepositoryImpl.buildMediaItemForTrack
     * reads it via streamingPreference.streamOnCellular to refuse streams
     * on metered networks when this is false (the default).
     */
    val streamOnCellular: kotlinx.coroutines.flow.StateFlow<Boolean> =
        streamingPreference.streamOnCellular.stateIn(
            scope = viewModelScope,
            started = kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    /** Persist the cellular-streaming preference flip. */
    fun onStreamOnCellularToggle(value: Boolean) {
        if (value == streamOnCellular.value) return
        viewModelScope.launch {
            streamingPreference.setStreamOnCellular(value)
        }
    }

    /**
     * Test-only "Force YouTube fallback" toggle. When on,
     * [StreamSourceRegistry] skips the lossless rungs and streams every track
     * via YouTube — surfaced as a switch in the Diagnostics card so the
     * lossless-down fallback path can be reproduced on demand.
     */
    val forceYouTubeFallback: kotlinx.coroutines.flow.StateFlow<Boolean> =
        streamingPreference.forceYouTubeFallback.stateIn(
            scope = viewModelScope,
            started = kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    /** Persist the force-YouTube-fallback test toggle flip. */
    fun setForceYouTubeFallback(v: Boolean) = viewModelScope.launch {
        streamingPreference.setForceYouTubeFallback(v)
    }

    val forceQbdlxOnly: kotlinx.coroutines.flow.StateFlow<Boolean> =
        streamingPreference.forceQbdlxOnly.stateIn(
            scope = viewModelScope,
            started = kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    /** Persist the force-qbdlx-only test toggle flip. */
    fun setForceQbdlxOnly(v: Boolean) = viewModelScope.launch {
        streamingPreference.setForceQbdlxOnly(v)
    }

    /** Debug-only "Test: skip Qobuz (Tidal first)" — raw stored value for the debug row. */
    val skipQobuz: kotlinx.coroutines.flow.StateFlow<Boolean> =
        streamingPreference.skipQobuz.stateIn(
            scope = viewModelScope,
            started = kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    /** Persist the skip-Qobuz test toggle flip (honored only on debuggable builds). */
    fun setSkipQobuz(v: Boolean) = viewModelScope.launch {
        streamingPreference.setSkipQobuz(v)
    }

    /** Crossfade on/off — drives the Playback section toggle. Off by default. */
    /** Autoplay radio: seed a song radio when the last queued track starts. On by default. */
    val autoplayRadioEnabled: kotlinx.coroutines.flow.StateFlow<Boolean> =
        autoplayRadioPreference.enabled.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            true,
        )

    val songTapRadio: kotlinx.coroutines.flow.StateFlow<Boolean> =
        autoplayRadioPreference.songTapRadio.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            false,
        )

    /** Which engine builds stations: Stash's Last.fm graph, or YouTube Music. Stash by default. */
    val radioEngine: kotlinx.coroutines.flow.StateFlow<com.stash.core.data.radio.RadioEngineId> =
        radioEnginePreference.engine.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            com.stash.core.data.prefs.RadioEnginePreferencesManager.DEFAULT,
        )

    /**
     * The engines this build actually has, and whether each can serve right now — the picker
     * shows only these, so a build without the YouTube Music module can't offer it, and an
     * install with no account is told to connect one rather than being handed a choice that
     * silently does nothing.
     *
     * Re-read whenever the choice changes, since that is when a listener has just come back
     * from connecting (or disconnecting) an account, and it is the only signal this screen
     * gets.
     */
    val radioEngineOptions: kotlinx.coroutines.flow.StateFlow<List<RadioEngineOption>> =
        radioEnginePreference.engine
            .map { chosen ->
                radioEngines.all().map { engine ->
                    // The engine in use is always selectable: a choice that became unavailable
                    // must still be switchable away from.
                    RadioEngineOption(
                        id = engine.id,
                        available = engine.id == chosen || engine.available(),
                    )
                }
            }
            .catch { emit(emptyList()) }
            .stateIn(
                viewModelScope,
                kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
                radioEngines.all().map { RadioEngineOption(it.id, available = true) },
            )

    val headphoneResumeOnReconnect: kotlinx.coroutines.flow.StateFlow<Boolean> =
        headphonePreference.resumeOnReconnect.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            false,
        )

    fun onHeadphoneResumeOnReconnectToggle(enabled: Boolean) {
        viewModelScope.launch { headphonePreference.setResumeOnReconnect(enabled) }
    }

    fun onSongTapRadioToggle(enabled: Boolean) {
        viewModelScope.launch { autoplayRadioPreference.setSongTapRadio(enabled) }
    }

    val otherAppSound: kotlinx.coroutines.flow.StateFlow<com.stash.core.data.prefs.OtherAppSound> =
        otherAppSoundPreference.choice.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            com.stash.core.data.prefs.OtherAppSound.LOWER,
        )

    fun onOtherAppSoundChange(choice: com.stash.core.data.prefs.OtherAppSound) {
        viewModelScope.launch { otherAppSoundPreference.setChoice(choice) }
    }

    fun onAutoplayRadioToggle(enabled: Boolean) {
        viewModelScope.launch { autoplayRadioPreference.setEnabled(enabled) }
    }

    fun onRadioEngineChange(engine: com.stash.core.data.radio.RadioEngineId) {
        viewModelScope.launch { radioEnginePreference.setEngine(engine) }
    }

    /** "Start radio right away": a radio button starts the station from the saved engine and reach, no sheet. Off by default. */
    val radioStartAtOnce: kotlinx.coroutines.flow.StateFlow<Boolean> =
        radioStartPreference.atOnce.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            false,
        )

    fun onRadioStartAtOnceToggle(enabled: Boolean) {
        viewModelScope.launch { radioStartPreference.setAtOnce(enabled) }
    }

    /** How far a Stash station reaches: the same saved choice as the Start a radio sheet's Close / Mixed / Far out. */
    val radioReach: kotlinx.coroutines.flow.StateFlow<com.stash.core.data.radio.v2.RadioDepth> =
        radioDepthPreference.depths.stateIn(
            viewModelScope,
            kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            com.stash.core.data.radio.v2.RadioDepth.DEFAULT,
        )

    fun onRadioReachChange(reach: com.stash.core.data.radio.v2.RadioDepth) {
        viewModelScope.launch { radioDepthPreference.setDepth(reach) }
    }

    val crossfadeEnabled: kotlinx.coroutines.flow.StateFlow<Boolean> =
        crossfadePreference.enabled.stateIn(
            scope = viewModelScope,
            started = kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    /** Crossfade fade duration in ms (clamped 1000–12000); drives the slider. */
    val crossfadeDurationMs: kotlinx.coroutines.flow.StateFlow<Long> =
        crossfadePreference.durationMs.stateIn(
            scope = viewModelScope,
            started = kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000),
            initialValue = 6000L,
        )

    /** Persist the crossfade on/off flip. */
    fun onCrossfadeToggle(enabled: Boolean) {
        if (enabled == crossfadeEnabled.value) return
        viewModelScope.launch { crossfadePreference.setEnabled(enabled) }
    }

    /** Persist the crossfade duration (clamped on write). */
    fun onCrossfadeDurationChange(ms: Long) = viewModelScope.launch {
        crossfadePreference.setDurationMs(ms)
    }

    /** Internal mutable UI state that is combined with token-manager flows. */
    private val _localState = MutableStateFlow(LocalState())

    /**
     * True when NO lossless path is configured (no connected Qobuz account, no Tidal
     * server of the user's own, no Tidal relay in the signed config) — drives the
     * Settings "no lossless source" line. Derived from [LosslessAvailability] rather
     * than the credential store: the store knows only about the user's own connected
     * account, and Tidal is a working lossless path without one.
     *
     * MUST stay declared above the [init] block: Kotlin initializes properties
     * top-to-bottom, and anything in `init` that touches this field before its
     * declaration reads null → NPE opening Settings.
     */
    val qbdlxExpired: StateFlow<Boolean> =
        losslessAvailability.anySourceConfigured.map { !it }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * The ROUTING block's rows. Built in [LosslessAvailability] — the same
     * predicates the source and downloads read — so Settings cannot claim a source
     * the resolver does not have. Configuration only, never liveness (see there).
     */
    val losslessRouting: StateFlow<List<RoutingRow>> =
        losslessAvailability.routingRows
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Tidal's 320 kbps AAC when a song has no FLAC (streaming + downloads). Default on. */
    val tidalAacFallback: StateFlow<Boolean> =
        losslessPrefs.tidalAacFallback
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    fun onTidalAacFallbackChanged(value: Boolean) {
        viewModelScope.launch { losslessPrefs.setTidalAacFallback(value) }
    }

    /**
     * A connected Qobuz account exists. What the connect form keys on, because
     * [qobuzConnectedEmail] is null for a MIGRATED pasted token — keying on the
     * email showed that user a sign-in form and no way to remove a dead token.
     */
    val qobuzHasLogin: StateFlow<Boolean> =
        qbdlxCredentialStore.hasLogin
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * Connected Qobuz account email (null = not connected, OR a migrated token).
     *
     * Reactive, so it cannot drift from the routing row that reads the same flow.
     * It used to be a MutableStateFlow filled by a coroutine off `init`, which lost
     * the race against [losslessRouting]'s DataStore read often enough to show the
     * email in the ROUTING row while the connect form 60dp below still read
     * "Connected (token)" — telling a password user they had pasted a token.
     */
    val qobuzConnectedEmail: StateFlow<String?> =
        qbdlxCredentialStore.connectedEmailFlow
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** True while a connect attempt is in flight (spinner + disabled button). */
    private val _qobuzConnecting = MutableStateFlow(false)
    val qobuzConnecting: StateFlow<Boolean> = _qobuzConnecting

    /** Last connect error to show, or null. Cleared on a new attempt / disconnect. */
    private val _qobuzConnectError = MutableStateFlow<String?>(null)
    val qobuzConnectError: StateFlow<String?> = _qobuzConnectError

    /** Settings › Lossless sources › Check again: the last check's verdict per ROUTING row id. */
    private val _probe = MutableStateFlow<Map<String, ProbeState>>(emptyMap())
    val sourceProbeResults: StateFlow<Map<String, ProbeState>> = _probe.asStateFlow()

    private val _probing = MutableStateFlow(false)
    val sourceProbing: StateFlow<Boolean> = _probing.asStateFlow()

    init {
        // Refresh on construction so the Diagnostics card shows the
        // correct enabled/disabled state on first frame. Cheap (a
        // single directory listing) — no need to rerun on every flow tick.
        // Must follow _localState declaration: Kotlin initializes properties
        // top-to-bottom and refreshDiagnostics() writes to _localState.
        refreshDiagnostics()
        // A switch flipped or an account connected makes the last check describe a list that is gone.
        viewModelScope.launch {
            losslessRouting.drop(1).collect { if (!_probing.value) _probe.value = emptyMap() }
        }
    }

    /**
     * v0.9.13: One-shot deep-link focus from Home banners. Read once on
     * Settings entry; the screen scrolls the targeted card into view and
     * clears the value so re-entry doesn't re-scroll. Null means "no
     * focus requested — render Settings at the top as usual".
     */
    fun consumeDeepLinkFocus(): com.stash.core.data.navigation.SettingsFocus? =
        settingsDeepLinkController.consume()

    /**
     * The main UI state, combining reactive auth states from [TokenManager],
     * the persisted quality tier, and local UI state.
     */
    val uiState: StateFlow<SettingsUiState> = combine(
        spotifyAccounts.spotifyAuthState,
        tokenManager.youTubeAuthState,
        tokenManager.discordAuthState,
        musicRepository.getTrackCount(),
        librarySizeHolder.size,
        qualityPreference.qualityTier,
        themePreference.themeMode,
        storagePreference.externalTreeUri,
        moveLibraryCoordinator.state,
        lastFmSessionPreference.session,
        listeningEventDao.pendingScrobbleCount(),
        downloadNetworkPreference.mode,
        _localState,
        youTubeHistoryPreference.enabled,
        youTubeHistoryScrobbler.health,
        youTubeHistoryScrobbler.pendingCount(),
        losslessPrefs.enabled,
        losslessPrefs.downloadMode,
        losslessPrefs.qualityTier,
        likePreferences.heartDefaultStash,
        likePreferences.heartDefaultSpotify,
        likePreferences.heartDefaultYtMusic,
        losslessPrefs.youtubeFallbackEnabled,
        stashMixPreference.enabled,
        likePreferences.mirrorLikesSpotify,
        likePreferences.mirrorLikesYtMusic,
        streamingQualityPrefs.wifiTier,
        streamingQualityPrefs.cellularTier,
        streamingQualityPrefs.saveData,
        themePreference.amoledDark,
        homeDiscoveryPreference.enabled,
        nowPlayingPreference.ambientAnimationEnabled,
        nowPlayingPreference.ambientStyle,
        nowPlayingPreference.cycleAlbumArt,
        homeSectionsPreference.order,
        homeSectionsPreference.hidden,
        homeSectionsPreference.showLikedOnHome,
        homeSectionsPreference.communityOn,
        storagePreference.libraryLayout,
        reorganizeLibraryCoordinator.state,
    ) { values ->
        // Read strictly in the order the flows are declared above. See [Values]:
        // there are no positional indices to renumber, and requireExhausted()
        // below turns "a flow was added and nobody updated the reads" into an
        // immediate, named failure instead of silently shifted data.
        val v = Values(values)
        val spotifyAuth = v.next<AuthState>()
        val youTubeAuth = v.next<AuthState>()
        val discordAuth = v.next<AuthState>()
        val trackCount = v.next<Int>()
        val librarySize = v.next<LibrarySizeBreakdown>()
        val quality = v.next<QualityTier>()
        val theme = v.next<ThemeMode>()
        val externalTree = v.next<Uri?>()
        val moveState = v.next<MoveLibraryState>()
        val lastFmSession = v.next<LastFmSession?>()
        val pendingScrobbles = v.next<Int>()
        val downloadNetworkMode = v.next<DownloadNetworkMode>()
        val local = v.next<LocalState>()
        val ytHistoryEnabled = v.next<Boolean>()
        val ytHistoryHealth = v.next<YouTubeScrobblerHealth>()
        val ytPendingCount = v.next<Int>()
        val losslessEnabled = v.next<Boolean>()
        val downloadMode = v.next<com.stash.core.model.DownloadMode>()
        val losslessQualityTier = v.next<LosslessQualityTier>()
        val heartDefaultStash = v.next<Boolean>()
        val heartDefaultSpotify = v.next<Boolean>()
        val heartDefaultYtMusic = v.next<Boolean>()
        val youtubeFallbackEnabled = v.next<Boolean>()
        val stashMixesEnabled = v.next<Boolean>()
        val mirrorLikesSpotify = v.next<Boolean>()
        val mirrorLikesYtMusic = v.next<Boolean>()
        val streamingWifiTier = v.next<LosslessQualityTier>()
        val streamingCellularTier = v.next<LosslessQualityTier>()
        val streamingSaveData = v.next<Boolean>()
        val amoledDark = v.next<Boolean>()
        val qobuzDiscoveryEnabled = v.next<Boolean>()
        val ambientAnimationEnabled = v.next<Boolean>()
        val ambientStyle = v.next<com.stash.core.data.prefs.AmbientStyle>()
        val cycleAlbumArt = v.next<Boolean>()
        @Suppress("UNCHECKED_CAST")
        val homeSectionOrder = v.next<List<com.stash.core.data.prefs.HomeSection>>()
        @Suppress("UNCHECKED_CAST")
        val homeSectionsHidden = v.next<Set<com.stash.core.data.prefs.HomeSection>>()
        val showLikedOnHome = v.next<Boolean>()
        val communityOn = v.next<Boolean>()
        val libraryLayout = v.next<com.stash.core.data.prefs.LibraryLayout>()
        val reorganizeState = v.next<ReorganizeLibraryState>()
        v.requireExhausted()

        val lastFmState: LastFmAuthState = local.lastFmAuthOverride
            ?: when {
                !lastFmCredentials.isConfigured -> LastFmAuthState.NotConfigured
                lastFmSession != null -> LastFmAuthState.Connected(
                    username = lastFmSession.username,
                    pendingScrobbles = pendingScrobbles,
                )
                else -> LastFmAuthState.Disconnected
            }

        SettingsUiState(
            spotifyAuthState = spotifyAuth,
            youTubeAuthState = youTubeAuth,
            discordAuthState = discordAuth,
            audioQuality = quality,
            themeMode = theme,
            amoledDark = amoledDark,
            downloadNetworkMode = downloadNetworkMode,
            totalStorageBytes = librarySize.totalBytes,
            storageInStashBytes = librarySize.inStashBytes,
            totalTracks = trackCount,
            showSpotifyWebLogin = local.showSpotifyWebLogin,
            showYouTubeWebLogin = local.showYouTubeWebLogin,
            showYouTubeCookieDialog = local.showYouTubeCookieDialog,
            showSpotifyCookieDialog = local.showSpotifyCookieDialog,
            spotifyCookieError = local.spotifyCookieError,
            isSpotifyCookieValidating = local.isSpotifyCookieValidating,
            youTubeCookieError = local.youTubeCookieError,
            isYouTubeCookieValidating = local.isYouTubeCookieValidating,
            youTubeError = local.youTubeError,
            showDiscordWebLogin = local.showDiscordWebLogin,
            showDiscordTokenDialog = local.showDiscordTokenDialog,
            discordTokenError = local.discordTokenError,
            isDiscordTokenValidating = local.isDiscordTokenValidating,
            externalTreeUri = externalTree,
            moveLibraryState = moveState,
            libraryLayout = libraryLayout,
            reorganizeLibraryState = reorganizeState,
            lastFmState = lastFmState,
            isScrobbleDraining = local.isScrobbleDraining,
            scrobbleDrainResult = local.lastScrobbleDrainResult,
            ytHistoryEnabled = ytHistoryEnabled,
            stashMixesEnabled = stashMixesEnabled,
            qobuzDiscoveryEnabled = qobuzDiscoveryEnabled,
            ambientAnimationEnabled = ambientAnimationEnabled,
            ambientStyle = ambientStyle,
            cycleAlbumArt = cycleAlbumArt,
            homeSectionOrder = homeSectionOrder,
            homeSectionsHidden = homeSectionsHidden,
            showLikedOnHome = showLikedOnHome,
            communityOn = communityOn,
            ytHistoryHealth = ytHistoryHealth,
            ytPendingCount = ytPendingCount,
            losslessEnabled = losslessEnabled,
            downloadMode = downloadMode,
            losslessQualityTier = losslessQualityTier,
            streamingWifiTier = streamingWifiTier,
            streamingCellularTier = streamingCellularTier,
            streamingSaveData = streamingSaveData,
            heartDefaultStash = heartDefaultStash,
            heartDefaultSpotify = heartDefaultSpotify,
            heartDefaultYtMusic = heartDefaultYtMusic,
            mirrorLikesSpotify = mirrorLikesSpotify,
            mirrorLikesYtMusic = mirrorLikesYtMusic,
            pendingMirrorWarning = local.pendingMirrorWarning,
            youtubeFallbackEnabled = youtubeFallbackEnabled,
            hasCrashReport = local.hasCrashReport,
            databaseBackupState = local.databaseBackupState,
            showImportConfirmation = local.showImportConfirmation,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingsUiState(),
    )

    // -- Storage actions ------------------------------------------------------

    /** Recomputes storage usage from the configured library filesystem. */
    fun refreshStorageUsage() {
        librarySizeHolder.refresh()
    }

    /**
     * Persists the user's chosen SAF tree URI (or null to revert to
     * internal). Callers MUST have already called
     * `ContentResolver.takePersistableUriPermission(uri, ...)` before
     * invoking this — the persisted URI is useless without the sticky
     * permission and would fail at write time.
     */
    fun setExternalStorageUri(uri: Uri?) {
        viewModelScope.launch {
            storagePreference.setExternalTreeUri(uri)
        }
    }

    /**
     * Counts how many downloaded tracks still live in internal storage —
     * used by the Settings UI to decide whether to surface the "Move
     * library" action.
     */
    suspend fun countMovableTracks(): Int = moveLibraryCoordinator.countMovableTracks()

    /** Starts the library-move job on the coordinator's app-scoped job. */
    fun startMoveLibrary(targetUri: Uri) {
        moveLibraryCoordinator.start(targetUri)
    }

    /** Cancels an in-progress move. State reverts to Idle. */
    fun cancelMoveLibrary() {
        moveLibraryCoordinator.cancel()
    }

    /** Dismisses a terminal Done/Error state, returning to Idle. */
    fun dismissMoveLibrary() {
        moveLibraryCoordinator.dismiss()
    }

    // -- Folder structure (#198 / #104) ---------------------------------------

    /**
     * Persists the folder structure new downloads are filed under. Does not
     * move existing files — the user opts into that with [startReorganize].
     */
    fun setLibraryLayout(layout: com.stash.core.data.prefs.LibraryLayout) {
        viewModelScope.launch {
            storagePreference.setLibraryLayout(layout)
        }
    }

    /** Starts the reorganize job on the coordinator's app-scoped job. */
    fun startReorganize() {
        reorganizeLibraryCoordinator.start()
    }

    /** Cancels an in-progress reorganize. State reverts to Idle. */
    fun cancelReorganize() {
        reorganizeLibraryCoordinator.cancel()
    }

    /** Dismisses a terminal Done/Error state, returning to Idle. */
    fun dismissReorganize() {
        reorganizeLibraryCoordinator.dismiss()
    }

    /**
     * Counts downloaded tracks whose on-disk location doesn't already match
     * the chosen structure — used by the Settings UI to gate and label the
     * "Reorganize" action.
     */
    suspend fun countMisplacedTracks(): Int =
        runCatching { reorganizeLibraryCoordinator.countMisplacedTracks() }.getOrDefault(0)

    /**
     * Triggers a database export to the chosen URI.
     */
    fun onExportDatabase(
        uri: Uri,
        scope: com.stash.core.data.db.BackupExportScope = com.stash.core.data.db.BackupExportScope.EVERYTHING,
    ) {
        viewModelScope.launch {
            _localState.update { it.copy(databaseBackupState = DatabaseBackupState.Exporting) }
            val result = databaseBackupManager.exportDatabase(uri, scope)
            val what = when (scope) {
                com.stash.core.data.db.BackupExportScope.EVERYTHING -> "Library and settings exported"
                com.stash.core.data.db.BackupExportScope.LIBRARY_ONLY -> "Library exported"
                com.stash.core.data.db.BackupExportScope.LIKES_ONLY -> "Liked songs exported"
                com.stash.core.data.db.BackupExportScope.SETTINGS_ONLY -> "Settings exported"
            }
            _localState.update {
                it.copy(
                    databaseBackupState = result.fold(
                        onSuccess = { DatabaseBackupState.Success(what) },
                        onFailure = { t -> DatabaseBackupState.Error(t.message ?: "Export failed") }
                    )
                )
            }
        }
    }

    /**
     * Triggers a database import from the chosen URI. The user picks a
     * [BackupImportScope] in the confirmation dialog; scopes that swap files
     * behind live singletons end with an app process kill to force a clean
     * re-init, while LIBRARY_MERGE writes through the live database and just
     * reports its tally.
     */
    fun onImportDatabase(uri: Uri) {
        _localState.update { it.copy(showImportConfirmation = true, pendingImportUri = uri) }
    }

    /**
     * Confirms the pending database import with the user-chosen [scope].
     *
     * One that swaps files runs to its end and to the restart, whatever becomes
     * of this screen ([restoreScope]). A merge restarts nothing, and stays in the
     * screen's own scope.
     */
    fun onConfirmImportDatabase(scope: BackupImportScope) {
        val uri = _localState.value.pendingImportUri ?: return
        _localState.update { it.copy(showImportConfirmation = false, pendingImportUri = null) }

        val runIn = if (scope == BackupImportScope.LIBRARY_MERGE) viewModelScope else restoreScope
        runIn.launch {
            _localState.update { it.copy(databaseBackupState = DatabaseBackupState.Importing) }
            val result = databaseBackupManager.importDatabase(uri, scope)

            if (result.isSuccess) {
                val summary = result.getOrThrow()

                // v0.9.x (#235): a library MERGE never swaps files — the data
                // is already visible through the live Room instance — so we
                // simply report what was added instead of restarting.
                if (!summary.requiresRestart) {
                    _localState.update {
                        it.copy(
                            databaseBackupState =
                            DatabaseBackupState.Success(mergeSuccessMessage(summary)),
                        )
                    }
                    return@launch
                }

                // The import manager peeks at the restored preferences
                // to detect if an external storage folder was configured.
                val restoredTreeUri = summary.restoredTreeUri

                if (restoredTreeUri != null) {
                    // Check if we ALREADY have the permission (maybe it's a restore over same install)
                    val hasPermission = appContext.contentResolver.persistedUriPermissions.any {
                        it.uri == restoredTreeUri && it.isReadPermission
                    }

                    if (hasPermission) {
                        finishImportAndRestart()
                    } else if (!screenOpen) {
                        onRestoreFolderRegrantResult(null) // nobody is left to ask
                    } else {
                        // We need the user to re-grant permission for the restored folder
                        // BEFORE we restart, so that the startup migrations can see the files.
                        // The screen MUST answer with [onRestoreFolderRegrantResult] whatever
                        // the picker's outcome — the files are already swapped.
                        restoreAwaitingFolderGrant = restoredTreeUri
                        _localState.update { it.copy(databaseBackupState = DatabaseBackupState.Idle) }
                        _restoredFolderToAskFor.value = restoredTreeUri
                    }
                } else {
                    finishImportAndRestart()
                }
            } else {
                val failure = result.exceptionOrNull()
                val message = failure?.message ?: "Import failed"
                // Undone, but the library was closed for it and can't be opened again before the app
                // starts anew: no play, like or download would be kept until then.
                val restarts = failure is RestoreUndoneException
                showOutcome(DatabaseBackupState.Error(message), message, restarts)
                if (restarts) restartAfter(UNDONE_RESTORE_MESSAGE_MS)
            }
        }
    }

    /** Human-readable tally for a completed [BackupImportScope.LIBRARY_MERGE]. */
    private fun mergeSuccessMessage(summary: BackupImportResult): String {
        val pluralTracks = if (summary.addedTracks == 1) "track" else "tracks"
        val pluralPlaylists = if (summary.addedPlaylists == 1) "playlist" else "playlists"
        val pluralEntries = if (summary.mergedMemberships == 1) "entry" else "entries"
        return when {
            summary.addedTracks == 0 && summary.addedPlaylists == 0 &&
                summary.mergedMemberships == 0 ->
                "Nothing new to import — your library already contains everything from this backup."
            else -> "Merge complete — added ${summary.addedTracks} new $pluralTracks, " +
                "${summary.addedPlaylists} new $pluralPlaylists, and " +
                "${summary.mergedMemberships} playlist $pluralEntries. Settings were left untouched."
        }
    }

    /**
     * Where a restore that swaps files runs, up to the restart it ends in. Not
     * [viewModelScope]: that ends with the screen, while music can keep the app
     * alive, which would go on running on the swapped files.
     */
    private val restoreScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    /**
     * The restored library folder the screen is asking the user to re-grant,
     * between [onConfirmImportDatabase] handing it off and
     * [onRestoreFolderRegrantResult] answering. Null when no re-grant is pending.
     */
    private var restoreAwaitingFolderGrant: Uri? = null

    /**
     * That folder until the screen has asked for it ([onRestoredFolderAsked]). It is held here because the restore can end while
     * the screen can't ask: it is being drawn anew after a rotation, or the app is in the background, from where no picker opens.
     */
    private val _restoredFolderToAskFor = MutableStateFlow<Uri?>(null)
    val restoredFolderToAskFor: StateFlow<Uri?> = _restoredFolderToAskFor.asStateFlow()

    /** The Library & Storage screen is there to ask in, also while it is being drawn anew. */
    private var screenOpen = true

    /** The folder picker is being opened: from now on the answer is awaited, and nothing asks again. */
    fun onRestoredFolderAsked() {
        _restoredFolderToAskFor.value = null
    }

    fun onScreenOpened() {
        screenOpen = true
    }

    /**
     * The screen is gone. With [comesBack] the system takes the activity down and makes it anew, and the new one asks, or gets
     * the open picker's answer. Without it nobody does any more, so a restore that waits for the folder restarts without it.
     */
    fun onScreenClosed(comesBack: Boolean) {
        if (comesBack) return
        screenOpen = false
        if (restoreAwaitingFolderGrant != null) onRestoreFolderRegrantResult(null)
    }

    override fun onCleared() {
        super.onCleared()
        screenOpen = false
        if (restoreAwaitingFolderGrant == null) return
        // The activity made anew has a view model of its own. That doesn't know about a question that hasn't been asked, but it
        // gets the open picker's answer and restarts with it. Only when the app is swiped away behind the picker there is none,
        // and nothing tells: so the picker has its time, and no more.
        val pickerOpen = _restoredFolderToAskFor.value == null
        restoreScope.launch {
            if (pickerOpen) delay(PICKER_ALONE_MS)
            onRestoreFolderRegrantResult(null)
        }
    }

    /**
     * Answers the folder re-grant that [onConfirmImportDatabase] asked for, for
     * EVERY outcome of the picker: [pickedUri] is null when the user cancelled
     * (or no picker could be shown).
     *
     * Always restarts. By the time the picker is up the import has already
     * closed Room and swapped the `datastore/` files under the live DataStore
     * singletons, so this process must not keep running: a cancel used to just
     * return to Settings, where live lists stopped updating and the next
     * settings toggle wrote the stale in-memory prefs back over the restored
     * files. Without a grant, the restarted app simply lacks access to the
     * folder until the user picks it again in Library & Storage.
     *
     * A folder other than the restored one is handed over through
     * [RestoredFolderHandoff] and applied after the restart, never written
     * through [StoragePreference] here: that DataStore still holds its
     * pre-restore copy, and an edit would overwrite the restored
     * `storage_preferences` file with it (racing the process kill besides).
     */
    fun onRestoreFolderRegrantResult(pickedUri: Uri?) {
        val restored = restoreAwaitingFolderGrant
        restoreAwaitingFolderGrant = null
        _restoredFolderToAskFor.value = null
        if (pickedUri != null && pickedUri != restored) {
            RestoredFolderHandoff.record(appContext, pickedUri)
        }
        finishImportAndRestart(
            if (pickedUri == null) {
                "Database imported. Restarting… Choose your library folder again in Library & Storage."
            } else {
                "Database imported. Restarting..."
            },
        )
    }

    /**
     * Relaunches the app and kills this process so every component (Room,
     * DataStore, Tink) re-initializes with the restored data. A `var` only so
     * tests can observe the restart without killing the test JVM.
     */
    internal var restartProcess: () -> Unit = {
        val intent = appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)
        if (intent != null) {
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
            appContext.startActivity(intent)
        }
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    private fun finishImportAndRestart(message: String = "Database imported. Restarting...") {
        showOutcome(DatabaseBackupState.Success(message), message, restarts = true)
        restartAfter(RESTORED_MESSAGE_MS)
    }

    /** OK under the message the app restarts after; null while no restart is coming. */
    private var messageRead: CompletableDeferred<Unit>? = null

    /**
     * Restarts the app after [messageMs], the time to read what is on the screen, or at once with OK. In [restoreScope]: the
     * restart must happen even if this ViewModel is cleared first. Backing out of Settings during the message used to cancel
     * it and leave the app running on the swapped files.
     */
    private fun restartAfter(messageMs: Long) {
        val read = CompletableDeferred<Unit>()
        messageRead = read
        restoreScope.launch {
            withTimeoutOrNull(messageMs) { read.await() }
            restartProcess()
        }
    }

    /**
     * Shows on the screen how a restore ended. Where nobody gets to read it there, since the screen is gone or the app restarts
     * before the listener is back at it, [message] comes up over whatever is in front instead.
     */
    private fun showOutcome(outcome: DatabaseBackupState, message: String, restarts: Boolean) {
        _localState.update { it.copy(databaseBackupState = outcome) }
        val inFront = _restoredFolderToAskFor.subscriptionCount.value > 0
        if (!inFront && (restarts || !screenOpen)) tellElsewhere(message)
    }

    /** A `var` for the same reason as [restartProcess]. */
    internal var tellElsewhere: (String) -> Unit = { Toast.makeText(appContext, it, Toast.LENGTH_LONG).show() }

    /**
     * Cancels the pending database import.
     */
    fun onCancelImportDatabase() {
        _localState.update { it.copy(showImportConfirmation = false, pendingImportUri = null) }
    }

    /** What the backup dialog shows, for tests: [uiState] waits for forty other flows before it says anything. */
    internal val databaseBackupState: DatabaseBackupState get() = _localState.value.databaseBackupState

    /**
     * Dismisses the backup Success/Error overlay, and with it the wait before a restart. A tap beside it or Back ([byButton]
     * false) dismisses nothing while something runs, nor while a restart is coming: somebody who taps on while "Importing" stands
     * there would restart the app before they could read why.
     */
    fun onDismissDatabaseBackupStatus(byButton: Boolean = true) {
        val state = _localState.value.databaseBackupState
        if (!byButton && (state is DatabaseBackupState.Exporting || state is DatabaseBackupState.Importing || messageRead != null)) return
        _localState.update { it.copy(databaseBackupState = DatabaseBackupState.Idle) }
        messageRead?.complete(Unit)
    }

    // -- Last.fm actions ------------------------------------------------------

    /**
     * Step 1 of the Last.fm web-auth flow: request a one-shot auth token
     * from Last.fm and transition to [LastFmAuthState.AwaitingAuth]. The
     * screen is expected to open the user's browser to
     * `https://www.last.fm/api/auth/?api_key=X&token=Y` so they can
     * approve. Returns the URL to open so the screen can hand it to
     * UriHandler.
     */
    fun onConnectLastFm(onUrlReady: (String) -> Unit) {
        viewModelScope.launch {
            val tokenResult = lastFmApiClient.getAuthToken()
            tokenResult.fold(
                onSuccess = { token ->
                    _localState.update {
                        it.copy(lastFmAuthOverride = LastFmAuthState.AwaitingAuth(token))
                    }
                    val url = "https://www.last.fm/api/auth/?api_key=" +
                        "${lastFmCredentials.apiKey}&token=$token"
                    onUrlReady(url)
                },
                onFailure = { t ->
                    _localState.update {
                        it.copy(
                            lastFmAuthOverride = LastFmAuthState.Error(
                                t.message ?: "Couldn't request Last.fm auth token",
                            ),
                        )
                    }
                },
            )
        }
    }

    /**
     * Step 2: user has approved in their browser, back in Stash they tap
     * "Finish connecting." Exchange the stored token for a session key.
     */
    fun onFinishLastFmAuth() {
        val override = _localState.value.lastFmAuthOverride
        if (override !is LastFmAuthState.AwaitingAuth) return
        viewModelScope.launch {
            val result = lastFmApiClient.getSession(override.token)
            result.fold(
                onSuccess = { (username, sessionKey) ->
                    if (!savedLogin { lastFmSessionPreference.save(LastFmSession(username, sessionKey)) }) {
                        _localState.update { it.copy(lastFmAuthOverride = LastFmAuthState.Error(CONNECT_SAVE_FAILED)) }
                        return@launch
                    }
                    // Loves held back by the old session go now, their tries counted from zero
                    retryLikesAfterSignIn(com.stash.core.data.social.Destination.LAST_FM)
                    // Issue #255: the connection just became a SOURCE. Reconcile
                    // so "Recommended by Last.fm" activates now — the user sees
                    // it on the Sync tab without restarting.
                    // kickRefresh: the user is watching the Sync tab right
                    // now — without it the new playlist sits empty until the
                    // next daily cycle or app restart.
                    runCatching { lastFmRecommendationSource.reconcile(kickRefresh = true) }
                        .onFailure { android.util.Log.w("SettingsVM", "lastfm reconcile failed", it) }
                    // Clear the override — the session flow now drives Connected state.
                    _localState.update { it.copy(lastFmAuthOverride = null) }
                },
                onFailure = { t ->
                    _localState.update {
                        it.copy(
                            lastFmAuthOverride = LastFmAuthState.Error(
                                t.message ?: "Couldn't finish Last.fm connection. " +
                                    "Did you tap Allow on Last.fm's website?",
                            ),
                        )
                    }
                },
            )
        }
    }

    /** Forget the Last.fm session + stop scrobbling. */
    fun onDisconnectLastFm() {
        viewModelScope.launch {
            lastFmSessionPreference.clear()
            // Issue #255: no session → no source. Deactivate the recipe and
            // hide its playlist; nothing is deleted, reconnect restores it.
            runCatching { lastFmRecommendationSource.reconcile() }
                .onFailure { android.util.Log.w("SettingsVM", "lastfm reconcile failed", it) }
            _localState.update { it.copy(lastFmAuthOverride = null) }
        }
    }

    /** Dismiss a Last.fm error banner and return to Disconnected. */
    fun onDismissLastFmError() {
        _localState.update { it.copy(lastFmAuthOverride = null) }
    }

    /**
     * Manually drain the pending Last.fm scrobble queue. Triggered from
     * the Settings "Sync scrobbles now" button. Result is surfaced via a
     * one-shot flag on LocalState so the UI can show a snackbar like
     * "Sent 312 scrobbles" — the reactive pending-count Flow keeps the
     * subtitle under the button accurate on its own.
     */
    fun onSyncScrobblesNow() {
        viewModelScope.launch {
            _localState.update { it.copy(isScrobbleDraining = true) }
            val result = runCatching { lastFmScrobbler.drainNow() }.getOrNull()
            _localState.update {
                it.copy(
                    isScrobbleDraining = false,
                    lastScrobbleDrainResult = result,
                )
            }
        }
    }

    /** UI acknowledgement of the drain snackbar. */
    fun onClearScrobbleDrainResult() {
        _localState.update { it.copy(lastScrobbleDrainResult = null) }
    }

    /**
     * Per-source "session expired" flags from the last sync's auth probe. Kept
     * out of the big [uiState] combine for the same reason as ListenBrainz: one
     * screen (Accounts) reads it. Only meaningful for a source whose auth state
     * is still Connected: the stored credential is there, the service rejected it.
     */
    val authExpiry: StateFlow<com.stash.core.data.sync.AuthExpiryState> = syncStateManager.authExpiry

    // -- Spotify actions ------------------------------------------------------

    /**
     * Opens the Spotify WebView login flow. The user signs in via Spotify's
     * own login page and the app extracts the sp_dc cookie automatically.
     */
    fun onConnectSpotify() {
        _localState.update {
            it.copy(showSpotifyWebLogin = true)
        }
    }

    /**
     * Fallback: opens the manual sp_dc cookie paste dialog for users who
     * prefer to extract the cookie themselves.
     */
    fun onConnectSpotifyManual() {
        _localState.update {
            it.copy(
                showSpotifyWebLogin = false,
                showSpotifyCookieDialog = true,
                spotifyCookieError = null,
                isSpotifyCookieValidating = false,
            )
        }
    }

    /**
     * Closes every sign-in WebView. Called when the Accounts screen leaves for
     * good: these flags outlive it (this ViewModel is scoped to the Settings
     * graph), so a sign-in left open would otherwise greet the next visit.
     */
    fun onWebLoginsClosed() {
        _localState.update {
            it.copy(showSpotifyWebLogin = false, showYouTubeWebLogin = false, showDiscordWebLogin = false)
        }
    }

    /** Dismisses the WebView login screen. */
    fun onDismissSpotifyWebLogin() {
        _localState.update { it.copy(showSpotifyWebLogin = false) }
    }

    /**
     * Called by the WebView login when an sp_dc cookie is successfully
     * extracted from the Spotify session. Validates it the same way the
     * manual paste flow does.
     */
    fun onSpotifyWebLoginCookieExtracted(spDcCookie: String) {
        // Validation reports through the paste dialog's state, so show that
        // dialog: its spinner covers the multi-second check, and a rejected
        // cookie (stale TOTP, anonymous session, no network) shows its error.
        // With the dialog hidden, a failed web sign-in just dropped the user
        // back on "Not connected" with no message. Success closes it again.
        _localState.update { it.copy(showSpotifyWebLogin = false, showSpotifyCookieDialog = true) }
        onConnectSpotifyWithCookie(spDcCookie)
    }

    /**
     * Validates the user-provided sp_dc cookie and connects their Spotify account.
     *
     * Calls [com.stash.core.auth.spotify.SpotifyAccounts.connectSpotifyWithCookie] which exchanges the cookie for
     * an access token. On success the dialog is dismissed; on failure an error
     * message is displayed in the dialog.
     *
     * @param cookie The raw sp_dc cookie value pasted by the user.
     */
    fun onConnectSpotifyWithCookie(cookie: String, username: String = "") {
        if (cookie.isBlank()) {
            _localState.update { it.copy(spotifyCookieError = "Cookie cannot be empty") }
            return
        }

        spotifyConnectJob?.cancel()
        spotifyConnectJob = viewModelScope.launch {
            _localState.update {
                it.copy(isSpotifyCookieValidating = true, spotifyCookieError = null)
            }

            // Null: connect from the cookie. Checked already: from that check, no second token exchange.
            val checked: com.stash.core.auth.model.ValidatedSpotifySignIn? = when (val precheck = precheckSpotifyConnect(cookie)) {
                MainConnectPrecheck.ConnectCookie -> null
                is MainConnectPrecheck.ConnectChecked -> precheck.signIn
                is MainConnectPrecheck.Failed -> {
                    _localState.update { it.copy(spotifyCookieError = precheck.message, isSpotifyCookieValidating = false) }
                    return@launch
                }
                is MainConnectPrecheck.AlreadyOther -> {
                    // Refused, nothing saved. The paste dialog is the wrong place to say why (as for
                    // a different account below): it closes and the Accounts screen explains.
                    _localState.update {
                        it.copy(showSpotifyCookieDialog = false, spotifyCookieError = null, isSpotifyCookieValidating = false)
                    }
                    _spotifyAlreadyOtherAccount.value = precheck.name
                    return@launch
                }
            }

            val connected = connectGuarded {
                if (checked == null) {
                    spotifyAccounts.connectSpotifyWithCookie(cookie, username)
                } else {
                    spotifyAccounts.connectSpotifyWithSignIn(checked, username)
                }
            }
            when (val result = connected) {
                SpotifyConnectResult.Connected -> {
                    // A fresh sp_dc renews the session the last sync found expired.
                    syncStateManager.clearAuthExpiry(spotify = true)
                    retryLikesAfterSignIn(com.stash.core.data.social.Destination.SPOTIFY)
                    _localState.update {
                        it.copy(
                            showSpotifyCookieDialog = false,
                            spotifyCookieError = null,
                            isSpotifyCookieValidating = false,
                        )
                    }
                }
                is SpotifyConnectResult.DifferentAccount -> {
                    // Refused, nothing saved: the connected account (and its expired flag,
                    // and its waiting likes) stay as they were. The paste dialog is the wrong
                    // place to say why, so it closes and the Accounts screen explains.
                    _localState.update {
                        it.copy(
                            showSpotifyCookieDialog = false,
                            spotifyCookieError = null,
                            isSpotifyCookieValidating = false,
                        )
                    }
                    _spotifyAccountMismatch.value = SpotifyAccountMismatch.of(result)
                }
                SpotifyConnectResult.Invalid, null -> {
                    _localState.update {
                        it.copy(
                            spotifyCookieError = if (result == null) {
                                CONNECT_SAVE_FAILED
                            } else {
                                SPOTIFY_COOKIE_INVALID
                            },
                            isSpotifyCookieValidating = false,
                        )
                    }
                }
            }
        }
    }

    /** The Spotify sign-in being checked, which Cancel in its dialog drops. */
    private var spotifyConnectJob: Job? = null

    private val _spotifyAccountMismatch = MutableStateFlow<SpotifyAccountMismatch?>(null)

    /**
     * Set when a Spotify sign-in was refused for being another account than the connected one;
     * the Accounts screen tells the listener how to switch. Kept out of the big [uiState] combine
     * like [authExpiry]: one screen reads it.
     */
    val spotifyAccountMismatch: StateFlow<SpotifyAccountMismatch?> = _spotifyAccountMismatch.asStateFlow()

    /** The listener read why the Spotify sign-in was refused. */
    fun onDismissSpotifyAccountMismatch() {
        _spotifyAccountMismatch.value = null
    }

    /** What [precheckSpotifyConnect] found. */
    private sealed interface MainConnectPrecheck {
        /** No other accounts: connect from the cookie, exactly as before they existed. */
        data object ConnectCookie : MainConnectPrecheck

        /** Checked, and not one of the other accounts (or not identified): connect [signIn]. */
        data class ConnectChecked(val signIn: com.stash.core.auth.model.ValidatedSpotifySignIn) : MainConnectPrecheck

        /** The sign-in is one of the other accounts, [name]: refused. */
        data class AlreadyOther(val name: String) : MainConnectPrecheck

        /** The check itself said no (the cookie doesn't sign in) or failed: [message] in the paste dialog. */
        data class Failed(val message: String) : MainConnectPrecheck
    }

    /**
     * A Connect (or Reconnect) on the Spotify card must not take an account that is already one of
     * the other Spotify accounts: the same account would then be both, its library read twice and
     * its likes counted as the main account's. core:auth can't see that list, so the cookie is
     * identified here first ([com.stash.core.auth.spotify.SpotifyAccounts.validateSpotifyCookie], which saves nothing), only while
     * there are other accounts at all: with none, the connect runs exactly as before. A check that
     * can't tell whose account it is lets the connect go ahead, as the account-swap guard does: a
     * guard that can't see must not lock anyone out. A sign-in it checked is connected from that
     * check ([com.stash.core.auth.spotify.SpotifyAccounts.connectSpotifyWithSignIn]): one token exchange, not two, so a rate-limited
     * second exchange can't turn a good cookie into "invalid".
     */
    private suspend fun precheckSpotifyConnect(cookie: String): MainConnectPrecheck {
        val anyOther = try {
            spotifyAccountDao.count() > 0
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("SettingsViewModel", "couldn't read the other Spotify accounts; connecting unchecked", e)
            false
        }
        if (!anyOther) return MainConnectPrecheck.ConnectCookie
        return when (val check = connectGuarded { spotifyAccounts.validateSpotifyCookie(cookie.trim()) }) {
            null -> MainConnectPrecheck.Failed(CONNECT_SAVE_FAILED)
            com.stash.core.auth.model.SpotifyCookieCheck.Invalid -> MainConnectPrecheck.Failed(SPOTIFY_COOKIE_INVALID)
            is com.stash.core.auth.model.SpotifyCookieCheck.Valid -> {
                val other = check.account?.let { account ->
                    try {
                        spotifyAccountDao.findByAccount(account.userId)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.w("SettingsViewModel", "couldn't look the account up among the others; connecting unchecked", e)
                        null
                    }
                }
                if (other != null) MainConnectPrecheck.AlreadyOther(other.label) else MainConnectPrecheck.ConnectChecked(check.signIn)
            }
        }
    }

    private val _spotifyAlreadyOtherAccount = MutableStateFlow<String?>(null)

    /**
     * Set to an other account's name when a Connect on the Spotify card signed in as it; the
     * Accounts screen says to remove it first. One screen reads it, like [spotifyAccountMismatch].
     */
    val spotifyAlreadyOtherAccount: StateFlow<String?> = _spotifyAlreadyOtherAccount.asStateFlow()

    fun onDismissSpotifyAlreadyOtherAccount() {
        _spotifyAlreadyOtherAccount.value = null
    }

    private val _spotifyDisconnectStopped = MutableStateFlow<SpotifyDisconnectStopped?>(null)

    /**
     * Set when Disconnect stopped because an other account couldn't be signed out on this phone
     * (nothing more was disconnected); the Accounts screen says so.
     */
    val spotifyDisconnectStopped: StateFlow<SpotifyDisconnectStopped?> = _spotifyDisconnectStopped.asStateFlow()

    fun onDismissSpotifyDisconnectStopped() {
        _spotifyDisconnectStopped.value = null
    }

    /**
     * True while Spotify syncs in Refresh mode, when the Disconnect confirmation says what a
     * different account's first sync would do. One dialog reads it, so it stays out of [uiState].
     */
    val spotifyRefreshMode: StateFlow<Boolean> = syncPreferences.spotifySyncMode
        .map { it == com.stash.core.model.SyncMode.REFRESH }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * Dismisses the Spotify cookie input dialog without connecting. A check still running is
     * dropped: nothing is saved until its very last step, and this stops it short of that.
     */
    fun onDismissSpotifyCookieDialog() {
        spotifyConnectJob?.cancel()
        _localState.update {
            it.copy(
                showSpotifyCookieDialog = false,
                spotifyCookieError = null,
                isSpotifyCookieValidating = false,
            )
        }
    }

    /**
     * Disconnects the Spotify account by clearing all stored credentials.
     *
     * With other Spotify accounts added (plan 2026-11-04 §3.5, v1), every one of them is removed
     * first, each exactly as its own Remove does it ([com.stash.core.data.sync.SpotifyExtraAccountRemover]:
     * its sign-in forgotten, its rows hidden, its downloads kept): they sync behind the connected
     * account and can't stay without it (making one of them the connected account is for later).
     * Should one not sign out on this phone, nothing more is done, the connected account included,
     * and [spotifyDisconnectStopped] says which. One already gone (a second tap) counts as removed.
     */
    fun onDisconnectSpotify() {
        viewModelScope.launch {
            removeOtherSpotifyAccounts()?.let { stopped ->
                _spotifyDisconnectStopped.value = stopped
                return@launch
            }
            musicRepository.cancelPendingDownloadsForSource("SPOTIFY")
            spotifyAccounts.clearSpotifyAuth()
            // Nothing left to re-authenticate: the Sync tab's banner stops asking.
            syncStateManager.clearAuthExpiry(spotify = true)
        }
    }

    /** Removes every other Spotify account, in order; what stopped it, or null when all went. */
    private suspend fun removeOtherSpotifyAccounts(): SpotifyDisconnectStopped? {
        val others = try {
            spotifyAccountDao.getAll()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("SettingsViewModel", "couldn't read the other Spotify accounts; Spotify stays connected", e)
            return SpotifyDisconnectStopped(name = null)
        }
        for (other in others) {
            val removal = try {
                spotifyExtraAccountRemover.remove(other.id)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("SettingsViewModel", "removing an other Spotify account failed part way", e)
                null
            }
            when (removal) {
                is com.stash.core.data.sync.SpotifyAccountRemoval.Removed,
                com.stash.core.data.sync.SpotifyAccountRemoval.NotFound,
                -> Unit
                com.stash.core.data.sync.SpotifyAccountRemoval.SignInNotForgotten, null ->
                    return SpotifyDisconnectStopped(name = other.label)
            }
        }
        return null
    }

    /**
     * Runs one of the connect calls, returning null when it THREW rather than
     * answering. The connect calls end by encrypting and saving the credential;
     * when the credential store fails (e.g. the device's Keystore is
     * unavailable), the exception used to escape this bare viewModelScope
     * launch and crash the app mid sign-in. Cancellation still propagates.
     */
    private suspend fun <T : Any> connectGuarded(connect: suspend () -> T): T? = try {
        connect()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("SettingsViewModel", "connecting an account failed", e)
        null
    }

    // -- YouTube actions ------------------------------------------------------

    /**
     * Opens the YouTube Music WebView login flow. The user signs in via
     * Google's own page inside the WebView and the app extracts the full
     * cookie string (SAPISID + LOGIN_INFO at minimum) automatically.
     *
     * Phase 1 spike: this is the new primary entry point. The manual
     * cookie paste dialog stays available via [onConnectYouTubeManual]
     * for users who hit the Google "browser not secure" block.
     */
    fun onConnectYouTube() {
        _localState.update {
            it.copy(showYouTubeWebLogin = true)
        }
    }

    /**
     * Fallback: opens the manual cookie paste dialog. Triggered from
     * the WebView's "Paste cookie" toolbar action when the WebView path
     * is blocked or otherwise unwanted.
     */
    fun onConnectYouTubeManual() {
        _localState.update {
            it.copy(
                showYouTubeWebLogin = false,
                showYouTubeCookieDialog = true,
                youTubeCookieError = null,
                isYouTubeCookieValidating = false,
            )
        }
    }

    /** Dismisses the YouTube WebView login screen. */
    fun onDismissYouTubeWebLogin() {
        _localState.update { it.copy(showYouTubeWebLogin = false) }
    }

    /**
     * Called by the WebView login when the YouTube session cookies are
     * successfully harvested. Validates and persists via the same flow
     * the manual paste path uses.
     */
    fun onYouTubeWebLoginCookieExtracted(cookies: String) {
        // Shown for the same reason as Spotify's (see
        // onSpotifyWebLoginCookieExtracted): the pre-checks and the save report
        // only through the dialog, which the web path used to leave hidden.
        _localState.update { it.copy(showYouTubeWebLogin = false, showYouTubeCookieDialog = true) }
        onConnectYouTubeWithCookie(cookies)
    }

    /**
     * Validates the user-provided YouTube Music cookie and connects their account.
     *
     * The cookie must contain a SAPISID or __Secure-3PAPISID value which is
     * used for SAPISIDHASH authentication with the InnerTube API.
     *
     * @param cookie The full cookie string from the user's music.youtube.com browser session.
     */
    fun onConnectYouTubeWithCookie(cookie: String) {
        if (cookie.isBlank()) {
            _localState.update { it.copy(youTubeCookieError = "Cookie cannot be empty") }
            return
        }

        // Pre-validate before sending to TokenManager
        val sapiSid = youTubeCookieHelper.extractSapiSid(cookie)
        if (sapiSid == null) {
            _localState.update {
                it.copy(
                    youTubeCookieError = "Missing SAPISID cookie. Make sure you copied the FULL " +
                        "cookie header from music.youtube.com (Network tab > any request > Cookie header).",
                )
            }
            return
        }

        if (!youTubeCookieHelper.hasLoginInfo(cookie)) {
            _localState.update {
                it.copy(
                    youTubeCookieError = "Missing LOGIN_INFO cookie. yt-dlp requires LOGIN_INFO " +
                        "to download. Make sure you're copying the complete Cookie header, not " +
                        "individual cookies. The header should be one long string with many values " +
                        "separated by semicolons.",
                )
            }
            return
        }

        viewModelScope.launch {
            _localState.update {
                it.copy(isYouTubeCookieValidating = true, youTubeCookieError = null)
            }

            val success = connectGuarded { tokenManager.connectYouTubeWithCookie(cookie) }

            if (success == true) {
                syncStateManager.clearAuthExpiry(youtube = true)
                retryLikesAfterSignIn(com.stash.core.data.social.Destination.YT_MUSIC)
                _localState.update {
                    it.copy(
                        showYouTubeCookieDialog = false,
                        youTubeCookieError = null,
                        isYouTubeCookieValidating = false,
                    )
                }
            } else {
                _localState.update {
                    it.copy(
                        youTubeCookieError = if (success == null) {
                            CONNECT_SAVE_FAILED
                        } else {
                            "Failed to save cookie. Please try again."
                        },
                        isYouTubeCookieValidating = false,
                    )
                }
            }
        }
    }

    /**
     * Dismisses the YouTube cookie input dialog without connecting.
     */
    fun onDismissYouTubeCookieDialog() {
        _localState.update {
            it.copy(
                showYouTubeCookieDialog = false,
                youTubeCookieError = null,
                isYouTubeCookieValidating = false,
            )
        }
    }

    /**
     * Disconnects the YouTube account by clearing stored credentials.
     */
    fun onDisconnectYouTube() {
        viewModelScope.launch {
            musicRepository.cancelPendingDownloadsForSource("YOUTUBE")
            tokenManager.clearAuth(AuthService.YOUTUBE_MUSIC)
            syncStateManager.clearAuthExpiry(youtube = true)
            // yt-dlp cookie files left by runs that died mid-way each hold the
            // full YouTube session; they must not outlive the disconnect.
            withContext(Dispatchers.IO) { YtCookieFiles.sweep(appContext.noBackupFilesDir) }
        }
    }

    /**
     * Dismisses the YouTube error dialog.
     */
    fun onDismissYouTubeError() {
        _localState.update { it.copy(youTubeError = null) }
    }

    // -- Discord actions --------------------------------------------------

    fun onConnectDiscord() {
        _localState.update { it.copy(showDiscordWebLogin = true) }
    }

    fun onConnectDiscordManual() {
        _localState.update {
            it.copy(
                showDiscordWebLogin = false,
                showDiscordTokenDialog = true,
                discordTokenError = null,
                isDiscordTokenValidating = false,
            )
        }
    }

    fun onDismissDiscordWebLogin() {
        _localState.update { it.copy(showDiscordWebLogin = false) }
    }

    fun onDiscordWebLoginTokenExtracted(token: String) {
        // Shown so a rejected token is reported (see onSpotifyWebLoginCookieExtracted).
        _localState.update { it.copy(showDiscordWebLogin = false, showDiscordTokenDialog = true) }
        onConnectDiscordWithToken(token)
    }

    fun onConnectDiscordWithToken(token: String) {
        if (token.isBlank()) {
            _localState.update { it.copy(discordTokenError = "Token cannot be empty") }
            return
        }
        viewModelScope.launch {
            _localState.update { it.copy(isDiscordTokenValidating = true, discordTokenError = null) }
            val success = connectGuarded { tokenManager.connectDiscordWithToken(token) }
            if (success == true) {
                _localState.update {
                    it.copy(
                        showDiscordTokenDialog = false,
                        discordTokenError = null,
                        isDiscordTokenValidating = false,
                    )
                }
            } else {
                _localState.update {
                    it.copy(
                        discordTokenError = if (success == null) {
                            CONNECT_SAVE_FAILED
                        } else {
                            "Invalid or expired token. Please try again."
                        },
                        isDiscordTokenValidating = false,
                    )
                }
            }
        }
    }

    fun onDismissDiscordTokenDialog() {
        _localState.update {
            it.copy(
                showDiscordTokenDialog = false,
                discordTokenError = null,
                isDiscordTokenValidating = false,
            )
        }
    }

    fun onDisconnectDiscord() {
        viewModelScope.launch {
            discordRpcCoordinator.updateNowPlaying("", "", "", null, 0L, 0L, isPlaying = false)
            tokenManager.clearAuth(AuthService.DISCORD)
        }
    }

    val discordNeedsPresenceConsent: StateFlow<Boolean> = discordRpcCoordinator.needsPresenceConsent

    /** [openUrl] returns whether a browser actually opened; if none did, the button stays so the user can retry. */
    fun onDiscordFinishConnecting(openUrl: (String) -> Boolean) {
        if (openUrl(com.stash.core.data.discord.DiscordRpcConfig.consentUrl())) {
            discordRpcCoordinator.consentHandled()
        }
    }

    // -- Quality --------------------------------------------------------------

    /**
     * Updates the preferred audio quality tier and persists it to DataStore.
     *
     * @param tier The new [QualityTier] to use for future downloads.
     */
    fun onQualityChanged(tier: QualityTier) {
        viewModelScope.launch {
            qualityPreference.setQualityTier(tier)
        }
    }

    /** Persists the user's selected theme mode. Flows into MainActivity via Hilt. */
    fun onThemeChanged(mode: ThemeMode) {
        viewModelScope.launch {
            themePreference.setThemeMode(mode)
        }
    }

    // ── Sleep timer (fork issue ParaliyzedEvo/Stash#26) ─────────────────
    val sleepTimerState = sleepTimerController.state
    fun onSleepTimerMinutes(minutes: Int) = sleepTimerController.startMinutes(minutes)
    fun onSleepTimerEndOfTrack() = sleepTimerController.stopAtEndOfTrack()
    fun onSleepTimerCancel() = sleepTimerController.cancel()

    /** Persists the pure-black (AMOLED) dark preference. */
    fun onAmoledDarkChanged(enabled: Boolean) {
        viewModelScope.launch {
            themePreference.setAmoledDark(enabled)
        }
    }

    /**
     * Settings › Appearance › Album colours: follow the song (the default) or stay neutral. Null until
     * the stored choice arrives, so the screen never shows "Follow the song" to a Neutral user first.
     */
    val albumColours: StateFlow<com.stash.core.model.AlbumColourMode?> = themePreference.albumColours.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        null,
    )

    /** Persists the Album colours choice; the whole app's accent follows within one crossfade. */
    fun onAlbumColoursChanged(mode: com.stash.core.model.AlbumColourMode) {
        viewModelScope.launch { themePreference.setAlbumColours(mode) }
    }

    /**
     * App-wide UI scale (Settings › Appearance › Display size). Seeded with the scale the app is
     * laid out at, read synchronously, so the label doesn't show 1.00x for a frame before the
     * DataStore read lands.
     */
    val uiScale: StateFlow<Float> = themePreference.uiScale.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        UiScale.snap(themePreference.uiScaleNow),
    )

    /**
     * Stores a new UI scale (snapped to the grid by the store). Called when the slider is let go
     * or Reset is tapped, never mid-drag: `MainActivity` lays the whole app out again on a change.
     */
    fun onUiScaleChanged(scale: Float) {
        viewModelScope.launch { themePreference.setUiScale(scale) }
    }

    /**
     * Persists a new download-network mode AND re-schedules the two
     * workers that depend on it ([StashDiscoveryWorker],
     * [TagEnrichmentWorker]) so the updated `Constraints` take effect
     * immediately. WorkManager snapshots constraints at enqueue time —
     * without the re-schedule, the setting would only apply to future
     * installs, not the current one.
     */
    fun onDownloadNetworkModeChanged(mode: DownloadNetworkMode) {
        viewModelScope.launch {
            downloadNetworkPreference.setMode(mode)
            StashDiscoveryWorker.schedulePeriodic(appContext, mode)
            TagEnrichmentWorker.schedulePeriodic(appContext, mode)
        }
    }

    // -- YouTube History actions ----------------------------------------------

    /** Flip the YT-history opt-in. Settings screen shows the first-enable
     *  dialog; by the time this is called, the user has already confirmed. */
    fun onYouTubeHistoryEnabledChanged(enabled: Boolean) {
        viewModelScope.launch {
            youTubeHistoryPreference.setEnabled(enabled)
        }
    }

    /**
     * v0.9.26 — flip the Stash-Mixes opt-out. Persists the pref AND triggers
     * the orchestrator that cancels/re-schedules the five background workers
     * and flips `is_active` on the built-in recipes + playlists. See
     * [com.stash.core.data.repository.MusicRepository.applyStashMixesEnabled].
     */
    fun onStashMixesEnabledChanged(enabled: Boolean) {
        viewModelScope.launch {
            stashMixPreference.setEnabled(enabled)
            runCatching { musicRepository.applyStashMixesEnabled(enabled) }
                .onFailure { e ->
                    android.util.Log.e("SettingsVM", "applyStashMixesEnabled failed: ${e.message}", e)
                }
        }
    }

    /**
     * Hide/show the Qobuz discovery sections on Home (New Releases, Qobuz
     * Playlists, Top Albums + the genre chips). Pref-only — Home's
     * discovery flow gates its own catalog fetches off this.
     */
    fun onQobuzDiscoveryEnabledChanged(enabled: Boolean) {
        viewModelScope.launch { homeDiscoveryPreference.setEnabled(enabled) }
    }

    /** Ambient animated background on Now Playing (Settings > Appearance). */
    fun onAmbientAnimationEnabledChanged(enabled: Boolean) {
        viewModelScope.launch { nowPlayingPreference.setAmbientAnimationEnabled(enabled) }
    }

    /** Settings > Appearance > Cycle album art. */
    fun onCycleAlbumArtChanged(enabled: Boolean) {
        viewModelScope.launch { nowPlayingPreference.setCycleAlbumArt(enabled) }
    }

    /** Settings > Appearance > Title alignment. */
    val titleAlign: StateFlow<com.stash.core.data.prefs.NpTitleAlign> = nowPlayingPreference.titleAlign.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        com.stash.core.data.prefs.NpTitleAlign.DEFAULT,
    )

    fun onTitleAlignChanged(align: com.stash.core.data.prefs.NpTitleAlign) {
        viewModelScope.launch { nowPlayingPreference.setTitleAlign(align) }
    }

    /** Settings > Appearance > Button beside the title. */
    val titleButton: StateFlow<com.stash.core.data.prefs.TitleButton> = nowPlayingPreference.titleButton.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        com.stash.core.data.prefs.TitleButton.SLEEP_TIMER,
    )

    fun onTitleButtonChanged(button: com.stash.core.data.prefs.TitleButton) {
        viewModelScope.launch { nowPlayingPreference.setTitleButton(button) }
    }

    /** Settings > Appearance > Full art blend. */
    val fullArtBlend: StateFlow<com.stash.core.data.prefs.FullArtBlend> = nowPlayingPreference.fullArtBlend.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        com.stash.core.data.prefs.FullArtBlend.DEFAULT,
    )

    fun onFullArtBlendChanged(blend: com.stash.core.data.prefs.FullArtBlend) {
        viewModelScope.launch { nowPlayingPreference.setFullArtBlend(blend) }
    }

    /** Settings > Appearance > Discogs art. */
    val discogsArt: StateFlow<Boolean> = nowPlayingPreference.discogsArt.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        true,
    )

    fun onDiscogsArtChanged(on: Boolean) {
        viewModelScope.launch { nowPlayingPreference.setDiscogsArt(on) }
    }

    /** Settings > Appearance > Full art zoom. */
    val fullArtZoom: StateFlow<Float> = nowPlayingPreference.fullArtZoom.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        com.stash.core.data.prefs.NowPlayingPreference.FULL_ART_ZOOM_DEFAULT,
    )

    fun onFullArtZoomChanged(zoom: Float) {
        viewModelScope.launch { nowPlayingPreference.setFullArtZoom(zoom) }
    }

    /** Settings > Appearance > Cover animation: null is off. */
    val coverTransition: StateFlow<com.stash.core.model.CoverTransition?> = nowPlayingPreference.coverTransition.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        null,
    )

    fun onCoverTransitionChanged(transition: com.stash.core.model.CoverTransition?) {
        viewModelScope.launch { nowPlayingPreference.setCoverTransition(transition) }
    }

    /** Two covers of the listener's own for the animation's preview: the newest in the library that differ. */
    val previewCovers: StateFlow<List<String>> = musicRepository.getRecentlyAdded(limit = 40)
        .map { songs -> songs.mapNotNull { it.shownArt }.distinct().take(2) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Settings > Appearance > Full art pan. */
    val fullArtPan: StateFlow<com.stash.core.data.prefs.FullArtPan> = nowPlayingPreference.fullArtPan.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        com.stash.core.data.prefs.FullArtPan.DEFAULT,
    )

    fun onFullArtPanChanged(pan: com.stash.core.data.prefs.FullArtPan) {
        viewModelScope.launch { nowPlayingPreference.setFullArtPan(pan) }
    }

    /** How the Now Playing ambient moves (Settings > Appearance > Ambient style). */
    fun onAmbientStyleChanged(style: com.stash.core.data.prefs.AmbientStyle) {
        viewModelScope.launch { nowPlayingPreference.setAmbientStyle(style) }
    }

    /** Move a Home section one slot up/down (Settings > Appearance > Home layout: TalkBack's Move up / Move down). */
    fun onHomeSectionMoved(section: com.stash.core.data.prefs.HomeSection, up: Boolean) {
        viewModelScope.launch { homeSectionsPreference.move(section, up) }
    }

    /** A Home section dragged to [to] among the sections with a place of their own (Settings > Appearance > Home layout). */
    fun onHomeSectionDropped(section: com.stash.core.data.prefs.HomeSection, to: Int) {
        viewModelScope.launch { homeSectionsPreference.move(section, to) }
    }

    /** Show/hide a Home section without forgetting its position. */
    fun onHomeSectionHiddenChanged(section: com.stash.core.data.prefs.HomeSection, hide: Boolean) {
        viewModelScope.launch { homeSectionsPreference.setHidden(section, hide) }
    }

    /** Merged Liked Songs card on Home's "Your playlists" rail. */
    fun onShowLikedOnHomeChanged(shown: Boolean) {
        viewModelScope.launch { homeSectionsPreference.setShowLikedOnHome(shown) }
    }

    /** Community's switch (Settings > Appearance > Home layout); the first time on, it moves to the top. */
    fun onCommunityOnChanged(on: Boolean) {
        viewModelScope.launch { homeSectionsPreference.setCommunityOn(on) }
    }

    /**
     * Settings > Appearance > Open Stash on (#428). Its own StateFlow rather than a
     * [uiState] field: see [Values] on why new spokes stay out of that combine.
     */
    val startTab: StateFlow<StartTab> = homeSectionsPreference.startTab.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        StartTab.HOME,
    )

    fun onStartTabChanged(tab: StartTab) {
        viewModelScope.launch { homeSectionsPreference.setStartTab(tab) }
    }

    /** Settings > Appearance > Navigation bar: the bottom bar's tabs in order. */
    val navOrder: StateFlow<List<com.stash.core.data.prefs.NavTab>> = homeSectionsPreference.navOrder

    fun onNavTabMoved(tab: com.stash.core.data.prefs.NavTab, to: Int) {
        homeSectionsPreference.moveNavTab(tab, to)
    }

    fun onNavOrderReset() {
        homeSectionsPreference.resetNavOrder()
    }

    /** Settings > Appearance > Moods & genres in Search: on unless turned off. Its own StateFlow, as [startTab]. */
    val searchBrowseOn: StateFlow<Boolean> = homeSectionsPreference.searchBrowseOn.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        true,
    )

    fun onSearchBrowseChanged(on: Boolean) {
        viewModelScope.launch { homeSectionsPreference.setSearchBrowseOn(on) }
    }

    /** Clear the kill-switch after PROTOCOL_BROKEN. Exposed to the Settings
     *  UI's "Retry YouTube sync" button on the red health badge. */
    fun onRetryYouTubeHistory() {
        viewModelScope.launch {
            youTubeScrobblerState.setDisabledReason(null)
            youTubeScrobblerState.resetConsecutiveFailures()
        }
    }

    // -- Lossless mode toggle ------------------------------------------------

    /**
     * Master switch for the lossless-source pipeline. When true, the
     * download path tries the lossless registry (own Qobuz, then Tidal) before
     * falling back to yt-dlp; when false (default), yt-dlp runs as it
     * always has and the lossless code is dead at runtime.
     */
    fun onLosslessEnabledChanged(enabled: Boolean) {
        viewModelScope.launch {
            losslessPrefs.setEnabled(enabled)
        }
    }

    /** Whether the user picked the lossless quality tier: the default one limits no download's sample rate. */
    val losslessQualityTierPicked: StateFlow<Boolean> =
        losslessPrefs.qualityTierPicked
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /**
     * Persist the user's lossless quality tier. Forward-only: existing
     * downloaded tracks are unchanged. New downloads go out at the
     * selected tier on the next sync.
     */
    fun onLosslessQualityTierChanged(tier: LosslessQualityTier) {
        viewModelScope.launch {
            losslessPrefs.setQualityTier(tier)
        }
    }

    /** What new FLAC downloads are made into once they are here: light FLAC or Opus 192; null to keep them as they come. */
    val smallerDownloads: StateFlow<ShrinkLevel?> =
        losslessPrefs.smallerDownloads
            .map { ShrinkLevel.of(it?.level) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun onSmallerDownloadsChanged(level: ShrinkLevel) {
        viewModelScope.launch {
            losslessPrefs.setSmallerDownloads(level.name)
        }
    }

    /**
     * Download quality: Lossless, AAC 320 or Opus, for every download path. Files already
     * downloaded stay as they are; songs waiting are looked at again under the new mode
     * (LosslessRetryScheduler sweeps on the change).
     */
    fun onDownloadModeChanged(mode: com.stash.core.model.DownloadMode) {
        viewModelScope.launch { losslessPrefs.setDownloadMode(mode) }
    }

    /**
     * v0.9.17: opt-in YouTube fallback for the FLAC-only download path.
     * When false (default), tracks with no lossless match sit in
     * WAITING_FOR_LOSSLESS and the LosslessRetryWorker re-resolves them
     * later. When true, yt-dlp takes over at the user's
     * [QualityTier]; the pref's setter also requeues any deferred rows, and
     * the queue starts for them here: nothing else did, so they sat in "Up next"
     * until "Resume downloads". An automatic start, under its rules: the Sync
     * tab's Wi-Fi only holds, and paused downloads stay paused.
     */
    fun onYoutubeFallbackChanged(value: Boolean) {
        viewModelScope.launch {
            losslessPrefs.setYoutubeFallbackEnabled(value)
            if (value) downloadQueueResumer.resume(com.stash.core.data.sync.ResumeTrigger.AUTO)
        }
    }

    // -- qbdlx (direct-Qobuz lossless, 5th source) ---------------------------

    /**
     * Connect the user's own Qobuz account (bring-your-own-account): logs in,
     * and on success the token is stored with its signing pair so it serves real
     * FLAC. Maps each failure to a message; never surfaces the password.
     */
    fun onConnectQobuz(email: String, password: String) {
        if (email.isBlank() || password.isBlank()) {
            _qobuzConnectError.value = "Enter your Qobuz email and password."
            return
        }
        viewModelScope.launch {
            _qobuzConnecting.value = true
            _qobuzConnectError.value = null
            when (qobuzAccountConnector.connect(email, password)) {
                // Nothing to do: connect() wrote DataStore, so [qobuzConnectedEmail]
                // and the ROUTING row both re-emit off that one write.
                is QobuzLoginResult.Success -> Unit
                QobuzLoginResult.InvalidCredentials ->
                    _qobuzConnectError.value = "Wrong email or password."
                QobuzLoginResult.FreeAccount ->
                    _qobuzConnectError.value = "That account has no lossless subscription — Qobuz only serves FLAC to paid plans."
                QobuzLoginResult.Error ->
                    _qobuzConnectError.value = "Couldn't reach Qobuz. Check your connection and try again."
                QobuzLoginResult.NotSaved -> _qobuzConnectError.value = CONNECT_SAVE_FAILED
            }
            _qobuzConnecting.value = false
        }
    }

    /**
     * Connect with a pasted Qobuz user_auth_token instead of email + password. [onConnected] runs
     * after a successful connect, so the screen can clear the field (the token is not kept anywhere
     * on screen once it is stored). Every failure, whatever its kind, ends as a message: nothing
     * thrown here may reach the crash reporter, and the token is never put in a message or a log.
     */
    fun onConnectQobuzToken(token: String, onConnected: () -> Unit = {}) {
        if (token.isBlank()) {
            _qobuzConnectError.value = "Paste your Qobuz user auth token."
            return
        }
        viewModelScope.launch {
            _qobuzConnecting.value = true
            _qobuzConnectError.value = null
            try {
                when (qobuzAccountConnector.connectWithToken(token)) {
                    is QobuzLoginResult.Success -> onConnected()
                    QobuzLoginResult.InvalidCredentials ->
                        _qobuzConnectError.value = "That token was rejected. It may be expired, from a different app, or have a stray character in it."
                    QobuzLoginResult.FreeAccount ->
                        _qobuzConnectError.value = "That account has no lossless subscription — Qobuz only serves FLAC to paid plans."
                    QobuzLoginResult.Error ->
                        _qobuzConnectError.value = "Couldn't reach Qobuz. Check your connection and try again."
                    QobuzLoginResult.NotSaved -> _qobuzConnectError.value = CONNECT_SAVE_FAILED
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _qobuzConnectError.value = "Couldn't connect that token. Please try again."
            } finally {
                _qobuzConnecting.value = false
            }
        }
    }

    /** Disconnect the connected Qobuz account. */
    fun onDisconnectQobuz() {
        viewModelScope.launch {
            qobuzAccountConnector.disconnect()
            // The email clears itself — disconnect() removes the DataStore key.
            _qobuzConnectError.value = null
        }
    }

    /**
     * Settings › Lossless sources › Check again. Waits for the real routing rows (the list is empty
     * until its first emission), probes only the rows that are set up, and drops the answer if the
     * rows changed while it ran: it would describe a list that is gone.
     */
    fun onCheckSources() {
        if (_probing.value) return
        _probing.value = true
        viewModelScope.launch {
            try {
                val rows = losslessRouting.first { it.isNotEmpty() }
                _probe.value = rows.filter { it.state != RoutingState.NOT_CONFIGURED }
                    .associate { it.id to ProbeState.Checking }
                val result = try {
                    sourceProbe.probeAll(rows)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    rows.filter { it.state != RoutingState.NOT_CONFIGURED }
                        .associate { it.id to ProbeState.NotAnswering }
                }
                _probe.value = if (losslessRouting.value == rows) result else emptyMap()
            } finally {
                _probing.value = false
            }
        }
    }

    // -- Streaming quality (per-network tiers + Data saver) ------------------

    /** Persist the lossless tier requested when streaming on Wi-Fi. */
    fun onStreamingWifiTierChanged(tier: LosslessQualityTier) =
        viewModelScope.launch { streamingQualityPrefs.setWifiTier(tier) }

    /** Persist the lossless tier requested when streaming on cellular. */
    fun onStreamingCellularTierChanged(tier: LosslessQualityTier) =
        viewModelScope.launch { streamingQualityPrefs.setCellularTier(tier) }

    /** Persist the master Save-Data streaming override. */
    fun onStreamingSaveDataChanged(value: Boolean) =
        viewModelScope.launch { streamingQualityPrefs.setSaveData(value) }

    /** "Prefer Tidal AAC while streaming": Tidal's AAC ahead of Qobuz to save data. Default off. */
    val preferTidalAacStreaming: StateFlow<Boolean> =
        streamingQualityPrefs.preferTidalAac
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Persist "Prefer Tidal AAC while streaming". */
    fun onPreferTidalAacStreamingChanged(value: Boolean) =
        viewModelScope.launch { streamingQualityPrefs.setPreferTidalAac(value) }

    /** "Play my cloud copies first" (#679). */
    val preferCloudCopies: StateFlow<Boolean> =
        streamingQualityPrefs.preferCloudCopies
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun onPreferCloudCopiesChanged(value: Boolean) =
        viewModelScope.launch { streamingQualityPrefs.setPreferCloudCopies(value) }

    // -- Library & Likes (v0.9.13) ------------------------------------------


    /** Whether tapping the heart adds to the local Stash Liked Songs playlist. */
    fun onHeartDefaultStashChanged(value: Boolean) {
        viewModelScope.launch { likePreferences.setHeartDefaultStash(value) }
    }

    /** Whether tapping the heart pushes to Spotify Liked Songs. */
    fun onHeartDefaultSpotifyChanged(value: Boolean) {
        viewModelScope.launch { likePreferences.setHeartDefaultSpotify(value) }
    }

    /** Whether tapping the heart pushes to YT Music Liked Music. */
    fun onHeartDefaultYtMusicChanged(value: Boolean) {
        viewModelScope.launch { likePreferences.setHeartDefaultYtMusic(value) }
    }

    /**
     * v0.9.52 like-mirroring. Enabling a mirror requires the explicit
     * "I understand" ack — the pref is only written on confirm (see
     * [onMirrorWarningConfirmed]); disabling is immediate, no dialog.
     */
    fun onMirrorToggleRequested(destination: Destination, enable: Boolean) {
        // Last.fm loves go through Last.fm's official API: none of the
        // unofficial-endpoint risk the warning is about, so no ack.
        if (!enable || destination == Destination.LAST_FM) {
            viewModelScope.launch { setMirrorPref(destination, enable) }
            return
        }
        _localState.update { it.copy(pendingMirrorWarning = destination) }
    }

    fun onMirrorWarningConfirmed() {
        val destination = _localState.value.pendingMirrorWarning ?: return
        _localState.update { it.copy(pendingMirrorWarning = null) }
        viewModelScope.launch { setMirrorPref(destination, true) }
    }

    fun onMirrorWarningDismissed() {
        _localState.update { it.copy(pendingMirrorWarning = null) }
    }

    private suspend fun setMirrorPref(destination: Destination, value: Boolean) {
        when (destination) {
            Destination.SPOTIFY -> likePreferences.setMirrorLikesSpotify(value)
            Destination.YT_MUSIC -> likePreferences.setMirrorLikesYtMusic(value)
            Destination.LAST_FM -> likePreferences.setMirrorLikesLastFm(value)
            Destination.STASH -> Unit // local likes are always on; not a mirror target
        }
    }

    // -- Internal state -------------------------------------------------------

    /**
     * Local (non-persisted) state that is combined with reactive flows from
     * [TokenManager], [MusicRepository], and [QualityPreference] to produce
     * [SettingsUiState].
     */
    private data class LocalState(
        val showSpotifyWebLogin: Boolean = false,
        val showYouTubeWebLogin: Boolean = false,
        val showYouTubeCookieDialog: Boolean = false,
        val showSpotifyCookieDialog: Boolean = false,
        val spotifyCookieError: String? = null,
        val isSpotifyCookieValidating: Boolean = false,
        val youTubeCookieError: String? = null,
        val isYouTubeCookieValidating: Boolean = false,
        val youTubeError: String? = null,
        val showDiscordWebLogin: Boolean = false,
        val showDiscordTokenDialog: Boolean = false,
        val discordTokenError: String? = null,
        val isDiscordTokenValidating: Boolean = false,
        /**
         * Transient Last.fm auth state used to override the session-flow-
         * derived default. Non-null while we're mid-flow (AwaitingAuth
         * after fetching a token) or showing an error. Cleared when the
         * flow completes or the user dismisses the error.
         */
        val lastFmAuthOverride: LastFmAuthState? = null,
        /** True while a manual scrobble-drain is in-flight. */
        val isScrobbleDraining: Boolean = false,
        /**
         * Result of the most recent manual drain. Consumed by the UI
         * (snackbar) and then cleared via [onClearScrobbleDrainResult].
         */
        val lastScrobbleDrainResult: LastFmScrobbler.DrainResult? = null,
        /** Current status of the database backup operation. */
        val databaseBackupState: DatabaseBackupState = DatabaseBackupState.Idle,
        /** Whether the import confirmation dialog is showing. */
        val showImportConfirmation: Boolean = false,
        /** The URI of the database file chosen for import, while waiting for confirmation. */
        val pendingImportUri: Uri? = null,
        /**
         * Last-known liveness of `cacheDir/crashes/`. Refreshed by
         * [refreshDiagnostics] on Settings entry and again after the user
         * taps share. Used by the Settings UI to enable/disable the
         * "Share latest crash report" button + render its subtitle.
         */
        val hasCrashReport: Boolean = false,
        /**
         * v0.9.52: non-null while the like-mirroring "I understand" warning
         * dialog is showing for that destination. The pref is only written
         * on confirm, so dismissing leaves mirroring off.
         */
        val pendingMirrorWarning: Destination? = null,
    )

    // -- Diagnostics ----------------------------------------------------------

    /**
     * Re-list crash files and update [hasCrashReport]. Called on init and
     * after share to keep the button's enabled state in sync with disk.
     */
    fun refreshDiagnostics() {
        val present = crashFileStore.latestCrashFile() != null
        _localState.update { it.copy(hasCrashReport = present) }
    }

    /**
     * Returns the newest crash file paired with a content:// URI suitable
     * for an ACTION_SEND share Intent — or null if no file exists. The
     * screen wraps the result in the actual Intent and calls
     * `Context.startActivity`. Refreshes [hasCrashReport] as a side effect
     * so a missing file flips the button's state immediately.
     */
    fun latestCrashShareTarget(): CrashShareTarget? {
        val file = crashFileStore.latestCrashFile()
        if (file == null) {
            _localState.update { it.copy(hasCrashReport = false) }
            return null
        }
        return CrashShareTarget(
            file = file,
            contentUri = crashFileStore.shareUriFor(file),
        )
    }

    /** Bundle returned by [latestCrashShareTarget]; the screen builds the Intent. */
    data class CrashShareTarget(
        val file: java.io.File,
        val contentUri: android.net.Uri,
    )
}

/**
 * Sequential typed reader over the untyped `Array<Any?>` that Kotlin's vararg
 * `combine` hands back.
 *
 * ## Why this exists
 *
 * `SettingsUiState` is assembled from one combine of every settings flow. Kotlin's `combine` is only typed up
 * to five, so beyond that the lambda receives `Array<Any?>` and the values were read
 * positionally: `values[27] as Boolean`, `values[28] as Boolean`, and so on.
 *
 * That made the flow list and the read list two parallel lists kept in sync by hand.
 * Insert a source in the middle and every later index silently shifts — the cast
 * still succeeds, the type still checks, and the UI quietly renders the wrong
 * value. No test catches it, because every field still holds a valid value of the
 * right type. It had already bent three separate changes around itself: two dead
 * preferences survive cleanup because deleting them is unsafe, and ListenBrainz was
 * exposed as standalone StateFlows specifically to avoid touching this.
 *
 * Reading sequentially removes the renumbering entirely — adding a flow means adding
 * one `next()` in the matching position, with no indices to update. [requireExhausted]
 * then turns the remaining mistake (a flow added or removed without a matching read)
 * into an immediate, named failure instead of silently shifted data.
 *
 * **What this does not fix:** reordering two same-typed flows is still silent. The
 * real remedy for that is structural — this is a hub-and-spoke Settings UI, so each
 * spoke should observe its own small typed state rather than every screen sharing one
 * many-source object. That is a larger change and deliberately not attempted here.
 */
private class Values(private val raw: Array<Any?>) {
    private var cursor = 0

    @Suppress("UNCHECKED_CAST")
    fun <T> next(): T = raw[cursor++] as T

    /** Fails loudly if the flow list and the read list have drifted apart. */
    fun requireExhausted() {
        check(cursor == raw.size) {
            "SettingsViewModel.uiState read $cursor of ${raw.size} combined flows — " +
                "a flow was added or removed without a matching next() call."
        }
    }
}
