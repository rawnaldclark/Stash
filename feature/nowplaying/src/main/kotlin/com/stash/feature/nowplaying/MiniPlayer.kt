package com.stash.feature.nowplaying

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.stash.core.common.primaryArtist
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.model.RepeatMode
import com.stash.core.model.shownArt
import com.stash.core.model.shownArtist
import com.stash.core.model.shownTitle
import com.stash.core.ui.ambient.LocalAlbumChrome
import com.stash.core.ui.caratulas.CaratulasTransitionBox
import com.stash.core.ui.components.LocalListenTogetherRole
import com.stash.core.ui.components.chromeGlass
import com.stash.core.ui.components.motion.pressScale
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.components.tvInnerButtons
import com.stash.feature.nowplaying.listen.ListenTogetherViewModel
import com.stash.feature.nowplaying.listen.MiniSessionFaces
import com.stash.feature.nowplaying.ui.hasNextInQueue
import com.stash.feature.nowplaying.ui.hasPreviousInQueue
import com.stash.feature.nowplaying.ui.rememberSwipeToSkip
import com.stash.feature.nowplaying.sheet.PlayerSheetMath
import com.stash.feature.nowplaying.sheet.PlayerSheetState
import com.stash.feature.nowplaying.sheet.playerSheetDrag
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.toSize

/*
 * The glass mini player, a port of the web player's phone mini player (stash-web
 * player/src/lib/ui/MiniPlayer.svelte, shell.css `.mini*`): a 60dp frosted card (taller with large text) floating 8dp above
 * the tab bar with 8dp side margins and a 12dp radius; cover 44 (r6) | title / artist | queue 36 |
 * play 40 (filled with the album's accent, its onAccent ink on top) | next 36, 10dp apart; a 2dp
 * progress line in the accent along the top edge. The colours come from the app-wide album colour
 * (LocalAlbumChrome), so they follow the song from any screen, Now Playing open or not, and are the
 * very colours Now Playing's play button wears: opening the player never shifts the shade.
 */

/** shell.css `.mini`: height 60, radius 12, 8 px from the tab bar and the sides. */
private val MiniHeight = 60.dp

/** The title (600 14/18) and the line under it (400 12/16). */
private val TitleSize = 14.sp
private val TitleLine = 18.sp
private val UnderSize = 12.sp
private val UnderLine = 16.sp

/**
 * The card's height: 60dp, and with large text as much more as its two lines need between the 8dp above and below (at the
 * largest size the artist's name was cut in half). A line grows with its letters, which a phone set to large text may
 * make grow less than twice, so it is counted from their size.
 */
internal fun miniPlayerHeight(density: Density): Dp = with(density) {
    val lines = TitleSize.toDp() * (TitleLine.value / TitleSize.value) + UnderSize.toDp() * (UnderLine.value / UnderSize.value)
    maxOf(MiniHeight, lines + 16.dp)
}
private val MiniShape = RoundedCornerShape(12.dp)
val MiniPlayerMargin = 8.dp

/** box-shadow: 0 16px 32px -12px rgb(0 0 0 / .5). */
private val MiniShadow = Shadow(
    radius = 32.dp,
    spread = (-12).dp,
    color = Color.Black.copy(alpha = 0.5f),
    offset = DpOffset(0.dp, 16.dp),
)

/**
 * Compact glass player floating above the tab bar.
 *
 * Shows the cover, title and artist, the queue (hidden in a Listen Together room, as the queue is
 * on Now Playing), play/pause (a spinner while the song resolves or buffers) and skip next (an
 * empty slot for a Listen Together listener). Slides in and out with the current track. Tapping
 * anywhere else opens Now Playing; pressing scales the card to 0.97. Swiping the song (cover, title
 * and artist) sideways skips to the next or previous song, as on Now Playing's art; TalkBack gets
 * Previous as an action on the card (Next is the button).
 *
 * With a [sheet] the card is the player sheet's handle: a vertical drag on it opens Now Playing
 * with the finger (see playerSheetDrag), it reports where it sits so the sheet grows from it, and
 * as the sheet opens its content fades out and its cover hands over to the travelling one.
 *
 * @param onExpand Opens Now Playing.
 * @param onOpenQueue Opens the queue sheet over the current screen.
 * @param modifier Standard Compose [Modifier] for the floating card's slot.
 * @param sheet The player sheet this card opens; null for a plain card.
 * @param viewModel The activity-scoped [NowPlayingViewModel] provided by Hilt.
 */
@Composable
fun MiniPlayer(
    onExpand: () -> Unit,
    onOpenQueue: () -> Unit,
    modifier: Modifier = Modifier,
    sheet: PlayerSheetState? = null,
    viewModel: NowPlayingViewModel = hiltViewModel(),
    listen: ListenTogetherViewModel = hiltViewModel(),
    cast: com.stash.feature.nowplaying.cast.CastViewModel = hiltViewModel(),
    session: com.stash.feature.nowplaying.session.SessionRoomViewModel = hiltViewModel(),
    onOpenRadio: () -> Unit = {},
    caratulas: CaratulasTransitionViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    uiState.broadcast?.let { live ->
        Row(
            modifier.fillMaxWidth().padding(start = MiniPlayerMargin, end = MiniPlayerMargin, bottom = MiniPlayerMargin)
                .height(MiniHeight).clip(MiniShape).chromeGlass(MiniShape)
                .clickable(role = Role.Button, onClick = onOpenRadio).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(com.stash.core.ui.icons.RadioSignal.Icon, null, tint = LocalAlbumChrome.current.selectedTab)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(live.nowPlaying ?: live.station, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    when {
                        live.failed -> stringResource(R.string.live_radio_failed_short)
                        uiState.isBuffering -> stringResource(R.string.live_radio_connecting)
                        live.nowPlaying != null -> live.station
                        else -> stringResource(R.string.live_radio_title)
                    },
                    style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (!live.failed) MiniIconButton(onClick = viewModel::onPlayPauseClick) {
                Icon(
                    if (uiState.playWhenReady) Icons.Default.Pause else Icons.Default.PlayArrow,
                    stringResource(if (uiState.playWhenReady) R.string.live_radio_pause else R.string.live_radio_resume),
                )
            }
            MiniIconButton(onClick = viewModel::stopBroadcast) {
                Icon(Icons.Default.Close, stringResource(R.string.live_radio_stop))
            }
        }
        return
    }
    // Where the music plays (Remote v2 §3): a speaker or a browser shows as a line under the title; a tap opens Play on.
    val playOn by cast.playOn.collectAsStateWithLifecycle()
    var showPlayOn by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    if (showPlayOn) com.stash.feature.nowplaying.cast.CastSheet(viewModel = cast, onDismiss = { showPlayOn = false })
    // Kept as a State and read only inside drawBehind below: the progress line redraws per
    // 250ms tick without recomposing the card (which shows on every screen).
    val position = viewModel.positionMs.collectAsStateWithLifecycle()
    val together by listen.state.collectAsStateWithLifecycle()
    val room = together as? ListenTogetherState.InRoom
    // Sessions: the card says whose session it is, and that it's live or private; a listener's close leaves.
    val sessionState by session.state.collectAsStateWithLifecycle()
    val chrome = LocalAlbumChrome.current
    // The cover hand-over: the global transition over its own fixed duration, firing on every
    // track change — manual or automatic, playing or paused — while the master and the in-app
    // switch allow it (CaratulasTransitionViewModel). Nothing of the crossfade reaches here.
    val caratulasRuntime by caratulas.state.collectAsStateWithLifecycle()

    AnimatedVisibility(
        visible = uiState.hasTrack,
        enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
    ) {
        val press = remember { MutableInteractionSource() }
        val prevSongLabel = stringResource(R.string.remote_cd_prev)
        val track = uiState.currentTrack
        // Swipe the song sideways to skip, with Now Playing's art threshold (rememberSwipeToSkip).
        // A listener can't skip the room's song; a host's skips go to the room, which decides.
        val isListener = LocalListenTogetherRole.current.isGuest
        val repeatAll = uiState.repeatMode == RepeatMode.ALL
        val canNext = room != null || hasNextInQueue(uiState.queueSongsBefore + uiState.queue.size + uiState.queueSongsAfter, uiState.queueSongsBefore + uiState.currentIndex, repeatAll)
        val canPrevious = room != null || hasPreviousInQueue(uiState.queueSongsBefore + uiState.queue.size + uiState.queueSongsAfter, uiState.queueSongsBefore + uiState.currentIndex, repeatAll)
        val swipe = rememberSwipeToSkip(
            trackKey = track?.let { it.id to uiState.currentIndex },
            enabled = track != null && !isListener,
            canNext = canNext,
            canPrevious = canPrevious,
            onNext = viewModel::onSkipNext,
            onPrevious = viewModel::onSwipePrevious,
        )
        if (sheet != null) {
            // Gone (no song, selection mode): the sheet falls back to where the card would be.
            DisposableEffect(sheet) { onDispose { sheet.miniCardRect = null } }
        }
        Box(
            modifier = modifier
                .fillMaxWidth()
                .padding(start = MiniPlayerMargin, end = MiniPlayerMargin, bottom = MiniPlayerMargin)
                .then(
                    if (sheet == null) {
                        Modifier
                    } else {
                        Modifier
                            // The card at rest (before the press scale and the dip below): the
                            // rect the sheet's card grows from.
                            .onGloballyPositioned { sheet.miniCardRect = Rect(it.positionInRoot(), it.size.toSize()) }
                            // Below MINI (the drag's rubber band, the landing's bounce) the card dips.
                            .graphicsLayer {
                                translationY = PlayerSheetMath.miniDipPx(sheet.progress, sheet.travelPx(), density)
                            }
                            .playerSheetDrag(sheet)
                    },
                )
                .pressScale(press, ringOnIt = MiniShape)
                .dropShadow(MiniShape, MiniShadow)
                .chromeGlass(MiniShape)
                .tvInnerButtons()
                .clickable(interactionSource = press, indication = ripple(), onClick = onExpand)
                // The swipe's TalkBack equivalent. Next already has its button; Previous has none.
                .semantics {
                    if (!isListener && canPrevious) {
                        customActions = listOf(
                            CustomAccessibilityAction(prevSongLabel) { viewModel.onSwipePrevious(); true },
                        )
                    }
                }
                .height(miniPlayerHeight(LocalDensity.current)),
        ) {
            // The 2dp progress line along the top edge (clipped to the card's corners by the glass),
            // drawn in the draw phase so the album colour's crossfade only redraws it.
            val contentLayer = if (sheet == null) Modifier else Modifier.graphicsLayer {
                alpha = PlayerSheetMath.miniContentAlpha(sheet.progress)
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .then(contentLayer)
                    .drawBehind {
                        val fraction = progressFraction(position.value, uiState.durationMs)
                        drawRect(color = chrome.accent, size = Size(size.width * fraction, size.height))
                    },
            )

            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .then(contentLayer)
                    // end 4 + the next slot's 6dp of spare width = the web's 10dp to the icon. 6 over and under: the
                    // controls' 48dp slots fit whole (they were squeezed to 44, and a TV's ring round them to an oval).
                    // The 44dp cover stands in the middle of that, 8dp in, as before.
                    .padding(start = 8.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // The song: cover, title and artist. It takes the swipe and moves with it, clipped
                // to its own slot; the controls stay put, so a swipe can't start on play/pause, and
                // a tap here still opens Now Playing (the drag claims only a sideways move past
                // touch slop).
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .then(swipe.gesture)
                        .clipToBounds(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(swipe.content),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        val artModel = track?.shownArt
                        val coverShape = RoundedCornerShape(6.dp)
                        // Hidden while the sheet is open: the travelling cover is it, in flight.
                        val artLayer = if (sheet == null) Modifier else Modifier.graphicsLayer {
                            // Kept until the traveller has something to draw (a cold cache).
                            alpha = if (sheet.travellerReady) PlayerSheetMath.miniArtAlpha(sheet.progress) else 1f
                        }
                        if (artModel != null) {
                            val context = LocalContext.current
                            // The cover hand-over (rama `transiciones`): the old cover and the new one
                            // trade places with the global transition, over the hand-over's own
                            // fixed duration, whenever the track changes — playing or paused;
                            // with the switches off the swap is the plain one, as before.
                            CaratulasTransitionBox(
                                target = artModel,
                                transition = caratulasRuntime.transition,
                                durationMs = caratulasRuntime.durationMs,
                                active = caratulasRuntime.active,
                                modifier = Modifier
                                    .size(MiniArtSize)
                                    .then(artLayer)
                                    .clip(coverShape),
                            ) { key ->
                                // Remembered per cover: a fresh request each recomposition makes Coil
                                // treat it as a new load. Cached under the plain path/URL: the travelling
                                // cover (and Now Playing's big one) show this bitmap as their placeholder
                                // while theirs decodes.
                                val artRequest = remember(key) {
                                    ImageRequest.Builder(context)
                                        .data(key)
                                        .memoryCacheKey(key as? String)
                                        .build()
                                }
                                AsyncImage(
                                    model = artRequest,
                                    contentDescription = stringResource(R.string.np_cd_album_art),
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        } else {
                            Box(
                                Modifier
                                    .size(MiniArtSize)
                                    .then(artLayer)
                                    .clip(coverShape)
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MusicNote,
                                    contentDescription = null,
                                    modifier = Modifier.size(22.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        // Title (600 14) and artist (400 12, --wp-text-2).
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            // primaryArtist() collapses collaboration credits
                            // ("Metro Boomin, Travis Scott" → "Metro Boomin").
                            // remember keeps the split off the hot path: this
                            // composable recomposes on every progress tick.
                            val artist = remember(track?.shownArtist) { track?.shownArtist?.primaryArtist() }
                            val playOnLine = com.stash.feature.nowplaying.cast.playOnLine(playOn)
                            Text(
                                // Playing elsewhere, the artist joins the title ("Pink + White · Frank Ocean") so the
                                // device line fits the card's two lines.
                                text = if (playOnLine == null || artist.isNullOrBlank()) {
                                    androidx.compose.ui.text.AnnotatedString(track?.shownTitle ?: "")
                                } else {
                                    androidx.compose.ui.text.buildAnnotatedString {
                                        append(track?.shownTitle ?: "")
                                        withStyle(
                                            androidx.compose.ui.text.SpanStyle(
                                                fontWeight = FontWeight.Normal,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            ),
                                        ) { append(" · $artist") }
                                    }
                                },
                                style = MaterialTheme.typography.bodyMedium.copy(fontSize = TitleSize, lineHeight = TitleLine),
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (room != null && room.session == null) {
                                // A private one: "Rawn's session" behind a lock, with the faces beside it.
                                androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Default.Lock,
                                        contentDescription = androidx.compose.ui.res.stringResource(R.string.private_unnamed),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(11.dp),
                                    )
                                    Spacer(Modifier.size(4.dp))
                                    Text(
                                        text = com.stash.feature.nowplaying.session.privateSessionName(room),
                                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            } else if (room != null) {
                                // "● Maya's Desk Radio · LIVE · 14" (UX spec 2026-11-20 §4.6): the room carries on here.
                                val listeners = room.session?.listeners ?: 0
                                val name = sessionState.station?.name ?: androidx.compose.ui.res.stringResource(R.string.room_station)
                                androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(6.dp).background(com.stash.feature.nowplaying.session.LiveRed, CircleShape))
                                    Spacer(Modifier.size(5.dp))
                                    Text(
                                        text = if (listeners > 0) {
                                            androidx.compose.ui.res.stringResource(R.string.mini_session_live_count, name, listeners)
                                        } else {
                                            androidx.compose.ui.res.stringResource(R.string.mini_session_live, name)
                                        },
                                        style = MaterialTheme.typography.bodySmall.copy(fontSize = UnderSize, lineHeight = UnderLine),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            } else if (playOnLine != null) {
                                // "Chrome on Windows" in the accent, as Spotify's device line; a tap opens Play on.
                                androidx.compose.foundation.layout.Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.tvFocusRingAround().clickable(onClick = { showPlayOn = true }),
                                ) {
                                    Icon(
                                        Icons.Default.CastConnected,
                                        contentDescription = null,
                                        tint = chrome.accent,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Spacer(Modifier.size(4.dp))
                                    Text(
                                        text = playOn.playingOn?.takeIf { playOn.browser?.link == com.stash.core.media.cast.WebCastRemote.Link.READY || playOn.browser == null } ?: playOnLine,
                                        style = MaterialTheme.typography.bodySmall.copy(fontSize = UnderSize, lineHeight = UnderLine),
                                        color = chrome.accent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            } else {
                                Text(
                                    text = artist ?: "",
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = UnderSize, lineHeight = UnderLine),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                // A private session's faces: a few friends. A station's crowd is a number, and leaves the room to the title.
                room?.takeIf { it.session == null }?.let { MiniSessionFaces(it) }

                // The controls keep the web's visual sizes (36 / 40 / 36, 10dp apart) inside 48dp
                // touch slots set edge to edge: half a slot's spare width on each side makes the
                // same 10dp visual gap, so the targets meet but never overlap.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Up next: the queue sheet over this screen. Hidden in a session,
                    // where the queue is the room's (as on Now Playing).
                    if (room == null) {
                        MiniIconButton(onClick = onOpenQueue) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                                contentDescription = stringResource(R.string.np_mini_up_next),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }

                    // Play / pause: a 40dp circle in the album's vibrant colour, its ink on top;
                    // a spinner while the track is still resolving/buffering (e.g. a slow
                    // YouTube-fallback resolve). One button to TalkBack: its action, and its state.
                    // It stays ENABLED while buffering and keys on playWhenReady, so a stalled
                    // stream can be paused from any screen (it used to be disabled while loading,
                    // which left no in-app way to stop a stream that was about to start).
                    val playPress = remember { MutableInteractionSource() }
                    val wantsToPlay = uiState.playWhenReady || uiState.isPlaying
                    val loading = uiState.isBuffering && wantsToPlay
                    val playAction = stringResource(if (wantsToPlay) R.string.remote_cd_pause else R.string.remote_cd_play)
                    val playState = stringResource(
                        when {
                            loading -> R.string.np_mini_loading
                            uiState.isPlaying -> R.string.np_mini_playing
                            else -> R.string.np_mini_paused
                        },
                    )
                    Box(
                        modifier = Modifier
                            .size(MiniTouchTarget)
                            .tvFocusRing(CircleShape)
                            .clickable(
                                interactionSource = playPress,
                                indication = null,
                                role = Role.Button,
                                onClick = viewModel::onPlayPauseClick,
                            )
                            .semantics {
                                contentDescription = playAction
                                stateDescription = playState
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                // The slot has the ring.
                                .pressScale(playPress, ring = false)
                                .clip(CircleShape)
                                .drawBehind { drawRect(chrome.accent) }
                                .indication(playPress, ripple(color = chrome.onAccent)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (loading) {
                                CircularProgressIndicator(
                                    color = chrome.onAccent,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(20.dp),
                                )
                            } else {
                                Icon(
                                    imageVector = if (wantsToPlay) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    tint = chrome.onAccent,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        }
                    }

                    // Skip next. A listener can't skip the room's song: the slot stays, so play/pause doesn't move
                    // when the host role changes hands.
                    if (room?.isHost == false) {
                        // A listener's close: Leave, with the room's rule (a station's sheet after 2 minutes or more).
                        MiniIconButton(onClick = session::leave) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = androidx.compose.ui.res.stringResource(R.string.room_leave),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    } else if (LocalListenTogetherRole.current.isGuest) {
                        Spacer(Modifier.size(MiniTouchTarget))
                    } else {
                        MiniIconButton(onClick = viewModel::onSkipNext) {
                            Icon(
                                imageVector = Icons.Default.SkipNext,
                                contentDescription = stringResource(R.string.np_cd_next),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The cover, 8dp in from the card's left and centred in its height (PlayerSheetState.miniArtRect assumes both). */
private val MiniArtSize = 44.dp

/** The minimum touch target for every mini player control (Material's 48dp). */
private val MiniTouchTarget = 48.dp

/**
 * shell.css `.mini-ib`: a 36dp round icon button (its ripple), in a 48dp touch slot. The icon's
 * contentDescription names it; the slot is announced as a button.
 */
@Composable
private fun MiniIconButton(onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .size(MiniTouchTarget)
            .tvFocusRing(CircleShape)
            .clickable(
                interactionSource = null,
                indication = ripple(bounded = false, radius = 18.dp),
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) { content() }
}
