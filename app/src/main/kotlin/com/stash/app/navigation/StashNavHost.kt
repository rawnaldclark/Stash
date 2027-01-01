package com.stash.app.navigation

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.stash.core.ui.components.LocalBottomChromeInset
import com.stash.core.ui.theme.StashMotion
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.toRoute
import com.stash.feature.community.CommunityHostViewModel
import com.stash.feature.community.CommunityInvite
import com.stash.feature.community.CommunityPostScreen
import com.stash.feature.community.CommunityPosting
import com.stash.feature.community.CommunityScreen
import com.stash.feature.community.CommunitySection
import com.stash.feature.community.rememberCommunityInvite
import com.stash.feature.community.rememberCommunityPosting
import com.stash.feature.home.HomeScreen
import com.stash.feature.listening.YourListeningSection
import com.stash.core.common.primaryArtist
import com.stash.feature.listening.history.HistoryScreen
import com.stash.feature.listening.recap.RecapScreen
import com.stash.feature.listening.stats.ListeningStatsScreen
import com.stash.feature.listening.top.TopScreen
import com.stash.feature.record.RecordScreen
import com.stash.feature.record.card.YourRecordSection
import com.stash.feature.record.mixes.RecordMixScreen
import com.stash.feature.record.mixes.RecordMixesSection
import com.stash.feature.home.MixBrowseScreen
import com.stash.feature.home.MixRail
import com.stash.feature.home.PlaylistBrowseScreen
import com.stash.feature.library.AlbumDetailScreen
import com.stash.feature.library.ArtistDetailScreen
import com.stash.feature.library.LibraryScreen
import com.stash.feature.library.LikedSongsDetailScreen
import com.stash.feature.library.PlaylistDetailScreen
import com.stash.feature.library.mixbuilder.MixBuilderScreen
import com.stash.feature.nowplaying.NowPlayingViewModel
import com.stash.feature.nowplaying.radio.LiveRadioScreen
import com.stash.feature.nowplaying.radio.LiveRadioSection
import com.stash.feature.nowplaying.sheet.LocalPlayerSheet
import com.stash.feature.nowplaying.sheet.PlayerSheetAnchor
import com.stash.feature.search.AlbumDiscoveryScreen
import com.stash.feature.search.ArtistProfileScreen
import com.stash.feature.search.MoodScreen
import com.stash.feature.search.SearchScreen
import com.stash.feature.settings.BlockedSongsScreen
import com.stash.feature.settings.SettingsHubScreen
import com.stash.feature.settings.libraryhealth.LibraryHealthScreen
import com.stash.feature.sync.FailedDownloadsScreen
import com.stash.feature.sync.DownloadManagementScreen
import com.stash.feature.sync.FailedMatchesScreen
import com.stash.feature.sync.ManagePlaylistsScreen
import com.stash.feature.sync.SyncScreen

/**
 * Main navigation host for the Stash app: the tab destinations and their detail screens.
 *
 * Now Playing is not a destination any more: it is the player sheet over the NavHost
 * (StashScaffold's PlayerSheetOverlay). [NowPlayingRoute] survives as a shim for back stacks
 * saved by older builds.
 */
@Composable
fun StashNavHost(
    navController: NavHostController,
    modifier: Modifier = Modifier,
    // Forwarded to detail screens that support multi-select so the host can hide
    // the mini-player while a screen is in selection mode. General by design:
    // the same lambda will be wired to Liked/Album/Artist/Library detail screens
    // in later tasks — only the Playlist destination consumes it today.
    onSelectionModeChanged: (Boolean) -> Unit = {},
    // Your record's Mixes tab showing (the scaffold shows the mini player over it).
    onRecordMixesShown: (Boolean) -> Unit = {},
    // The scaffold's canonical bottom-nav tab switch, for screens that trigger
    // one themselves (Home's Liked card → Library ▸ Liked).
    onNavigateToTab: (TopLevelDestination) -> Unit = {},
    // Open Stash on (#428). Fixed for the activity's life; MainActivity saves it across recreation.
    startDestination: Any = HomeRoute,
    // Stash Community (spec 2026-09-26 §3): the scaffold hosts the posting sheets and
    // LocalPostToCommunity over every screen and the player; the screens here open the picker.
    posting: CommunityPosting = rememberCommunityPosting(),
) {
    val host: CommunityHostViewModel = hiltViewModel()
    // Community turned off (spec §3: nothing Community anywhere): a tab can restore a Community screen it saved
    // while it was on, so leave any that's showing. null is "not read yet": a restored one stays until the switch is
    // read, so a cold start with Community on doesn't lose it.
    val communityOn by host.on.collectAsStateWithLifecycle()
    val top by navController.currentBackStackEntryAsState()
    LaunchedEffect(communityOn, top) {
        if (communityOn == false) {
            while (navController.currentDestination?.let {
                    it.hasRoute<CommunityRoute>() || it.hasRoute<CommunityPostRoute>() || it.hasRoute<SessionsRoute>() ||
                        it.hasRoute<YourStationRoute>() || it.hasRoute<StationRoute>()
                } == true &&
                navController.popBackStack()) Unit
        }
    }
    StashNavGraph(navController, modifier, onSelectionModeChanged, onRecordMixesShown, onNavigateToTab, posting, startDestination)
}

/**
 * For a destination not laid out under the glass bottom chrome (a form, a web view, a screen
 * with its own bottom-pinned controls, or one rarely visited): kept above the chrome as every
 * screen was before edge to edge, so nothing of it is ever hidden. Its children read a zero
 * [LocalBottomChromeInset], so a shared component that pads by it doesn't pad twice.
 */
@Composable
private fun AboveChrome(content: @Composable () -> Unit) {
    val inset = LocalBottomChromeInset.current
    Box(Modifier.fillMaxSize().padding(bottom = inset)) {
        CompositionLocalProvider(LocalBottomChromeInset provides 0.dp, content = content)
    }
}

/**
 * A Settings page opened from Your Stash. Settings pages share the hub's ViewModel (they look [SettingsRoute] up on the back
 * stack), and a pairing link can open Your Stash with no hub below it: the hub goes first then, so the lookup can't fail.
 */
private fun NavHostController.openSettingsPage(route: Any) {
    if (runCatching { getBackStackEntry(SettingsRoute) }.isFailure) navigate(SettingsRoute) { launchSingleTop = true }
    navigate(route)
}

/** Both ends of the move are bottom-bar tabs: a tab switch, not a page opening. */
private fun AnimatedContentTransitionScope<NavBackStackEntry>.isTabSwitch(): Boolean {
    fun NavBackStackEntry.isTab() = TopLevelDestination.entries.any { destination.hasRoute(it.route::class) }
    return initialState.isTab() && targetState.isTab()
}

private fun AnimatedContentTransitionScope<NavBackStackEntry>.navMs(): Int =
    if (isTabSwitch()) StashMotion.TAB_SWITCH_MS else StashMotion.PUSH_POP_MS

@Composable
private fun StashNavGraph(
    navController: NavHostController,
    modifier: Modifier,
    onSelectionModeChanged: (Boolean) -> Unit,
    onRecordMixesShown: (Boolean) -> Unit,
    onNavigateToTab: (TopLevelDestination) -> Unit,
    posting: CommunityPosting,
    startDestination: Any,
) {
    val playerSheet = LocalPlayerSheet.current
    // The app's one player state (the mini player's), for the Live radio page.
    val nowPlaying: NowPlayingViewModel = hiltViewModel()
    // Sessions: the app's one Go live (GoLiveHost, in the scaffold).
    val goLive = com.stash.feature.nowplaying.session.LocalGoLive.current
    // The app's one Community host (as StashNavHost's): here for Home's one-time card about it.
    val communityHost: CommunityHostViewModel = hiltViewModel()
    // The Sound sheet (the equalizer), over whatever is showing: Settings' Equalizer rows open it in place.
    val openSound = com.stash.core.ui.components.LocalOpenSound.current
    val openVolumeBoost = com.stash.core.ui.components.LocalOpenVolumeBoost.current
    NavHost(
        navController = navController,
        startDestination = startDestination,
        modifier = modifier,
        // Navigation's own default is a 700 ms fade of both screens, which dips dark halfway (two half-faded
        // opaque screens over the black window). Ours: the screen coming on top fades in over the one under it,
        // which stays solid, so there is no dip; a tab switch is the quickest, a page pushed or popped inside
        // a tab a little longer. The pop pair is what Back and predictive Back play. Lengths live in
        // StashMotion; "Remove animations" makes them 0.
        enterTransition = { fadeIn(tween(navMs())) },
        exitTransition = { ExitTransition.None },
        popEnterTransition = { EnterTransition.None },
        popExitTransition = { fadeOut(tween(navMs())) },
    ) {
        composable<HomeRoute> { homeEntry ->
            val invited = rememberCommunityInvite(communityHost)
            HomeScreen(
                // Edit Home: only from Home itself, so a double tap opens one page.
                onOpenHomeLayout = { if (navController.currentBackStackEntry === homeEntry) navController.navigate(SettingsHomeLayoutRoute) },
                onNavigateToSettings = {
                    navController.navigate(SettingsRoute) {
                        // Clear top so repeated taps don't stack Settings entries.
                        launchSingleTop = true
                    }
                },
                // Home's lossless-offline banner routes through onNavigateToSettings
                // (Settings › Audio), where every lossless path — your Qobuz account,
                // a relay endpoint — is set up.
                onNavigateToPlaylist = { playlistId ->
                    navController.navigate(PlaylistDetailRoute(playlistId))
                },
                onShareMix = { id -> navController.navigate(PlaylistDetailRoute(id, openShare = true)) },
                // Liked card: the ViewModel queued the Liked focus; perform the
                // canonical tab switch so Back + bottom-bar state behave exactly
                // like tapping the Library tab — then pop any RESTORED detail
                // screens so LibraryScreen actually composes and consumes the
                // focus now (restoreState can resurrect a playlist detail on
                // top, which would swallow the tap and fire the jump on a later
                // Back). No-op when the restored stack is just Library root.
                onNavigateToLibrary = {
                    onNavigateToTab(TopLevelDestination.LIBRARY)
                    navController.popBackStack(LibraryRoute, inclusive = false)
                },
                // Qobuz discovery album/playlist taps → the shared album-detail
                // screen (playlists ride the same route via QOBUZ_PLAYLIST source).
                onNavigateToAlbum = { album ->
                    navController.navigate(
                        SearchAlbumRoute(
                            browseId = album.id,
                            title = album.title,
                            artist = album.artist,
                            thumbnailUrl = album.thumbnailUrl,
                            year = album.year,
                            source = album.source,
                            qobuzTrackCount = album.trackCount,
                        ),
                    )
                },
                // A New from your artists album's View Artist: the album loads first, so only while Home is still on
                // top (a callback from before a rotation holds a destroyed entry, whose navigate() throws)
                onNavigateToArtist = { id, name ->
                    if (navController.currentBackStackEntry === homeEntry &&
                        homeEntry.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)
                    ) {
                        navController.navigate(SearchArtistRoute(id, name))
                    }
                },
                onSeeAllPlaylists = { genre ->
                    navController.navigate(PlaylistBrowseRoute(genre))
                },
                onNavigateToMixBuilder = { recipeId ->
                    navController.navigate(MixBuilderRoute(recipeId))
                },
                onOpenOpus = { playlistId -> navController.navigate(MadeForYouRoute(playlistId ?: 0)) },
                onSeeAllMixes = { rail ->
                    navController.navigate(MixBrowseRoute(rail.name))
                },
                // Report an issue = diagnostics preview first, GitHub from there.
                onReportIssue = { navController.navigate(DiagnosticsPreviewRoute) },
                communitySection = {
                    CommunitySection(
                        onOpenPost = { id -> navController.navigate(CommunityPostRoute(id)) },
                        onSeeAll = { navController.navigate(CommunityRoute()) },
                        onPost = posting.pick,
                        // Sessions: Tune in is the join, and the player opens on the room.
                        onOpenPlayer = { playerSheet?.expand() },
                        onOpenStation = { id -> navController.navigate(StationRoute(id)) },
                    )
                },
                communityInvite = invited?.let { played ->
                    { CommunityInvite(played, onTurnOn = communityHost::turnOn, onNotNow = communityHost::notNow) }
                },
                yourListeningSection = {
                    YourListeningSection(
                        onOpenHistory = { navController.navigate(ListeningHistoryRoute()) },
                        onOpenStats = { range -> navController.navigate(YourListeningRoute(range)) },
                        onOpenTop = { kind, range -> navController.navigate(TopRoute(kind, range)) },
                        onOpenRecap = { kind, year, month ->
                    // A double tap opens one story, not two (the second's cleanup would end the first's music).
                    navController.navigate(RecapRoute(kind, year, month)) { launchSingleTop = true }
                },
                        // The card that plays now: a tap opens Now Playing rather than starting it over.
                        onOpenNowPlaying = { playerSheet?.expand() },
                    )
                },
                yourRecordSection = {
                    // A double tap opens one record, not two
                    YourRecordSection(onOpen = { navController.openRecord() })
                },
                recordMixesSection = {
                    RecordMixesSection(
                        // Only from Home itself: two quick taps on two cards open one page (a single-top second would take over
                        // the first page's entry, its view model and mix with it)
                        onOpenMix = { id -> if (navController.currentBackStackEntry === homeEntry) navController.navigate(RecordMixRoute(id)) },
                        onShowAll = { navController.openRecord(mixes = true) },
                    )
                },
                liveRadioSection = {
                    LiveRadioSection(onOpen = { navController.navigate(LiveRadioRoute) { launchSingleTop = true } })
                },
            )
        }
        composable<LiveRadioRoute> {
            val player by nowPlaying.uiState.collectAsStateWithLifecycle()
            LiveRadioScreen(player = player, onBack = { navController.popBackStack() })
        }
        composable<PlaylistBrowseRoute> {
            PlaylistBrowseScreen(
                onBack = { navController.popBackStack() },
                onNavigateToAlbum = { album ->
                    navController.navigate(
                        SearchAlbumRoute(
                            browseId = album.id,
                            title = album.title,
                            artist = album.artist,
                            thumbnailUrl = album.thumbnailUrl,
                            year = album.year,
                            source = album.source,
                        ),
                    )
                },
            )
        }
        composable<MoodRoute> {
            MoodScreen(
                onBack = { navController.popBackStack() },
                // A YouTube Music playlist on the album page, which plays and downloads it like an album; an album as itself
                onOpenAlbum = { album ->
                    navController.navigate(
                        SearchAlbumRoute(
                            browseId = album.id,
                            title = album.title,
                            artist = album.artist,
                            thumbnailUrl = album.thumbnailUrl,
                            year = album.year,
                            source = album.source,
                        ),
                    )
                },
            )
        }
        composable<MixBrowseRoute> {
            MixBrowseScreen(
                rail = MixRail.valueOf(it.toRoute<MixBrowseRoute>().rail),
                onBack = { navController.popBackStack() },
                onOpenMix = { id -> navController.navigate(PlaylistDetailRoute(id)) },
            )
        }
        composable<MixBuilderRoute> {
            AboveChrome {
                MixBuilderScreen(
                    onBack = { navController.popBackStack() },
                    // The whole line goes along, so nothing has to be typed twice; Stash Bot sends it once Make it is tapped.
                    onMadeForYou = { ask -> navController.navigate(MadeForYouRoute(ask = ask)) },
                    onOpenMix = { navController.navigate(PlaylistDetailRoute(it)) },
                    onShareMix = { navController.navigate(PlaylistDetailRoute(it, openShare = true)) },
                )
            }
        }
        composable<MadeForYouRoute> {
            AboveChrome {
                com.stash.feature.library.madeforyou.MadeForYouScreen(
                    onBack = { navController.popBackStack() },
                    onOpenHome = { navController.popBackStack(HomeRoute, inclusive = false) },
                )
            }
        }
        composable<LibraryRoute> {
            LibraryScreen(
                onNavigateToPlaylist = { playlistId ->
                    navController.navigate(PlaylistDetailRoute(playlistId))
                },
                onOpenMadeForYou = { playlistId -> navController.navigate(MadeForYouRoute(playlistId)) },
                onNavigateToArtist = { artistName ->
                    navController.navigate(ArtistDetailRoute(artistName))
                },
                onSelectionModeChanged = onSelectionModeChanged,
                // The empty library's buttons: real tab switches (Back and the tab bar behave
                // as if tapped), and Accounts the way Sync's Re-authenticate opens it.
                onNavigateToSync = { onNavigateToTab(TopLevelDestination.SYNC) },
                onNavigateToSearch = { onNavigateToTab(TopLevelDestination.SEARCH) },
                onOpenLink = { navController.openMusicLink(it) },
                onOpenPlaylistFile = { navController.navigate(PlaylistFileRoute(it)) },
                onNavigateToAccounts = {
                    navController.navigate(SettingsRoute) {
                        launchSingleTop = true
                    }
                    navController.navigate(SettingsAccountsRoute()) {
                        launchSingleTop = true
                    }
                },
            )
        }
        composable<SearchRoute> { searchEntry ->
            SearchScreen(
                onOpenLink = { navController.openMusicLink(it) },
                // Only from Search itself: two quick taps on two tiles open one page
                onOpenMood = { tile ->
                    if (navController.currentBackStackEntry === searchEntry) navController.navigate(MoodRoute(tile.title, tile.params))
                },
                onNavigateToArtist = { id, name, avatar ->
                    navController.navigate(SearchArtistRoute(id, name, avatar))
                },
                onNavigateToAlbum = { album ->
                    navController.navigate(
                        SearchAlbumRoute(
                            browseId = album.id,
                            title = album.title,
                            artist = album.artist,
                            thumbnailUrl = album.thumbnailUrl,
                            year = album.year,
                            source = album.source,
                            // A Qobuz album from the Albums row: #481's YouTube Music copy needs its length.
                            qobuzTrackCount = album.trackCount,
                        ),
                    )
                },
            )
        }
        composable<SyncRoute> {
            SyncScreen(
                onNavigateToFailedMatches = {
                    navController.navigate(FailedMatchesRoute())
                },
                onNavigateToFailedDownloads = {
                    navController.navigate(FailedDownloadsRoute)
                },
                // Connecting, and "Re-authenticate", open Accounts itself, where an
                // expired card leads with Reconnect. Settings goes under it first:
                // Accounts shares the ViewModel scoped to the SettingsRoute entry
                // (getBackStackEntry throws without it), as the captcha deep link
                // does. Back from Accounts lands on Settings, then Sync.
                onNavigateToAccounts = {
                    navController.navigate(SettingsRoute) {
                        launchSingleTop = true
                    }
                    navController.navigate(SettingsAccountsRoute()) {
                        launchSingleTop = true
                    }
                },
                onManageSource = { source -> navController.navigate(ManagePlaylistsRoute(source.name)) },
                onManageSpotifyAccount = { accountId ->
                    navController.navigate(ManagePlaylistsRoute(com.stash.feature.sync.SyncSource.SPOTIFY.name, accountId))
                },
                onPickFromEverySpotifyAccount = {
                    navController.navigate(
                        ManagePlaylistsRoute(com.stash.feature.sync.SyncSource.SPOTIFY.name, everySpotifyAccount = true),
                    )
                },
                onOpenHistory = { navController.navigate(SyncHistoryRoute) },
                onOpenDownloads = { navController.navigate(DownloadManagementRoute) },
                onOpenPlaylist = { id -> navController.navigate(PlaylistDetailRoute(id)) },
            )
        }
        composable<SyncHistoryRoute> {
            AboveChrome {
                com.stash.feature.sync.SyncHistoryScreen(
                    onBack = { navController.popBackStack() },
                    // Blocked Songs + Downloads moved here from the Sync tab itself.
                    onNavigateToBlockedSongs = { navController.navigate(BlockedSongsRoute) },
                    onNavigateToDownloads = { navController.navigate(DownloadManagementRoute) },
                    onManageSource = { source -> navController.navigate(ManagePlaylistsRoute(source.name)) },
                )
            }
        }
        composable<ManagePlaylistsRoute> {
            val route = it.toRoute<ManagePlaylistsRoute>()
            AboveChrome {
                ManagePlaylistsScreen(
                    source = com.stash.feature.sync.SyncSource.valueOf(route.source),
                    onBack = { navController.popBackStack() },
                    onOpenPlaylist = { id -> navController.navigate(PlaylistDetailRoute(id)) },
                    spotifyAccountId = route.spotifyAccountId.takeIf { id -> id > 0 },
                    everySpotifyAccount = route.everySpotifyAccount,
                )
            }
        }
        composable<SettingsRoute> {
            val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
            SettingsHubScreen(
                onOpenPlayback = { navController.navigate(SettingsPlaybackRoute) },
                onOpenAudioQuality = { navController.navigate(SettingsAudioQualityRoute) },
                onOpenAccounts = { navController.navigate(SettingsAccountsRoute()) },
                onOpenLibraryStorage = { navController.navigate(SettingsLibraryStorageRoute()) },
                onOpenAppearance = { navController.navigate(SettingsAppearanceRoute) },
                onOpenAbout = { navController.navigate(SettingsAboutRoute) },
                onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
                // Through Audio & Quality, so Back from a search hit lands where it lives.
                onOpenLosslessSources = {
                    navController.navigate(SettingsAudioQualityRoute)
                    navController.navigate(SettingsLosslessSourcesRoute)
                },
                onOpenHomeLayout = {
                    navController.navigate(SettingsAppearanceRoute)
                    navController.navigate(SettingsHomeLayoutRoute)
                },
                // Through Audio & Quality, where its row is, the Sound sheet over it.
                onOpenEqualizer = {
                    navController.navigate(SettingsAudioQualityRoute)
                    openSound?.invoke() ?: navController.navigate(EqualizerRoute)
                },
                onOpenAddons = { navController.navigate(SettingsAddonsRoute) },
                // Through Library & Storage, where its row is, so Back from a search hit lands there.
                onOpenYourStash = if (com.stash.app.BuildConfig.WEB_LINK_ENABLED) {
                    {
                        navController.navigate(SettingsLibraryStorageRoute())
                        navController.navigate(WebLinkRoute())
                    }
                } else {
                    null
                },
            )
        }

        composable<SettingsPlaybackRoute> { backStackEntry ->
            val settingsEntry = remember(backStackEntry) { navController.getBackStackEntry(SettingsRoute) }
            val viewModel: com.stash.feature.settings.SettingsViewModel =
                androidx.hilt.navigation.compose.hiltViewModel(settingsEntry)
            com.stash.feature.settings.SettingsPlaybackScreen(
                onBack = { navController.popBackStack() },
                viewModel = viewModel,
            )
        }
        composable<SettingsAudioQualityRoute> { backStackEntry ->
            val settingsEntry = remember(backStackEntry) { navController.getBackStackEntry(SettingsRoute) }
            val viewModel: com.stash.feature.settings.SettingsViewModel =
                androidx.hilt.navigation.compose.hiltViewModel(settingsEntry)
            com.stash.feature.settings.SettingsAudioQualityScreen(
                onNavigateToBluetoothCodec = { navController.navigate(SettingsBluetoothCodecRoute) },
                onBack = { navController.popBackStack() },
                onNavigateToEqualizer = { openSound?.invoke() ?: navController.navigate(EqualizerRoute) },
                onNavigateToVolumeBoost = { openVolumeBoost?.invoke() ?: navController.navigate(EqualizerRoute) },
                onNavigateToLosslessSources = { navController.navigate(SettingsLosslessSourcesRoute) },
                onNavigateToTidalApp = { navController.navigate(SettingsTidalAppRoute) },
                viewModel = viewModel,
            )
        }
        composable<SettingsTidalAppRoute> {
            com.stash.feature.settings.tidal.TidalAppScreen(onBack = { navController.popBackStack() })
        }
        composable<SettingsLosslessSourcesRoute> { backStackEntry ->
            val settingsEntry = remember(backStackEntry) { navController.getBackStackEntry(SettingsRoute) }
            val viewModel: com.stash.feature.settings.SettingsViewModel =
                androidx.hilt.navigation.compose.hiltViewModel(settingsEntry)
            com.stash.feature.settings.SettingsLosslessSourcesScreen(
                onBack = { navController.popBackStack() },
                // Change order on the routing rows: the play order is dragged on Add-ons (#1112). Reached
                // from Add-ons (its Qobuz row opens this page), it goes back there instead of stacking another.
                onOpenAddons = {
                    if (!navController.popBackStack<SettingsAddonsRoute>(inclusive = false)) navController.navigate(SettingsAddonsRoute)
                },
                viewModel = viewModel,
            )
        }
        // Settings › Audio & Quality › Output › Bluetooth codec. Its own view model (the codec controller's
        // state), so it needs no Settings entry below it, unlike the two pages above.
        composable<SettingsBluetoothCodecRoute> {
            com.stash.feature.settings.BluetoothCodecScreen(onBack = { navController.popBackStack() })
        }
        // Settings › Add-ons (add-ons phase 4 §2.1): the list, an add-on's page, Add from a link. They
        // keep their own view models, so a link shared to Stash can open them with no Settings below.
        composable<SettingsAddonsRoute> {
            com.stash.feature.settings.addons.AddonsScreen(
                onBack = { navController.popBackStack() },
                onOpenAddon = { key -> navController.navigate(SettingsAddonRoute(key)) },
                onAddFromLink = { link -> navController.navigate(SettingsAddonAddRoute(link = link)) },
                // Your Qobuz account's row: its sign-in is on Lossless sources, which reads Settings' view model.
                onOpenLosslessSources = { navController.openSettingsPage(SettingsLosslessSourcesRoute) },
                onOpenExtensions = { key -> navController.navigate(SettingsMornyeRoute(key)) },
                // A verification page takes the whole screen: the same hide as a multi-select.
                onFullScreen = onSelectionModeChanged,
            )
        }
        composable<SettingsMornyeRoute> { backStackEntry ->
            val route = backStackEntry.toRoute<SettingsMornyeRoute>()
            com.stash.feature.settings.addons.MornyeExtensionsScreen(
                onBack = { navController.popBackStack() },
                openKey = route.key,
                verifyAtOnce = route.verify,
                onFullScreen = onSelectionModeChanged,
            )
        }
        composable<SettingsAddonRoute> { backStackEntry ->
            com.stash.feature.settings.addons.AddonPageScreen(
                addonKey = backStackEntry.toRoute<SettingsAddonRoute>().key,
                onBack = { navController.popBackStack() },
                onReplaceLink = { entryKey -> navController.navigate(SettingsAddonAddRoute(replace = entryKey)) },
                onOpenExtension = { key -> navController.navigate(SettingsMornyeRoute(key)) },
            )
        }
        composable<SettingsAddonAddRoute> { backStackEntry ->
            val route = backStackEntry.toRoute<SettingsAddonAddRoute>()
            // Its scanner fills the screen and its form sits above the keyboard: kept above the chrome.
            AboveChrome {
                com.stash.feature.settings.addons.AddFromLinkScreen(
                    onBack = { navController.popBackStack() },
                    onAdded = {
                        when {
                            // Replace link: back to the add-on's page.
                            route.replace != null -> navController.popBackStack()
                            // Added: back to the list under this screen, which shows the new row…
                            navController.popBackStack<SettingsAddonsRoute>(inclusive = false) -> Unit
                            // …or, opened by a share with no list below it, the list in this screen's place.
                            else -> navController.navigate(SettingsAddonsRoute) { popUpTo<SettingsAddonAddRoute> { inclusive = true } }
                        }
                    },
                    initialLink = route.link,
                    replacingKey = route.replace,
                )
            }
        }
        composable<SettingsAccountsRoute> { backStackEntry ->
            // Its Spotify / YouTube Music / Discord sign-in WebViews replace the whole screen, and
            // their pages pin buttons to the bottom (Google's Next): kept above the chrome.
            AboveChrome {
                val settingsEntry = remember(backStackEntry) { navController.getBackStackEntry(SettingsRoute) }
                val viewModel: com.stash.feature.settings.SettingsViewModel =
                    androidx.hilt.navigation.compose.hiltViewModel(settingsEntry)
                com.stash.feature.settings.SettingsAccountsScreen(
                    onBack = { navController.popBackStack() },
                    focusCloud = backStackEntry.toRoute<SettingsAccountsRoute>().cloud,
                    viewModel = viewModel,
                    onOpenLink = { navController.openMusicLink(it) },
                )
            }
        }
        composable<SettingsLibraryStorageRoute> { backStackEntry ->
            val settingsEntry = remember(backStackEntry) { navController.getBackStackEntry(SettingsRoute) }
            val viewModel: com.stash.feature.settings.SettingsViewModel =
                androidx.hilt.navigation.compose.hiltViewModel(settingsEntry)
            com.stash.feature.settings.SettingsLibraryStorageScreen(
                onBack = { navController.popBackStack() },
                onNavigateToLibraryHealth = { navController.navigate(LibraryHealthRoute) },
                onNavigateToShrinkLibrary = { navController.navigate(ShrinkLibraryRoute) },
                viewModel = viewModel,
                onNavigateToYourStash = if (com.stash.app.BuildConfig.WEB_LINK_ENABLED) {
                    { navController.navigate(WebLinkRoute()) }
                } else {
                    null
                },
                backupShortcut = backStackEntry.toRoute<SettingsLibraryStorageRoute>().backup?.let { name ->
                    com.stash.feature.settings.weblink.BackupShortcut.entries.firstOrNull { it.name == name }
                },
                onOpenRecord = { navController.openRecord() },
                onOpenStashBot = { navController.navigate(MadeForYouRoute()) },
                // Not connected: the app's own Last.fm sign-in, on Accounts & Sync
                yourRecordLastfm = {
                    com.stash.feature.record.lastfm.recordLastfmSettingsRows(onConnect = { navController.navigate(SettingsAccountsRoute()) { launchSingleTop = true } })
                },
                // "Use your record in mixes" and "Kept out of your mixes" (owner decisions D2, D1)
                yourRecordInMixes = { com.stash.feature.record.taste.recordInMixesSettingsRows() },
            )
        }
        composable<WebLinkRoute> {
            // Its QR scanner pins a button to the bottom edge: kept above the chrome.
            AboveChrome {
                com.stash.feature.settings.weblink.YourStashScreen(
                    onBack = { navController.popBackStack() },
                    onOpenCloud = { navController.openSettingsPage(SettingsAccountsRoute(cloud = true)) },
                    onBackupShortcut = { navController.openSettingsPage(SettingsLibraryStorageRoute(backup = it.name)) },
                    // Stash accounts: only while the build flag is on (debug). Off, the page has no way into the flow.
                    onOpenAccount = if (com.stash.app.BuildConfig.ACCOUNTS_ENABLED) {
                        { start -> navController.navigate(AccountRoute(start)) { launchSingleTop = true } }
                    } else {
                        null
                    },
                )
            }
        }
        // The account flow, full screen (the scaffold hides its chrome for this route). With the flag off nothing
        // navigates here, and the screen closes itself if something ever did.
        composable<AccountRoute> { entry ->
            val leave = { if (navController.currentBackStackEntry === entry) navController.popBackStack() }
            com.stash.feature.settings.account.AccountFlowScreen(
                onClose = { leave() },
                // Back to Your Stash, which is right below (the flow is only ever opened from it).
                onSeeYourStash = { leave() },
            )
        }
        composable<SettingsAppearanceRoute> { backStackEntry ->
            val settingsEntry = remember(backStackEntry) { navController.getBackStackEntry(SettingsRoute) }
            val viewModel: com.stash.feature.settings.SettingsViewModel =
                androidx.hilt.navigation.compose.hiltViewModel(settingsEntry)
            com.stash.feature.settings.SettingsAppearanceScreen(
                onBack = { navController.popBackStack() },
                onOpenHomeLayout = { navController.navigate(SettingsHomeLayoutRoute) },
                viewModel = viewModel,
            )
        }
        composable<SettingsHomeLayoutRoute> { backStackEntry ->
            // From Home's Edit Home there is no Settings below: the page keeps its own view model, and Back goes straight to Home.
            val owner = remember(backStackEntry) { runCatching { navController.getBackStackEntry(SettingsRoute) }.getOrNull() ?: backStackEntry }
            val viewModel: com.stash.feature.settings.SettingsViewModel = androidx.hilt.navigation.compose.hiltViewModel(owner)
            com.stash.feature.settings.SettingsHomeLayoutScreen(
                onBack = { navController.popBackStack() },
                viewModel = viewModel,
            )
        }
        composable<SettingsAboutRoute> { backStackEntry ->
            val settingsEntry = remember(backStackEntry) { navController.getBackStackEntry(SettingsRoute) }
            val viewModel: com.stash.feature.settings.SettingsViewModel =
                androidx.hilt.navigation.compose.hiltViewModel(settingsEntry)
            com.stash.feature.settings.SettingsAboutScreen(
                onBack = { navController.popBackStack() },
                onNavigateToDiagnosticsPreview = { navController.navigate(DiagnosticsPreviewRoute) },
                viewModel = viewModel,
            )
        }

        // The Equalizer is the Sound sheet now: a link to its old screen opens the sheet over the screen it came from.
        composable<EqualizerRoute> {
            LaunchedEffect(Unit) {
                navController.popBackStack()
                openSound?.invoke()
            }
        }

        composable<LibraryHealthRoute> {
            AboveChrome {
                LibraryHealthScreen(
                    onNavigateBack = { navController.popBackStack() },
                    onOpenPossibleDuplicates = { navController.navigate(PossibleDuplicatesRoute) },
                )
            }
        }

        // Laid out under the glass chrome itself: its button floats above the mini player.
        composable<ShrinkLibraryRoute> {
            com.stash.feature.settings.shrink.ShrinkLibraryScreen(onBack = { navController.popBackStack() })
        }

        composable<PossibleDuplicatesRoute> {
            AboveChrome {
                com.stash.feature.settings.libraryhealth.PossibleDuplicatesScreen(
                    onNavigateBack = { navController.popBackStack() },
                )
            }
        }

        composable<DiagnosticsPreviewRoute> {
            AboveChrome {
                com.stash.feature.settings.diagnostics.DiagnosticsPreviewScreen(
                    onNavigateBack = { navController.popBackStack() },
                )
            }
        }

        composable<BlockedSongsRoute> {
            AboveChrome {
                BlockedSongsScreen(
                    onBack = { navController.popBackStack() },
                )
            }
        }

        composable<PlaylistDetailRoute> {
            PlaylistDetailScreen(
                onBack = { navController.popBackStack() },
                onSelectionModeChanged = onSelectionModeChanged,
                // Daily Discover's "Use your record in mixes" (owner 2026-11-04; Settings keeps its row too)
                stashMixRow = { id, modifier -> com.stash.feature.record.taste.DailyDiscoverRecordRow(playlistId = id, modifier = modifier) },
            )
        }

        composable<SharedMixRoute> {
            AboveChrome {
                com.stash.feature.library.share.SharedMixScreen(
                    onBack = { navController.popBackStack() },
                    onOpenPlaylist = { id -> navController.navigate(PlaylistDetailRoute(id)) },
                    // Follow / Save a copy land on the new playlist; Back skips the mix screen.
                    onJoinedPlaylist = { id ->
                        navController.navigate(PlaylistDetailRoute(id)) { popUpTo<SharedMixRoute> { inclusive = true } }
                    },
                )
            }
        }

        composable<SharedTrackRoute> {
            AboveChrome {
                com.stash.feature.library.share.SharedTrackScreen(onBack = { navController.popBackStack() })
            }
        }

        composable<LinkImportRoute> {
            AboveChrome {
                com.stash.feature.library.share.LinkImportScreen(
                    onBack = { navController.popBackStack() },
                    // Back from the playlist skips the link's screen.
                    onOpenPlaylist = { id -> navController.navigate(PlaylistDetailRoute(id)) { popUpTo<LinkImportRoute> { inclusive = true } } },
                )
            }
        }

        // A playlist file from Library's "+": the link's screen, reading the file instead.
        composable<PlaylistFileRoute> {
            AboveChrome {
                com.stash.feature.library.share.LinkImportScreen(
                    onBack = { navController.popBackStack() },
                    onOpenPlaylist = { id -> navController.navigate(PlaylistDetailRoute(id)) { popUpTo<PlaylistFileRoute> { inclusive = true } } },
                )
            }
        }

        // Community and its Live list are one page (2026-12-26): SessionsRoute opens it on Live.
        val community = @Composable { mine: Boolean, live: Boolean ->
            CommunityScreen(
                mine = mine,
                live = live,
                onBack = { navController.popBackStack() },
                onOpenPost = { id -> navController.navigate(CommunityPostRoute(id)) },
                onPost = posting.pick,
                onOpenPlayer = { playerSheet?.expand() },
                onGoLive = { goLive?.begin?.invoke() },
                onYourStation = { navController.navigate(YourStationRoute) { launchSingleTop = true } },
                onOpenStation = { id -> navController.navigate(StationRoute(id)) { launchSingleTop = true } },
                // The scaffold's recap sheet shows it: both read the one recorder.
                onOpenRecap = hiltViewModel<com.stash.feature.nowplaying.session.SessionRecapViewModel>()::show,
            )
        }
        composable<CommunityRoute> { community(it.toRoute<CommunityRoute>().mine, false) }
        composable<SessionsRoute> { community(false, true) }

        composable<StationRoute> {
            com.stash.feature.community.sessions.StationScreen(
                onBack = { navController.popBackStack() },
                onOpenPlayer = { playerSheet?.expand() },
                onYourStation = { navController.navigate(YourStationRoute) { launchSingleTop = true } },
            )
        }

        composable<YourStationRoute> {
            com.stash.feature.community.sessions.YourStationScreen(
                onBack = { navController.popBackStack() },
                onGoLive = { goLive?.begin?.invoke() },
                onOpenPlayer = { playerSheet?.expand() },
            )
        }

        composable<CommunityPostRoute> { entry ->
            // Save a copy opens the new playlist (Back returns to the post), and a take-down closes the post. Both run
            // from a ViewModel coroutine, so each acts only while this entry is the top of a live back stack: a
            // take-down's reply after Back (the ViewModel lives through the 700 ms fade) would otherwise pop the screen
            // below too (from Home: Home itself, a blank screen), and a callback left over from before a rotation holds
            // the old NavController, whose entry is DESTROYED (navigate() on it throws, so a finished save would read
            // as failed). CommunityPostViewModel reads the route's `postId` from SavedStateHandle by that name.
            val onTop = {
                navController.currentBackStackEntry === entry && entry.lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)
            }
            CommunityPostScreen(
                onBack = { if (onTop()) navController.popBackStack() },
                onOpenPlaylist = { id -> if (onTop()) navController.navigate(PlaylistDetailRoute(id)) },
                onOpenPost = { id -> if (onTop()) navController.navigate(CommunityPostRoute(id)) },
                onOpenArtist = { id, name, avatar -> if (onTop()) navController.navigate(SearchArtistRoute(id, name, avatar)) },
            )
        }

        composable<ListeningHistoryRoute> {
            HistoryScreen(onBack = { navController.popBackStack() })
        }

        composable<YourListeningRoute> {
            ListeningStatsScreen(
                onBack = { navController.popBackStack() },
                onOpenHistory = { day -> navController.navigate(ListeningHistoryRoute(day ?: -1L)) },
                onOpenTop = { kind, range -> navController.navigate(TopRoute(kind, range)) },
                onOpenArtist = { name -> navController.navigate(ArtistDetailRoute(name.primaryArtist())) },
                onOpenAlbum = { album, artist -> navController.navigate(AlbumDetailRoute(album, artist)) },
                onOpenRecap = { kind, year, month ->
                    // A double tap opens one story, not two (the second's cleanup would end the first's music).
                    navController.navigate(RecapRoute(kind, year, month)) { launchSingleTop = true }
                },
                onOpenLastFmRecap = { kind, year, month ->
                    navController.navigate(RecapRoute(kind, year, month, source = "lastfm")) { launchSingleTop = true }
                },
            )
        }

        // Full screen over everything (StashScaffold hides the bottom chrome on this route). Pops only while the record is
        // the top entry: its close racing a back must not pop Home as well.
        composable<YourRecordRoute> { entry ->
            RecordScreen(
                onClose = { if (navController.currentBackStackEntry === entry) navController.popBackStack() },
                onOpenMix = { id -> if (navController.currentBackStackEntry === entry) navController.navigate(RecordMixRoute(id)) },
                onMixesShown = onRecordMixesShown,
            )
        }

        // A mix of Your record: a normal screen with the mini player (only the record itself is full screen)
        composable<RecordMixRoute> { entry ->
            RecordMixScreen(
                onBack = { if (navController.currentBackStackEntry === entry) navController.popBackStack() },
                onOpenPlaylist = { id -> navController.navigate(PlaylistDetailRoute(id)) },
                onOpenRecord = {
                    if (navController.currentBackStackEntry === entry) {
                        // Back to the record under it; a mix opened from Home gives its place to the record (closing that comes
                        // back to Home, not to this page)
                        if (!navController.popBackStack<YourRecordRoute>(inclusive = false)) {
                            navController.popBackStack()
                            navController.openRecord(mixes = true)
                        }
                    }
                },
            )
        }

        // Full screen over everything (StashScaffold hides the bottom chrome on this route).
        composable<RecapRoute> { entry ->
            // Pops only while the story is the top entry: a close racing a swipe-down or "Play your
            // top songs" (two closes) must not pop Home as well.
            RecapScreen(
                onClose = { if (navController.currentBackStackEntry === entry) navController.popBackStack() },
                // A Last.fm recap with no account: the story gives way to Settings › Accounts.
                onOpenLastFmSettings = {
                    if (navController.currentBackStackEntry === entry) {
                        navController.popBackStack()
                        navController.navigate(SettingsAccountsRoute())
                    }
                },
            )
        }

        composable<TopRoute> {
            TopScreen(
                onBack = { navController.popBackStack() },
                onOpenArtist = { name -> navController.navigate(ArtistDetailRoute(name.primaryArtist())) },
                onOpenAlbum = { album, artist -> navController.navigate(AlbumDetailRoute(album, artist)) },
            )
        }

        composable<ListenJoinRoute> {
            AboveChrome {
                com.stash.feature.nowplaying.listen.JoinSessionScreen(
                    onBack = { navController.popBackStack() },
                    // After joining, Now Playing is the session: the Join screen goes and the player opens
                    // over the page that was under it.
                    onJoined = {
                        navController.popBackStack<ListenJoinRoute>(inclusive = true)
                        playerSheet?.expand()
                    },
                )
            }
        }

        composable<ArtistDetailRoute> {
            ArtistDetailScreen(
                onBack = { navController.popBackStack() },
                onSelectionModeChanged = onSelectionModeChanged,
            )
        }

        composable<AlbumDetailRoute> {
            AlbumDetailScreen(
                onBack = { navController.popBackStack() },
                onSelectionModeChanged = onSelectionModeChanged,
            )
        }

        composable<LikedSongsDetailRoute> {
            LikedSongsDetailScreen(
                onBack = { navController.popBackStack() },
                onSelectionModeChanged = onSelectionModeChanged,
            )
        }

        composable<FailedMatchesRoute> {
            AboveChrome {
                FailedMatchesScreen(
                    onBack = { navController.popBackStack() },
                    focusTrackId = it.toRoute<FailedMatchesRoute>().focusTrackId,
                )
            }
        }

        composable<FailedDownloadsRoute> {
            AboveChrome {
                FailedDownloadsScreen(onBack = { navController.popBackStack() })
            }
        }
        composable<DownloadManagementRoute> {
            AboveChrome {
                DownloadManagementScreen(onBack = { navController.popBackStack() })
            }
        }

        composable<SearchArtistRoute> {
            ArtistProfileScreen(
                onBack = { navController.popBackStack() },
                onNavigateToAlbum = { album ->
                    navController.navigate(
                        SearchAlbumRoute(
                            browseId = album.id,
                            title = album.title,
                            artist = album.artist,
                            thumbnailUrl = album.thumbnailUrl,
                            year = album.year,
                            source = album.source,
                            // Set on the Qobuz gap-fill albums, null on YouTube's.
                            qobuzTrackCount = album.trackCount,
                        ),
                    )
                },
                onNavigateToArtist = { id, name, avatar ->
                    navController.navigate(SearchArtistRoute(id, name, avatar))
                },
            )
        }

        composable<SearchAlbumRoute> {
            AlbumDiscoveryScreen(
                onBack = { navController.popBackStack() },
                onNavigateToAlbum = { album ->
                    navController.navigate(
                        SearchAlbumRoute(
                            browseId = album.id,
                            title = album.title,
                            artist = album.artist,
                            thumbnailUrl = album.thumbnailUrl,
                            year = album.year,
                            source = album.source,
                        ),
                    )
                },
            )
        }

        // A back stack saved by an older build can still end on Now Playing: drop the entry and
        // open the player sheet instead, unanimated. (Remove two releases after the sheet ships.)
        composable<NowPlayingRoute> {
            LaunchedEffect(Unit) {
                navController.popBackStack(NowPlayingRoute, inclusive = true)
                playerSheet?.snapTo(PlayerSheetAnchor.FULL)
            }
        }
    }
}
