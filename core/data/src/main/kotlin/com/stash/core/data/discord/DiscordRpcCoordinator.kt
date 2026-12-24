package com.stash.core.data.discord

import android.util.Log
import com.stash.core.auth.TokenManager
import com.stash.core.auth.model.AuthService
import com.stash.core.auth.model.AuthState
import com.stash.core.data.prefs.DiscordStatusOptions
import com.stash.core.data.prefs.DiscordStatusPreference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "DiscordRpc"

/**
 * Owns the single [DiscordRpcClient] for the connected account. Mirrors
 * [com.stash.core.data.lastfm.LastFmScrobbler]'s shape: a singleton that
 * observes session state and exposes one call for playback to invoke,
 * no-op when Discord isn't connected. Must be called once from
 * Application.onCreate, same as LastFmScrobbler.start().
 */
@Singleton
class DiscordRpcCoordinator @Inject constructor(
    private val tokenManager: TokenManager,
    private val statusPreference: DiscordStatusPreference,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var client: DiscordRpcClient? = null

    /** The song playing, or null while nothing is (paused, stopped). */
    @Volatile private var nowPlaying: DiscordNowPlaying? = null
    @Volatile private var options = DiscordStatusOptions()

    /** Overridable so tests can answer Discord's endpoints without the network. */
    internal var http: OkHttpClient = OkHttpClient()

    private val _needsPresenceConsent = MutableStateFlow(false)
    val needsPresenceConsent: StateFlow<Boolean> = _needsPresenceConsent.asStateFlow()

    fun consentHandled() {
        _needsPresenceConsent.value = false
    }

    fun start() {
        scope.launch {
            // A changed option shows on the song already playing, not only from the next one.
            statusPreference.options.collect {
                options = it
                if (nowPlaying != null) show()
            }
        }
        scope.launch {
            tokenManager.discordAuthState.collect { state ->
                Log.d(TAG, "discordAuthState -> ${state::class.simpleName}")
                when (state) {
                    is AuthState.Connected -> {
                        if (client == null) {
                            val token = tokenManager.getDiscordUserToken()
                            if (token == null) {
                                Log.w(TAG, "discordAuthState is Connected but getDiscordUserToken() returned null — token store/authState mismatch")
                                return@collect
                            }
                            Log.i(TAG, "Building DiscordRpcClient (token length=${token.length})")
                            client = DiscordRpcClient(
                                userToken = token,
                                onUnauthorized = {
                                    Log.w(TAG, "Discord token rejected as unauthorized — clearing auth")
                                    scope.launch { tokenManager.clearAuth(AuthService.DISCORD) }
                                },
                                onNeedsConsent = {
                                    Log.w(TAG, "Presence needs one-time browser consent")
                                    _needsPresenceConsent.value = true
                                },
                                http = http,
                            ).also {
                                // Right after linking, "Finish connecting" shows while the user is still on
                                // Accounts instead of after the first song. ponytail: also runs at app start
                                // (one OAuth exchange per process, which the first song would do anyway);
                                // gate on a link signal from Settings if that ever matters.
                                it.connect()
                            }
                        }
                    }
                    else -> {
                        if (client != null) Log.i(TAG, "Discord disconnected — clearing presence")
                        client?.close()
                        client = null
                    }
                }
            }
        }
    }

    /**
    * Called on every track transition / play-pause / seek. No-op if not
    * connected. [isPlaying] false clears presence rather than showing a stale
    * "Listening to X" while paused.
    *
    * [album] may be blank (not every source populates it) — falls back to
    * omitting the third line rather than showing an empty one. [durationMs]
    * may be 0/unset right at a track transition before the player has fully
    * prepared the item — timestamps (and therefore the seekbar) are skipped
    * entirely in that case rather than showing a bogus/zero-length bar; the
    * very next update once duration resolves will add them.
    */
    fun updateNowPlaying(
        title: String,
        artist: String,
        album: String,
        albumArtUrl: String?,
        positionMs: Long,
        durationMs: Long,
        isPlaying: Boolean,
    ) {
        nowPlaying = if (title.isBlank() || !isPlaying) {
            null
        } else {
            val now = System.currentTimeMillis()
            DiscordNowPlaying(
                title = title,
                artist = artist,
                album = album,
                albumArtUrl = albumArtUrl,
                timestamps = if (durationMs > 0) {
                    DiscordActivity.Timestamps(start = now - positionMs, end = now + (durationMs - positionMs))
                } else {
                    null
                },
            )
        }
        show()
    }

    /**
     * Sends what plays now, worded by the options as they are now. Playback and a changed option both end up here, on
     * different threads: one at a time, so whichever comes last sends the newest of both.
     */
    @Synchronized
    private fun show() {
        val active = client
        val song = nowPlaying
        when {
            active == null -> Log.d(TAG, "Presence update ignored — no active Discord client (not connected)")
            song == null -> {
                Log.d(TAG, "Clearing presence (title blank or paused)")
                active.requestActivity(null)
            }
            else -> {
                Log.d(TAG, "Requesting activity: '${song.title}' by '${song.artist}'")
                active.requestActivity(song.toActivity(options))
            }
        }
    }
}
