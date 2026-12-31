package com.stash.app

import com.stash.core.data.link.MusicLinks
import com.stash.core.data.link.LinkImporter
import android.content.ActivityNotFoundException
import android.content.Context
import com.stash.core.data.sync.workers.UpdateCheckWorker
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.stash.app.navigation.StashScaffold
import com.stash.core.data.prefs.HomeSectionsPreference
import com.stash.core.data.prefs.ThemePreference
import com.stash.core.data.prefs.ThemeSnapshot
import com.stash.core.data.share.ShareApiClient
import com.stash.core.data.share.ShareResult
import com.stash.core.data.weblink.SyncKeys
import com.stash.core.model.ThemeMode
import com.stash.core.model.UiScale
import com.stash.core.model.share.ShareLinks
import com.stash.core.model.share.SharedTrack
import com.stash.core.media.listen.ListenTogetherController
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.ui.components.LocalCreateTrackLink
import com.stash.core.ui.components.LocalListenTogetherRole
import com.stash.core.ui.components.isTv
import com.stash.core.ui.theme.LocalUiScaleMax
import com.stash.core.ui.theme.StashTheme
import com.stash.data.download.files.LocalImportCoordinator
import com.stash.feature.record.imports.RecordIntake
import com.stash.feature.record.imports.RecordShareRouter
import com.stash.data.download.lossless.quota.LosslessQuota
import dagger.hilt.android.AndroidEntryPoint
import com.stash.core.data.social.LikeCoordinator
import com.stash.core.data.social.serviceName
import com.stash.core.media.PlayerRepository
import com.stash.core.media.output.usb.ExclusiveDac
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    companion object {

        /** [pendingDeepLink] prefix for a shared-track link; the link (long, or short `/t/{id}`) follows. */
        const val DEEP_LINK_SHARED_TRACK_PREFIX = "shared_track:"

        /** [pendingDeepLink] prefix for a shared-mix link; the share id follows. */
        const val DEEP_LINK_SHARED_MIX_PREFIX = "shared_mix:"

        /** [pendingDeepLink] prefix for a Listen Together invite; the room code follows. */
        const val DEEP_LINK_LISTEN_PREFIX = "listen:"

        /** A station's link (Sessions, `…/s/{id}`): opens the station's page. */
        const val DEEP_LINK_STATION_PREFIX = "station:"

        /** [pendingDeepLink] prefix for a Link Stash on the web pairing link (`https://stashfm.app/link#1.…`); the link follows. */
        const val DEEP_LINK_WEB_LINK_PREFIX = "weblink:"

        /** [pendingDeepLink] for the update notification: open the update sheet. */
        const val DEEP_LINK_OPEN_UPDATE = "open_update"
        /** [pendingDeepLink] prefix for Stash Bot's notification: its playlist's id follows, 0 for its own screen. */
        const val DEEP_LINK_STASH_BOT_PREFIX = "stash_bot/"
        /** [pendingDeepLink] for a download notification: open the Downloads screen. */
        const val DEEP_LINK_OPEN_DOWNLOADS = "open_downloads"
        /** [pendingDeepLink] prefix for a shared Spotify / YouTube link (text shared to Stash); the link follows. */
        const val DEEP_LINK_MUSIC_LINK_PREFIX = "music_link:"

        /** [pendingDeepLink] prefix for an add-on's manifest link shared to Stash (add-ons phase 4 §2.2); the link follows. */
        const val DEEP_LINK_ADDON_LINK_PREFIX = "addon:"

        /** A pairing link is about 160 characters; anything far longer isn't one. */
        private const val MAX_WEB_LINK = 512

        /** Last theme the app rendered, read synchronously for the first frame; see [onCreate]. */
        private const val THEME_SNAPSHOT_PREFS = ThemeSnapshot.PREFS_NAME
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_AMOLED_DARK = "amoled_dark"

        /**
         * The configuration delta that lays a window out at [scale]: a higher density, and the
         * screen sizes restated in the new dp so `LocalConfiguration` agrees with the layout.
         * Built from an empty [Configuration], whose fields all start "undefined", so it only
         * replaces these four values and every other one (night mode, font scale, locale) keeps
         * following the system. Null at 1.0, or when [base] has no density to scale.
         */
        internal fun uiScaleOverride(base: Configuration, scale: Float): Configuration? {
            if (scale == UiScale.DEFAULT || base.densityDpi <= 0) return null
            val dpi = UiScale.scaledDensityDpi(base.densityDpi, scale)
            return Configuration().apply {
                densityDpi = dpi
                screenWidthDp = UiScale.rescaleDp(base.screenWidthDp, base.densityDpi, dpi)
                screenHeightDp = UiScale.rescaleDp(base.screenHeightDp, base.densityDpi, dpi)
                smallestScreenWidthDp = UiScale.rescaleDp(base.smallestScreenWidthDp, base.densityDpi, dpi)
            }
        }
    }

    @Inject
    lateinit var themePreference: ThemePreference

    @Inject
    lateinit var localImportCoordinator: LocalImportCoordinator

    /** Your record's routing of a mixed share: a Spotify export in it goes to the import, the rest to the local import. */
    @Inject
    lateinit var recordShareRouter: RecordShareRouter

    @Inject
    lateinit var listenTogether: ListenTogetherController

    @Inject
    lateinit var homeSectionsPreference: HomeSectionsPreference

    @Inject
    lateinit var shareApiClient: ShareApiClient

    @Inject
    lateinit var playerRepository: PlayerRepository

    /** Stash's own USB output, for the volume keys; see [dispatchKeyEvent]. */
    @Inject
    lateinit var exclusiveDac: dagger.Lazy<ExclusiveDac>

    @Inject
    lateinit var likeCoordinator: LikeCoordinator

    /** Android's Battery Saver: the UI's continuous loops stand still while it is on (D19). */
    @Inject
    lateinit var batterySaver: com.stash.core.common.power.BatterySaver

    /** The daily lossless allowance: its once-a-day heads-ups (50 left, limit reached) snackbar in [StashScaffold]. */
    @Inject
    lateinit var losslessQuota: LosslessQuota

    /** The one-time duplicate cleanup's "Tidied N duplicate songs", shown once by [StashScaffold]. */
    @Inject
    lateinit var duplicateCleanupState: com.stash.core.data.library.duplicates.DuplicateCleanupState

    /** The one-time check for clips' "Downloading N songs again", shown once by [StashScaffold]. */
    @Inject
    lateinit var existingClipCheckState: com.stash.data.download.clips.ExistingClipCheckState

    /** The Mornye extension that has to be verified again, said once in a snackbar. */
    @Inject
    lateinit var mornyeRunOut: com.stash.core.addons.MornyeRunOut

    /**
     * What every song Share sheet's "Stash link" uses to make a short link (via [LocalCreateTrackLink]). Null on any
     * failure: the sheet then shares the long link, so sharing still works.
     */
    private val createTrackLink: suspend (SharedTrack) -> String? = { track ->
        when (val r = shareApiClient.createTrackLink(track)) {
            is ShareResult.Ok -> r.value.url
            else -> { Log.w("ShareTrack", "short link failed ($r); sharing the long link"); null }
        }
    }

    /**
     * Pending deep-link target read from the launch / new-intent extras.
     * Compose observes this via [StashScaffold]'s `pendingDeepLink`
     * parameter, navigates once, then calls back to clear it via
     * [clearPendingDeepLink].
     */
    private val pendingDeepLink = mutableStateOf<String?>(null)

    /** The window's smallest width before any UI scale, captured in [attachBaseContext]. */
    private var unscaledSmallestWidthDp = 0

    /** The UI scale this instance is laid out at (the user's choice, capped for the window). */
    private var appliedUiScale = UiScale.DEFAULT

    /** Set once [recreate] is asked for, so a second change landing first can't ask twice. */
    private var recreatingForUiScale = false

    /**
     * Settings › Appearance › Display size. The scale goes into the activity's own configuration
     * rather than Compose's `LocalDensity`, because Dialogs, Popups, dropdown menus and bottom
     * sheets each get their own window, and each window's root re-reads the density from the
     * context it was made with. An override here reaches all of them, and `LocalConfiguration`'s
     * screen sizes come out in the same dp the layout uses.
     *
     * The value comes from [ThemeSnapshot], not the DataStore: this runs before the first frame
     * and before Hilt injects anything. `newBase` is always the system's unscaled configuration
     * (each recreate builds a fresh one), so the scale is never applied on top of itself.
     * Notifications, widgets and services use the application context and stay at system size.
     */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        val base = newBase.resources.configuration
        unscaledSmallestWidthDp = base.smallestScreenWidthDp
        appliedUiScale = UiScale.effective(ThemeSnapshot.readUiScale(newBase), unscaledSmallestWidthDp)
        uiScaleOverride(base, appliedUiScale)?.let(::applyOverrideConfiguration)
    }

    /**
     * Keeps the launch snapshot in step with the stored scale, and lays the app out again when the
     * scale this window should have changes. Settings commits on release, not mid-drag, so this
     * fires once per change. It also heals a stale snapshot after a backup restore brought back a
     * different scale: one recreate on the first launch after it, then the two agree.
     *
     * The comparison is on the capped value: a choice above this window's cap that still caps to
     * the same scale only updates the snapshot, so this can never recreate in a loop.
     */
    private fun onUiScalePreference(chosen: Float) {
        if (chosen != ThemeSnapshot.readUiScale(this)) ThemeSnapshot.writeUiScale(this, chosen)
        val wanted = UiScale.effective(chosen, unscaledSmallestWidthDp)
        if (wanted != appliedUiScale && !recreatingForUiScale) {
            recreatingForUiScale = true
            // ViewModels, the nav back stack and saved UI state all survive a recreate, as they do
            // a rotation; playback lives in the service and doesn't notice.
            recreate()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val themeModeFlow: Flow<ThemeMode> = themePreference.themeMode

        // The theme's first frames used to render with SYSTEM / not-AMOLED until
        // the DataStore read landed (~0.4 s measured on a Pixel 5), so a
        // light-theme user on a dark-mode phone saw dark flash to light, and an
        // AMOLED user grey to black, on every cold start. Start from the last
        // theme rendered, kept in plain SharedPreferences like the start tab.
        val themeSnapshot = getSharedPreferences(THEME_SNAPSHOT_PREFS, MODE_PRIVATE)
        val initialThemeMode = themeSnapshot.getString(KEY_THEME_MODE, null)
            ?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } }
            ?: ThemeMode.SYSTEM
        // Pure black is the default, so a first launch's first frame is black too, not a grey flash.
        val initialAmoledDark = themeSnapshot.getBoolean(KEY_AMOLED_DARK, true)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                themePreference.uiScale
                    // A store that can't be read leaves the scale as launched; never crash over it.
                    .catch { Log.w("UiScale", "UI scale unreadable; keeping $appliedUiScale", it) }
                    .collect { onUiScalePreference(it) }
            }
        }

        setContent {
            val themeMode by themeModeFlow.collectAsState(initial = initialThemeMode)
            val amoledDark by themePreference.amoledDark.collectAsState(initial = initialAmoledDark)
            LaunchedEffect(themeMode, amoledDark) {
                themeSnapshot.edit()
                    .putString(KEY_THEME_MODE, themeMode.name)
                    .putBoolean(KEY_AMOLED_DARK, amoledDark)
                    .apply()
            }
            val systemDark = isSystemInDarkTheme()
            val darkTheme = when (themeMode) {
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
                ThemeMode.SYSTEM -> systemDark
            }

            val together by listenTogether.state.collectAsState()
            val room = together as? ListenTogetherState.InRoom
            val role = listenTogetherRole(room)
            val hostName = room?.let { r -> r.members.firstOrNull { it.id == r.hostId }?.name ?: r.hostId?.let { r.names[it] } }
            // Session notices ("Suggested to the host", …) toast on whichever screen is showing.
            val lifecycleOwner = LocalLifecycleOwner.current
            val context = LocalContext.current
            LaunchedEffect(lifecycleOwner) {
                lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    listenTogether.messages.collect { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
                }
            }
            // Player-level notices, on whichever screen is showing. They used to be forwarded
            // into each NowPlayingViewModel's own message flow, which only Now Playing or the
            // open queue sheet collected: a SharedFlow with no subscriber drops what it emits,
            // so a song tapped offline from Library ("Couldn't play this track right now."),
            // "End of offline Mix" and the streaming halt did nothing visible anywhere else.
            LaunchedEffect(lifecycleOwner) {
                lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    // The halt flow replays its last event (replay = 1): skip that one, or every
                    // return to the app would re-announce an outage that is long over.
                    val halts = playerRepository.streamingHaltedEvents
                    merge(
                        playerRepository.userMessages,
                        halts.drop(halts.replayCache.size)
                            .map { halt ->
                                // A speaker's failures are its own (#918): this phone's streaming may be fine.
                                if (halt.onSpeaker) context.getString(R.string.cast_speaker_failing)
                                else "Streaming is failing — try a downloaded track or check your connection"
                            },
                        // A service stopped taking this phone's sign-in: the likes wait, and Settings says so under
                        // the switch; this says it once, now, so a background heart's failure doesn't go unseen.
                        likeCoordinator.mirrorFailures.map { context.getString(R.string.like_mirror_signed_out, it.serviceName) },
                    ).collect { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
                }
            }
            // Open Stash on (#428): the tab the NavHost starts on. Saved across recreation so a
            // restored back stack always sits on the graph it was saved with.
            val startTab = rememberSaveable { homeSectionsPreference.startTabNow }
            val batterySaverOn by batterySaver.isOn.collectAsState()
            StashTheme(darkTheme = darkTheme, amoled = amoledDark) {
                CompositionLocalProvider(
                    com.stash.core.ui.ambient.LocalBatterySaverOn provides batterySaverOn,
                    LocalUiScaleMax provides UiScale.maxFor(unscaledSmallestWidthDp),
                    LocalListenTogetherRole provides role,
                    com.stash.core.ui.components.LocalListenTogetherHostName provides hostName,
                    LocalCreateTrackLink provides createTrackLink,
                ) {
                    // The carátulas runtime, provided once here at the app's root: the playing
                    // song's queue place and the cover hand-over's fixed duration, live, so
                    // every cover-transition surface (mini player, big art, fullscreen art) reads
                    // the same values the same way from wherever in the tree it sits.
                    com.stash.feature.nowplaying.CaratulasRuntimeProvider {
                        StashScaffold(
                            pendingDeepLink = pendingDeepLink.value,
                            onDeepLinkConsumed = { pendingDeepLink.value = null },
                            startTab = startTab,
                            losslessNotices = losslessQuota.noticeEvents,
                            tidyNotices = duplicateCleanupState.pendingNotice,
                            onTidyNoticeShown = duplicateCleanupState::noticeShown,
                            clipNotices = existingClipCheckState.pendingNotice,
                            onClipNoticeShown = existingClipCheckState::noticeShown,
                            runOutNotices = mornyeRunOut.pending,
                            onRunOutNoticeShown = mornyeRunOut::told,
                        )
                    }
                }
            }
        }

        // Handle the initial intent (share target cold-start path,
        // notification deep-link cold-start path, etc). Not on a restore
        // (process death / config change) or a Recents relaunch: those
        // replay the original intent, and the nav back stack is already restored.
        val relaunch = savedInstanceState != null ||
            (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (!relaunch && !handleRecordImportIntent(intent)) {
            handleShareIntent(intent)
            handleDeepLinkIntent(intent)
        }
    }

    /**
     * Every file, folder and picture picker opens through here (the activity result registry). Many TVs have none, and
     * the exception then closed the app. Say so instead, and answer as if the listener had backed out of the picker.
     */
    @Suppress("DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        try {
            super.startActivityForResult(intent, requestCode, options)
        } catch (e: ActivityNotFoundException) {
            // A negative code is a plain startActivity, whose callers have their own answer to this.
            if (requestCode < 0) throw e
            Toast.makeText(this, R.string.no_file_picker, Toast.LENGTH_LONG).show()
            window.decorView.post { activityResultRegistry.dispatchResult(requestCode, RESULT_CANCELED, null) }
        }
    }

    /** The volume key that is down was the DAC's, and so is its release. */
    private var volumeKeyTaken = false

    /** While a song plays on a USB DAC through Stash's own driver, the volume keys are the DAC's ([ExclusiveDac.volumeKey]). */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Channel rocker as transport on TV only, while this activity has a song.
        // Firmware may consume these keys before they reach an app. Volume and navigation remain unchanged.
        if ((event.keyCode == KeyEvent.KEYCODE_CHANNEL_UP || event.keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN) &&
            this.isTv() &&
            playerRepository.shownState.value.currentTrack != null &&
            (listenTogether.state.value as? ListenTogetherState.InRoom)?.isHost != false
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                lifecycleScope.launch {
                    if (event.keyCode == KeyEvent.KEYCODE_CHANNEL_UP) playerRepository.skipNext()
                    else playerRepository.skipToPreviousSong()
                }
            }
            return true
        }
        val louder = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> true
            KeyEvent.KEYCODE_VOLUME_DOWN -> false
            else -> return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            volumeKeyTaken = exclusiveDac.get().volumeKey(louder, repeat = event.repeatCount > 0)
        }
        return volumeKeyTaken || super.dispatchKeyEvent(event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (handleRecordImportIntent(intent)) return
        handleShareIntent(intent)
        handleDeepLinkIntent(intent)
    }

    /**
     * A share that reached this window rather than Your record's intake screen and may hold a Spotify export (a share of mixed
     * types, `*` `/` `*`, matches the audio filters too): routed by [recordShareRouter] in the app's scope, so a recreation of this
     * window halfway can't drop it (the window's grant to the files survives a recreation). The export goes to Your record's
     * import; the rest, or the whole share when nothing in it is an export, to the local import as ever. True when the intent was
     * taken that way (and is cleared, so a recreation doesn't bring it in twice). Shares typed as audio, and the audio the intake
     * screen forwards here, go straight to [handleShareIntent].
     */
    private fun handleRecordImportIntent(intent: Intent?): Boolean {
        if (intent == null || intent.action == Intent.ACTION_VIEW) return false
        if (intent.getBooleanExtra(RecordIntake.EXTRA_FORWARDED, false) || !RecordIntake.mayHoldExport(intent.type)) return false
        val candidates = RecordIntake.urisOf(intent, packageName)
        if (candidates.isEmpty()) return false
        // The local import's own start (a singleton): nothing here holds this window once it's gone
        recordShareRouter.route(intent.type, RecordIntake.streamsOf(intent), candidates, localImportCoordinator::start)
        // Taken: a configuration change replays the Activity's intent, and must not bring the files in again
        setIntent(Intent(intent).apply {
            action = Intent.ACTION_MAIN
            data = null
            removeExtra(Intent.EXTRA_STREAM)
        })
        return true
    }

    /**
     * Reads a deep-link target (the media notification, a shared link, the
     * update notification) from the launch intent and stashes it for Compose
     * to consume on the next frame. No-op for the normal launcher case.
     */
    private fun handleDeepLinkIntent(intent: Intent?) {
        if (intent == null) return

        // The media notification (exact action, no data or extras read): open the full player.
        com.stash.feature.nowplaying.sheet.PlayerSheetDeepLink.targetFor(intent.action)?.let {
            pendingDeepLink.value = it
            return
        }

        // Shared mix / track links (https App Links on stashfm.app or the old workers.dev host, and legacy
        // stash://track). Spec §6.
        if (intent.action == Intent.ACTION_VIEW) {
            // A pairing code opened by the camera app (or adb): its secrets are in the fragment. Only while the feature is
            // on (its intent filter is on an alias that release builds keep disabled); the confirm sheet checks the link.
            val data = intent.data?.toString()
            if (BuildConfig.WEB_LINK_ENABLED && data != null && data.startsWith(SyncKeys.LINK_BASE + "#")) {
                pendingDeepLink.value = DEEP_LINK_WEB_LINK_PREFIX + data.take(MAX_WEB_LINK)
                intent.data = null
                return
            }
            val handled = when (val parsed = ShareLinks.parse(intent.data?.toString())) {
                is ShareLinks.Parsed.Mix -> {
                    pendingDeepLink.value = DEEP_LINK_SHARED_MIX_PREFIX + parsed.shareId
                    true
                }
                is ShareLinks.Parsed.Track -> {
                    pendingDeepLink.value = DEEP_LINK_SHARED_TRACK_PREFIX + ShareLinks.trackUrl(parsed.track) // bounded, normalised
                    true
                }
                is ShareLinks.Parsed.TrackRef -> {
                    // A short song link: the card fetches the song by its id.
                    pendingDeepLink.value = DEEP_LINK_SHARED_TRACK_PREFIX + ShareLinks.trackShortUrl(parsed.id)
                    true
                }
                is ShareLinks.Parsed.Room -> {
                    pendingDeepLink.value = DEEP_LINK_LISTEN_PREFIX + parsed.code
                    true
                }
                is ShareLinks.Parsed.Station -> {
                    pendingDeepLink.value = DEEP_LINK_STATION_PREFIX + parsed.id
                    true
                }
                null -> false
            }
            if (handled) { intent.data = null; return } // don't reprocess on config change
        }

        // The update notification: the update sheet (it only opens when an update is stored).
        if (intent.getBooleanExtra(UpdateCheckWorker.EXTRA_OPEN_UPDATE, false)) {
            pendingDeepLink.value = DEEP_LINK_OPEN_UPDATE
            intent.removeExtra(UpdateCheckWorker.EXTRA_OPEN_UPDATE)
        }

        // A download notification (progress, out of space, slowed down, the sync summary): Downloads.
        if (intent.getBooleanExtra(com.stash.core.data.sync.SyncNotificationManager.EXTRA_OPEN_DOWNLOADS, false)) {
            pendingDeepLink.value = DEEP_LINK_OPEN_DOWNLOADS
            intent.removeExtra(com.stash.core.data.sync.SyncNotificationManager.EXTRA_OPEN_DOWNLOADS)
        }

        // "Your playlist is ready": it, with Stash Bot (0: Stash Bot itself, which says what went wrong).
        val botPlaylist = intent.getLongExtra(com.stash.core.data.sync.SyncNotificationManager.EXTRA_OPEN_BOT_PLAYLIST, -1)
        if (botPlaylist >= 0) {
            pendingDeepLink.value = DEEP_LINK_STASH_BOT_PREFIX + botPlaylist
            intent.removeExtra(com.stash.core.data.sync.SyncNotificationManager.EXTRA_OPEN_BOT_PLAYLIST)
        }
    }

    /**
     * Extracts audio URIs from a share-sheet intent and hands them to the
     * [LocalImportCoordinator]. Silently ignores non-share intents so the
     * normal launcher flow is untouched.
     */
    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        // A link shared as text from Spotify or YouTube ("Share → Stash"): its preview, to add it to the library.
        if (intent.action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            val link = MusicLinks.findUrl(text)
            // Not music: an add-on's manifest link opens Add from a link at its preview (add-ons phase 4
            // §2.2). Any other text keeps the "not music" toast, so a share never quietly turns into an add-on.
            val addon = if (link == null) com.stash.data.download.lossless.addon.AddonLinkDetector.find(text) else null
            if (link != null) {
                pendingDeepLink.value = DEEP_LINK_MUSIC_LINK_PREFIX + link
            } else if (addon != null) {
                pendingDeepLink.value = DEEP_LINK_ADDON_LINK_PREFIX + addon
            } else {
                Toast.makeText(this, LinkImporter.NOT_MUSIC, Toast.LENGTH_LONG).show()
            }
            intent.removeExtra(Intent.EXTRA_TEXT) // a configuration change replays the intent
            return
        }
        val uris = shareUris(intent)
        if (uris.isNotEmpty()) {
            localImportCoordinator.start(uris)
        }
    }

    /** A share's streams, as the local import takes them. */
    private fun shareUris(intent: Intent): List<Uri> =
        when (intent.action) {
            Intent.ACTION_SEND -> {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.let { listOf(it) } ?: emptyList()
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                IntentCompat.getParcelableArrayListExtra(
                    intent,
                    Intent.EXTRA_STREAM,
                    Uri::class.java,
                ).orEmpty().toList()
            }
            else -> emptyList()
        }
}
