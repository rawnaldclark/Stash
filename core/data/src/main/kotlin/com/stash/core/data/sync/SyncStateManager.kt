package com.stash.core.data.sync

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

data class AuthExpiryState(
    val spotifyExpired: Boolean,
    val youtubeExpired: Boolean,
) {
    val anyExpired: Boolean get() = spotifyExpired || youtubeExpired

    /**
     * This state with the named sources no longer flagged; the others keep
     * their flag. Used when a source is signed into again (or disconnected),
     * which settles its expiry without waiting for the next sync's probe.
     */
    fun cleared(spotify: Boolean = false, youtube: Boolean = false): AuthExpiryState =
        AuthExpiryState(
            spotifyExpired = spotifyExpired && !spotify,
            youtubeExpired = youtubeExpired && !youtube,
        )
}

/**
 * Centralized, in-memory manager for the current sync phase. Only [authExpiry] outlives the process.
 *
 * All sync workers and UI components observe [phase] to render progress.
 * Only sync infrastructure should call the mutation methods.
 *
 * Progress weight distribution across phases:
 * - Authenticating   :  5%
 * - FetchingPlaylists: 15%
 * - Diffing          :  5%
 * - VerifyingLibrary :  5%
 * - Downloading      : 65%  (interpolated per-track)
 * - Finalizing       :  5%
 */
@Singleton
class SyncStateManager(
    /** Where [authExpiry] is kept. Null only in tests that don't need it. */
    private val expiryPrefs: SharedPreferences? = null,
) {
    @Inject constructor(@ApplicationContext context: Context) :
        this(context.getSharedPreferences(EXPIRY_PREFS, Context.MODE_PRIVATE))

    private val _phase = MutableStateFlow<SyncPhase>(SyncPhase.Idle)

    /** Observable stream of the current [SyncPhase]. */
    val phase: StateFlow<SyncPhase> = _phase.asStateFlow()

    /** True when any phase other than [SyncPhase.Idle] is active. */
    val isSyncing: Boolean
        get() = _phase.value !is SyncPhase.Idle &&
            _phase.value !is SyncPhase.Completed &&
            _phase.value !is SyncPhase.Error

    /** Lazy: this object is built at app start, and the first read of the file waits for the disk. */
    private val _authExpiry by lazy {
        MutableStateFlow(
            AuthExpiryState(
                spotifyExpired = expiryPrefs?.getBoolean(KEY_SPOTIFY, false) ?: false,
                youtubeExpired = expiryPrefs?.getBoolean(KEY_YOUTUBE, false) ?: false,
            ),
        )
    }

    /**
     * Per-source auth expiry state. The Sync tab's AuthExpiredBanner
     * (composable) subscribes to this flow to show a "Re-authenticate"
     * CTA when either Spotify or YouTube returns expired credentials.
     * Updated by PlaylistFetchWorker at the head of each sync after
     * running the AuthHealthProbe pair.
     *
     * Kept until the next sync's probe or a new sign-in, over a restart too: the daily sync finds a dead
     * sign-in while nobody is looking, and with its process gone the app said nothing about it.
     */
    val authExpiry: StateFlow<AuthExpiryState> by lazy { _authExpiry.asStateFlow() }

    /** Probed at sync start by PlaylistFetchWorker. */
    fun onAuthExpiryProbed(state: AuthExpiryState) = setAuthExpiry { state }

    /**
     * A fresh sign-in (or a disconnect) of a source settles its expired flag
     * at once. The probe only runs at the head of a sync, so without this the
     * Sync tab kept asking to re-authenticate, and Accounts kept offering
     * Reconnect, for a session the user had just renewed, until the next sync.
     */
    fun clearAuthExpiry(spotify: Boolean = false, youtube: Boolean = false) =
        setAuthExpiry { it.cleared(spotify = spotify, youtube = youtube) }

    /** Synchronized: what is kept must be the last change, also when a sign-in lands during a sync's probe. */
    @Synchronized
    private fun setAuthExpiry(change: (AuthExpiryState) -> AuthExpiryState) {
        val state = change(_authExpiry.value)
        _authExpiry.value = state
        expiryPrefs?.edit()
            ?.putBoolean(KEY_SPOTIFY, state.spotifyExpired)
            ?.putBoolean(KEY_YOUTUBE, state.youtubeExpired)
            ?.apply()
    }

    /** Transition to [SyncPhase.WaitingForNetwork]: a "Sync now" queued until a network returns. */
    fun onWaitingForNetwork() {
        _phase.value = SyncPhase.WaitingForNetwork
    }

    /** Transition to [SyncPhase.ContinuingShortly]: the system stopped the download step and reruns it. */
    fun onContinuingShortly() {
        _phase.value = SyncPhase.ContinuingShortly
    }

    /** Transition to [SyncPhase.Authenticating]. */
    fun onAuthenticating() {
        _phase.value = SyncPhase.Authenticating
    }

    /**
     * Transition to (or update the live counter within) [SyncPhase.FetchingPlaylists].
     * Safe to call repeatedly with an increasing [playlistsFetched] as the
     * fetch worker processes each playlist/mix, so the UI shows a running
     * count instead of an apparently-frozen bar during a long fetch.
     */
    fun onFetchingPlaylists(playlistsFetched: Int = 0) {
        _phase.value = SyncPhase.FetchingPlaylists(playlistsFetched)
    }

    /**
     * Transition to (or update progress within) [SyncPhase.Diffing]. Unlike
     * fetch, the diff worker knows its total playlist count upfront, so this
     * reports a real fraction, not just a live count.
     */
    fun onDiffing(playlistsDiffed: Int = 0, totalPlaylists: Int = 0) {
        _phase.value = SyncPhase.Diffing(playlistsDiffed, totalPlaylists)
    }

    /** Default mirrors LibraryReconciliationUseCase.TOTAL_STEPS (sweep, reset,
     *  resume-stale, disk-check, requeue = 5 steps). Kept as a literal rather
     *  than importing across the sync/library boundary — update this if
     *  TOTAL_STEPS changes. */
    fun onVerifyingLibrary(step: Int = 0, total: Int = 5) {
        _phase.value = SyncPhase.VerifyingLibrary(step, total)
    }

    /**
     * Transition to or update [SyncPhase.Downloading].
     *
     * @param downloaded Tracks downloaded so far.
     * @param total      Total tracks to download.
     */
    fun onDownloading(downloaded: Int, total: Int, deferred: Int = 0) {
        _phase.value = SyncPhase.Downloading(
            downloaded = downloaded,
            total = total,
            deferred = deferred,
        )
    }

    /** Transition to [SyncPhase.Finalizing]. */
    fun onFinalizing() {
        _phase.value = SyncPhase.Finalizing
    }

    /** Mark sync as successfully completed. */
    fun onCompleted() {
        _phase.value = SyncPhase.Completed
    }

    /**
     * Mark sync as failed.
     *
     * @param message Human-readable error description.
     * @param cause   Optional underlying throwable.
     */
    fun onError(message: String, cause: Throwable? = null) {
        _phase.value = SyncPhase.Error(message = message, cause = cause)
    }

    /** Reset back to [SyncPhase.Idle]. */
    fun reset() {
        _phase.value = SyncPhase.Idle
    }

    private companion object {
        const val EXPIRY_PREFS = "auth_expiry"
        const val KEY_SPOTIFY = "spotify"
        const val KEY_YOUTUBE = "youtube"
    }
}
