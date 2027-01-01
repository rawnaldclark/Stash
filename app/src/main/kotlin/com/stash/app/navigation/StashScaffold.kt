@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.stash.app.navigation

import androidx.compose.ui.focus.FocusDirection
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.safeDrawing
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hasRoute
import com.stash.core.ui.components.LocalChromeBlurEnabled
import com.stash.core.ui.components.LocalChromeBlurHolds
import com.stash.core.ui.components.tvOkKeys
import com.stash.core.ui.components.tvOverPage
import com.stash.feature.community.CommunityPostingHost
import com.stash.feature.settings.cloud.CloudSaveHost
import com.stash.feature.community.rememberCommunityPosting
import com.stash.feature.nowplaying.PlayerMessagesToaster
import com.stash.feature.nowplaying.sheet.CollapseOnNavigation
import com.stash.feature.nowplaying.sheet.LocalPlayerSheet
import com.stash.feature.nowplaying.sheet.PlayerSheetDeepLink
import com.stash.feature.nowplaying.sheet.PlayerSheetAnchor
import com.stash.feature.nowplaying.sheet.PlayerSheetBackHandler
import com.stash.feature.nowplaying.sheet.PlayerSheetMath
import com.stash.feature.nowplaying.sheet.PlayerSheetOverlay
import com.stash.feature.record.imports.RecordImportHost
import com.stash.feature.nowplaying.sheet.rememberPlayerSheetState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.stash.core.data.prefs.NavTab
import com.stash.core.data.prefs.StartTab
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.stash.app.RequestNotificationPermissionOnce
import com.stash.data.download.lossless.quota.LosslessQuotaNotice
import com.stash.data.download.lossless.quota.LosslessQuotaText
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import com.stash.feature.nowplaying.MiniPlayer
import com.stash.feature.nowplaying.NowPlayingViewModel
import com.stash.feature.nowplaying.PlayerQueueSheet
import com.stash.app.ambient.AlbumColorsViewModel
import com.stash.core.ui.ambient.LocalAlbumChrome
import com.stash.core.ui.ambient.ProvideAlbumColours
import com.stash.core.ui.components.LocalBottomChromeInset
import com.stash.core.ui.components.LocalAppSnackbar
import com.stash.core.ui.components.rememberAppSnackbar
import com.stash.core.ui.components.LocalChromeHazeState
import com.stash.core.ui.components.LocalMusicPages
import com.stash.core.ui.components.isTv
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState

/**
 * Root scaffold for the Stash app.
 *
 * Hosts the [StashNavHost], the bottom navigation bar, and the glass [MiniPlayer]
 * floating just above it. Every screen draws edge to edge under that bottom chrome so
 * the glass can blur it (Haze: the nav host is the `hazeSource`, the mini player and tab
 * bar the effects); screens pad their scrolling content by [LocalBottomChromeInset].
 * Also publishes the app-wide album colour ([LocalAlbumChrome]), hosts the queue
 * sheet the mini player opens, and shows the daily lossless allowance's heads-ups
 * ([losslessNotices]) as a snackbar above the bottom chrome on any screen.
 *
 * The player is one sheet over all of it ([PlayerSheetOverlay], outside the NavHost): the mini
 * player is its handle, and dragging it (or tapping it) grows it into Now Playing with the finger,
 * while the page behind scales back under a scrim and the tab bar slides away. The bottom chrome is
 * always laid out (only moved by layers), so opening the player never re-lays out the page.
 */
@Composable
fun StashScaffold(
    pendingDeepLink: String? = null,
    onDeepLinkConsumed: () -> Unit = {},
    startTab: StartTab = StartTab.HOME,
    navOrder: List<NavTab> = NavTab.entries,
    losslessNotices: Flow<LosslessQuotaNotice> = emptyFlow(),
    tidyNotices: Flow<Int?> = emptyFlow(),
    onTidyNoticeShown: suspend () -> Unit = {},
    clipNotices: Flow<Int?> = emptyFlow(),
    onClipNoticeShown: suspend () -> Unit = {},
    runOutNotices: Flow<com.stash.core.addons.MornyeRunOut.RanOut?> = emptyFlow(),
    onRunOutNoticeShown: (key: String) -> Unit = {},
) {
    val context = LocalContext.current
    val isTv = context.isTv()
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    // The app's one player state, the mini player's.
    val nowPlaying: com.stash.feature.nowplaying.NowPlayingViewModel = hiltViewModel()
    val currentRoute = navBackStackEntry?.destination?.route
    // The Recap story and Your record are full screen: no mini player, no tab bar, drawn under the status bar.
    // So is the account flow (sign up, sign in): the listener's covers, edge to edge.
    val immersive = navBackStackEntry?.destination?.let { it.hasRoute<RecapRoute>() || it.hasRoute<YourRecordRoute>() || it.hasRoute<AccountRoute>() || it.hasRoute<SettingsTidalAppRoute>() } == true
    // The artist page draws its header photo under the status bar; it keeps the bottom chrome.
    val bleedTop = immersive || navBackStackEntry?.destination?.hasRoute<SearchArtistRoute>() == true
    // "Playing on Chrome" (link-sync spec §6.7, the phone as a remote for a linked browser) shows on Home and Library.
    val remoteHere = navBackStackEntry?.destination?.let { it.hasRoute<HomeRoute>() || it.hasRoute<LibraryRoute>() } == true

    // The player: mini player <-> Now Playing as one finger-driven sheet.
    val playerSheet = rememberPlayerSheetState()
    // At rest at MINI: the scaffold's own dialogs and cards may show. Recomposes only on the change.
    val playerClosed by remember(playerSheet) {
        derivedStateOf { playerSheet.settledAnchor == PlayerSheetAnchor.MINI && playerSheet.targetAnchor == PlayerSheetAnchor.MINI }
    }
    // Open and resting at FULL: the app below is covered, for TalkBack too.
    val playerCovering by remember(playerSheet) {
        derivedStateOf { playerSheet.settledAnchor != PlayerSheetAnchor.MINI && playerSheet.targetAnchor != PlayerSheetAnchor.MINI }
    }
    // The page under an open player is held at STARTED (it pauses, as it did under the old Now
    // Playing destination) and resumes as the player closes.
    val pageLifecycleOwner = rememberCoveredPageLifecycleOwner(covered = playerCovering)

    // The glass blurs only while the player is still (a page moving under it costs a blur a frame), and
    // never while a screen with a WebView holds it off (HoldChromeBlurOff: the blur's second draw of the
    // page crashed WebView on Vulkan).
    val chromeBlurHolds = remember { mutableIntStateOf(0) }
    val chromeBlurEnabled: () -> Boolean = remember(playerSheet, isTv) {
        { !isTv && chromeBlurHolds.intValue == 0 && PlayerSheetMath.blurEnabled(playerSheet.progress) }
    }

    // Anywhere the app navigates while the player is open (an artist from Now Playing, a link,
    // a tab switch from the snackbar), the player steps aside (owner decision 1); see
    // CollapseOnNavigation for the restored-graph rule.
    DisposableEffect(navController, playerSheet) {
        val collapser = CollapseOnNavigation(playerSheet)
        val listener = NavController.OnDestinationChangedListener { _, _, _ -> collapser.onDestinationChanged() }
        navController.addOnDestinationChangedListener(listener)
        onDispose { navController.removeOnDestinationChangedListener(listener) }
    }

    // Stash Community's posting sheets and LocalPostToCommunity, over the NavHost AND the player
    // (Now Playing's "Post to Community" lives outside the NavHost now).
    val communityPosting = rememberCommunityPosting()

    // Whether a detail screen is currently in multi-select mode. Detail screens
    // signal this via `onSelectionModeChanged`; while it is true we hide the
    // whole bottom chrome (mini-player AND nav bar) so the screen's own bottom
    // selection action bar owns the bottom edge instead of stacking on / being
    // crowded by it (premium multi-select pattern, avoids mis-taps).
    var selectionActive by remember { mutableStateOf(false) }

    // Your record's Mixes tab is a list of things to play: the mini player shows over it (no tab bar: the record stays full
    // screen), so a Play there shows at once what it started. The record's own tab keeps the whole screen.
    var recordMixesShown by remember { mutableStateOf(false) }
    val miniOverRecord = recordMixesShown && navBackStackEntry?.destination?.hasRoute<YourRecordRoute>() == true

    // The queue sheet opened from the mini player's Up next button, over any screen.
    var showQueue by rememberSaveable { mutableStateOf(false) }

    // One album colour for the whole app (wordmark, selected tab, mini player), computed
    // at the player level so it follows the song whether or not Now Playing is open.
    val albumColorsViewModel: AlbumColorsViewModel = hiltViewModel()
    val albumColors by albumColorsViewModel.colors.collectAsStateWithLifecycle()
    val albumColoursFollowSong by albumColorsViewModel.followSong.collectAsStateWithLifecycle()

    // The backdrop the bottom chrome frosts: the nav host, drawn under the bars.
    val hazeState = rememberHazeState()

    // Safeguard: a selection-capable screen normally clears its selection on
    // every exit path (✕ / Back / last-deselect), which fires
    // `onSelectionModeChanged(false)` before it leaves composition. Resetting on
    // route change as well guarantees the mini-player can never stay hidden if a
    // screen leaves the stack without that signal landing. Only a real change of route: after a
    // rotation the route goes from none to the same one, and the screen (a Mornye verify page)
    // has already asked again for the whole screen.
    var lastRoute by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(currentRoute) {
        if (lastRoute != null && lastRoute != currentRoute) selectionActive = false
        lastRoute = currentRoute
    }

    // Android 13+ runtime permission for notifications. One-shot per install.
    RequestNotificationPermissionOnce()

    // The lossless allowance's once-a-day heads-ups (50 left, limit reached), with the
    // supporter nudge; "Unlock" opens Audio & Quality, where the Ko-fi claim is. Collected
    // while the app is visible: one raised in the background waits in its buffer.
    val snackbarHostState = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current

    // Canonical bottom-nav tab switch (save/restore semantics + reselect-pop).
    // Local fun rather than inline in StashNavigationBar's onNavigate so screens
    // that trigger a tab switch themselves (Home's Liked card → Library) route
    // through the exact same logic via StashNavHost's onNavigateToTab.
    fun navigateToTab(dest: TopLevelDestination) {
        val destRoute = dest.route::class.qualifiedName
        // In the live back stack the start tab (Home unless Open Stash
        // on says otherwise) is always at the bottom; the active tab
        // sits above it, with detail screens above that.
        val topLevelRoutes =
            TopLevelDestination.entries.map { it.route::class.qualifiedName }.toSet()
        val stack = navController.currentBackStack.value.map { it.destination.route }

        if (goesDownTo(destRoute, stack, topLevelRoutes, navController.graph.findStartDestination().route)) {
            // Reselecting the tab we're already deep inside (or under
            // another's page: Sync's Connect opens Accounts). The
            // save/restore path below would popUpTo(start) SAVE
            // this exact stack keyed by the tab, then restoreState
            // bring it right back — a byte-identical no-op that
            // reads as a dead tab button (only Back escaped). Pop
            // back to the tab's own entry instead; this also drops
            // any Now Playing pushed above it.
            navController.popBackStack(dest.route, inclusive = false)
        } else {
            // Genuine tab switch (the player, if open, collapses: see the destination listener).
            navController.navigate(dest.route) {
                // Save each tab's back stack + state when leaving
                // it, and restore it when returning — so tabbing to
                // Settings and back to Search lands on your results,
                // not the landing screen (canonical bottom-nav).
                popUpTo(navController.graph.findStartDestination().id) {
                    inclusive = false
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    // Process notification deep-link extras handed in from MainActivity.
    // The update sheet, over every screen (in-app updates): shown inside the album colours below.
    val updateViewModel: com.stash.feature.settings.update.UpdateViewModel = androidx.hilt.navigation.compose.hiltViewModel()

    LaunchedEffect(pendingDeepLink) {
        when (pendingDeepLink) {
            // The media notification (A2): open the player over whatever screen is showing.
            PlayerSheetDeepLink.TARGET -> {
                // A live station has no player to open: its page.
                if (nowPlaying.stationOn) navController.navigate(LiveRadioRoute) { launchSingleTop = true }
                else PlayerSheetDeepLink.handle(pendingDeepLink, playerSheet)
                onDeepLinkConsumed()
            }
            com.stash.app.MainActivity.DEEP_LINK_OPEN_UPDATE -> {
                updateViewModel.ask()
                onDeepLinkConsumed()
            }
            com.stash.app.MainActivity.DEEP_LINK_OPEN_DOWNLOADS -> {
                navController.navigate(DownloadManagementRoute) { launchSingleTop = true }
                onDeepLinkConsumed()
            }
            null -> Unit
            else -> {
                if (pendingDeepLink.startsWith(com.stash.app.MainActivity.DEEP_LINK_SHARED_MIX_PREFIX)) {
                    val id = pendingDeepLink.removePrefix(com.stash.app.MainActivity.DEEP_LINK_SHARED_MIX_PREFIX)
                    navController.navigate(SharedMixRoute(id))
                } else if (pendingDeepLink.startsWith(com.stash.app.MainActivity.DEEP_LINK_SHARED_TRACK_PREFIX)) {
                    val link = pendingDeepLink.removePrefix(com.stash.app.MainActivity.DEEP_LINK_SHARED_TRACK_PREFIX)
                    navController.navigate(SharedTrackRoute(link))
                } else if (pendingDeepLink.startsWith(com.stash.app.MainActivity.DEEP_LINK_LISTEN_PREFIX)) {
                    val code = pendingDeepLink.removePrefix(com.stash.app.MainActivity.DEEP_LINK_LISTEN_PREFIX)
                    navController.navigate(ListenJoinRoute(code))
                } else if (pendingDeepLink.startsWith(com.stash.app.MainActivity.DEEP_LINK_STATION_PREFIX)) {
                    // A station's link: its page, which says so itself when Sessions isn't available.
                    val id = pendingDeepLink.removePrefix(com.stash.app.MainActivity.DEEP_LINK_STATION_PREFIX)
                    // In place of a station page already open: launchSingleTop would keep that page's own station
                    // (its ViewModel read the id when it was made), and Tune in there would join the wrong one.
                    navController.navigate(StationRoute(id)) { popUpTo<StationRoute> { inclusive = true } }
                } else if (pendingDeepLink.startsWith(com.stash.app.MainActivity.DEEP_LINK_MUSIC_LINK_PREFIX)) {
                    navController.openMusicLink(pendingDeepLink.removePrefix(com.stash.app.MainActivity.DEEP_LINK_MUSIC_LINK_PREFIX))
                } else if (pendingDeepLink.startsWith(com.stash.app.MainActivity.DEEP_LINK_ADDON_LINK_PREFIX)) {
                    // An add-on's link shared to Stash: Add from a link, at its preview. Nothing is added by this.
                    val link = pendingDeepLink.removePrefix(com.stash.app.MainActivity.DEEP_LINK_ADDON_LINK_PREFIX)
                    navController.navigate(SettingsAddonAddRoute(link = link)) { launchSingleTop = true }
                } else if (pendingDeepLink.startsWith(com.stash.app.MainActivity.DEEP_LINK_STASH_BOT_PREFIX)) {
                    val id = pendingDeepLink.removePrefix(com.stash.app.MainActivity.DEEP_LINK_STASH_BOT_PREFIX).toLongOrNull() ?: 0
                    // In place of Stash Bot's page if that is what is open: Back then leads where it led.
                    navController.navigate(MadeForYouRoute(playlistId = id)) { popUpTo<MadeForYouRoute> { inclusive = true } }
                } else if (pendingDeepLink.startsWith(com.stash.app.MainActivity.DEEP_LINK_WEB_LINK_PREFIX)) {
                    val link = pendingDeepLink.removePrefix(com.stash.app.MainActivity.DEEP_LINK_WEB_LINK_PREFIX)
                    navController.navigate(WebLinkRoute(link))
                }
                onDeepLinkConsumed() // unknown targets are cleared too, so we don't loop
            }
        }
    }

    LaunchedEffect(lifecycleOwner, losslessNotices) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            losslessNotices.collect { n ->
                val result = snackbarHostState.showSnackbar(
                    message = LosslessQuotaText.notice(n, LosslessQuotaText.resetTime(context, n.resetsAtMs)),
                    actionLabel = LosslessQuotaText.NOTICE_ACTION,
                    withDismissAction = true,
                    duration = SnackbarDuration.Long,
                )
                if (result == SnackbarResult.ActionPerformed) {
                    // The supporter unlock is on Lossless sources, which reads its view model
                    // from Settings' entry: Settings first, then Audio & Quality so Back lands there.
                    navigateToTab(TopLevelDestination.SETTINGS)
                    navController.navigate(SettingsAudioQualityRoute) { launchSingleTop = true }
                    navController.navigate(SettingsLosslessSourcesRoute) { launchSingleTop = true }
                }
            }
        }
    }
    // The album colours wrap everything below, the posting and Drive hosts' sheets and dialogs included.
    ProvideAlbumColours(albumColors, followSong = albumColoursFollowSong) {

    // Inside the album colours, so Update now wears the song's colour as the Support card's Donate does.
    com.stash.feature.settings.update.UpdateSheetHost(updateViewModel)

    // The Start a radio sheet (recommendations v2): one for the whole app, opened by any radio button.
    com.stash.feature.nowplaying.radio.StartRadioHost()

    // Every menu's View Artist / View Album, the player's and the queue's included: provided below as LocalMusicPages.
    val musicPages = rememberMusicPages(navController, playerSheet)

    // The one-time duplicate cleanup merged songs that were in the library twice: say so once, on
    // any screen. Marked shown after the snackbar goes, so a closed app shows it at the next open.
    LaunchedEffect(lifecycleOwner, tidyNotices) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            tidyNotices.collect { n ->
                if (n == null || n <= 0) return@collect
                snackbarHostState.showSnackbar(
                    message = context.resources.getQuantityString(com.stash.app.R.plurals.tidied_duplicates, n, n),
                    withDismissAction = true,
                    duration = SnackbarDuration.Long,
                )
                onTidyNoticeShown()
            }
        }
    }
    // The one-time check for clips found songs saved as a short clip and downloads them again: once, as above.
    LaunchedEffect(lifecycleOwner, clipNotices) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            clipNotices.collect { n ->
                if (n == null || n <= 0) return@collect
                snackbarHostState.showSnackbar(
                    message = context.resources.getQuantityString(com.stash.app.R.plurals.clips_downloading_again, n, n),
                    withDismissAction = true,
                    duration = SnackbarDuration.Long,
                )
                onClipNoticeShown()
            }
        }
    }

    // A Mornye extension's verification ran out (Tidal's and Amazon Music's do): once each time, as above. "Verify" opens its page.
    LaunchedEffect(lifecycleOwner, runOutNotices) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            runOutNotices.collect { n ->
                if (n == null) return@collect
                val result = snackbarHostState.showSnackbar(
                    message = context.getString(com.stash.app.R.string.extension_ran_out, n.name),
                    actionLabel = context.getString(com.stash.app.R.string.extension_ran_out_verify),
                    withDismissAction = true,
                    duration = SnackbarDuration.Long,
                )
                onRunOutNoticeShown(n.key)
                if (result == SnackbarResult.ActionPerformed) navController.navigate(SettingsMornyeRoute(n.key, verify = true))
            }
        }
    }

    // Community (and any screen without its own host) shows its lines on this snackbar, above the bottom chrome.
    val appSnackbar = rememberAppSnackbar(snackbarHostState)
    CompositionLocalProvider(LocalAppSnackbar provides appSnackbar) {
    CommunityPostingHost(
        communityPosting,
        onSeeMyPosts = {
            // From See all itself, replace it rather than stacking a second one; from anywhere else, just open it.
            val onSeeAll = navController.currentBackStackEntry?.destination?.hasRoute<CommunityRoute>() == true
            navController.navigate(CommunityRoute(mine = true)) { if (onSeeAll) popUpTo<CommunityRoute> { inclusive = true } }
        },
    ) {
    // "Edit details" in every song menu, and its sheet.
    com.stash.feature.library.edit.EditSongHost {
    // "Save to Google Drive" in every song, album and playlist menu while Drive is connected.
    CloudSaveHost {
    // Sessions: one Go live for the Sessions screen, Your station and Now Playing, with its first-time sheet over
    // them all. On the air, the player opens on the session. A code someone types opens the same Join page as its link.
    com.stash.feature.nowplaying.session.GoLiveHost(
        onOpened = { playerSheet.expand() },
        onJoin = { code -> playerSheet.collapse(); navController.navigate(ListenJoinRoute(code, typed = true)) },
    ) {
    // The Sound sheet (the equalizer), once for the app: Now Playing and Settings open it, over whatever shows.
    com.stash.feature.settings.equalizer.SoundSheetHost {
    // The sheet after leaving a session, and the room's lines, once for the app.
    com.stash.feature.nowplaying.session.SessionLeaveHost()
    // The recap of a session that ended around this phone.
    com.stash.feature.nowplaying.session.SessionRecapHost()
    CompositionLocalProvider(
        LocalChromeHazeState provides hazeState,
        LocalPlayerSheet provides playerSheet,
        LocalChromeBlurEnabled provides chromeBlurEnabled,
        LocalChromeBlurHolds provides chromeBlurHolds,
        LocalMusicPages provides musicPages,
    ) {
    // The bottom chrome's height (Scaffold's bottom padding), for the snackbar's place.
    var bottomChromeHeight by remember { mutableStateOf(0.dp) }
    var anyFocus by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().tvOkKeys().then(if (isTv) Modifier.onFocusChanged { anyFocus = it.hasFocus } else Modifier)) {
    val pageFocus = remember { FocusRequester() }
    val tvContentFocus = remember { FocusRequester() }
    var pageHasFocus by remember { mutableStateOf(false) }
    // A detail route can replace the content while the mini player or rail still owns focus.
    // Enter the new page once it's alone, without resetting focus on ordinary recomposition: until the change of page
    // ends, the page being left is still there, and a highlight put on it went away with it (and landed on Home's tab).
    // A page come back to puts the highlight where it was by itself (tvReturnsHere), which this leaves be.
    var lastTvEntry by remember { mutableStateOf<String?>(null) }
    val tvEntry = navBackStackEntry?.id
    LaunchedEffect(isTv, tvEntry, playerClosed) {
        if (!isTv || !playerClosed || tvEntry == null || lastTvEntry == tvEntry) return@LaunchedEffect
        // Resumed is how the NavHost says the change of page has ended.
        navBackStackEntry?.lifecycle?.currentStateFlow?.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        repeat(2) { androidx.compose.runtime.withFrameNanos { } }
        // A page can take a moment to have anything to stand on (an album still loading).
        repeat(TV_ENTER_TRIES) {
            if (pageHasFocus || runCatching { tvContentFocus.requestFocus(FocusDirection.Enter) }.getOrDefault(false)) {
                lastTvEntry = tvEntry
                return@LaunchedEffect
            }
            delay(TV_ENTER_EVERY_MS)
        }
        lastTvEntry = tvEntry
    }
    // What had the highlight is gone (its row removed, an overlay closed): back into the page, or the next arrow would
    // start from the top of the side list. A sign-in page's own web view holds it as a view, and keeps it.
    val pageView = LocalView.current
    val entered = tvEntry != null && lastTvEntry == tvEntry
    LaunchedEffect(isTv, anyFocus, playerClosed, entered) {
        if (!isTv || anyFocus || !playerClosed || !entered) return@LaunchedEffect
        delay(TV_LOST_MS)
        if (pageView.findFocus().let { it == null || it === pageView }) {
            runCatching { tvContentFocus.requestFocus(FocusDirection.Enter) }
        }
    }
    val pageBoundary = if (isTv) {
        var returning by remember { mutableStateOf(false) }
        LaunchedEffect(playerClosed) {
            if (!playerClosed) {
                returning = true
            } else if (returning) {
                returning = false
                androidx.compose.runtime.withFrameNanos { }
                if (playerSheet.targetAnchor == PlayerSheetAnchor.MINI) {
                    if (!pageFocus.restoreFocusedChild()) pageFocus.requestFocus()
                }
            }
        }
        Modifier.focusRequester(pageFocus)
            .focusProperties {
                onExit = { if (!playerClosed) pageFocus.saveFocusedChild() }
                onEnter = { if (!playerClosed) cancelFocusChange() }
            }
            .onPreviewKeyEvent { event ->
                // Block keys still aimed at the page during the opening animation.
                !playerClosed && when (event.key) {
                    Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight,
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> true
                    else -> false
                }
            }.focusGroup()
    } else Modifier
    Scaffold(
        // Under an open player the app is covered: hidden from TalkBack too.
        modifier = if (playerCovering) pageBoundary.clearAndSetSemantics { } else pageBoundary,
        containerColor = MaterialTheme.colorScheme.background,
        // Use Scaffold's default safe-drawing insets so screens automatically
        // avoid the status bar (top) and gesture / 3-button nav (bottom).
        // The previous `WindowInsets(0.dp)` override was leaking content under
        // the system status bar — Pixel 6 Pro and similar devices on Android
        // 15+ where edge-to-edge is enforced. Reported via Twitter
        // (https://x.com/tekno_deha1/status/...).
        bottomBar = {
            // While a screen is selecting, render no bottom chrome at all — the
            // screen's own selection action bar (which handles its own nav insets)
            // takes the bottom edge. This drops innerPadding.bottom to 0 so the
            // content extends full-height behind that action bar.
            if (!selectionActive && (!immersive || miniOverRecord)) {
                val qobuzStatusViewModel: QobuzStatusViewModel = androidx.hilt.navigation.compose.hiltViewModel()
                val qobuzStatus by qobuzStatusViewModel.bannerStatus.collectAsStateWithLifecycle()

                // No bottom navigation-bar padding here: the tab bar's glass runs down under
                // the system bar and pads its own items (StashNavigationBar), so content scrolling
                // under it is frosted all the way to the screen's edge. The cards above it keep
                // clear of a side system bar (3-button navigation in landscape).
                // Always laid out, open player or not: the player covers this chrome rather than
                // removing it, so the page's inset never changes as the player opens and closes.
                val cardInsets = Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))
                // Under the player's full card none of it is drawn.
                Column(Modifier.padding(start = if (isTv && !immersive) TvRailWidth else 0.dp).tvOverPage(tvContentFocus, FocusDirection.Up, pageFirst = false).graphicsLayer { alpha = if (playerSheet.progress >= 1f) 0f else 1f }) {
                    Box(cardInsets) {
                        com.stash.core.ui.components.QobuzDiscoveryBanner(status = qobuzStatus)
                    }
                    Column(cardInsets) {
                        // "Continue from Chrome on Windows" (link-sync spec §2.5): above the mini player.
                        // Always laid out (so the mini player never jumps when the player closes); it
                        // fades with the mini player's content and takes no touches unless the player
                        // is closed.
                        Box(
                            Modifier
                                .graphicsLayer { alpha = PlayerSheetMath.miniContentAlpha(playerSheet.progress) }
                                .pointerInput(playerSheet) {
                                    awaitPointerEventScope {
                                        while (true) {
                                            val event = awaitPointerEvent(PointerEventPass.Initial)
                                            if (!playerSheet.isAtRest(PlayerSheetAnchor.MINI)) {
                                                event.changes.forEach { it.consume() }
                                            }
                                        }
                                    }
                                },
                        ) {
                            Column {
                                // A linked browser this phone can control: its remote card takes the place of the
                                // "Continue from" card (one card per browser; it comes back when the browser stops).
                                val remoteShown = if (remoteHere) com.stash.feature.nowplaying.remote.RemoteCardHost() else false
                                if (!remoteShown) com.stash.feature.nowplaying.handoff.HandoffCard()
                            }
                        }
                        // "Chrome on Windows sent you 3 playlists and 40 likes." (link-sync spec §2.3): a
                        // dialog, shown once per send, never over the open player.
                        if (playerClosed) com.stash.feature.settings.weblink.InboxPrompt()
                        MiniPlayer(
                            onOpenQueue = { showQueue = true },
                            onExpand = playerSheet::expand,
                            sheet = playerSheet,
                            onOpenRadio = { navController.navigate(LiveRadioRoute) { launchSingleTop = true } },
                        )
                    }

                    // The tab bar slides away as the player opens (gone by 60 %) and comes back as
                    // it closes: a layer move with the finger, never a re-layout. It fades out faster
                    // than it slides (gone by 12 %), so it never shows through the system's 3-button
                    // bar on its way down.
                    if (miniOverRecord) {
                        // No tab bar on the record: the mini player sits on the system bar's inset
                        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
                    } else if (!isTv) {
                        StashNavigationBar(
                            currentRoute = currentRoute,
                            onNavigate = ::navigateToTab,
                            destinations = navOrder.map { TopLevelDestination.valueOf(it.name) },
                            modifier = Modifier.graphicsLayer {
                                val p = playerSheet.progress
                                translationY = size.height * PlayerSheetMath.tabBarHide(p)
                                alpha = PlayerSheetMath.tabBarAlpha(p)
                            },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        // Every screen takes the whole height down to the screen's edge: the glass mini
        // player and tab bar float over it and blur it. Screens pad their scrolling content
        // by LocalBottomChromeInset (the bottom chrome's height, system bar included) so the
        // last row scrolls clear; a screen that doesn't scroll is padded by its destination
        // in StashNavHost. The status bar inset stays.
        // While a screen is selecting there's no glass to draw under: it keeps the system
        // bar inset as padding, so its own selection bar sits above the system bar as before.
        val layoutDirection = LocalLayoutDirection.current
        val bottomChrome = innerPadding.calculateBottomPadding()
        SideEffect { bottomChromeHeight = bottomChrome }
        val contentPadding = PaddingValues(
            start = innerPadding.calculateStartPadding(layoutDirection) + if (isTv && !immersive && !selectionActive) TvRailWidth else 0.dp,
            top = if (bleedTop) 0.dp else innerPadding.calculateTopPadding(),
            end = innerPadding.calculateEndPadding(layoutDirection),
            bottom = if (selectionActive) bottomChrome else 0.dp,
        )
        CompositionLocalProvider(
            LocalBottomChromeInset provides if (selectionActive || (immersive && !miniOverRecord)) 0.dp else bottomChrome,
            // The NavHost takes its host lifecycle from here and caps every page at it.
            LocalLifecycleOwner provides pageLifecycleOwner,
        ) {
        // The page's own box, the NavHost a plain child of it (never on the NavHost's own modifier): a navigate to the page
        // already showing (single-top) replaces its back-stack entry in place, and with the NavHost itself the Haze source the
        // RenderThread then recursed through the render tree until its stack ran out (SIGSEGV, the app gone; bisected on the
        // Pixel 5: any such navigate, Home's or the record's, crashed while the NavHost was the source, none once it wasn't).
        Box(
            Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .then(
                    if (isTv) {
                        Modifier.focusRequester(tvContentFocus).onFocusChanged { pageHasFocus = it.hasFocus }.focusGroup()
                    } else {
                        Modifier
                    },
                )
                // The bottom chrome owns the system bar inset, so screens' own Scaffolds don't
                // pad it again.
                // (Not on the full-screen Recap story: it pads the system bars itself.)
                .consumeWindowInsets(if (immersive) PaddingValues(0.dp) else innerPadding)
                // The page steps back (5 %) as the player opens; the glass blurs what's
                // inside this layer, the unscaled page, and is off while the player moves.
                .graphicsLayer {
                    val p = playerSheet.progress
                    val scale = PlayerSheetMath.pageScale(p)
                    scaleX = scale
                    scaleY = scale
                    // Under the player's full card the page isn't drawn at all.
                    alpha = if (p >= 1f) 0f else 1f
                }
                .hazeSource(hazeState),
        ) {
        StashNavHost(
            navController = navController,
            modifier = Modifier.fillMaxSize(),
            onSelectionModeChanged = { selectionActive = it },
            onRecordMixesShown = { recordMixesShown = it },
            onNavigateToTab = ::navigateToTab,
            startDestination = when (startTab) {
                StartTab.HOME -> HomeRoute
                StartTab.LIBRARY -> LibraryRoute
                StartTab.SEARCH -> SearchRoute
            },
            posting = communityPosting,
        )
        }
        }
    }

    if (isTv && !immersive && !selectionActive && playerClosed) {
        // The mini player's own view model (the activity's), read for whether a song is loaded.
        val player: NowPlayingViewModel = hiltViewModel()
        val hasSong by remember(player) { player.uiState.map { it.hasTrack }.distinctUntilChanged() }
            .collectAsStateWithLifecycle(initialValue = false)
        // The tab this page belongs to: an album opened from Search stands on Search.
        var tab by rememberSaveable { mutableStateOf<TopLevelDestination?>(null) }
        LaunchedEffect(currentRoute) {
            TopLevelDestination.entries.firstOrNull { it.route::class.qualifiedName == currentRoute }?.let { tab = it }
        }
        val intoPage = { runCatching { tvContentFocus.requestFocus(FocusDirection.Enter) }.getOrDefault(false) }
        val onTab: (TopLevelDestination) -> Unit = { dest ->
            // The tab already open: into its page, as right does.
            if (currentRoute == dest.route::class.qualifiedName) {
                intoPage()
            } else {
                navigateToTab(dest)
            }
        }
        StashTvRail(currentRoute = currentRoute, tab = tab, onNavigate = onTab, onPlayer = if (hasSong) ({ playerSheet.expand() }) else null, pageHasIt = { pageHasFocus }, intoPage = intoPage, modifier = Modifier.align(Alignment.CenterStart).onPreviewKeyEvent { event ->
            if (event.key == Key.DirectionRight && event.type == KeyEventType.KeyDown) {
                intoPage()
            } else false
        })
    }

    // The player sheet over everything: scrim, the card growing into Now Playing, the travelling cover.
    PlayerSheetOverlay(
        state = playerSheet,
        // From the player's artist line to the artist: the player collapses and the page opens behind
        // it; Back from there returns to where you were before the player. (View Album and View Artist
        // go through LocalMusicPages, which does the same.)
        onNavigateToArtist = { id, name, avatar, focusAlbum ->
            playerSheet.collapse()
            navController.navigate(SearchArtistRoute(id, name, avatar, focusAlbum))
        },
        // "Find a better match": the song is flagged; the player collapses and Failed Matches
        // opens on it, its finder searching. Back returns to where you were before the player.
        // Flagged again with Failed Matches already open: that one is replaced, not stacked
        // under a second (its view model clears, which stops a preview it was playing). Not
        // launchSingleTop: the kept screen has already used its focus and would open nothing.
        onFixMatch = { trackId ->
            playerSheet.collapse()
            navController.navigate(FailedMatchesRoute(focusTrackId = trackId)) {
                popUpTo<FailedMatchesRoute> { inclusive = true }
            }
        },
    )

    // Above the player too: a heads-up shows over Now Playing, above the system bar there, and
    // above the bottom chrome otherwise.
    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .then(
                if (playerClosed) {
                    Modifier.padding(bottom = bottomChromeHeight)
                } else {
                    Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                },
            ),
    )

    // Back over an open player: lyrics first, then collapse (registered after the NavHost's).
    PlayerSheetBackHandler(playerSheet)
    }

    // The player's confirmations ("Playing next", "Saved to …"), once, wherever they come from.
    PlayerMessagesToaster()
    // A browser session that ended by itself, or skipped songs only this phone has (Remote v2 §3): once, on the app's snackbar.
    com.stash.feature.nowplaying.cast.PlayOnNotices(snackbarHostState)

    // Your record's import sheet, over whatever is showing (Home's card, the record's "Bring your Spotify", a zip opened or
    // shared with Stash, Settings). A finished import opens the record (never over itself: openRecord).
    RecordImportHost(
        onOpenRecord = { navController.openRecord() },
        // Last.fm not connected: the app's own sign-in, on Accounts & Sync
        onConnectLastfm = { navController.navigate(SettingsAccountsRoute()) { launchSingleTop = true } },
    )

    // Up next from the mini player: the same queue sheet Now Playing opens, over this screen.
    if (showQueue) {
        PlayerQueueSheet(onDismiss = { showQueue = false })
    }
    }
    }
    } // SoundSheetHost
    } // GoLiveHost
    } // CloudSaveHost
    } // EditSongHost
    }
    }
}

/** A TV: how often, and for how long (2 s), the highlight tries to enter a page that has nothing to stand on yet. */
private const val TV_ENTER_TRIES = 20
private const val TV_ENTER_EVERY_MS = 100L

/** How long the highlight may be nowhere before the page takes it back. */
private const val TV_LOST_MS = 300L
