package com.stash.core.media.service

import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import androidx.media3.common.MediaMetadata
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.CrossfadePreference
import com.stash.core.data.social.LikeCoordinator
import com.stash.core.media.R
import com.stash.core.media.equalizer.EqController
import com.stash.core.media.toPlayerRepeatMode
import com.stash.core.media.mediaToWallMs
import com.stash.core.media.wallToMediaMs
import com.stash.core.media.equalizer.LoudnessController
import com.stash.core.media.equalizer.StashRenderersFactory
import com.stash.core.media.equalizer.computeGain
import com.stash.core.media.PlaybackResumer
import com.stash.core.media.radio.BroadcastSessionPlayer
import com.stash.core.media.radio.isBroadcast
import com.stash.core.media.ResumePlayGate
import com.stash.core.media.SleepTimerController
import com.stash.core.media.output.toSourceFormat
import com.stash.core.media.streaming.PrefetchOrchestrator
import com.stash.core.media.streaming.StashMediaSourceFactory
import com.stash.core.media.streaming.StreamingMediaSourceFactory
import com.stash.core.media.streaming.forThisPlayOnly
import com.stash.core.media.streaming.usableFile
import com.stash.core.media.widget.skippedOne
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.guava.future
import javax.inject.Inject
import androidx.core.app.ServiceCompat
import androidx.core.net.toUri
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.common.extensions.pluralize

/**
 * Background playback service that hosts an [ExoPlayer] and exposes a [MediaSession]
 * for media-controller clients (e.g. system notification, Bluetooth, Android Auto).
 *
 * Custom session commands:
 * - [COMMAND_TOGGLE_SHUFFLE] -- toggles shuffle mode on/off
 * - [COMMAND_CYCLE_REPEAT]   -- cycles repeat mode: OFF -> ALL -> ONE -> OFF
 * - [COMMAND_TOGGLE_LIKE]    -- toggles Stash Liked Songs membership for the
 *   currently playing track. Surfaced as a heart icon in the system
 *   notification (expanded view) so the user can like/unlike from the
 *   lockscreen without opening Now Playing.
 */
@AndroidEntryPoint
class StashPlaybackService : MediaLibraryService() {

    @Inject lateinit var eqController: EqController
    @Inject lateinit var loudnessController: LoudnessController
    @Inject lateinit var songVolumes: com.stash.core.media.equalizer.SongVolumes
    @Inject lateinit var hiResOutputController: com.stash.core.media.output.HiResOutputController
    @Inject lateinit var tuningController: com.stash.core.media.tuning.TuningController
    @Inject lateinit var codecPreference: com.stash.core.data.prefs.BluetoothCodecPreference
    @Inject lateinit var codecController: dagger.Lazy<com.stash.core.media.bluetooth.BluetoothCodecController>
    @Inject lateinit var trackDao: TrackDao
    @Inject lateinit var lyricsRepository: com.stash.data.lyrics.LyricsRepository
    @Inject lateinit var songEdits: com.stash.core.data.library.SongEdits
    @Inject lateinit var songTunings: com.stash.core.data.audio.SongTunings
    @Inject lateinit var streamingPreference: com.stash.core.data.prefs.StreamingPreference
    @Inject lateinit var connectivity: com.stash.core.media.streaming.ConnectivityMonitor

    /**
     * Download mode just switched on (review on #731): a stream already open keeps reading on the connection it has, and
     * the next song may already be buffered from the network. So a playing stream stops, and a streamed next song is put
     * back in its place, which rebuilds its source: opening it then refuses ([com.stash.core.media.streaming.DownloadModeGate])
     * and the player skips it. A song from a file plays on undisturbed.
     */
    private fun dropStreamsForDownloadMode() {
        // What the Tidal app plays for Stash is a stream as well: that stops, and the phone's own player, with the queue
        // back, is refused the song and goes on to one that is on the phone.
        if (onTidal) return exitCast(resume = true)
        val engine = crossfadeEngine ?: return
        if (engine.isTransitioning()) engine.cancelTransition()
        val p = engine.masterPlayer
        val isStream = { item: androidx.media3.common.MediaItem? ->
            com.stash.core.media.streaming.DownloadModeGate.isNetwork(item?.localConfiguration?.uri)
        }
        if (isStream(p.currentMediaItem)) {
            android.util.Log.i("StashPlayback", "Download mode on: stopping the stream that was playing")
            p.stop()
            return
        }
        val next = p.currentMediaItemIndex + 1
        if (next < p.mediaItemCount) {
            val item = p.getMediaItemAt(next)
            if (isStream(item)) {
                p.removeMediaItem(next)
                p.addMediaItem(next, item)
            }
        }
    }

    /** The Download / Stream only switch as last seen; null until the first read. */
    @Volatile private var streamAllowedCache: Boolean? = null

    /**
     * False in Download mode. Read on the playback thread when a song is opened, so the
     * very first read (a cold-start resume, before [onCreate]'s collector has run) reads
     * the store once rather than guessing.
     */
    private fun streamAllowedNow(): Boolean =
        streamAllowedCache ?: kotlinx.coroutines.runBlocking { streamingPreference.current() }.also { streamAllowedCache = it }
    @Inject lateinit var playlistDao: PlaylistDao
    @Inject lateinit var likeCoordinator: LikeCoordinator
    @Inject lateinit var likeTargetResolver: LikeTargetResolver
    @Inject lateinit var prefetchOrchestrator: PrefetchOrchestrator
    /** Where the playing song is, published at each player event for the next song's look-ahead ([publishPlayingSong]). */
    @Inject lateinit var playingSongClock: com.stash.core.media.streaming.PlayingSongClock
    @Inject lateinit var sleepTimerController: SleepTimerController
    @Inject lateinit var streamingMediaSourceFactory: StreamingMediaSourceFactory
    @Inject lateinit var playbackResumer: PlaybackResumer
    @Inject lateinit var crossfadePreference: CrossfadePreference
    @Inject lateinit var playbackSessionBus: com.stash.core.media.PlaybackSessionBus

    /** Deps for the full-timeline lazy-resolve chain (LazyResolvingDataSource). */
    @Inject lateinit var streamResolver: com.stash.core.media.streaming.StreamSourceRegistry
    @Inject lateinit var streamUrlCache: com.stash.core.media.streaming.StreamUrlCache
    @Inject lateinit var tidalStreamResolver: com.stash.core.media.streaming.TidalStreamResolver


    /**
     * Shared OkHttp client. Used by [StashMediaSourceFactory] to stream
     * JioSaavn-origin items through an
     * [androidx.media3.datasource.okhttp.OkHttpDataSource].
     */
    @Inject lateinit var okHttpClient: okhttp3.OkHttpClient
    /** The add-on client: its media client plays `addon:` streams under the base rules (add-ons plan phase 4 §2.6). */
    @Inject lateinit var addonClient: com.stash.core.addons.HttpAddonClient
    @Inject lateinit var addonStreamRungs: com.stash.core.media.streaming.AddonStreamRungs

    /** Reads a Mornye extension's songs for the player ([com.stash.core.media.streaming.MornyeDataSource]). */
    @Inject lateinit var mornyeDataSources: com.stash.core.media.streaming.MornyeDataSource.Factory
    /** Judges each add-on stream before a sound of it plays; its refusals drop the crossfade spare that holds one. */
    @Inject lateinit var addonStreamCheck: com.stash.core.media.streaming.AddonStreamCheck
    @Inject lateinit var cloudLinkResolver: com.stash.data.cloud.playback.CloudLinkResolver
    @Inject lateinit var cloudCopyFinder: com.stash.core.media.streaming.CloudCopyFinder
    @Inject lateinit var ownFiles: com.stash.core.data.library.OwnFiles
    @Inject @field:com.stash.core.media.streaming.StreamCache
    lateinit var streamCache: androidx.media3.datasource.cache.SimpleCache
    @Inject lateinit var discordRpcCoordinator: com.stash.core.data.discord.DiscordRpcCoordinator

    // Listen Together (spec 2026-09-24 §5): the session engine lives here and drives the master player.
    @Inject lateinit var listenTogetherController: com.stash.core.media.listen.ListenTogetherController
    @Inject lateinit var listenTogetherCatalog: com.stash.core.media.listen.DefaultSessionCatalog
    @Inject lateinit var roomApiClient: com.stash.core.data.listen.RoomApiClient
    @Inject lateinit var roomConnector: com.stash.core.data.listen.OkHttpRoomConnector
    @Inject lateinit var autoplayRadioPreference: com.stash.core.data.prefs.AutoplayRadioPreference
    @Inject lateinit var sharePreference: com.stash.core.data.share.SharePreference
    @Inject lateinit var playbackStateStore: com.stash.core.media.PlaybackStateStore
    // Sessions (a station's public room): the Community key in each hello, a station's newer room, the listening time.
    @Inject lateinit var communityKeyStore: com.stash.core.data.community.CommunityKeyStore
    @Inject lateinit var stationsRepository: com.stash.core.data.community.StationsRepository
    @Inject lateinit var stationHeard: com.stash.core.data.community.StationHeard

    /** Google Cast and DLNA speakers. */
    @Inject lateinit var castDevices: com.stash.core.media.cast.CastDevices

    /** Remote v2 (spec 2026-11-03): a linked browser as a speaker, through the same cast wrapper. */
    @Inject lateinit var browserOutputs: com.stash.core.media.cast.BrowserOutputs
    @Inject lateinit var playbackDiagnosticsLog: com.stash.core.media.diagnostics.PlaybackDiagnosticsLog
    @Inject lateinit var handoffPublisher: com.stash.core.media.handoff.HandoffPublisher
    @Inject lateinit var headphonePreference: com.stash.core.data.prefs.HeadphonePreference
    @Inject lateinit var otherAppSoundPreference: com.stash.core.data.prefs.OtherAppSoundPreference

    /** Resume when headphones reconnect: watches outputs and calls [onHeadphonesConnected]; created in onCreate. */
    private var headphoneConnectionObserver: HeadphoneConnectionObserver? = null

    /**
     * Remembers whether an unplug stopped the music. The window matches the idle stop: past it the
     * service has normally stopped, and a bound controller (Android Auto) keeping it alive longer
     * must not bring the music back long after the unplug.
     */
    private val headphoneResumeGate = HeadphoneResumeGate(resumeWindowMs = IDLE_STOP_TIMEOUT_MS)

    /** The home screen widget (bound in the app module, where the Glance widget lives). */
    @Inject lateinit var widgetSink: com.stash.core.media.widget.NowPlayingWidgetSink

    companion object {
        /**
         * The intent that opens the app on the full player: what a tap on the media notification
         * sends (the session activity) and what the home screen widget's cover and title send. Null
         * when the package has no launcher activity.
         */
        fun openPlayerIntent(context: android.content.Context): Intent? =
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.component
                ?.let { openPlayerIntent(it) }

        /**
         * An explicit intent to the launcher activity with its own action: a copy of the launcher
         * intent would only bring the task forward (it matches the task's root intent, extras and
         * all), and the activity would never hear it was asked for the player. SINGLE_TOP so a
         * running activity gets it in onNewIntent.
         */
        fun openPlayerIntent(launchComponent: android.content.ComponentName): Intent =
            Intent(ACTION_OPEN_PLAYER)
                .setComponent(launchComponent)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)

        /**
         * The action of the intent a tap on the media notification sends: the app opens the full
         * player over whatever screen it shows (MainActivity turns it into its player deep link).
         */
        const val ACTION_OPEN_PLAYER = "com.stash.action.OPEN_PLAYER"

        /** Custom command action for toggling shuffle mode. */
        const val COMMAND_TOGGLE_SHUFFLE = "com.stash.TOGGLE_SHUFFLE"

        /**
         * Handoff (link-sync spec §8.3): sets the master player's shuffle order to [EXTRA_SHUFFLE_ORDER] (timeline indexes in
         * play order), so a queue continued from a browser plays in that browser's order and shuffle-off restores its own.
         * It gets here before a queue edit sent ahead of it (custom commands don't wait for the service's async
         * onAddMediaItems), so an order for more songs than the player holds waits for them ([ShuffleFromPlayingSong.order]).
         */
        const val COMMAND_SET_SHUFFLE_ORDER = "com.stash.SET_SHUFFLE_ORDER"
        const val EXTRA_SHUFFLE_ORDER = "com.stash.extra.SHUFFLE_ORDER"

        /**
         * With [COMMAND_SET_SHUFFLE_ORDER]: true when the order is for the queue the same controller sets next. Sent before
         * it, since setMediaItems waits for this service's async onSetMediaItems and a custom command doesn't
         * ([ShuffleFromPlayingSong.orderNextQueue]).
         */
        const val EXTRA_ORDERS_NEXT_QUEUE = "com.stash.extra.ORDERS_NEXT_QUEUE"

        /**
         * A big queue (the repository's QueueWindow): its timeline is already in play order, shuffle
         * or not, so while [EXTRA_KEEP_TIMELINE_ORDER] is true the master player's shuffle order is put
         * back to the identity after every change ([keepTimelineOrder]). Done here because a shuffle
         * order sent by a controller can arrive before the items it is for: setMediaItems and
         * addMediaItems wait for this service's async onSetMediaItems/onAddMediaItems, custom commands don't.
         */
        const val COMMAND_KEEP_TIMELINE_ORDER = "com.stash.KEEP_TIMELINE_ORDER"
        const val EXTRA_KEEP_TIMELINE_ORDER = "com.stash.extra.KEEP_TIMELINE_ORDER"

        /**
         * "Play next" under shuffle: inserts the MediaItem in [EXTRA_PLAY_NEXT_ITEM] after the current
         * song and the Play next songs already behind it, in the timeline AND in the master's real
         * shuffle order, in one step ([com.stash.core.media.PlayNext.insert]); a controller only sees a
         * masked, unshuffled order right after an edit. The result's extras say where it went
         * ([EXTRA_PLAY_NEXT_INDEX], [EXTRA_PLAY_NEXT_AFTER_ID], [EXTRA_PLAY_NEXT_AFTER_COPY]); an error
         * result means nothing was inserted. This app only: the item's URI is opened with Stash's own
         * file access.
         */
        const val COMMAND_PLAY_NEXT_SHUFFLED = "com.stash.PLAY_NEXT_SHUFFLED"
        const val EXTRA_PLAY_NEXT_ITEM = "com.stash.extra.PLAY_NEXT_ITEM"
        const val EXTRA_PLAY_NEXT_INDEX = "com.stash.extra.PLAY_NEXT_INDEX"
        const val EXTRA_PLAY_NEXT_AFTER_ID = "com.stash.extra.PLAY_NEXT_AFTER_ID"
        const val EXTRA_PLAY_NEXT_AFTER_COPY = "com.stash.extra.PLAY_NEXT_AFTER_COPY"

        /** MediaMetadata extras flag on a song queued with "Play next" (see [com.stash.core.media.PlayNext]). */
        const val EXTRA_PLAY_NEXT = "stash_play_next"

        /** Custom command action for cycling repeat mode. */
        const val COMMAND_CYCLE_REPEAT = "com.stash.CYCLE_REPEAT"

        /** Custom command action for toggling Stash Liked on the current track. */
        const val COMMAND_TOGGLE_LIKE = "com.stash.TOGGLE_LIKE"

        /** Custom command action for cancelling an armed sleep timer. */
        const val COMMAND_STOP_SLEEP_TIMER = "com.stash.STOP_SLEEP_TIMER"

        /** Custom command action for leaving a Listen Together session from the notification. */
        const val COMMAND_LEAVE_SESSION = "com.stash.LEAVE_SESSION"

        /** Turns the lyric line on the car's player on or off. */
        const val COMMAND_TOGGLE_CAR_LYRICS = "com.stash.TOGGLE_CAR_LYRICS"

        /** Extra key for the track ID in MediaMetadata extras. */
        const val EXTRA_TRACK_ID = "stash_track_id"

        /**
         * Extra key for the track's YouTube video id. Carried alongside
         * [EXTRA_TRACK_ID] so the notification heart can resolve a
         * v0.9.30 streaming-engine synthetic id to a real DB row via
         * `TrackDao.findByYoutubeId` (issue #105 fix).
         */
        const val EXTRA_TRACK_YOUTUBE_ID = "stash_track_youtube_id"

        /**
         * Extra key for the track's duration in milliseconds. Without
         * this, `MediaItem.toTrack` rehydrates streaming tracks with
         * `durationMs = 0` (the domain default), and `ensureTrackPersisted`
         * then inserts a Liked-Songs row with duration 0:00 (issue #105
         * follow-up: Liked Songs detail showed 0:00 for stream-only tracks).
         */
        const val EXTRA_TRACK_DURATION_MS = "stash_track_duration_ms"

        /**
         * Extra key for the track's `isStreamable` flag. Carried alongside
         * [EXTRA_TRACK_ID] so the auto-advance listener can decide whether
         * to silent-skip a track that the queue would play but the user
         * can't reach (stream-only + offline). v0.9.37.
         */
        const val EXTRA_TRACK_IS_STREAMABLE = "stash_track_is_streamable"

        // ── Streaming-format extras ───────────────────────────────────
        // Written into MediaMetadata.extras when a streaming-only track
        // gets its URL resolved (PlayerRepositoryImpl.buildMediaItemForTrack).
        // Read back by MediaItem.toTrack so the Now Playing screen can
        // show the actual codec/bit-depth/sample-rate Qobuz is serving
        // instead of the stale Room defaults (`fileFormat = "opus"`).
        /** Lowercase codec tag from Qobuz, e.g. `"flac"`, `"mp3"`. */
        const val EXTRA_STREAM_CODEC = "stash_stream_codec"
        /** Bits per sample (16, 24); absent for lossy. */
        const val EXTRA_STREAM_BIT_DEPTH = "stash_stream_bit_depth"
        /** Sample rate in Hz (44100, 96000…). */
        const val EXTRA_STREAM_SAMPLE_RATE = "stash_stream_sample_rate"
        /** Stated bitrate in kbps. */
        const val EXTRA_STREAM_BITRATE = "stash_stream_bitrate"
        /**
         * Resolver origin that produced this stream's URL —
         * `"kennyy"` / `"squid"` (Qobuz lossless) or `"youtube"`
         * (yt-dlp / InnerTube extraction, lossy). Read by Now Playing
         * to surface a "via YT" badge so the user knows when playback
         * has dropped from FLAC to YouTube-extracted audio.
         */
        const val EXTRA_STREAM_ORIGIN = "stash_stream_origin"
        /**
         * True when the item's URL is a DASH manifest, not a file. Tidal's manifests are known by
         * their `.mpd` path; an add-on's can sit at any path (`/dash?id=1`), so its item says so
         * (review-882 N4).
         */
        const val EXTRA_STREAM_DASH = "stash_stream_dash"
        /** How loud the stream's service says it is, in LUFS ([com.stash.core.model.StatedLevel]); absent when it doesn't. */
        const val EXTRA_STREAM_LUFS = "stash_stream_lufs"
        /** With [EXTRA_STREAM_LUFS]: the stream's highest peak in dBFS; absent when its service doesn't say. */
        const val EXTRA_STREAM_PEAK = "stash_stream_peak"

        /**
         * The song's length as the stream's source knew it ([com.stash.core.media.streaming.StreamUrl.songMs]),
         * for the add-on stream check's length rule when [EXTRA_TRACK_DURATION_MS] is absent. A stream
         * stamp: it goes with the stream it describes, and it is never the song's length elsewhere.
         */
        const val EXTRA_STREAM_SONG_MS = "stash_stream_song_ms"

        private const val ROOT_ID = "ROOT"
        private const val PLAYLISTS_ID = "PLAYLISTS"
        /** Radios and mixes: the car has no Home, so they get their own tab. */
        private const val MIXES_ID = "MIXES"
        /** Saved albums (item 5, 2026-11-02): listed apart from the playlists, as Library lists them. */
        private const val ALBUMS_ID = "ALBUMS"
        private const val RECENTLY_ADDED_ID = "RECENTLY_ADDED"
        private const val PLAYLIST_PREFIX = "PLAYLIST_"
        private const val SHUFFLE_PLAY_PREFIX = "SHUFFLE_PLAY_"
        /** The car's ONE merged likes entry; its shuffle id is SHUFFLE_PLAY_PREFIX + LIKED_ID. */
        private const val LIKED_ID = "LIKED"

        /**
         * How often the prefetch poll checks playback position against
         * the 60 %-played threshold. 5 s keeps the worst-case prefetch
         * latency below half a poll-interval after crossing the
         * threshold without burning unnecessary CPU on a wakelock-held
         * service. Pulling this lower wastes battery; higher than ~10 s
         * risks crossing the threshold too late on short (<60 s) tracks.
         */
        private const val PREFETCH_POLL_INTERVAL_MS = 5_000L

        /**
         * Crossfade arm-poll cadence. Finer than the prefetch poll so the fade
         * fires within the chosen 1–12 s window before track end; 250 ms keeps
         * worst-case arm jitter to a quarter-second.
         */
        private const val CROSSFADE_POLL_INTERVAL_MS = 250L

        /**
         * Remaining-time threshold at which the spare is primed (once the next
         * track's URL is resolved). Large so cold streams get tens of seconds to
         * buffer before the seam.
         */
        private const val PREPARE_AT_MS = 90_000L

        /** Separate, low-priority channel for the sleep-timer status notification. */
        private const val SLEEP_TIMER_CHANNEL_ID = "stash_sleep_timer"

        /**
         * Notification id for the sleep-timer status notification. Distinct from Media3's
         * media notification and from the sync's progress notification (9001): sharing 9001
         * let each replace the other, and a finished sync cleared a running timer's notice.
         */
        private const val SLEEP_TIMER_NOTIFICATION_ID = 9101

        /** How often the sleep-timer notification's remaining-time text refreshes. */
        private const val SLEEP_TIMER_TICK_MS = 60_000L

        /**
         * How long the player must sit idle (paused / queue ended / errored
         * out) before the service stops itself. Long enough that a podcast
         * pause or a phone call never loses the session; short enough that a
         * forgotten pause doesn't keep the process undying all day — the
         * measured cost of that was ~10 mA around the clock.
         */
        internal const val IDLE_STOP_TIMEOUT_MS = 5 * 60_000L

        /** The session of the computer this phone is the remote for (beside the phone's own). */
        private const val COMPUTER_SESSION_ID = "stash-computer"

        /** The media keys that go to the computer this phone is the remote for. */
        internal fun computerButton(keyCode: Int): Boolean = keyCode in setOf(
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY,
            android.view.KeyEvent.KEYCODE_MEDIA_PAUSE,
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            android.view.KeyEvent.KEYCODE_HEADSETHOOK,
            android.view.KeyEvent.KEYCODE_MEDIA_STOP,
            android.view.KeyEvent.KEYCODE_MEDIA_NEXT,
            android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        )

        /**
         * Idle stop while casting. Stopping the service ends the cast session
         * (the speaker drops back to its idle screen and has to be picked
         * again), so a paused speaker gets longer than the phone does: long
         * enough for a phone call or dinner, not forever. The cost of waiting
         * is the foreground service and the speaker connection; the wake and
         * Wi-Fi locks are already let go while the speaker is paused.
         */
        internal const val CAST_IDLE_STOP_TIMEOUT_MS = 30 * 60_000L
    }

    private var mediaSession: MediaLibrarySession? = null

    /** The home screen widget's feed; created in onCreate once the session exists. */
    private var widgetFeed: com.stash.core.media.widget.NowPlayingWidgetFeed? = null

    /**
     * Set by a widget Next that started this service with nothing loaded: the next playback
     * resumption starts one song on (see onStartCommand and onPlaybackResumption). Main thread only.
     */
    private var resumeSkipPending = false

    // Service-scoped CoroutineScope for the like-state observer + toggle
    // suspending calls. Cancelled in onDestroy so the observer doesn't leak
    // when the service stops.
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var likeObserverJob: Job? = null

    /**
     * Keeps the playing song's item showing what its audio is: a trusted catalog's own title,
     * artist, album and cover while that catalog's match is what is heard, the row's otherwise
     * ([com.stash.core.media.streaming.PlayingAsKeeper]). Here, on the player, so it holds for the
     * notification, the lock screen, the widget, a car and a Bluetooth display, with or without the
     * app's own screen. Nothing is kept while a speaker or a browser plays (the master sits
     * stopped) or in a Listen Together session (the song is the room's, not this queue's).
     */
    private val playingAsKeeper = com.stash.core.media.streaming.PlayingAsKeeper(
        scope = serviceScope,
        master = { crossfadeEngine?.masterPlayer?.takeIf { !isCasting && !listenTogetherController.active.value } },
        guess = ::guessHeard,
    )

    /**
     * What the placeholder of song [trackId] will most likely play, from what is on the phone
     * already: the link a look-ahead resolved, else Tidal's cached match when a play would ask
     * Tidal ([com.stash.core.media.streaming.StreamSourceRegistry.cachedCatalog]). No request, no
     * allowance spent. Null for a downloaded song (its file plays, and its tags say what it is),
     * for a song with no row, and when nothing is known.
     */
    private suspend fun guessHeard(trackId: Long): com.stash.core.media.streaming.Heard? =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val row = trackDao.getById(trackId) ?: return@withContext null
            if (row.usableFile(this@StashPlaybackService, ownFiles) != null) return@withContext null
            // A fallback kept for one play (Tidal was busy) is not what a new play of the song takes.
            streamUrlCache.get(trackId)?.takeIf { !it.forThisPlayOnly }
                ?.let { return@withContext com.stash.core.media.streaming.Heard.of(it) }
            streamResolver.cachedCatalog(row)?.let {
                com.stash.core.media.streaming.Heard(com.stash.core.media.streaming.TidalStreamResolver.ORIGIN, it, it.coverArtUrl)
            }
        }

    /**
     * Periodic position-poll that drives [PrefetchOrchestrator]. Started
     * when playback becomes active, cancelled when it stops or when a
     * track transition occurs (a new poll is started for the next track).
     * Runs on the service's main scope so player reads stay on the
     * required thread.
     */
    private var prefetchPollJob: Job? = null

    /** Ticks the sleep-timer status notification while a countdown is armed. */
    private var sleepTimerNotificationJob: Job? = null

    /**
     * Two-player crossfade engine (role-swap). Owns players A and B; whichever
     * is master is wired to [mediaSession]. Built in [onCreate].
     */
    private var crossfadeEngine: CrossfadeEngine? = null

    /**
     * Dedicated ~250 ms poll driving crossfade prepare + fire decisions.
     * Separate from [prefetchPollJob] (5 s — too coarse for a 1–12 s seam).
     */
    private var crossfadePollJob: Job? = null

    /** Cached crossfade prefs (off by default); collected in [onCreate]. */
    @Volatile private var crossfadeEnabled = false
    @Volatile private var crossfadeDurationMs = 6000L

    /** mediaId the spare is currently primed for, so we don't re-prepare it. */
    @Volatile private var crossfadePreparedId: String? = null

    /** The crossfade preference as last read; [crossfadeEnabled] is this AND not suspended. */
    @Volatile private var crossfadePrefEnabled = false

    /** Listen Together's session-scoped crossfade override. In memory only, so a crash can't leave crossfade off (spec §4). */
    private var crossfadeSuspended = false

    /**
     * Bit-perfect output, and Stash's own USB driver, hold crossfade off: a fade is two
     * songs mixed, and such a DAC takes one stream. Follows
     * [com.stash.core.media.output.HiResOutputController.crossfadeHeld].
     */
    private var crossfadeHeldForBitPerfect = false

    /**
     * An "end of track" sleep timer holds crossfade off: the timer means "stop
     * when this song ends", and a fade brought the next song in under the
     * timer's own fade-out. Follows [SleepTimerController.State.EndOfTrack].
     */
    private var crossfadeHeldForSleep = false

    /** The pause under way is for a DAC pulled out: see [onDacLost]. */
    private var pausingForDac = false

    private var listenTogetherSession: com.stash.core.media.listen.ListenTogetherSession? = null
    private var togetherPlayer: com.stash.core.media.listen.ListenTogetherPlayer? = null
    private var togetherListener: Player.Listener? = null

    /** The player [playerListener] is currently attached to (moves on swap). */
    private var listenedPlayer: Player? = null

    /** Built in [onCreate]; kept so the cast media server reads songs through the same routing. */
    private var mediaSourceFactory: StashMediaSourceFactory? = null

    /**
     * Casting (spec 2026-10-06 §3). [castPlayer] is the session's player while
     * [isCasting]; the master sits stopped underneath it. One instance per
     * service, like [togetherPlayer].
     */
    private var castPlayer: com.stash.core.media.cast.CastSessionPlayer? = null
    private var castServer: com.stash.core.media.cast.CastMediaServer? = null
    private var castWakeLock: android.os.PowerManager.WakeLock? = null
    private var castWifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private val isCasting: Boolean get() = castPlayer?.isAttached == true

    /**
     * This phone as the remote for Stash on a computer: while one is attached, a session of its own ([computerSession], with
     * [com.stash.core.media.computer.ComputerSessionPlayer]) puts what the computer plays in the notification, the lock screen,
     * headphone buttons and the volume keys, in the phone's notification's place. The phone's session is left as it is: the
     * app's player follows that one and must keep seeing the phone's own player.
     */
    @Inject lateinit var computerRemote: com.stash.core.media.computer.ComputerRemote
    private var computerSession: MediaSession? = null
    private var computerPlayer: com.stash.core.media.computer.ComputerSessionPlayer? = null
    /** The attached computer's name while its session shows ("On Stash on DESKTOP" in the notification). */
    @Volatile private var computerName: String? = null

    /** Which output owns the cast wrapper. Null while Stash plays locally. */
    private enum class CastKind { SPEAKER, BROWSER, TIDAL }
    private var castKind: CastKind? = null

    /** The kind picked last: when both have a receiver for a moment (a switch), the newest pick wins. */
    private var newestCastKind: CastKind? = null

    /** Set as the service is destroyed: the outputs it hears about then are its own teardown, not a pick. */
    private var destroying = false

    /** The browser's songs by mediaId (a Room lookup once per song while a browser plays; null: it can't take that one). */
    private val browserSongs = HashMap<String, com.stash.core.data.weblink.handoff.WireSong?>()

    /** The queue looked up for the browser ([refreshBrowserPhoneOnly]): the latest edit's lookup replaces one still running. */
    private var phoneOnlyJob: Job? = null

    /** On the stopped local queue while a browser plays it: an edit looks the new songs up for the queue's dimmed rows. */
    private val browserQueueListener = object : Player.Listener {
        override fun onTimelineChanged(timeline: Timeline, reason: Int) = refreshBrowserPhoneOnly()
    }

    /**
     * The phone's own Tidal app plays the songs that stream, when the user set that up ([com.stash.core.media.tidal.TidalApp]):
     * through the same wrapper as a speaker, but song by song. A song that is on the phone, or that Tidal hasn't got, comes back
     * to the master ([playHereInstead]), and the next one that streams goes to Tidal again ([maybePlayInTidal]).
     */
    @Inject lateinit var tidalApp: com.stash.core.media.tidal.TidalApp
    private var tidalRemote: com.stash.core.media.tidal.TidalAppRemote? = null
    private val onTidal: Boolean get() = isCasting && castKind == CastKind.TIDAL

    /** A browser plays the queue: nothing is resolved or served on this phone (spec 2026-11-03 §2.3). */
    private val onBrowser: Boolean get() = isCasting && castKind == CastKind.BROWSER

    /** When the cast player last became idle (elapsedRealtime), or null while it plays. */
    private var castIdleSinceMs: Long? = null

    /** The player that is actually making sound: the speaker's while casting, else the master. */
    private val activePlayer: Player? get() = castPlayer?.takeIf { it.isAttached } ?: crossfadeEngine?.masterPlayer

    /**
     * Feed for [idleStopTicker]: true while the master player is idle (see
     * [isPlayerIdle]). Starts true — a service created without playback
     * (boot-time notification population, a connect that never plays) must
     * count down from creation, that lingering record was half the measured
     * idle drain. Updated from [playerListener] and re-read from the new
     * master after a crossfade swap.
     */
    private val playerIdle = MutableStateFlow(true)

    /**
     * Forces playback to start when a real *play* request restores a queue
     * onto the empty player. Media3 is supposed to auto-play after
     * resumption on a play request, but from a warm process that auto-play
     * sometimes doesn't take and the queue loads paused. Armed in
     * [onPlaybackResumption] and consumed in [onTimelineChanged] once the
     * restored timeline lands. Stays closed for boot-time notification
     * population so the device never starts playing on its own after a
     * reboot. See [ResumePlayGate].
     */
    private val resumePlayGate = ResumePlayGate()

    /** The sung line on a car's player, while a car is connected. */
    private val carLyrics by lazy {
        CarLyrics(
            context = this,
            scope = serviceScope,
            repository = lyricsRepository,
            trackDao = trackDao,
            master = { crossfadeEngine?.masterPlayer?.takeIf { !isCasting && !listenTogetherController.active.value } },
            onLinesChanged = { count -> mediaSession?.notifyChildrenChanged(CarLyrics.BROWSE_ID, count, null) },
        )
    }

    /**
     * The per-track / transport listener. Extracted to a field (not inline) so
     * it can be moved from the old master to the new one when the crossfade
     * engine swaps players. Always references the CURRENT master via
     * [crossfadeEngine].masterPlayer rather than a captured instance.
     */
    @OptIn(UnstableApi::class)
    private val playerListener = object : Player.Listener {
        // After every batch of events (a transition, a seek, play/pause, a speed or length change):
        // where the song is, for the next song's look-ahead.
        override fun onEvents(player: Player, events: Player.Events) {
            publishPlayingSong(player)
            // A new song, a changed queue, newly read tracks: what the song shows is checked
            // against what its audio is. A comparison, so its own write ends here.
            playingAsKeeper.onEvents(player, events)
            // The same song now shown with other words (the keeper's write, or tags read from the file):
            // Discord is otherwise told only at a transition, a pause or a seek. A new lyric line on a
            // car's player ([carLyrics]) is such an event too, but Discord already has that song.
            if (events.contains(Player.EVENT_MEDIA_METADATA_CHANGED) &&
                !events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) && !isCasting &&
                discordWords(player.currentMediaItem) != discordTold
            ) {
                updateDiscordPresence(player.currentMediaItem, player.isPlaying)
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // A user skip (SEEK) or queue change (PLAYLIST_CHANGED) aborts a
            // pending/in-flight crossfade and hard-cuts. The engine's own
            // role-swap does NOT surface here — we move this listener to the new
            // master instead of advancing the old one.
            when (reason) {
                Player.MEDIA_ITEM_TRANSITION_REASON_SEEK,
                Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> {
                    crossfadeEngine?.cancelTransition()
                    crossfadePreparedId = null
                }
            }
            updateCustomLayout()
            onTrackTransitionForLoudness(mediaItem)
            prefetchOrchestrator.resetSession()
            // While casting the master is stopped; castListener drives presence and the poll.
            if (isCasting) return
            followStation()
            maybePlayInTidal()
            val master = crossfadeEngine?.masterPlayer
            updateDiscordPresence(mediaItem, master?.isPlaying == true)
            if (master?.isPlaying == true) {
                startPrefetchPoll(master)
                startCrossfadePoll(master)
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // During a transition the engine owns both players' play/pause state
            // (pauseAtEndOfMediaItems, the spare) — ignore the churn it makes.
            if (crossfadeEngine?.isTransitioning() == true) return
            if (isCasting) return // the master was stopped for the cast; castListener has this
            val master = crossfadeEngine?.masterPlayer
            updateDiscordPresence(master?.currentMediaItem, isPlaying)
            if (isPlaying && master != null) {
                startPrefetchPoll(master)
                startCrossfadePoll(master)
            } else {
                prefetchPollJob?.cancel(); prefetchPollJob = null
                crossfadePollJob?.cancel(); crossfadePollJob = null
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // Stash's own USB driver sees its DAC pulled out itself; to the gate it is the same unplug.
            headphoneResumeGate.onPlayWhenReadyChanged(
                playWhenReady,
                if (pausingForDac) Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY else reason,
            )
            refreshPlayerIdle()
            if (playWhenReady && !isCasting) maybePlayInTidal()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            refreshPlayerIdle()
        }

        override fun onPlayerError(error: PlaybackException) {
            crossfadeEngine?.cancelTransition()
            crossfadePreparedId = null
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                val master = crossfadeEngine?.masterPlayer
                updateDiscordPresence(master?.currentMediaItem, master?.isPlaying == true)
            }
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            keepTimelineOrder()
            crossfadeEngine?.masterPlayer?.let { shuffleFromPlayingSong.onTimelineChanged(it, ownOrder = keepTimelineOrderOn) }
            // While casting, "play" means the speaker: never start the stopped master.
            val master = activePlayer ?: return
            when (resumePlayGate.onTimelineChanged(
                timeline.windowCount,
                master.playbackState == Player.STATE_IDLE,
            )) {
                ResumePlayGate.Action.PREPARE_THEN_PLAY -> { master.prepare(); master.play() }
                ResumePlayGate.Action.PLAY -> master.play()
                ResumePlayGate.Action.NONE -> Unit
            }
        }

        override fun onRepeatModeChanged(repeatMode: Int) = updateCustomLayout()
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            keepTimelineOrder()
            crossfadeEngine?.masterPlayer?.let { shuffleFromPlayingSong.onShuffleModeChanged(it, ownOrder = keepTimelineOrderOn) }
            updateCustomLayout()
        }
    }

    /** What the session shows while a live station plays ([shownPlayer]); made with the first station. */
    private var stationPlayer: BroadcastSessionPlayer? = null

    /**
     * What the session, and so the notification, the lock screen and the widget, shows of [master]: the master itself, as
     * for every song, or a live station's name and song through [BroadcastSessionPlayer]. Only then: music never plays
     * through that extra layer.
     */
    private fun shownPlayer(master: ExoPlayer): Player {
        if (master.currentMediaItem?.isBroadcast != true) return master
        val shown = stationPlayer ?: BroadcastSessionPlayer(master).also { stationPlayer = it }
        shown.follow(master)
        return shown
    }

    /** Whether the session shows the master's own queue: directly, or as a live station ([shownPlayer]). */
    private fun showsMaster(session: MediaSession, master: ExoPlayer): Boolean =
        session.player.let { it === master || (stationPlayer != null && it === stationPlayer) }

    /**
     * A live station came on the master, or left it: the session is pointed at what shows it. Posted, since it runs inside
     * the master's own events, and not while a speaker or a room has the session.
     */
    @OptIn(UnstableApi::class)
    private fun followStation() {
        val live = crossfadeEngine?.masterPlayer?.currentMediaItem?.isBroadcast == true
        if (!live && (stationPlayer == null || mediaSession?.player !== stationPlayer)) return
        mainHandler.post {
            val session = mediaSession ?: return@post
            val master = crossfadeEngine?.masterPlayer ?: return@post
            if (destroying || !showsMaster(session, master)) return@post
            val shown = shownPlayer(master)
            // A station trickles in for as long as it plays, so Wi-Fi mustn't doze with the screen off. A song is read ahead.
            master.setWakeMode(if (shown === master) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NETWORK)
            session.player = shown
            widgetFeed?.follow(shown)
            // Only once nothing shows it any more: letting go empties it, and that isn't the queue's news.
            if (shown === master) stationPlayer?.rest()
            updateCustomLayout()
        }
    }

    /** Puts the playing song first whenever Media3 shuffles a queue that isn't in [keepTimelineOrderOn]'s care. */
    private val shuffleFromPlayingSong = ShuffleFromPlayingSong()

    /** See [COMMAND_KEEP_TIMELINE_ORDER]. Main thread; internal for tests. */
    internal var keepTimelineOrderOn = false
        private set

    /** The controller that asked for [keepTimelineOrderOn]: the app's, which looks after the order. */
    private var keepTimelineOrderOwner: MediaSession.ControllerInfo? = null

    /** [COMMAND_KEEP_TIMELINE_ORDER] from [controller]. Main thread; internal for tests. */
    internal fun onKeepTimelineOrder(controller: MediaSession.ControllerInfo, on: Boolean) {
        keepTimelineOrderOn = on
        keepTimelineOrderOwner = controller.takeIf { on }
        keepTimelineOrder()
    }

    /**
     * A controller left. When it is the one that asked to keep the timeline order (the app's: it
     * releases its controller when this service idle-stops, and its next connection asks again
     * if the player still holds its big queue), nobody looks after the order any more: Media3's
     * shuffle is its own again. Exactly then, rather than at the idle stop: a play that lands
     * mid-stop keeps this instance and the app's controller, and then nothing would ask again.
     * Main thread; internal for tests.
     */
    internal fun onControllerDisconnected(controller: MediaSession.ControllerInfo) {
        if (controller != keepTimelineOrderOwner) return
        keepTimelineOrderOn = false
        keepTimelineOrderOwner = null
    }

    /**
     * While [keepTimelineOrderOn] and shuffle is on: the master player's shuffle walk back to the
     * timeline's own order whenever it isn't (an insert under shuffle lands at a random place in
     * it). Setting it fires another timeline change, which finds the identity and stops.
     */
    @OptIn(UnstableApi::class)
    private fun keepTimelineOrder() {
        if (!keepTimelineOrderOn) return
        crossfadeEngine?.masterPlayer?.let(::keepShuffleWalkInTimelineOrder)
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()

        // The songs the listener named show their words, not a catalog's, and the covers they chose.
        serviceScope.launch {
            songEdits.all.collect { edits ->
                com.stash.core.media.streaming.PlayingAs.hasOwnWords = { edits[it]?.named == true }
                com.stash.core.media.streaming.PlayingAs.hasOwnCover = { edits[it]?.cover != null }
            }
        }

        // Listen Together: "With Maya +2 · <artist>" while a session runs. Otherwise the stock provider.
        val baseProvider = object : androidx.media3.session.DefaultMediaNotificationProvider(this) {
            override fun getNotificationContentText(metadata: MediaMetadata): CharSequence? {
                val base = super.getNotificationContentText(metadata)
                // "On Chrome on Windows · <artist>" while a browser plays the queue (Remote v2 §6), as Listen Together's line.
                val browser = browserOutputs.session.value?.takeIf { onBrowser }
                    ?.let { getString(R.string.cast_on_browser_line, it.name) }
                    // The same line while the notification shows a computer this phone is the remote for.
                    ?: computerName?.let { getString(R.string.cast_on_browser_line, it) }
                if (!listenTogetherController.active.value && browser == null) return base
                val together = if (listenTogetherController.active.value) togetherLine(listenTogetherController.state.value) else null
                return listOfNotNull(together, browser, base).joinToString(" · ")
            }
        }
        // Listen Together and casting keep the service in the foreground while paused (onUpdateNotification below), but
        // Media3's MediaNotificationManager.onNotificationUpdated, which runs when artwork finishes loading in the
        // background, calls shouldRunInForeground(false) past that override. After Media3's 10-minute pause
        // timeout that drops a paused listener to background, and on Android 12+ the cached process freezes and
        // loses the room's WebSocket (casting: the media server and the speaker connection). So during a session
        // or a cast the artwork callback asks for a full update instead, which goes through onUpdateNotification.
        // Recursion: triggerNotificationUpdate runs createNotification inline on main (Util.postOrRun), and the
        // artwork callback is always posted (Futures.addCallback on the session's handler). The round we start
        // ourselves normally finds the artwork cached (no callback); if one still arrives it is dropped, so the
        // redirect happens at most once per artwork load.
        var redirectingArtwork = false
        setMediaNotificationProvider(object : androidx.media3.session.MediaNotification.Provider by baseProvider {
            override fun createNotification(
                mediaSession: MediaSession,
                mediaButtonPreferences: ImmutableList<CommandButton>,
                actionFactory: androidx.media3.session.MediaNotification.ActionFactory,
                onNotificationChangedCallback: androidx.media3.session.MediaNotification.Provider.Callback,
            ): androidx.media3.session.MediaNotification {
                val fromRedirect = redirectingArtwork
                return baseProvider.createNotification(mediaSession, mediaButtonPreferences, actionFactory) { n ->
                    when {
                        !listenTogetherController.active.value && !isCasting -> onNotificationChangedCallback.onNotificationChanged(n)
                        fromRedirect -> Unit
                        else -> {
                            redirectingArtwork = true
                            try { triggerNotificationUpdate() } finally { redirectingArtwork = false }
                        }
                    }
                }
            }
        })

        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()

        // Generate an explicit audio session ID BEFORE building the player.
        // ExoPlayer.audioSessionId returns 0 (global mix) by default until playback starts,
        // which causes audio effect creation to fail with Error -3.
        // By generating our own ID and passing it to the builder, the effects can attach immediately.
        // Generate a dedicated audio session ID so audio effects can attach immediately.
        val audioManager = getSystemService(android.media.AudioManager::class.java)
        val audioSessionId = audioManager.generateAudioSessionId()
        android.util.Log.i("StashPlayback", "Generated audio session ID: $audioSessionId")

        // Route ONLY YouTube-origin streaming items through the refresh chain
        // (RefreshingDataSource → yt-dlp on 403). Background queue-fill seeds
        // the timeline with cheap InnerTube/iOS placeholder URLs that 403 past
        // ~1 MB; without this they surface as onPlayerError and skip-storm the
        // queue. Lossless (Kennyy/Squid) and local/downloaded items stay on the
        // default factory, unchanged.
        // The YouTube refresh chain and Tidal's DASH sources check Download mode when they open, too.
        streamingMediaSourceFactory.streamAllowed = ::streamAllowedNow
        val mediaSourceFactory = StashMediaSourceFactory(
            context = this,
            streamingFactory = streamingMediaSourceFactory,
            streamingTrackId = { item ->
                val scheme = item.localConfiguration?.uri?.scheme?.lowercase()
                val origin = item.mediaMetadata.extras?.getString(EXTRA_STREAM_ORIGIN)
                val trackId = item.mediaMetadata.extras?.getLong(EXTRA_TRACK_ID, -1L) ?: -1L
                if ((scheme == "http" || scheme == "https") && origin == "youtube" && trackId > 0L) {
                    trackId
                } else {
                    null
                }
            },
            // JioSaavn media is accepted only from its exact HTTPS CDN host.
            // Its playback client disables redirects so a later range request
            // cannot pivot from that validated host to another destination.
            isJioSaavnOrigin = { item ->
                val scheme = item.localConfiguration?.uri?.scheme?.lowercase()
                val origin = item.mediaMetadata.extras?.getString(EXTRA_STREAM_ORIGIN)
                (scheme == "http" || scheme == "https") &&
                    origin == com.stash.core.media.streaming.JioSaavnStreamResolver.ORIGIN
            },
            // An add-on's stream plays on the add-on media client: no fetch from the user's own
            // network, whatever the add-on answered (add-ons plan phase 4 §2.6).
            addonDataSourceFactory = com.stash.core.media.streaming.AddonPlayback.dataSourceFactory(addonClient, mornyeDataSources.takeIf { it.available }),
            isAddonOrigin = { item ->
                val scheme = item.localConfiguration?.uri?.scheme?.lowercase()
                val origin = item.mediaMetadata.extras?.getString(EXTRA_STREAM_ORIGIN)
                com.stash.core.media.streaming.AddonPlayback.isAddonScheme(scheme) &&
                    com.stash.core.media.streaming.AddonPlayback.isAddonOrigin(origin)
            },
            isDashStream = { item -> item.mediaMetadata.extras?.getBoolean(EXTRA_STREAM_DASH) == true },
            // Every add-on stream is judged by what its bytes are before a sound of it plays: the
            // master's song, the next one read ahead into it, and the crossfade spare's.
            addonCheck = addonStreamCheck,
            // The next song's look-ahead waits out a busy Tidal once, while this song plays, and asks again.
            busyLookAhead = com.stash.core.media.streaming.BusyLookAhead(playingSongClock),
            httpClient = okHttpClient,
            // Full-timeline queue: stash-resolve:// placeholders resolve
            // just-in-time inside LazyResolvingDataSource at open().
            resolver = streamResolver,
            urlCache = streamUrlCache,
            trackDao = trackDao,
            // Tidal may answer with a DASH MPD, and so may an add-on: with a Tidal server set, or
            // such an add-on on, placeholders resolve before their media source is chosen.
            resolveBeforeSourcePick = {
                com.stash.core.media.streaming.AddonPlayback.resolveBeforeSourcePick(tidalStreamResolver.enabledHint(), addonStreamRungs)
            },
            // Download mode plays only files on the phone, whatever queued a stream.
            streamAllowed = ::streamAllowedNow,
            // The user's own cloud files: pre-authenticated links (Dropbox, OneDrive), or Google
            // Drive's alt=media with a bearer header through the OkHttp source below.
            cloudDataSourceFactory = com.stash.core.media.streaming.CloudResolvingDataSource.factory(
                cloudLinkResolver, streamCache, ::cloudHttpDataSource, ::cloudAuthorizedHttpDataSource,
            ),
            cloudUncachedDataSourceFactory = com.stash.core.media.streaming.CloudResolvingDataSource.uncachedFactory(
                cloudLinkResolver, ::cloudHttpDataSource, ::cloudAuthorizedHttpDataSource,
            ),
            cloudCopies = cloudCopyFinder,
            ownFiles = ownFiles,
            // What each placeholder really opened, for what the playing song shows.
            onSlotOpened = playingAsKeeper::onSlotOpened,
            // What each placeholder's service says of how loud it is, before its first frame.
            onStreamPicked = { trackId, stream -> onStreamLevel(trackId, stream?.level) },
            // A song the Tidal app will play isn't looked up here too.
            beforeResolve = { song ->
                playingSongClock.leaveTo(song.id) {
                    !isCasting && !listenTogetherController.active.value &&
                        tidalApp.wantsStream(song.id.toString(), song.source, song.soundCloudId)
                }
            },
        )
        this.mediaSourceFactory = mediaSourceFactory

        // Two-player crossfade engine (role-swap). Both players build with
        // handleAudioFocus = false; the engine manages audio focus manually so
        // a single request covers whichever player is master across swaps.
        val engine = CrossfadeEngine(
            context = this,
            buildPlayer = { buildExoPlayer(mediaSourceFactory, audioAttributes) },
            scope = serviceScope,
        )
        engine.initialize()
        engine.boosted = {
            loudnessController.state.value.boostDb > 0f || songVolumes.given.value.let { volumes ->
                engine.fadingItems().any { volumes.of(com.stash.core.media.output.songIdOf(it)) > 0f }
            }
        }
        crossfadeEngine = engine
        // Listen Together: focus pauses bypass ListenTogetherPlayer AND carry no focus reason (see the
        // CrossfadeEngine hooks). Outside a session events is null, so these do nothing.
        engine.onFocusPause = { sessionPlayer.events?.onExternalPause() }
        engine.onSilenceAsked = { hiResOutputController.exclusiveDac.handBack() }
        engine.onFocusResume = { sessionPlayer.events?.onExternalResume() }
        val player = engine.masterPlayer
        player.audioSessionId = audioSessionId

        // Set session activity so tapping the media notification opens the app, on the full player
        // (see openPlayerIntent; the home screen widget's cover sends the same intent).
        val sessionActivity = openPlayerIntent(this)?.let { openPlayer ->
            android.app.PendingIntent.getActivity(
                this, 0, openPlayer,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val sessionBuilder = MediaLibrarySession.Builder(this, player, StashSessionCallback())
            // #387: hand the platform session a throwaway copy of each artwork
            // bitmap so an Android-15 AOSP ROM recycling media3's shared cached
            // instance can't crash setMetadata. Wraps the default
            // cache→datasource chain (kept, so artwork isn't re-decoded).
            .setBitmapLoader(
                SafeBitmapLoader(
                    androidx.media3.session.CacheBitmapLoader(
                        // Fetch notification / lock-screen artwork over the SHARED
                        // OkHttp client rather than media3's own default HTTP stack.
                        // The app's interceptors then apply here too — specifically
                        // the Last.fm art fallback, without which a cover whose
                        // upgraded variant 404s would show art in the app (Coil
                        // walks the rungs) but none on the lock screen. Also buys
                        // the resilient DNS and connection reuse.
                        //
                        // SizedArtBitmapLoader asks the cover's host for a ~1024px variant
                        // (the library often stores =w60, _600, 770…) and falls back to the
                        // stored URL on any failure or after 6s. The decode is capped at the
                        // same size: a Qobuz original is up to 4000px, and the session's
                        // metadata crosses Binder.
                        SizedArtBitmapLoader(
                            delegate = androidx.media3.datasource.DataSourceBitmapLoader.Builder(this)
                                // Not the shared single-thread default: a stalled download
                                // there would hold the stored-URL fallback (and the next
                                // track's art) behind it for the 30s socket timeouts.
                                .setExecutorService(SizedArtBitmapLoader.loadExecutor)
                                // DefaultDataSource so covers stored on the phone (cloud songs'
                                // art, a bare file path) load too; http(s) still goes through
                                // the shared OkHttp client.
                                .setDataSourceFactory(
                                    androidx.media3.datasource.DefaultDataSource.Factory(
                                        this,
                                        androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(okHttpClient),
                                    ),
                                )
                                .setMaximumOutputDimension(SizedArtBitmapLoader.TARGET_PX)
                                .build(),
                            maxVariantPx = com.stash.core.common.DataSaverArtCap(this) {
                                com.stash.core.data.prefs.DataSaverSnapshot.isOn(this)
                            },
                        ),
                    ),
                ),
            )
        if (sessionActivity != null) {
            sessionBuilder.setSessionActivity(sessionActivity)
        }
        val session = sessionBuilder.build()

        mediaSession = session

        // Per-track wiring (heart icon, loudness, prefetch) + transport/resume
        // handling lives in [playerListener], attached to the current master
        // and moved to the new master whenever the crossfade engine swaps.
        player.addListener(playerListener)
        listenedPlayer = player

        // The home screen widget: follows the session's player (re-pointed at every `session.player = …`),
        // pushing its song and play state on events, debounced. Logged at the wiring site.
        widgetFeed = com.stash.core.media.widget.NowPlayingWidgetFeed(
            scope = serviceScope,
            sink = widgetSink,
            clock = android.os.SystemClock::elapsedRealtime,
        ).also { it.follow(session.player) }
        android.util.Log.i("StashPlayback", "home screen widget feed attached")

        // Link Stash on the web: publish what plays for the linked browsers, on events only, for as long as this service
        // lives (spec §8.1). A no-op unless the feature is built in, linked and switched on.
        handoffPublisher.start(serviceScope)

        headphoneConnectionObserver = HeadphoneConnectionObserver(
            context = this,
            scope = serviceScope,
            headphonePreference = headphonePreference,
            onHeadphonesConnected = ::onHeadphonesConnected,
        ).apply { start() }
        serviceScope.launch {
            var started = false
            var serviceStartup = true
            try {
                codecPreference.enabled.distinctUntilChanged().collect { enabled ->
                    if (enabled) codecController.get().start(restore = serviceStartup)
                    else if (started) codecController.get().stop()
                    serviceStartup = false
                    started = enabled
                }
            } finally {
                if (started) codecController.get().stop()
            }
        }

        serviceScope.launch {
            streamingPreference.enabled.collect { allowed ->
                val was = streamAllowedCache
                streamAllowedCache = allowed
                if (was == true && !allowed) dropStreamsForDownloadMode()
            }
        }

        // A stream the spare was primed on was refused (AddonStreamCheck): the spare is let go, and
        // primed again on the next song as its slot then stands (the player resolves it again).
        serviceScope.launch {
            addonStreamCheck.refusals.collect { refused ->
                if (crossfadeEngine?.dropSpareFor(refused.mediaId) == true) {
                    android.util.Log.i("Crossfade", "spare let go: its add-on stream was refused")
                    crossfadePreparedId = null
                }
            }
        }

        // Cache crossfade prefs for the poll's prepare/fire decisions.
        serviceScope.launch { crossfadePreference.enabled.collect { onCrossfadePreference(it) } }
        serviceScope.launch { crossfadePreference.durationMs.collect { crossfadeDurationMs = it } }
        // Settings › Playback › When another app plays sound: lower, pause or keep playing.
        serviceScope.launch { otherAppSoundPreference.choice.collect { crossfadeEngine?.otherAppSound = it } }
        serviceScope.launch {
            hiResOutputController.crossfadeHeld.collect { setCrossfadeHeldForBitPerfect(it) }
        }
        val dac = hiResOutputController.exclusiveDac
        dac.followOurs { ours -> crossfadeEngine?.setHandleAudioBecomingNoisy(!ours) }
        serviceScope.launch { dac.lost.collect { onDacLost() } }
        // Tuning on or off: rebuild the idle players' outputs now, while silent, not on resume
        // or at the start of the next crossfade (see CrossfadeEngine.rebuildIdleOutputs).
        serviceScope.launch {
            tuningController.effectiveHz
                .map { com.stash.core.model.TuningMath.isRetuned(it) }
                .distinctUntilChanged()
                .drop(1)
                .collect { retuned ->
                    crossfadeEngine?.rebuildIdleOutputs()
                    if (retuned) crossfadeEngine?.masterPlayer?.let(::prepareSongReadings)
                }
        }

        // Evening out streamed songs switched under a playing one: its player hears it by itself, this is for what shows
        // the sound's path.
        serviceScope.launch {
            loudnessController.state.map { it.streams }.distinctUntilChanged().drop(1)
                .collect { onTrackTransitionForLoudness(crossfadeEngine?.masterPlayer?.currentMediaItem) }
        }

        // The service is up — tell the repository so it (re)connects its
        // controller. This is the half the reverted design was missing: it
        // makes state observation recover for playback the app didn't start
        // (media button, Bluetooth, Android Auto).
        playbackSessionBus.onServiceCreated()

        // Idle self-stop: after IDLE_STOP_TIMEOUT_MS of no playback intent
        // the service stops itself (see performIdleStop). Logged at the
        // wiring site — the last idle design died precisely because a green
        // unit suite said nothing about whether the watcher actually ran.
        serviceScope.launch {
            android.util.Log.i("StashPlayback", "idle-stop watcher armed (timeout ${IDLE_STOP_TIMEOUT_MS}ms)")
            idleStopTicker(playerIdle, IDLE_STOP_TIMEOUT_MS).collect { performIdleStop() }
        }

        // Closes a race: play() can land between performIdleStop's "stopping"
        // signal and the repo's release — Media3 then restarts playback on
        // THIS instance, so no onCreate re-announces the session and the repo
        // would stay deaf while music plays. Any exit from idle re-announces.
        serviceScope.launch {
            playerIdle.collect { idle -> if (!idle) playbackSessionBus.onServiceCreated() }
        }

        // Sleep-timer status notification — separate from the media notification
        // (Media3's default provider owns that one); mirrors the "Resuming…"
        // placeholder notification's channel/build pattern below.
        serviceScope.launch { observeSleepTimerState() }

        // The computer this phone is the remote for, in the notification (logged at the wiring site).
        android.util.Log.i("StashPlayback", "computer remote: following")
        serviceScope.launch {
            kotlinx.coroutines.flow.combine(computerRemote.attached, computerRemote.view) { live, view -> live to view }
                .collect { (live, view) -> showComputer(live, view) }
        }

        // Listen Together (spec 2026-09-24 §5). Logged at the wiring site: green unit tests say nothing about this line.
        // serviceScope is Dispatchers.Main.immediate, so the session (and enterSession/exitSession/configure) runs on main.
        listenTogetherSession = com.stash.core.media.listen.ListenTogetherSession(
            scope = serviceScope,
            controller = listenTogetherController,
            player = sessionPlayer,
            catalog = listenTogetherCatalog,
            api = roomApiClient,
            connector = roomConnector,
            // Radio streams, so an Offline host's station would only be a run of songs it can't play; the same on mobile data
            // with Stream on cellular off.
            autoplayRadio = {
                autoplayRadioPreference.enabled.first() && streamAllowedNow() &&
                    !(connectivity.isCellular() && !streamingPreference.streamOnCellular.first())
            },
            displayName = { sharePreference.displayName() },
            clock = { android.os.SystemClock.elapsedRealtime() },
            guestsAddPreference = { sharePreference.guestsAddNow() },
            autoAcceptPreference = { sharePreference.autoAcceptNow() },
            communityKey = { communityKeyStore.key() },
            stationRoom = { stationId -> stationsRepository.liveRoom(stationId) },
            stationListened = { stationId, ms -> stationHeard.listened(stationId, ms) },
        ).also { it.start() }
        listenTogetherController.serviceAttached = true
        android.util.Log.i("StashPlayback", "listen-together engine attached (with Sessions: key, station room, listening time)")
        // The layout only differs by role (and a session's host ends rather than leaves), so rebuild it on a change of
        // those, not on every member or reaction update.
        serviceScope.launch {
            listenTogetherController.state
                .map { (it as? com.stash.core.media.listen.ListenTogetherState.InRoom)?.let { r -> r.isHost to (r.session != null) } }
                .distinctUntilChanged()
                .collect { updateCustomLayout() }
        }
        // Who's in the room shows in the notification, so redraw it when someone joins or leaves.
        serviceScope.launch {
            listenTogetherController.state
                .map { togetherLine(it) }
                .distinctUntilChanged()
                .collect { if (listenTogetherController.active.value) triggerNotificationUpdate() }
        }

        // Google Cast and DLNA share the speaker session (spec 2026-10-06 §3).
        // A linked browser uses the same wrapper (Remote v2, spec 2026-11-03 §2.2).
        // Logged at the wiring site.
        android.util.Log.i("StashPlayback", "cast attached (speakers and browsers)")
        serviceScope.launch {
            castDevices.remote.collect { remote ->
                if (remote != null) newestCastKind = CastKind.SPEAKER
                followCastOutputs()
            }
        }
        serviceScope.launch {
            browserOutputs.remote.collect { remote ->
                if (remote != null) newestCastKind = CastKind.BROWSER
                followCastOutputs()
            }
        }
        // Switched off (or Tidal removed) while it plays: the song carries on here.
        serviceScope.launch {
            tidalApp.setup.map { it.ready }.distinctUntilChanged().collect { if (!it && onTidal) exitCast(resume = true) }
        }
        // The notification names the browser ("On Chrome on Windows").
        serviceScope.launch {
            browserOutputs.session.map { it?.name }.distinctUntilChanged().collect { if (onBrowser) triggerNotificationUpdate() }
        }

        updateCustomLayout()
    }

    /** Session-player listener while casting: idleness, the prefetch poll and presence follow the speaker. */
    private val castListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (!isCasting) return
            if (events.contains(Player.EVENT_PLAYER_ERROR)) {
                player.playerError?.let { playbackDiagnosticsLog.recordCast("speaker error: ${it.errorCodeName}") }
            }
            val idle = isPlayerIdle(player.playWhenReady, player.playbackState)
            castIdleSinceMs = if (idle) castIdleSinceMs ?: android.os.SystemClock.elapsedRealtime() else null
            playerIdle.value = idle
            // A browser streams for itself: no locks, and nothing resolved ahead on this phone (it won't play it).
            if (castKind == CastKind.SPEAKER) updateCastLocks(idle)
            // Tidal holds its own locks for its sound; Stash only has to be awake for the song's end.
            if (castKind == CastKind.TIDAL) if (idle) releaseCastLocks() else acquireCastWakeLock()
            if (events.containsAny(Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION)) {
                updateDiscordPresence(player.currentMediaItem, player.isPlaying)
                if (player.isPlaying && castKind == CastKind.SPEAKER) {
                    startPrefetchPoll(player)
                } else {
                    prefetchPollJob?.cancel()
                    prefetchPollJob = null
                }
            }
        }
    }

    /**
     * Follows the outputs: the newest of a connected speaker and a picked browser plays the queue, and with neither it comes
     * back to the phone. A browser and a speaker exclude each other (spec 2026-11-03 §2.2); each side ends its own when the
     * other is picked ([com.stash.core.media.cast.BrowserOutputs]), and while both are briefly set the newest pick wins.
     */
    private fun followCastOutputs() {
        if (destroying) return
        val speaker = castDevices.remote.value
        val browser = browserOutputs.remote.value
        when {
            browser != null && (speaker == null || newestCastKind == CastKind.BROWSER) -> enterCast(browser, CastKind.BROWSER)
            speaker != null -> enterCast(speaker, CastKind.SPEAKER)
            // Neither a speaker nor a browser, and the phone's own Tidal app plays: that is no output to come back from.
            onTidal -> Unit
            // Back here: "This phone" (or a browser that never answered) carries on, anything else leaves it paused (D2).
            else -> exitCast(resume = castKind == CastKind.BROWSER && browserOutputs.takeResumeOnPhone())
        }
    }

    /**
     * Hands playback to a cast receiver: stops the master where it is (the
     * queue stays on it) and puts [com.stash.core.media.cast.CastSessionPlayer]
     * on the session. A speaker is served the songs over the LAN (with the
     * locks that needs); a browser finds them itself, so the phone serves,
     * resolves and holds nothing for it.
     */
    @OptIn(UnstableApi::class)
    private fun enterCast(remote: com.stash.core.media.cast.CastRemote, kind: CastKind, wasPlaying: Boolean = false) {
        if (isCasting) {
            // A new receiver without a disconnect in between: a session the SDK
            // resumed as a new one, or the other kind of output picked. Follow it
            // where the old one was, playing as it was, instead of driving a dead one.
            val wrapper = castPlayer ?: return
            if (!wrapper.isAttachedTo(remote)) {
                val master = crossfadeEngine?.masterPlayer ?: return
                if (kind != castKind && !useCastKind(kind)) return
                android.util.Log.i("StashPlayback", "cast: receiver changed ($kind), moving playback to it")
                playbackDiagnosticsLog.recordCast("receiver changed: $kind")
                val fromMs = wrapper.currentPosition
                val playing = wrapper.playWhenReady
                wrapper.attach(master, remote, fromMs, playing, castFeed(kind))
                letGoOfTidal()
                castKind = kind
                browserOutputs.noteServed(kind == CastKind.BROWSER)
                refreshBrowserPhoneOnly()
                // The speaker's look-ahead (it serves the next song over the LAN) is no browser's business, and a speaker
                // taking over from a browser starts its own while it plays.
                prefetchPollJob?.cancel()
                prefetchPollJob = null
                if (kind == CastKind.SPEAKER) {
                    updateCastLocks(isPlayerIdle(wrapper.playWhenReady, wrapper.playbackState))
                    if (wrapper.isPlaying) startPrefetchPoll(wrapper)
                }
                updateCustomLayout()
                triggerNotificationUpdate()
            }
            return
        }
        val engine = crossfadeEngine ?: return
        // The two exclude each other (spec §3): Listen Together owns the player for the session.
        if (listenTogetherController.active.value) {
            android.util.Log.i("StashPlayback", "cast: refused during Listen Together")
            if (kind == CastKind.TIDAL) return letGoOfTidal()
            if (kind == CastKind.SPEAKER) {
                castDevices.disconnect()
            } else {
                browserOutputs.end(com.stash.core.media.cast.BrowserOutputs.Stop.LISTEN_TOGETHER)
            }
            return
        }
        if (!useCastKind(kind)) return
        // Crossfade stays suspended while a receiver plays: a role swap would put the bare master back on the session.
        setCrossfadeSuspended(true)
        val master = engine.masterPlayer
        val positionMs = master.currentPosition
        val playWhenReady = wasPlaying || master.playWhenReady
        master.playWhenReady = false
        master.stop() // keeps the queue and position; nothing plays or buffers on the phone
        hiResOutputController.exclusiveDac.handBack()
        val wrapper = castPlayer ?: com.stash.core.media.cast.CastSessionPlayer(
            master,
            // Who asked for a volume change (the volume log): read while the session hands the request to the player.
            caller = { mediaSession?.controllerForCurrentRequest?.packageName },
        ).also { castPlayer = it }
        castKind = kind
        browserOutputs.noteServed(kind == CastKind.BROWSER)
        tidalApp.notePlaying(kind == CastKind.TIDAL)
        wrapper.attach(master, remote, positionMs, playWhenReady, castFeed(kind))
        master.addListener(browserQueueListener)
        refreshBrowserPhoneOnly()
        wrapper.addListener(castListener)
        mediaSession?.player = wrapper
        widgetFeed?.follow(wrapper)
        val idle = isPlayerIdle(wrapper.playWhenReady, wrapper.playbackState)
        castIdleSinceMs = if (idle) android.os.SystemClock.elapsedRealtime() else null
        playerIdle.value = idle
        if (kind == CastKind.SPEAKER) updateCastLocks(idle)
        // Whatever the prefetch poll was resolving for the phone is no longer wanted: a browser resolves its own songs.
        if (kind != CastKind.SPEAKER) {
            prefetchPollJob?.cancel()
            prefetchPollJob = null
        }
        android.util.Log.i("StashPlayback", "cast: playing on the $kind from ${positionMs}ms")
        playbackDiagnosticsLog.recordCast("playback moved to the $kind")
        updateCustomLayout()
        triggerNotificationUpdate()
    }

    /**
     * Gets this service ready to play through [kind]: a speaker needs the LAN media server (false, and the speaker let go,
     * when there is no LAN address); a browser needs none of it, so a server and locks a speaker left are let go.
     */
    private fun useCastKind(kind: CastKind): Boolean {
        when (kind) {
            CastKind.SPEAKER -> {
                val factory = mediaSourceFactory ?: return false
                val server = castServer ?: com.stash.core.media.cast.CastMediaServer(
                    audioSource = { entry ->
                        val item = entry.payload as MediaItem
                        // A DASH song is served from the file prepareForCast flattened it into (#918).
                        castDashFiles?.dataSourceFor(item.mediaId) ?: factory.dataSourceFactoryFor(item).createDataSource()
                    },
                    artworkSource = { androidx.media3.datasource.DefaultDataSource.Factory(this).createDataSource() },
                    onEvent = playbackDiagnosticsLog::recordCast,
                ).also { castServer = it }
                if (!server.start()) {
                    android.util.Log.w("StashPlayback", "cast: no LAN address, disconnecting")
                    android.widget.Toast.makeText(this, R.string.cast_no_wifi, android.widget.Toast.LENGTH_LONG).show()
                    castDevices.disconnect()
                    return false
                }
            }
            CastKind.BROWSER, CastKind.TIDAL -> {
                castServer?.stop()
                castDashFiles?.clear()
                releaseCastLocks()
            }
        }
        return true
    }

    /** What the wrapper hands [kind]: a speaker a LAN URL for each song; a browser the song, stepping over ones it can't take. */
    private fun castFeed(kind: CastKind) = when (kind) {
        CastKind.SPEAKER -> com.stash.core.media.cast.CastFeed(::castMediaFor, ::prepareForCast)
        CastKind.BROWSER -> com.stash.core.media.cast.CastFeed(
            mediaFor = ::browserMediaFor,
            prepare = ::prepareForBrowser,
            skipsUnsendable = true,
            onSkipped = browserOutputs::noteSkipped,
        )
        CastKind.TIDAL -> com.stash.core.media.cast.CastFeed(
            mediaFor = { item, contentId -> if (tidalMayStream) tidalApp.mediaFor(item, contentId) else null },
            prepare = { item, done ->
                if (!tidalApp.wants(item)) {
                    done(true)
                } else {
                    serviceScope.launch {
                        tidalMayStream = tidalApp.mayStream()
                        done(true)
                    }
                }
            },
            playHere = ::playHereInstead,
        )
    }

    /** Streaming was allowed (online, mobile data) when the last song was made ready for Tidal; if not, the phone says so itself. */
    private var tidalMayStream = true

    /** The master is on a song that streams and the Tidal app plays those: hand it over. Posted: it runs inside the master's own events. */
    private fun maybePlayInTidal() {
        if (!tidalApp.wants(crossfadeEngine?.masterPlayer?.currentMediaItem)) return
        mainHandler.post {
            serviceScope.launch {
                // Offline, or mobile data kept off: the phone deals with that as it always does.
                if (!tidalApp.mayStream()) return@launch
                val item = crossfadeEngine?.masterPlayer?.currentMediaItem
                if (destroying || isCasting || listenTogetherController.active.value || !tidalApp.wants(item)) return@launch
                // Tidal plays through Android: with the DAC still in Stash's hands its song would start on the speaker.
                val master = crossfadeEngine?.masterPlayer
                val dac = hiResOutputController.exclusiveDac
                val waited = master != null && master.playWhenReady && (dac.holds || dac.returning())
                if (waited) {
                    master?.playWhenReady = false
                    dac.handBackAndWait()
                    if (destroying || isCasting || listenTogetherController.active.value) return@launch
                    // Another song meanwhile, and not one for Tidal: the phone plays it, as it was going to.
                    if (!tidalApp.wants(master?.currentMediaItem)) {
                        master?.playWhenReady = true
                        return@launch
                    }
                }
                val remote = tidalApp.remote(serviceScope).also { tidalRemote = it }
                enterCast(remote, CastKind.TIDAL, wasPlaying = waited)
            }
        }
    }

    /** [item] isn't one for Tidal (it is on the phone, or Tidal hasn't got it): the master plays it, where the queue is. */
    private fun playHereInstead(item: MediaItem) {
        mainHandler.post {
            if (!onTidal || crossfadeEngine?.masterPlayer?.currentMediaItem?.mediaId != item.mediaId) return@post
            exitCast(resume = true)
        }
    }

    /** Stops what the Tidal app plays for Stash and lets the app go. */
    private fun letGoOfTidal() {
        tidalRemote?.dispose()
        tidalRemote = null
        tidalApp.notePlaying(false)
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * Takes playback back from the receiver: the master gets the session and
     * the receiver's position. Paused unless [resume] (owner's decision D2:
     * "This phone" carries the music on, if it was playing there); stopping a
     * cast, or a receiver going away, never starts the phone's loudspeaker by
     * itself. Idempotent.
     */
    @OptIn(UnstableApi::class)
    private fun exitCast(resume: Boolean = false) {
        val wrapper = castPlayer?.takeIf { it.isAttached } ?: return browserOutputs.noteServed(false)
        val play = resume && wrapper.playWhenReady
        val handoff = wrapper.detach()
        wrapper.removeListener(castListener)
        letGoOfTidal()
        castServer?.stop()
        castDashFiles?.clear()
        releaseCastLocks()
        castIdleSinceMs = null
        val kind = castKind
        castKind = null
        browserSongs.clear()
        phoneOnlyJob?.cancel()
        phoneOnlyJob = null
        val master = crossfadeEngine?.masterPlayer
        master?.removeListener(browserQueueListener)
        if (master != null) {
            val shown = shownPlayer(master)
            mediaSession?.player = shown
            widgetFeed?.follow(shown)
            playingAsKeeper.onMaster(master)
            if (handoff.mediaItemIndex in 0 until master.mediaItemCount) {
                master.seekTo(handoff.mediaItemIndex, handoff.positionMs)
            }
            master.playWhenReady = play
            if (master.mediaItemCount > 0) master.prepare()
        }
        setCrossfadeSuspended(false)
        refreshPlayerIdle()
        android.util.Log.i("StashPlayback", "cast: back on the phone at ${handoff.positionMs}ms (from $kind, playing=$play)")
        playbackDiagnosticsLog.recordCast("playback back on the phone")
        updateCustomLayout()
        triggerNotificationUpdate()
        // Last: what waits for the phone to hold the queue again (the queue's "Play on this phone") may go on at once.
        browserOutputs.noteServed(false)
    }

    /**
     * The attached computer ([live], shown as [view]) in the notification: its session opens while one is attached and this
     * phone neither casts nor is in Listen Together (those own the notification), and closes when it goes.
     */
    @OptIn(UnstableApi::class)
    private fun showComputer(live: com.stash.core.data.weblink.remote.ComputerLive?, view: com.stash.core.model.PlayerState?) {
        val wanted = live != null && view != null && !destroying && !isCasting && !listenTogetherController.active.value
        if (!wanted) {
            closeComputerSession()
            return
        }
        computerName = live!!.name
        val player = computerPlayer ?: com.stash.core.media.computer.ComputerSessionPlayer(computerRemote).also { computerPlayer = it }
        player.show(view, live.state.volume)
        if (computerSession != null) return
        val builder = MediaSession.Builder(this, player).setId(COMPUTER_SESSION_ID)
        openPlayerIntent(this)?.let { openPlayer ->
            builder.setSessionActivity(
                android.app.PendingIntent.getActivity(
                    this, 0, openPlayer,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }
        val session = builder.build()
        computerSession = session
        addSession(session)
        android.util.Log.i("StashPlayback", "computer remote: in the notification")
        triggerNotificationUpdate()
    }

    /** The computer's session goes; the phone's notification is back (if it has one). Idempotent. */
    @OptIn(UnstableApi::class)
    private fun closeComputerSession() {
        val session = computerSession ?: return
        computerSession = null
        computerName = null
        removeSession(session)
        session.release()
        computerPlayer?.release()
        computerPlayer = null
        android.util.Log.i("StashPlayback", "computer remote: out of the notification")
        if (!destroying) triggerNotificationUpdate()
    }

    /** What the speaker loads for [item]: a LAN URL from [castServer], plus the metadata it shows. */
    private fun castMediaFor(item: MediaItem, contentId: String): com.stash.core.media.cast.CastMedia? {
        val server = castServer ?: return null
        if (!server.ensureCurrentAddress()) return null // cast spec §4: follow a changed LAN address
        val uri = item.localConfiguration?.uri ?: return null
        val url = server.audioUrl(uri, item) ?: return null
        val metadata = item.mediaMetadata
        val extras = metadata.extras
        return com.stash.core.media.cast.CastMedia(
            contentId = contentId,
            url = url,
            // A flattened DASH song is what it became (FLAC, or its container), not what its codec extra says.
            contentType = castDashFiles?.ready(item.mediaId)?.contentType
                ?: castContentType(uri, extras?.getString(EXTRA_STREAM_CODEC)),
            title = metadata.title?.toString(),
            artist = metadata.artist?.toString(),
            album = metadata.albumTitle?.toString(),
            artworkUrl = server.artworkUrl(metadata.artworkUri),
            durationMs = extras?.getLong(EXTRA_TRACK_DURATION_MS, 0L) ?: 0L,
        )
    }

    /**
     * Gets [item] ready before the speaker asks for it (cast spec §4), doing
     * only what saves the speaker a wait or a failure:
     *  - a stream that still has to be resolved (a stash-resolve placeholder
     *    with no cached URL: lossless lookup, maybe yt-dlp for up to 45 s) is
     *    resolved here, as the player would resolve it
     *    ([StashMediaSourceFactory.castDashFor]), which fills the URL cache.
     *    Otherwise the speaker's own request would wait on the resolve, and
     *    the speaker can give up first.
     *  - a DASH stream (Tidal's lossless and hi-res, an add-on's) is read whole
     *    into one file the server can serve ([com.stash.core.media.cast.DashFlattener],
     *    issue #918). The server pipes one file's bytes; a manifest's would only
     *    reach the speaker as text it can't play.
     *  - a content:// file is opened once, so one whose folder access is gone
     *    fails here, before the speaker is asked for it. Local, so cheap.
     * Everything else (file://, a resolved or cached progressive stream) is
     * ready as it is: a test open would only add a network round trip to every
     * song start.
     */
    private fun prepareForCast(item: MediaItem, done: (Boolean) -> Unit) {
        val uri = item.localConfiguration?.uri
        val scheme = uri?.scheme?.lowercase()
        val factory = mediaSourceFactory
        val isPlaceholder = scheme == com.stash.core.media.streaming.STASH_RESOLVE_SCHEME
        // Placeholders and http(s) links may be DASH; a placeholder's answer is only known once resolved.
        val mayBeDash = isPlaceholder || scheme == "http" || scheme == "https"
        if (uri == null || factory == null || (!mayBeDash && scheme != "content")) {
            done(true)
            return
        }
        serviceScope.launch {
            val ready = try {
                val dash = if (mayBeDash) factory.castDashFor(item) else null
                when {
                    dash != null -> {
                        flattenForCast(item, dash)
                        true
                    }
                    // A placeholder that resolved to a progressive stream (now cached) or a downloaded file, or an http(s) file.
                    mayBeDash -> true
                    else -> kotlinx.coroutines.withContext(Dispatchers.IO) { testOpen(factory, item, uri) }
                }
            } catch (e: Exception) {
                if (!currentCoroutineContext().isActive) throw e // the service is going away
                // IOException (a resolve that found nothing, a segment that wouldn't load), a SecurityException
                // for a content:// file, or a flattening cancelled because newer songs were asked for.
                android.util.Log.w("StashPlayback", "cast: couldn't prepare a $scheme song: ${e.message}")
                val why = when (e) {
                    is com.stash.core.media.cast.DashFlattener.UnsupportedDashException -> e.reason
                    is kotlinx.coroutines.CancellationException -> "skipped past while it was read"
                    else -> e.javaClass.simpleName
                }
                playbackDiagnosticsLog.recordCast("song prepare failed: $scheme ($why)")
                false
            }
            done(ready)
        }
    }

    /** Reads the first byte of [item], so a file that can't be read fails before the speaker is asked for it. */
    private fun testOpen(factory: StashMediaSourceFactory, item: MediaItem, uri: android.net.Uri): Boolean {
        val source = factory.dataSourceFactoryFor(item).createDataSource()
        return try {
            source.open(androidx.media3.datasource.DataSpec.Builder().setUri(uri).setLength(1).build())
            true
        } finally {
            runCatching { source.close() }
        }
    }

    /** The flattened files of the DASH songs a speaker plays; made on the first one. Read by the cast server's threads. */
    @Volatile private var castDashFiles: com.stash.core.media.cast.CastDashFiles? = null

    /** Reads DASH song [item] into a file the cast server serves; the diagnostics get its size and time, never its link. */
    private suspend fun flattenForCast(item: MediaItem, dash: StashMediaSourceFactory.CastDash) {
        val files = castDashFiles ?: com.stash.core.media.cast.CastDashFiles(
            dir = java.io.File(cacheDir, "cast-dash"),
            scope = serviceScope,
        ).also { castDashFiles = it }
        if (files.ready(item.mediaId) != null) return
        val started = android.os.SystemClock.elapsedRealtime()
        val flat = files.prepare(item.mediaId, dash.mpdUrl, dash.http)
        val seconds = (android.os.SystemClock.elapsedRealtime() - started) / 1000.0
        playbackDiagnosticsLog.recordCast(
            "DASH song read for the speaker: ${flat.contentType}, ${flat.length / (1024 * 1024)} MB, ${"%.1f".format(java.util.Locale.ROOT, seconds)} s",
        )
    }

    /**
     * What a browser loads for [item] (Remote v2 §5): the Song it finds the music by, as the handoff sends it. Null for a song
     * only this phone has (the wrapper steps over it) or one [prepareForBrowser] hasn't looked up.
     */
    private fun browserMediaFor(item: MediaItem, contentId: String): com.stash.core.media.cast.CastMedia? {
        val song = browserSongs[item.mediaId]?.takeUnless { it.phoneOnly } ?: return null
        val metadata = item.mediaMetadata
        return com.stash.core.media.cast.CastMedia(
            contentId = contentId,
            url = "",
            contentType = "",
            // The row's words, not a catalog's the phone's slot may show: the browser finds and plays its own audio.
            title = com.stash.core.media.streaming.PlayingAs.rowTitle(metadata)?.toString(),
            artist = com.stash.core.media.streaming.PlayingAs.rowArtist(metadata)?.toString(),
            album = com.stash.core.media.streaming.PlayingAs.rowAlbum(metadata)?.toString(),
            artworkUrl = null,
            durationMs = metadata.extras?.getLong(EXTRA_TRACK_DURATION_MS, 0L) ?: 0L,
            song = song,
            from = browserOutputs.sourceLabel(),
        )
    }

    /**
     * Looks [item]'s song up for a browser: its library row (ISRC, Spotify and YouTube ids), once per song while the browser
     * plays, else the words it carries. Never a stream: the browser resolves the song itself, the phone resolves nothing.
     */
    private fun prepareForBrowser(item: MediaItem, done: (Boolean) -> Unit) {
        val key = item.mediaId
        if (browserSongs.containsKey(key)) {
            done(true)
            return
        }
        serviceScope.launch {
            val song = kotlinx.coroutines.withContext(Dispatchers.IO) {
                // A failed lookup goes by the words the item carries (cancellation still cancels).
                val row = try {
                    com.stash.core.media.cast.BrowserSongs.rowId(item)?.let { trackDao.getById(it) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("StashPlayback", "browser: song lookup failed", e)
                    null
                }
                com.stash.core.media.cast.BrowserSongs.songFor(item, row?.toDomain())
            }
            browserSongs[key] = song
            done(true)
        }
    }

    /**
     * Looks every queue song up for the browser (each once while it plays, as [prepareForBrowser] does) and tells the queue which
     * rows it will step over there (Remote v2 §5). The queue can't work that out from its own rows: they don't carry the download
     * or the ISRC the library row has, so a downloaded song with no ids would show as playable and then be stepped over.
     */
    private fun refreshBrowserPhoneOnly() {
        if (castKind != CastKind.BROWSER) return
        val master = crossfadeEngine?.masterPlayer ?: return
        val items = List(master.mediaItemCount, master::getMediaItemAt)
        phoneOnlyJob?.cancel()
        phoneOnlyJob = serviceScope.launch {
            val missing = items.filterNot { browserSongs.containsKey(it.mediaId) }.distinctBy { it.mediaId }
            if (missing.isNotEmpty()) {
                val songs = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    // A failed lookup goes by the words each item carries, as prepareForBrowser does (cancellation still cancels).
                    val rows = try {
                        trackDao.getByIds(missing.mapNotNull(com.stash.core.media.cast.BrowserSongs::rowId).distinct()).associateBy { it.id }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.w("StashPlayback", "browser: queue lookup failed", e)
                        emptyMap()
                    }
                    missing.associate { item ->
                        item.mediaId to com.stash.core.media.cast.BrowserSongs.songFor(
                            item,
                            com.stash.core.media.cast.BrowserSongs.rowId(item)?.let(rows::get)?.toDomain(),
                        )
                    }
                }
                if (castKind != CastKind.BROWSER) return@launch
                for ((key, song) in songs) if (!browserSongs.containsKey(key)) browserSongs[key] = song
            }
            browserOutputs.notePhoneOnly(com.stash.core.media.cast.BrowserSongs.phoneOnlyIds(items, browserSongs))
        }
    }

    /**
     * Holds the cast locks only while the speaker plays (or is about to):
     * a paused, ended or failed speaker asks the media server for nothing, so
     * there is no reason to keep the CPU and Wi-Fi awake for it. Play takes
     * them again as soon as the session reports it.
     *
     * Visibility is `internal` so unit tests can invoke it directly.
     */
    internal fun updateCastLocks(idle: Boolean) {
        if (idle) releaseCastLocks() else acquireCastLocks()
    }

    private fun acquireCastWakeLock() {
        if (castWakeLock == null) {
            castWakeLock = getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Stash:cast")
                .apply { setReferenceCounted(false); acquire() }
        }
    }

    /** The phone serves audio while the screen is off, so the CPU and Wi-Fi must stay awake. */
    private fun acquireCastLocks() {
        acquireCastWakeLock()
        if (castWifiLock == null) {
            // The same lock media3 takes for WAKE_MODE_NETWORK. Since Android 14
            // the platform turns it into a LOW_LATENCY lock, which only holds
            // while the app is in the foreground with the screen on, so with the
            // screen off Wi-Fi may enter power save: slower replies to the
            // speaker, but the connection stays. There is no stronger lock to
            // ask for; the partial wake lock keeps the server itself running.
            @Suppress("DEPRECATION")
            castWifiLock = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                ?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Stash:cast")
                ?.apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun releaseCastLocks() {
        castWakeLock?.takeIf { it.isHeld }?.release()
        castWakeLock = null
        castWifiLock?.takeIf { it.isHeld }?.release()
        castWifiLock = null
    }

    /**
     * Reacts to [SleepTimerController.State] changes: posts/updates a quiet
     * status notification while a timer is armed (ticking the remaining
     * minutes every [SLEEP_TIMER_TICK_MS] for a Countdown), and cancels it
     * once disarmed.
     */
    private suspend fun observeSleepTimerState() {
        sleepTimerController.state.collect { state ->
            sleepTimerNotificationJob?.cancel()
            sleepTimerActive = state != SleepTimerController.State.Off
            setCrossfadeHeldForSleep(state == SleepTimerController.State.EndOfTrack)
            updateCustomLayout()
            when (state) {
                is SleepTimerController.State.Countdown -> {
                    sleepTimerNotificationJob = serviceScope.launch {
                        while (isActive) {
                            val now = System.currentTimeMillis()
                            val minutesLeft = ((state.endsAtMs - now) / 60_000L).coerceAtLeast(0) + 1
                            showSleepTimerNotification("Pauses in about $minutesLeft min")
                            if (state.endsAtMs <= now) break
                            delay(SLEEP_TIMER_TICK_MS)
                        }
                    }
                }
                SleepTimerController.State.EndOfTrack -> {
                    showSleepTimerNotification("Pauses when the current track ends")
                }
                SleepTimerController.State.Off -> cancelSleepTimerNotification()
            }
        }
    }

    /** Posts (or refreshes) the low-priority sleep-timer status notification. */
    private fun showSleepTimerNotification(statusText: String) {
        val nm = getSystemService(android.app.NotificationManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
            nm.getNotificationChannel(SLEEP_TIMER_CHANNEL_ID) == null
        ) {
            nm.createNotificationChannel(
                android.app.NotificationChannel(
                    SLEEP_TIMER_CHANNEL_ID,
                    "Sleep timer",
                    android.app.NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val notification = androidx.core.app.NotificationCompat.Builder(this, SLEEP_TIMER_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Sleep timer")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
            .setContentIntent(
                com.stash.core.common.notification.openStashPendingIntent(
                    this, com.stash.core.common.notification.OpenStashRequest.SLEEP_TIMER,
                ),
            )
            .build()
        nm.notify(SLEEP_TIMER_NOTIFICATION_ID, notification)
    }

    /** Cancels the sleep-timer status notification once the timer is disarmed. */
    private fun cancelSleepTimerNotification() {
        getSystemService(android.app.NotificationManager::class.java)
            .cancel(SLEEP_TIMER_NOTIFICATION_ID)
    }

    /**
     * Builds an [ExoPlayer] with Stash's renderer/EQ chain, media-source
     * factory and load control. Used for BOTH crossfade players. Audio focus is
     * `false` (the [CrossfadeEngine] manages focus manually so it follows the
     * master across swaps); becoming-noisy + wake stay on so whichever player is
     * master pauses on unplug and holds the wake lock.
     */
    @OptIn(UnstableApi::class)
    /**
     * HTTP for cloud links (Dropbox temporary link, OneDrive downloadUrl). The link is the
     * credential, so no Authorization header and no logging interceptor; plain
     * DefaultHttpDataSource like the lazy-resolve path.
     */
    private fun cloudHttpDataSource(): androidx.media3.datasource.HttpDataSource =
        androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent("Stash")
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(30_000)
            .createDataSource()

    /**
     * For cloud links that carry a bearer token (Google Drive). OkHttp, not DefaultHttpDataSource:
     * OkHttp drops `Authorization` when a redirect leaves the host, and this client has no
     * interceptors, so the token is never logged.
     */
    private val cloudAuthorizedClient: okhttp3.OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .apply { interceptors().clear(); networkInterceptors().clear() }
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    private fun cloudAuthorizedHttpDataSource(): androidx.media3.datasource.HttpDataSource =
        androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(cloudAuthorizedClient)
            .setUserAgent("Stash")
            .createDataSource()

    private fun buildExoPlayer(
        mediaSourceFactory: StashMediaSourceFactory,
        audioAttributes: AudioAttributes,
    ): ExoPlayer {
        // Each player gets its OWN LoadControl. Media3 forbids two players
        // sharing a LoadControl unless they also share a playback thread —
        // the spare runs on its own thread, so a shared instance throws
        // IllegalStateException on prepare(). Optimised buffer for local music:
        // large buffers kill storage-I/O micro-stutters; low playback
        // thresholds keep start-up snappy.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 30_000,
                /* maxBufferMs = */ 60_000,
                /* bufferForPlaybackMs = */ 1_000,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000,
            )
            .build()
        val renderersFactory = StashRenderersFactory(
            this, eqController, loudnessController, hiResOutputController, tuningController, mainPlayback = true,
            songVolumes = songVolumes,
        )
        val player = ExoPlayer.Builder(this)
            .setRenderersFactory(renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ false)
            .setHandleAudioBecomingNoisy(!hiResOutputController.exclusiveDac.ours)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        // The signal path shows what this player's decoder is fed (codec, bit
        // depth, rate). Per player: the crossfade spare reports its next song
        // early, and only becomes "the source" once its output is audible.
        val session = renderersFactory.outputSession
        // Tuning: each play asks the readings book once, at its first frame, and tells what it settled on.
        session.shift.readings = songReadings
        session.shift.onHeld = tuningController::reportHeld
        // Loudness: each play takes its song's gain once, at its first frame.
        session.level.levels = songLevels
        renderersFactory.onSongReading = { reading -> songReadings.heard(session, session.shift.held, reading) }
        // Each player normalizes its OWN song: the crossfade spare primes the
        // next song (a transition on the spare), so it fades in at that song's
        // level while the master keeps the outgoing song's.
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                updateSessionLoudness(session, mediaItem)
                prepareSongLevels(player)
                prepareSongReadings(player)
            }

            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                // The next song may be another one now (a queue edit, shuffle).
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                    prepareSongLevels(player)
                    prepareSongReadings(player)
                }
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?,
            ) {
                hiResOutputController.onSourceFormat(session, format.toSourceFormat())
            }

            // The decoder's name, for the diagnostics bundle's log tail (#705: which one a phone picked)
            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                android.util.Log.i("StashPlayback", "audio decoder: $decoderName")
            }
        })
        return player
    }

    /**
     * ~250 ms poll driving the crossfade. Each tick [evaluateCrossfade] primes
     * the spare early and fires the fade at the seam. Runs only while the master
     * is playing; the swap callback restarts it against the new master.
     */
    @OptIn(UnstableApi::class)
    /**
     * Starts the arm-poll — but only when crossfade is actually on.
     *
     * Every tick of this loop calls [evaluateCrossfade], whose first act is
     * to return when `!crossfadeEnabled`. That check used to live INSIDE the
     * tick, so a feature that is off by default still woke the service four
     * times a second for the whole of every track, forever, to decide it had
     * nothing to do. The gate belongs around the loop, and this is the one
     * choke point all three call sites (transition, isPlaying, post-swap)
     * route through. Flipping the pref on mid-playback is handled by
     * [onCrossfadeEnabledChanged].
     */
    private fun startCrossfadePoll(player: Player) {
        crossfadePollJob?.cancel()
        crossfadePollJob = null
        if (!crossfadeEnabled) return
        crossfadePollJob = serviceScope.launch {
            while (isActive && player.isPlaying) {
                evaluateCrossfade(player)
                delay(CROSSFADE_POLL_INTERVAL_MS)
            }
        }
    }

    /**
     * Keeps the poll in step with the preference. Turning crossfade on
     * mid-track has to start a poll that [startCrossfadePoll] would have
     * refused to start while it was off; turning it off has to stop the one
     * that is running rather than leaving it spinning until the track ends.
     */
    internal fun onCrossfadeEnabledChanged(enabled: Boolean) {
        val wasEnabled = crossfadeEnabled
        crossfadeEnabled = enabled
        if (enabled == wasEnabled) return
        val master = crossfadeEngine?.masterPlayer
        if (enabled) {
            if (master?.isPlaying == true) startCrossfadePoll(master)
        } else {
            crossfadePollJob?.cancel()
            crossfadePollJob = null
        }
    }

    /** Collector body for the crossfade preference; Listen Together can hold crossfade off without writing it. */
    internal fun onCrossfadePreference(enabled: Boolean) {
        crossfadePrefEnabled = enabled
        onCrossfadeEnabledChanged(crossfadeAllowed())
    }

    /** The preference, unless a Listen Together session, bit-perfect output or an end-of-track sleep timer holds it off. */
    private fun crossfadeAllowed(): Boolean =
        crossfadePrefEnabled && !crossfadeSuspended && !crossfadeHeldForBitPerfect && !crossfadeHeldForSleep

    /** Suspends or restores crossfade for a Listen Together session. */
    internal fun setCrossfadeSuspended(suspended: Boolean) {
        crossfadeSuspended = suspended
        if (suspended) {
            crossfadeEngine?.cancelTransition()
            crossfadePreparedId = null
        }
        onCrossfadeEnabledChanged(crossfadeAllowed())
    }

    /**
     * The DAC Stash's own USB driver played on is gone: pause, as Android does for headphones, or the song would go on
     * over the phone's speaker. Counted as such an unplug, so that plugging it in again resumes.
     */
    private fun onDacLost() {
        if (isCasting) return
        val master = crossfadeEngine?.masterPlayer ?: return
        android.util.Log.i("StashPlayback", "the USB DAC is gone: pausing")
        pausingForDac = true
        try {
            master.playWhenReady = false
        } finally {
            pausingForDac = false
        }
        sessionPlayer.events?.onExternalPause() // a room is told, as for headphones; outside one there is nobody to tell
    }

    /** Holds crossfade off while the output is bit-perfect or on Stash's own USB driver, and restores it after. */
    internal fun setCrossfadeHeldForBitPerfect(held: Boolean) {
        if (held == crossfadeHeldForBitPerfect) return
        crossfadeHeldForBitPerfect = held
        if (held) {
            crossfadeEngine?.cancelTransition()
            crossfadePreparedId = null
        }
        onCrossfadeEnabledChanged(crossfadeAllowed())
    }

    /**
     * Holds crossfade off while an "end of track" sleep timer is armed, and
     * parks the master at the end of its song. With crossfade on, the fade
     * started 6 s from the end under the timer's own fade-out: the next song
     * came in to full volume and the pause landed on it. pauseAtEndOfMediaItems
     * is the backstop for a timer pause that lands a beat late, which would
     * otherwise start the next song.
     */
    internal fun setCrossfadeHeldForSleep(held: Boolean) {
        if (held == crossfadeHeldForSleep) return
        crossfadeHeldForSleep = held
        if (held) {
            crossfadeEngine?.cancelTransition()
            crossfadePreparedId = null
        }
        crossfadeEngine?.masterPlayer?.pauseAtEndOfMediaItems = held
        onCrossfadeEnabledChanged(crossfadeAllowed())
    }

    /** The effective crossfade switch (test view). */
    internal val crossfadeActive: Boolean get() = crossfadeEnabled

    /**
     * One crossfade poll tick. Two phases, both no-ops unless crossfade is on
     * and conditions hold:
     *  - **prepare**: well before the seam (`fade + lead`), prime the spare on
     *    the resolved next item so its readiness is never raced at fire time.
     *  - **fire**: inside the fade window, once the spare is buffered, run the
     *    equal-power fade + role-swap via [CrossfadeEngine.performTransition].
     */
    @OptIn(UnstableApi::class)
    private fun evaluateCrossfade(player: Player) {
        val engine = crossfadeEngine ?: return
        if (!crossfadeEnabled || engine.isTransitioning()) return
        if (player.repeatMode == Player.REPEAT_MODE_ONE) return
        if (player.duration <= 0) return
        // Everything below is wall-clock time, like the fade ramp itself: at 2x the last 6 s of
        // the song are over in 3 s, and a fade timed in song time would cut it off halfway.
        val speed = player.playbackParameters.speed
        val duration = mediaToWallMs(player.duration, speed)
        val fade = crossfadeDurationMs
        if (duration <= 2 * fade) return // skip very short tracks
        val nextIndex = player.nextMediaItemIndex
        if (nextIndex == C.INDEX_UNSET) return
        val nextItem = runCatching { player.getMediaItemAt(nextIndex) }.getOrNull() ?: return
        if (!isNextResolved(nextItem) || tidalApp.wants(nextItem)) return
        val nextId = nextItem.mediaId
        val remaining = mediaToWallMs(player.duration - player.currentPosition, speed)

        // Phase 1 — prime the spare as soon as the next track is resolved and we
        // are in the back stretch of the current one, so a COLD stream has tens
        // of seconds to buffer (not just the few seconds before the seam). This
        // is what makes streaming crossfade reliable.
        if (remaining <= PREPARE_AT_MS && !engine.isPreparedFor(nextItem)) {
            engine.prepareNext(nextItem)
            crossfadePreparedId = nextId
        }

        // Phase 2 — fire only when the spare has buffered at least the fade
        // length ahead, so it can't stall mid-fade (a barely-READY spare
        // glitches on cold streams). Buffer is song time: the fade plays fade × speed of it.
        val fadeMs = crossfadeLengthNow(remaining, fade) ?: return
        if (engine.isPreparedFor(nextItem) && engine.spareBufferedMs() >= wallToMediaMs(fade, speed)) {
            crossfadePollJob?.cancel() // swap restarts the poll on the new master
            engine.performTransition(fadeMs) { newMaster -> onCrossfadeSwap(newMaster) }
        }
    }

    /**
     * Promotes the incoming player to master after a crossfade: re-points the
     * MediaSession, moves [playerListener], re-runs per-track wiring for the new
     * current item, and restarts the polls. Invoked on the main thread by the
     * engine at the end of the fade.
     */
    @OptIn(UnstableApi::class)
    private fun onCrossfadeSwap(newMaster: ExoPlayer) {
        // The spare was primed on its own copy of the slot's item, and the listener moves without an
        // event: the new song is made to show what it plays before the session ever reads it.
        playingAsKeeper.onMaster(newMaster)
        mediaSession?.player = newMaster
        widgetFeed?.follow(newMaster)
        listenedPlayer?.removeListener(playerListener)
        // The same queue on the other player, its shuffle order carried over: not a new queue to shuffle.
        shuffleFromPlayingSong.follow(newMaster)
        newMaster.addListener(playerListener)
        listenedPlayer = newMaster
        // The listener moved without an event: tell the gate the new master's state, or a playing
        // new master looks paused to it and the next unplug would not arm the resume.
        headphoneResumeGate.onPlayerSwapped(newMaster.playWhenReady)
        publishPlayingSong(newMaster)
        crossfadePreparedId = null
        onTrackTransitionForLoudness(newMaster.currentMediaItem)
        updateDiscordPresence(newMaster.currentMediaItem, newMaster.isPlaying)
        updateCustomLayout()
        prefetchOrchestrator.resetSession()
        // Re-read idleness from the NEW master directly: the fade's
        // pauseAtEndOfMediaItems flipped the OLD master's playWhenReady while
        // the listener was still attached to it, and no event fires on the
        // new master until its next state change — without this the shutdown
        // countdown would arm in the middle of audible playback.
        playerIdle.value = isPlayerIdle(newMaster.playWhenReady, newMaster.playbackState)
        if (newMaster.isPlaying) {
            startPrefetchPoll(newMaster)
            startCrossfadePoll(newMaster)
        }
    }

    /**
     * Publishes the master player's idleness into [playerIdle]. Skipped while
     * a crossfade transition is running — the engine deliberately pauses the
     * outgoing player mid-fade, and reading that as "user stopped listening"
     * would arm the shutdown countdown during audible playback.
     * [onCrossfadeSwap] re-reads from the new master once the swap lands.
     */
    private fun refreshPlayerIdle() {
        if (crossfadeEngine?.isTransitioning() == true) return
        val master = activePlayer ?: return
        playerIdle.value = isPlayerIdle(master.playWhenReady, master.playbackState)
    }

    /**
     * Stops the service after the idle timeout. The repository is told first
     * so it releases its MediaController — that binding would otherwise keep
     * a stopped service alive indefinitely. Clients that are still genuinely
     * bound (Android Auto in a moving car) keep the service alive through
     * `stopSelf()` exactly as bindings are meant to; the ticker re-fires and
     * this retries after they unbind.
     *
     * Resume paths from the stopped state are all pre-existing and
     * device-proven: media button / Bluetooth ride `onPlaybackResumption`,
     * and the in-app play button falls back to `resumeLastQueue()` when it
     * finds an empty timeline.
     */
    private fun performIdleStop() {
        // A paused listener, or a host in a long pause, must not drop out of the session (spec §5).
        if (listenTogetherController.active.value) return
        // The remote for a computer: its notification stays while the computer is there (gone after a minute unheard).
        if (computerSession != null) return
        val master = activePlayer
        if (master != null && !isPlayerIdle(master.playWhenReady, master.playbackState)) {
            // Belt and braces: the ticker's view lagged reality somehow.
            return
        }
        // A paused speaker gets CAST_IDLE_STOP_TIMEOUT_MS; the ticker keeps
        // re-firing every IDLE_STOP_TIMEOUT_MS until then.
        if (isCasting && !onTidal) {
            val idleFor = android.os.SystemClock.elapsedRealtime() - (castIdleSinceMs ?: return)
            if (idleFor < CAST_IDLE_STOP_TIMEOUT_MS) return
        }
        android.util.Log.i(
            "StashPlayback",
            "idle-stop: no playback for ${IDLE_STOP_TIMEOUT_MS}ms — stopping service",
        )
        // keepTimelineOrderOn is not cleared here: a play queued on the main looper can undo this
        // stop before the app's controller hears of it, and the app then never asks again. It goes
        // when the app's controller disconnects ([onControllerDisconnected]).
        playbackSessionBus.onServiceStopping()
        // The widget keeps the song, paused; its buttons now start the service again.
        widgetFeed?.stopped()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** [isResolvedForCrossfade], with the stream check's set-aside add-ons. */
    private fun isNextResolved(item: MediaItem): Boolean =
        isResolvedForCrossfade(item) { origin -> addonStreamCheck.isSetAside(origin) }

    /**
     * Tells [playingSongClock] where [player]'s song is (its track id, position, length, speed, and
     * how much sooner the crossfade starts the next one). A placeholder resolved while this song
     * plays is the next song's look-ahead, with the rest of this song to wait in when Tidal is busy
     * ([com.stash.core.media.streaming.BusyLookAhead]). Application thread.
     */
    private fun publishPlayingSong(player: Player) {
        val item = player.currentMediaItem
        val trackId = item?.mediaMetadata?.extras?.getLong(EXTRA_TRACK_ID, 0L)?.takeIf { it != 0L }
            ?: item?.mediaId?.toLongOrNull()
        playingSongClock.publish(
            trackId = trackId,
            positionMs = player.currentPosition,
            durationMs = player.duration,
            playing = player.isPlaying,
            speed = player.playbackParameters.speed,
            joinLeadMs = if (crossfadeEnabled) crossfadeDurationMs else 0L,
        )
        songVolumes.nowPlays(trackId)
    }

    /**
     * Posts a lightweight "Resuming…" foreground notification so a
     * media-button-triggered resumption (started via startForegroundService
     * on a dead process) satisfies the OS ~5s "must call startForeground"
     * deadline even when the current track's stream resolves slowly at play.
     *
     * Reuses Media3's default notification id so the real media notification
     * replaces this placeholder seamlessly once playback starts — no
     * lingering "Resuming…" entry.
     */
    @OptIn(UnstableApi::class)
    private fun showResumingForegroundNotification() {
        val channelId = "stash_playback_resume"
        val nm = getSystemService(android.app.NotificationManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
            nm.getNotificationChannel(channelId) == null
        ) {
            nm.createNotificationChannel(
                android.app.NotificationChannel(
                    channelId,
                    getString(R.string.resuming_channel_name),
                    android.app.NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val notification = androidx.core.app.NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.resuming_notification_title))
            .setOngoing(true)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
            .build()
        val id = androidx.media3.session.DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            startForeground(
                id,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(id, notification)
        }
    }

    /**
     * Cancels any existing prefetch poll and starts a new one that ticks
     * every [PREFETCH_POLL_INTERVAL_MS]. Each tick reads the current
     * playback position and the *next* queue item's mediaId off the
     * player on the main thread, then hands those to
     * [PrefetchOrchestrator.onPlaybackProgress] which decides whether to
     * launch a resolve.
     *
     * The poll runs as long as the player reports `isPlaying = true`.
     * `onIsPlayingChanged(false)` cancels it; `onMediaItemTransition`
     * cancels + restarts it so a new "next" target is picked up
     * immediately after auto-advance.
     */
    @OptIn(UnstableApi::class)
    private fun startPrefetchPoll(player: Player) {
        prefetchPollJob?.cancel()
        prefetchPollJob = serviceScope.launch {
            while (isActive && player.isPlaying) {
                val nextIndex = player.nextMediaItemIndex
                val nextId = if (nextIndex == C.INDEX_UNSET) {
                    null
                } else {
                    runCatching { player.getMediaItemAt(nextIndex) }
                        .getOrNull()
                        ?.mediaId
                        ?.toLongOrNull()
                }
                prefetchOrchestrator.onPlaybackProgress(
                    scope = serviceScope,
                    nextTrackId = nextId,
                    positionMs = player.currentPosition,
                    durationMs = player.duration,
                )
                delay(PREFETCH_POLL_INTERVAL_MS)
            }
        }
    }

    /** The song as Discord was last told it ([discordWords]). */
    private var discordTold: List<String?>? = null

    /**
     * Pushes now-playing state to Discord (no-op if not connected). Only
     * uses artwork already served over http(s) — Stash has no local-art
     * upload path to Discord. A song whose artwork is its cover file on the
     * phone (a downloaded song's, #928) sends its web cover
     * ([com.stash.core.media.EXTRA_REMOTE_ART_URL]); one with none (an import)
     * falls back to the app icon.
     */
    private fun updateDiscordPresence(mediaItem: MediaItem?, isPlaying: Boolean) {
        discordTold = discordWords(mediaItem)
        val metadata = mediaItem?.mediaMetadata
        val title = metadata?.title?.toString().orEmpty()
        if (title.isBlank()) {
            discordRpcCoordinator.updateNowPlaying("", "", "", null, 0L, 0L, isPlaying = false)
            return
        }
        val artist = metadata?.artist?.toString().orEmpty()
        val album = metadata?.albumTitle?.toString().orEmpty()
        val artScheme = metadata?.artworkUri?.scheme?.lowercase()
        val artUrl = metadata?.artworkUri?.toString()
            ?.takeIf { artScheme == "http" || artScheme == "https" }
            ?: metadata?.extras?.getString(com.stash.core.media.EXTRA_REMOTE_ART_URL)
        val master = activePlayer
        val positionMs = master?.currentPosition ?: 0L
        val durationMs = master?.duration?.takeIf { it > 0 } ?: 0L
        discordRpcCoordinator.updateNowPlaying(title, artist, album, artUrl, positionMs, durationMs, isPlaying)
    }

    /**
     * Test-visible per-transition hook for loudness gain. Resolves the
     * media item to a track row (matching the heart-button's
     * `mediaId.toLongOrNull()` convention) and pushes the computed gain
     * to [LoudnessController]: from its own measurement, else from what the
     * service of its stream says ([songLevels]) while the listener has streamed
     * songs evened out, else 0 dB, the safe bypass.
     * No-ops when the id can't be parsed, or when there is neither a row nor
     * a stream that says how loud it is.
     *
     * This is what the app knows of the song's gain (the sound's path as shown);
     * what a player plays by is its own [com.stash.core.media.equalizer.SongLevelHold].
     *
     * Visibility is `internal` so unit tests can invoke the hook directly
     * without booting a full [MediaLibraryService] / [ExoPlayer].
     */
    internal fun onTrackTransitionForLoudness(mediaItem: MediaItem?) {
        val trackId = mediaItem?.mediaId?.toLongOrNull() ?: return
        serviceScope.launch {
            if (!songLevels.read(trackId) && !songLevels.isStated(trackId)) return@launch
            val gain = songLevels.gain(mediaItem.mediaId) ?: return@launch
            loudnessController.setCurrentTrackGain(gain.heardDb(loudnessController.state.value.streams))
        }
    }

    /**
     * How loud the songs about to play are, known before their first frames
     * ([com.stash.core.media.equalizer.SongLevelHold] takes it there, once per play).
     */
    internal val songLevels: com.stash.core.media.equalizer.SongLevelBook by lazy {
        com.stash.core.media.equalizer.SongLevelBook(
            log = { android.util.Log.i("SongLevel", it) },
            row = { trackId ->
                trackDao.getById(trackId)?.let { com.stash.core.media.equalizer.MeasuredLevel(it.loudnessLufs, it.truePeakDbfs) }
            },
        )
    }

    /** Reads how loud [player]'s current song and the one after it are, so their first frames find the answer waiting. */
    private fun prepareSongLevels(player: Player) {
        val next = player.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET }?.let(player::getMediaItemAt)
        for (item in listOfNotNull(player.currentMediaItem, next)) {
            val trackId = item.mediaId.toLongOrNull() ?: continue
            // A Listen Together item plays the host's recording: nothing said of the row is about it.
            if (com.stash.core.media.output.songKeyOf(item) != item.mediaId) continue
            when (item.localConfiguration?.uri?.scheme?.lowercase()) {
                // A placeholder: said when its stream is picked ([onStreamLevel]).
                com.stash.core.media.streaming.STASH_RESOLVE_SCHEME, null -> Unit
                // A stream's own address carries what its service said.
                "http", "https" -> songLevels.heard(trackId, com.stash.core.media.streaming.StreamStamp.levelOn(item.mediaMetadata.extras))
                // A file: only its own measurement says.
                else -> songLevels.heard(trackId, null)
            }
            serviceScope.launch { songLevels.read(trackId) }
        }
    }

    /** The stream picked for [trackId] is [level] loud by its service's word (null: it doesn't say, or it is a file). Any thread. */
    private fun onStreamLevel(trackId: Long, level: com.stash.core.model.StatedLevel?) {
        songLevels.heard(trackId, level)
        if (level == null) return
        // The song that is up now was looked up before its stream was found: what shows the sound's path hears of it too.
        serviceScope.launch {
            val playing = crossfadeEngine?.masterPlayer?.currentMediaItem ?: return@launch
            if (playing.mediaId == trackId.toString()) onTrackTransitionForLoudness(playing)
        }
    }

    /** Looks up [mediaItem]'s measured loudness and sets it as [session]'s own gain (0 dB when unmeasured or unknown). */
    private fun updateSessionLoudness(
        session: com.stash.core.media.output.OutputSession,
        mediaItem: MediaItem?,
    ) {
        val trackId = mediaItem?.mediaId?.toLongOrNull()
        if (trackId == null) {
            session.trackGainDb = 0f
            return
        }
        serviceScope.launch {
            val track = trackDao.getById(trackId)
            session.trackGainDb = if (track == null) 0f else computeGain(track.loudnessLufs, track.truePeakDbfs)
        }
    }

    // ---- Tuning: what each song reads as, known before its first frame ----
    // Kept apart from the rest of the service: nothing below touches what is shown as playing.

    @Inject lateinit var streamQualityPolicy: com.stash.core.media.streaming.StreamQualityPolicy

    /**
     * The readings each play asks once, at its first frame ([com.stash.core.media.tuning.SongShiftHold]); see
     * [com.stash.core.media.tuning.SongReadingBook] for where they come from and
     * [com.stash.core.media.tuning.SongPieces] for what is measured ahead, and when it isn't.
     */
    private val songReadings: com.stash.core.media.tuning.SongReadingBook by lazy {
        val pieces = com.stash.core.media.tuning.SongPieces(
            song = { trackId ->
                trackDao.getById(trackId)?.let { com.stash.core.media.tuning.SongPieces.Song(it.filePath, it.durationMs.takeIf { ms -> ms > 0 }) }
            },
            streamOf = streamUrlCache::get,
            streamFound = streamUrlCache.found,
            streamingAllowed = ::streamAllowedNow,
            dataSaver = { streamQualityPolicy.dataSaverApplies() },
            metered = { streamQualityPolicy.isMetered() },
            tuningOn = tuningController::isRetuned,
            measureFile = { path, durationMs -> songTunings.measureFilePiece(path, durationMs)?.let { com.stash.core.media.tuning.SongReadingBook.Piece(it.cents, it.confidence) } },
            measureStream = { url, durationMs -> songTunings.measureStreamPiece(url, durationMs)?.let { com.stash.core.media.tuning.SongReadingBook.Piece(it.cents, it.confidence) } },
            measureWholeFile = { trackId -> songTunings.measureSoon(trackId) },
        )
        com.stash.core.media.tuning.SongReadingBook(
            scope = serviceScope,
            io = kotlinx.coroutines.Dispatchers.IO,
            rowTuning = songTunings::observe,
            notes = com.stash.core.media.tuning.SongReadingNotes.of(this),
            piece = pieces::measure,
            storeOnRow = { trackId, cents, confidence ->
                // A row that already has a measurement keeps it: the whole file's reading beats a minute's.
                if (trackDao.getById(trackId) == null) false
                else {
                    trackDao.updateTuningIfUnmeasured(trackId, cents, confidence, System.currentTimeMillis())
                    true
                }
            },
            log = { android.util.Log.i("TuningMonitor", it) },
        )
    }

    /**
     * Starts finding out what [player]'s current song and the one after it read as, so their first frames find
     * the answer waiting. Only while music is retuned: at standard pitch nothing is asked, read or fetched.
     */
    private fun prepareSongReadings(player: Player) {
        if (!tuningController.isRetuned()) return
        val next = player.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET }?.let(player::getMediaItemAt)
        songReadings.prepare(listOfNotNull(player.currentMediaItem, next).map { com.stash.core.media.output.songKeyOf(it) })
    }

    private var lastTrackId: Long? = null
    private var lastIsLiked: Boolean = false
    @Volatile private var sleepTimerActive: Boolean = false

    /**
     * Updates the MediaSession custom layout with the heart, shuffle, and repeat icons.
     * Starts a database observer for the current track's like state. For player-state
     * changes (repeat/shuffle) on the same track, it refreshes the layout using the
     * last known like state to avoid redundant DB observer restarts.
     */
    @OptIn(UnstableApi::class)
    private fun updateCustomLayout() {
        val session = mediaSession ?: return
        val player = session.player
        val mediaItem = player.currentMediaItem
        val trackId = mediaItem?.mediaId?.toLongOrNull()
        val youtubeId = mediaItem?.mediaMetadata?.extras?.getString(EXTRA_TRACK_YOUTUBE_ID)

        if (trackId == null) {
            likeObserverJob?.cancel()
            lastTrackId = null
            lastIsLiked = false
            session.setCustomLayout(ImmutableList.of())
            return
        }

        if (trackId != lastTrackId && com.stash.core.model.isScannedTrackId(trackId)) {
            // An All Songs file can't be liked: no heart, so nothing to observe.
            likeObserverJob?.cancel()
            lastTrackId = trackId
            lastIsLiked = false
            pushLayout(session, player, false)
            return
        }

        if (trackId != lastTrackId) {
            likeObserverJob?.cancel()
            lastTrackId = trackId
            // Reset liked state and push an initial layout immediately for the new track.
            // This prevents the previous track's heart state from lingering until the
            // DB observer emits for the first time.
            lastIsLiked = false
            pushLayout(session, player, false)

            likeObserverJob = serviceScope.launch {
                // The id-keyed observer doesn't match streaming-engine
                // synthetic ids; fall back to youtube_id so the heart
                // tracks Room's truth even for stream-only tracks. The
                // service stays in sync with Now Playing's optimistic
                // flip because `MusicRepository.ensureTrackPersisted`
                // writes a row with the same `youtube_id` on like.
                val likeFlow = trackDao.observeLikeState(trackId)
                    .flatMapLatest { state ->
                        if (state != null || youtubeId.isNullOrBlank()) flowOf(state)
                        else trackDao.observeLikeStateByYoutubeId(youtubeId)
                    }
                likeFlow.collect { state ->
                    val isLiked = state?.stashLikedAt != null
                    if (isLiked != lastIsLiked) {
                        lastIsLiked = isLiked
                        pushLayout(session, player, lastIsLiked)
                    }
                }
            }
        } else {
            pushLayout(session, player, lastIsLiked)
        }
    }

    @OptIn(UnstableApi::class)
    private fun pushLayout(session: MediaSession, player: Player, isLiked: Boolean) {
        val together = if (::listenTogetherController.isInitialized) listenTogetherController.state.value else null
        // An All Songs file is never liked (it has no library row), so it gets no heart.
        val likeable = player.currentMediaItem?.mediaId?.toLongOrNull()
            ?.let { com.stash.core.model.isScannedTrackId(it) } != true
        val buttons = mutableListOf<CommandButton>()
        when {
            // A listener's notification shows only Leave (spec §5); repeat does nothing in a one-song session.
            together is com.stash.core.media.listen.ListenTogetherState.InRoom && !together.isHost ->
                buttons.add(buildLeaveSessionButton())
            together is com.stash.core.media.listen.ListenTogetherState.InRoom -> {
                if (likeable) buttons.add(buildLikeButton(isLiked))
                // A station's session is never handed on: its host's Leave ends it, so the button says so.
                buttons.add(buildLeaveSessionButton(ends = together.session != null))
            }
            else -> {
                if (likeable) buttons.add(buildLikeButton(isLiked))
                buttons.add(buildRepeatButton(player.repeatMode))
            }
        }
        if (carLyrics.connected) buttons.add(buildCarLyricsButton())
        if (sleepTimerActive) buttons.add(buildStopSleepTimerButton())
        session.setCustomLayout(ImmutableList.copyOf(buttons))
    }

    @OptIn(UnstableApi::class)
    private fun buildLeaveSessionButton(ends: Boolean = false): CommandButton = CommandButton.Builder()
        .setDisplayName(if (ends) "End session" else "Leave session")
        .setIconResId(R.drawable.ic_listen_leave)
        .setSessionCommand(SessionCommand(COMMAND_LEAVE_SESSION, android.os.Bundle.EMPTY))
        .build()

    @OptIn(UnstableApi::class)
    private fun buildCarLyricsButton(): CommandButton = CommandButton.Builder()
        .setDisplayName(if (carLyrics.enabled) "Hide lyrics" else "Show lyrics")
        .setIconResId(R.drawable.ic_car_lyrics)
        .setSessionCommand(SessionCommand(COMMAND_TOGGLE_CAR_LYRICS, android.os.Bundle.EMPTY))
        .build()

    @OptIn(UnstableApi::class)
    private fun buildStopSleepTimerButton(): CommandButton {
        return CommandButton.Builder()
            .setDisplayName("Stop timer")
            .setIconResId(R.drawable.ic_timer_off)
            .setSessionCommand(
                SessionCommand(COMMAND_STOP_SLEEP_TIMER, android.os.Bundle.EMPTY),
            )
            .build()
    }

    @OptIn(UnstableApi::class)
    private fun buildRepeatButton(repeatMode: Int): CommandButton {
        val iconRes = when (repeatMode) {
            Player.REPEAT_MODE_OFF -> R.drawable.ic_repeat_off
            Player.REPEAT_MODE_ONE -> R.drawable.ic_repeat_one
            else -> R.drawable.ic_repeat
        }
        val displayNameRes = when (repeatMode) {
            Player.REPEAT_MODE_OFF -> R.string.notification_action_repeat_off
            Player.REPEAT_MODE_ALL -> R.string.notification_action_repeat_all
            Player.REPEAT_MODE_ONE -> R.string.notification_action_repeat_one
            else -> R.string.notification_action_repeat_off
        }
        return CommandButton.Builder()
            .setDisplayName(getString(displayNameRes))
            .setIconResId(iconRes)
            .setSessionCommand(
                SessionCommand(COMMAND_CYCLE_REPEAT, android.os.Bundle.EMPTY),
            )
            .build()
    }

    @OptIn(UnstableApi::class)
    private fun buildLikeButton(isLiked: Boolean): CommandButton {
        val iconRes = if (isLiked) {
            R.drawable.ic_like_added
        } else {
            R.drawable.ic_like_add
        }
        val displayNameRes = if (isLiked) {
            R.string.notification_action_unlike
        } else {
            R.string.notification_action_like
        }
        return CommandButton.Builder()
            .setDisplayName(getString(displayNameRes))
            .setIconResId(iconRes)
            .setSessionCommand(
                SessionCommand(COMMAND_TOGGLE_LIKE, android.os.Bundle.EMPTY),
            )
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaSession
    }

    /**
     * A home screen widget Next that has to start playback arrives as a Play media button carrying
     * [com.stash.core.media.widget.WidgetMediaIntents.EXTRA_SKIP_FIRST] (see WidgetControls): skip one
     * song here, then let Media3 handle the Play key as usual (it posts that work to the main
     * thread, so the skip lands first). With nothing loaded (the service was stopped), the skip is
     * left for onPlaybackResumption, which the Play key triggers.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (com.stash.core.media.widget.WidgetMediaIntents.isSkipFirst(intent)) {
            val player = mediaSession?.player
            if (player != null && player.mediaItemCount > 0) {
                if (player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT)) player.seekToNext()
            } else {
                resumeSkipPending = true
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    /**
     * During a session, or while casting, the notification stays in the foreground even while paused (spec §5;
     * cast spec §3: a frozen process can't serve the speaker its next song). The ceiling: Android 16
     * still demotes a media service paused for 10 minutes (system `setFgsInactiveLocked`; device test 2026-09-25)
     * and Media3 can't restart it from the background, so a long pause holds only while the process lives. Play from
     * the notification or a media button is exempt and brings the foreground back.
     */
    @OptIn(UnstableApi::class)
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        // While the computer's session shows, it has the notification: the phone's (paused) one would only fight it for the slot.
        val computer = computerSession
        if (computer != null && session !== computer) return
        val inSession = ::listenTogetherController.isInitialized && listenTogetherController.active.value
        super.onUpdateNotification(session, startInForegroundRequired || inSession || (isCasting && !onTidal))
    }

    @OptIn(UnstableApi::class)
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (listenTogetherController.active.value) return // swiping the app away doesn't leave the session
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        // Quiet exit: shutdown() ends the session WITHOUT sessionEnds, so PlayerRepositoryImpl doesn't restore
        // the queue into (and possibly restart) this dying service. The next launch's cold-start restore
        // brings the user's queue back; it was never saved over during the session.
        listenTogetherSession?.shutdown()
        listenTogetherSession = null
        if (::listenTogetherController.isInitialized) listenTogetherController.serviceAttached = false
        // Idempotent with performIdleStop's signal; covers every OTHER death
        // path (swipe-away, system kill) so the repo never holds a controller
        // for a session that no longer exists.
        playbackSessionBus.onServiceStopping()
        // Idempotent with performIdleStop's; covers swipe-away and every other exit.
        widgetFeed?.stopped()
        widgetFeed?.release()
        widgetFeed = null
        likeObserverJob?.cancel()
        if (::handoffPublisher.isInitialized) handoffPublisher.stop()
        headphoneConnectionObserver?.release()
        headphoneConnectionObserver = null
        prefetchPollJob?.cancel()
        crossfadePollJob?.cancel()
        sleepTimerNotificationJob?.cancel()
        cancelSleepTimerNotification()
        if (::hiResOutputController.isInitialized) {
            // The controller outlives this service: never leave a session's bit-perfect hold behind
            // (shutdown() above normally clears it through exitSession).
            hiResOutputController.setBitPerfectHeld(false)
            hiResOutputController.exclusiveDac.followOurs(null)
            // Hand the USB DAC back to Android's defaults when Stash stops playing.
            hiResOutputController.releaseAll()
        }
        listenedPlayer?.removeListener(playerListener)
        listenedPlayer = null
        // The speaker would play out its one song and stop; end the cast cleanly instead. A browser is told to let go (it pauses);
        // a web session is never resumed, the phone resumes locally as ever (spec 2026-11-03 §2.3).
        destroying = true
        if (isCasting) {
            if (castKind == CastKind.BROWSER) {
                browserOutputs.end(com.stash.core.media.cast.BrowserOutputs.Stop.SERVICE)
            } else if (castKind == CastKind.SPEAKER) {
                castDevices.disconnect()
            }
        }
        letGoOfTidal()
        castServer?.stop()
        castDashFiles?.clear()
        releaseCastLocks()
        closeComputerSession()
        serviceScope.cancel()
        // Release the session before the players; the engine owns BOTH players.
        mediaSession?.release()
        crossfadeEngine?.release()
        crossfadeEngine = null
        playingSongClock.clear()
        mediaSession = null
        super.onDestroy()
    }

    /**
     * Resolves the Room PK for a Like-toggle from MediaSession state ([LikeTargetResolver]: the
     * `mediaId` may be a streaming-engine synthetic id that isn't a `tracks` row).
     *
     * @return the real `tracks.id` to use; never returns a synthetic id.
     * @throws IllegalStateException when no identity info is recoverable
     *   from the MediaItem (i.e. neither a real candidate id nor a
     *   youtubeId / title / artist that maps to one).
     */
    private suspend fun resolveTrackIdForLike(
        candidateId: Long,
        youtubeId: String?,
        metadata: MediaMetadata,
    ): Long = likeTargetResolver.resolve(
        candidateId = candidateId,
        youtubeId = youtubeId,
        // The row's words: a like names the song, not the catalog title it may be showing.
        title = com.stash.core.media.streaming.PlayingAs.rowTitle(metadata)?.toString().orEmpty(),
        artist = com.stash.core.media.streaming.PlayingAs.rowArtist(metadata)?.toString().orEmpty(),
        album = com.stash.core.media.streaming.PlayingAs.rowAlbum(metadata)?.toString().orEmpty(),
        albumArtist = metadata.albumArtist?.toString().orEmpty(),
    )

    private val sessionPlayer = ServiceSessionPlayer()

    /** The Listen Together engine's hands on the master player (spec §5 "New player abilities"). Main thread. */
    @OptIn(UnstableApi::class)
    private inner class ServiceSessionPlayer : com.stash.core.media.listen.SessionPlayer {
        // Crossfade is suspended for the whole session, so the master never swaps under us.
        private val master: ExoPlayer get() = checkNotNull(crossfadeEngine).masterPlayer
        override var events: com.stash.core.media.listen.SessionPlayerEvents? = null

        override fun userQueue(): com.stash.core.media.listen.UserQueue {
            val m = master
            val timeline = m.currentTimeline
            // Upcoming songs in play order (shuffle included), as the user would have heard them.
            val upcoming = if (timeline.isEmpty) emptyList() else buildList {
                var i = m.currentMediaItemIndex
                while (size < 200) {
                    i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, m.shuffleModeEnabled)
                    if (i == C.INDEX_UNSET) break
                    add(m.getMediaItemAt(i))
                }
            }
            return com.stash.core.media.listen.UserQueue(m.currentMediaItem, upcoming, m.currentPosition.coerceAtLeast(0))
        }

        override suspend fun saveUserPosition() {
            // The queue ids are already saved on every change; only the position may lag, by up to 5 s.
            val saved = playbackStateStore.getLastPlaybackState() ?: return
            val m = master
            val currentId = m.currentMediaItem?.mediaMetadata?.extras?.getLong(EXTRA_TRACK_ID, -1L) ?: return
            if (currentId == saved.trackId) {
                playbackStateStore.savePosition(saved.trackId, m.currentPosition.coerceAtLeast(0), saved.queueIndex)
            }
        }

        override fun enterSession(isHost: Boolean, interceptor: com.stash.core.media.listen.SessionInterceptor) {
            // Cast and Listen Together exclude each other (cast spec §3): the session takes the player back first. A browser too.
            if (isCasting) {
                val kind = castKind
                exitCast()
                if (kind == CastKind.BROWSER) {
                    browserOutputs.end(com.stash.core.media.cast.BrowserOutputs.Stop.LISTEN_TOGETHER)
                } else if (kind == CastKind.SPEAKER) {
                    castDevices.disconnect()
                }
            }
            setCrossfadeSuspended(true)
            // Drift correction nudges the speed all session long, and bit-perfect only holds at 1x:
            // each nudge would rebuild the stream (see HiResOutputController.setBitPerfectHeld).
            hiResOutputController.setBitPerfectHeld(true)
            val m = master
            // The session player holds one song, and the room decides what comes next (spec §4).
            m.repeatMode = Player.REPEAT_MODE_OFF
            m.shuffleModeEnabled = false
            val wrapper = togetherPlayer?.also { it.rewrap(m) }
                ?: com.stash.core.media.listen.ListenTogetherPlayer(m).also { togetherPlayer = it }
            wrapper.configure(isHost, interceptor)
            if (togetherListener == null) { // entering the session, not a role change
                // The room plays at 1x and drift correction steers the speed from here, so a sped-up
                // song mustn't carry in. (Here, not through the controller, whose command could land
                // after the wrapper below, which ignores it.)
                m.setPlaybackSpeed(1f)
                // A listener waits for the room's first load: never show the user's own song meanwhile.
                // The session has already saved its position, and saves are gated while active.
                // A live station isn't a song a host can bring along either: it ends here.
                if (!isHost || m.currentMediaItem?.isBroadcast == true) { m.stop(); m.clearMediaItems() }
                togetherListener = object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        when (playbackState) {
                            Player.STATE_READY -> events?.onReady()
                            Player.STATE_BUFFERING -> events?.onBuffering()
                            Player.STATE_ENDED -> events?.onEnded()
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        events?.onError()
                    }

                    // Pauses that bypass ListenTogetherPlayer. Unplugging headphones is ExoPlayer's own
                    // setHandleAudioBecomingNoisy(true), reported as AUDIO_BECOMING_NOISY. Audio focus is NOT
                    // ExoPlayer's here: both players build with handleAudioFocus = false and CrossfadeEngine
                    // handles focus by hand, setting playWhenReady directly, so a call's pause and the
                    // self-resume after a transient loss both arrive as USER_REQUEST. Those come through
                    // CrossfadeEngine.onFocusPause and onFocusResume (wired in onCreate) instead.
                    // AUDIO_FOCUS_LOSS is kept so the pause is still caught if ExoPlayer ever owns focus.
                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        if (!playWhenReady && (
                                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY ||
                                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
                        ) events?.onExternalPause()
                    }
                }.also { m.addListener(it) }
            }
            mediaSession?.player = wrapper
            widgetFeed?.follow(wrapper)
            // Keep the notification (and so the foreground service) even while the one song is idle or failed.
            setShowNotificationForIdlePlayer(androidx.media3.session.MediaSessionService.SHOW_NOTIFICATION_FOR_IDLE_PLAYER_ALWAYS)
            updateCustomLayout()
            triggerNotificationUpdate()
        }

        override fun exitSession() {
            val m = master
            togetherListener?.let { m.removeListener(it) }
            togetherListener = null
            togetherPlayer?.configure(isHost = false, interceptor = null)
            // Empty the player BEFORE the MediaSession gets the bare ExoPlayer back: controllers must never
            // see the session's song as the user's queue (PlayerRepositoryImpl would save it over theirs).
            m.setPlaybackSpeed(1f)
            m.playWhenReady = false // the restored queue must come back paused, never auto-playing
            m.stop()
            m.clearMediaItems() // PlayerRepositoryImpl puts the user's own queue back on sessionEnds
            mediaSession?.player = m
            widgetFeed?.follow(m)
            setCrossfadeSuspended(false)
            hiResOutputController.setBitPerfectHeld(false)
            setShowNotificationForIdlePlayer(androidx.media3.session.MediaSessionService.SHOW_NOTIFICATION_FOR_IDLE_PLAYER_AFTER_STOP_OR_ERROR)
            updateCustomLayout()
            triggerNotificationUpdate()
        }

        override fun load(item: MediaItem, positionMs: Long) {
            val m = master
            m.playWhenReady = false
            m.setMediaItem(item, positionMs)
            m.prepare()
        }

        override fun seekTo(positionMs: Long) = master.seekTo(positionMs)
        override fun play() = master.play()
        override fun pause() = master.pause()

        /** Player.setPlaybackSpeed keeps pitch at 1, so Sonic time-stretches (spec §4). */
        override fun setSpeed(speed: Float) = master.setPlaybackSpeed(speed)

        /** What the MediaSession's controllers read as playWhenReady: the room's, not the held-paused master's. */
        override fun setPlayIntent(playing: Boolean) { togetherPlayer?.setPlayIntent(playing) }

        override val positionMs: Long get() = master.currentPosition
        override val durationMs: Long? get() = master.duration.takeIf { it != C.TIME_UNSET && it > 0 }
        override val ended: Boolean get() = master.playbackState == Player.STATE_ENDED
    }

    /**
     * Headphones came back and the setting is on ([HeadphoneConnectionObserver] checked it just
     * before calling, on this main thread). Every input is read here in one go, so nothing can
     * change between the check and the play.
     */
    private fun onHeadphonesConnected() {
        val player = mediaSession?.player ?: return
        // No AudioManager reads as "in a call": better a missed resume than music over a call.
        val audioManager = getSystemService(android.media.AudioManager::class.java)
        val shouldResume = headphoneResumeGate.shouldResume(
            hasActiveCall = audioManager?.mode != android.media.AudioManager.MODE_NORMAL,
            isInListenTogether = ::listenTogetherController.isInitialized && listenTogetherController.active.value,
            isCasting = isCasting && !onTidal, // Tidal plays on this phone, through the same headphones
            hasMediaItems = player.mediaItemCount > 0,
            playWhenReady = player.playWhenReady,
        )
        if (!shouldResume) return
        headphoneResumeGate.onResumeTriggered()
        if (player.playbackState == Player.STATE_IDLE) {
            player.prepare()
        }
        player.play()
        // Clears a pending focus-loss self-resume, as a play from the notification does.
        crossfadeEngine?.onPlayPauseRequested()
    }

    // ---- MediaLibrarySession.Callback ----

    private inner class StashSessionCallback : MediaLibrarySession.Callback {

        /**
         * A headphone or Bluetooth button while the notification shows a computer this phone is the remote for: Android hands it
         * to the phone's own session (the one that last played sound), but the listener means the music they hear, so it goes to
         * the computer. Everything else is Media3's.
         */
        @OptIn(UnstableApi::class)
        override fun onMediaButtonEvent(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            intent: Intent,
        ): Boolean {
            val player = computerPlayer?.takeIf { computerSession != null }
                ?: return super.onMediaButtonEvent(session, controllerInfo, intent)
            val event = androidx.core.content.IntentCompat.getParcelableExtra(
                intent, Intent.EXTRA_KEY_EVENT, android.view.KeyEvent::class.java,
            ) ?: return super.onMediaButtonEvent(session, controllerInfo, intent)
            val handled = computerButton(event.keyCode)
            if (!handled) return super.onMediaButtonEvent(session, controllerInfo, intent)
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                when (event.keyCode) {
                    android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> player.play()
                    android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, android.view.KeyEvent.KEYCODE_MEDIA_STOP -> player.pause()
                    android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> player.seekToNext()
                    android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> player.seekToPrevious()
                    else -> if (player.playWhenReady) player.pause() else player.play() // play/pause, the headset's one button
                }
            }
            return true
        }

        @OptIn(UnstableApi::class)
        private suspend fun resolveMediaItem(item: MediaItem, controller: MediaSession.ControllerInfo): MediaItem {
            // A local URI (file, content, android.resource) is opened with Stash's
            // own file access and SAF grants. The library service is exported, so
            // any installed app can bind it and hand one over: only a trusted
            // controller (this app, the system, apps the user granted media
            // control or notification access) may have Stash open one.
            val trusted = controller.isTrusted
            val uri = item.localConfiguration?.uri

            // 1. If it's already a fully resolved item (has URI), use it
            // A stash-cloud:// URI names a file in the user's own cloud account: like a local
            // file, only a trusted controller may hand one over (others go through the DB below).
            val scheme = uri?.scheme?.lowercase()
            if (uri != null && (trusted || (scheme !in LOCAL_URI_SCHEMES && scheme != com.stash.core.model.STASH_CLOUD_SCHEME))) {
                return item
            }

            // 2. If it's a library item (has mediaId), resolve it from DB.
            // Downloaded tracks get their file URI; stream tracks get a
            // stash-resolve:// placeholder resolved just-in-time by
            // LazyResolvingDataSource (Android Auto taps never pass through
            // PlayerRepositoryImpl, so nothing is "pre-resolved upstream" —
            // the old absent-URI fallthrough was why car taps didn't play).
            val trackId = item.mediaId.toLongOrNull()
            if (trackId != null) {
                val track = trackDao.getById(trackId)
                if (track != null) {
                    return track.toAutoMediaItem(mediaId = item.mediaId)
                }
            }

            // 3. Fallback to request metadata URI (with security check; trusted
            // controllers only, see above)
            val requestUri = item.requestMetadata.mediaUri
            if (requestUri != null && trusted) {
                val scheme = requestUri.scheme
                if (scheme == "file" || scheme == "android.resource" || scheme == "content") {
                    return item.buildUpon().setUri(requestUri).build()
                }
            }

            // An untrusted controller's local URI is dropped, never opened.
            return if (uri != null) item.buildUpon().setUri(null as android.net.Uri?).build() else item
        }

        @OptIn(UnstableApi::class)
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            // A tapped lyric line seeks the current song; the queue is left as it is.
            val lineId = mediaItems.singleOrNull()?.mediaId
            if (lineId != null && lineId.startsWith(CarLyrics.LINE_PREFIX)) {
                lineId.removePrefix(CarLyrics.LINE_PREFIX).substringBefore('_').toLongOrNull()?.let {
                    mediaSession.player.seekTo(carLyrics.seekPositionFor(it))
                }
                return Futures.immediateFailedFuture(UnsupportedOperationException("lyric line"))
            }
            crossfadeEngine?.cancelTransition()
            crossfadePreparedId = null
            // A queue set by another controller (the car, a media button) is not the app's big queue:
            // its shuffle is Media3's own again. The app asks for it again with each big queue it sets.
            if (controller.packageName != packageName) {
                keepTimelineOrderOn = false
                keepTimelineOrderOwner = null
            }
            return serviceScope.future {
                if (mediaItems.size == 1 && mediaItems[0].mediaId.startsWith(SHUFFLE_PLAY_PREFIX)) {
                    val tracks = shuffleSourceTracks(mediaItems[0].mediaId)
                    if (tracks != null) {
                        // A window of the shuffle, as the app holds a big queue (QUEUE_WINDOW_SIZE).
                        val items = tracks.shuffled().take(com.stash.core.media.QUEUE_WINDOW_SIZE).map { it.toAutoMediaItem() }

                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                            mediaSession.player.shuffleModeEnabled = true
                        }

                        return@future MediaSession.MediaItemsWithStartPosition(
                            items,
                            0,
                            C.TIME_UNSET
                        )
                    }
                }
                // Browse-tap on a playlist/recently-added child (#154/#173):
                // the mediaId carries its parent, so rebuild the whole parent
                // as the queue, starting at the tapped track — mirroring the
                // SHUFFLE_PLAY_ expansion above, but in order and unshuffled.
                if (mediaItems.size == 1) {
                    val parsed = AutoBrowseQueue.parse(mediaItems[0].mediaId)
                    if (parsed != null) {
                        val plan = AutoBrowseQueue.queuePlan(
                            tracksForBrowseParent(parsed.parentId),
                            tappedTrackId = parsed.trackId,
                        )
                        if (plan.tracks.isNotEmpty()) {
                            val items = plan.tracks.map { it.toAutoMediaItem() }
                            // An explicit in-order tap means in-order playback;
                            // shuffle stays reachable via the Shuffle Play entry.
                            kotlinx.coroutines.withContext(Dispatchers.Main) {
                                mediaSession.player.shuffleModeEnabled = false
                            }
                            return@future MediaSession.MediaItemsWithStartPosition(
                                items,
                                plan.startIndex,
                                C.TIME_UNSET,
                            )
                        }
                    }
                }
                val resolvedItems = mediaItems.map { resolveMediaItem(it, controller) }
                MediaSession.MediaItemsWithStartPosition(resolvedItems, startIndex, startPositionMs)
            }
        }

        /**
         * Loads the track list backing an Auto browse parent id — the same
         * rows (and order) `onGetChildren` listed for it.
         */
        private suspend fun tracksForBrowseParent(parentId: String): List<TrackEntity> =
            when {
                parentId.startsWith(PLAYLIST_PREFIX) ->
                    parentId.removePrefix(PLAYLIST_PREFIX).toLongOrNull()
                        ?.let { autoTracksOf(it) }
                        // Same predicate as onGetChildren so the queue built
                        // from a tap matches the rows the car listed.
                        ?.filter { it.isPlayableInAuto() }
                        ?: emptyList()
                parentId == LIKED_ID -> likedTracksForAuto()
                parentId == RECENTLY_ADDED_ID -> trackDao.getRecentlyAdded(20).first()
                else -> emptyList()
            }

        /**
         * The car's ONE "Liked Songs" entry: every likes playlist the car lists
         * (in-app likes + each synced likes list) merged, newest like first —
         * the Library's Liked tab in the car. The first head-unit test of #251
         * saw two "Liked Songs" rows because both playlists carry that name.
         */
        private suspend fun likedTracksForAuto(): List<TrackEntity> {
            val liked = playlistDao.getAllVisible(includeStreamable = false).first()
                .filter { it.isLikedPlaylist() }
            return mergeLikedForAuto(liked.map { playlistDao.getTracksForPlaylist(it.id) })
                .filter { it.isPlayableInAuto() }
        }

        /** Tracks behind a SHUFFLE_PLAY_ id — the merged likes or one playlist; null for a foreign id. */
        private suspend fun shuffleSourceTracks(mediaId: String): List<TrackEntity>? {
            val key = mediaId.removePrefix(SHUFFLE_PLAY_PREFIX)
            if (key == LIKED_ID) return likedTracksForAuto()
            val playlistId = key.toLongOrNull() ?: return null
            // isPlayableInAuto, NOT the bare is_streamable flag:
            // never-checked synced rows must play (see AutoBrowse.kt).
            return autoTracksOf(playlistId).filter { it.isPlayableInAuto() }
        }

        /**
         * A playlist's rows for the car, in order; a saved album's one per song
         * ([oneRowPerSongForAuto]), as its page lists them. Every surface that lists or
         * queues a playlist reads this, so a tap queues exactly the rows the car showed.
         */
        private suspend fun autoTracksOf(playlistId: Long): List<TrackEntity> =
            oneRowPerSongForAuto(
                playlistDao.getTracksForPlaylist(playlistId),
                playlistDao.observeSavedAlbumSlots(playlistId).first(),
            )

        private fun mixesRootItem(): MediaItem = MediaItem.Builder()
            .setMediaId(MIXES_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Mixes")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .build(),
            )
            .build()

        /** A playlist's or a mix's row in its tab. */
        private fun playlistItem(playlist: PlaylistEntity): MediaItem = MediaItem.Builder()
            .setMediaId("$PLAYLIST_PREFIX${playlist.id}")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(playlist.name)
                    .setSubtitle(pluralize(playlist.trackCount, "track"))
                    .setArtworkUri(autoTileArtUri(playlist.artUrl))
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .build(),
            )
            .build()

        private fun albumsRootItem(): MediaItem = MediaItem.Builder()
            .setMediaId(ALBUMS_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Albums")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .build(),
            )
            .build()

        private fun shuffleItem(mediaId: String): MediaItem = MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(getString(R.string.shuffle_play))
                    .setArtworkUri("android.resource://$packageName/drawable/ic_shuffle".toUri())
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .build(),
            )
            .build()

        @OptIn(UnstableApi::class)
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> {
            return serviceScope.future {
                if (mediaItems.size == 1 && mediaItems[0].mediaId.startsWith(SHUFFLE_PLAY_PREFIX)) {
                    shuffleSourceTracks(mediaItems[0].mediaId)?.let { tracks ->
                        return@future tracks.shuffled().take(com.stash.core.media.QUEUE_WINDOW_SIZE).map { it.toAutoMediaItem() }
                    }
                }
                mediaItems.map { item ->
                    // A browse-child id in an ADD context (e.g. "add to queue")
                    // means just that one track — strip the parent envelope and
                    // resolve it as a normal library item. Queue expansion only
                    // happens on a SET (onSetMediaItems above).
                    val parsed = AutoBrowseQueue.parse(item.mediaId)
                    val normalized = if (parsed != null) {
                        item.buildUpon().setMediaId(parsed.trackId.toString()).build()
                    } else {
                        item
                    }
                    resolveMediaItem(normalized, controller)
                }
            }
        }

        @OptIn(UnstableApi::class)
        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            android.util.Log.d("StashPlayback", "onGetItem: id=$mediaId client=${browser.packageName}")
            return when (mediaId) {
                ROOT_ID -> {
                    val rootItem = MediaItem.Builder()
                        .setMediaId(ROOT_ID)
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle("Stash Root")
                                .setIsBrowsable(true)
                                .setIsPlayable(false)
                                .build(),
                        )
                        .build()
                    Futures.immediateFuture(LibraryResult.ofItem(rootItem, null))
                }
                PLAYLISTS_ID -> {
                    val playlistsItem = MediaItem.Builder()
                        .setMediaId(PLAYLISTS_ID)
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle("Playlists")
                                .setIsBrowsable(true)
                                .setIsPlayable(false)
                                .build(),
                        )
                        .build()
                    Futures.immediateFuture(LibraryResult.ofItem(playlistsItem, null))
                }
                MIXES_ID -> Futures.immediateFuture(LibraryResult.ofItem(mixesRootItem(), null))
                ALBUMS_ID -> Futures.immediateFuture(LibraryResult.ofItem(albumsRootItem(), null))
                else -> {
                    // Try to resolve track or playlist
                    serviceScope.future {
                        // Browse-child ids (AUTOQ_…) resolve to their track,
                        // keeping the parent-carrying mediaId intact so a
                        // subsequent tap still expands the playlist (#154/#173).
                        val trackId = AutoBrowseQueue.parse(mediaId)?.trackId
                            ?: mediaId.toLongOrNull()
                        if (trackId != null) {
                            val track = trackDao.getById(trackId)
                            if (track != null) {
                                return@future LibraryResult.ofItem(
                                    track.toAutoMediaItem(
                                        mediaId = if (mediaId.startsWith(AutoBrowseQueue.PREFIX)) {
                                            mediaId
                                        } else {
                                            track.id.toString()
                                        },
                                    ),
                                    null,
                                )
                            }
                        }
                        if (mediaId.startsWith(PLAYLIST_PREFIX)) {
                            val playlistId = mediaId.removePrefix(PLAYLIST_PREFIX).toLongOrNull()
                            if (playlistId != null) {
                                val playlist = playlistDao.getById(playlistId)
                                if (playlist != null) {
                                    return@future LibraryResult.ofItem(
                                        MediaItem.Builder()
                                            .setMediaId(mediaId)
                                            .setMediaMetadata(
                                                MediaMetadata.Builder()
                                                    .setTitle(playlist.name)
                                                    .setIsBrowsable(true)
                                                    .setIsPlayable(false)
                                                    .build(),
                                            )
                                            .build(),
                                        null,
                                    )
                                }
                            }
                        }
                        if (mediaId.startsWith(SHUFFLE_PLAY_PREFIX)) {
                            val playlistId = mediaId.removePrefix(SHUFFLE_PLAY_PREFIX).toLongOrNull()
                            if (playlistId != null) {
                                val playlist = playlistDao.getById(playlistId)
                                if (playlist != null) {
                                    return@future LibraryResult.ofItem(
                                        MediaItem.Builder()
                                            .setMediaId(mediaId)
                                            .setMediaMetadata(
                                                MediaMetadata.Builder()
                                                    .setTitle(getString(R.string.shuffle_play))
                                                    .setArtworkUri("android.resource://$packageName/drawable/ic_shuffle".toUri())
                                                    .setIsBrowsable(false)
                                                    .setIsPlayable(true)
                                                    .build(),
                                            )
                                            .build(),
                                        null,
                                    )
                                }
                            }
                        }
                        LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
                    }
                }
            }
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val rootItem = MediaItem.Builder()
                .setMediaId(ROOT_ID)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("Stash Root")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .build(),
                )
                .build()
            return Futures.immediateFuture(LibraryResult.ofItem(rootItem, params))
        }

        @OptIn(UnstableApi::class)
        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            return serviceScope.future {
                val items = when (parentId) {
                    ROOT_ID -> {
                        listOf(
                            MediaItem.Builder()
                                .setMediaId(PLAYLISTS_ID)
                                .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle("Playlists")
                                        .setIsBrowsable(true)
                                        .setIsPlayable(false)
                                        .build(),
                                )
                                .build(),
                            mixesRootItem(),
                            albumsRootItem(),
                            MediaItem.Builder()
                                .setMediaId(RECENTLY_ADDED_ID)
                                .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle("Recently Added")
                                        .setIsBrowsable(true)
                                        .setIsPlayable(false)
                                        .build(),
                                )
                                .build(),
                        )
                    }
                    PLAYLISTS_ID -> {
                        // Android Auto browse shows downloaded playlists only.
                        // Streaming-only tracks would fail on flaky cellular while
                        // driving — worse UX than not seeing them at all. Revisit
                        // when streaming-aware Auto support lands.
                        val all = playlistDao.getAllVisible(includeStreamable = false).first()
                        val visible = playlistsForAuto(all)
                            // getAllVisible always shows the lists made in Stash (Library); here one
                            // with downloads off still needs a downloaded track, as before. An
                            // EXISTS per playlist, not its whole track list (N+1 on every open).
                            .filter { p ->
                                p.source != com.stash.core.model.MusicSource.BOTH ||
                                    p.type != com.stash.core.model.PlaylistType.CUSTOM ||
                                    p.sourceId.startsWith("share:") || p.syncEnabled ||
                                    playlistDao.hasDownloadedTrack(p.id)
                            }
                        // ONE "Liked Songs" row for every like source (likedTracksForAuto), counted
                        // in SQL over the same playlists rather than loading, merging and sorting them.
                        val likedCount = if (visible.any { it.isLikedPlaylist() }) {
                            playlistDao.countPlayableInAutoAcross(all.filter { it.isLikedPlaylist() }.map { it.id })
                        } else {
                            0
                        }
                        val likedItem = if (likedCount == 0) null else MediaItem.Builder()
                            .setMediaId(LIKED_ID)
                            .setMediaMetadata(
                                MediaMetadata.Builder()
                                    .setTitle("Liked Songs")
                                    .setSubtitle(pluralize(likedCount, "track"))
                                    .setArtworkUri(autoTileArtUri(visible.firstNotNullOfOrNull { p -> p.artUrl.takeIf { p.isLikedPlaylist() } }))
                                    .setIsBrowsable(true)
                                    .setIsPlayable(false)
                                    .build(),
                            )
                            .build()
                        listOfNotNull(carLyricsFolder(), likedItem) + visible.filterNot { it.isLikedPlaylist() }.map(::playlistItem)
                    }
                    CarLyrics.BROWSE_ID -> carLyrics.lines.mapIndexedNotNull { index, line ->
                        if (line.text.isBlank()) return@mapIndexedNotNull null
                        MediaItem.Builder()
                            .setMediaId("${CarLyrics.LINE_PREFIX}${line.timestampMs}_$index")
                            .setMediaMetadata(
                                MediaMetadata.Builder()
                                    .setTitle(line.text)
                                    .setIsBrowsable(false)
                                    .setIsPlayable(true)
                                    .build(),
                            )
                            .build()
                    }
                    MIXES_ID -> mixesForAuto(playlistDao.getAllVisible(includeStreamable = false).first()).map(::playlistItem)
                    ALBUMS_ID -> {
                        // Library > Albums in Download mode: one entry per album, once every song
                        // is on the phone (the car plays what's downloaded, as its Playlists do).
                        // Merging copies over a big library is real work: off the main thread,
                        // as Library does it.
                        val rows = playlistDao.observeSavedAlbums().first()
                        kotlinx.coroutines.withContext(Dispatchers.Default) { albumsForAuto(rows) }.map { album ->
                            MediaItem.Builder()
                                .setMediaId("$PLAYLIST_PREFIX${album.playlistId}")
                                .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle(album.title)
                                        .setSubtitle(album.artist.ifBlank { pluralize(album.trackCount, "track") })
                                        .setArtworkUri(autoTileArtUri(album.artUrl))
                                        .setIsBrowsable(true)
                                        .setIsPlayable(false)
                                        .build(),
                                )
                                .build()
                        }
                    }
                    LIKED_ID -> {
                        listOf(shuffleItem(SHUFFLE_PLAY_PREFIX + LIKED_ID)) + likedTracksForAuto().map { track ->
                            track.toAutoMediaItem(
                                mediaId = AutoBrowseQueue.childMediaId(parentId, track.id),
                                tileArt = true,
                            )
                        }
                    }
                    RECENTLY_ADDED_ID -> {
                        trackDao.getRecentlyAdded(20).first().map { track ->
                            track.toAutoMediaItem(
                                mediaId = AutoBrowseQueue.childMediaId(parentId, track.id),
                                tileArt = true,
                            )
                        }
                    }
                    else -> {
                        if (parentId.startsWith(PLAYLIST_PREFIX)) {
                            val playlistId = parentId.removePrefix(PLAYLIST_PREFIX).toLongOrNull()
                            if (playlistId != null) {
                                val shuffleItem = shuffleItem("$SHUFFLE_PLAY_PREFIX$playlistId")

                                // isPlayableInAuto, NOT the bare is_streamable flag —
                                // synced rows are "never checked" (is_streamable=0,
                                // checked_at=null) and the bare flag dropped ALL of
                                // them: the "playlist opens empty in the car" bug.
                                // mediaId carries the parent playlist (AUTOQ_…) so a tap
                                // can queue the WHOLE playlist, not a single item — #154/#173.
                                val tracks = autoTracksOf(playlistId)
                                    .filter { it.isPlayableInAuto() }
                                    .map { track ->
                                        track.toAutoMediaItem(
                                            mediaId = AutoBrowseQueue.childMediaId(parentId, track.id),
                                            tileArt = true,
                                        )
                                    }
                                listOf(shuffleItem) + tracks
                            } else emptyList()
                        } else emptyList()
                    }
                }
                LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
            }
        }

        /** The "Lyrics" row at the top of Playlists: the root's four tabs are already taken. */
        private fun carLyricsFolder(): MediaItem? = if (!carLyrics.connected) null else MediaItem.Builder()
            .setMediaId(CarLyrics.BROWSE_ID)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Lyrics")
                    .setSubtitle("Current song")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .build(),
            )
            .build()

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            session.notifySearchResultChanged(browser, query, 0, params)
            return Futures.immediateFuture(LibraryResult.ofVoid())
        }

        @OptIn(UnstableApi::class)
        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            return serviceScope.future {
                // Sanitize for FTS (each term a quoted prefix match, see autoSearchMatchQuery)
                val sanitized = autoSearchMatchQuery(query)
                    ?: return@future LibraryResult.ofItemList(ImmutableList.of(), params)

                val tracks = trackDao.searchDownloaded(sanitized).first()
                val items = tracks.map { it.toAutoMediaItem(tileArt = true) }
                LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
            }
        }

        /**
         * A controller played or paused: the app, the notification, a headset or car, the sleep
         * timer (through PlayerRepositoryImpl's controller). The one place a pause on an already
         * paused player is seen at all, which is what a call's transient focus loss leaves; see
         * [CrossfadeEngine.onPlayPauseRequested]. Main thread, after the command ran.
         */
        @OptIn(UnstableApi::class)
        override fun onPlayerInteractionFinished(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            playerCommands: Player.Commands,
        ) {
            if (playerCommands.contains(Player.COMMAND_PLAY_PAUSE)) crossfadeEngine?.onPlayPauseRequested()
        }

        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            onControllerDisconnected(controller)
            if (session.isAutoCompanionController(controller) || session.isAutomotiveController(controller)) {
                carLyrics.onCarDisconnected(controller.packageName)
                updateCustomLayout()
            }
        }

        @OptIn(UnstableApi::class)
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            // The library service is exported, so any installed app can bind it. Writing Stash's
            // own state (a like, which LikeCoordinator can mirror to the user's Spotify or YouTube
            // account; the shuffle order; leaving a Listen Together room) is kept to the
            // controllers that legitimately drive it: this app and its notification, the system
            // and apps the user trusted with media control or notification access (SystemUI, the
            // Wear companion), and Android Auto / Automotive. See [grantedCustomActions].
            // isTrusted is false for any app Stash can't see: the <queries> in this module's
            // manifest makes notification-access apps (island apps, #919) visible to it.
            val privileged = controller.isTrusted ||
                session.isMediaNotificationController(controller) ||
                session.isAutoCompanionController(controller) ||
                session.isAutomotiveController(controller)
            if (session.isAutoCompanionController(controller) || session.isAutomotiveController(controller)) {
                serviceScope.launch {
                    carLyrics.onCarConnected(controller.packageName)
                    updateCustomLayout()
                }
            }
            val customCommands = grantedCustomActions(privileged, ownApp = controller.packageName == packageName).map {
                SessionCommand(it, /* extras = */ android.os.Bundle.EMPTY)
            }
            // FULL library command set — not DEFAULT_SESSION_COMMANDS plus a
            // hand-picked subset. The old hand-picked list omitted
            // COMMAND_CODE_LIBRARY_GET_SEARCH_RESULT (Android Auto could
            // *start* a search but was denied fetching the results — car
            // search showed nothing) and COMMAND_CODE_LIBRARY_UNSUBSCRIBE.
            val sessionCommands =
                MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
            customCommands.forEach { sessionCommands.add(it) }

            // Default availablePlayerCommands omits COMMAND_CHANGE_MEDIA_ITEMS,
            // which is what addMediaItem / removeMediaItem / moveMediaItem
            // require. Without explicitly granting full player commands here,
            // controller.addMediaItem(...) silently no-ops — the item never
            // reaches the underlying ExoPlayer's timeline. This is what made
            // "Play Next" and "Add to Queue" appear broken when a queue
            // already existed.
            //
            // NOTE: third-party controllers DO connect to this session —
            // Android Auto (com.google.android.projection.gearhead) and
            // Bluetooth/media-button dispatch are exactly that. Full player
            // commands remain appropriate: everything they can invoke is a
            // standard transport/queue op the app also exposes.
            val playerCommands = Player.Commands.Builder().addAllCommands().build()

            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands.build())
                .setAvailablePlayerCommands(playerCommands)
                .build()
        }

        /**
         * The master ExoPlayer when it holds the session's queue: the session's own player, or the
         * one behind the cast wrapper, which forwards queue edits to it and casts its order
         * ([com.stash.core.media.cast.CastSessionPlayer]). Null in Listen Together, whose player
         * holds the room's one song.
         */
        @OptIn(UnstableApi::class)
        private fun queuePlayer(session: MediaSession): ExoPlayer? {
            val master = crossfadeEngine?.masterPlayer ?: return null
            val player = session.player
            val casting = castPlayer?.takeIf { it.isAttached }
            // Music put back after a live station is set just before the session is pointed at the master again.
            return master.takeIf { showsMaster(session, master) || (casting != null && player === casting) }
        }

        /** [COMMAND_PLAY_NEXT_SHUFFLED]: an error result whenever nothing was inserted. */
        @OptIn(UnstableApi::class)
        private fun playNextShuffled(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            args: android.os.Bundle,
        ): SessionResult {
            // The item goes straight onto the player, past resolveMediaItem's local-URI check, so only
            // this app may send one (the grant is this app's alone too, see onConnect).
            if (controller.packageName != packageName) {
                return SessionResult(SessionResult.RESULT_ERROR_PERMISSION_DENIED)
            }
            val master = queuePlayer(session)
            // Shuffle went off meanwhile: the repository then inserts through its controller, in timeline order.
            if (master == null || !master.shuffleModeEnabled) {
                return SessionResult(SessionResult.RESULT_ERROR_INVALID_STATE)
            }
            val item = args.getBundle(EXTRA_PLAY_NEXT_ITEM)
                ?.let { runCatching { MediaItem.fromBundle(it) }.getOrNull() }
                ?: return SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE)
            val plan = com.stash.core.media.PlayNext.insert(master, item) { order ->
                master.setShuffleOrder(
                    androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder(order, android.os.SystemClock.elapsedRealtime()),
                )
            } ?: return SessionResult(SessionResult.RESULT_ERROR_INVALID_STATE)
            return SessionResult(SessionResult.RESULT_SUCCESS, com.stash.core.media.PlayNext.toResultExtras(plan))
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: android.os.Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                COMMAND_TOGGLE_CAR_LYRICS -> {
                    carLyrics.enabled = !carLyrics.enabled
                    updateCustomLayout()
                }
                COMMAND_STOP_SLEEP_TIMER -> {
                    sleepTimerController.cancel()
                }
                COMMAND_LEAVE_SESSION -> listenTogetherController.send(
                    com.stash.core.media.listen.ListenTogetherController.Command.Leave,
                )
                COMMAND_SET_SHUFFLE_ORDER -> {
                    // Only on the master ExoPlayer holding the queue (not Listen Together's), and only a permutation of its
                    // timeline, now or once the edit it was sent with has landed (ShuffleFromPlayingSong.order).
                    val order = args.getIntArray(EXTRA_SHUFFLE_ORDER)?.takeIf { it.sorted() == it.indices.toList() }
                    val master = queuePlayer(session)
                    if (order != null && args.getBoolean(EXTRA_ORDERS_NEXT_QUEUE)) {
                        shuffleFromPlayingSong.orderNextQueue(order)
                    } else if (order == null || master == null || !shuffleFromPlayingSong.order(master, order)) {
                        android.util.Log.w("StashPlayback", "shuffle order refused (${order?.size} for ${master?.mediaItemCount})")
                    }
                }
                COMMAND_PLAY_NEXT_SHUFFLED -> return Futures.immediateFuture(playNextShuffled(session, controller, args))
                COMMAND_KEEP_TIMELINE_ORDER -> onKeepTimelineOrder(controller, args.getBoolean(EXTRA_KEEP_TIMELINE_ORDER, false))
                COMMAND_TOGGLE_SHUFFLE -> {
                    val player = session.player
                    player.shuffleModeEnabled = !player.shuffleModeEnabled
                }
                COMMAND_CYCLE_REPEAT -> {
                    val player = session.player
                    player.repeatMode = when (player.repeatMode) {
                        Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                        Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                        else -> Player.REPEAT_MODE_OFF
                    }
                }
                COMMAND_TOGGLE_LIKE -> {
                    val mediaItem = session.player.currentMediaItem
                    val mediaMetadata = mediaItem?.mediaMetadata
                    val candidateId = mediaItem?.mediaId?.toLongOrNull()
                    val youtubeId = mediaMetadata?.extras?.getString(EXTRA_TRACK_YOUTUBE_ID)

                    // An All Songs file is never liked: a stale heart (or a controller that
                    // sends the command anyway) does nothing.
                    if (candidateId != null && mediaMetadata != null &&
                        !com.stash.core.model.isScannedTrackId(candidateId)
                    ) {
                        // Optimistic update: toggle the local state and push the layout
                        // immediately so the UI feels snappy and avoids race conditions
                        // where multiple clicks see the same stale DB state.
                        val newLikeState = !lastIsLiked
                        lastIsLiked = newLikeState
                        pushLayout(session, session.player, newLikeState)

                        serviceScope.launch {
                            try {
                                // Resolve the real Room PK. The mediaId may be a
                                // v0.9.30 streaming-engine synthetic id
                                // (`videoId.hashCode().toLong()`); without this
                                // resolve the next call FK-violates on
                                // `tracks.id` and crashes the service process
                                // (issue #105).
                                val realId = resolveTrackIdForLike(
                                    candidateId = candidateId,
                                    youtubeId = youtubeId,
                                    metadata = mediaMetadata,
                                )

                                // v0.9.52: route through LikeCoordinator — local
                                // Stash like stays synchronous; optional Spotify/YT
                                // mirroring (off by default) layers on top.
                                likeCoordinator.setLiked(realId, liked = newLikeState)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                // onDestroy cancelled serviceScope: no rollback onto a session being released.
                                throw e
                            } catch (e: Exception) {
                                android.util.Log.w(
                                    "StashPlayback",
                                    "notification like toggle failed for candidateId=$candidateId yt=$youtubeId",
                                    e,
                                )
                                // Roll back the optimistic flip so the UI reflects truth.
                                lastIsLiked = !newLikeState
                                pushLayout(session, session.player, !newLikeState)
                            }
                        }
                    }
                }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /**
         * Builds a resumable [MediaItem] from a DB row through [toAutoMediaItem]:
         * downloaded rows get their `file://` URI, and stream rows get a
         * `stash-resolve://` placeholder that LazyResolvingDataSource resolves
         * just-in-time at open().
         *
         * Never a pre-resolved URL. The current track's stream used to be
         * resolved here (the full chain, yt-dlp included) before the
         * resumption future returned: a headset press on a dead process heard
         * up to 45 s of silence; the registry's timeout cancelled the future,
         * so nothing was restored at all; a success swapped in a raw URL
         * without EXTRA_STREAM_ORIGIN, which routed a YouTube URL past the 403
         * refresh chain and a JioSaavn URL past its no-redirect client; and a
         * boot-time call, only populating SystemUI's resume card, spent a
         * resolve (and lossless quota) for nothing. The placeholder resolves
         * once, at play, through the same routing as every other queue item.
         */
        private fun buildResumeItem(track: TrackEntity): MediaItem = track.toAutoMediaItem()

        @OptIn(UnstableApi::class)
        override fun onPlaybackResumption(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            return serviceScope.future {
                // This callback can run for a genuine play request started via
                // startForegroundService (media button on a dead process). The
                // current track's stream may resolve slowly once it plays,
                // which can blow the OS 5s "must call
                // startForeground" window. Post a lightweight "Resuming…"
                // foreground notification first to satisfy it; Media3 replaces
                // it with the real media notification once playback starts.
                // Only for a real play request — never for boot-time
                // notification population (isForPlayback = false).
                if (isForPlayback) showResumingForegroundNotification()

                // A home screen widget Next on a stopped service: resume one song on (see onStartCommand).
                val skipOne = isForPlayback && resumeSkipPending
                if (isForPlayback) resumeSkipPending = false

                // Preferred path: restore the full persisted queue at the
                // saved track + position so next/prev work and playback
                // continues where it stopped.
                val plan = playbackResumer.buildResumePlan()
                    ?.let { if (skipOne) it.skippedOne() else it }
                if (plan != null) {
                    val items = plan.tracks.map { buildResumeItem(it) }
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        session.player.shuffleModeEnabled = plan.isShuffled
                        // Repeat mode is persisted with the queue and must be
                        // restored on BOTH resume paths — resumeLastQueue (in-app)
                        // and this media-button/dead-process path. Device-proven
                        // miss: repeat set to All came back Off through here.
                        // (plan.source is still dropped on this path — the
                        // "Playing from" label doesn't survive a service-side
                        // resume; repo-side wiring for that is a follow-up.)
                        session.player.repeatMode = plan.repeatMode.toPlayerRepeatMode()
                    }
                    // Force play once the queue lands iff this is a real play
                    // request (not boot-time notification population).
                    resumePlayGate.arm(isForPlayback)
                    return@future MediaSession.MediaItemsWithStartPosition(
                        ImmutableList.copyOf(items),
                        plan.startIndex,
                        plan.positionMs,
                    )
                }

                // Fallback (no persisted queue yet): single last-played
                // track, or the most recently added track if none.
                val track = trackDao.getLastPlayedTrack()
                    ?: trackDao.getRecentlyAdded(1).first().firstOrNull()
                val item = track?.let { buildResumeItem(it) }

                if (item != null) {
                    resumePlayGate.arm(isForPlayback)
                    MediaSession.MediaItemsWithStartPosition(
                        ImmutableList.of(item),
                        /* startIndex= */ 0,
                        /* startPositionMs= */ C.TIME_UNSET,
                    )
                } else {
                    // Nothing to resume (empty library). Drop the "Resuming…"
                    // placeholder we may have posted so it doesn't linger as a
                    // stuck foreground notification, then signal no-resume.
                    if (isForPlayback) {
                        ServiceCompat.stopForeground(
                            this@StashPlaybackService,
                            ServiceCompat.STOP_FOREGROUND_REMOVE,
                        )
                    }
                    throw UnsupportedOperationException()
                }
            }
        }
    }
}

/** URI schemes [StashPlaybackService] opens with its own file access (see resolveMediaItem). */
private val LOCAL_URI_SCHEMES = setOf("file", "content", "android.resource")

/**
 * Under shuffle, sets [player]'s shuffle order back to the identity when its walk isn't the
 * timeline's own order (0, 1, 2, ...), as a big queue's window needs
 * ([StashPlaybackService.COMMAND_KEEP_TIMELINE_ORDER]). True when it set one. Main thread.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun keepShuffleWalkInTimelineOrder(player: androidx.media3.exoplayer.ExoPlayer): Boolean {
    val n = player.mediaItemCount
    if (!player.shuffleModeEnabled || n == 0) return false
    val timeline = player.currentTimeline
    if (timeline.windowCount != n || com.stash.core.media.isTimelineOrder(n, timeline.getFirstWindowIndex(true)) {
            timeline.getNextWindowIndex(it, Player.REPEAT_MODE_OFF, true)
        }
    ) {
        return false
    }
    player.setShuffleOrder(
        androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder(IntArray(n) { it }, android.os.SystemClock.elapsedRealtime()),
    )
    return true
}

/**
 * The custom session commands a connecting controller gets. Shuffle, repeat
 * and stopping the sleep timer are transport, like the player commands every
 * controller has. A like (a Room write that can mirror to the user's Spotify
 * or YouTube account), the shuffle order and leaving a Listen Together room
 * change Stash's own state, so only a [privileged] controller (see onConnect)
 * gets them. Play next under shuffle puts a MediaItem, URI and all, straight onto
 * the player, so only this app itself ([ownApp]) gets it.
 */
internal fun grantedCustomActions(privileged: Boolean, ownApp: Boolean = false): List<String> = buildList {
    add(StashPlaybackService.COMMAND_TOGGLE_SHUFFLE)
    add(StashPlaybackService.COMMAND_CYCLE_REPEAT)
    add(StashPlaybackService.COMMAND_STOP_SLEEP_TIMER)
    if (privileged) {
        add(StashPlaybackService.COMMAND_TOGGLE_LIKE)
        add(StashPlaybackService.COMMAND_LEAVE_SESSION)
        add(StashPlaybackService.COMMAND_TOGGLE_CAR_LYRICS)
        add(StashPlaybackService.COMMAND_SET_SHUFFLE_ORDER)
    }
    if (ownApp) add(StashPlaybackService.COMMAND_PLAY_NEXT_SHUFFLED)
    // Only the app's own big queue asks for it; another controller turning it on would quietly
    // unshuffle the user's queue.
    if (ownApp) add(StashPlaybackService.COMMAND_KEEP_TIMELINE_ORDER)
}

/**
 * Whether the player is "idle" for the purposes of the service's own
 * shutdown countdown.
 *
 * `playWhenReady` (the user's intent) is the primary signal, NOT `isPlaying`:
 * a rebuffer flips `isPlaying` false while the user still expects sound, and
 * arming a shutdown countdown during a stall would be wrong. The two terminal
 * states are idle regardless of intent — a finished queue (ENDED) and an
 * errored-out player (IDLE) both leave `playWhenReady` true forever, and were
 * exactly the "service alive 1h15m after last play" measurement.
 */
/**
 * The MIME type a cast receiver is told to expect. Only a hint — the media
 * server sniffs the real type from the bytes — but the Default Media Receiver
 * needs one to pick its player. Codec extra (streams) first, then extension.
 */
internal fun castContentType(uri: android.net.Uri, codec: String?): String {
    val hint = codec?.lowercase() ?: uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase()
    return when (hint) {
        "flac" -> "audio/flac"
        "m4a", "mp4", "aac", "alac" -> "audio/mp4"
        "opus", "ogg", "oga", "vorbis" -> "audio/ogg"
        "webm", "weba" -> "audio/webm"
        "wav" -> "audio/wav"
        else -> "audio/mpeg"
    }
}

internal fun isPlayerIdle(playWhenReady: Boolean, playbackState: Int): Boolean =
    !playWhenReady ||
        playbackState == Player.STATE_ENDED ||
        playbackState == Player.STATE_IDLE

/**
 * Service-owned idle-shutdown countdown: emits after [timeoutMs] of
 * uninterrupted idleness, then keeps emitting every [timeoutMs] while the
 * idleness persists, and goes silent the moment playback resumes.
 *
 * The repeat matters: a stop attempt can be a no-op (a bound Android Auto
 * client keeps the service alive through `stopSelf()`), and a one-shot
 * emission would never retry after the client unbinds.
 *
 * Why the SERVICE owns this: the previous design released the
 * MediaController from the repository after an idle timeout and was reverted
 * on device evidence — with no controller the repository goes deaf, so
 * media-button/Bluetooth playback ran with stale UI state and silently lost
 * listening history. The service stopping itself needs no controller at all.
 *
 * Top-level + `internal` so tests drive it on virtual time without booting
 * the service (same idea as `positionTicker` in PlayerRepositoryImpl).
 */
@kotlinx.coroutines.ExperimentalCoroutinesApi
internal fun idleStopTicker(
    idle: kotlinx.coroutines.flow.Flow<Boolean>,
    timeoutMs: Long,
): kotlinx.coroutines.flow.Flow<Unit> = idle
    .distinctUntilChanged()
    .flatMapLatest { isIdle ->
        if (isIdle) {
            kotlinx.coroutines.flow.flow {
                while (true) {
                    delay(timeoutMs)
                    emit(Unit)
                }
            }
        } else {
            kotlinx.coroutines.flow.emptyFlow()
        }
    }

/** The notification's session line: "With Maya +2", the host named first for a listener; "In a session" alone. */
internal fun togetherLine(state: com.stash.core.media.listen.ListenTogetherState): String {
    val room = state as? com.stash.core.media.listen.ListenTogetherState.InRoom ?: return "In a session"
    val others = room.members.filter { it.id != room.myId }.sortedBy { if (it.id == room.hostId) 0 else 1 }
    val first = others.firstOrNull() ?: return "In a session"
    return "With ${first.name ?: "Someone"}" + if (others.size > 1) " +${others.size - 1}" else ""
}

/**
 * Whether [item] is playable right now (so a fade into it won't error).
 * Local/downloaded items (file/content URIs) always are. A streaming item
 * is only playable once a resolver has produced its URL, which stamps
 * [StashPlaybackService.EXTRA_STREAM_ORIGIN] — placeholder queue-fill http(s) URLs lack it.
 *
 * Nor is a URL an add-on handed out while that add-on is set aside ([isSetAside]: the player
 * refused one of its streams). The spare is not primed on it: its slot is about to be put back as a
 * placeholder and resolved from another source (`PlayerRepositoryImpl.resolveAgainLinksFrom`),
 * and the spare follows the slot then ([CrossfadeEngine.isPreparedFor]).
 */
internal fun isResolvedForCrossfade(item: MediaItem, isSetAside: (String?) -> Boolean): Boolean {
    val scheme = item.localConfiguration?.uri?.scheme?.lowercase() ?: return false
    if (!com.stash.core.media.streaming.AddonPlayback.isAddonScheme(scheme)) return true
    val origin = item.mediaMetadata.extras?.getString(StashPlaybackService.EXTRA_STREAM_ORIGIN) ?: return false
    return !isSetAside(origin)
}
