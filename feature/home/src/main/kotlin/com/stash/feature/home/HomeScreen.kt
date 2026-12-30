package com.stash.feature.home

import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvInnerButtons
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.animateColor
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.MarqueeSpacing
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import com.stash.core.ui.theme.SpaceGrotesk
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Language
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.foundation.layout.aspectRatio
import com.stash.core.ui.ambient.LocalAlbumChrome
import com.stash.core.ui.ambient.LocalThemeAccent
import com.stash.core.ui.ambient.PaletteKind
import com.stash.core.ui.ambient.albumGlow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.stash.feature.home.shelves.HomeShelvesViewModel
import com.stash.feature.home.shelves.ShelfAlbumSheet
import com.stash.feature.home.shelves.ShelfSongSheet
import com.stash.data.ytmusic.model.TrackSummary
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import com.stash.core.data.mix.MixBuildState
import com.stash.core.model.MusicSource
import com.stash.core.model.Playlist
import com.stash.core.model.PlaylistType
import com.stash.core.model.Track
import com.stash.core.ui.components.AlbumSquareCard
import com.stash.core.ui.components.CardRail
import com.stash.core.ui.components.CrispChipRow
import com.stash.core.ui.components.DeleteMadePlaylistDialog
import com.stash.core.data.prefs.HomeSection
import com.stash.core.ui.components.DiscoverHeroCard
import com.stash.core.ui.components.GlassCard
import com.stash.core.ui.components.HomeRailCardSize
import com.stash.core.ui.components.SectionHeader
import com.stash.core.ui.components.SourceIndicator
import com.stash.data.ytmusic.model.AlbumSummary
import com.stash.data.ytmusic.model.PlaylistSummary
import com.stash.core.ui.components.streaming.StreamingModeChip
import com.stash.core.ui.components.streaming.StreamingModeSheet
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import com.stash.core.ui.theme.StashTheme
import com.stash.core.common.extensions.pluralize
import com.stash.core.ui.components.bottomChromePadding
import com.stash.core.ui.components.isTv

/**
 * How many mixes a Home rail shows before "See all".
 *
 * The rails were uncapped, so a synced library put ~120 cards into three
 * horizontal lists nobody scrolls to the end of — the tail was unreachable in
 * practice and cost layout on every recomposition. Capped here at the render
 * site and NOT in the ViewModel on purpose: MixBrowseScreen ("See all") reads
 * the same uiState lists, and capping upstream would truncate the full grid too.
 */
private const val HOME_RAIL_LIMIT = 12

/**
 * Home screen composable displaying a premium dark dashboard with sync
 * status, daily mixes, recently added tracks, liked songs, and playlists.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    modifier: Modifier = Modifier,
    onNavigateToSettings: () -> Unit = {},
    onNavigateToPlaylist: (Long) -> Unit = {},
    onNavigateToLibrary: () -> Unit = {},
    onNavigateToAlbum: (AlbumSummary) -> Unit = {},
    /** An artist's page, by its YouTube Music channel id and name: a New from your artists album's View Artist. */
    onNavigateToArtist: (id: String, name: String) -> Unit = { _, _ -> },
    onSeeAllPlaylists: (String) -> Unit = {},
    onNavigateToMixBuilder: (Long?) -> Unit = {},
    /** Opens playlists from Opus: a saved one by its playlist id, or null for a new one. */
    onOpenOpus: (Long?) -> Unit = {},
    // Task 7 wires the actual mix-browse destination; today a no-op from the host.
    onSeeAllMixes: (MixRail) -> Unit = {},
    onReportIssue: () -> Unit = {},
    onOpenHomeLayout: () -> Unit = {},
    onShareMix: (Long) -> Unit = {},
    /** Community's section, from feature/community; the app fills it (spec 2026-09-26 §3). */
    communitySection: @Composable () -> Unit = {},
    /** Home's one-time card about Community while it's off, in the place Community itself would take. Null: no card. */
    communityInvite: (@Composable () -> Unit)? = null,
    /** "Your listening", from feature/listening; renders nothing until there's a listen. */
    yourListeningSection: @Composable () -> Unit = {},
    /** "Your record", from feature/record: the way into the record, or its invitation. */
    yourRecordSection: @Composable () -> Unit = {},
    /** "From your record", from feature/record: mixes only the record's years make, under its card; nothing without an import. */
    recordMixesSection: @Composable () -> Unit = {},
    viewModel: HomeViewModel = hiltViewModel(),
    shelvesViewModel: HomeShelvesViewModel = hiltViewModel(),
) {
    // Long-pressed Stash mix whose action sheet is open (null = closed).
    var actionSheetMixId by remember { mutableStateOf<Long?>(null) }
    // "Delete mix" asks first: it can't be brought back, and its shared link goes with it.
    var mixToDelete by remember { mutableStateOf<HomeMix?>(null) }
    // Long-pressed Daily Discover hero → its own two-row sheet (refresh / minimize).
    var heroActionSheet by remember { mutableStateOf(false) }
    // "Reorder cards" from either of those sheets, and how often it moved one: the pager then shows its first card.
    var reorderCards by remember { mutableStateOf(false) }
    var cardMoves by remember { mutableIntStateOf(0) }
    // Long-pressed "Your playlists" card → Open / Play All / Remove from Home.
    var pinnedSheetPlaylistId by remember { mutableStateOf<Long?>(null) }
    // Long-pressed "Because you like" song → the app's song sheet; "New from your artists" album → its album sheet.
    var shelfSongSheet by remember { mutableStateOf<TrackSummary?>(null) }
    var shelfAlbumSheet by remember { mutableStateOf<AlbumSummary?>(null) }
    // Opening a mix = open its materialized playlist + freshen it if stale.
    // A HomeMix's id IS its playlist id, so this reuses the existing playlist nav.
    val openMix: (Long) -> Unit = { id ->
        viewModel.refreshMixIfStale(id)
        onNavigateToPlaylist(id)
    }
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    // Home's content is in once its first state arrives: that is what the launch reports as fully drawn (TTFD, read by
    // Android's startup stats and the startup benchmark). Only a launch's first report counts.
    androidx.activity.compose.ReportDrawnWhen { !uiState.isLoading }
    val heroMinimized by viewModel.heroMinimized.collectAsStateWithLifecycle()
    val heroCards = uiState.heroCards(minimized = heroMinimized)
    // Home's own streaming shelves (New from your artists, Because you like): built once a day, empty in Offline mode.
    val shelves by shelvesViewModel.state.collectAsStateWithLifecycle()
    LifecycleResumeEffect(shelvesViewModel) {
        shelvesViewModel.onResume()
        onPauseOrDispose {}
    }
    // Master streaming-mode flag. Both the top-bar StreamingModeChip and
    // the sheet (StreamingModeSheet) render from this single source of
    // truth; the chip itself early-returns to nothing while the build-
    // time kill-switch (StashConstants.STREAMING_ENGINE_ENABLED) is off.
    val streamingEnabled by viewModel.streamingEnabled.collectAsStateWithLifecycle()

    // Bottom-sheet state for the playback-mode picker triggered by the
    // top-bar chip. The sheet is the chip's tap target — keeps the chip
    // a single thumb-friendly icon-and-label while still routing a flip
    // through the OnlineOfflinePicker so the user explicitly chooses a
    // tile rather than accidentally toggling mid-scroll.
    var showStreamingSheet by remember { mutableStateOf(false) }
    val streamingSheetState = rememberModalBottomSheetState()

    // One-time privacy disclosure dialog for streaming. Shown the first
    // time the user enables streaming; the ViewModel persists the
    // "seen" flag and emits a Unit signal on the SharedFlow. The toggle
    // itself flips instantly — this dialog is informational, not a
    // confirmation gate.
    var showStreamingDisclosure by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        viewModel.showStreamingDisclosure.collect {
            showStreamingDisclosure = true
        }
    }

    val toastContext = LocalContext.current
    LaunchedEffect(Unit) {
        viewModel.userMessages.collect { msg ->
            android.widget.Toast.makeText(toastContext, msg, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    // The shelf sheets' answers: "Added to queue", "Added album to queue", "Couldn't load this album"...
    LaunchedEffect(shelvesViewModel) {
        merge(
            shelvesViewModel.songMessages,
            shelvesViewModel.albumMessages.map { toastContext.getString(it) },
        ).collect { msg ->
            android.widget.Toast.makeText(toastContext, msg, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    // The album's glow at the top of Home (D9): drawn on the list's own node, before the status-bar
    // padding, so it starts at the top of the screen and stays put while the feed scrolls under it.
    // Read at draw time: a song change's crossfade redraws it without recomposing the feed. Off with
    // Album colours on Neutral, as the rest of the page's accents.
    val albumChrome = LocalAlbumChrome.current
    val tv = isTv()
    val albumGlowOn = LocalThemeAccent.current.followsSong && !tv
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .albumGlow(albumChrome, enabled = albumGlowOn)
            .statusBarsPadding(),
        // Edge to edge under the glass mini player + tab bar: they blur the feed as it scrolls by.
        contentPadding = PaddingValues(start = if (tv) 16.dp else 0.dp, end = if (tv) 16.dp else 0.dp, bottom = bottomChromePadding(120.dp)),
    ) {
        // ── Supporter pill (full row) ─────────────────────────────────
        // v0.9.13: live data from TipJarRepository. Tap → ko-fi.
        item {
            val tipJar = uiState.tipJar
            val pillSupporters = remember(tipJar) {
                val live = tipJar.supporters.map {
                    Supporter(name = it.name, amount = "$${it.amountUsd}", message = it.message)
                }
                // Legacy donors pre-date the Ko-fi webhook and exist nowhere
                // in the Worker's KV — they always ride the tape (deduped in
                // case they ever re-donate through the live pipeline).
                val liveNames = live.map { it.name.lowercase() }.toSet()
                live + LEGACY_SUPPORTERS.filter { it.name.lowercase() !in liveNames }
            }
            // Edge-to-edge: the ticker runs the full screen width, no card
            // chrome — maximum runway for the scrolling messages.
            SupporterTicker(
                supporters = pillSupporters,
                remoteAnnouncements = tipJar.announcements,
                remoteEvery = tipJar.every,
                // Above the wordmark (owner, 2026-10-22): the title row's own padding spaces it.
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // ── App title row: wordmark + social icons ────────────────────
        // v0.9.13: empty space to the right of the wordmark holds quick
        // links to the project (GitHub, X). Supporter pill moves back
        // to its own full-width row below.
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // One ink (owner, 2026-10-11): white on dark / aubergine on light, and while a song
                // plays the contrast-checked tint of its mood colour, crossfading over 800 ms. Read
                // at draw time, so the crossfade redraws the wordmark without recomposing the feed.
                val wordmark = painterResource(id = com.stash.core.ui.R.drawable.wordmark_stash)
                val chrome = LocalAlbumChrome.current
                val wordmarkDesc = stringResource(R.string.home_cd_wordmark)
                Spacer(
                    modifier = Modifier
                        .height(37.dp)
                        .aspectRatio(wordmark.intrinsicSize.width / wordmark.intrinsicSize.height)
                        .semantics { contentDescription = wordmarkDesc }
                        .drawBehind {
                            with(wordmark) { draw(size, colorFilter = ColorFilter.tint(chrome.wordmark)) }
                        },
                )
                Spacer(modifier = Modifier.weight(1f))

                // Streaming-mode control (a quiet globe online, a disc and "Offline" offline). Tap → opens the
                // StreamingModeSheet for the picker. Gated on
                // STREAMING_ENGINE_ENABLED inside the composable so it
                // renders nothing when the flag is off.
                StreamingModeChip(
                    streamingEnabled = streamingEnabled,
                    onClick = { showStreamingSheet = true },
                )

                val socialUriHandler = LocalUriHandler.current
                IconButton(
                    onClick = { runCatching { socialUriHandler.openUri(STASH_DISCORD_URL) } },
                    modifier = Modifier.size(40.dp),
                ) {
                    androidx.compose.material3.Icon(
                        painter = androidx.compose.ui.res.painterResource(
                            id = com.stash.core.ui.R.drawable.ic_brand_discord,
                        ),
                        contentDescription = stringResource(R.string.home_cd_discord),
                        tint = androidx.compose.ui.graphics.Color(0xFF5865F2),
                        modifier = Modifier.size(20.dp),
                    )
                }

                var showHelpMenu by remember { mutableStateOf(false) }
                Box {
                    IconButton(
                        onClick = { showHelpMenu = true },
                        modifier = Modifier.size(40.dp),
                    ) {
                        androidx.compose.material3.Icon(
                            imageVector = Icons.Filled.Build,
                            contentDescription = stringResource(R.string.home_cd_help_menu),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = showHelpMenu,
                        onDismissRequest = { showHelpMenu = false },
                    ) {
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(
                                        text = stringResource(R.string.home_report_issue),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = stringResource(R.string.home_report_issue_desc),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.Build,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            onClick = {
                                showHelpMenu = false
                                // The diagnostics preview first (Share / Copy), with
                                // the GitHub link at its foot — a bug filed with the
                                // report attached is one nobody has to ask about.
                                onReportIssue()
                            },
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(
                                        text = stringResource(R.string.home_help_translate),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = stringResource(R.string.home_help_translate_desc),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.Language,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            onClick = {
                                showHelpMenu = false
                                runCatching { socialUriHandler.openUri(STASH_WEBSITE_URL) }
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.home_request_translator_access),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            onClick = {
                                showHelpMenu = false
                                runCatching { socialUriHandler.openUri(STASH_TRANSLATE_ACCESS_FORM_URL) }
                            },
                        )
                    }
                }
            }
        }

        // ── Lossless connect nudge ───────────────────────────────────
        // Shown when the user has lossless toggled OFF and hasn't
        // dismissed. Tap routes to Settings; X dismisses forever.
        // Stacks below the Last.fm banner if both apply.
        uiState.losslessPrompt?.let {
            item {
                Spacer(Modifier.height(6.dp))
                LosslessConnectBanner(
                    onSetUp = {
                        viewModel.requestSettingsLosslessFocus()
                        onNavigateToSettings()
                    },
                    onDismiss = viewModel::dismissLosslessBanner,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }

        // ── Lossless offline ─────────────────────────────────────────
        // Shown while lossless is ON, the shared path looks dead and
        // the user owns no lossless source of their own — the one
        // moment connecting an account is the difference between FLAC
        // and a silent YouTube fallback. Tap opens Settings › Audio;
        // X declines forever.
        if (uiState.showLosslessOffline) {
            item {
                Spacer(Modifier.height(6.dp))
                LosslessOfflineBanner(
                    onConnect = {
                        viewModel.requestSettingsLosslessFocus()
                        onNavigateToSettings()
                    },
                    onDismiss = viewModel::dismissLosslessOffline,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }

        // ── Re-tagging library (metadata backfill progress) ──────────
        // v0.9.35: surfaces MetadataBackfillWorker progress on upgrade
        // so users know why disk IO / yt-dlp activity is happening. The
        // banner renders Hidden in the steady state (post-backfill); the
        // 2-second "Done" pulse self-acks via LaunchedEffect inside the
        // composable.
        if (uiState.metadataBackfillBanner !is com.stash.feature.home.banner.MetadataBackfillBannerState.Hidden) {
            item {
                Spacer(Modifier.height(6.dp))
                com.stash.feature.home.banner.MetadataBackfillBanner(
                    state = uiState.metadataBackfillBanner,
                    onFinishedAcknowledged = viewModel::onMetadataBackfillFinishedAcknowledged,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }

        // ── User-arranged sections (Settings > Appearance > Home layout) ──
        // Order + visibility come from uiState.sections. The genre chips
        // steer only the Qobuz rows, so they ride glued above the FIRST
        // visible Qobuz section wherever the user placed it — and the old
        // chips→header seam (16dp spacer stacked on the header's 12dp
        // padding, 28dp of blank) tightens to 2dp + 12dp for that row.
        val firstQobuzSection = uiState.sections.firstOrNull {
            it == HomeSection.NEW_RELEASES ||
                it == HomeSection.QOBUZ_PLAYLISTS ||
                it == HomeSection.TOP_ALBUMS
        }
        // Where Community goes the first time it's turned on: directly under Discover, or first without it.
        val inviteUnder = HomeSection.DISCOVER.takeIf { it == uiState.sections.firstOrNull() }
        if (communityInvite != null && inviteUnder == null) item(key = "section_community_invite") { communityInvite() }
        uiState.sections.forEach { section ->
            val chipsLead = uiState.qobuzDiscoveryEnabled && section == firstQobuzSection
            if (chipsLead) {
                item(key = "section_genre_chips") {
                    Spacer(Modifier.height(14.dp))
                    CrispChipRow(
                        chips = uiState.genres.map { it.label },
                        selected = uiState.selectedGenre,
                        onSelect = viewModel::onSelectGenre,
                    )
                }
            }
            // Playlists saved from Opus sit with the listener's own playlists, just above them (under Daily Discover by default).
            if (section == HomeSection.YOUR_PLAYLISTS) item(key = "section_opus") {
                OpusRail(onNew = { onOpenOpus(null) }, onOpen = { onOpenOpus(it) }, onPlay = viewModel::playMix, onShare = onShareMix)
            }
            when (section) {
                // ── Discover hero pager (Daily Discover + your Stash mixes) ──
                // A mix created from the hero's ＋ ring lands right here as an
                // identical sibling card — swipe between Daily Discover and your
                // own mixes (dots below signal the pages). Long-press a Your-mix
                // page for the action sheet (refresh / edit / delete / hide).
                // Replaces the old "Your mixes" rail.
                HomeSection.DISCOVER -> item(key = "section_discover") {
                    Spacer(Modifier.height(6.dp))
                    // Minimized (long-press → "Minimize for now") drops the hero page
                    // for the session; the mix pages keep the pager alive. Distinct
                    // from hero == null (not connected), which shows PersonalizeCard.
                    val hero = if (heroMinimized) null else uiState.hero
                    // Daily Discover still being built: its slot (its page of the pager) holds
                    // a "Building…" card instead of sitting empty.
                    when {
                        uiState.isLoading -> DiscoverHeroCard(
                            label = stringResource(R.string.home_updated_daily),
                            title = stringResource(R.string.home_discover_title),
                            subtitle = "",
                            artUrl = null,
                            onPlay = {},
                            onOpen = {},
                            loading = true,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                        uiState.showColdStartCard -> PersonalizeCard(
                            onConnect = onNavigateToSettings,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                        heroCards.isEmpty() -> Unit // minimized, nothing to page
                        else -> {
                            val pageCount = heroCards.size
                            val pagerState = androidx.compose.foundation.pager.rememberPagerState(
                                pageCount = { pageCount },
                            )
                            LaunchedEffect(pagerState) {
                                snapshotFlow { cardMoves }.drop(1).collect { pagerState.scrollToPage(0) }
                            }
                            Column {
                                androidx.compose.foundation.pager.HorizontalPager(
                                    state = pagerState,
                                    contentPadding = PaddingValues(horizontal = 16.dp),
                                    pageSpacing = 10.dp,
                                ) { page ->
                                    val card = heroCards.getOrNull(page)
                                    if (card == HeroCard.Discover && hero == null) {
                                        DailyDiscoverBuildingCard()
                                    } else if (card == HeroCard.Discover && hero != null) {
                                        DiscoverHeroCard(
                                            label = stringResource(R.string.home_updated_daily),
                                            title = hero.title,
                                            subtitle = if (hero.offline) {
                                                stringResource(R.string.home_daily_discover_offline)
                                            } else {
                                                hero.subtitle
                                            },
                                            artUrl = hero.artUrl,
                                            onPlay = viewModel::playHero,
                                            onOpen = { onNavigateToPlaylist(hero.playlistId) },
                                            onCreateMix = { onNavigateToMixBuilder(null) },
                                            onLongPress = { heroActionSheet = true },
                                        )
                                    } else if (card is HeroCard.Mix) {
                                        val m = card.mix
                                        DiscoverHeroCard(
                                            label = stringResource(R.string.home_your_mix),
                                            title = m.title,
                                            subtitle = when (m.buildState) {
                                                MixBuildState.BUILDING -> stringResource(R.string.home_mix_building)
                                                MixBuildState.EMPTY -> stringResource(R.string.home_mix_empty)
                                                else -> pluralStringResource(
                                                    R.plurals.home_tracks_count,
                                                    m.trackCount,
                                                    m.trackCount,
                                                )
                                            },
                                            artUrl = m.artUrl,
                                            onPlay = { viewModel.playMix(m.id) },
                                            onOpen = { openMix(m.id) },
                                            onLongPress = { actionSheetMixId = m.id },
                                        )
                                    }
                                }
                                if (pageCount > 1) {
                                    Spacer(Modifier.height(8.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.Center,
                                    ) {
                                        repeat(pageCount) { i ->
                                            val active = pagerState.currentPage == i
                                            Box(
                                                modifier = Modifier
                                                    .padding(horizontal = 3.dp)
                                                    .size(6.dp)
                                                    .clip(CircleShape)
                                                    .background(
                                                        if (active) {
                                                            MaterialTheme.colorScheme.primary
                                                        } else {
                                                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                                                        },
                                                    ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                HomeSection.YOUR_PLAYLISTS ->
                    if (uiState.yourPlaylists.isNotEmpty() || uiState.likedCard != null) {
                        item(key = "section_your_playlists") {
                            CardRail(title = stringResource(R.string.home_section_your_playlists)) {
                                uiState.likedCard?.let { liked ->
                                    item(key = "liked_card") {
                                        LikedHomeCard(
                                            trackCount = liked.trackCount,
                                            onClick = {
                                                viewModel.requestLibraryLikedFocus()
                                                onNavigateToLibrary()
                                            },
                                        )
                                    }
                                }
                                items(uiState.yourPlaylists.railCut(HOME_RAIL_LIMIT), key = { it.id }) { p ->
                                    MixRailCard(
                                        title = p.title, artUrl = p.artUrl, source = p.source, sourceId = p.sourceId,
                                        onClick = { onNavigateToPlaylist(p.id) },
                                        onLongPress = { pinnedSheetPlaylistId = p.id },
                                    )
                                }
                            }
                        }
                    }
                HomeSection.NEW_RELEASES -> if (uiState.newReleases.isNotEmpty()) {
                    item(key = "section_new_releases") {
                        DiscoveryAlbumRow(
                            title = stringResource(R.string.home_section_new_releases),
                            albums = uiState.newReleases,
                            onOpen = onNavigateToAlbum,
                            topSpacing = if (chipsLead) 2.dp else 16.dp,
                        )
                    }
                }
                HomeSection.QOBUZ_PLAYLISTS -> if (uiState.playlists.isNotEmpty()) {
                    item(key = "section_qobuz_playlists") {
                        DiscoveryPlaylistRow(
                            title = stringResource(R.string.home_section_qobuz_playlists),
                            playlists = uiState.playlists,
                            onOpen = onNavigateToAlbum,
                            onSeeAll = { onSeeAllPlaylists(uiState.selectedGenre) },
                            topSpacing = if (chipsLead) 2.dp else 16.dp,
                        )
                    }
                }
                HomeSection.TOP_ALBUMS -> if (uiState.topAlbums.isNotEmpty()) {
                    item(key = "section_top_albums") {
                        // The same cover rail as New Releases (owner, 2026-10-22): the ranked
                        // list showed no covers.
                        DiscoveryAlbumRow(
                            title = stringResource(R.string.home_section_top_albums),
                            albums = uiState.topAlbums,
                            onOpen = onNavigateToAlbum,
                            topSpacing = if (chipsLead) 2.dp else 16.dp,
                        )
                    }
                }
                HomeSection.MADE_FOR_YOU -> if (uiState.madeForYou.isNotEmpty()) {
                    item(key = "section_made_for_you") {
                        CardRail(
                            title = stringResource(R.string.home_section_made_for_you),
                            actionText = stringResource(R.string.home_see_all),
                            onActionClick = { onSeeAllMixes(MixRail.MADE_FOR_YOU) },
                        ) {
                            items(uiState.madeForYou.railCut(HOME_RAIL_LIMIT), key = { it.id }) { m ->
                                MixRailCard(
                                    title = m.title, artUrl = m.artUrl, source = m.source, sourceId = m.sourceId,
                                    buildState = m.buildState, onClick = { openMix(m.id) },
                                    onLongPress = { actionSheetMixId = m.id },
                                    favorite = m.pinnedToHomeAt != null,
                                )
                            }
                        }
                    }
                }
                HomeSection.RADIOS -> if (uiState.radios.isNotEmpty()) {
                    item(key = "section_radios") {
                        CardRail(
                            title = stringResource(R.string.home_section_radios),
                            actionText = stringResource(R.string.home_see_all),
                            onActionClick = { onSeeAllMixes(MixRail.RADIOS) },
                        ) {
                            items(uiState.radios.railCut(HOME_RAIL_LIMIT), key = { it.id }) { m ->
                                MixRailCard(
                                    title = m.title, artUrl = m.artUrl, source = m.source, sourceId = m.sourceId,
                                    buildState = m.buildState, onClick = { openMix(m.id) },
                                    onLongPress = { actionSheetMixId = m.id },
                                    favorite = m.pinnedToHomeAt != null,
                                )
                            }
                        }
                    }
                }
                HomeSection.MOOD_DECADES -> if (uiState.moodDecades.isNotEmpty()) {
                    item(key = "section_mood_decades") {
                        CardRail(
                            title = stringResource(R.string.home_section_mood_decades),
                            actionText = stringResource(R.string.home_see_all),
                            onActionClick = { onSeeAllMixes(MixRail.MOOD_DECADES) },
                        ) {
                            items(uiState.moodDecades.railCut(HOME_RAIL_LIMIT), key = { it.id }) { m ->
                                MixRailCard(
                                    title = m.title, artUrl = m.artUrl, source = m.source, sourceId = m.sourceId,
                                    buildState = m.buildState, onClick = { openMix(m.id) },
                                    onLongPress = { actionSheetMixId = m.id },
                                    favorite = m.pinnedToHomeAt != null,
                                )
                            }
                        }
                    }
                }
                HomeSection.COMMUNITY -> item(key = "section_community") { communitySection() }
                HomeSection.YOUR_LISTENING -> item(key = "section_your_listening") { yourListeningSection() }
                HomeSection.YOUR_RECORD -> item(key = "section_your_record") { yourRecordSection() }
                HomeSection.RECORD_MIXES -> item(key = "section_record_mixes") { recordMixesSection() }
                HomeSection.NEW_FROM_ARTISTS -> if (shelves.newFromArtists.isNotEmpty()) {
                    item(key = "section_new_from_artists") {
                        // YouTube Music releases: they open on the album page, and carry no FLAC mark (Qobuz's rows do)
                        DiscoveryAlbumRow(
                            title = stringResource(R.string.home_new_from_artists),
                            albums = shelves.newFromArtists,
                            onOpen = onNavigateToAlbum,
                            lossless = false,
                            onMore = { album ->
                                shelfAlbumSheet = album
                                shelvesViewModel.warmAlbum(album)
                            },
                        )
                    }
                }
                HomeSection.BECAUSE_YOU_LIKE -> if (shelves.becauseYouLike.isNotEmpty()) {
                    item(key = "section_because_you_like") {
                        // Streamed songs, mostly ones you don't have: a tap plays the row from that song
                        com.stash.feature.home.shelves.BecauseYouLikeRows(
                            rows = shelves.becauseYouLike,
                            onPlay = shelvesViewModel::playRow,
                            onMore = { song -> shelfSongSheet = song },
                        )
                    }
                }
            }
            if (communityInvite != null && section == inviteUnder) item(key = "section_community_invite") { communityInvite() }
        }

        // ── Edit Home: the Home layout page, from the end of the feed ──
        item(key = "edit_home") {
            EditHomeButton(onClick = onOpenHomeLayout, modifier = Modifier.fillMaxWidth().padding(top = 28.dp, bottom = 8.dp))
        }
    }

    // ── Shelf sheets (long-press a Because you like or New from your artists card) ──
    ShelfSongSheet(song = shelfSongSheet, viewModel = shelvesViewModel, onDismiss = { shelfSongSheet = null })
    ShelfAlbumSheet(
        album = shelfAlbumSheet,
        onPlay = { shelvesViewModel.playAlbum(it) },
        onShuffle = { shelvesViewModel.playAlbum(it, shuffle = true) },
        onPlayNext = shelvesViewModel::playAlbumNext,
        onAddToQueue = shelvesViewModel::addAlbumToQueue,
        onOpenAlbum = onNavigateToAlbum,
        onGoToArtist = { album -> shelvesViewModel.openArtist(album) { id, name -> onNavigateToArtist(id, name) } },
        onDismiss = { shelfAlbumSheet = null },
    )

    // ── Streaming privacy disclosure (first-use only) ────────────────────
    if (showStreamingDisclosure) {
        com.stash.feature.home.streaming.StreamingDisclosureDialog(
            onDismiss = { showStreamingDisclosure = false },
        )
    }

    // ── Streaming-mode picker sheet (chip → bottom sheet) ──────────────
    // Opens from the top-bar chip. The picker writes through the same
    // applyStreamingMode path as Settings; here we also run the
    // first-time disclosure handshake (HomeViewModel.onStreamingToggle).
    // Sheet auto-dismisses on tile selection so a flip is exactly two
    // taps: chip → tile.
    if (showStreamingSheet) {
        StreamingModeSheet(
            streamingEnabled = streamingEnabled,
            onSelect = { requested ->
                viewModel.onStreamingToggle(requested)
                showStreamingSheet = false
            },
            onDismiss = { showStreamingSheet = false },
            sheetState = streamingSheetState,
        )
    }

    // ── Stash-mix action sheet (long-press a "Your mixes" card) ──────────
    // Moved from LibraryMixesSection (Library keeps its own copy until Task 8).
    // Gating mirrors Library: Refresh for every Stash mix, Edit/Delete for
    // custom mixes only, Open always. "Your mixes" == the STASH_MIX rail, so
    // membership there stands in for the type == STASH_MIX check.
    actionSheetMixId?.let { id ->
        // Guard render only — a stale id (mix vanished from every rail after a
        // delete/refresh re-emit) simply renders nothing; the next long-press
        // overwrites it. No state write during composition.
        val mix = (uiState.madeForYou + uiState.radios + uiState.moodDecades + uiState.yourMixes)
            .firstOrNull { it.id == id }
        if (mix != null) {
            val sheetState = rememberModalBottomSheetState()
            val isStashMix = uiState.yourMixes.any { it.id == id }
            val isCustom = id in uiState.customMixPlaylistIds
            StashModalBottomSheet(
                tvScrolls = true,
                onDismissRequest = { actionSheetMixId = null },
                sheetState = sheetState,
                containerColor = MaterialTheme.colorScheme.surface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        text = mix.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                // Favorite = the Home pin: leads its rail, never rotated out. Stash's
                // own mixes live in the hero pager, which has no pin order.
                if (!isStashMix) {
                    val favorite = mix.pinnedToHomeAt != null
                    MixActionRow(
                        icon = if (favorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                        label = stringResource(if (favorite) R.string.home_action_remove_favorite else R.string.home_action_favorite),
                        onClick = {
                            viewModel.setFavorite(id, !favorite)
                            actionSheetMixId = null
                        },
                    )
                }
                if (isStashMix) {
                    MixActionRow(
                        icon = Icons.Default.Refresh,
                        label = stringResource(R.string.home_action_refresh_mix),
                        onClick = {
                            viewModel.refreshMix(id)
                            actionSheetMixId = null
                        },
                    )
                }
                if (isStashMix && heroCards.size > 1) {
                    MixActionRow(
                        icon = Icons.Default.SwapVert,
                        label = stringResource(R.string.home_reorder_cards),
                        onClick = {
                            actionSheetMixId = null
                            reorderCards = true
                        },
                    )
                }
                if (isCustom) {
                    MixActionRow(
                        icon = Icons.Default.Edit,
                        label = stringResource(R.string.home_action_edit_mix),
                        onClick = {
                            viewModel.editRecipeId(id) { recipeId -> onNavigateToMixBuilder(recipeId) }
                            actionSheetMixId = null
                        },
                    )
                    MixActionRow(
                        icon = Icons.Default.Delete,
                        label = stringResource(R.string.home_action_delete_mix),
                        tint = MaterialTheme.colorScheme.error,
                        onClick = {
                            mixToDelete = mix
                            actionSheetMixId = null
                        },
                    )
                }
                MixActionRow(
                    icon = Icons.Filled.RemoveCircleOutline,
                    label = stringResource(R.string.home_action_hide_from_home),
                    onClick = {
                        viewModel.hideFromHome(id)
                        actionSheetMixId = null
                    },
                )
                MixActionRow(
                    icon = Icons.Default.PlayArrow,
                    label = stringResource(R.string.home_action_open),
                    onClick = {
                        openMix(id)
                        actionSheetMixId = null
                    },
                )
                MixActionRow(
                    icon = Icons.Default.Share,
                    label = stringResource(R.string.home_action_share_mix),
                    onClick = {
                        onShareMix(id)
                        actionSheetMixId = null
                    },
                )
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    mixToDelete?.let { mix ->
        DeleteMixDialog(
            name = mix.title,
            onDelete = {
                viewModel.deleteCustomMix(mix.id)
                mixToDelete = null
            },
            onDismiss = { mixToDelete = null },
        )
    }

    // ── Pinned-playlist action sheet (long-press a "Your playlists" card) ──
    pinnedSheetPlaylistId?.let { id ->
        // Guard render only — a stale id (playlist unpinned/deleted after a
        // re-emit) renders nothing; the next long-press overwrites it.
        val pinned = uiState.yourPlaylists.firstOrNull { it.id == id }
        if (pinned != null) {
            val sheetState = rememberModalBottomSheetState()
            StashModalBottomSheet(
                tvScrolls = true,
                onDismissRequest = { pinnedSheetPlaylistId = null },
                sheetState = sheetState,
                containerColor = MaterialTheme.colorScheme.surface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        text = pinned.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                MixActionRow(
                    icon = Icons.AutoMirrored.Filled.ArrowForward,
                    label = stringResource(R.string.home_action_open),
                    onClick = {
                        pinnedSheetPlaylistId = null
                        onNavigateToPlaylist(id)
                    },
                )
                MixActionRow(
                    icon = Icons.Default.PlayArrow,
                    label = stringResource(R.string.home_action_play_all),
                    onClick = {
                        pinnedSheetPlaylistId = null
                        viewModel.playMix(id)
                    },
                )
                MixActionRow(
                    icon = Icons.Filled.RemoveCircleOutline,
                    label = stringResource(R.string.home_action_remove_from_home),
                    onClick = {
                        pinnedSheetPlaylistId = null
                        viewModel.setPinnedToHome(id, pinned = false)
                    },
                )
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    // ── Reorder cards (from the hero's or a mix's action sheet) ──────────
    if (reorderCards) {
        ReorderCardsSheet(
            cards = heroCards,
            discoverTitle = uiState.hero?.title ?: stringResource(R.string.home_discover_title),
            onReorder = { keys ->
                viewModel.setCardOrder(keys)
                cardMoves++
            },
            onDismiss = { reorderCards = false },
        )
    }

    // ── Daily Discover hero action sheet (long-press the hero page) ──────
    if (heroActionSheet) {
        val hero = uiState.hero
        if (hero != null) {
            val sheetState = rememberModalBottomSheetState()
            StashModalBottomSheet(
                tvScrolls = true,
                onDismissRequest = { heroActionSheet = false },
                sheetState = sheetState,
                containerColor = MaterialTheme.colorScheme.surface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        text = hero.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                MixActionRow(
                    icon = Icons.Default.Refresh,
                    label = stringResource(R.string.home_action_refresh),
                    onClick = {
                        viewModel.refreshMix(hero.playlistId)
                        heroActionSheet = false
                    },
                )
                if (heroCards.size > 1) {
                    MixActionRow(
                        icon = Icons.Default.SwapVert,
                        label = stringResource(R.string.home_reorder_cards),
                        onClick = {
                            heroActionSheet = false
                            reorderCards = true
                        },
                    )
                }
                MixActionRow(
                    icon = Icons.Default.VisibilityOff,
                    label = stringResource(R.string.home_action_minimize),
                    onClick = {
                        viewModel.setHeroMinimized(true)
                        heroActionSheet = false
                    },
                )
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

// ── Mix action-sheet row ──────────────────────────────────────────────────

/** The question before "Delete mix": only the mix goes, never its songs ([HomeViewModel.deleteCustomMix]). */
@Composable
internal fun DeleteMixDialog(name: String, onDelete: () -> Unit, onDismiss: () -> Unit) {
    // Never "on all your devices": a mix is made on this phone and doesn't mirror with the others.
    DeleteMadePlaylistDialog(name, everywhere = false, onDelete, onDismiss, text = stringResource(R.string.home_delete_mix_text))
}

/** A single action row inside the Stash-mix action sheet, and the Stash Bot playlists' one ([OpusRail]). */
@Composable
internal fun MixActionRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    tint: Color = MaterialTheme.colorScheme.onSurface,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = tint,
        )
    }
}

// ── Lossless connect banner ──────────────────────────────────────────────

/**
 * "Try lossless audio" Home banner. Shows when the user has
 * lossless turned off (explicit save, since v0.9.8 fresh installs
 * default to ON) and hasn't dismissed. Tapping routes to Settings,
 * where the Audio Quality card hosts the toggle.
 */
@Composable
private fun LosslessConnectBanner(
    onSetUp: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.tertiary
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = accent.copy(alpha = 0.10f),
        shape = RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .tvInnerButtons()
                .tvFocusRing(RoundedCornerShape(12.dp))
                .clickable(onClick = onSetUp)
                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_lossless_banner_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.home_lossless_banner_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = stringResource(R.string.home_lossless_banner_action),
                style = MaterialTheme.typography.labelSmall,
                color = accent,
            )
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.home_cd_dismiss_lossless_banner),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/**
 * "No lossless right now" banner. Same visual grammar as
 * [LosslessConnectBanner] but on the error accent: this one isn't an
 * upsell, it's a repair — the user asked for lossless and isn't getting
 * it, and one tap starts fixing that.
 *
 * The copy deliberately does NOT say anything broke. The state that fires
 * this banner is usually the day-one one — lossless on by default, nothing
 * ever connected — which is the same state Settings › Audio reports as
 * "No lossless source configured".
 *
 * The two surfaces agree on the states that matter, but they are NOT the same
 * predicate, deliberately: Home keys on `LosslessAvailability.anyUserOwned`
 * (a connected Qobuz account) so a failing Stash Tidal relay cannot hide the
 * "connect your own account" offer — that outage is what the banner is for.
 * Settings keys on `qbdlxExpired` (!anySourceConfigured: a Qobuz account || a
 * Tidal server), which counts Stash's Tidal relay. So they diverge on exactly one
 * case: a user with nothing but Stash's Tidal relay still gets this banner, and
 * should — Home asks "is there anything of yours to connect?", Settings asks
 * "is what you configured still a path?".
 */
@Composable
private fun LosslessOfflineBanner(
    onConnect: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.error
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = accent.copy(alpha = 0.10f),
        shape = RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .tvInnerButtons()
                .tvFocusRing(RoundedCornerShape(12.dp))
                .clickable(onClick = onConnect)
                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_lossless_offline_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.home_lossless_offline_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = stringResource(R.string.home_lossless_offline_action),
                style = MaterialTheme.typography.labelSmall,
                color = accent,
            )
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.home_cd_dismiss_lossless_offline_banner),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

// ── Supporter pill ───────────────────────────────────────────────────────

private data class Supporter(
    val name: String,
    val amount: String,
    val message: String,
)

// v0.9.13: report-an-issue link shown as a wrench icon next to the
// wordmark on Home. Tap → GitHub new-issue form so users can file
// bugs without leaving the project. Edit when the repo URL changes.

// v0.9.38+: Discord invite shown as a chat-bubble icon (blurple-tinted)
// to the left of the wrench. Tap → opens the invite in the default
// browser. Edit when the invite rotates.
private const val STASH_DISCORD_URL = "https://discord.gg/vcbjEby5PC"

// Translation project on Weblate. Tap → Weblate project page.
private const val STASH_WEBSITE_URL = "https://weblate.paraliyzed.net/projects/stash-music-app/"

// Form to request translator access on Weblate.
private const val STASH_TRANSLATE_ACCESS_FORM_URL =
    "https://docs.google.com/forms/d/e/1FAIpQLSexDpqAvK82QlYYpC8J0ukwVXkzOQSjC8V10SPVbj1ug0ojow/viewform"

private val LEGACY_SUPPORTERS = listOf(
    Supporter(
        name = "Cedric",
        amount = "$10",
        message = "Just downloaded Stash to replace Spotify. This is amazing bro. Thanks for your work.",
    ),
    Supporter(
        name = "Slowcab",
        amount = "$5",
        message = "Amazing work! Keep sticking it to the man!",
    ),
    Supporter(
        name = "RucaNebas",
        amount = "$5",
        message = "Awesome application! I hope continuous improvement and support",
    ),
)

/**
 * Tape speed: 31 dp/s at first, 15 % quicker (owner, 2026-10-22), then 10 % quicker again
 * (owner, 2026-11-02: "+10 %" meant speed, not size; about 39.2 dp/s).
 */
private val TickerSpeedPerSec = 31.dp * 1.15f * 1.1f

/**
 * Tip-jar ticker — dublab-style community marquee.
 *
 * One slim strip, ALL supporters flowing through it as a continuous
 * horizontal scroll (name · amount, then their message, ✦-separated) —
 * grassroots radio-station energy instead of a rotating card. Tap
 * anywhere opens ko-fi; goal/progress tracking lives there.
 */
@Composable
private fun SupporterTicker(
    supporters: List<Supporter>,
    remoteAnnouncements: List<com.stash.core.data.tipjar.TickerAnnouncement>?,
    remoteEvery: Int?,
    modifier: Modifier = Modifier,
) {
    if (supporters.isEmpty()) return
    val uriHandler = LocalUriHandler.current
    val extendedColors = StashTheme.extendedColors

    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    // The station's lines wear the song's mood colour (owner, 2026-12-14): the theme's primary, the
    // song's text ink already held at 4.5:1 on the theme's surfaces, which changes once per album. Not
    // the crossfading chrome ink: the tape is one styled string and would be rebuilt every frame of
    // the fade. Nothing playing, Album colours on Neutral (both give the brand palette) or a cover
    // with no colour (a near-white grey there, louder than today): the muted colour, as before.
    val accent = LocalThemeAccent.current
    val announcementInk = if (accent.followsSong && accent.palette.kind == PaletteKind.COVER) {
        MaterialTheme.colorScheme.primary
    } else {
        dim
    }

    // Supporters woven with station announcements (mission line, a nudge
    // to buy music from artists) so the wire carries variety, not just gratitude.
    // Separator: a dimmed interpunct — no color pop, so the
    // strip stays quiet inside the app's palette.
    // Announcements come from the tip jar Worker (changed without an update); the built-in lines
    // are the fallback while it has sent none (old Worker, nothing fetched yet).
    val builtIn = listOf(
        stringResource(R.string.home_ticker_announcement_1),
        stringResource(R.string.home_ticker_announcement_2),
    )
    val line = remember(supporters, ink, dim, announcementInk, builtIn, remoteAnnouncements, remoteEvery) {
        val lines = resolveTickerLines(
            remote = remoteAnnouncements,
            remoteEvery = remoteEvery,
            builtIn = builtIn,
            today = java.time.LocalDate.now().toString(),
        )
        val segments = buildTickerSegments(
            shoutouts = supporters.map { TickerSegment.Shoutout(it.name, it.amount, it.message) },
            announcements = lines.texts,
            every = lines.every,
        )
        buildAnnotatedString {
            segments.forEach { seg ->
                when (seg) {
                    is TickerSegment.Shoutout -> {
                        withStyle(SpanStyle(color = ink, fontWeight = FontWeight.SemiBold)) {
                            append("${seg.name} · ${seg.amount}")
                        }
                        if (seg.message.isNotBlank()) {
                            withStyle(SpanStyle(color = dim, fontStyle = FontStyle.Italic)) {
                                append("  “${seg.message}”")
                            }
                        }
                    }
                    is TickerSegment.Announcement -> {
                        // Station voice: regular weight (names are bold, quotes
                        // italic), in the song's mood colour (see announcementInk).
                        withStyle(SpanStyle(color = announcementInk)) {
                            append(seg.text)
                        }
                    }
                }
                // Entry separator: the app's own interpunct, dimmed — no
                // color pop, just a quiet beat of air between voices.
                withStyle(SpanStyle(color = dim.copy(alpha = 0.5f))) { append("    ·    ") }
            }
        }
    }

    // Wall-clock marquee: offset is a pure function of elapsed-since-epoch
    // (see marqueeOffsetPx), so the tape RESUMES mid-flow after the item
    // leaves and re-enters composition. basicMarquee restarted from zero on
    // every return to the top of Home — which is why announcements deep in
    // the tape were never seen. rememberSaveable pins the epoch across
    // lazy-item disposal.
    val epochMs = rememberSaveable { System.currentTimeMillis() }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // Runs only while Home is in front: under the open player the tape holds still, and being
    // wall-clock it picks up mid-flow when the player closes. With motion still (Remove
    // animations, or Battery Saver) it holds too: the endless tape is a frame every refresh.
    val tapeActive = com.stash.core.ui.components.rememberPageActive() &&
        !com.stash.core.ui.ambient.rememberLoopsStill()
    LaunchedEffect(tapeActive) {
        if (!tapeActive) return@LaunchedEffect
        while (true) {
            // A step on a frame, then the loop sleeps until just before the next one is due
            // (TAPE_STEP_WAIT_MS): about 30 steps a second, not one every frame.
            withFrameMillis { nowMs = System.currentTimeMillis() }
            kotlinx.coroutines.delay(TAPE_STEP_WAIT_MS)
        }
    }
    val velocityPxPerSec = with(LocalDensity.current) { TickerSpeedPerSec.toPx() }
    var tapeWidthPx by remember { mutableIntStateOf(0) }

    // Full-bleed strip: no card, no border, no leading icon — every pixel
    // of width belongs to the tape.
    Surface(
        modifier = modifier.clickable { runCatching { uriHandler.openUri("https://ko-fi.com/rawnald") } },
        // AMOLED: the glass tint would keep the strip's pixels lit — let the
        // pure-black ground show through instead.
        color = if (com.stash.core.ui.theme.LocalIsAmoledTheme.current) {
            Color.Transparent
        } else {
            extendedColors.glassBackground
        },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp)
                .clipToBounds(),
        ) {
            Row(
                modifier = Modifier
                    .wrapContentWidth(align = Alignment.Start, unbounded = true)
                    .graphicsLayer {
                        translationX = -marqueeOffsetPx(nowMs - epochMs, velocityPxPerSec, tapeWidthPx)
                    },
            ) {
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.onSizeChanged { tapeWidthPx = it.width },
                )
                // Second copy of the tape for a seamless wrap.
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

// \u2500\u2500 Qobuz discovery rows \u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500

/**
 * Horizontal carousel of albums (New Releases, Top Albums, New from your artists). Tap opens the
 * album page; with [onMore], a long press opens the album's sheet (New from your artists). Its covers
 * are [HomeRailCardSize], the same as the mix rails around it (internal for HomeAlbumRowsSizeTest,
 * which checks that).
 */
@Composable
internal fun DiscoveryAlbumRow(
    title: String,
    albums: List<AlbumSummary>,
    onOpen: (AlbumSummary) -> Unit,
    topSpacing: androidx.compose.ui.unit.Dp = 16.dp,
    /** Qobuz's catalog rows are lossless; YouTube Music's releases ("New from your artists") are not marked. */
    lossless: Boolean = true,
    /** A card's long press; null (Qobuz's rows) leaves a tap only. */
    onMore: ((AlbumSummary) -> Unit)? = null,
) {
    Column {
        Spacer(Modifier.height(topSpacing))
        SectionHeader(title = title)
        LazyRow(
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(albums) { album ->
                AlbumSquareCard(
                    title = album.title,
                    artist = album.artist,
                    thumbnailUrl = album.thumbnailUrl,
                    year = album.year,
                    isLossless = lossless,
                    size = HomeRailCardSize,
                    onLongClickLabel = onMore?.let { stringResource(R.string.home_card_more, album.title) },
                    onLongClick = onMore?.let { more -> { more(album) } },
                    onClick = { onOpen(album) },
                )
            }
        }
    }
}

/**
 * Horizontal carousel of Qobuz community playlists. Each card carries the
 * curator as its subtitle and opens via a QOBUZ_PLAYLIST [AlbumSummary] so the
 * existing album-detail screen renders + plays it. Its covers are [HomeRailCardSize], like the
 * album rows (internal for HomeAlbumRowsSizeTest, which checks that).
 */
@Composable
internal fun DiscoveryPlaylistRow(
    title: String,
    playlists: List<PlaylistSummary>,
    onOpen: (AlbumSummary) -> Unit,
    onSeeAll: () -> Unit,
    topSpacing: androidx.compose.ui.unit.Dp = 16.dp,
) {
    Column {
        Spacer(Modifier.height(topSpacing))
        // "Search" (owner, 2026-10-22): the browse it opens leads with a catalog-wide search field.
        SectionHeader(
            title = title,
            actionText = stringResource(R.string.home_action_search),
            onActionClick = onSeeAll,
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(playlists) { playlist ->
                AlbumSquareCard(
                    title = playlist.title,
                    // Curator is always the regional Qobuz account ("Qobuz France")
                    // — redundant on every card, so show the track count instead.
                    artist = pluralStringResource(
                        R.plurals.home_tracks_count,
                        playlist.trackCount,
                        playlist.trackCount,
                    ),
                    thumbnailUrl = playlist.thumbnailUrl,
                    year = null,
                    isLossless = true,
                    size = HomeRailCardSize,
                    onClick = { onOpen(playlist.toAlbumNav()) },
                )
            }
        }
    }
}

