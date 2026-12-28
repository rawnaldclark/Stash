package com.stash.feature.nowplaying.session

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.model.listen.ServerMessage
import com.stash.core.model.share.ShareConfig
import com.stash.core.ui.ambient.rememberReducedMotion
import com.stash.core.ui.components.tvFocusRing
import com.stash.feature.nowplaying.R
import com.stash.feature.nowplaying.sheet.PlayerSheetAnchor
import com.stash.feature.nowplaying.sheet.PlayerSheetState
import com.stash.feature.nowplaying.ui.npInk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow

/*
 * A station's session on Now Playing (the pull-up room, the owner's pick of 2026-12-14). The player stays the
 * player: its cover, title, heart, progress and lyrics are its own. The session adds four things, each drawn here
 * and placed by NowPlayingScreen:
 *
 *  - SessionTopBar, in the top row's place: collapse, the station with LIVE and what the room is doing, the menu.
 *  - SessionGuestControls, in the transport's place for a listener: pause, and the wide button that asks.
 *  - SessionLayer, over the player: the reactions rising over the cover, and the room as a panel at the foot.
 *  - SessionSheets, beside the player's own sheets: everything the room opens.
 *
 * SessionUiState is what they share: where the panel is and which sheet is up. What each shows is decided by the
 * rules in SessionPlayerUi, which are unit-tested; nothing here decides.
 */

// ── What the session's pieces share ──────────────────────────────────────────

/** Where the room's panel is and which of the room's sheets is up. One for Now Playing, kept across a session. */
@Stable
internal class SessionUiState(val panel: RoomPanelState) {
    var songCard by mutableStateOf(false)
    var deck by mutableStateOf(false)
    var request by mutableStateOf(false)
    var requests by mutableStateOf(false)
    var everyone by mutableStateOf(false)
    var upNext by mutableStateOf(false)
    var about by mutableStateOf(false)
    var confirmEnd by mutableStateOf(false)
    var activity by mutableStateOf(false)

    /** The wide button beside a listener's pause. */
    fun ask(ask: RoomAsk) {
        when (ask) {
            RoomAsk.REQUEST -> request = true
            RoomAsk.REQUESTS -> requests = true
            RoomAsk.JOIN_DECKS, RoomAsk.DECK_PICK -> deck = true
        }
    }

    /** Back to nothing open: the session ended, or another began. */
    fun reset() {
        panel.reset()
        songCard = false; deck = false; request = false; requests = false; everyone = false
        upNext = false; about = false; confirmEnd = false; activity = false
    }
}

@Composable
internal fun rememberSessionUiState(): SessionUiState {
    val panel = rememberRoomPanelState()
    return remember(panel) { SessionUiState(panel) }
}

/**
 * Keeps [ui] honest with what is around it: nothing stays open across sessions, the room is down again whenever
 * the player comes back up from the mini player, and Back lowers a raised room before anything else (the player's
 * own Back, registered earlier, leaves lyrics and then collapses the player).
 *
 * [session]: the session's code, or null outside one. [sheet]: the player sheet, or null on the route screen.
 */
@Composable
internal fun SessionUiEffects(ui: SessionUiState, session: String?, sheet: PlayerSheetState?) {
    ui.panel.reducedMotion = rememberReducedMotion()
    LaunchedEffect(session) { ui.reset() }
    if (session == null) return
    if (sheet != null) {
        LaunchedEffect(sheet, ui) {
            snapshotFlow { sheet.settledAnchor }.collect { if (it == PlayerSheetAnchor.MINI) ui.panel.reset() }
        }
        DisposableEffect(sheet, ui) {
            // The newest consumer is asked first: this one is registered after the lyrics', so the room goes first.
            val unregister = sheet.registerBackConsumer {
                if (ui.panel.raised) {
                    ui.panel.close()
                    true
                } else {
                    false
                }
            }
            onDispose { unregister() }
        }
    } else {
        BackHandler(enabled = ui.panel.raised) { ui.panel.close() }
    }
}

/**
 * What a save tells the session: the room counts it ("9 saved this", once a person; who saved is never shown) and
 * the recap of the session keeps it. Called when the heart is filled, never when it is emptied.
 */
@Composable
internal fun rememberSessionSaved(life: SessionLifeViewModel = hiltViewModel(), recap: SessionRecapViewModel = hiltViewModel()): () -> Unit =
    remember(life, recap) { { life.saved(); recap.saved() } }

// ── The top bar ──────────────────────────────────────────────────────────────

/**
 * Now Playing's top row in a session: collapse (in lyrics mode, back to the cover: [onDismiss] and
 * [dismissDescription] are the player's), the station's name over LIVE and what the room is doing
 * ([sessionNotice]; the listener count when it is simply live), and the session's menu ([sessionMenu]): Follow,
 * Leave or End session, Share station, About this station, the song's own options and Full art.
 *
 * The same height as the player's own row, so the cover doesn't move when a session starts.
 */
@Composable
internal fun SessionTopBar(
    room: ListenTogetherState.InRoom,
    playing: Boolean,
    hasSong: Boolean,
    fullArt: Boolean?,
    dismissDescription: String,
    onDismiss: () -> Unit,
    ui: SessionUiState,
    onSongOptions: () -> Unit,
    onToggleFullArt: () -> Unit,
    modifier: Modifier = Modifier,
    dismissModifier: Modifier = Modifier,
    viewModel: SessionRoomViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val station = state.station
    val context = LocalContext.current
    val ink = npInk()
    val muted = ink.copy(alpha = 0.66f)
    val notice = sessionNotice(room, playing)
    val listeners = room.session?.listeners ?: 0
    Row(modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onDismiss, modifier = dismissModifier) {
            Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = dismissDescription, tint = ink, modifier = Modifier.size(28.dp))
        }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                station?.name ?: stringResource(R.string.room_station),
                style = MaterialTheme.typography.titleMedium,
                color = ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            // One line, read as one: "LIVE · 14 listening", "LIVE · Last song", "Reconnecting…".
            Row(
                Modifier.semantics(mergeDescendants = true) { },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val onAir = notice?.offAir != true
                Box(Modifier.size(7.dp).background(if (onAir) LiveRed else muted, CircleShape))
                if (onAir) {
                    Text(
                        stringResource(R.string.room_live),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp),
                        color = liveInk(),
                        maxLines = 1,
                    )
                }
                val detail = when (notice) {
                    null -> if (listeners > 0) pluralStringResource(R.plurals.room_listening, listeners, listeners) else stringResource(R.string.room_no_listeners)
                    else -> noticeLine(notice, room)
                }
                Text(
                    if (onAir) "· $detail" else detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
        Box {
            var menu by remember { mutableStateOf(false) }
            IconButton(onClick = { menu = true }) {
                Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.room_menu), tint = ink)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                sessionMenu(room, station, hasSong, fullArt).forEach { item ->
                    when (item) {
                        SessionMenuItem.FOLLOW, SessionMenuItem.UNFOLLOW -> DropdownMenuItem(
                            text = { Text(stringResource(if (item == SessionMenuItem.FOLLOW) R.string.room_follow else R.string.room_following)) },
                            onClick = { menu = false; viewModel.follow() },
                        )
                        SessionMenuItem.END -> DropdownMenuItem(
                            text = { Text(stringResource(R.string.room_end), color = MaterialTheme.colorScheme.error) },
                            onClick = { menu = false; ui.confirmEnd = true },
                        )
                        SessionMenuItem.LEAVE -> DropdownMenuItem(text = { Text(stringResource(R.string.room_leave)) }, onClick = { menu = false; viewModel.leave() })
                        SessionMenuItem.SHARE -> DropdownMenuItem(
                            text = { Text(stringResource(R.string.room_share)) },
                            onClick = {
                                menu = false
                                val text = context.getString(R.string.room_share_text, station?.name ?: context.getString(R.string.room_station), room.url)
                                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                                runCatching { context.startActivity(Intent.createChooser(send, null)) }
                            },
                        )
                        SessionMenuItem.ABOUT -> DropdownMenuItem(text = { Text(stringResource(R.string.room_about)) }, onClick = { menu = false; ui.about = true })
                        SessionMenuItem.SONG_OPTIONS -> DropdownMenuItem(
                            text = { Text(stringResource(R.string.room_song_options)) },
                            onClick = { menu = false; onSongOptions() },
                        )
                        SessionMenuItem.FULL_ART, SessionMenuItem.STANDARD_ART -> DropdownMenuItem(
                            text = { Text(stringResource(if (item == SessionMenuItem.FULL_ART) R.string.room_full_art else R.string.room_standard_art)) },
                            onClick = { menu = false; onToggleFullArt() },
                        )
                    }
                }
            }
        }
    }
}

/** A notice in the top bar's few words. The open room says each in full. */
@Composable
private fun noticeLine(notice: SessionNotice, room: ListenTogetherState.InRoom): String {
    val host = hostName(room) ?: stringResource(R.string.dj_the_host)
    return when (notice) {
        SessionNotice.RECONNECTING -> stringResource(R.string.room_notice_reconnecting)
        SessionNotice.HOST_PAUSED -> stringResource(R.string.room_notice_paused)
        SessionNotice.NOTHING_PLAYING -> stringResource(R.string.room_notice_nothing)
        SessionNotice.UNAVAILABLE -> stringResource(R.string.room_notice_unavailable)
        SessionNotice.WAITING_FOR_HOST -> stringResource(R.string.room_notice_waiting, host)
        SessionNotice.LAST_SONG -> stringResource(R.string.life_last_song)
        SessionNotice.HOST_AWAY -> stringResource(R.string.room_notice_away, host)
    }
}

/** "Lee's pick", under the song's title, while a listener's or a co-host's song plays. Nothing for the host's own. */
@Composable
internal fun SessionPick(room: ListenTogetherState.InRoom, modifier: Modifier = Modifier) {
    val pick = remember(room.track, room.hostId, room.myId, room.members, room.names) { pickOf(room) } ?: return
    PickChip(pick, modifier.padding(top = 6.dp))
}

// ── A listener's controls ────────────────────────────────────────────────────

/** The transport row's height (its 64 dp play button), kept so a change of role moves nothing. */
private val ControlsRow = 64.dp
private val ControlSize = 52.dp

/**
 * A listener's controls, where the host has the transport: pause (their own; the room plays on, and the pill
 * between the times becomes BACK TO LIVE), the wide button that asks ([GuestControls.ask]: Request a song,
 * a co-host's Requests, Join the decks or Your pick), and a co-host's Skip. Skipping and seeking are the host's.
 */
@Composable
internal fun SessionGuestControls(
    controls: GuestControls,
    playing: Boolean,
    buffering: Boolean,
    onPlayPause: () -> Unit,
    ui: SessionUiState,
    modifier: Modifier = Modifier,
    dj: SessionDjViewModel = hiltViewModel(),
) {
    val ink = npInk()
    val outline = ink.copy(alpha = 0.35f)
    Row(modifier.fillMaxWidth().height(ControlsRow), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        IconButton(onClick = onPlayPause, modifier = Modifier.size(ControlSize).clip(CircleShape).border(1.dp, outline, CircleShape)) {
            if (buffering) {
                // Still a button: a slow stream must never lock anyone out of pausing.
                CircularProgressIndicator(color = ink, strokeWidth = 2.5.dp, modifier = Modifier.size(22.dp))
            } else {
                Icon(
                    if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = stringResource(if (playing) R.string.room_pause else R.string.room_play),
                    tint = ink,
                    modifier = Modifier.size(26.dp),
                )
            }
        }
        val label = stringResource(
            when (controls.ask) {
                RoomAsk.REQUEST -> R.string.dj_request_title
                RoomAsk.REQUESTS -> R.string.dj_requests_title
                RoomAsk.JOIN_DECKS -> R.string.decks_join
                RoomAsk.DECK_PICK -> R.string.decks_your_pick
            },
        )
        // The ink's own opposite: dark on the white pill over the ambient, light on the dark one in the light theme.
        val on = MaterialTheme.colorScheme.background
        Row(
            Modifier
                .weight(1f)
                .height(ControlSize)
                .clip(CircleShape)
                .background(ink)
                .tvFocusRing(CircleShape)
                .clickable(role = Role.Button) { ui.ask(controls.ask) }
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (controls.ask != RoomAsk.REQUESTS) {
                Icon(Icons.Rounded.Add, contentDescription = null, tint = on, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text(label, style = MaterialTheme.typography.titleMedium, color = on, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        // A co-host can skip the song: the host's phone does it.
        if (controls.skip) {
            IconButton(onClick = dj::skip, modifier = Modifier.size(ControlSize).clip(CircleShape).border(1.dp, outline, CircleShape)) {
                Icon(Icons.Rounded.SkipNext, contentDescription = stringResource(R.string.dj_skip), tint = ink)
            }
        }
    }
}

// ── The layer over the player ────────────────────────────────────────────────

/**
 * The session over the player, filling Now Playing's root box: the dimmed player behind a raised room (a tap or a
 * pull down lowers it), the reactions rising over the cover, and the room's panel at the foot.
 *
 * [peek]: the closed room's height above the navigation bar ([navInset]), which Now Playing's own layout leaves
 * free at its foot. [coverArea]: the cover's bounds in this box, empty when the cover isn't showing (lyrics).
 * A reaction, a drag of the panel and a new feed line each redraw or recompose only their own part of this layer:
 * nothing here is read by the player's composables.
 */
@Composable
internal fun SessionLayer(
    room: ListenTogetherState.InRoom,
    playing: Boolean,
    ui: SessionUiState,
    peek: Dp,
    navInset: Dp,
    reactions: SharedFlow<ServerMessage.Reaction>,
    animate: Boolean,
    coverArea: () -> Rect,
    onReact: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SessionRoomViewModel = hiltViewModel(),
    life: SessionLifeViewModel = hiltViewModel(),
    recap: SessionRecapViewModel = hiltViewModel(),
) {
    val panel = ui.panel
    val feed by life.feed.collectAsStateWithLifecycle()
    val activity by life.activity.collectAsStateWithLifecycle()
    val greet by life.greet.collectAsStateWithLifecycle()
    val energy by life.energy.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val station = state.station
    // The recap of this session carries the station's name.
    LaunchedEffect(station?.id, station?.name) { station?.let { recap.noteStation(it.id, it.name) } }
    val crowd = remember(room.members, room.hostId, room.session?.cohosts) { crowdOf(room, FLOOR_FITS) }
    val decks = remember(room.decks, room.members, room.hostId, room.myId, room.isHost) { decksUi(room) }
    val sections = roomSections(room, playing, activity.items.size, station)
    // "now", "2 min" on the feed's lines, and how long the newest one stays on the closed room. Fresh with every
    // change of the feed, then every quarter minute.
    val now by produceState(System.currentTimeMillis(), feed) {
        value = System.currentTimeMillis()
        while (true) {
            delay(15_000)
            value = System.currentTimeMillis()
        }
    }
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val lower = stringResource(R.string.room_lower)

    BoxWithConstraints(modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val openHeight = RoomPanelMath.openDp(maxHeight.value, topInset.value, navInset.value, peek.value).dp
        val compact = peek.value < RoomPanelMath.PEEK_DP
        val fontScale = density.fontScale
        SideEffect {
            with(density) {
                panel.travelPx = (openHeight - peek - navInset).toPx()
                panel.restTopPx = (maxHeight - peek - navInset).toPx()
            }
            panel.density = density.density
        }

        // The player behind a raised room: dimmed, and a tap or a pull down on it lowers the room. Drawn from the
        // panel's position, so the dim follows the finger without recomposing.
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind {
                    val f = panel.fraction
                    if (f > 0f) drawRect(Color.Black, alpha = RoomPanelMath.SCRIM_ALPHA * f)
                }
                .then(
                    if (panel.raised) {
                        Modifier
                            .roomPanelDrag(panel)
                            .clickable(interactionSource = null, indication = null, role = Role.Button, onClick = panel::close)
                            .semantics { contentDescription = lower }
                    } else {
                        Modifier
                    },
                ),
        )

        ReactionFloats(
            reactions = reactions,
            animate = animate,
            area = coverArea,
            floor = remember(panel) { PxSource { panel.topPx } },
            modifier = Modifier.fillMaxSize(),
        )

        RoomPanel(
            state = panel,
            openHeight = openHeight,
            navInset = navInset,
            modifier = Modifier.align(Alignment.BottomCenter),
            header = {
                RoomPeek(
                    state = panel,
                    crowd = crowd,
                    myId = room.myId,
                    latest = peekLine(feed, now),
                    waiting = if (sections.requests) room.requests.size else 0,
                    compact = compact,
                    quick = RoomPanelMath.quickFaces(this@BoxWithConstraints.maxWidth.value, fontScale),
                    faces = RoomPanelMath.peekFaces(this@BoxWithConstraints.maxWidth.value, fontScale),
                    wordy = !RoomPanelMath.largeText(fontScale),
                    onReact = onReact,
                )
            },
            body = {
                RoomBody(
                    s = RoomBodyState(room, sections, feed, now, activity, greet, energy, crowd, decks, station),
                    ui = ui,
                    onSay = { phrase ->
                        life.say(phrase)
                        // "Who is this?" also answers the one who asked: the song's card.
                        if (phrase == PHRASE_WHO && room.track != null) ui.songCard = true
                    },
                    onFollow = viewModel::follow,
                )
            },
        )
    }
}

// ── The room's sheets ────────────────────────────────────────────────────────

/**
 * Everything the room opens, each as it was in the old room screen: the song's card, everyone here (the host's
 * Co-host and Boot behind each name), the host's See all, Request a song, the booth's requests (Next, Queue, Pass,
 * Auto-accept, the decks' switch), the decks, Up next, About this station (its vote), and ending the session.
 *
 * Composed beside Now Playing's own sheets, outside the player's full-art colours, so they wear the app's theme.
 */
@Composable
internal fun SessionSheets(
    room: ListenTogetherState.InRoom,
    ui: SessionUiState,
    song: SessionSong,
    onLike: () -> Unit,
    onGoToArtist: () -> Unit,
    onEnd: () -> Unit,
    viewModel: SessionRoomViewModel = hiltViewModel(),
    dj: SessionDjViewModel = hiltViewModel(),
    life: SessionLifeViewModel = hiltViewModel(),
) {
    val answers = answersRequests(room)
    if (ui.deck && !answers) {
        val decks = remember(room.decks, room.members, room.hostId, room.myId, room.isHost) { decksUi(room) }
        if (decks != null) DeckSheet(decks, dj, onDismiss = { ui.deck = false })
    }
    if (ui.songCard) {
        SongCardSheet(
            card = songCard(song.title, song.artist, song.album?.takeIf(String::isNotBlank) ?: room.track?.album),
            art = song.art ?: room.track?.artUrl?.takeIf(ShareConfig::isAllowedCover),
            liked = song.liked,
            // [onLike] tells the room about the save, as the heart beside the title does.
            onSave = { if (song.liked == false) onLike() },
            onGoToArtist = onGoToArtist,
            onDismiss = { ui.songCard = false },
        )
    }
    if (ui.everyone) {
        val crowd = remember(room.members, room.hostId, room.session?.cohosts) { crowdOf(room, FLOOR_FITS) }
        EveryoneSheet(room, crowd, dj, onDismiss = { ui.everyone = false })
    }
    if (ui.activity && room.isHost) {
        val activity by life.activity.collectAsStateWithLifecycle()
        ActivitySheet(activity, onDismiss = { ui.activity = false })
    }
    if (ui.request && !answers) RequestSheet(room, dj, onDismiss = { ui.request = false })
    if (ui.requests && answers) RequestsSheet(room, dj, onDismiss = { ui.requests = false })
    if (ui.upNext) UpNextSheet(room, onDismiss = { ui.upNext = false })
    if (ui.about) {
        val state by viewModel.state.collectAsStateWithLifecycle()
        state.station?.let { AboutStation(it, viewModel, onDismiss = { ui.about = false }) }
    }
    if (ui.confirmEnd && room.isHost) {
        EndSessionDialog(room, onEndNow = onEnd, onLastSong = dj::lastSong, onDismiss = { ui.confirmEnd = false })
    }
}
