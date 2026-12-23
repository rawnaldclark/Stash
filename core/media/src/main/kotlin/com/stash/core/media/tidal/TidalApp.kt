package com.stash.core.media.tidal

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.media3.common.MediaItem
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.prefs.TidalAppPreference
import com.stash.core.media.EXTRA_OTHER_VERSION
import com.stash.core.media.cast.BrowserSongs
import com.stash.core.media.cast.CastMedia
import com.stash.core.media.diagnostics.PlaybackDiagnosticsLog
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.media.streaming.STASH_RESOLVE_SCHEME
import com.stash.core.model.MusicSource
import com.stash.data.download.lossless.TrackQuery
import com.stash.data.download.lossless.forLibrarySource
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn

/** How far playing through the phone's Tidal app is set up. */
data class TidalAppSetup(
    val installed: Boolean = false,
    /** Stash has notification access, which lets it control the Tidal app's player. */
    val access: Boolean = false,
    /** The user wants it ([TidalAppPreference]). */
    val enabled: Boolean = false,
) {
    val ready: Boolean get() = installed && access && enabled
}

/**
 * Playing this phone's streams in its own Tidal app, with the user's own Tidal account: whether that is set up, and which songs
 * go there. Songs that are files on the phone, or in the user's cloud, play in Stash as ever; so does one Tidal hasn't got.
 */
@Singleton
class TidalApp @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preference: TidalAppPreference,
    private val streaming: StreamingPreference,
    private val connectivity: ConnectivityMonitor,
    private val diagnostics: PlaybackDiagnosticsLog,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val access = ComponentName(context, TidalAccessService::class.java)
    private val phone = MutableStateFlow(look())

    val setup: StateFlow<TidalAppSetup> = combine(phone, preference.enabled) { phone, enabled -> phone.copy(enabled = enabled) }
        .stateIn(scope, SharingStarted.Eagerly, phone.value)

    private val _playing = MutableStateFlow(false)

    /** The song playing now plays in the Tidal app. */
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _stopped = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Tidal stopped in the middle of a song, as it does when the account starts playing on another device. */
    val stopped: SharedFlow<Unit> = _stopped.asSharedFlow()

    /** Songs Tidal didn't play, by media id, and until when the phone plays them without asking Tidal again. */
    private val missing = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var failuresInARow = 0
    @Volatile private var restUntilMs = 0L

    suspend fun setEnabled(enabled: Boolean) = preference.setEnabled(enabled)

    /** Looks again: the user may be back from installing Tidal, or from the notification access screen. */
    fun refresh() {
        phone.value = look()
    }

    /** The system screen where the user lets Stash control the Tidal app: straight at Stash's row where Android can. */
    fun accessScreen(): android.content.Intent {
        switchOn() // first: Android's screen shows no service that is off, and the one for Stash alone closes at once
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.content.Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, access.flattenToString())
        } else {
            android.content.Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        }
    }

    /** [TidalAccessService] is off in the manifest, which says why. Once on it stays on: a second call changes nothing. */
    private fun switchOn() {
        runCatching {
            context.packageManager
                .setComponentEnabledSetting(access, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        }.onFailure { Log.w("TidalApp", "Android didn't switch the access service on: $it") }
    }

    private fun look(): TidalAppSetup {
        val allowed = offered(context) && hasAccess()
        if (allowed) switchOn() // given to a build that had the service on from the start: it goes on working
        return TidalAppSetup(
            installed = runCatching { context.packageManager.getPackageInfo(PACKAGE, 0) }.isSuccess,
            access = allowed,
        )
    }

    /**
     * Android 8.0 can't be asked about one service yet. There the setting it keeps the user's answers in says it, by app, and
     * Stash has one such service. Later versions write that setting down only some time after the answer, so they are asked.
     */
    private fun hasAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            context.getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(access) == true
        } else {
            context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
        }

    /** Whether [item] goes to the Tidal app: set up, a song that would stream, and not one Tidal failed to play lately. */
    internal fun wants(item: MediaItem?): Boolean {
        if (item == null || !setup.value.ready) return false
        val uri = item.localConfiguration?.uri ?: return false
        val scheme = uri.scheme?.lowercase()
        if (scheme != STASH_RESOLVE_SCHEME && scheme != "http" && scheme != "https") return false
        if (item.mediaMetadata.extras?.getString(EXTRA_OTHER_VERSION) != null) return false // a version the user chose by hand
        val song = BrowserSongs.trackOf(item)
        if (song.source == MusicSource.CLOUD || song.source == MusicSource.SOUNDCLOUD || song.soundCloudId != null) return false
        if (song.title.isBlank() || song.artist.isBlank()) return false
        return !resting(item.mediaId)
    }

    /** The same, before there is an item: a stream the phone needn't look up, since the Tidal app will play it. */
    internal fun wantsStream(mediaId: String, source: MusicSource, soundCloudId: String?): Boolean =
        setup.value.ready && source != MusicSource.CLOUD && source != MusicSource.SOUNDCLOUD && soundCloudId == null && !resting(mediaId)

    private fun resting(mediaId: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        return now < restUntilMs || now < (missing[mediaId] ?: 0L)
    }

    /** Streaming is allowed now: not in Offline, online, and not on mobile data the user keeps Stash off. */
    internal suspend fun mayStream(): Boolean =
        streaming.current() && connectivity.isConnected() && (!connectivity.isCellular() || streaming.streamOnCellular.first())

    internal fun mediaFor(item: MediaItem, contentId: String): CastMedia? {
        if (!wants(item)) return null
        val song = BrowserSongs.trackOf(item)
        // As every other source is asked: an upload's "Artist - Song (Official Video)" by the song's own words.
        val query = TrackQuery(
            artist = song.artist,
            title = song.title,
            album = song.album.takeIf { it.isNotBlank() },
            durationMs = song.durationMs.takeIf { it > 0 },
        ).forLibrarySource(song.source, song.musicVideoType, hasVideoId = !song.youtubeId.isNullOrBlank())
        return CastMedia(
            contentId = contentId,
            url = "",
            contentType = "",
            title = query.title,
            artist = query.artist,
            album = song.album.takeIf { it.isNotBlank() },
            artworkUrl = null,
            durationMs = song.durationMs,
            lengthIsTheSongs = query.durationReliable,
        )
    }

    private var lastRemote: TidalAppRemote? = null

    internal fun remote(scope: CoroutineScope): TidalAppRemote {
        lastRemote?.close() // one that still watched for a late start
        return newRemote(scope).also { lastRemote = it }
    }

    private fun newRemote(scope: CoroutineScope): TidalAppRemote = TidalAppRemote(
        session = AndroidTidalSession(context, access),
        scope = scope,
        matches = { asked, playing -> TidalMatch.isSong(asked.title.orEmpty(), asked.artist.orEmpty(), asked.durationMs, playing, asked.lengthIsTheSongs) },
        clock = SystemClock::elapsedRealtime,
        onAsked = ::noteAsked,
        onStopped = {
            diagnostics.recordCast("Tidal app: stopped by itself")
            _stopped.tryEmit(Unit)
        },
    )

    private fun noteAsked(media: CastMedia, outcome: TidalAppRemote.Outcome) {
        if (outcome == TidalAppRemote.Outcome.PLAYING) {
            failuresInARow = 0
            return
        }
        diagnostics.recordCast("Tidal app: $outcome")
        val now = SystemClock.elapsedRealtime()
        // "PlayingId#3" → the media id the load was for.
        missing[media.contentId.substringBeforeLast('#')] = now + MISSING_FOR_MS
        // Not one song but Tidal itself (signed out, offline, paused by the account playing elsewhere): leave it a while.
        if (outcome != TidalAppRemote.Outcome.OTHER_SONG && ++failuresInARow >= GIVE_UP_AFTER) {
            Log.w("TidalApp", "$failuresInARow songs in a row didn't start: Stash plays by itself for a while")
            failuresInARow = 0
            restUntilMs = now + REST_MS
        }
    }

    internal fun notePlaying(on: Boolean) {
        _playing.value = on
    }

    companion object {
        internal const val PACKAGE = "com.aspiro.tidal"
        private const val MISSING_FOR_MS = 6 * 60 * 60_000L
        private const val GIVE_UP_AFTER = 3
        private const val REST_MS = 10 * 60_000L

        /** Whether this build has [TidalAccessService] at all. A release can leave it out (app/src/release/AndroidManifest.xml). */
        fun offered(context: Context): Boolean = runCatching {
            context.packageManager
                .getServiceInfo(ComponentName(context, TidalAccessService::class.java), PackageManager.MATCH_DISABLED_COMPONENTS)
        }.isSuccess
    }
}
