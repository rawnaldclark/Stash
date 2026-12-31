package com.stash.app

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.WorkManager
import coil3.SingletonImageLoader
import android.util.Log
import com.stash.core.common.DeviceWords
import com.stash.core.common.startup.StartupSettled
import com.stash.core.data.db.MixPinCleanup
import com.stash.core.data.db.dao.ArtistProfileCacheDao
import com.stash.core.data.db.dao.DiscoveryQueueDao
import com.stash.core.data.db.dao.DownloadQueueDao
import com.stash.core.data.diagnostics.CrashReporter
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.lastfm.LastFmScrobbler
import com.stash.core.data.youtube.YouTubeHistoryScrobbler
import com.stash.core.data.mix.StashMixDefaults
import com.stash.core.data.prefs.DownloadNetworkPreference
import com.stash.core.media.listening.ListeningRecorder
import com.stash.core.data.repository.MusicRepositoryImpl
import com.stash.core.data.sync.SyncNotificationManager
import com.stash.data.download.backfill.MetadataBackfillScheduler
import com.stash.data.download.lyrics.LyricsUpgradeTrigger
import com.stash.data.download.ytdlp.YtDlpManager
import com.stash.core.data.sync.workers.ArtBackfillWorker
import com.stash.core.data.sync.workers.ArtistImageBackfillWorker
import com.stash.core.data.sync.workers.QualityInfoBackfillWorker
import com.stash.core.data.sync.workers.LoudnessBackfillWorker
import com.stash.core.data.sync.workers.TuningBackfillWorker
import com.stash.core.data.sync.workers.StashDiscoveryWorker
import com.stash.core.data.sync.workers.StashMixRefreshWorker
import com.stash.core.data.sync.workers.StashMixRefreshStamp
import com.stash.core.data.sync.workers.TagEnrichmentWorker
import com.stash.core.data.sync.workers.ArtistGenreWorker
import com.stash.core.data.sync.workers.TrackInfoEnrichmentWorker
import com.stash.core.data.sync.workers.UpdateCheckWorker
import com.stash.core.ui.components.isTv
import com.stash.data.download.lossless.LosslessRetryScheduler
import com.stash.data.download.lossless.relay.LosslessConfigFetcher
import com.stash.data.download.ytdlp.YtDlpUpdateWorker
import com.stash.feature.settings.RestoredFolderHandoff
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject

/**
 * Application entry point.
 *
 * Implements [Configuration.Provider] so WorkManager uses the Hilt-provided
 * [HiltWorkerFactory] instead of the default reflection-based factory.
 * The default [androidx.startup.InitializationProvider] initializer for
 * WorkManager is removed in AndroidManifest.xml so that this manual
 * configuration takes effect.
 */
/** Pause before re-reading the Data saver switch after an error: this times the try, up to [DATA_SAVER_RETRY_MAX_STEPS]. */
private const val DATA_SAVER_RETRY_STEP_MS = 5_000L
private const val DATA_SAVER_RETRY_MAX_STEPS = 12L

@HiltAndroidApp
class StashApplication : Application(), Configuration.Provider {

    /** Spicy Lyrics' terms (§5, §7): the one-time purge of its old rows and files, and the 30-day cap at each start. */
    @Inject
    lateinit var lyricsRepository: com.stash.data.lyrics.LyricsRepository

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var musicRepository: MusicRepositoryImpl

    @Inject
    lateinit var syncNotificationManager: SyncNotificationManager

    @Inject
    lateinit var ytDlpManager: YtDlpManager

    @Inject
    lateinit var okHttpClient: OkHttpClient

    @Inject
    lateinit var artistProfileCacheDao: ArtistProfileCacheDao

    @Inject
    lateinit var playlistDao: PlaylistDao

    @Inject
    lateinit var listeningRecorder: ListeningRecorder

    @Inject
    lateinit var lastFmScrobbler: LastFmScrobbler

    @Inject
    lateinit var discordRpcCoordinator: com.stash.core.data.discord.DiscordRpcCoordinator

    @Inject
    lateinit var youTubeHistoryScrobbler: YouTubeHistoryScrobbler

    @Inject
    lateinit var listenSinkCoordinator: com.stash.core.data.listen.ListenSinkCoordinator

    @Inject
    lateinit var stashMixRecipeDao: StashMixRecipeDao

    @Inject
    lateinit var discoveryQueueDao: DiscoveryQueueDao

    @Inject
    lateinit var downloadQueueDao: DownloadQueueDao

    /** The one-time pass over old cancels; a sync's requeue waits for this same instance. */
    @Inject
    lateinit var loneCancelBackfill: com.stash.core.data.db.LoneCancelBackfill

    /** Which download rows a job in this process holds: a cold start leaves their claims alone. */
    @Inject
    lateinit var downloadJobs: com.stash.core.data.sync.DownloadJobRegistry

    /** Downloads continue on their own: at a cold start and when the app comes back. */
    @Inject
    lateinit var downloadQueueResumer: com.stash.core.data.sync.DownloadQueueResumer

    @Inject
    lateinit var trackDao: TrackDao

    @Inject
    lateinit var swapCoordinator: com.stash.data.download.files.SwapCoordinator

    @Inject
    lateinit var audioExtractor: com.stash.core.data.audio.AudioDurationExtractor

    @Inject
    lateinit var stashMixPreference: com.stash.core.data.prefs.StashMixPreference

    /**
     * The carátulas (album-cover) transition preferences: only so [onCreate] can run v0.9.130's
     * ONE-TIME initial state for Cover animations (rama «Transiciones de carátulas 2») — off by
     * default, applied once per install (an update from 0.9.129 or a clean install of 0.9.130
     * alike) and marked with its own flag in the very same write. After that single pass the
     * flag keeps every later launch — and every later version — from writing the switch again:
     * the listener's choice, on or off, is theirs to keep.
     */
    @Inject
    lateinit var caratulasTransitionPreference: com.stash.core.data.prefs.CaratulasTransitionPreference

    /**
     * Issue #255 — Last.fm-as-a-source lifecycle owner. Startup reconcile
     * activates/deactivates the "Recommended by Last.fm" recipe to match
     * the current session + preference state.
     */
    @Inject
    lateinit var lastFmRecommendationSource: com.stash.core.data.mix.LastFmRecommendationSource

    @Inject
    lateinit var downloadNetworkPreference: DownloadNetworkPreference

    /** Save to Google Drive: resumes a waiting upload queue and, while backup is on, queues new downloads. */
    @Inject
    lateinit var cloudUploads: com.stash.data.cloud.upload.CloudUploads

    /** Automatic backups to a folder the listener picked: off until they turn them on. */
    @Inject
    lateinit var autoBackups: com.stash.core.data.backup.AutoBackups

    @Inject
    lateinit var losslessSourcePreferences: com.stash.data.download.lossless.LosslessSourcePreferences

    /** Moves the old Custom Tidal server into the sealed add-on store (add-ons phase 4 §2.10). */
    @Inject
    lateinit var ownTidalServerMigration: com.stash.data.download.lossless.tidal.OwnTidalServerMigration

    /**
     * Only so [maybePurgeRetiredSourceArtifacts] can delete the retired token
     * pool's cached third-party credentials on upgrade — the lazy purge inside
     * the store never fires for a user who keeps lossless off.
     */
    @Inject
    lateinit var qbdlxCredentialStore: com.stash.data.download.lossless.qbdlx.QbdlxCredentialStore

    @Inject
    lateinit var lastFmSessionPreference: com.stash.core.data.lastfm.LastFmSessionPreference

    @Inject
    lateinit var listenBrainzPreference: com.stash.core.data.listenbrainz.ListenBrainzPreference

    @Inject
    lateinit var communityKeyStore: com.stash.core.data.community.CommunityKeyStore

    @Inject
    lateinit var streamingPreference: com.stash.core.data.prefs.StreamingPreference

    @Inject
    lateinit var streamingQualityPreferences: com.stash.data.download.prefs.StreamingQualityPreferences

    @Inject
    lateinit var dataSaverBackgroundWork: com.stash.core.data.sync.workers.DataSaverBackgroundWork

    @Inject
    lateinit var connectivityMonitor: com.stash.core.media.streaming.ConnectivityMonitor

    @Inject
    lateinit var innerTubeClient: com.stash.data.ytmusic.InnerTubeClient

    @Inject
    lateinit var playerRepository: com.stash.core.media.PlayerRepositoryImpl

    /**
     * v0.9.17: eager-bound observer that enqueues [LosslessRetryWorker]
     * on circuit-breaker resets, the daily allowance's reset, a Download
     * quality change and Tidal coming free. `lateinit` + `@Inject` makes Hilt
     * construct the singleton when this field is first touched at [onCreate];
     * we then call its `start()` to wire up the reactive collectors.
     */
    @Inject
    lateinit var losslessRetryScheduler: LosslessRetryScheduler

    @Inject
    lateinit var handoffOffers: com.stash.core.media.handoff.HandoffOffers

    /** Link Stash on the web: this phone as a remote for a linked browser (link-sync spec §6.7). */
    @Inject
    lateinit var webRemote: com.stash.core.data.weblink.remote.WebRemote

    @Inject
    lateinit var listenTogetherController: com.stash.core.media.listen.ListenTogetherController

    /** Sessions: makes and keeps a session's recap when it ends, whether or not the app is on screen. */
    @Inject
    lateinit var sessionRecapRecorder: com.stash.core.media.listen.SessionRecapRecorder

    /** Sessions: puts this phone's station on the air by itself, by its schedule or always. */
    @Inject
    lateinit var sessionAutoLive: com.stash.core.media.listen.SessionAutoLive

    @Inject
    lateinit var autoLiveNotifier: com.stash.core.media.listen.AutoLiveNotifier

    @Inject
    lateinit var awayRequestsNotifier: com.stash.core.media.listen.AwayRequestsNotifier

    @Inject
    lateinit var handoffPublisher: com.stash.core.media.handoff.HandoffPublisher

    /** Recap story audio: its song pauses while the app is in the background and carries on when it's back. */
    @Inject
    lateinit var recapAudio: com.stash.core.media.recap.RecapAudio

    @Inject
    lateinit var webLinkInbox: com.stash.core.data.weblink.inbox.WebLinkInbox

    /** What Stash Bot keeps of its playlists beside the library: gone when a playlist is, whichever way it was deleted. */
    @Inject
    lateinit var savedPlaylists: dagger.Lazy<com.stash.core.data.madeforyou.SavedPlaylists>

    /** Link Stash on the web's mirror: runs after a library change in a kind that mirrors, on foreground, and every 6 h. */
    @Inject
    lateinit var mirrorSignal: com.stash.core.data.weblink.mirror.LibraryChangeSignal

    /**
     * The signed runtime config (Stash's Tidal relay) — the APK ships no relay hostname. Started
     * from [onCreate]: loads the cached config, then fetches and signature-checks
     * a fresh one immediately and every 6 h.
     */
    @Inject
    lateinit var losslessConfigFetcher: LosslessConfigFetcher

    /** Reads the daily lossless allowance once on a cold start when the stored one is from a previous day. */
    @Inject
    lateinit var losslessQuotaRefresher: com.stash.data.download.lossless.quota.LosslessQuotaRefresher

    /** Keeps a copy of every downloaded song's cover on the phone, so covers show offline (#928). */
    @Inject
    lateinit var downloadedArtKeeper: com.stash.data.download.files.DownloadedArtKeeper

    /**
     * The add-ons the signed config turns on (`default_addons`) and the user's own: their kept
     * manifests at once (an offline cold start keeps the Tidal add-on), then a read whenever
     * either list changes and on every fresh config, at most every 10 minutes then.
     */
    @Inject
    lateinit var addonRegistry: com.stash.core.addons.InTreeAddonRegistry

    /**
     * This install's own pass for Stash's Tidal add-on (anti-leech step 3): Android key attestation after each applied
     * config while there is none, against the default add-ons before the pass goes in ([signedDefaultAddons]).
     */
    @Inject
    lateinit var tidalInstallPass: com.stash.data.download.lossless.tidal.TidalInstallPass

    @Inject
    lateinit var signedDefaultAddons: com.stash.data.download.lossless.addon.SignedConfigDefaultAddons

    /**
     * The signed add-on index (the official list and the blocklist, add-ons phase 4 §1.5): its kept
     * copy at once, then a fetch after every applied config, at most once in 6 hours.
     */
    @Inject
    lateinit var addonIndexFetcher: com.stash.data.download.lossless.addon.AddonIndexFetcher

    /**
     * Android's Battery Saver (D19). A cold start while it is on skips the warm-ups and catch-up
     * passes below; they run at the next start without it, and the periodic jobs are left to Android.
     */
    @Inject
    lateinit var batterySaver: com.stash.core.common.power.BatterySaver

    /**
     * Writes uncaught exceptions to `cacheDir/crashes/` so the user can
     * later share the latest report from Settings → Diagnostics. Installed
     * as the first thing after super.onCreate() so it catches errors from
     * every subsequent init step.
     */
    @Inject
    lateinit var crashReporter: CrashReporter

    /**
     * Captures a rolling tail of logcat to `cacheDir/diagnostics/` so the
     * user can attach recent logs alongside a crash report when sharing
     * from Settings → Diagnostics. Started immediately after the crash
     * reporter so the tail begins as early as possible.
     */
    @Inject
    lateinit var logcatCapture: com.stash.core.data.diagnostics.LogcatCapture

    /**
     * v0.9.35: once-per-version auto-enqueue gate for [MetadataBackfillWorker].
     * Idempotent — re-installing the same binary doesn't re-fire the worker.
     */
    @Inject
    lateinit var metadataBackfillScheduler: MetadataBackfillScheduler

    /** Songs saved without their catalogue lookup in a busy sync: the pass for them is queued at start when any are left. */
    @Inject
    lateinit var owedTagLookups: com.stash.data.download.files.OwedTagLookups

    @Inject
    lateinit var songEdits: com.stash.core.data.library.SongEdits

    /** Gate for the one-time canonical re-key after schema 55, see [maybeEnqueueCanonicalRecompute]. */
    @Inject
    lateinit var canonicalRecomputeState: com.stash.core.data.library.CanonicalRecomputeState

    /** Gate for the one-time duplicate cleanup after schema 76, see [maybeEnqueueDuplicateCleanup]. */
    @Inject
    lateinit var duplicateCleanupState: com.stash.core.data.library.duplicates.DuplicateCleanupState

    /** Gate for the one-time check of downloads for clips (0.9.125), see [maybeEnqueueExistingClipCheck]. */
    @Inject
    lateinit var existingClipCheckState: com.stash.data.download.clips.ExistingClipCheckState

    /** Only to cancel a lyrics upgrade the retired automatic pass queued before an update. */
    @Inject
    lateinit var lyricsUpgradeTrigger: LyricsUpgradeTrigger

    /** Both only for the startup check that Auto-sync has its daily trigger. */
    @Inject
    lateinit var syncScheduler: com.stash.core.data.sync.SyncScheduler

    @Inject
    lateinit var syncPreferencesManager: com.stash.core.data.sync.SyncPreferencesManager

    /** Only to apply a library folder re-granted during a restore, see [RestoredFolderHandoff]. */
    @Inject
    lateinit var storagePreference: com.stash.core.data.prefs.StoragePreference

    /** The one Mornye engine of the app (see MornyeModule); only the debug check uses it so far. Lazy: it is not made in a build that does not run it. */
    @Inject
    lateinit var mornyeEngine: dagger.Lazy<com.stash.core.mornye.MornyeEngine>

    /** The Mornye extensions that are ready, as sources for the play order; started only when this build has Mornye on. */
    @Inject
    lateinit var mornyeAddons: dagger.Lazy<com.stash.core.addons.MornyeAddons>

    /** Which of them has to be verified again; started with them. */
    @Inject
    lateinit var mornyeRunOut: dagger.Lazy<com.stash.core.addons.MornyeRunOut>

    /** Forgets other Spotify accounts' sign-ins whose account is gone (a restore, a removal cut short). */
    @Inject
    lateinit var spotifyExtraSignInCleanup: com.stash.core.data.sync.SpotifyExtraSignInCleanup

    /**
     * Application-scoped coroutine scope for one-shot startup tasks.
     *
     * The [CoroutineExceptionHandler] is the fault isolation for every task
     * launched here, guarded or not. Without it, an exception in any launch —
     * yt-dlp failing to unpack its Python runtime on a nearly-full disk,
     * `SQLiteFullException` from a seed or one-shot migration write, a corrupt
     * DataStore — went to the thread's uncaught handler, which [CrashReporter]
     * chains to the platform default: the process died a few seconds into
     * EVERY cold start. Housekeeping must degrade, not crash-loop. Cancellation
     * never reaches a handler, so it still propagates as usual.
     */
    private val applicationScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t ->
            Log.e("StashStartup", "startup task failed; continuing without it", t)
        },
    )

    /**
     * The Data saver mirror ([com.stash.core.data.prefs.DataSaverSnapshot]) put in step with the
     * stored switch, for the startup work that reads it for its network constraint. On the first
     * start after an update (no mirror yet) or after a restore it is stale, and the collector that
     * keeps it in step runs on its own schedule: work queued first got "any connection" with the
     * switch on. Every startup enqueue that reads the mirror awaits this. A switch that won't read
     * leaves the mirror as it is.
     */
    private val dataSaverMirrored: Deferred<Unit> by lazy {
        applicationScope.async {
            val on = try {
                streamingQualityPreferences.saveDataNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("StashStartup", "Data saver switch unreadable at start; the mirror stays as it is", e)
                return@async
            }
            dataSaverBackgroundWork.onSwitch(on)
        }
    }

    /**
     * Supply the custom [Configuration] that tells WorkManager to use the
     * Hilt-injected [HiltWorkerFactory], which enables @AssistedInject
     * constructors in all @HiltWorker classes.
     */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    init {
        // Debug builds only (a release build's field is always ""): every share API call goes to a share Worker on the
        // developer's PC (`share.baseUrl` in local.properties, see app/build.gradle.kts). Here, before Hilt makes
        // anything: each share client copies ShareConfig.API_BASE_URLS when it's made.
        if (BuildConfig.SHARE_BASE_URL.isNotBlank()) {
            com.stash.core.model.share.ShareConfig.apiOverride = BuildConfig.SHARE_BASE_URL
            Log.w("StashStartup", "share API calls go to ${BuildConfig.SHARE_BASE_URL} (local.properties share.baseUrl)")
        }
    }

    override fun onCreate() {
        super.onCreate()
        // First thing after super: install the crash-to-file handler so any
        // exception thrown by the init steps below still produces a report
        // the user can share from Settings → Diagnostics. The handler
        // chains through to the platform default so the OS still records
        // the crash and the process exits cleanly.
        crashReporter.install()
        // Begin capturing the logcat tail as early as possible so the most
        // recent logs are available to attach when the user shares a report.
        logcatCapture.start()
        DeviceWords.onTv = { this.isTv() }
        // When this start counts as settled (first screen drawn and its content in): the head-start work below waits for it.
        com.stash.app.startup.StartupWatcher.watch(this)
        // Mornye PR 1 spike: prove the Rust engine runs on this phone (debug builds only, logcat tag MornyeSelfTest).
        if (BuildConfig.MORNYE_ENABLED && BuildConfig.DEBUG) MornyeSelfTest.runInBackground(this, mornyeEngine.get())
        // Install the app-wide Coil ImageLoader synchronously so it is ready
        // for the first Compose frame (and any AsyncImage composed before any
        // async startup work completes).
        SingletonImageLoader.setSafe { ctx -> CoilConfiguration.build(ctx, okHttpClient) }
        syncNotificationManager.createChannels()
        // Foreground/background work: ProcessLifecycle rather than an Activity,
        // so rotation/recreation doesn't count as leaving. Registered here
        // (before the applicationScope.launch blocks) so it's observing as
        // early as possible; the first STARTED event doesn't fire until after
        // onCreate completes anyway.
        mirrorSignal.start()
        sessionRecapRecorder.start()
        sessionAutoLive.start()
        autoLiveNotifier.start()
        awayRequestsNotifier.start()
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    // A session's host is "in the booth" while Stash is on screen (Sessions).
                    listenTogetherController.setInBooth(true)
                    // The playback service stops itself after five idle minutes and the
                    // controller drops with it; the next tap then pays ~1 s of service
                    // start (Pixel 6, 2026-09-06). Reconnect while the user is still
                    // looking, so the first tap after coming back starts at once.
                    playerRepository.warmUp()
                    // Link Stash on the web: is another device's song waiting to be continued here? (at most every 30 s)
                    handoffOffers.onForeground()
                    // ...and did a linked browser send something here? (at most every 30 s; nothing in the background)
                    webLinkInbox.onForeground()
                    // ...and is anything mirrored waiting to come in or go out? (at most once a minute, only while mirroring)
                    mirrorSignal.onForeground()
                    // ...and the phone as a remote for a linked browser: its live socket, only while in the foreground (§6.7).
                    webRemote.onForeground()
                    // ...and an open Recap story carries its song on.
                    recapAudio.onAppForeground()
                    // ...and songs left queued carry on downloading (at most once a minute; not while
                    // paused or out of space): some phones drop scheduled jobs when the app is swiped away.
                    applicationScope.launch {
                        try {
                            downloadQueueResumer.onForeground()
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w("StashStartup", "resuming downloads on foreground failed", e)
                        }
                    }
                }

                override fun onStop(owner: LifecycleOwner) {
                    // ...and "away" once it isn't: requests wait, or play by themselves with Auto-accept.
                    listenTogetherController.setInBooth(false)
                    // The BotGuard WebView is ~50 MB; drop it while backgrounded, it
                    // rebuilds on the next play (or the next onStart pre-warm).
                    applicationScope.launch { innerTubeClient.releasePoTokens() }
                    // Link Stash on the web: what plays goes out now, so a browser opened next sees it (spec §8.1).
                    handoffPublisher.onBackground()
                    // No remote socket in the background (no battery, no server time).
                    webRemote.onBackground()
                    // An open Recap story's song pauses; the story itself stays open (a share to
                    // Instagram or the lock screen is not a close, so the music isn't given back).
                    recapAudio.onAppBackground()
                }
            },
        )
        // Battery Saver at this cold start, read once: a start is one decision. While it is on, the
        // warm-ups (yt-dlp, TLS) and the catch-up one-shots (enrichment, artist photos, followed mixes,
        // update check) are skipped, and the lossless config is read from its cache (see below).
        val saverAtStart = batterySaver.isOn.value
        if (saverAtStart) Log.i("StashStartup", "Battery Saver on: cold-start warm-ups skipped")
        startLosslessConfig()
        addonIndexFetcher.start(applicationScope, losslessConfigFetcher)
        addonRegistry.start(applicationScope, losslessConfigFetcher.refreshedAt)
        // Mornye extensions: sources only in a build that has them on (debug until the feature is released). Off the
        // main thread: the first look at the engine loads its native library (~5 ms on a Pixel 5, 2026-12-12).
        if (BuildConfig.MORNYE_ENABLED) {
            applicationScope.launch {
                mornyeAddons.get().start(applicationScope)
                mornyeRunOut.get().start(applicationScope)
            }
        }
        // This install's own pass for Stash's Tidal add-on, once the add-on offers its check (anti-leech step 3).
        tidalInstallPass.start(applicationScope, signedDefaultAddons.unpassed, losslessConfigFetcher.refreshedAt)
        losslessQuotaRefresher.start(applicationScope)
        downloadedArtKeeper.start(applicationScope)
        // A restore whose user picked a different library folder than the
        // backup's: it could not be written before the restart (the live
        // DataStore still held pre-restore values), so apply it now, through
        // the DataStore that just loaded the restored file.
        applicationScope.launch {
            val folder = RestoredFolderHandoff.consume(this@StashApplication) ?: return@launch
            try {
                storagePreference.setExternalTreeUri(folder)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("StashStartup", "applying the restored library folder failed", e)
            }
        }
        // YouTube PO tokens: learn a visitor id and boot BotGuard now, so the
        // first play's InnerTube URL passes the GVS wall instead of falling to
        // yt-dlp (13.8 s measured 2026-09-06). Best-effort; failures log only.
        // Once the start has settled (StartupSettled): BotGuard runs in a WebView, and making the first one held the
        // main thread ~0.2 s (Pixel 5, 2026-12-12), right while Home drew its first content.
        applicationScope.launch {
            StartupSettled.await()
            runCatching { innerTubeClient.warmPoTokens() }
        }
        applicationScope.launch {
            // Best-effort: a startup DB write that throws (e.g.
            // SQLiteFullException on a device the user filled with FLAC) must
            // not take down onCreate on EVERY launch — that's a crash loop from
            // housekeeping. Degrade like the sibling repairs below.
            runCatching { musicRepository.runMigrations() }
                .onFailure { Log.w("StashStartup", "runMigrations failed", it) }
        }
        // A song cancelled on its own before this build must stay out (LoneCancelBackfill). One
        // quick UPDATE; a sync's requeue and a playlist's Download wait for it (ensureRan).
        applicationScope.launch { maybeMarkLoneCancels() }
        // Hand back IN_PROGRESS download_queue rows left over from an
        // interrupted worker run / process death, or they linger forever showing
        // "downloading". Only claims no live job holds: WorkManager can restart a
        // worker in this new process before this coroutine runs, and resetting the
        // row that worker just claimed let another runner download the song twice.
        applicationScope.launch {
            runCatching {
                val reset = downloadJobs.releaseDeadClaims(downloadQueueDao)
                if (reset > 0) Log.i("StashStartup", "reset $reset stale IN_PROGRESS download rows -> PENDING")
            }.onFailure { Log.w("StashStartup", "stale IN_PROGRESS reset failed", it) }
            // Then pick waiting downloads back up (#474), Stash Mixes on or off: a
            // run cancelled or cut short leaves them otherwise until the next tap.
            // Only when something waits, and under the background constraints: the
            // songs a sync queued (the resume run) and the ones the user asked for
            // (the drain). Not while the user has paused downloads.
            try {
                downloadQueueResumer.resume(com.stash.core.data.sync.ResumeTrigger.AUTO)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("StashStartup", "resuming waiting downloads failed", e)
            }
        }
        // Switching Download mode from Online to Offline: the songs a sync queued (listed under
        // "Downloads when you switch to Offline") start now, not at the next app start.
        applicationScope.launch {
            streamingPreference.enabled
                .distinctUntilChanged()
                .drop(1)
                .collect { online ->
                    if (online) return@collect
                    try {
                        downloadQueueResumer.resume(com.stash.core.data.sync.ResumeTrigger.AUTO)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("StashStartup", "resuming downloads after switching to Offline failed", e)
                    }
                }
        }
        // An extra Spotify account's sign-in is kept outside the database, under its row id: a full
        // restore (which restarts the app into here) can bring a database without that row, and a
        // removal cut short leaves the sign-in behind. Forget those; every other sign-in stays.
        applicationScope.launch {
            runCatching { spotifyExtraSignInCleanup.clearOrphans() }
                .onFailure { Log.w("StashStartup", "clearing orphaned Spotify sign-ins failed", it) }
        }
        // Logins an older version saved readable are sealed where they lie (LoginSeal). The supporter token and the
        // Tidal pass seal their own when they load. A read each when there is nothing to do; never throws.
        applicationScope.launch {
            qbdlxCredentialStore.sealSaved()
            lastFmSessionPreference.sealSaved()
            listenBrainzPreference.sealSaved()
            communityKeyStore.sealSaved()
        }
        // A playlist delete cut short by the process dying: its playlist is hidden and half
        // emptied, so finish it (last look L-N1).
        applicationScope.launch {
            runCatching { musicRepository.finishInterruptedPlaylistDeletes() }
                .onFailure { Log.w("StashStartup", "finishing interrupted playlist deletes failed", it) }
        }
        applicationScope.launch { savedPlaylists.get().followLibrary() }
        applicationScope.launch {
            runCatching { musicRepository.ensureDownloadsMixSeeded() }
                .onFailure { Log.w("StashStartup", "ensureDownloadsMixSeeded failed", it) }
        }
        // A wrong-match swap cut short by the app being killed (#531): put the
        // old file back, or drop its set-aside copy, before any swap runs.
        applicationScope.launch {
            runCatching { swapCoordinator.recoverInterruptedSwaps() }
                .onFailure { Log.w("StashStartup", "interrupted swap recovery failed", it) }
        }
        // One-shot repair (2026-07-05): pre-v0.9.73 lyrics fetches stamped
        // transient failures (timeouts/429s/DNS during bulk bursts) as
        // permanent 0L misses — forensics showed ~72% of "No lyrics found"
        // tracks have lyrics available. Reset those stamps to NULL once so
        // each track re-fetches on its next sheet open. Post-fix 0L stamps
        // are trustworthy, hence the never-again preference gate.
        applicationScope.launch {
            runCatching {
                val prefs = getSharedPreferences("stash_migrations", MODE_PRIVATE)
                if (!prefs.getBoolean(LYRICS_MISS_RESET_KEY, false)) {
                    val reset = trackDao.resetMissedLyricsStamps()
                    prefs.edit().putBoolean(LYRICS_MISS_RESET_KEY, true).apply()
                    Log.i("StashStartup", "reset $reset poisoned lyrics miss-stamps -> NULL")
                }
            }.onFailure { Log.w("StashStartup", "lyrics miss-stamp reset failed", it) }
        }
        // (The lossless prefetch cache now prunes itself on insert — see
        // LosslessUrlPrefetcher.warmUp. It used to be swept by a 60s loop
        // launched here, which woke for the entire life of the process to
        // sweep a map that is empty unless the user is browsing.)
        applicationScope.launch {
            // Best-effort prewarm: initialize, freshen yt-dlp to the latest
            // nightly, and warm the player-JS + QuickJS + EJS caches so the
            // first real user preview/download pays neither the ~14 s
            // cold-start cost nor the nightly-update latency. This shares the
            // once-per-session gate with the download path (DownloadExecutor),
            // so whichever runs first does the work and the other returns
            // immediately — downloads are still hard-gated on a fresh binary.
            //
            // Gated, because this is speculative work with a real price: a
            // nightly binary download plus a throwaway YouTube extraction
            // through QuickJS, on EVERY cold start, for a user who may never
            // preview or stream anything. Offline it cannot even succeed.
            //
            // Skipping it in offline mode does not slow downloads down where
            // anyone can feel it: the download path calls ensureFreshened()
            // itself, inside a worker, where the one-off cost is invisible.
            // The latency this prewarm exists to hide is the first stream
            // resolve; streaming is always allowed, so gate on network only.
            //
            // Not under Battery Saver either: a nightly download and a QuickJS extraction are the
            // heaviest thing a cold start does, and downloads still freshen it themselves.
            //
            // And not before the start has settled (StartupSettled), at background priority: the
            // extraction's python and QuickJS took ~3.5 s of CPU in the first 6 s of a cold start,
            // on the two big cores, which pushed the main thread onto the little ones while Home
            // drew (Pixel 5, 2026-12-12).
            StartupSettled.await()
            if (!saverAtStart && connectivityMonitor.isConnected()) {
                ytDlpManager.prewarm()
            }
        }
        // Warm up music.youtube.com TLS + DNS in the first 2s of launch so
        // the first search request doesn't pay the full handshake cost.
        // Search still works in offline mode, so this is gated on having a
        // network at all rather than on the streaming preference — offline
        // it is a guaranteed-to-fail request that wakes the radio.
        applicationScope.launch {
            // Battery Saver: the first search pays its own handshake instead.
            if (saverAtStart || !connectivityMonitor.isConnected()) return@launch
            runCatching {
                okHttpClient.newCall(
                    Request.Builder().url("https://music.youtube.com/").head().build(),
                ).execute().close()
            }
        }
        // Off the main thread: scheduling reads the job's state first, to
        // re-enqueue one that has finished (a FAILED periodic job never runs again).
        applicationScope.launch {
            YtDlpUpdateWorker.schedulePeriodicUpdate(this@StashApplication)
            UpdateCheckWorker.schedulePeriodicCheck(this@StashApplication)
            LoudnessBackfillWorker.schedulePeriodic(this@StashApplication)
            TuningBackfillWorker.schedulePeriodic(this@StashApplication)
            // Genres of listened artists for Top genres in "Your listening". Not behind the Stash
            // Mixes switch like TagEnrichmentWorker: listening stats don't depend on mixes.
            ArtistGenreWorker.schedulePeriodic(this@StashApplication)
            // Your record's taste once a day (nothing without an import): the mixes follow the newest plays
            com.stash.feature.record.taste.RecordTasteWorker.schedule(this@StashApplication)
            com.stash.data.lyrics.worker.SpicyLyricsExpiryWorker.schedulePeriodic(this@StashApplication)
            autoBackups.ensureScheduled()
        }
        // Auto-sync used to be one delayed chain that nothing re-armed, so an
        // upgrading user with it on has no daily trigger yet. KEEP leaves an
        // existing trigger's time alone; with Auto-sync off, a leftover is cleared.
        applicationScope.launch {
            runCatching { syncScheduler.ensureDailySync(syncPreferencesManager.preferences.first()) }
                .onFailure { Log.w("StashStartup", "daily sync trigger check failed", it) }
        }

        // Stash Mixes scheduling. Daily refresh for mix regeneration,
        // separate daily tag enrichment (unmetered+charging), separate
        // daily discovery-queue drain (unmetered+charging). All three
        // are idempotent periodic registrations.
        // v0.9.26 (issues #56, #57): all Stash Mix infrastructure is gated
        // on the user-facing opt-out toggle. When disabled, the workers
        // never schedule (and any survivors from a previous install are
        // cancelled by MusicRepositoryImpl.applyStashMixesEnabled on
        // first toggle), the built-in recipes/playlists stay inactive,
        // and Home/Library don't surface them.
        applicationScope.launch {
            // Before anything below reads the Data saver mirror for a constraint.
            dataSaverMirrored.await()
            val stashMixesEnabled = stashMixPreference.current()
            if (!stashMixesEnabled) {
                // Best-effort cancel of any periodic work left over from an
                // earlier run where the toggle was on. Idempotent.
                val wm = WorkManager.getInstance(applicationContext)
                MusicRepositoryImpl.STASH_MIX_WORK_NAMES.forEach { wm.cancelUniqueWork(it) }
                return@launch
            }
            // Guarded on its own (the scope's handler would only stop the
            // crash): a seed or retune write that fails must not also skip the
            // worker scheduling below on every launch.
            var recipesRetuned = false
            try {
                maybeReseedStashMixes()
                StashMixDefaults.seedIfNeeded(stashMixRecipeDao)
                // `or`, not `||`: both retunes always run.
                recipesRetuned = maybeRetuneStashDiscover() or maybeRetuneStashMixes()
                maybeRemoveRetiredBuiltinMixes()
                maybeCleanupDiscoveryLibraryHits()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("StashStartup", "Stash Mix seed/retune failed", e)
            }
            // Issue #255: activate/deactivate the "Recommended by Last.fm"
            // recipe BEFORE the one-shot refresh below, so a freshly
            // reconciled recipe is picked up by that same run instead of
            // waiting for tomorrow's periodic cycle.
            runCatching { lastFmRecommendationSource.reconcile() }
                .onFailure { Log.w("StashStartup", "lastfm recommendation reconcile failed", it) }
            // A full one-shot refresh so mixes populate without waiting for the
            // 24-hour periodic cycle, but at most about once a day: it calls
            // Last.fm (personas, similar tracks) and drains discovery, and since
            // idle-stop the process cold-starts several times a day. An empty
            // mix (new install, reseed, a newly activated recipe) or a retune
            // this launch is built now regardless. See StashMixRefreshStamp.
            val mixNeedsBuilding = recipesRetuned || try {
                stashMixRecipeDao.activeEmptyMixIds().isNotEmpty()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("StashStartup", "empty-mix check failed; refreshing to be safe", e)
                true
            }
            if (StashMixRefreshStamp(this@StashApplication).coldStartRefreshDue(mixNeedsBuilding)) {
                StashMixRefreshWorker.enqueueOneTime(this@StashApplication)
            } else {
                Log.i("StashStartup", "Stash Mix cold-start refresh skipped: a full refresh ran within the last 20 h")
            }
            StashMixRefreshWorker.schedulePeriodic(this@StashApplication)
            val mode = downloadNetworkPreference.current()
            TagEnrichmentWorker.schedulePeriodic(this@StashApplication, mode)
            StashDiscoveryWorker.schedulePeriodic(this@StashApplication, mode)
            TrackInfoEnrichmentWorker.schedulePeriodic(this@StashApplication)
            // Battery Saver: the one-shot enrichment pass below waits for a start without it (the
            // periodic one above is Android's to defer).
            if (saverAtStart) return@launch
            // First-launch one-shot so users with a fresh install don't
            // wait 24h for the first enrichment pass. KEEP policy means
            // a re-launch before the worker completes doesn't re-enqueue.
            TrackInfoEnrichmentWorker.enqueueFirstRun(this@StashApplication)
        }
        // Repair missing album_art_url on tracks downloaded before 0.5.3 —
        // primarily Stash Discover candidates whose match pipeline surfaced
        // no thumbnail (see ArtBackfillWorker KDoc). KEEP policy means the
        // worker is a no-op on every subsequent launch once it completes.
        // After the Data saver mirror is in step: its constraint reads it.
        applicationScope.launch {
            dataSaverMirrored.await()
            ArtBackfillWorker.enqueueOneTime(this@StashApplication)
        }
        // First-launch artist-photo backfill: resolves the official avatar
        // for every artist on the Library Artists tab (see ArtistImageBackfillWorker
        // KDoc). KEEP policy means a re-launch before the worker completes
        // doesn't re-enqueue; re-arms after each sync via SyncFinalizeWorker.
        // Battery Saver: this and the followed-mix check wait for a start without it.
        if (!saverAtStart) ArtistImageBackfillWorker.enqueueOneTime(this)
        // Followed shared mixes: check on start, at most every 6 h (the worker gates per mix).
        if (!saverAtStart) com.stash.core.data.share.SharedMixFollowWorker.enqueue(this, force = false)
        // What this phone shares goes out too if it changed without a sync (a new like, say). Unchanged, nothing is sent.
        if (!saverAtStart) com.stash.core.data.share.SharedMixPublishWorker.enqueue(this)
        // v0.9.11: kick a background sweep that fills in bit-depth +
        // sample-rate for tracks downloaded before the columns existed.
        // The flag is set immediately on enqueue (not after success) so
        // an interrupted worker doesn't re-trigger on every launch — the
        // manual "Refresh quality info" button in Settings → Library
        // Health covers any rows that slipped through, and the worker's
        // own predicate is idempotent.
        maybeEnqueueQualityBackfill()
        // Once the start has settled (StartupSettled): the sweep reads every track row, and it runs on every start
        // (KEEP keeps only unfinished work), 2.4 s from 0.5 s after the start with 35,000 songs on a Pixel 5
        // (2026-12-12), right while Home loaded its content.
        applicationScope.launch {
            StartupSettled.await()
            maybeEnqueueBlocklistIntegrity()
        }
        applicationScope.launch { maybeEnqueueCanonicalRecompute() }
        applicationScope.launch { maybeEnqueueDuplicateCleanup() }
        applicationScope.launch { maybeEnqueueExistingClipCheck() }
        // Also fire a one-shot check on every cold start so a release pushed
        // between periodic-worker windows surfaces within seconds of the
        // next launch — the 24-hour periodic worker alone can leave users
        // waiting up to 48 hours when Android Doze defers the fire. Not under Battery Saver: the
        // periodic check still runs, when Android lets it.
        if (!saverAtStart) UpdateCheckWorker.enqueueOneTimeCheck(this)
        applicationScope.launch { maybeInvalidateArtistCache() }
        // The pin backfill reads sync_enabled as intent. It leaves mixes alone,
        // so it can't race the mix-pin cleanup below.
        applicationScope.launch { maybePinSyncedPlaylists() }
        applicationScope.launch { maybeClearPreFavoriteMixPins() }
        applicationScope.launch { maybeHideEmptyYouTubePlaylists() }
        applicationScope.launch { maybeBackfillCodecsFromExtension() }
        applicationScope.launch { maybeBackfillTrackAlbums() }
        applicationScope.launch { maybePurgeRetiredSourceArtifacts() }
        applicationScope.launch { maybePurgeSpicyLyrics() }
        // Every start until it has moved (a Keystore failure keeps the old keys for the next one).
        applicationScope.launch { ownTidalServerMigration.run() }
        applicationScope.launch { relabelYouTubeRowsClaimingSpotify() }
        // One-shot: seed the streaming Wi-Fi quality tier from the user's
        // current download tier on first run, so existing users' streaming
        // quality inherits their download choice instead of silently changing.
        // migrateIfNeeded() is internally idempotent (no-op after first run).
        applicationScope.launch { streamingQualityPreferences.migrateIfNeeded() }
        // 0.9.130 (rama «Transiciones de carátulas 2»): Cover animations' initial state — OFF.
        // Applied ONCE per install, on the first launch of this version: an update from 0.9.129
        // (whatever it carried) and a clean install of 0.9.130 both land with the master switch
        // off, and the migration's flag (cover_animations_migrated_v0_9_130) is marked in the
        // same single write, so the initial state and its "never again" mark can never be torn
        // apart. From then on NOTHING writes the switch except the listener's own flip: on or
        // off, the choice survives every session and every future update — no version past
        // 0.9.130 forces or resets it again. A failure leaves the flag unset, so the next launch
        // tries once more; once applied, it is final.
        applicationScope.launch {
            runCatching { caratulasTransitionPreference.migrateMasterDefaultOnce() }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Log.w("StashMigration", "cover animations' initial state not applied; the next launch tries again", it)
                }
        }
        // Data saver: mirror the switch for the callers that can't suspend (worker constraints,
        // picture sizes) and re-schedule the art/metadata workers whenever it flips. For the app's
        // lifetime: a read error re-subscribes after a pause instead of ending the collection, so
        // one DataStore hiccup can't leave the mirror stuck for the session (onSwitch never throws).
        applicationScope.launch {
            streamingQualityPreferences.saveData
                .distinctUntilChanged()
                .retryWhen { cause, attempt ->
                    Log.w("StashStartup", "Data saver switch unreadable (try ${attempt + 1}); reading it again", cause)
                    delay(DATA_SAVER_RETRY_STEP_MS * (attempt + 1).coerceAtMost(DATA_SAVER_RETRY_MAX_STEPS))
                    true
                }
                .collect { dataSaverBackgroundWork.onSwitch(it) }
        }
        // Auto-enqueue the v0.9.35 metadata backfill once per version.
        // Idempotent (re-installing the same binary does not re-enqueue).
        applicationScope.launch {
            metadataBackfillScheduler.scheduleIfNeeded()
        }
        applicationScope.launch {
            try {
                com.stash.data.download.backfill.TagLookupPass.scheduleIfOwed(applicationContext, owedTagLookups)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("StashStartup", "tag lookup pass not queued", e)
            }
        }
        // Before a sync can ask: an edited song is recognised by the names it came with.
        applicationScope.launch {
            try {
                songEdits.keepFirstNames()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("StashStartup", "edited songs' first names not kept", e)
            }
        }
        applicationScope.launch {
            try {
                com.stash.data.download.files.SongFileWork.scheduleIfOwed(applicationContext, songEdits)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("StashStartup", "edited songs' files not queued", e)
            }
        }
        // No automatic lyrics walk over the library (owner decision 2026-10-21): the word-synced
        // upgrade runs only when the user asks (Settings → Playback → Lyrics → "Re-check library",
        // or Library Health). One left queued by the retired once-per-release pass is cancelled.
        applicationScope.launch {
            runCatching { lyricsUpgradeTrigger.cancelRetiredAutoRun() }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Log.w("StashMigration", "retired lyrics upgrade cancel failed", it)
                }
        }

        // v0.9.30 Path A: AvailabilityCheckWorker + AvailabilityRecheckWorker
        // were removed when Library reverted to downloaded-only. They populated
        // is_streamable for the "show streamable rows in Library" surface that
        // no longer exists. Streaming-tap availability is determined per-call
        // by the streaming chain at the moment the user taps a search result.

        // Start the local listening-history recorder + optional Last.fm
        // and YouTube Music scrobbler. All are safe to start unconditionally —
        // they no-op until configuration/authentication is in place, and the
        // recorder just observes the player regardless of whether scrobbling is on.
        listeningRecorder.start()
        lastFmScrobbler.start()
        youTubeHistoryScrobbler.start()
        discordRpcCoordinator.start()
        cloudUploads.start()
        // Generic listen sinks (ListenBrainz). No-ops until connected.
        listenSinkCoordinator.start()

        // Wire the reactive triggers (breaker reset, allowance reset, Download
        // quality change, Tidal free again) that enqueue LosslessRetryWorker
        // for the strict-FLAC deferred set. Touching the @Inject field here forces Hilt
        // to construct the singleton if Dagger hasn't already.
        losslessRetryScheduler.start()

        // Download quality replaced the Lossless switch for downloads: store the mode that
        // switch meant (on = Lossless, off = Opus) once, silently, so it never follows the
        // switch, which is now streaming only. A no-op once a mode is stored.
        applicationScope.launch {
            runCatching { losslessSourcePreferences.migrateDownloadMode() }
                .onSuccess { android.util.Log.i("StashApp", "download quality: $it") }
                .onFailure { android.util.Log.w("StashApp", "download mode migration failed", it) }
        }
    }

    /**
     * The signed lossless config: the cached copy at once, then a fetch now and every 6 h.
     *
     * Under Battery Saver the fetch waits for Saver to turn off while the last SUCCESSFUL fetch is
     * under [LOSSLESS_CONFIG_MAX_AGE_UNDER_SAVER_MS] old and a cached copy is there to use; it runs
     * at once with no cache (a first launch whose fetch failed), and at the latest when that success
     * turns a day old, Saver or not: the relay key rotates through this config, so a phone that
     * keeps Saver on all the time must still pick a new one up. See
     * [com.stash.core.common.power.SaverDeferral.startWhenDue].
     *
     * All on [applicationScope] (IO): the first SharedPreferences read loads the file from disk.
     */
    private fun startLosslessConfig() {
        applicationScope.launch {
            val prefs = getSharedPreferences(BATTERY_SAVER_PREFS, MODE_PRIVATE)
            // Stamped only by a refresh that applied a fresh, verified config: a failed attempt
            // (offline, a captive portal) must never count as a recent fetch.
            launch {
                losslessConfigFetcher.refreshedAt.collect { at ->
                    if (at > 0L) prefs.edit().putLong(KEY_LOSSLESS_CONFIG_REFRESHED_AT, at).apply()
                }
            }
            val start = com.stash.core.common.power.SaverDeferral.startWhenDue(
                saver = batterySaver,
                lastSuccessMs = prefs.getLong(KEY_LOSSLESS_CONFIG_REFRESHED_AT, -1L).takeIf { it >= 0L },
                nowMs = System::currentTimeMillis,
                maxAgeMs = LOSSLESS_CONFIG_MAX_AGE_UNDER_SAVER_MS,
                loadCached = { losslessConfigFetcher.loadCached() },
                // The cache is worth deferring on only when it carries the Tidal relay, the one
                // thing the app reads from it.
                hasCached = { losslessConfigFetcher.tidalRelay.value != null },
                startRefreshing = { losslessConfigFetcher.start(applicationScope) },
            )
            if (start != com.stash.core.common.power.SaverDeferral.Start.SAVER_OFF_AT_START) {
                Log.i("StashStartup", "Battery Saver on: lossless config fetch started ($start)")
            }
        }
    }

    /**
     * Wipe the artist-profile cache exactly once after a parser-format
     * upgrade. Rows written by the pre-fix parser contain empty Popular
     * lists; without invalidation they'd be served for the full 6-hour TTL.
     * A SharedPreferences flag bumped to [ARTIST_CACHE_VERSION] ensures the
     * wipe runs exactly once per install.
     */
    private suspend fun maybeInvalidateArtistCache() {
        val prefs = getSharedPreferences("stash_migrations", MODE_PRIVATE)
        val stored = prefs.getInt("artist_cache_version", 0)
        if (stored < ARTIST_CACHE_VERSION) {
            artistProfileCacheDao.clearAll()
            prefs.edit().putInt("artist_cache_version", ARTIST_CACHE_VERSION).apply()
        }
    }

    private suspend fun maybePurgeSpicyLyrics() {
        val prefs = getSharedPreferences("stash_migrations", MODE_PRIVATE)
        if (prefs.getInt("spicy_lyrics_purge_version", 0) < SPICY_LYRICS_PURGE_VERSION) {
            val purged = lyricsRepository.purgeSpicy(maxAgeMs = null, deleteSidecars = true)
            Log.i("StashMigration", "maybePurgeSpicyLyrics: removed $purged stored Spicy Lyrics row(s) and their files")
            prefs.edit().putInt("spicy_lyrics_purge_version", SPICY_LYRICS_PURGE_VERSION).apply()
        }
        runCatching { lyricsRepository.purgeSpicy() }
            .onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.w("StashMigration", "Spicy Lyrics expiry failed", it)
            }
    }


    /**
     * One-shot cleanup after a source is removed: deletes credentials and
     * toggles it left behind, so no stale third-party login state lingers on
     * disk. Runs exactly once per install via a SharedPreferences version flag.
     *
     * v1 — antra: the harvested antra.hoshi.cfd session cookie / cf_clearance /
     *      username, plus the retired `force_antra_only` toggle.
     * v2 — the shipped qbdlx token pool: `cached_pool` held OTHER PEOPLE's
     *      plaintext Qobuz tokens, and `force_amz_only` outlived the amz source.
     *      The pool purge also runs lazily inside
     *      [QbdlxCredentialStore.loginCredential], but that never fires for a
     *      user who keeps lossless off — so it has to run here too, or their
     *      copy of those tokens stays on disk indefinitely.
     * v3 — arcod: the `arcod_credentials` DataStore (the user's arcod.xyz
     *      Supabase access + refresh tokens), `force_arcod_only`, and the retired
     *      rescue-banner flag. Nothing opens that DataStore any more, so the file
     *      is deleted outright.
     * v4 — the shared Qobuz relay and squid.wtf: the custom relay endpoint
     *      (`custom_lossless_endpoint`) and the squid.wtf captcha cookie
     *      (`squid_wtf_captcha_verified_at`, `squid_wtf_captcha_set_at_ms`),
     *      whose Settings fields went with them.
     */
    private suspend fun maybePurgeRetiredSourceArtifacts() {
        val prefs = getSharedPreferences("stash_migrations", MODE_PRIVATE)
        val stored = prefs.getInt("antra_purge_version", 0)
        if (stored < ANTRA_PURGE_VERSION) {
            losslessSourcePreferences.purgeRetiredSourceKeys()
            streamingPreference.purgeRetiredKeys()
            qbdlxCredentialStore.purgeRetiredPoolKeys()
            java.io.File(filesDir, "datastore/arcod_credentials.preferences_pb").delete()
            prefs.edit().putInt("antra_purge_version", ANTRA_PURGE_VERSION).apply()
        }
    }

    /**
     * v0.9.13: One-shot data correction. Tracks downloaded before v0.9.11
     * defaulted to `file_format = 'opus'` regardless of the actual codec
     * (legacy schema default). New downloads get the correct value via
     * `TrackDao.setFormatAndQuality`, but every pre-existing row was
     * stuck mislabeled — so a downloaded `.flac` file would render
     * "OPUS · 4233 kbps" in Now Playing and undercount in Home FLAC
     * stats. The Library Health backfill fixes this from disk via
     * MMR but only when the user opens that screen.
     *
     * This migration does the cheap correction at app start: for every
     * downloaded track stuck at the legacy `'opus'` default, look at
     * the file_path extension. If it's a recognized codec, write that
     * codec back. We can do this safely because the download workers
     * always name files with the correct extension; the column was the
     * lossy field, not the path.
     */
    /**
     * v0.9.26 — one-shot pass that fills `tracks.album` for every
     * downloaded row whose column is still empty. Two sources, in order:
     *
     *  1. The file's embedded `album` tag (read via MediaMetadataRetriever).
     *     Works for any track tagged by [com.stash.data.download.files.MetadataEmbedder]
     *     when the album was known at download time (sync path always
     *     knows it; the search path knows it after the v0.9.25 fix).
     *  2. The album folder name from the file path. Stash organises files
     *     as `music/<artist-slug>/<album-slug>/title.ext`, so the
     *     second-to-last path segment is the album slug. We de-kebab it
     *     for a readable title-case fallback. Lossy on capitalisation
     *     and special characters but recovers correctly for almost all
     *     real albums.
     *
     * Albums that can't be resolved by either source stay empty (the
     * track was downloaded before any album context existed). They'll
     * fill in when the user visits the album page in Search via the
     * [com.stash.feature.search.AlbumDiscoveryViewModel] backfill path.
     *
     * Gated by [ALBUM_BACKFILL_VERSION] so each rollout runs once per
     * install. Cheap idempotency — the predicate is `album = ''`, so a
     * partial run picks up where it left off on the next launch.
     */
    private suspend fun maybeBackfillTrackAlbums() {
        val prefs = getSharedPreferences("stash_migrations", MODE_PRIVATE)
        val stored = prefs.getInt("album_backfill_version", 0)
        if (stored >= ALBUM_BACKFILL_VERSION) return

        val rows = runCatching { trackDao.tracksNeedingAlbumBackfill() }
            .onFailure { Log.w("StashMigration", "tracksNeedingAlbumBackfill failed", it) }
            .getOrDefault(emptyList())

        if (rows.isEmpty()) {
            prefs.edit().putInt("album_backfill_version", ALBUM_BACKFILL_VERSION).apply()
            return
        }

        var filledAlbum = 0
        var filledAlbumArtist = 0
        for (row in rows) {
            val path = row.filePath
            // Prefer the embedded tag — it's lossless on capitalisation
            // and special characters.
            val fromTag = runCatching { audioExtractor.extractAlbum(path) }
                .onFailure { e -> Log.w("StashMigration", "extractAlbum failed for ${row.id}: ${e.message}") }
                .getOrNull()
            val albumFolder = java.io.File(path).parentFile
            val artistFolder = albumFolder?.parentFile
            val album = fromTag ?: dekebabTitle(albumFolder?.name)
            if (!album.isNullOrBlank()) {
                runCatching { trackDao.updateAlbumIfEmpty(row.id, album) }
                    .onSuccess { filledAlbum++ }
                    .onFailure { e -> Log.w("StashMigration", "updateAlbumIfEmpty failed for ${row.id}: ${e.message}") }
            }
            // album_artist: lifted from the file's artist folder so the
            // Library Albums query can disambiguate two "Singles" releases
            // by different artists. Lossy on capitalisation (folder names
            // are kebab-cased) but groups correctly — the display name will
            // be whichever artist string we already store per-track once
            // the cleanup is shipped end-to-end.
            val albumArtist = dekebabTitle(artistFolder?.name)
            if (!albumArtist.isNullOrBlank()) {
                runCatching { trackDao.updateAlbumArtistIfEmpty(row.id, albumArtist) }
                    .onSuccess { filledAlbumArtist++ }
                    .onFailure { e -> Log.w("StashMigration", "updateAlbumArtistIfEmpty failed for ${row.id}: ${e.message}") }
            }
        }
        Log.i(
            "StashMigration",
            "maybeBackfillTrackAlbums: scanned ${rows.size} rows, " +
                "filled $filledAlbum album values, $filledAlbumArtist album_artist values",
        )
        prefs.edit().putInt("album_backfill_version", ALBUM_BACKFILL_VERSION).apply()
    }

    /** De-kebab a folder slug back into a readable Title Case string. */
    private fun dekebabTitle(slug: String?): String? =
        slug?.takeIf { it.isNotBlank() }
            ?.replace('-', ' ')
            ?.split(' ')
            ?.joinToString(" ") { word -> word.replaceFirstChar { it.titlecase() } }

    private suspend fun maybeBackfillCodecsFromExtension() {
        val prefs = getSharedPreferences("stash_migrations", MODE_PRIVATE)
        val stored = prefs.getInt("codec_backfill_version", 0)
        if (stored >= CODEC_BACKFILL_VERSION) return

        val rows = runCatching { trackDao.getOpusDefaultedTracks() }
            .onFailure { Log.w("StashMigration", "getOpusDefaultedTracks failed", it) }
            .getOrDefault(emptyList())

        var updated = 0
        rows.forEach { row ->
            val ext = row.filePath.substringAfterLast('.', "").lowercase()
            if (ext.isBlank() || ext == "opus") return@forEach
            if (ext in KNOWN_CODECS) {
                runCatching { trackDao.updateFileFormat(row.id, ext) }
                    .onSuccess { updated++ }
                    .onFailure { e -> Log.w("StashMigration", "updateFileFormat failed for ${row.id}", e) }
            }
        }
        Log.i(
            "StashMigration",
            "maybeBackfillCodecsFromExtension: scanned ${rows.size}, corrected $updated rows",
        )
        prefs.edit().putInt("codec_backfill_version", CODEC_BACKFILL_VERSION).apply()
    }

    /**
     * One-shot reset of the Stash Mix recipe set. Used when the shipped
     * defaults change meaningfully — e.g. the 0.4.1 switch from the
     * original seven recipes to a single "Stash Discover" flagship. We
     * delete every builtin recipe *and* its materialized playlist (which
     * also removes its playlist_tracks rows via FK cascade), then let
     * [StashMixDefaults.seedIfNeeded] repopulate with whatever the new
     * defaults are. Gated by [STASH_MIX_RECIPE_VERSION] so each rollout
     * runs exactly once per install.
     *
     * User-created mixes are untouched — only `is_builtin = 1` rows get
     * wiped, so a future custom mix-builder doesn't lose data here.
     */
    private suspend fun maybeReseedStashMixes() {
        val prefs = getSharedPreferences("stash_migrations", MODE_PRIVATE)
        val stored = prefs.getInt("stash_mix_recipe_version", 0)
        if (stored < STASH_MIX_RECIPE_VERSION) {
            val playlistIds = stashMixRecipeDao.getBuiltinPlaylistIds()
            val removedRecipes = stashMixRecipeDao.deleteAllBuiltins()
            playlistIds.forEach { playlistDao.deleteById(it) }
            Log.i(
                "StashMigration",
                "maybeReseedStashMixes: removed $removedRecipes builtin recipes " +
                    "+ ${playlistIds.size} materialized playlists",
            )
            prefs.edit()
                .putInt("stash_mix_recipe_version", STASH_MIX_RECIPE_VERSION)
                .apply()
        }
    }

    /**
     * One-shot tuning migration that updates an existing "Stash Discover"
     * recipe's knobs in place — no wipe, no cascade. Gated by
     * [STASH_DISCOVER_TUNING_VERSION] so each ratio/length change ships
     * exactly once per install. Fresh installs skip this because
     * [StashMixDefaults] already seeds with the new values.
     *
     * @return true when a retune ran this launch, so the cold start rebuilds the mixes now.
     */
    private suspend fun maybeRetuneStashDiscover(): Boolean {
        val prefs = getSharedPreferences("stash_migrations", MODE_PRIVATE)
        val stored = prefs.getInt("stash_discover_tuning_version", 0)
        if (stored >= STASH_DISCOVER_TUNING_VERSION) return false
        val updated = stashMixRecipeDao.retuneBuiltin(
            name = "Stash Discover",
            discoveryRatio = 1.0f,
            freshnessWindowDays = 14,
            targetLength = 50,
            affinityBias = 0.0f,
            seedStrategy = "TAG_GRAPH",
            moodKeysCsv = "",
            tagSampleDepth = 0,
        )
        if (updated > 0) {
            Log.i(
                "StashMigration",
                "Retuned Stash Discover to discovery_ratio=1.0 ($updated row)",
            )
        }
        prefs.edit()
            .putInt("stash_discover_tuning_version", STASH_DISCOVER_TUNING_VERSION)
            .apply()
        return true
    }

    /**
     * One-shot builtin-recipe retune, gated by [STASH_MIX_RECIPE_TUNING_VERSION]
     * so each tuning ships exactly once per install. Fresh installs skip it
     * because [StashMixDefaults] already seeds the current values.
     *
     * - v1 (v0.9.20 pivot): Daily Discover + Deep Cuts moved to recommendation-
     *   substrate (85% discovery / 15% library); Deep Cuts went NONE → TRACK_SIMILAR.
     * - v2 (v0.9.40 tag engine): Deep Cuts re-pointed TRACK_SIMILAR → TAG_GRAPH with
     *   tagSampleDepth=15 (fixes it surfacing only already-downloaded library tracks).
     *   Since this iterates every builtin, First Listen (already TAG_GRAPH) is also
     *   re-tuned and — like Deep Cuts — now seeds via the tag engine
     *   (RecipeTagResolver → TagPoolBuilder), falling back to the user's top genres
     *   for builtins with no explicit tags. Daily Discover stays ARTIST_SIMILAR.
     * - v3: Daily Discover 100% recommendations (discoveryRatio 0.85 → 1.0): its 5
     *   download places, which barely ever changed, go to 5 more finds.
     *
     * @return true when a retune ran this launch, so the cold start rebuilds the mixes now.
     */
    private suspend fun maybeRetuneStashMixes(): Boolean {
        val prefs = getSharedPreferences(StashMixDefaults.TUNING_PREFS_NAME, MODE_PRIVATE)
        // A replace-restore removes this key (StashMixDefaults.rearmRetune), so a backup's old recipe values are retuned too.
        val stored = prefs.getInt(StashMixDefaults.TUNING_VERSION_KEY, 0)
        if (stored >= STASH_MIX_RECIPE_TUNING_VERSION) return false

        val totalUpdated = StashMixDefaults.retuneBuiltins(stashMixRecipeDao)
        Log.i(
            "StashMigration",
            "Retuned $totalUpdated builtin mix recipe(s) to v$STASH_MIX_RECIPE_TUNING_VERSION",
        )
        prefs.edit()
            .putInt(StashMixDefaults.TUNING_VERSION_KEY, STASH_MIX_RECIPE_TUNING_VERSION)
            .apply()
        return true
    }

    /**
     * v0.9.40: retire the "Deep Cuts" and "First Listen" built-in mixes —
     * Daily Discover is now the sole built-in; users build the rest via the
     * Mix Builder. Deletes those recipes (CASCADE removes their discovery_queue
     * rows) AND their materialized playlists, leaving Daily Discover and all
     * user-created mixes untouched. Gated by [STASH_MIX_RETIRED_VERSION] so it
     * runs once per install; fresh installs never seed them (see StashMixDefaults).
     */
    private suspend fun maybeRemoveRetiredBuiltinMixes() {
        val prefs = getSharedPreferences("stash_migrations", MODE_PRIVATE)
        if (prefs.getInt("stash_mix_retired_version", 0) >= STASH_MIX_RETIRED_VERSION) return

        val retired = listOf("Deep Cuts", "First Listen")
        val recipes = stashMixRecipeDao.getBuiltinsByName(retired)
        recipes.mapNotNull { it.playlistId }.forEach { playlistDao.deleteById(it) }
        val removed = stashMixRecipeDao.deleteBuiltinsByName(retired)
        Log.i(
            "StashMigration",
            "Retired $removed builtin mix(es) + ${recipes.count { it.playlistId != null }} playlist(s)",
        )
        prefs.edit()
            .putInt("stash_mix_retired_version", STASH_MIX_RETIRED_VERSION)
            .apply()
    }

    /**
     * PR 7 one-time cleanup: delete pre-PR-6 era "library-hit" discovery
     * DONE rows from `discovery_queue`. Pre-PR-6 StashDiscoveryWorker.handle()
     * canonical-deduped Last.fm candidates against the user's library and
     * linked existing library tracks instead of creating discovery stubs —
     * those rows then surfaced in mixes as "discovery survivors" despite
     * being library content. PR 6's seed-stage pre-filter prevents new
     * library-hits; this migration cleans up the backlog.
     *
     * Gated by [STASH_DISCOVERY_LIBRARY_HIT_CLEANUP_VERSION] so the
     * migration runs exactly once per install. Fresh installs after PR 7
     * have nothing to clean up — the query is a fast no-op.
     */
    private suspend fun maybeCleanupDiscoveryLibraryHits() {
        val prefs = getSharedPreferences("stash_migrations", MODE_PRIVATE)
        val stored = prefs.getInt("stash_discovery_library_hit_cleanup_version", 0)
        if (stored >= STASH_DISCOVERY_LIBRARY_HIT_CLEANUP_VERSION) return

        val deleted = discoveryQueueDao.deleteLibraryHitDoneRows()
        Log.i(
            "StashMigration",
            "Cleaned up $deleted pre-PR-6 library-hit discovery rows " +
                "(v$STASH_DISCOVERY_LIBRARY_HIT_CLEANUP_VERSION)",
        )
        prefs.edit()
            .putInt("stash_discovery_library_hit_cleanup_version", STASH_DISCOVERY_LIBRARY_HIT_CLEANUP_VERSION)
            .apply()
    }

    /**
     * v0.9.104: the Sync tab's switch decides Home — sync on pins the playlist
     * to the Your playlists rail. Playlists synced before that rule existed
     * were never pinned, so they'd need one off-and-on flip each; this pins
     * them once per install instead (Liked Songs excepted, it has its own
     * card). Mixes are left out: on a mix the pin is its Favorite, and only
     * the user sets that.
     */
    private suspend fun maybePinSyncedPlaylists() {
        val prefs = getSharedPreferences("stash_migrations", MODE_PRIVATE)
        val stored = prefs.getInt("synced_playlists_pin_version", 0)
        if (stored < SYNCED_PLAYLISTS_PIN_VERSION) {
            val pinned = playlistDao.pinSyncedPlaylists(System.currentTimeMillis())
            Log.i("StashMigration", "maybePinSyncedPlaylists: pinned $pinned already-synced playlist(s) to Home")
            prefs.edit().putInt("synced_playlists_pin_version", SYNCED_PLAYLISTS_PIN_VERSION).apply()
        }
    }

    /**
     * Once per install (and again after a restored backup re-arms it), see
     * [com.stash.core.data.db.LoneCancelBackfill]: songs cancelled one by one before
     * Clear queue stopped keeping songs out stay out. On IO; a failure is logged there and the
     * next launch tries again.
     */
    private suspend fun maybeMarkLoneCancels() {
        val marked = loneCancelBackfill.ensureRan() ?: return
        Log.i("StashMigration", "maybeMarkLoneCancels: $marked song(s) cancelled on their own before the mark stay out")
    }

    /**
     * 2026-11-02, once per install (and again after a restored backup re-arms it):
     * mixes pinned before Favorite existed lose the pin, and so the heart they never
     * got from the user ([MixPinCleanup]).
     */
    private suspend fun maybeClearPreFavoriteMixPins() {
        val result = MixPinCleanup.forContext(this, playlistDao).runOnce() ?: return
        Log.i(
            "StashMigration",
            "maybeClearPreFavoriteMixPins: cleared ${result.cleared} mix pin(s) " +
                "from before Favorite, ${result.kept} left",
        )
    }

    /**
     * Data fix for the green-dot lie: a YouTube stream that a like or a listen saved as a Spotify
     * song (Now Playing rebuilt every stream as one) becomes a YouTube song. Only rows that say
     * Spotify with no Spotify id and a YouTube video id, outside every Spotify playlist
     * ([TrackDao.relabelYouTubeRowsClaimingSpotify]); liked rows included, since a YouTube song in
     * Liked Songs downloads with any service connected. A row with a Spotify id is never touched,
     * and nothing is deleted.
     *
     * At every launch, not once: the UPDATE is idempotent and cheap (one pass over `tracks`; new
     * rows are saved right through TrackSourceRule, so after the first run it finds only a row that
     * left the Spotify playlist that spared it), and a backup from before this fix, restored later,
     * is fixed too. A failure is logged and left for the next launch.
     */
    private suspend fun relabelYouTubeRowsClaimingSpotify() {
        try {
            val relabelled = trackDao.relabelYouTubeRowsClaimingSpotify()
            if (relabelled > 0) Log.i("StashMigration", "relabelYouTubeRowsClaimingSpotify: $relabelled YouTube row(s) no longer marked Spotify")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("StashMigration", "relabelYouTubeRowsClaimingSpotify failed; the next launch tries again", e)
        }
    }

    /**
     * Hides stale YouTube playlists that have zero linked tracks. These
     * are leftovers from syncs that ran before the Option-A auto-enable
     * fix — they got created as empty shells and never populated, but
     * still render as dead "0 track" cards on the Home screen. DiffWorker
     * will re-activate them if the same mix reappears in a future sync.
     * Gated by [YOUTUBE_HIDE_EMPTY_VERSION] so it runs at most once.
     */
    private suspend fun maybeHideEmptyYouTubePlaylists() {
        val prefs = getSharedPreferences("stash_migrations", MODE_PRIVATE)
        val stored = prefs.getInt("youtube_hide_empty_version", 0)
        if (stored < YOUTUBE_HIDE_EMPTY_VERSION) {
            val hidden = playlistDao.hideEmptyYouTubePlaylists()
            Log.i(
                "StashMigration",
                "maybeHideEmptyYouTubePlaylists: hid $hidden empty playlist(s)",
            )
            prefs.edit()
                .putInt("youtube_hide_empty_version", YOUTUBE_HIDE_EMPTY_VERSION)
                .apply()
        }
    }

    /**
     * First-launch sweep. Enqueues [QualityInfoBackfillWorker] once per
     * install and sweep version ([QUALITY_BACKFILL_FLAG]); subsequent
     * launches see the SharedPreferences flag and skip. The first sweep was
     * v0.9.11's; the second came with the Library's sample rate filter, for
     * the songs imported or recognised on disk in between, which were saved
     * without a rate. Constraints require not-low-battery so a Doze
     * cycle doesn't kick this off mid-flight on a dying phone — the
     * worker is purely background polish.
     */
    private fun maybeEnqueueQualityBackfill() {
        val prefs = getSharedPreferences("stash_migrations", MODE_PRIVATE)
        if (prefs.getBoolean(QUALITY_BACKFILL_FLAG, false)) return
        QualityInfoBackfillWorker.enqueue(
            applicationContext,
            constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build(),
        )
        prefs.edit().putBoolean(QUALITY_BACKFILL_FLAG, true).apply()
        Log.i("StashMigration", "maybeEnqueueQualityBackfill: enqueued the quality-info backfill")
    }

    /**
     * v0.9.15: One-shot cleanup of tracks that leaked back during the
     * v0.9.13/14 broken-flag era. Walks every tracks row whose stored
     * canonical identity matches `track_blocklist` and tears it down.
     *
     * Uses [androidx.work.ExistingWorkPolicy.KEEP] so a re-launch before
     * the worker completes doesn't re-enqueue. Idempotent on subsequent
     * runs (matched rows are gone after the first pass).
     */
    private fun maybeEnqueueBlocklistIntegrity() {
        androidx.work.WorkManager.getInstance(applicationContext)
            .enqueueUniqueWork(
                "blocklist_integrity_v1",
                androidx.work.ExistingWorkPolicy.KEEP,
                androidx.work.OneTimeWorkRequestBuilder<
                    com.stash.core.data.sync.workers.BlocklistIntegrityWorker
                >().build(),
            )
        Log.i("StashMigration", "maybeEnqueueBlocklistIntegrity: enqueued v0.9.15 cleanup sweep")
    }

    /**
     * Schema 55: rows that songs saved from Search, a stream, a like or a hand-off wrote in the
     * old strict words get the one loose rule's canonical words, so lookups find them
     * ([com.stash.core.data.sync.workers.CanonicalRecomputeWorker]; no row is merged or deleted).
     * Enqueued on every start until it finishes once (a restored older backup re-arms it), then
     * this is a single DataStore read. A sync that gets there first runs it inline.
     */
    private suspend fun maybeEnqueueCanonicalRecompute() {
        runCatching {
            if (com.stash.core.data.sync.workers.CanonicalRecomputeWorker.enqueueIfPending(this, canonicalRecomputeState)) {
                Log.i("StashMigration", "maybeEnqueueCanonicalRecompute: enqueued the one-time canonical re-key")
            }
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w("StashMigration", "canonical re-key enqueue failed", it)
        }
    }

    /**
     * Schema 76: the one-time duplicate cleanup ([com.stash.core.data.library.duplicates.DuplicateCleanup]):
     * id-less stubs merged into the row of their song, unused ones removed, two-file cases left for
     * Library Health → Possible duplicates; never a file deleted. Enqueued on every start until it
     * has run once (a restored older backup re-arms it), then this is a single DataStore read. The
     * worker waits while a sync or a mix refresh runs.
     */
    private suspend fun maybeEnqueueDuplicateCleanup() {
        runCatching {
            if (com.stash.core.data.sync.workers.DuplicateCleanupWorker.enqueueIfPending(this, duplicateCleanupState)) {
                Log.i("StashMigration", "maybeEnqueueDuplicateCleanup: enqueued the one-time duplicate cleanup")
            }
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w("StashMigration", "duplicate cleanup enqueue failed", it)
        }
    }

    /**
     * 0.9.125: the one-time check of downloaded FLACs for a clip saved as the song
     * ([com.stash.data.download.clips.ExistingClipCheck]); a clip downloads again, its file kept
     * until the new one lands. Enqueued on every start until it reaches the end, then this is a
     * single DataStore read.
     */
    private suspend fun maybeEnqueueExistingClipCheck() {
        runCatching {
            if (com.stash.data.download.clips.ExistingClipCheckWorker.enqueueIfPending(this, existingClipCheckState)) {
                Log.i("StashMigration", "maybeEnqueueExistingClipCheck: enqueued the one-time check for clips")
            }
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            Log.w("StashMigration", "clip check enqueue failed", it)
        }
    }

    companion object {
        private const val SPICY_LYRICS_PURGE_VERSION = 1

        /**
         * Never-again gate for the one-shot lyrics miss-stamp repair. NOT
         * version-keyed on purpose: post-fix 0L stamps are genuine misses
         * and re-wiping them on every release would refetch known-absent
         * tracks forever.
         */
        private const val LYRICS_MISS_RESET_KEY = "lyrics_miss_reset_done"

        /**
         * Bump whenever a parser change makes existing cached rows produce
         * a worse UX than a fresh fetch. v1 invalidated rows written before
         * the 2026-04-17 Popular-shelf title-matching fix; v2 (2026-11-01)
         * drops rows without the monthly listeners (YouTube's monthly
         * audience, Spotify's monthly listeners), which would otherwise show
         * no count for up to the 6-hour TTL.
         */
        private const val ARTIST_CACHE_VERSION = 2

        /**
         * Bump to re-run [maybePurgeRetiredSourceArtifacts] (one-shot cleanup of
         * credentials a removed source left on disk). v2 adds the qbdlx token
         * pool's cached third-party tokens and the retired amz toggle; v3 the
         * arcod session and toggles; v4 the retired custom relay endpoint and
         * squid.wtf captcha cookie.
         */
        private const val ANTRA_PURGE_VERSION = 4

        /** v0.9.104: pin every already-synced playlist to Home, once. */
        private const val SYNCED_PLAYLISTS_PIN_VERSION = 1

        /** Set once [maybeEnqueueQualityBackfill] has asked for its sweep; a new name asks for one more. */
        private const val QUALITY_BACKFILL_FLAG = "quality_backfill_done_flac_rates"

        /**
         * Bump when [maybeHideEmptyYouTubePlaylists] needs to run again.
         * v1 is the initial rollout that hides stale empty "My Mix N"
         * shells left over from pre-fix syncs.
         */
        private const val YOUTUBE_HIDE_EMPTY_VERSION = 1

        /**
         * Bump when the shipped Stash Mix recipe set changes in a way
         * that should wipe pre-existing builtins on upgrade.
         *  - v1 = the 0.4.1 switch from 7 recipes to a single
         *    "Stash Discover".
         *  - v2 = the 0.9.16 switch from the single "Stash Discover"
         *    flagship to the three-recipe set (Daily Discover / Deep
         *    Cuts / First Listen) — see [StashMixDefaults].
         */
        private const val STASH_MIX_RECIPE_VERSION = 2

        /**
         * Bump to retire built-in mixes on upgrade without wiping the others.
         *  - v1 = the 0.9.40 removal of "Deep Cuts" + "First Listen"
         *    (Daily Discover and all custom mixes are preserved).
         */
        private const val STASH_MIX_RETIRED_VERSION = 1

        /**
         * Bump when the built-in Stash Discover recipe's tunables change
         * and existing installs should adopt them.
         *  - v1 = 2026-04-21 bump of discovery_ratio from 0.25 → 0.6
         *    after audit showed the mix was 100% library.
         *  - v2 = 2026-04-22 bump to 1.0: Stash Discover is now pure
         *    Last.fm recommendations (library slots removed). Tracks
         *    already downloaded from prior Discovery runs stay in the
         *    mix via the re-link pass; the 20-ish library anchors that
         *    used to fill the non-discovery slots drop on next refresh.
         */
        private const val STASH_DISCOVER_TUNING_VERSION = 2

        /**
         * Bump when the built-in Stash Mix recipes' tunables change and
         * existing installs should adopt them.
         *  - v1 = 2026-05-11 v0.9.20 pivot: Daily Discover + Deep Cuts
         *    move from library-substrate to recommendation-substrate
         *    (85% discovery, 15% library). Deep Cuts switches seed
         *    strategy from NONE to TRACK_SIMILAR.
         *  - v2 = v0.9.40 tag engine: Deep Cuts re-pointed to TAG_GRAPH.
         *  - v3: Daily Discover 100% recommendations.
         */
        private const val STASH_MIX_RECIPE_TUNING_VERSION = 3

        /**
         * Bump when [maybeCleanupDiscoveryLibraryHits] should run again.
         *  - v1 = PR 7 one-time cleanup: removes pre-PR-6 era discovery_queue
         *    DONE rows whose linked track has source != YOUTUBE. Pre-PR-6
         *    StashDiscoveryWorker.handle() canonical-deduped Last.fm
         *    candidates against the library and linked existing library
         *    tracks instead of creating stubs; those rows surfaced in mixes
         *    as "discovery survivors" despite being library content. PR 6's
         *    seed-stage pre-filter prevents new ones from being created.
         */
        private const val STASH_DISCOVERY_LIBRARY_HIT_CLEANUP_VERSION = 1

        /**
         * v0.9.13: bump when [maybeBackfillCodecsFromExtension] should run
         * again. v1 = initial rollout that corrects every downloaded
         * track stuck at the legacy `file_format = 'opus'` default
         * inherited from the pre-v0.9.11 schema, by reading the actual
         * extension off the on-disk file path.
         */
        private const val CODEC_BACKFILL_VERSION = 1

        /**
         * v0.9.26: bump when [maybeBackfillTrackAlbums] should run again.
         * v1 = initial album-only rollout.
         * v2 = album + album_artist rollout, after the v24→v25 migration
         *      added the new column. Existing installs that already ran
         *      v1 (and filled `album`) re-enter the worker to populate
         *      `album_artist` from the file path's artist folder.
         */
        private const val ALBUM_BACKFILL_VERSION = 2

        /** What a cold start under Battery Saver remembers: when the lossless config last refreshed. */
        private const val BATTERY_SAVER_PREFS = "stash_battery_saver"
        private const val KEY_LOSSLESS_CONFIG_REFRESHED_AT = "lossless_config_refreshed_at"

        /** Under Battery Saver the lossless config is fetched anyway once its last success is this old. */
        private const val LOSSLESS_CONFIG_MAX_AGE_UNDER_SAVER_MS = 24L * 60 * 60 * 1000

        /** Recognized audio file extensions that the codec-backfill writes back. */
        private val KNOWN_CODECS = setOf(
            "flac", "alac", "wav", "ape", "tta", "wv", "aiff",
            "m4a", "mp3", "ogg", "aac",
        )
    }
}
