@file:OptIn(androidx.compose.animation.ExperimentalSharedTransitionApi::class)

package com.stash.feature.nowplaying

import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.Key
import androidx.compose.animation.AnimatedContent
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import com.stash.core.data.backcover.BackCoverAlbum
import com.stash.core.data.prefs.NowPlayingAction
import com.stash.core.ui.components.StashAlertDialog
import com.stash.core.ui.components.buttons.Button
import com.stash.core.ui.components.buttons.OutlinedButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.tvChipRing
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.feature.nowplaying.ui.CompactCover
import com.stash.feature.nowplaying.ui.LyricsMenuButton
import com.stash.feature.nowplaying.ui.LyricsModeHeader
import com.stash.feature.nowplaying.ui.LyricsPane
import com.stash.feature.nowplaying.ui.lyricsMenuItemsFor
import com.stash.feature.nowplaying.ui.npIsLight
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddReaction
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.automirrored.filled.Logout
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.common.primaryArtist
import com.stash.core.media.SleepTimerController
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.CircularProgressIndicator
import com.stash.core.ui.components.buttons.IconButton
import androidx.compose.material3.MaterialTheme
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.isTv
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.stash.core.model.RepeatMode
import com.stash.core.model.isFlac
import com.stash.core.model.isScannedSong
import com.stash.core.model.keepsFileWhenBlocked
import com.stash.core.model.shownAlbum
import com.stash.core.model.shownArt
import com.stash.core.model.shownArtist
import com.stash.core.model.shownTitle
import com.stash.core.model.toPageQuery
import com.stash.core.ui.components.MusicPageLinks
import com.stash.core.ui.components.SaveToPlaylistSheet
import com.stash.core.ui.components.SheetOptionRow
import com.stash.core.ui.theme.LocalIsAmoledTheme
import com.stash.feature.nowplaying.ui.AmbientBackground
import com.stash.feature.nowplaying.ui.GlowingProgressBar
import com.stash.feature.nowplaying.ui.LiveLyricsBar
import com.stash.feature.nowplaying.ui.WithAlbumChrome
import com.stash.core.ui.ambient.LocalAlbumChrome
import com.stash.core.ui.caratulas.CaratulasTransitionBox
import com.stash.feature.nowplaying.ui.npInk
import com.stash.feature.nowplaying.ui.QueueBottomSheet
import com.stash.feature.nowplaying.ui.LoadedBackCover
import com.stash.feature.nowplaying.ui.SwipeableArt
import com.stash.feature.nowplaying.ui.rememberLoadedBackCover
import com.stash.feature.nowplaying.ui.hasNextInQueue
import com.stash.feature.nowplaying.ui.hasPreviousInQueue
import com.stash.feature.nowplaying.sheet.HeroArt
import com.stash.feature.nowplaying.sheet.PlayerSheetMath
import com.stash.feature.nowplaying.sheet.PlayerSheetState
import com.stash.feature.nowplaying.sheet.PlayerSheetAnchor
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.border
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.toSize

/**
 * Full-screen Now Playing screen with premium visual design.
 *
 * Displays album art with ambient background, playback controls, progress bar,
 * and track information. The album colours are the app-wide ones (LocalAlbumChrome), the same
 * the mini player wears.
 * The ambient ground + inks follow the app theme: near-black with drifting
 * art-derived orbs in dark, the same orbs as a pastel wash over lavender
 * paper in light.
 *
 * Hosted by the player sheet ([sheet]): laid out once at the full screen size, revealed by the
 * sheet's card as it grows from the mini player. Everything here that the sheet's progress moves
 * (the ambient's fade, the controls' fade and rise, the big cover handing over to the travelling
 * one) reads it in a graphicsLayer, so a drag never recomposes this screen.
 *
 * @param onDismiss Callback invoked when the user taps the dismiss (down arrow) button.
 * @param onFixMatch "Find a better match" in the wrong-match dialog, once the song is flagged:
 *   the host opens Failed Matches on that song id with its finder searching.
 * @param viewModel The [NowPlayingViewModel] provided by Hilt (the activity's: the mini player's).
 * @param sheet The player sheet hosting this screen; null draws it as a plain full screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NowPlayingScreen(
    onDismiss: () -> Unit,
    onNavigateToArtist: (id: String, name: String, avatarUrl: String?, focusAlbum: String?) -> Unit,
    onFixMatch: (trackId: Long) -> Unit,
    viewModel: NowPlayingViewModel = hiltViewModel(),
    sheet: PlayerSheetState? = null,
    caratulas: CaratulasTransitionViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    // The cover hand-over (rama `transiciones`): the global transition over its own fixed
    // two-second duration, firing on every track change — manual or automatic, playing or
    // paused — while the master switch allows it. Nothing of the crossfade reaches here, and
    // no second switch exists to fork one surface away from another: the mini player, the
    // square art and the fullscreen art all follow this one runtime.
    val caratulasRuntime by caratulas.state.collectAsStateWithLifecycle()
    val track = uiState.currentTrack
    // The album's back, once its image is in hand: a tap on the art turns the cover over to it, and
    // a swipe there turns through the pages inside.
    val coverArt by viewModel.coverArt.collectAsStateWithLifecycle()
    val backCoverKey by viewModel.backCoverKey.collectAsStateWithLifecycle()
    val backCover = rememberLoadedBackCover(coverArt?.back)
    val insidePages = coverArt?.inside.orEmpty()
    // Settings > Appearance > Cycle album art: the front turns slowly through the back and the
    // pages inside while Now Playing is up, until the art is turned over by hand.
    val cycleAlbumArt by viewModel.cycleAlbumArt.collectAsStateWithLifecycle()
    var cycleIndex by remember(backCoverKey) { mutableStateOf(0) }
    var cycleSnap by remember { mutableStateOf(0) }
    var backUp by remember { mutableStateOf(false) }
    // The page the back face opens on: the back, or the page the cycle was showing while a tap turns
    // that page over to the front cover.
    var packageStart by remember(backCoverKey) { mutableStateOf(0) }
    val pageInView by com.stash.feature.nowplaying.ui.rememberPageInView(cycleIndex, backCoverKey, cycleSnap)
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    val npInSight = lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
        (sheet == null || sheet.settledAnchor == com.stash.feature.nowplaying.sheet.PlayerSheetAnchor.FULL)
    // A page (or the front) pinched off the art, held up over the whole screen: put back by a new
    // album, or a new song when there is no album to go by.
    val pageZoom = com.stash.feature.nowplaying.ui.rememberPageZoom(track?.let { BackCoverAlbum.of(it)?.key ?: it.id })
    // Full art (the top row's toggle): the art across the width and down behind the controls, the
    // album's pages taking turns as the song plays. It grows out of the square art, so where the
    // square sits is kept (window coordinates).
    val fullArtPref by viewModel.fullArt.collectAsStateWithLifecycle()
    val fullArtZoom by viewModel.fullArtZoom.collectAsStateWithLifecycle()
    val fullArtPan by viewModel.fullArtPan.collectAsStateWithLifecycle()
    val fullArtBlend by viewModel.fullArtBlend.collectAsStateWithLifecycle()
    val titleAlign by viewModel.titleAlign.collectAsStateWithLifecycle()
    val titleButton by viewModel.titleButton.collectAsStateWithLifecycle()
    // The text block's numbers (production values; a debug build's tuner overrides them live) and
    // its one alignment: title, artist and quality lines all follow it. Up next stays centred, as
    // View lyrics does.
    val spacing = com.stash.feature.nowplaying.ui.LocalNpSpacing.current
    val alignStart = spacing.align.alignStart(settingStart = titleAlign == com.stash.core.data.prefs.NpTitleAlign.START)
    val fullArt = com.stash.feature.nowplaying.ui.rememberFullArtState()
    var artBounds by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    // Read as thresholds, so the grow's frames don't recompose the screen.
    val fullArtDark by remember { androidx.compose.runtime.derivedStateOf { fullArt.grow.value > 0.5f } }
    val fullArtCovers by remember { androidx.compose.runtime.derivedStateOf { fullArt.grow.value >= 1f } }
    // Full art draws the art and its credit from the moment it leaves the square, whose own art is hidden then.
    val fullArtDraws by remember { androidx.compose.runtime.derivedStateOf { fullArt.grow.value > 0f && fullArt.ready } }
    // Full art's box as the text block sees it, for a block placed under the art or at the bottom
    // while the art is out (NpSpacing.fullArtText). Read during layout only, and only then.
    var npRoot by remember { mutableStateOf<androidx.compose.ui.layout.LayoutCoordinates?>(null) }
    val fullArtTextAnchor = remember(fullArt) {
        com.stash.feature.nowplaying.ui.FullArtTextAnchor(
            root = { npRoot },
            zoom = { fullArtZoom },
            grow = { fullArt.grow.value },
        )
    }
    // Now Playing settled at the top of the sheet (not mid-drag, not under the queue).
    val npAtTop by remember(sheet) {
        androidx.compose.runtime.derivedStateOf {
            sheet == null || (sheet.settledAnchor == com.stash.feature.nowplaying.sheet.PlayerSheetAnchor.FULL && sheet.progress >= 1f)
        }
    }
    // Page index's Discogs page when its image comes from Discogs (0 is the back), for the credit.
    val discogsCredit: (Int) -> String? = remember(coverArt) {
        { index ->
            val art = coverArt
            art?.discogsPage?.takeIf { if (index == 0) art.backFromDiscogs else art.insideFromDiscogs }
        }
    }
    // The square art's: none while full art draws the art and its credit. The square is only see-through then, and its
    // credit hangs below it, where nothing of full art's takes the touches: a tap there opened Discogs unseen.
    val squareCredit: (Int) -> String? = remember(discogsCredit) { { index -> if (fullArtDraws) null else discogsCredit(index) } }
    val backFace: (@Composable (Modifier) -> Unit)? = remember(backCover, insidePages, pageZoom, discogsCredit, packageStart) {
        backCover?.let { loaded ->
            { faceModifier: Modifier ->
                com.stash.feature.nowplaying.ui.AlbumPackage(
                    pageCount = 1 + insidePages.size,
                    modifier = faceModifier,
                    credit = squareCredit,
                    initialPage = packageStart,
                ) { index ->
                    if (index == 0) {
                        AlbumBackSection(loaded, pageZoom, discogsCredit(0))
                    } else {
                        InsidePageSection(
                            url = insidePages[index - 1],
                            description = stringResource(R.string.np_inside_page_desc, index, insidePages.size),
                            zoom = pageZoom,
                            discogsPage = discogsCredit(index),
                        )
                    }
                }
            }
        }
    }
    val resolvingArtist by viewModel.resolvingArtist.collectAsStateWithLifecycle()
    val isDownloadingCurrent by viewModel.isDownloadingCurrent.collectAsStateWithLifecycle()
    val exportingLyricsTrackId by viewModel.exportingLyricsTrackId.collectAsStateWithLifecycle()
    val radioLabel by viewModel.radioSeedLabel.collectAsStateWithLifecycle()
    val radioTapTuning by viewModel.radioTuning.collectAsStateWithLifecycle()
    // A radio button's station started at once ("Start radio right away") tunes the same way, wherever it was pressed.
    val radioStarting by viewModel.radioStarting.collectAsStateWithLifecycle()
    val radioTuning = radioTapTuning || radioStarting
    val radioStartsAtOnce by viewModel.radioStartsAtOnce.collectAsStateWithLifecycle()
    // One-shot lock pulse: fires on the tuning→active transition. Also pulses
    // when the screen re-opens with a station already live — reads as "station
    // is active", not a bug. Keys on real state changes, not recomposition.
    var radioLock by remember { mutableStateOf(false) }
    LaunchedEffect(radioTuning, radioLabel) {
        if (!radioTuning && radioLabel != null) {
            radioLock = true
            kotlinx.coroutines.delay(com.stash.feature.nowplaying.ui.LOCK_HOLD_MS)
            radioLock = false
        }
    }
    // Now Playing's own prefs, all from one DataStore: wait for the three together, so a Classic
    // user never sees a frame of Soft glow and a customised row never shows a frame of the
    // default pins. Subscribing to all three before returning keeps the waits from chaining a
    // frame each.
    val ambientAnimationEnabledPref = viewModel.ambientAnimationEnabled.collectAsStateWithLifecycle().value
    val ambientStylePref = viewModel.ambientStyle.collectAsStateWithLifecycle().value
    val pinsPref = viewModel.pinnedActions.collectAsStateWithLifecycle().value
    if (ambientAnimationEnabledPref == null || ambientStylePref == null || pinsPref == null) return
    val ambientAnimationEnabled: Boolean = ambientAnimationEnabledPref
    val ambientStyle: com.stash.core.data.prefs.AmbientStyle = ambientStylePref
    val pins: Set<NowPlayingAction> = pinsPref
    var showQueue by remember { mutableStateOf(false) }
    var showSaveSheet by remember { mutableStateOf(false) }
    var showOptionsSheet by remember { mutableStateOf(false) }
    // The options act on the playing song, so a song change while the sheet is open closes it:
    // otherwise Download / Remove download would land on the next song, not the one it was opened for.
    LaunchedEffect(track?.id) { showOptionsSheet = false }
    // ⋮ › Find a better match, for the same reason: its versions are the playing song's.
    var showBetterMatch by remember { mutableStateOf(false) }
    LaunchedEffect(track?.id) { showBetterMatch = false }
    val betterMatch: BetterMatchViewModel = hiltViewModel()
    var showSleepTimerSheet by remember { mutableStateOf(false) }
    // Signal path (hi-res output): opened by tapping the quality line.
    var showSignalPath by remember { mutableStateOf(false) }
    var showTidalApp by remember { mutableStateOf(false) }
    val signalPathViewModel: com.stash.feature.nowplaying.ui.SignalPathViewModel = hiltViewModel()
    val signalVerdict by signalPathViewModel.verdict.collectAsStateWithLifecycle()
    var showCustomTimerDialog by remember { mutableStateOf(false) }
    val sleepTimerState by viewModel.sleepTimerState.collectAsStateWithLifecycle()
    val sleepTimerSheetState = rememberModalBottomSheetState()
    val optionsSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val playbackSpeed by viewModel.playbackSpeed.collectAsStateWithLifecycle()
    val eqOn by viewModel.eqOn.collectAsStateWithLifecycle()
    var showSpeedSheet by remember { mutableStateOf(false) }
    var showCustomSpeedDialog by remember { mutableStateOf(false) }
    // Tuning shares the speed sheet: both are "how this sounds right now".
    val tuningViewModel: NowPlayingTuningViewModel = hiltViewModel()
    val tuningHz by tuningViewModel.referenceHz.collectAsStateWithLifecycle()
    val songTuningLine by tuningViewModel.songLine.collectAsStateWithLifecycle()
    val canMeasureTuning by tuningViewModel.canMeasure.collectAsStateWithLifecycle()
    val measuringTuning by tuningViewModel.measuring.collectAsStateWithLifecycle()
    val outputTuningLine by tuningViewModel.outputLine.collectAsStateWithLifecycle()
    var showCustomTuningDialog by remember { mutableStateOf(false) }
    // Fully open: with Tuning's lines about the song, half height cuts the sheet off.
    val speedSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // The queue row (if any) whose Save-to-Playlist picker is open.
    var queueSaveTrack by remember { mutableStateOf<com.stash.core.model.Track?>(null) }
    val shareTrack by viewModel.shareTrack.collectAsStateWithLifecycle()
    // The session this phone is in, private or public (Listen Together and Sessions until 2026-12-26).
    val together: com.stash.feature.nowplaying.listen.ListenTogetherViewModel = hiltViewModel()
    val togetherState by together.state.collectAsStateWithLifecycle()
    val room = togetherState as? ListenTogetherState.InRoom
    // Both Google Cast and DLNA speakers use the same picker.
    val castViewModel: com.stash.feature.nowplaying.cast.CastViewModel = hiltViewModel()
    val castConnection by castViewModel.connection.collectAsStateWithLifecycle()
    // Where the music plays: this phone, a speaker or a linked browser (Remote v2 §6).
    val playOn by castViewModel.playOn.collectAsStateWithLifecycle()
    val inTidalApp by castViewModel.inTidalApp.collectAsStateWithLifecycle()
    val phoneOnlyIds by castViewModel.phoneOnly.collectAsStateWithLifecycle()
    // The receiver decodes (a speaker or a browser): speed is no longer the phone's.
    val casting = castConnection is com.stash.core.media.cast.CastConnection.Connected || playOn.onBrowser
    var showCastSheet by remember { mutableStateOf(false) }
    // Streaming quality (#716): Settings' streaming switches in a sheet, offered while songs stream.
    val qualityViewModel: StreamingQualityViewModel = hiltViewModel()
    val streams by qualityViewModel.streams.collectAsStateWithLifecycle()
    var showQualitySheet by remember { mutableStateOf(false) }
    val qualitySheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // A listener follows the room: no skip or seek; their play/pause is their own (spec §5).
    val isListener = room != null && !room.isHost
    // Where Next / Previous can go, for the art's swipe and its TalkBack actions: the queue's ends,
    // wrapped by repeat-all. In a room the host's skips go to the room, which decides (its Up next,
    // its radio, a restart), so both stay on there; a listener has no art gestures at all.
    val repeatAll = uiState.repeatMode == RepeatMode.ALL
    val canSwipeNext = room != null || hasNextInQueue(uiState.queueSongsBefore + uiState.queue.size + uiState.queueSongsAfter, uiState.queueSongsBefore + uiState.currentIndex, repeatAll)
    val canSwipePrevious = room != null || hasPreviousInQueue(uiState.queueSongsBefore + uiState.queue.size + uiState.queueSongsAfter, uiState.queueSongsBefore + uiState.currentIndex, repeatAll)
    // Haptics at the moments that matter: you're in (start or join), and you became host.
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    // On screen right now (read when an event lands, not in composition): parked under the mini
    // player, Now Playing gives no haptics and starts no navigation.
    val onScreen: () -> Boolean = { sheet == null || sheet.targetAnchor != PlayerSheetAnchor.MINI || sheet.progress > 0f }
    var wasInRoom by remember { mutableStateOf(room != null) }
    LaunchedEffect(room != null) {
        if (room != null && !wasInRoom && onScreen()) haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm)
        wasInRoom = room != null
    }
    LaunchedEffect(Unit) {
        together.events.collect { e ->
            val me = (together.state.value as? ListenTogetherState.InRoom)?.myId
            if (e.kind == com.stash.core.media.listen.SessionEvent.Kind.HOSTING && e.memberId == me && onScreen()) {
                haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.Confirm)
            }
        }
    }
    // "This song is wrong" dialog — shown when the flag icon is tapped.
    // Decouples the Flag button (which is just "there's a problem") from
    // the action (find a replacement / delete / delete + block).
    var showWrongMatchDialog by remember { mutableStateOf(false) }
    // A delete picked in the "What's wrong" dialog, awaiting confirmation: false = delete,
    // true = delete and block; null = none.
    var pendingWrongMatchDelete by remember { mutableStateOf<Boolean?>(null) }

    // Scroll state is intentionally not keyed by track — on tall screens
    // content doesn't overflow so scroll stays at 0; on narrow screens the
    // user's scroll position aligns with controls and we want it preserved
    // across track changes.

    // The ViewModel's userMessages are toasted once, app-wide, by PlayerMessagesToaster (this
    // screen and the mini player share the ViewModel: two collectors toasted each message twice).
    val toastContext = LocalContext.current

    // Tap-to-artist: the VM resolves the artist name → browseId off the main
    // thread and emits a one-shot nav target; forward it to the host.
    // A lookup that lands after the player closed (or started closing) is dropped: the page
    // under the mini player must not change by itself.
    LaunchedEffect(Unit) {
        viewModel.artistNavEvents.collect { t ->
            if (sheet == null || sheet.targetAnchor != PlayerSheetAnchor.MINI) {
                onNavigateToArtist(t.artistId, t.name, t.avatarUrl, t.focusAlbum)
            }
        }
    }

    // "Find a better match": once the flag is saved, straight to the fix. Not dropped when the
    // player has started closing, unlike a lookup above: the listener asked for this page, and the
    // flag lands in milliseconds.
    LaunchedEffect(Unit) {
        viewModel.matchFixEvents.collect { trackId -> onFixMatch(trackId) }
    }

    // ⋮ › Find a better match's outcomes. A version that plays closes the sheet and offers Undo on the app's
    // snackbar (over the player); a refusal is a toast, since the sheet, still open, is its own window above it.
    val appSnackbar = com.stash.core.ui.components.LocalAppSnackbar.current
    LaunchedEffect(betterMatch, appSnackbar) {
        val res = toastContext.resources
        fun toast(id: Int) = android.widget.Toast.makeText(toastContext, res.getString(id), android.widget.Toast.LENGTH_SHORT).show()
        betterMatch.events.collect { event ->
            when (event) {
                is BetterMatchEvent.Swapped -> {
                    showBetterMatch = false
                    val message = res.getString(
                        if (event.isSong) R.string.better_match_now_song else R.string.better_match_now_video,
                        com.stash.core.ui.util.formatDuration(event.positionMs),
                    )
                    if (appSnackbar != null) {
                        appSnackbar.show(message, res.getString(R.string.better_match_undo)) { betterMatch.undo() }
                    } else {
                        android.widget.Toast.makeText(toastContext, message, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                BetterMatchEvent.Undone -> appSnackbar?.show(res.getString(R.string.better_match_undone))
                    ?: toast(R.string.better_match_undone)
                BetterMatchEvent.UndoFailed -> toast(R.string.better_match_undo_failed)
                BetterMatchEvent.Restored -> {
                    showBetterMatch = false
                    appSnackbar?.show(res.getString(R.string.better_match_restored))
                        ?: toast(R.string.better_match_restored)
                }
                BetterMatchEvent.RestoreFailed -> toast(R.string.better_match_restore_failed)
                BetterMatchEvent.PreviewFailed -> toast(R.string.better_match_preview_failed)
                is BetterMatchEvent.NotSwapped -> toast(
                    when (event.result) {
                        com.stash.core.media.OtherVersionResult.Offline -> R.string.better_match_offline
                        com.stash.core.media.OtherVersionResult.CellularRefused -> R.string.better_match_cellular
                        else -> R.string.better_match_failed
                    },
                )
            }
        }
    }

    // TalkBack: when the player settles open, focus moves to its Dismiss button, so the reader
    // starts at the top of the player rather than wherever it was on the page behind.
    val dismissFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    val tvPlayFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    val lyricsTv = isTv()
    if (sheet != null) {
        val a11yContext = LocalContext.current
        LaunchedEffect(sheet) {
            androidx.compose.runtime.snapshotFlow { sheet.settledAnchor }.collect { anchor ->
                val am = a11yContext.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE)
                    as? android.view.accessibility.AccessibilityManager
                if (anchor == PlayerSheetAnchor.FULL) {
                    val tvRemote = a11yContext.isTv()
                    val talkBack = am?.isTouchExplorationEnabled == true
                    if (tvRemote || talkBack) {
                        androidx.compose.runtime.withFrameNanos { }
                        if (sheet.targetAnchor == PlayerSheetAnchor.FULL) {
                            // Guest sessions have no standard transport row.
                            val playingFocused = !talkBack && runCatching { tvPlayFocus.requestFocus(androidx.compose.ui.focus.FocusDirection.Enter) }.getOrDefault(false)
                            if (!playingFocused) runCatching { dismissFocus.requestFocus() }
                        }
                    }
                }
            }
        }
    }

    // Share sheet (fork issue ParaliyzedEvo/Stash#40) — VM-driven with the
    // FULL DB track: the player-state Track is a slim media-session
    // reconstruction whose spotifyUri/youtubeId are null, which is why the
    // link rows never appeared when this read uiState.currentTrack.
    // Shown only for a share asked for here: the ViewModel is shared with the mini player's queue
    // sheet, which shows its own.
    var shareRequested by remember { mutableStateOf(false) }
    if (shareRequested) {
        shareTrack?.let { full ->
            com.stash.core.ui.components.ShareTrackSheet(
                track = full,
                onDismiss = {
                    shareRequested = false
                    viewModel.onShareDismissed()
                },
            )
        }
    }

    // Queue bottom sheet
    if (showQueue) WithAlbumChrome { chrome ->
        QueueBottomSheet(
            queue = uiState.queue,
            currentIndex = uiState.currentIndex,
            songsBefore = uiState.queueSongsBefore,
            songsAfter = uiState.queueSongsAfter,
            orderPosition = uiState.queuePosition,
            accentColor = chrome.ink,
            source = uiState.source,
            isShuffleEnabled = uiState.shuffleEnabled,
            onDismiss = { showQueue = false },
            onTrackClick = { index ->
                viewModel.onSkipToQueueIndex(index)
                showQueue = false
            },
            onRemoveTrack = viewModel::onRemoveFromQueue,
            onMoveTrack = viewModel::onMoveInQueue,
            onPlayNext = viewModel::queuePlayNext,
            onStartRadio = viewModel::startRadioForTrack,
            onSaveToPlaylist = { queueSaveTrack = it },
            // Only when a sheet is coming: a request that never answers must not stay armed.
            onShare = { t -> shareRequested = viewModel.onShareTrack(t) },
            onToggleDownload = viewModel::toggleDownload,
            onRestoreTrack = viewModel::onRestoreToQueue,
            // A browser plays the queue (Remote v2 §6): its name in the header, songs only here dimmed.
            playingOn = playOn.browser?.name,
            phoneOnly = if (playOn.onBrowser) remember(phoneOnlyIds) { { track: com.stash.core.model.Track -> track.id in phoneOnlyIds } } else null,
            onPlayOnPhone = { index ->
                castViewModel.playHereThen { viewModel.onSkipToQueueIndex(index) }
                showQueue = false
            },
        )
    }

    // Save-to-playlist sheet for a queue row's ⋮ (separate from the current-
    // track save sheet so both can target their own track).
    queueSaveTrack?.let { t ->
        SaveToPlaylistSheet(
            playlists = uiState.userPlaylists,
            onSaveToPlaylist = { playlistId ->
                viewModel.saveTrackToPlaylist(t, playlistId)
                queueSaveTrack = null
            },
            onCreatePlaylist = { name ->
                viewModel.createPlaylistAndAddTrack(name, t)
                queueSaveTrack = null
            },
            onDismiss = { queueSaveTrack = null },
        )
    }

    // Lyrics mode — the lyrics take the art's place on the ambient (direction A). Opened by
    // tapping the LiveLyricsBar or the Lyrics action; Dismiss, back or the cover close it.
    val lyricsMode by viewModel.lyricsMode.collectAsStateWithLifecycle()
    // Collected unconditionally (not just while lyrics are up): the bar
    // needs the state, and this subscription is what arms the ViewModel's
    // WhileSubscribed fetch trigger from screen-open onward.
    val lyricsState by viewModel.lyricsViewState.collectAsStateWithLifecycle()
    // Positions tick every 250ms while playing. Both are kept as State objects and handed down
    // as lambdas, read only inside the progress bar and the lyrics, so a tick recomposes those
    // and not this whole screen (the position used to be a uiState field, which re-ran the root,
    // the art and the stack four times a second).
    val lyricsPosition = viewModel.currentPositionMs.collectAsStateWithLifecycle()
    val playerPosition = viewModel.positionMs.collectAsStateWithLifecycle()
    val liveLyricsEnabled by viewModel.liveLyricsBarEnabled.collectAsStateWithLifecycle()
    // The live line over the cover (ui/CoverLyricsLine): timed lyrics with live lyrics on. Kept while it closes.
    val coverLyrics = remember(lyricsState, liveLyricsEnabled) {
        com.stash.feature.nowplaying.ui.liveBarModeFor(lyricsState, liveLyricsEnabled) as? com.stash.feature.nowplaying.ui.LiveBarMode.Live
    }
    val lastCoverLyrics = remember { mutableStateOf<com.stash.feature.nowplaying.ui.LiveBarMode.Live?>(null) }.also { if (coverLyrics != null) it.value = coverLyrics }.value
    val lyricsSyncOffsetMs by viewModel.lyricsSyncOffsetMs.collectAsStateWithLifecycle()
    val lyricsOutputOffset by viewModel.lyricsOutputOffset.collectAsStateWithLifecycle()
    val appleLyricsEnabled by viewModel.appleLyricsEnabled.collectAsStateWithLifecycle()
    val upgradingLyricsTrackId by viewModel.upgradingLyricsTrackId.collectAsStateWithLifecycle()
    val reading = lyricsMode && track != null
    // The translation under the lyrics, while they are open and "Translate lyrics" is on.
    val lyricsTranslator: LyricsTranslationViewModel = hiltViewModel()
    val canTranslate by lyricsTranslator.available.collectAsStateWithLifecycle()
    val translateLyrics by lyricsTranslator.on.collectAsStateWithLifecycle()
    val translation by lyricsTranslator.translation.collectAsStateWithLifecycle()
    LaunchedEffect(lyricsState, reading) { lyricsTranslator.show(lyricsState.takeIf { reading }) { lyricsPosition.value } }
    if (sheet != null) {
        // Back while reading leaves lyrics first; the sheet's own handler then collapses the player.
        val currentReading by androidx.compose.runtime.rememberUpdatedState(reading)
        androidx.compose.runtime.DisposableEffect(sheet, viewModel) {
            val unregister = sheet.registerBackConsumer {
                if (currentReading) {
                    viewModel.onDismissLyrics()
                    true
                } else {
                    false
                }
            }
            onDispose { unregister() }
        }
    } else {
        androidx.activity.compose.BackHandler(enabled = reading) { viewModel.onDismissLyrics() }
    }
    // Sessions: the room is a panel on this screen (the pull-up room). Where it is and which of its sheets is up;
    // Back lowers a raised room first, so this comes after the lyrics' Back above.
    val sessionUi = com.stash.feature.nowplaying.session.rememberSessionUiState()
    com.stash.feature.nowplaying.session.SessionUiEffects(sessionUi, room = room, sheet = sheet)

    // What the sheet's progress moves, all read in layers: the controls fade in over the last
    // quarter while rising 24dp; the big cover shows only at FULL (the travelling cover carries it
    // in between) and reports where it sits.
    val controlsMove: GraphicsLayerScope.() -> Unit = {
        if (sheet != null) {
            val p = sheet.progress
            alpha = PlayerSheetMath.controlsAlpha(p)
            translationY = PlayerSheetMath.controlsRiseDp(p) * density
        }
    }
    val controlsLayer = if (sheet == null) Modifier else Modifier.graphicsLayer(controlsMove)
    val screenDensity = LocalDensity.current.density
    fun heroLayer(isCurrentMode: Boolean, cornerDp: Float): Modifier = if (sheet == null) Modifier else Modifier
        .onGloballyPositioned { coords ->
            // Only the view on screen reports (the other may be leaving through the crossfade).
            if (isCurrentMode && coords.isAttached) {
                sheet.heroArt = HeroArt(
                    rect = Rect(coords.positionInRoot(), coords.size.toSize()),
                    cornerPx = cornerDp * screenDensity,
                )
                sheet.heroMeasuredFor = sheet.screenSize
            }
        }
        .graphicsLayer { alpha = PlayerSheetMath.heroArtAlpha(sheet.progress) }

    // The album colours come from LocalAlbumChrome (the app-wide palette the mini player wears
    // too), not from the art this screen loads; both covers share one decode (rememberNpArtRequest).
    val artModel: Any? = track?.shownArt
    // Full art's pages: the front (the square art's own decode), then the back and the pages
    // inside as far as they're known.
    val frontRequest = com.stash.feature.nowplaying.ui.rememberNpArtRequest(artModel)
    // The covers either side, fetched ahead: a skip then shows its cover at once.
    run {
        val q = uiState.queue
        val i = uiState.currentIndex
        val wrap = uiState.repeatMode == RepeatMode.ALL
        val nextTrack = q.getOrNull(i + 1) ?: q.firstOrNull()?.takeIf { wrap && q.size > 1 && i == q.lastIndex }
        val previousTrack = q.getOrNull(i - 1) ?: q.lastOrNull()?.takeIf { wrap && q.size > 1 && i == 0 }
        com.stash.feature.nowplaying.ui.PrefetchNeighbourArt(
            previous = previousTrack?.shownArt,
            next = nextTrack?.shownArt,
        )
    }
    val npContext = androidx.compose.ui.platform.LocalContext.current
    val npResources = androidx.compose.ui.platform.LocalResources.current
    val fullArtPages = remember(artModel, frontRequest, coverArt, npResources) {
        if (artModel == null) {
            emptyList()
        } else {
            buildList {
                add(com.stash.feature.nowplaying.ui.FullArtPage("front:$artModel", frontRequest, npResources.getString(R.string.np_cd_album_art)))
                val art = coverArt
                art?.back?.let { url ->
                    add(
                        com.stash.feature.nowplaying.ui.FullArtPage(
                            "back:$url", com.stash.feature.nowplaying.ui.backCoverRequest(npContext, url), npResources.getString(R.string.np_cd_back_cover),
                            art.discogsPage?.takeIf { art.backFromDiscogs },
                        ),
                    )
                }
                art?.inside?.forEachIndexed { i, url ->
                    add(
                        com.stash.feature.nowplaying.ui.FullArtPage(
                            "inside:$url", com.stash.feature.nowplaying.ui.backCoverRequest(npContext, url),
                            npResources.getString(R.string.np_inside_page_desc, i + 1, art.inside.size),
                            art.discogsPage?.takeIf { art.insideFromDiscogs },
                        ),
                    )
                }
            }
        }
    }
    val fullArtOn = fullArtPref == true && fullArtPages.isNotEmpty()
    // The square art's pages and full art's line up (front, back, inside) when the back is known.
    val pagesLineUp = coverArt?.back != null
    // The holder only (no colour read here): each reader takes its colour where it draws, so the
    // 800 ms crossfade on a song change never recomposes the whole screen.
    val chrome = LocalAlbumChrome.current

    // -- Actions: where each shows (pinned row or ⋮ menu) and what it does. Everything the top
    // row reads is remembered on what it depends on, so the 250ms position tick that recomposes
    // this screen leaves the row alone. --
    val postToCommunity = com.stash.core.ui.components.LocalPostToCommunity.current
    val isDownloaded = track?.isDownloaded == true
    // Cast ("Play on") shows (pinned or as a ⋮ row) exactly where its button does: a phone with Play
    // Services or a linked browser, outside a session (they exclude each other, cast spec §3).
    val castSupported = castConnection != com.stash.core.media.cast.CastConnection.Unavailable
    val hasBrowser = playOn.hasBrowser || playOn.onBrowser
    val onBrowser = playOn.onBrowser
    val isScannedSong = track?.isScannedSong == true
    val isCloudSong = track?.source == com.stash.core.model.MusicSource.CLOUD
    val isSoundCloudSong = track?.soundCloudId != null || track?.source == com.stash.core.model.MusicSource.SOUNDCLOUD
    val isPreview = track?.soundCloudPreview == true && !isDownloaded
    // View Album / View Artist: the app's one page opener (the player steps aside as the page opens), only for a song
    // with an album / an artist to open.
    val musicPages = com.stash.core.ui.components.LocalMusicPages.current
    val pageQuery = remember(track) { track?.toPageQuery() }
    val hasAlbumPage = musicPages != null && pageQuery != null && MusicPageLinks.showAlbum(pageQuery, looksUp = musicPages.looksUp)
    val hasArtistPage = musicPages != null && pageQuery != null && MusicPageLinks.showArtist(pageQuery)
    // Starting a public session, and joining one by its code, are the app's own (GoLiveHost).
    val goLive = com.stash.feature.nowplaying.session.LocalGoLive.current
    // The heart, beside the title and in the lyrics header. In a public session a save is also told to the room
    // ("9 saved this") and kept for the recap; taking it back tells nobody.
    val sessionSaved = if (room?.session != null) com.stash.feature.nowplaying.session.rememberSessionSaved() else null
    val canSave = track != null && !track.isScannedSong && track.stashLikedAt == null
    val onLikeTap: () -> Unit = remember(viewModel, sessionSaved, canSave) {
        {
            if (canSave) sessionSaved?.invoke()
            viewModel.onLikeTap()
        }
    }
    val actionCtx = remember(room != null, casting, postToCommunity != null, isDownloaded, castSupported, hasBrowser, onBrowser, isScannedSong, isCloudSong, isSoundCloudSong, isPreview, streams, hasAlbumPage, hasArtistPage) {
        ActionContext(
            inRoom = room != null,
            casting = casting,
            communityAvailable = postToCommunity != null,
            isDownloaded = isDownloaded,
            castSupported = castSupported,
            hasBrowser = hasBrowser,
            onBrowser = onBrowser,
            isScannedSong = isScannedSong,
            isCloudSong = isCloudSong,
            isSoundCloudSong = isSoundCloudSong,
            isPreview = isPreview,
            streams = streams,
            hasAlbum = hasAlbumPage,
            hasArtist = hasArtistPage,
        )
    }
    val castConnectingTo = playOn.startingOn
    val castingTo = playOn.playingOn
    // The ⋮ row's words: where the music plays (or how a browser session stands), else "Play on".
    val castLabel = com.stash.feature.nowplaying.cast.playOnLine(playOn)
        ?: androidx.compose.ui.res.stringResource(R.string.play_on_title)
    val tuningMark = tuningMark(tuningHz)
    // Start a session's words while one is on its way.
    val connecting = togetherState as? ListenTogetherState.Connecting
    val sessionLabel = androidx.compose.ui.res.stringResource(
        when {
            goLive?.busy == true || (connecting?.hosting == true && connecting.station != null) -> R.string.go_live_going
            connecting?.hosting == true -> R.string.session_starting
            connecting != null -> R.string.session_connecting
            else -> R.string.session_start
        },
    )
    val viewArtistLabel = androidx.compose.ui.res.stringResource(R.string.np_action_view_artist)
    val visualState = remember(radioLabel != null, radioTuning, reading, playbackSpeed, tuningHz, tuningMark, isDownloaded, castConnectingTo, castingTo, castLabel, sessionLabel, viewArtistLabel, eqOn) {
        ActionVisualState(
            eqOn = eqOn,
            sessionLabel = sessionLabel,
            radioActive = radioLabel != null,
            radioTuning = radioTuning,
            lyricsOpen = reading,
            speed = playbackSpeed,
            tuningHz = tuningHz,
            tuningMark = tuningMark,
            isDownloaded = isDownloaded,
            castConnectingTo = castConnectingTo,
            castingTo = castingTo,
            castLabel = castLabel,
            viewArtistLabel = viewArtistLabel,
        )
    }
    // The row's width: the window less Now Playing's 24dp margins. Pins that don't fit at 44dp
    // go to the ⋮ menu for now (narrow phones, large display sizes); see fitTopRow.
    val rowWidthDp = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp - 48f
    val hasArt = artModel != null
    val rowFit = remember(pins, actionCtx, rowWidthDp, hasArt) {
        fitTopRow(topRowActions(pins, actionCtx), rowWidthDp, extraSlots = if (hasArt) 1 else 0)
    }
    // The Sound sheet (the equalizer): the app hosts it over Now Playing.
    val openSound = com.stash.core.ui.components.LocalOpenSound.current
    val onAction: (NowPlayingAction) -> Unit = remember(radioTuning, radioLabel, togetherState, track, postToCommunity, goLive, musicPages, pageQuery, openSound) {
        { action ->
            when (action) {
                // The speaker sheet the Cast button opens: pick a speaker, or control / disconnect.
                NowPlayingAction.CAST -> showCastSheet = true
                // Start a station seeded from this song, or stop the running one; taps while tuning wait.
                NowPlayingAction.RADIO -> when {
                    radioTuning -> Unit
                    radioLabel != null -> viewModel.stopRadio()
                    else -> viewModel.openRadioSheet()
                }
                NowPlayingAction.LYRICS -> viewModel.onToggleLyrics()
                NowPlayingAction.QUEUE -> showQueue = true
                // Private, public or someone else's code; nothing while one is on its way. In a session its own top bar
                // takes this row's place.
                NowPlayingAction.LISTEN_TOGETHER ->
                    if (togetherState is ListenTogetherState.Idle && goLive?.busy != true) sessionUi.start = true
                NowPlayingAction.SAVE_TO_PLAYLIST -> showSaveSheet = true
                NowPlayingAction.SHARE -> shareRequested = viewModel.onShareCurrent()
                NowPlayingAction.POST_TO_COMMUNITY ->
                    track?.let { t -> postToCommunity?.invoke(com.stash.core.model.community.PostTarget.Song(t)) }
                // The album's or the artist's page, as every song menu opens it (online, else the library's own).
                NowPlayingAction.VIEW_ALBUM -> pageQuery?.let { musicPages?.viewAlbum(it) }
                NowPlayingAction.VIEW_ARTIST -> pageQuery?.let { musicPages?.viewArtist(it) }
                NowPlayingAction.PLAYBACK_SPEED -> showSpeedSheet = true
                NowPlayingAction.SOUND -> openSound?.invoke() ?: Unit
                NowPlayingAction.STREAM_QUALITY -> showQualitySheet = true
                // The ⋮ menu's labelled "Download" / "Remove download" row.
                NowPlayingAction.DOWNLOAD -> viewModel.toggleDownloadForCurrentTrack()
                NowPlayingAction.FLAG_WRONG_MATCH -> showWrongMatchDialog = true
            }
        }
    }
    // A tap on the top row. A pinned Download on a downloaded track never deletes: it only says
    // so, and "Remove download" stays a labelled row in the ⋮ menu (isInertPinnedTap).
    val onPinnedAction: (NowPlayingAction) -> Unit = remember(onAction, actionCtx) {
        { action ->
            if (isInertPinnedTap(action, actionCtx)) {
                android.widget.Toast.makeText(toastContext, toastContext.getString(R.string.np_action_downloaded), android.widget.Toast.LENGTH_SHORT).show()
            } else {
                onAction(action)
            }
        }
    }

    // Save to playlist bottom sheet
    if (showSaveSheet && track != null) {
        SaveToPlaylistSheet(
            playlists = uiState.userPlaylists,
            onSaveToPlaylist = { playlistId ->
                viewModel.saveTrackToPlaylist(track, playlistId)
            },
            onCreatePlaylist = { name ->
                viewModel.createPlaylistAndAddTrack(name, track)
            },
            onDismiss = { showSaveSheet = false },
        )
    }

    if (sessionUi.start && room == null) {
        com.stash.feature.nowplaying.session.StartSessionSheet(
            state = togetherState,
            name = together.name,
            onNameChange = together::onNameChange,
            goLive = goLive,
            // The sheet stays, showing progress, until the room opens; then the invite takes its place (SessionUiEffects).
            onStart = { sessionUi.inviteOnStart = true; together.start() },
            onDismiss = { sessionUi.start = false },
        )
    }

    if (showSpeedSheet) {
        SpeedSheet(
            currentSpeed = playbackSpeed,
            onSelect = { viewModel.onSetPlaybackSpeed(it); showSpeedSheet = false },
            onCustom = { showSpeedSheet = false; showCustomSpeedDialog = true },
            onDismiss = { showSpeedSheet = false },
            sheetState = speedSheetState,
            tuningHz = tuningHz.takeIf { tuningViewModel.available },
            onTuningSelect = { tuningViewModel.set(it); showSpeedSheet = false },
            onTuningCustom = { showSpeedSheet = false; showCustomTuningDialog = true },
            songTuningLine = songTuningLine,
            onMeasureAgain = (tuningViewModel::measureAgain).takeIf { canMeasureTuning },
            measuringTuning = measuringTuning,
            outputTuningLine = outputTuningLine,
        )
    }

    if (showCustomTuningDialog) {
        CustomTuningDialog(
            initial = tuningHz,
            onConfirm = { tuningViewModel.set(it); showCustomTuningDialog = false },
            onDismiss = { showCustomTuningDialog = false },
        )
    }

    if (showQualitySheet) {
        val quality by qualityViewModel.state.collectAsStateWithLifecycle()
        // Read eagerly since Now Playing opened, so this is all but never null by the time it's tapped.
        quality?.let { q ->
            StreamingQualitySheet(
                state = q,
                onLosslessChange = qualityViewModel::onLosslessChanged,
                onSaveDataChange = qualityViewModel::onSaveDataChanged,
                onPreferTidalAacChange = qualityViewModel::onPreferTidalAacChanged,
                onDismiss = { showQualitySheet = false },
                sheetState = qualitySheetState,
            )
        }
    }

    if (showCustomSpeedDialog) {
        CustomSpeedDialog(
            initial = playbackSpeed,
            onConfirm = { viewModel.onSetPlaybackSpeed(it); showCustomSpeedDialog = false },
            onDismiss = { showCustomSpeedDialog = false },
        )
    }

    // Cast speaker sheet — opened by the cast icon in the top bar.
    if (showCastSheet) {
        com.stash.feature.nowplaying.cast.CastSheet(
            viewModel = castViewModel,
            onDismiss = { showCastSheet = false },
        )
    }

    if (showTidalApp) {
        com.stash.feature.nowplaying.cast.TidalAppSheet(
            onStop = {
                castViewModel.stopUsingTidalApp()
                showTidalApp = false
            },
            onDismiss = { showTidalApp = false },
        )
    }

    if (showSignalPath) {
        // A cloud song names its account: with two Google Drives, that's which one it plays from.
        val cloudSource by androidx.compose.runtime.produceState<String?>(null, track?.id, track?.cloudUri) {
            value = track?.let { signalPathViewModel.cloudSource(it) }
        }
        com.stash.feature.nowplaying.ui.SignalPathSheet(
            onDismiss = { showSignalPath = false },
            onOpenSettings = null,
            service = cloudSource ?: com.stash.core.media.streaming.StreamService.displayName(track?.streamOrigin),
            viewModel = signalPathViewModel,
            // Bluetooth's sample rate is set in Android's Developer options; the sheet offers this only while they're on.
            onOpenDeveloperOptions = { com.stash.feature.nowplaying.ui.openDeveloperOptions(toastContext) },
        )
    }

    // ⋮ › Find a better match: the playing song's other versions (it closes itself once a version plays).
    if (showBetterMatch) WithAlbumChrome { sheetChrome ->
        com.stash.feature.nowplaying.ui.BetterMatchSheet(
            viewModel = betterMatch,
            accent = sheetChrome.ink,
            onDismiss = { showBetterMatch = false },
        )
    }

    // Sleep timer bottom sheet — opened by the icon next to the track title.
    if (showSleepTimerSheet) {
        SleepTimerSheet(
            currentState = sleepTimerState,
            onSelectMinutes = { minutes ->
                viewModel.onSleepTimerMinutes(minutes)
                showSleepTimerSheet = false
            },
            onSelectEndOfTrack = {
                viewModel.onSleepTimerEndOfTrack()
                showSleepTimerSheet = false
            },
            onSelectCustom = {
                showSleepTimerSheet = false
                showCustomTimerDialog = true
            },
            onCancel = {
                viewModel.onSleepTimerCancel()
                showSleepTimerSheet = false
            },
            onDismiss = { showSleepTimerSheet = false },
            sheetState = sleepTimerSheetState,
        )
    }

    // Custom sleep-timer minutes dialog — opened from the sheet's "Custom" row.
    if (showCustomTimerDialog) {
        CustomSleepTimerDialog(
            onConfirm = { minutes ->
                viewModel.onSleepTimerMinutes(minutes)
                showCustomTimerDialog = false
            },
            onDismiss = { showCustomTimerDialog = false },
        )
    }

    // "This song is wrong" — 3-option dialog triggered by the flag icon.
    // Separated from the icon's direct action so the same entry point
    // covers three very different outcomes: mark for replacement, delete
    // the file, delete + permanently block.
    val pendingBlock = pendingWrongMatchDelete
    if (pendingBlock != null && track != null) {
        StashAlertDialog(
            onDismissRequest = { pendingWrongMatchDelete = null },
            title = {
                androidx.compose.material3.Text(
                    stringResource(if (pendingBlock) R.string.np_delete_block_title else R.string.np_delete_title, track.title),
                )
            },
            text = {
                androidx.compose.material3.Text(
                    stringResource(
                        when {
                            // An imported song's file isn't Stash's: the block leaves it in its folder.
                            pendingBlock && track.keepsFileWhenBlocked -> R.string.np_delete_block_body_file_stays
                            pendingBlock -> R.string.np_delete_block_body
                            else -> R.string.np_delete_body
                        },
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteCurrentTrack(alsoBlock = pendingBlock)
                        pendingWrongMatchDelete = null
                    },
                ) {
                    androidx.compose.material3.Text(
                        stringResource(if (pendingBlock) R.string.np_delete_block_confirm else R.string.np_delete_confirm),
                        color = androidx.compose.material3.MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingWrongMatchDelete = null }) {
                    androidx.compose.material3.Text(stringResource(R.string.cast_cancel))
                }
            },
        )
    }
    if (showWrongMatchDialog && track != null) {
        StashAlertDialog(
            onDismissRequest = { showWrongMatchDialog = false },
            title = {
                androidx.compose.material3.Text(
                    text = stringResource(R.string.np_wrong_match_title),
                    style = androidx.compose.material3.MaterialTheme.typography.titleMedium,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                )
            },
            text = {
                androidx.compose.foundation.layout.Column(
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                ) {
                    androidx.compose.material3.Text(
                        text = stringResource(R.string.np_wrong_match_body, track.title),
                        style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                        color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    androidx.compose.foundation.layout.Spacer(
                        modifier = Modifier.height(4.dp),
                    )
                    if (!track.isFlac) {
                        OutlinedButton(
                            onClick = {
                                viewModel.findInFlacForCurrentTrack()
                                showWrongMatchDialog = false
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            androidx.compose.material3.Text(stringResource(R.string.np_wrong_match_find_flac))
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            viewModel.flagCurrentTrackAsWrongMatch()
                            showWrongMatchDialog = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        androidx.compose.material3.Text(stringResource(R.string.np_wrong_match_better))
                    }
                    // Both deletes confirm first (pendingWrongMatchDelete below), as deletes do
                    // elsewhere: "Delete from library" looked exactly like the harmless option
                    // above it, and one mis-tap skipped the song and deleted file and row.
                    OutlinedButton(
                        onClick = {
                            pendingWrongMatchDelete = false
                            showWrongMatchDialog = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                            contentColor = androidx.compose.material3.MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        androidx.compose.material3.Text(stringResource(R.string.np_wrong_match_delete))
                    }
                    Button(
                        onClick = {
                            pendingWrongMatchDelete = true
                            showWrongMatchDialog = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                            containerColor = androidx.compose.material3.MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        androidx.compose.material3.Text(stringResource(R.string.np_wrong_match_delete_block))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { showWrongMatchDialog = false },
                ) {
                    androidx.compose.material3.Text(stringResource(R.string.cast_cancel))
                }
            },
        )
    }

    // The controls go white on full art's dark blend, whatever the theme.
    com.stash.feature.nowplaying.ui.FullArtTheme(on = fullArtDark) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                // Full art fills this box: the text block measures the art's bottom against it.
                .onPlaced { npRoot = it }
                // In the sheet the card draws the ground (it fades in as the card grows).
                .then(if (sheet == null) Modifier.background(MaterialTheme.colorScheme.background) else Modifier),
        ) {
            // Ambient animated background behind everything — dark canvas, the
            // light pastel wash, or a dead-black AMOLED ground, following the
            // resolved app theme. It runs to the screen's bottom edge, under the
            // system navigation bar (the tab bar slides away under the player).
            // (Not under full art once it covers the screen: nothing of it would show.)
            if (ambientAnimationEnabled && !fullArtCovers) SheetAmbient(sheet) { ambientModifier ->
                when (ambientStyle) {
                    com.stash.core.data.prefs.AmbientStyle.SOFT_GLOW -> AmbientBackground(
                        lightMode = MaterialTheme.colorScheme.background.luminance() >= 0.5f,
                        amoledMode = LocalIsAmoledTheme.current,
                        modifier = ambientModifier,
                        entranceAnimated = sheet == null,
                    )
                    // Settings > Appearance > Ambient style: the original orbs, in the same album colours.
                    com.stash.core.data.prefs.AmbientStyle.CLASSIC -> com.stash.feature.nowplaying.ui.ClassicAmbientBackground(
                        lightMode = MaterialTheme.colorScheme.background.luminance() >= 0.5f,
                        amoledMode = LocalIsAmoledTheme.current,
                        modifier = ambientModifier,
                    )
                }
            }

            // Full art, behind the controls; it grows out of the square art and back into it.
            com.stash.feature.nowplaying.ui.FullArtLayer(
                state = fullArt,
                active = fullArtOn,
                visible = npAtTop,
                // Lyrics read over the blend: the art fades while the cover flies to the header.
                artShown = !reading,
                running = npInSight,
                pages = fullArtPages,
                startPage = if (cycleAlbumArt && pagesLineUp) cycleIndex else 0,
                cycle = cycleAlbumArt,
                trackKey = track?.let { it.id to uiState.currentIndex },
                positionMs = { playerPosition.value },
                durationMs = uiState.durationMs,
                isPlaying = uiState.playWhenReady || uiState.isPlaying,
                origin = { artBounds },
                originCornerPx = PlayerSheetMath.HERO_ART_CORNER_DP * screenDensity,
                // The square art follows, so turning full art off lands on the same page.
                onPage = { if (pagesLineUp) cycleIndex = it },
                zoom = fullArtZoom,
                panDpPerS = fullArtPan.dpPerSecond,
                solidBlend = fullArtBlend == com.stash.core.data.prefs.FullArtBlend.SOLID,
                // The expanded art plays the SELECTED transition on a track change (the
                // unification): the very sweep the mini player and the square art run — or
                // null with the hand-over off, and the art's own intrinsic crossfade stands.
                transition = if (caratulasRuntime.active) caratulasRuntime.transition else null,
                // A session's name and its LIVE or PRIVATE line are small type, which needs the deeper shade.
                topText = room != null,
            )

            // The raw navigation-bar inset (never consumed by the scaffold here), so the
            // controls sit above the gesture handle or the 3-button bar and do not move
            // while the screen slides away.
            val navBarInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            // Sessions: the closed room's height at the foot, which the layout below leaves free for it (the room
            // is drawn over this screen by SessionLayer). A short screen or large text gets the smaller peek.
            val roomPeek = if (room != null) {
                val configuration = androidx.compose.ui.platform.LocalConfiguration.current
                com.stash.feature.nowplaying.session.RoomPanelMath.peekDp(configuration.screenHeightDp, configuration.fontScale).dp
            } else {
                0.dp
            }
            val playing = uiState.playWhenReady || uiState.isPlaying
            // In a session a listener has pause and Request where the host has the transport.
            val guestControls = room?.let { com.stash.feature.nowplaying.session.guestControls(it) }

            // -- Progress + transport: one piece, shared by both modes. In lyrics mode it glides
            // from under the title to the bottom edge (a shared element, see ModeBounds). --
            val foot: @Composable (Modifier) -> Unit = { footModifier ->
                Column(modifier = footModifier.fillMaxWidth()) {
                    // -- Progress bar --
                    GlowingProgressBar(
                        progress = { progressFraction(playerPosition.value, uiState.durationMs) },
                        accentColor = { chrome.accent },
                        elapsedMs = { playerPosition.value },
                        totalMs = uiState.durationMs,
                        onSeek = viewModel::onSeekTo,
                        seekable = !isListener,
                        modifier = Modifier.fillMaxWidth(),
                        center = {
                            // LIVE for whoever is with the room (a session's host while their music plays),
                            // BACK TO LIVE for a listener who paused on this phone: a tap rejoins.
                            val pill = com.stash.feature.nowplaying.session.livePill(room, playing)
                            if (pill != com.stash.feature.nowplaying.session.LivePillUi.NONE) {
                                com.stash.feature.nowplaying.listen.LivePill(
                                    pausedLocally = pill == com.stash.feature.nowplaying.session.LivePillUi.BACK_TO_LIVE,
                                    accent = chrome.accent,
                                    ink = npInk(),
                                    onRejoin = together::rejoin,
                                )
                            } else if (playOn.elsewhere) {
                                // "Playing on Chrome on Windows" (Remote v2 §6), or how a browser session stands; opens Play on.
                                com.stash.feature.nowplaying.cast.PlayingOnLine(
                                    state = playOn,
                                    accent = chrome.accent,
                                    onClick = { showCastSheet = true },
                                )
                            }
                        },
                    )

                    Spacer(modifier = Modifier.height(spacing.progressToControls.dp))

                    // -- Playback controls -- the same row for host and listener, so a role change
                    // doesn't move anything; a listener's skip slots are simply empty. A session's listener
                    // has their own row, as tall: pause, and the button that asks for a song.
                    if (guestControls != null) {
                        com.stash.feature.nowplaying.session.SessionGuestControls(
                            controls = guestControls,
                            playing = playing,
                            buffering = uiState.isBuffering && playing,
                            onPlayPause = viewModel::onPlayPauseClick,
                            ui = sessionUi,
                        )
                    } else PlaybackControls(
                        playFocus = tvPlayFocus,
                        // The player's intent, not isPlaying (false while buffering): the button shows
                        // Pause, and pauses, while a stream stalls. A paused buffer shows Play, not a spinner.
                        isPlaying = uiState.playWhenReady || uiState.isPlaying,
                        isBuffering = uiState.isBuffering && (uiState.playWhenReady || uiState.isPlaying),
                        shuffleEnabled = uiState.shuffleEnabled,
                        repeatMode = uiState.repeatMode,
                        onPlayPauseClick = viewModel::onPlayPauseClick,
                        onSkipNext = viewModel::onSkipNext,
                        onSkipPrevious = viewModel::onSkipPrevious,
                        onToggleShuffle = viewModel::onToggleShuffle,
                        onCycleRepeatMode = viewModel::onCycleRepeatMode,
                        // Shuffle and repeat do nothing in a session: its host has React there, which pulls up the
                        // room, where every face and phrase is.
                        onReact = if (room != null) sessionUi.panel::open else null,
                    )
                }
            }

            // Sessions: the player stays the player, standing on the closed room at its foot ([roomPeek]).
            Column(modifier = Modifier.fillMaxSize().padding(bottom = navBarInset + roomPeek)) {
                // -- Top row: dismiss, then cast, the pinned actions, ⋮ and (pinned) queue. It stays
                // put while the art and the lyrics swap beneath it. --
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(controlsLayer)
                        .statusBarsPadding()
                        .padding(horizontal = spacing.sidePadding.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Sessions: whose it is, LIVE or PRIVATE and the session's menu take the row; the song's own
                    // actions are behind "Song options" there.
                    if (room != null) {
                        com.stash.feature.nowplaying.session.SessionTopBar(
                            room = room,
                            playing = playing,
                            hasSong = track != null,
                            fullArt = if (hasArt) fullArtOn else null,
                            dismissDescription = stringResource(if (reading) R.string.np_back_to_cover else R.string.room_collapse),
                            onDismiss = if (reading) viewModel::onDismissLyrics else onDismiss,
                            ui = sessionUi,
                            onSongOptions = { showOptionsSheet = true },
                            onToggleFullArt = viewModel::onToggleFullArt,
                            onEnd = together::end,
                            dismissModifier = Modifier.focusRequester(dismissFocus),
                        )
                    } else WithAlbumChrome { topChrome ->
                        NowPlayingTopBar(
                            fit = rowFit,
                            visualState = visualState,
                            hasTrack = uiState.hasTrack,
                            isDownloading = isDownloadingCurrent,
                            radioLock = radioLock,
                            ink = npInk(),
                            accent = topChrome.accent,
                            // In lyrics mode Dismiss goes back to the art, like back and the cover.
                            dismissDescription = stringResource(if (reading) R.string.np_back_to_cover else R.string.np_dismiss),
                            onDismiss = if (reading) viewModel::onDismissLyrics else onDismiss,
                            onMoreClick = { showOptionsSheet = true },
                            onAction = onPinnedAction,
                            // Holding the radio button opens the Start a radio sheet even when a tap skips it.
                            onLongAction = { action -> if (action == NowPlayingAction.RADIO) viewModel.openRadioOptions() },
                            dismissModifier = Modifier.focusRequester(dismissFocus),
                            castButton = {
                                com.stash.feature.nowplaying.cast.CastButton(
                                    state = playOn,
                                    tint = npInk(),
                                    accentColor = topChrome.accent,
                                    onClick = { showCastSheet = true },
                                )
                            },
                            fullArt = if (hasArt) fullArtOn else null,
                            onToggleFullArt = viewModel::onToggleFullArt,
                        )
                    }
                }

                // The art view and the lyrics view swap here. The cover shrinks from the big art
                // into the header (and grows back), the progress + transport glide between their
                // two homes, and the rest crossfades, the lyrics side rising 8dp in a short stagger.
                SharedTransitionLayout(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    AnimatedContent(
                        targetState = reading,
                        transitionSpec = {
                            fadeIn(tween(MODE_FADE_IN_MS, delayMillis = MODE_FADE_IN_DELAY_MS))
                                .togetherWith(fadeOut(tween(MODE_FADE_OUT_MS)))
                                .using(SizeTransform(clip = false))
                        },
                        label = "np-mode",
                    ) { showLyrics ->
                        val artShared = Modifier.sharedElement(
                            sharedContentState = rememberSharedContentState(ART_SHARED_KEY),
                            animatedVisibilityScope = this@AnimatedContent,
                            boundsTransform = ModeBounds,
                        )
                        val footShared = Modifier.sharedElement(
                            sharedContentState = rememberSharedContentState(FOOT_SHARED_KEY),
                            animatedVisibilityScope = this@AnimatedContent,
                            boundsTransform = ModeBounds,
                        )
                        if (!showLyrics) {
                            Column(modifier = Modifier.fillMaxSize()) {
                                // #333 v2 — the slot system. No estimated heights, no thresholds:
                                // the title/progress/controls stack is FIXED and anchors to the
                                // bottom of the column (directly above the lyrics bar when it's
                                // present), while the album art lives in a weight(1f) slot that
                                // absorbs exactly whatever height this phone/scale/bar
                                // combination leaves over. The art sizes to its slot (capped by
                                // width and the 375dp design ceiling) and centers in it, so any
                                // slack splits evenly around the art instead of pooling anywhere.
                                // Every phone renders the same anatomy, scaled — nothing clips,
                                // nothing crowds, nothing pools.
                                NowPlayingBody(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .weight(1f)
                                        .padding(horizontal = spacing.sidePadding.dp),
                                    stackModifier = controlsLayer,
                                    fullArtText = if (fullArtOn) fullArtTextAnchor else null,
                                    art = {
                                    // -- Album art: NowPlayingBody sizes this slot (a square) --
                                    Box(Modifier.fillMaxSize()) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .onGloballyPositioned { if (!reading && it.isAttached) artBounds = it.boundsInWindow() }
                                            .then(heroLayer(isCurrentMode = !reading, cornerDp = PlayerSheetMath.HERO_ART_CORNER_DP))
                                            // Full art draws the art while it's out (it grew from here).
                                            .graphicsLayer { alpha = if (fullArtDraws) 0f else 1f },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        // Swipe for the next / previous song, double-tap a side to seek
                                        // 10 s: through the same ViewModel calls as the transport and the
                                        // progress bar, and off for a listener, as those are. A tap turns
                                        // the cover over when the album's back is known.
                                        SwipeableArt(
                                            trackKey = track?.let { it.id to uiState.currentIndex },
                                            gesturesEnabled = track != null && !isListener,
                                            canNext = canSwipeNext,
                                            canPrevious = canSwipePrevious,
                                            canSeek = uiState.durationMs > 0L,
                                            positionMs = { playerPosition.value },
                                            durationMs = uiState.durationMs,
                                            onNext = viewModel::onSkipNext,
                                            onPrevious = viewModel::onSwipePrevious,
                                            onSeekTo = viewModel::onSeekTo,
                                            flipKey = backCoverKey,
                                            back = backFace,
                                            modifier = artShared,
                                            onShowBackChange = { up ->
                                                if (up && !backUp) packageStart = 0
                                                // Turned back by hand: the front comes up as the front,
                                                // unfaded, whatever page the cycle had shown. Set here,
                                                // not in the front face, which isn't composed while the
                                                // back is up.
                                                if (!up && backUp) {
                                                    cycleIndex = 0
                                                    cycleSnap++
                                                }
                                                backUp = up
                                            },
                                            // The cycle already shows the back or a page inside: a tap turns it
                                            // over to the front cover, not to the back it is showing.
                                            pageShown = cycleAlbumArt && backCover != null && pageInView > 0,
                                            onTurnToFront = {
                                                packageStart = (pageInView - 1).coerceAtLeast(0)
                                                cycleIndex = 0
                                                cycleSnap++
                                            },
                                        ) { faceModifier ->
                                            val front: @Composable (Modifier) -> Unit = { m ->
                                                // The cover hand-over (rama `transiciones`): the big art
                                                // hands the cover over with the global transition too —
                                                // over the hand-over's own fixed duration, whenever the
                                                // track changes, playing or paused; with the switches
                                                // off the swap is the plain one, as before. The key
                                                // carries both art sources, so a leaving face keeps the
                                                // leaving song's cover through the hand-over.
                                                CaratulasTransitionBox(
                                                    target = CoverKey(track?.albumArtPath, track?.albumArtUrl),
                                                    transition = caratulasRuntime.transition,
                                                    durationMs = caratulasRuntime.durationMs,
                                                    active = caratulasRuntime.active,
                                                    modifier = m,
                                                ) { key ->
                                                    val cover = key as? CoverKey
                                                    AlbumArtSection(
                                                        albumArtUrl = cover?.url,
                                                        albumArtPath = cover?.path,
                                                        zoom = pageZoom,
                                                        modifier = Modifier,
                                                    )
                                                }
                                            }
                                            val loaded = backCover
                                            if (cycleAlbumArt && loaded != null) androidx.compose.runtime.key(backCoverKey) {
                                                // Keyed by album: a page still fading out is never drawn
                                                // from the next album's list.
                                                val context = androidx.compose.ui.platform.LocalContext.current
                                                com.stash.feature.nowplaying.ui.CyclingArt(
                                                    pageCount = 1 + insidePages.size,
                                                    index = cycleIndex,
                                                    onIndexChange = { cycleIndex = it },
                                                    running = npInSight && !backUp && pageZoom.page == null && !(fullArtOn && !reading),
                                                    snapKey = cycleSnap,
                                                    load = { n ->
                                                        n == 1 || insidePages.getOrNull(n - 2)
                                                            ?.let { com.stash.feature.nowplaying.ui.loadPageImage(context, it) } == true
                                                    },
                                                    modifier = faceModifier,
                                                    credit = { n -> if (n == 0) null else squareCredit(n - 1) },
                                                ) { n ->
                                                    when (n) {
                                                        0 -> front(Modifier)
                                                        1 -> AlbumBackSection(loaded, pageZoom, discogsCredit(0))
                                                        else -> insidePages.getOrNull(n - 2)?.let { url ->
                                                            InsidePageSection(
                                                                url = url,
                                                                description = stringResource(R.string.np_inside_page_desc, n - 1, insidePages.size),
                                                                zoom = pageZoom,
                                                                discogsPage = discogsCredit(n - 1),
                                                            )
                                                        }
                                                    }
                                                }
                                            } else {
                                                front(faceModifier)
                                            }
                                        }
                                        // Full art: a swipe across the art turns its page; the square's own
                                        // gestures (skip, seek, turn over) wait under it.
                                        if (fullArtOn && !reading) com.stash.feature.nowplaying.ui.FullArtSwipe(fullArt)
                                    }
                                    }
                                    },
                                    stack = {
                                    // -- Track info -- (tap the title/artist to open the artist
                                    // profile; the trailing chevron signals it's actionable, and
                                    // swaps to a spinner while the artist name is being resolved).
                                    // The like heart floats at the right edge (relocated out of the
                                    // crowded top icon row); symmetric horizontal padding keeps the
                                    // title/artist block optically centred under the album art.
                                    // Settings > Appearance > Button beside the title: the sleep timer,
                                    // The live lyrics line, when it is on and the song's lyrics are timed: large, over the
                                    // bottom of the cover and right above the title. It opens and closes with the lyrics,
                                    // and the cover takes or gives the room.
                                    androidx.compose.animation.AnimatedVisibility(
                                        visible = coverLyrics != null,
                                        enter = androidx.compose.animation.fadeIn(tween(350)) + androidx.compose.animation.expandVertically(tween(350)),
                                        exit = androidx.compose.animation.fadeOut(tween(200)) + androidx.compose.animation.shrinkVertically(tween(250)),
                                    ) {
                                        val live = coverLyrics ?: lastCoverLyrics
                                        if (live != null) {
                                            Column {
                                                com.stash.feature.nowplaying.ui.CoverLyricsLine(
                                                    mode = live,
                                                    currentPositionMs = { lyricsPosition.value },
                                                    isPlaying = uiState.isPlaying && !uiState.isBuffering,
                                                    playbackSpeed = playbackSpeed,
                                                    ink = npInk(),
                                                    alignStart = alignStart,
                                                    onTap = viewModel::onShowLyrics,
                                                )
                                                Spacer(modifier = Modifier.height(10.dp))
                                            }
                                        }
                                    }
                                    // nothing, or one of the actions (none while it can't be used here).
                                    val titleAction = titleButton.action?.takeIf { isActionAvailable(it, actionCtx) }
                                    TrackInfoBlock(
                                        track = track,
                                        resolvingArtist = resolvingArtist,
                                        onTrackInfoTapped = viewModel::onTrackInfoTapped,
                                        isLiked = uiState.currentTrack?.stashLikedAt != null,
                                        onLikeTap = onLikeTap,
                                        alignStart = alignStart,
                                        // The sleep timer's time left hangs under the moon, beside the
                                        // artist line: the line keeps clear of it while one runs.
                                        sideCaption = titleButton == com.stash.core.data.prefs.TitleButton.SLEEP_TIMER &&
                                            sleepTimerState != SleepTimerController.State.Off,
                                        sideButton = when {
                                            titleButton == com.stash.core.data.prefs.TitleButton.SLEEP_TIMER -> { m ->
                                                // The album accent is read in its own scope: the crossfade
                                                // recomposes the button, not the title.
                                                WithAlbumChrome { chrome ->
                                                    SleepTimerButton(
                                                        state = sleepTimerState,
                                                        onClick = { showSleepTimerSheet = true },
                                                        activeTint = chrome.accent,
                                                        idleTint = npInk().copy(alpha = 0.7f),
                                                        buttonSize = 26.dp,
                                                        iconSize = 20.dp,
                                                        modifier = m,
                                                    )
                                                }
                                            }
                                            titleAction != null -> { m ->
                                                TitleActionButton(titleAction, visualState, onPinnedAction, m)
                                            }
                                            else -> null
                                        },
                                    )

                                    // Quality line — codec + bit-depth/sample-rate + bitrate, when known.
                                    // Sized smaller than the artist/album line; degrades gracefully when
                                    // some fields are missing (returns a partial line, not nothing).
                                    // When the active MediaItem is sourced from an http(s) URI (Kennyy
                                    // stream rather than a local file), a small wifi glyph prefixes
                                    // the line so the user knows playback is using their connection.
                                    if (track != null) {
                                        val qualityText = trackQualityText(track, androidx.compose.ui.platform.LocalResources.current)
                                        if (inTidalApp && !playOn.elsewhere) {
                                            // Tidal makes the sound, and doesn't say in what quality.
                                            Spacer(modifier = Modifier.height(spacing.artistToQuality.dp))
                                            QualityLine(
                                                qualityText = androidx.compose.ui.res.stringResource(R.string.tidal_playing_line),
                                                isStreaming = true,
                                                onClick = { showTidalApp = true },
                                                alignStart = alignStart,
                                            )
                                        } else if (qualityText != null) {
                                            Spacer(modifier = Modifier.height(spacing.artistToQuality.dp))
                                            // The live verdict ("Bit-perfect", "Hi-Res") rides on the end;
                                            // tapping opens the full signal path, the only place that
                                            // says when Android resampled the song.
                                            // On a computer this phone is the remote for, the line is what the computer said
                                            // it plays: this phone's own signal path and its verdict say nothing about it.
                                            val onComputer = playOn.computer != null
                                            val resources = androidx.compose.ui.platform.LocalResources.current
                                            val badge = signalVerdict?.takeUnless { onComputer }?.let { with(com.stash.feature.nowplaying.ui.SignalPathBadge) { it.badge(resources) } }
                                            QualityLine(
                                                qualityText = if (badge != null) "$qualityText \u00B7 $badge" else qualityText,
                                                isStreaming = uiState.isStreaming && !onComputer,
                                                onClick = if (onComputer) null else { { showSignalPath = true } },
                                                alignStart = alignStart,
                                            )
                                        }
                                    }

                                    // Whose pick the room's song is.
                                    if (room != null) com.stash.feature.nowplaying.session.SessionPick(room)

                                    Spacer(modifier = Modifier.height(spacing.infoToProgress.dp))

                                    foot(footShared)

                                    // "Up next · Title — Artist": a tap opens the queue. Art view only: lyrics
                                    // mode keeps the bottom for the lyrics. Not in a session: Up next is in the
                                    // room there, and the line's height goes to the cover.
                                    if (room == null) {
                                        Spacer(modifier = Modifier.height(spacing.controlsToUpNext.dp))
                                        UpNextLine(
                                            peek = upNextPeek(uiState.queue, uiState.currentIndex, uiState.repeatMode),
                                            onOpen = { showQueue = true },
                                        )
                                    }
                                    },
                                )

                                // Live-lyrics bar — sits exactly where the MiniPlayer is on other
                                // screens (the scaffold hides MiniPlayer on this route), directly
                                // above the nav bar. Zero-height when Hidden, so the content
                                // column keeps the full screen for lyric-less tracks.
                                // Not with the live line over the cover: that is the lyrics, and a tap on it opens them.
                                if (coverLyrics == null) WithAlbumChrome { barChrome ->
                                    LiveLyricsBar(
                                        state = lyricsState,
                                        currentPositionMs = { lyricsPosition.value },
                                        // Over full art's dark blend the album's ink is used only when
                                        // it's light enough to read there; white otherwise.
                                        accentColor = barChrome.ink.let { ink ->
                                            if (fullArtDark && ink.luminance() < 0.5f) androidx.compose.ui.graphics.Color.White else ink
                                        },
                                        liveEnabled = liveLyricsEnabled,
                                        onTap = viewModel::onShowLyrics,
                                        modifier = controlsLayer,
                                        isPlaying = uiState.isPlaying && !uiState.isBuffering,
                                        playbackSpeed = playbackSpeed,
                                        transparent = fullArtDark,
                                    )
                                }
                            }
                        } else {
                            // -- Lyrics mode: the web's phone layout. A compact header, the lyrics
                            // filling the middle, progress + transport at the bottom. --
                            Column(modifier = Modifier.fillMaxSize()) {
                                val displayArtist = remember(track) { track?.shownArtist?.primaryArtist().orEmpty() }
                                // The header reads only these settled values (not uiState itself), and
                                // its enter/exit modifiers are remembered, so the 250ms position tick
                                // that recomposes this screen skips the header and its marquees.
                                val headerInk = npInk()
                                val headerLiked = uiState.currentTrack?.stashLikedAt != null
                                val lyricsMenuItems = lyricsMenuItemsFor(
                                        lyricsState,
                                        lyricsSyncOffsetMs,
                                        canSaveToFile = track?.isDownloaded == true,
                                        outputKnown = lyricsOutputOffset != null,
                                        canGetWordSynced = uiState.currentTrackStored == true && appleLyricsEnabled,
                                    )
                                val savingLyrics = exportingLyricsTrackId != null
                                val rise = with(LocalDensity.current) { RiseDistance.roundToPx() }
                                val headerTextEnter = remember(this@AnimatedContent, rise) {
                                    Modifier.animateEnterExit(enter = riseIn(rise, RISE_STAGGER_MS), exit = fadeOut(tween(MODE_FADE_OUT_MS)))
                                }
                                val headerActionsEnter = remember(this@AnimatedContent, rise) {
                                    Modifier.animateEnterExit(enter = riseIn(rise, RISE_STAGGER_MS * 2), exit = fadeOut(tween(MODE_FADE_OUT_MS)))
                                }
                                val paneEnter = remember(this@AnimatedContent, rise) {
                                    Modifier.animateEnterExit(enter = riseIn(rise, RISE_STAGGER_MS * 3), exit = fadeOut(tween(MODE_FADE_OUT_MS)))
                                }
                                LyricsModeHeader(
                                    cover = {
                                        CompactCover(
                                            artModel = artModel,
                                            onClick = { viewModel.onDismissLyrics() },
                                            modifier = artShared.then(heroLayer(isCurrentMode = reading, cornerDp = CompactCoverCornerDp)),
                                        )
                                    },
                                    title = track?.shownTitle.orEmpty(),
                                    artist = displayArtist,
                                    ink = headerInk,
                                    modifier = Modifier.padding(start = 24.dp, end = 12.dp, top = 8.dp),
                                    textModifier = headerTextEnter.then(controlsLayer),
                                    actionsModifier = headerActionsEnter.then(controlsLayer),
                                ) {
                                    // The sleep timer, as on the art view (and in the web's header);
                                    // accented, with its live countdown under the moon, while armed.
                                    SleepTimerButton(
                                        state = sleepTimerState,
                                        onClick = { showSleepTimerSheet = true },
                                        activeTint = chrome.accent,
                                        idleTint = headerInk.copy(alpha = 0.7f),
                                        buttonSize = 48.dp,
                                        iconSize = 22.dp,
                                    )
                                    // An All Songs file can't be liked (no library row): no heart.
                                    if (uiState.currentTrack?.isScannedSong != true) {
                                        com.stash.core.ui.components.LikeButton(
                                            isLiked = headerLiked,
                                            onTap = { onLikeTap() },
                                            unlikedTint = headerInk.copy(alpha = 0.7f),
                                            likedTint = chrome.accent,
                                            likedInk = chrome.onAccent,
                                            identity = uiState.currentTrack?.id,
                                            size = 26.dp,
                                        )
                                    }
                                    LyricsMenuButton(
                                        items = lyricsMenuItems,
                                        liveEnabled = liveLyricsEnabled,
                                        onLiveToggle = { viewModel.setLiveLyricsBarEnabled(it) },
                                        offsetMs = lyricsSyncOffsetMs,
                                        onOffsetChange = { viewModel.setLyricsSyncOffsetMs(it) },
                                        outputOffset = lyricsOutputOffset,
                                        onOutputOffsetChange = { viewModel.setLyricsOutputOffsetMs(it) },
                                        savingToFile = savingLyrics,
                                        onSaveToFile = { viewModel.exportLyricsForCurrentTrack() },
                                        gettingWordSynced = upgradingLyricsTrackId != null,           // new
                                        onGetWordSynced = { viewModel.getWordSyncedLyricsForCurrentTrack() }, // new
                                        copyText = remember(lyricsState) { com.stash.feature.nowplaying.ui.lyricsCopyText(lyricsState) },
                                        translating = translateLyrics.takeIf { canTranslate && com.stash.feature.nowplaying.ui.lyricsHaveText(lyricsState) },
                                        onTranslate = lyricsTranslator::turn,
                                        ink = headerInk,
                                    )
                                }
                                LyricsPane(
                                    state = lyricsState,
                                    currentPositionMs = { lyricsPosition.value },
                                    isPlaying = uiState.isPlaying && !uiState.isBuffering,
                                    playbackSpeed = playbackSpeed,
                                    onSeek = { if (!isListener) viewModel.onLyricsLineSeek(it) }, // a listener follows the room
                                    onRetry = viewModel::onLyricsRetry,
                                    ink = npInk(),
                                    accent = { chrome.ink },
                                    light = npIsLight(),
                                    translated = remember(translation) { com.stash.feature.nowplaying.ui.translatedLines(translation) },
                                    translationFoot = {
                                        val justAsked by lyricsTranslator.justAsked.collectAsStateWithLifecycle()
                                        val sources by lyricsTranslator.sources.collectAsStateWithLifecycle()
                                        com.stash.feature.nowplaying.ui.LyricsTranslationFoot(
                                            translation = translation,
                                            justAsked = justAsked,
                                            sources = sources,
                                            actions = remember(lyricsTranslator) {
                                                com.stash.feature.nowplaying.ui.LyricsTranslationActions(
                                                    onDownload = lyricsTranslator::download,
                                                    onCancelDownload = lyricsTranslator::cancelDownload,
                                                    onRetry = lyricsTranslator::retry,
                                                    onChooseLanguage = lyricsTranslator::choose,
                                                    onAnswered = lyricsTranslator::answered,
                                                )
                                            },
                                            ink = npInk(),
                                        )
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .weight(1f)
                                        .padding(top = 4.dp)
                                        .then(if (lyricsTv) Modifier.onPreviewKeyEvent { event ->
                                            // Right jumps straight from any lyric to the visible transport.
                                            if (event.key == Key.DirectionRight && event.type == KeyEventType.KeyDown) {
                                                tvPlayFocus.requestFocus(FocusDirection.Enter)
                                            } else false
                                        } else Modifier)
                                        .then(paneEnter)
                                        .then(controlsLayer),
                                    onRemoteIdle = { runCatching { tvPlayFocus.requestFocus(FocusDirection.Enter) } },
                                )
                                foot(Modifier.then(controlsLayer).padding(horizontal = spacing.sidePadding.dp).then(footShared))
                                Spacer(modifier = Modifier.height(LyricsFootBottom))
                            }
                        }
                    }
                }
            }
            // Sessions: the reactions rising over the cover, and the room as a panel at the foot. Over everything
            // of the player's, so a raised room covers it; it comes and goes with the controls as the sheet moves.
            if (room != null) {
                com.stash.feature.nowplaying.session.SessionLayer(
                    room = room,
                    playing = playing,
                    ui = sessionUi,
                    peek = roomPeek,
                    navInset = navBarInset,
                    reactions = together.reactions,
                    animate = ambientAnimationEnabled,
                    // Over the cover; in lyrics mode there is none, and they rise from the room's edge.
                    coverArea = { if (reading) androidx.compose.ui.geometry.Rect.Zero else artBounds ?: androidx.compose.ui.geometry.Rect.Zero },
                    onReact = together::react,
                    layer = controlsMove,
                )
            }
            com.stash.feature.nowplaying.ui.PageZoomLayer(pageZoom)
        }
    }

    // Sessions: what the room opens (requests, the decks, everyone here, the song's card…), beside this screen's
    // own sheets so they wear the app's theme rather than full art's.
    if (room != null) {
        com.stash.feature.nowplaying.session.SessionSheets(
            room = room,
            ui = sessionUi,
            song = com.stash.feature.nowplaying.session.SessionSong(
                title = track?.shownTitle ?: room.track?.title.orEmpty(),
                artist = track?.shownArtist ?: room.track?.artist.orEmpty(),
                album = track?.shownAlbum,
                art = artModel,
                // An All Songs file can't be liked (no library row): no heart.
                liked = track?.takeUnless { it.isScannedSong }?.let { it.stashLikedAt != null },
            ),
            onLike = onLikeTap,
            onGoToArtist = viewModel::onTrackInfoTapped,
            together = together,
        )
    }

    if (showOptionsSheet && track != null) WithAlbumChrome { sheetChrome ->
        val appResources = androidx.compose.ui.platform.LocalContext.current.resources
        NowPlayingOptionsSheet(
            // Pins with no room in the row this frame come back here as ordinary rows.
            menu = menuActions(pins, actionCtx, rowFit.overflow),
            editable = editableActions(pins, actionCtx),
            pins = pins,
            visualState = visualState,
            hiddenReason = { action ->
                // The editor's note for a pin in the ⋮ menu only because this screen is too narrow.
                (hiddenReason(action, actionCtx) ?: R.string.np_hidden_overflow.takeIf { action in rowFit.overflow })
                    ?.let(appResources::getString)
            },
            accent = sheetChrome.ink,
            onAction = { action -> onAction(action); showOptionsSheet = false },
            onTogglePin = viewModel::onTogglePin,
            onResetPins = viewModel::onResetPins,
            titleButton = titleButton,
            onTitleButton = viewModel::onTitleButtonChanged,
            onDismiss = { showOptionsSheet = false },
            sheetState = optionsSheetState,
            // Streaming on this phone's own queue only: a downloaded song keeps Flag as Wrong Match (below) as its fix.
            onFindBetterMatch = if (canFindBetterMatch(actionCtx, onComputer = playOn.computer != null)) {
                { showOptionsSheet = false; showBetterMatch = true }
            } else {
                null
            },
            // With "Start radio right away" on, the radio button skips the sheet: this row is the way to it.
            onRadioOptions = if (radioStartsAtOnce && !radioTuning && isActionAvailable(NowPlayingAction.RADIO, actionCtx)) {
                { showOptionsSheet = false; viewModel.openRadioOptions() }
            } else {
                null
            },
            // Not in a room, whose songs are the room's, nor while a computer plays its own queue.
            onEditSong = com.stash.core.ui.components.LocalEditSong.current
                ?.takeIf { room == null && playOn.computer == null && com.stash.core.ui.components.canEditSong(track) }
                ?.let { edit -> { showOptionsSheet = false; edit(track) } },
        )
    }
}

// ---------------------------------------------------------------------------
// Layout
// ---------------------------------------------------------------------------

/** The art's design ceiling. */
private val ArtMax = 375.dp

/*
 * The floors of the three flexible gaps around the art: top bar -> art, art -> title,
 * controls -> the bottom (the lyrics bar or the edge). Their full sizes are NpSpacing's gapTop,
 * gapArt and gapBottom. They shrink together towards the floor only when keeping them would make
 * the art smaller than ART_COMFORT of its full size (a short phone, a large font). A gap tuned
 * below its floor is its own floor.
 */
private val GapTopMin = 8.dp
private val GapArtMin = 16.dp
private val GapBottomMin = 12.dp
private const val ART_COMFORT = 0.75f

/** The side button and the heart beside the title: 26 dp each (a caption under one needs the room). */
private val SideButtonSize = 26.dp

/**
 * Now Playing's vertical rhythm under the top row: a square [art] slot and the
 * [stack] (title, artist, quality, progress, controls). The stack takes its
 * natural height; the art gets what is left after the three gaps, capped by the
 * width (so it lines up with the progress bar and the controls) and [ArtMax].
 * Any height still over (a tall phone) is split evenly above the art and below the
 * controls, so the whole group sits centred with its internal spacing unchanged.
 * Nothing scrolls and nothing overlaps: on a short screen the gaps give way first,
 * then the art.
 */
@Composable
private fun NowPlayingBody(
    modifier: Modifier = Modifier,
    stackModifier: Modifier = Modifier,
    fullArtText: com.stash.feature.nowplaying.ui.FullArtTextAnchor? = null,
    art: @Composable () -> Unit,
    stack: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val tv = isTv()
    val spacing = com.stash.feature.nowplaying.ui.LocalNpSpacing.current
    val gapTop = spacing.gapTop.dp
    val gapArt = spacing.gapArt.dp
    val gapBottom = spacing.gapBottom.dp
    androidx.compose.ui.layout.Layout(
        contents = listOf(
            art,
            { Column(modifier = stackModifier, horizontalAlignment = Alignment.CenterHorizontally, content = stack) },
        ),
        modifier = modifier,
    ) { (artM, stackM), constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        if (tv && w > h && h > 0) {
            val gap = 32.dp.roundToPx().coerceAtMost(w / 10)
            val side = minOf(h, (w - gap) * 42 / 100, 420.dp.roundToPx())
            val right = w - side - gap
            val cover = artM.first().measure(androidx.compose.ui.unit.Constraints.fixed(side, side))
            val controls = stackM.first().measure(constraints.copy(minWidth = right, maxWidth = right, minHeight = 0))
            layout(w, h) {
                cover.placeRelative(0, (h - side) / 2)
                controls.placeRelative(side + gap, (h - controls.height).coerceAtLeast(0) / 2)
            }
        } else {
        val loose = constraints.copy(minWidth = w, maxWidth = w, minHeight = 0)
        val stackP = stackM.first().measure(loose)
        val avail = (h - stackP.height).coerceAtLeast(0)

        val full = minOf(w, ArtMax.roundToPx())
        val nominal = gapTop.roundToPx() + gapArt.roundToPx() + gapBottom.roundToPx()
        val floor = GapTopMin.coerceAtMost(gapTop).roundToPx() + GapArtMin.coerceAtMost(gapArt).roundToPx() +
            GapBottomMin.coerceAtMost(gapBottom).roundToPx()
        val shortfall = (full * ART_COMFORT - (avail - nominal)).coerceIn(0f, (nominal - floor).toFloat())
        val k = if (nominal > floor) 1f - shortfall / (nominal - floor) else 1f
        fun gap(max: androidx.compose.ui.unit.Dp, min: androidx.compose.ui.unit.Dp): Int {
            val floorPx = min.coerceAtMost(max).roundToPx()
            return (floorPx + (max.roundToPx() - floorPx) * k).toInt()
        }
        val gTop = gap(gapTop, GapTopMin)
        val gArt = gap(gapArt, GapArtMin)
        val gBottom = gap(gapBottom, GapBottomMin)
        val artSide = (avail - gTop - gArt - gBottom).coerceIn(0, full)
        val slack = (avail - gTop - gArt - gBottom - artSide).coerceAtLeast(0)

        val artP = artM.first().measure(androidx.compose.ui.unit.Constraints.fixed(artSide, artSide))
        layout(w, h) {
            val artY = gTop + slack / 2
            artP.place((w - artSide) / 2, artY)
            val layoutTop = artY + artSide + gArt
            // Full art out, and the text asked to sit under it or at the bottom (the tuner's
            // full-art text position): it glides there as the art grows. Otherwise, the layout's.
            val position = spacing.fullArtText
            val textTop = if (fullArtText == null || position == com.stash.feature.nowplaying.ui.FullArtTextPosition.LAYOUT) {
                layoutTop
            } else {
                com.stash.feature.nowplaying.ui.npTextTop(
                    position = position,
                    layoutTop = layoutTop,
                    bottomTop = h - gBottom - stackP.height,
                    underArtTop = fullArtText.artBottomIn(coordinates)?.let { it + gArt },
                    grow = fullArtText.grow(),
                )
            }
            stackP.place(0, textTop)
        }
        }
    }
}

// ---------------------------------------------------------------------------
// Private composables
// ---------------------------------------------------------------------------

// ---------------------------------------------------------------------------
// Art ↔ lyrics transition
// ---------------------------------------------------------------------------

/** Shared-element keys: the cover (big art ↔ header cover) and the progress + transport. */
private const val ART_SHARED_KEY = "np-art"
private const val FOOT_SHARED_KEY = "np-foot"

/** The views' crossfade: out quickly, in a beat later so the shared elements lead. */
private const val MODE_FADE_OUT_MS = 150
private const val MODE_FADE_IN_MS = 220
private const val MODE_FADE_IN_DELAY_MS = 90

/** The lyrics side's rise (the web's 8px over 320ms), staggered by this much per piece. */
private const val RISE_MS = 320
private const val RISE_STAGGER_MS = 50
private val RiseDistance = 8.dp

/** Space under the transport in lyrics mode, where the live-lyrics bar sits in the art view. */
private val LyricsFootBottom = 20.dp

/**
 * How the shared cover and transport move: a soft spring (the web's 420ms cover spring),
 * settling without a visible bounce.
 */
private val ModeBounds = BoundsTransform { _, _ ->
    spring(dampingRatio = 0.9f, stiffness = 380f, visibilityThreshold = Rect.VisibilityThreshold)
}

/** Fade in while rising [risePx] (the px of [RiseDistance]), after [delayMs]. */
private fun riseIn(risePx: Int, delayMs: Int): EnterTransition =
    fadeIn(tween(RISE_MS, delayMillis = delayMs, easing = FastOutSlowInEasing)) +
        slideInVertically(tween(RISE_MS, delayMillis = delayMs, easing = FastOutSlowInEasing)) { risePx }

/**
 * Title, artist · album, the like heart, and the button beside the title ([sideButton]: the
 * sleep timer unless Settings says otherwise), under the big art. Tap the title/artist to open the
 * artist profile; the trailing chevron signals it's actionable, and swaps to a spinner while the
 * artist name is being resolved.
 *
 * The side button and the heart sit on the title's line, so artist · album under it has the whole
 * width (beside them it was cut short: "King Crimson • In the Court of th…"). Centered: the side
 * button at the leading edge and the heart at the trailing one, symmetric padding keeping the
 * title centered under the art. With [alignStart] (Settings > Appearance > Title alignment): the
 * title at the leading edge, the side button and heart after it.
 *
 * @param sideCaption The side button shows a caption under it (the sleep timer's time left): the
 *   artist line keeps clear of it.
 */
@Composable
private fun TrackInfoBlock(
    track: com.stash.core.model.Track?,
    resolvingArtist: Boolean,
    onTrackInfoTapped: () -> Unit,
    isLiked: Boolean,
    onLikeTap: () -> Unit,
    alignStart: Boolean,
    sideButton: (@Composable (Modifier) -> Unit)?,
    sideCaption: Boolean = false,
) {
    val tapToArtist = if (track != null) {
        Modifier.tvFocusRingAround(color = npInk()).clickable(enabled = !resolvingArtist) { onTrackInfoTapped() }
    } else {
        Modifier
    }
    // Like heart — beside the title. The track's other actions live in the top row (pinned) or the
    // ⋮ menu. None for an All Songs file (no library row).
    val chromeNow = com.stash.core.ui.ambient.LocalAlbumChrome.current
    val heart: (@Composable (Modifier) -> Unit)? = if (track != null && !track.isScannedSong) {
        { m ->
            com.stash.core.ui.components.LikeButton(
                isLiked = isLiked,
                onTap = onLikeTap,
                unlikedTint = npInk().copy(alpha = 0.7f),
                likedTint = chromeNow.accent,
                likedInk = chromeNow.onAccent,
                identity = track.id,
                size = 26.dp,
                modifier = m,
            )
        }
    } else {
        null
    }
    val showsSide = track != null && sideButton != null
    val spacing = com.stash.feature.nowplaying.ui.LocalNpSpacing.current
    val sideGap = spacing.sideButtonGap.dp
    val centeredInset = spacing.centeredTitleInset.dp
    Column(modifier = Modifier.fillMaxWidth()) {
        if (alignStart) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TitleLine(track, resolvingArtist, alignStart = true, modifier = Modifier.weight(1f).then(tapToArtist))
                if (showsSide) sideButton?.invoke(Modifier.padding(start = sideGap))
                heart?.invoke(Modifier.padding(start = sideGap))
            }
        } else {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                TitleLine(
                    track,
                    resolvingArtist,
                    alignStart = false,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = centeredInset).then(tapToArtist),
                )
                // The side button at the leading edge, mirroring the heart at the trailing one
                // (the sleep timer accented while armed, its time left under the moon).
                if (showsSide) sideButton?.invoke(Modifier.align(Alignment.CenterStart))
                heart?.invoke(Modifier.align(Alignment.CenterEnd))
            }
        }
        Spacer(modifier = Modifier.height(spacing.titleToArtist.dp))
        // Clear of a caption under the side button: centered, the inset the title keeps on both
        // sides (so the line stays centered under it); at the leading edge, up to where the side
        // button starts (it and the heart after it, 26dp each and the side gap before each).
        val captionRoom = when {
            !showsSide || !sideCaption -> 0.dp
            alignStart -> (SideButtonSize + sideGap) * (if (heart != null) 2 else 1)
            else -> centeredInset
        }
        ArtistLine(
            track,
            alignStart,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = if (alignStart) 0.dp else captionRoom, end = captionRoom)
                .then(tapToArtist),
        )
    }
}

/** The title, with its chevron to the artist (a spinner while the artist resolves). */
@Composable
private fun TitleLine(
    track: com.stash.core.model.Track?,
    resolvingArtist: Boolean,
    alignStart: Boolean,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = if (alignStart) Arrangement.Start else Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // A long title scrolls instead of ending in "…": every
        // character is worth more than an ellipsis here, and the
        // width the format badge used to take beside it now
        // belongs to the title — QualityLine below already says
        // FLAC and the bit depth, so the badge said it twice.
        val spacing = com.stash.feature.nowplaying.ui.LocalNpSpacing.current
        Text(
            text = track?.shownTitle ?: stringResource(R.string.np_not_playing),
            // Size, line height and tracking all set here (NpSpacingDefaults): the line height is
            // applied even to this one line, which the theme's style never did.
            style = androidx.compose.material3.LocalTextStyle.current.merge(spacing.titleStyle()),
            fontWeight = FontWeight.Bold,
            color = npInk(),
            maxLines = 1,
            softWrap = false,
            // Still motion has no marquee to carry the rest of a long title: it ends in "…".
            overflow = if (com.stash.feature.nowplaying.ui.rememberNpLoopsStill()) TextOverflow.Ellipsis else TextOverflow.Clip,
            textAlign = if (alignStart) TextAlign.Start else TextAlign.Center,
            modifier = Modifier
                .weight(1f, fill = false)
                .marqueeWhileShown(),
        )
        if (track?.soundCloudPreview == true && !track.isDownloaded) com.stash.core.ui.components.PreviewBadge()
        if (track != null) {
            Spacer(modifier = Modifier.width(6.dp))
            if (resolvingArtist) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = npInk(),
                )
            } else {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = stringResource(R.string.np_cd_open_artist),
                    tint = npInk().copy(alpha = 0.6f),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/** Artist · album under the title, over the block's whole width. */
@Composable
private fun ArtistLine(
    track: com.stash.core.model.Track?,
    alignStart: Boolean,
    modifier: Modifier = Modifier,
) {
    // Collapse collaboration credits to the lead act
    // ("Metro Boomin, Travis Scott" → "Metro Boomin"), and
    // remember the split — this Text recomposes with every
    // player-state change.
    val displayArtist = remember(track) { track?.shownArtist?.primaryArtist() }
    val spacing = com.stash.feature.nowplaying.ui.LocalNpSpacing.current
    Text(
        text = buildString {
            if (track != null && displayArtist != null) {
                append(displayArtist)
                if (track.shownAlbum.isNotBlank()) {
                    append(" • ")
                    append(track.shownAlbum)
                }
            }
        },
        // Its own size, line height (applied to this one line) and tracking (NpSpacingDefaults).
        style = androidx.compose.material3.LocalTextStyle.current.merge(spacing.artistStyle()),
        color = npInk().copy(alpha = 0.7f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = if (alignStart) TextAlign.Start else TextAlign.Center,
        modifier = modifier,
    )
}

/**
 * One of Now Playing's actions as the button beside the title: its icon at the sleep timer's
 * size, accented while it's on (radio playing, lyrics open), doing what its top-row pin does.
 */
@Composable
private fun TitleActionButton(
    action: NowPlayingAction,
    visualState: ActionVisualState,
    onAction: (NowPlayingAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val visual = actionVisual(action, visualState, androidx.compose.ui.platform.LocalResources.current, pinned = true)
    WithAlbumChrome { chrome ->
        IconButton(onClick = { onAction(action) }, modifier = modifier.size(26.dp).tvFocusRing(CircleShape, npInk())) {
            val tint = if (visual.active) chrome.accent else npInk().copy(alpha = 0.7f)
            if (action == NowPlayingAction.RADIO) {
                // The live Signal glyph: still, in the accent while a station is on air.
                com.stash.core.ui.icons.RadioSignalGlyph(
                    tint = tint,
                    size = 20.dp,
                    contentDescription = visual.label,
                )
            } else {
                Icon(
                    imageVector = visual.icon,
                    contentDescription = visual.label,
                    tint = tint,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/** Album art with a glow in the album accent behind it ([ArtGlow]; Coil 3 [AsyncImage]). */
@Composable
private fun AlbumArtSection(
    albumArtUrl: String?,
    albumArtPath: String?,
    zoom: com.stash.feature.nowplaying.ui.PageZoom,
    modifier: Modifier = Modifier,
) {
    val artModel = albumArtPath ?: albumArtUrl
    // An image that cannot load (deleted upstream, a 404, a network failure) must
    // read as "no art" — a quiet tile in the surface tone, same shape as the art —
    // not as a black hole in the middle of the screen. Coil draws nothing at all
    // for an error unless told otherwise, and never retries a failed URL.
    val missingArtColor = MaterialTheme.colorScheme.surfaceVariant
    val missingArt = remember(missingArtColor) { ColorPainter(missingArtColor) }
    // Shared with lyrics mode's compact cover: one fixed decode (see rememberNpArtRequest).
    val artRequest = com.stash.feature.nowplaying.ui.rememberNpArtRequest(artModel)

    val albumArtLabel = stringResource(R.string.np_cd_album_art)
    // Pinched, the front lifts off to the whole screen like the pages inside.
    val lifted = remember(artRequest, albumArtLabel) {
        artModel?.let { com.stash.feature.nowplaying.ui.LiftedPage("front:$it", artRequest, albumArtLabel) }
    }
    com.stash.feature.nowplaying.ui.LiftablePage(
        zoom = zoom,
        page = lifted,
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        ArtGlow()

        AsyncImage(
            model = artRequest,
            contentDescription = albumArtLabel,
            contentScale = ContentScale.Crop,
            error = missingArt,
            fallback = missingArt,
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(20.dp)),
        )
    }
}

/**
 * Identifies the playing cover for the hand-over (rama `transiciones`): the file path first
 * (a downloaded song's), then its URL. Both ride the key, so a leaving face keeps rendering
 * the leaving song's cover through the blend, instead of snapping to the incoming song's.
 */
private data class CoverKey(val path: String?, val url: String?)

/**
 * The glow in the album accent behind a face of the art, filling its box. The colour is read in
 * the layer's draw block, so the album colour's crossfade redraws the shadow and never recomposes.
 */
@Composable
private fun ArtGlow() {
    val chrome = LocalAlbumChrome.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(10.dp)
            // Modifier.shadow(40.dp, RoundedCornerShape(20.dp), ...) spelled out, so the
            // shadow colours are read at draw time.
            .graphicsLayer {
                shadowElevation = 40.dp.toPx()
                shape = ArtGlowShape
                clip = false
                val glow = chrome.accent.copy(alpha = 0.25f)
                ambientShadowColor = glow
                spotShadowColor = glow
            },
    )
}

/**
 * The album's back cover, the art's other face: at its own shape (an LP's back is square, a CD's
 * tray card wider than tall), centred in the art's square, with the front's glow and corners.
 */
@Composable
private fun AlbumBackSection(
    back: LoadedBackCover,
    zoom: com.stash.feature.nowplaying.ui.PageZoom,
    discogsPage: String?,
    modifier: Modifier = Modifier,
) {
    val backCoverLabel = stringResource(R.string.np_cd_back_cover)
    val lifted = remember(back, discogsPage, backCoverLabel) {
        com.stash.feature.nowplaying.ui.LiftedPage(back.request.data.toString(), back.request, backCoverLabel, discogsPage)
    }
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // A sliver of a scan (a spine, a panorama of a gatefold) would read as broken: past these
        // shapes it is cropped to them instead.
        com.stash.feature.nowplaying.ui.LiftablePage(
            zoom = zoom,
            page = lifted,
            modifier = Modifier.aspectRatio(back.aspectRatio.coerceIn(BACK_MIN_ASPECT, BACK_MAX_ASPECT)),
        ) {
            ArtGlow()
            AsyncImage(
                model = back.request,
                contentDescription = backCoverLabel,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(20.dp)),
            )
        }
    }
}

/**
 * One page inside the album (a booklet page, a gatefold panel, the inner sleeve), drawn like the
 * back: at its own shape once loaded, centred, with the glow and corners. A quiet tile in the
 * art's place while it loads or if it can't.
 */
@Composable
private fun InsidePageSection(
    url: String,
    description: String,
    zoom: com.stash.feature.nowplaying.ui.PageZoom,
    discogsPage: String?,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val request = remember(url) { com.stash.feature.nowplaying.ui.backCoverRequest(context, url) }
    val lifted = remember(request, description, discogsPage) {
        com.stash.feature.nowplaying.ui.LiftedPage(url, request, description, discogsPage)
    }
    var aspect by remember(url) { mutableStateOf(1f) }
    // A failed load (archive.org's bad moments) is tried again: a new try redraws the image anew.
    var attempt by remember(url) { mutableStateOf(1) }
    var failedAttempt by remember(url) { mutableStateOf(0) }
    LaunchedEffect(url, failedAttempt) {
        if (failedAttempt == 0 || failedAttempt >= com.stash.feature.nowplaying.ui.IMAGE_TRIES) return@LaunchedEffect
        kotlinx.coroutines.delay(com.stash.feature.nowplaying.ui.IMAGE_RETRY_MS * failedAttempt)
        attempt = failedAttempt + 1
    }
    val tile = MaterialTheme.colorScheme.surfaceVariant
    val tilePainter = remember(tile) { ColorPainter(tile) }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        com.stash.feature.nowplaying.ui.LiftablePage(
            zoom = zoom,
            page = lifted,
            modifier = Modifier.aspectRatio(aspect.coerceIn(BACK_MIN_ASPECT, BACK_MAX_ASPECT)),
        ) {
            ArtGlow()
            androidx.compose.runtime.key(attempt) {
                AsyncImage(
                    model = request,
                    contentDescription = description,
                    contentScale = ContentScale.Crop,
                    placeholder = tilePainter,
                    error = tilePainter,
                    onSuccess = { state ->
                        val size = state.painter.intrinsicSize
                        if (size.width > 0f && size.height > 0f) aspect = size.width / size.height
                    },
                    onError = { failedAttempt = attempt },
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(20.dp)),
                )
            }
        }
    }
}

/** The narrowest and widest a back cover is drawn (width over height). */
private const val BACK_MIN_ASPECT = 0.6f
private const val BACK_MAX_ASPECT = 1.7f

/** The album art glow's shape (the art's own corners). */
private val ArtGlowShape = RoundedCornerShape(20.dp)

/**
 * Playback controls row: shuffle, previous, play/pause, next, repeat. Wears the album colours
 * from [LocalAlbumChrome], the same accent and ink the mini player's play button wears, so the
 * button keeps its shade when the player opens.
 */
@Composable
private fun PlaybackControls(
    playFocus: androidx.compose.ui.focus.FocusRequester,
    isPlaying: Boolean,
    isBuffering: Boolean,
    shuffleEnabled: Boolean,
    repeatMode: RepeatMode,
    onPlayPauseClick: () -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeatMode: () -> Unit,
    /** A session's host: React, which opens the room, in repeat's place. */
    onReact: (() -> Unit)? = null,
) {
    val chrome = LocalAlbumChrome.current
    // Read here, so a crossfade recomposes this row only. The play button's fill is read at draw.
    val accentColor = chrome.accent
    val tvRemote = isTv()
    @Composable
    fun remoteRing(): Modifier {
        if (!tvRemote) return Modifier
        var focused by remember { mutableStateOf(false) }
        return Modifier.onFocusChanged { focused = it.isFocused }
            .then(if (focused) Modifier.border(3.dp, Color.White, CircleShape)
                .border(5.dp, Color.Black.copy(alpha = 0.35f), CircleShape) else Modifier)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Shuffle; in a session, an empty slot that keeps Play centred.
        if (onReact != null) {
            Spacer(Modifier.size(48.dp))
        } else IconButton(onClick = onToggleShuffle, modifier = remoteRing()) {
            Icon(
                imageVector = Icons.Default.Shuffle,
                contentDescription = stringResource(R.string.np_cd_shuffle),
                tint = if (shuffleEnabled) accentColor else npInk().copy(alpha = 0.6f),
                modifier = Modifier.size(24.dp),
            )
        }

        // Previous
        IconButton(onClick = onSkipPrevious, modifier = remoteRing()) {
            Icon(
                imageVector = Icons.Default.SkipPrevious,
                contentDescription = stringResource(R.string.np_cd_previous),
                tint = npInk(),
                modifier = Modifier.size(36.dp),
            )
        }

        // Play / Pause — large accent circle. While the track is still
        // resolving/buffering, show a spinner in place of the icon so it
        // doesn't look frozen — but the button STAYS enabled: a slow or hung
        // stream resolve must never lock the user out of pausing (Media3's
        // COMMAND_PLAY_PAUSE is valid during STATE_BUFFERING).
        IconButton(
            onClick = onPlayPauseClick,
            modifier = Modifier.focusRequester(playFocus).then(remoteRing())
                .size(64.dp)
                .clip(CircleShape)
                // A solid accent, exactly the mini player's play button (it used to fade to 70 %
                // over the ambient, which read as a darker shade when the player opened).
                .drawBehind { drawRect(chrome.accent) },
        ) {
            // On the accent circle, not the ambient ground: the accent's own ink (white,
            // or near-black on a pale accent), the mini player's play button's ink too.
            if (isBuffering) {
                CircularProgressIndicator(
                    color = chrome.onAccent,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(28.dp),
                )
            } else {
                Icon(
                    imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = stringResource(if (isPlaying) R.string.remote_cd_pause else R.string.remote_cd_play),
                    tint = chrome.onAccent,
                    modifier = Modifier.size(32.dp),
                )
            }
        }

        // Next
        IconButton(onClick = onSkipNext, modifier = remoteRing()) {
            Icon(
                imageVector = Icons.Default.SkipNext,
                contentDescription = stringResource(R.string.np_cd_next),
                tint = npInk(),
                modifier = Modifier.size(36.dp),
            )
        }

        // Repeat; in a session, React.
        if (onReact != null) {
            IconButton(onClick = onReact, modifier = remoteRing()) {
                Icon(Icons.Default.AddReaction, contentDescription = stringResource(R.string.listen_cd_react), tint = npInk())
            }
        } else IconButton(onClick = onCycleRepeatMode, modifier = remoteRing()) {
            Icon(
                imageVector = when (repeatMode) {
                    RepeatMode.ONE -> Icons.Default.RepeatOne
                    else -> Icons.Default.Repeat
                },
                contentDescription = stringResource(R.string.np_cd_repeat),
                tint = when (repeatMode) {
                    RepeatMode.OFF -> npInk().copy(alpha = 0.6f)
                    else -> accentColor
                },
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

/**
 * Renders the codec/bitrate quality line beneath the artist · album row.
 * When [isStreaming] is `true` a small wifi glyph is prefixed so the
 * user can tell at a glance that playback is coming from the network
 * rather than a local file. The icon picks up
 * [MaterialTheme.colorScheme.primary] so it stands out against the
 * white-on-ambient quality text without clashing with the album-art
 * palette.
 *
 * Aligned as the title is ([alignStart]): a start-aligned title with a centred line under it
 * left the two edges apart. A Row, so the prefix-icon variant lines up with the icon-less one.
 */
@Composable
private fun QualityLine(
    qualityText: String,
    isStreaming: Boolean,
    onClick: (() -> Unit)? = null,
    alignStart: Boolean = false,
) {
    val signalPathLabel = stringResource(R.string.np_cd_show_signal_path)
    val tap = if (onClick != null) {
        Modifier.tvFocusRingAround(color = npInk()).clickable(onClickLabel = signalPathLabel, onClick = onClick)
    } else {
        Modifier
    }
    if (isStreaming) {
        Row(
            modifier = Modifier.fillMaxWidth().then(tap),
            horizontalArrangement = if (alignStart) Arrangement.Start else Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Wifi,
                contentDescription = stringResource(R.string.np_cd_streaming),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(12.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = qualityText,
                style = MaterialTheme.typography.bodySmall,
                color = npInk().copy(alpha = 0.5f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    } else {
        Text(
            text = qualityText,
            style = MaterialTheme.typography.bodySmall,
            color = npInk().copy(alpha = 0.5f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = if (alignStart) TextAlign.Start else TextAlign.Center,
            modifier = Modifier.fillMaxWidth().then(tap),
        )
    }
}

/**
 * Sleep-timer picker, opened from the icon beside the track title. Shows
 * the live countdown (to the second) or the end-of-track status (if armed), then the preset
 * durations, a Custom entry, End of Track, and — only while a timer is
 * running — a Cancel row.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SleepTimerSheet(
    currentState: SleepTimerController.State,
    onSelectMinutes: (Int) -> Unit,
    onSelectEndOfTrack: () -> Unit,
    onSelectCustom: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    sheetState: androidx.compose.material3.SheetState,
) {
    val extendedColors = com.stash.core.ui.theme.StashTheme.extendedColors
    StashModalBottomSheet(
        tvScrolls = true,
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = extendedColors.elevatedSurface,
        // Its bars follow the sheet, not Material's grey content colour: no white strip in dark.
        properties = com.stash.core.ui.components.sheetBarsFollow(extendedColors.elevatedSurface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 36.dp),
        ) {
            Text(
                text = stringResource(R.string.np_sleep_title),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                modifier = Modifier
                    .padding(bottom = 20.dp)
                    .align(Alignment.CenterHorizontally),
            )

            when (currentState) {
                is SleepTimerController.State.Countdown -> {
                    // Live, to the second, while the sheet is open (it used to be worked out once,
                    // when the sheet opened, and sat still).
                    val remainingMs = rememberSleepTimerRemainingMs(currentState, everySecond = true) ?: 0L
                    val resources = androidx.compose.ui.platform.LocalResources.current
                    val spoken = resources.getString(R.string.np_sleep_pauses_in, sleepTimerSpoken(remainingMs, withSeconds = true, resources = resources))
                    Text(
                        text = resources.getString(R.string.np_sleep_pauses_in, sleepTimerClock(remainingMs)),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .padding(bottom = 12.dp)
                            // "22 minutes 41 seconds", not a "22:41" read as a time of day.
                            .semantics { contentDescription = spoken },
                    )
                }
                SleepTimerController.State.EndOfTrack -> Text(
                    text = stringResource(R.string.np_sleep_end_of_track_note),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
                SleepTimerController.State.Off -> Unit
            }

            listOf(15, 30, 45, 60, 120, 180).forEach { minutes ->
                SheetOptionRow(
                    icon = Icons.Default.Timer,
                    label = stringResource(R.string.np_sleep_minutes_option, minutes),
                    onClick = { onSelectMinutes(minutes) },
                )
                Spacer(Modifier.height(8.dp))
            }
            SheetOptionRow(icon = Icons.Default.Edit, label = stringResource(R.string.np_sleep_custom), onClick = onSelectCustom)
            Spacer(Modifier.height(8.dp))
            SheetOptionRow(icon = Icons.Default.Bedtime, label = stringResource(R.string.np_sleep_end_of_track_option), onClick = onSelectEndOfTrack)

            if (currentState != SleepTimerController.State.Off) {
                Spacer(Modifier.height(8.dp))
                SheetOptionRow(
                    icon = Icons.Default.Close,
                    label = stringResource(R.string.np_sleep_cancel_timer),
                    onClick = onCancel,
                )
            }
        }
    }
}

/** Plain numeric-minutes entry, reached via the sheet's "Custom" row. */
@Composable
private fun CustomSleepTimerDialog(
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var minutesText by remember { mutableStateOf("") }
    val parsedMinutes = minutesText.toIntOrNull()
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.np_sleep_custom_title)) },
        text = {
            androidx.compose.material3.OutlinedTextField(
                value = minutesText,
                onValueChange = { if (it.all(Char::isDigit)) minutesText = it },
                label = { Text(stringResource(R.string.np_sleep_minutes_label)) },
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                ),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { parsedMinutes?.let(onConfirm) },
                enabled = parsedMinutes != null && parsedMinutes > 0,
            ) {
                Text(stringResource(R.string.listen_start))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cast_cancel)) }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SpeedSheet(
    currentSpeed: Float,
    onSelect: (Float) -> Unit,
    onCustom: () -> Unit,
    onDismiss: () -> Unit,
    sheetState: androidx.compose.material3.SheetState,
    /** Tuning's reference, or null to leave its row out (no engine on this phone). */
    tuningHz: Float? = null,
    onTuningSelect: (Float) -> Unit = {},
    onTuningCustom: () -> Unit = {},
    /** What Tuning did to the playing song, under the chips. */
    songTuningLine: SongTuningLine = SongTuningLine.None,
    /** "Measure again", or null when the song has no file on this phone to measure. */
    onMeasureAgain: (() -> Unit)? = null,
    measuringTuning: Boolean = false,
    /** What the output measures as, a few seconds into a retuned song. */
    outputTuningLine: OutputTuningLine? = null,
) {
    val extendedColors = com.stash.core.ui.theme.StashTheme.extendedColors
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = extendedColors.elevatedSurface,
        // Its bars follow the sheet, not Material's grey content colour: no white strip in dark.
        properties = com.stash.core.ui.components.sheetBarsFollow(extendedColors.elevatedSurface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(androidx.compose.foundation.rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 36.dp),
        ) {
            val resources = androidx.compose.ui.platform.LocalResources.current
            Text(
                text = androidx.compose.ui.res.stringResource(R.string.np_action_playback_speed),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                modifier = Modifier
                    .padding(bottom = 4.dp)
                    .align(Alignment.CenterHorizontally),
            )
            Text(
                text = speedLabel(currentSpeed, resources),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(bottom = 16.dp)
                    .align(Alignment.CenterHorizontally),
            )

            // Four to a row when every label fits, else two: one line per chip at any font size.
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val labelStyle = MaterialTheme.typography.labelMedium
                val measurer = androidx.compose.ui.text.rememberTextMeasurer()
                val density = androidx.compose.ui.platform.LocalDensity.current
                val widestLabelPx = remember(labelStyle, density, resources) {
                    SpeedPresets.maxOf { measurer.measure(speedLabel(it, resources), labelStyle, maxLines = 1).size.width }
                }
                val columns = with(density) {
                    speedPresetColumns(
                        rowWidthPx = constraints.maxWidth,
                        widestChipPx = widestLabelPx + SpeedChipLabelInset.roundToPx(),
                        gapPx = 8.dp.roundToPx(),
                    )
                }
                Column {
                    SpeedPresets.chunked(columns).forEach { rowSpeeds ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowSpeeds.forEach { s ->
                                FilterChip(
                                    selected = currentSpeed == s,
                                    onClick = { onSelect(s) },
                                    label = {
                                        Text(
                                            text = speedLabel(s, resources),
                                            style = labelStyle,
                                            modifier = Modifier.fillMaxWidth(),
                                            textAlign = TextAlign.Center,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    },
                                    colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    ),
                                    modifier = Modifier.weight(1f).tvChipRing(),
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }

            Spacer(Modifier.height(4.dp))
            SheetOptionRow(icon = Icons.Default.Edit, label = stringResource(R.string.np_sleep_custom), onClick = onCustom)

            if (tuningHz != null) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = tuningHeading(tuningHz),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                TuningChips(tuningHz = tuningHz, onSelect = onTuningSelect, onCustom = onTuningCustom)
                val songText = songTuningText(songTuningLine)
                if (songText != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = songText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (outputTuningLine != null) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = outputTuningText(outputTuningLine),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (outputTuningLine.onTarget) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (onMeasureAgain != null) {
                        TextButton(
                            onClick = onMeasureAgain,
                            enabled = !measuringTuning,
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                        ) {
                            Text(
                                androidx.compose.ui.res.stringResource(
                                    if (measuringTuning) R.string.np_tuning_measuring else R.string.np_tuning_measure_again,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Tuning's chips in the speed sheet: 440 · 432 · 444 · Custom. A value off that list selects
 * Custom and shows on it ("431.5"); Custom opens the exact-Hz entry. Four to a row when every
 * label fits, else two, like the speed presets.
 */
@Composable
private fun TuningChips(tuningHz: Float, onSelect: (Float) -> Unit, onCustom: () -> Unit) {
    val locale = tuningLocale()
    val customWord = androidx.compose.ui.res.stringResource(R.string.np_tuning_custom)
    val custom = tuningHz !in com.stash.core.model.TuningMath.QUICK_PRESETS
    val labels = com.stash.core.model.TuningMath.QUICK_PRESETS.map { com.stash.core.model.TuningMath.number(it, locale) } +
        (if (custom) com.stash.core.model.TuningMath.number(tuningHz, locale) else customWord)
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val labelStyle = MaterialTheme.typography.labelMedium
        val measurer = androidx.compose.ui.text.rememberTextMeasurer()
        val density = androidx.compose.ui.platform.LocalDensity.current
        val widestLabelPx = remember(labelStyle, density, labels) {
            (labels + customWord).maxOf { measurer.measure(it, labelStyle, maxLines = 1).size.width }
        }
        val columns = with(density) {
            speedPresetColumns(
                rowWidthPx = constraints.maxWidth,
                widestChipPx = widestLabelPx + SpeedChipLabelInset.roundToPx(),
                gapPx = 8.dp.roundToPx(),
            )
        }
        Column {
            labels.indices.chunked(columns).forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    row.forEach { i ->
                        val isCustom = i == labels.lastIndex
                        FilterChip(
                            selected = if (isCustom) custom else tuningHz == com.stash.core.model.TuningMath.QUICK_PRESETS[i],
                            onClick = { if (isCustom) onCustom() else onSelect(com.stash.core.model.TuningMath.QUICK_PRESETS[i]) },
                            label = {
                                Text(
                                    text = labels[i],
                                    style = labelStyle,
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            },
                            colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            ),
                            modifier = Modifier.weight(1f).tvChipRing(),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

/**
 * Exact Tuning entry, from the speed sheet's Custom chip: the same field rules and words as
 * Settings' (any script's digits, one decimal at most, the range's ends said before Set, anything
 * that isn't a number refused).
 */
@Composable
private fun CustomTuningDialog(
    initial: Float,
    onConfirm: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    val math = com.stash.core.model.TuningMath
    val locale = tuningLocale()
    var text by androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf(if (math.isRetuned(initial)) math.number(initial, locale) else "")
    }
    val entry = math.parse(text)
    val value = (entry as? com.stash.core.model.TuningMath.Entry.Value)?.hz
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(androidx.compose.ui.res.stringResource(R.string.np_tuning_custom_title)) },
        text = {
            androidx.compose.material3.OutlinedTextField(
                value = text,
                onValueChange = { new -> math.hzInput(new)?.let { text = it } },
                label = { Text(androidx.compose.ui.res.stringResource(R.string.np_tuning_exact_label)) },
                suffix = { Text(androidx.compose.ui.res.stringResource(R.string.np_tuning_hz_suffix)) },
                singleLine = true,
                isError = entry is com.stash.core.model.TuningMath.Entry.Invalid,
                supportingText = { Text(tuningEntryLine(entry)) },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal,
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = { value?.let(onConfirm) }, enabled = value != null) {
                Text(androidx.compose.ui.res.stringResource(R.string.np_tuning_set))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(androidx.compose.ui.res.stringResource(R.string.np_tuning_cancel)) }
        },
    )
}

/**
 * A FilterChip's label sits inside 8 dp of chip padding and 8 dp of label padding on each side
 * (Material 3's chip layout); the column choice above measures the label plus this.
 */
private val SpeedChipLabelInset = 32.dp

/** Free-form speed entry, reached via the sheet's "Custom" row. */
@Composable
private fun CustomSpeedDialog(
    initial: Float,
    onConfirm: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(if (initial == 1f) "" else formatSpeed(initial).removeSuffix("x")) }
    val parsed = parseCustomSpeed(text)
    val valid = parsed != null
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.np_speed_custom_title)) },
        text = {
            androidx.compose.material3.OutlinedTextField(
                value = text,
                onValueChange = { new -> customSpeedInput(new)?.let { text = it } },
                label = { Text(stringResource(R.string.np_speed_custom_label)) },
                suffix = { Text(stringResource(R.string.np_speed_suffix_x)) },
                singleLine = true,
                isError = text.isNotEmpty() && !valid,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal,
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = { parsed?.let(onConfirm) }, enabled = valid) { Text(stringResource(R.string.np_tuning_set)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cast_cancel)) } },
    )
}

@androidx.compose.ui.tooling.preview.Preview(
    name = "QualityLine — streaming",
    showBackground = true,
    backgroundColor = 0xFF101012,
)
@Composable
private fun PreviewQualityLineStreaming() {
    com.stash.core.ui.theme.StashTheme {
        QualityLine(
            qualityText = "OPUS \u00B7 160 kbps",
            isStreaming = true,
        )
    }
}

@androidx.compose.ui.tooling.preview.Preview(
    name = "QualityLine — local",
    showBackground = true,
    backgroundColor = 0xFF101012,
)
@Composable
private fun PreviewQualityLineLocal() {
    com.stash.core.ui.theme.StashTheme {
        QualityLine(
            qualityText = "FLAC \u00B7 24-bit/96.0 kHz \u00B7 4233 kbps",
            isStreaming = false,
        )
    }
}

/** Lyrics mode's header cover radius (CompactCover's clip), for the travelling cover to land on. */
private const val CompactCoverCornerDp = 8f

/**
 * The ambient, under the player sheet: composed only while the sheet is above MINI (parked at
 * MINI its orbit animations would tick for nothing), fading in over 10..70 % of the opening. Its
 * own recompose scope, so composing it never recomposes the screen. Without a sheet: always there.
 */
@Composable
private fun SheetAmbient(sheet: PlayerSheetState?, content: @Composable (Modifier) -> Unit) {
    if (sheet == null) {
        content(Modifier.fillMaxSize())
        return
    }
    val shown by remember(sheet) { androidx.compose.runtime.derivedStateOf { sheet.progress > 0f } }
    if (!shown) return
    content(
        Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = PlayerSheetMath.ambientAlpha(sheet.progress) },
    )
}

/**
 * The title's endless marquee, only while the player sheet shows Now Playing: parked under the
 * mini player (composed but not placed) the marquee's frame loop kept running with nothing on
 * screen. It starts again from the title's beginning on each opening. Never with motion still
 * (Remove animations, or Battery Saver): the title then ends in "…" instead (see [TitleLine]).
 */
@Composable
private fun Modifier.marqueeWhileShown(): Modifier =
    if (com.stash.feature.nowplaying.ui.LocalNowPlayingShown.current &&
        !com.stash.feature.nowplaying.ui.rememberNpLoopsStill()
    ) basicMarquee(
        iterations = Int.MAX_VALUE,
        // Compose's default 1.2 s pause between loops plus 2 s (owner, 2026-10-22).
        repeatDelayMillis = 3_200,
    ) else this
