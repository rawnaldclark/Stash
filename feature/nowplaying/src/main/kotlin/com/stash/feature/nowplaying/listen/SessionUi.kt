package com.stash.feature.nowplaying.listen

import android.content.res.Resources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.media.listen.SessionEvent
import com.stash.core.model.YouTubeVideoId
import com.stash.core.model.listen.RoomMember
import com.stash.core.model.share.ShareConfig
import com.stash.core.model.share.SharedTrack
import coil3.compose.AsyncImage
import com.stash.core.ui.components.StashSwitch
import com.stash.core.ui.components.personColor
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow

// ── Faces ─────────────────────────────────────────────────────────────────────

// A person's colour (their face, reactions and picks) is core/ui's personColor: Community's cards wear it too.

/** "Maya Lopez" → "ML", "Pixel5" → "P". The room knows names only, so faces are initials. */
internal fun initials(name: String?): String =
    name.orEmpty().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.take(2)
        .joinToString("") { it.first().uppercase() }.ifEmpty { "?" }

/** "Maya", "Maya, Sam", "Maya, Sam +2". */
internal fun nameList(names: List<String>): String = when {
    names.size <= 2 -> names.joinToString(", ")
    else -> "${names[0]}, ${names[1]} +${names.size - 2}"
}

/** A member's name, also for someone who has left (their picks and suggestions still carry their id). */
internal fun ListenTogetherState.InRoom.nameOf(id: String): String? = members.firstOrNull { it.id == id }?.name ?: names[id]

internal val HOST_RING = Color(0xFFFBBF24)
private val FACE_INK = Color(0xFF0D0D18)

@Composable
fun PersonAvatar(memberId: String, name: String?, size: Dp, modifier: Modifier = Modifier, isHost: Boolean = false) {
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(personColor(memberId))
            .border(2.dp, if (isHost) HOST_RING else StashTheme.extendedColors.elevatedSurface, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(initials(name), color = FACE_INK, fontWeight = FontWeight.Bold, fontSize = (size.value * 0.4f).sp)
    }
}

/** Up to [max] faces overlapping, host first, then "+n". */
@Composable
private fun FaceStack(members: List<RoomMember>, hostId: String?, faceSize: Dp = 28.dp, max: Int = 4) {
    val ordered = members.sortedBy { if (it.id == hostId) 0 else 1 }
    val shown = ordered.take(max)
    val step = faceSize * 0.7f
    Box(Modifier.width(faceSize + step * (shown.size - 1).coerceAtLeast(0)).height(faceSize)) {
        shown.forEachIndexed { i, m ->
            PersonAvatar(m.id, m.name, faceSize, Modifier.offset(x = step * i), isHost = m.id == hostId)
        }
    }
    if (ordered.size > max) {
        Text(
            "+${ordered.size - max}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp),
        )
    }
}

// ── The bar on Now Playing ────────────────────────────────────────────────────

internal fun sessionTitle(room: ListenTogetherState.InRoom): String {
    val others = room.members.filter { it.id != room.myId }
    return if (others.isEmpty()) "Waiting for friends to join" else "Listening with ${nameList(others.map { it.name ?: "Someone" })}"
}

/** The bar's second line. This song's trouble outranks who hosts: the faces' amber ring already says that. */
internal fun sessionSubtitle(room: ListenTogetherState.InRoom): String {
    val host = room.members.firstOrNull { it.id == room.hostId }
    val waiting = if (room.isHost) room.suggestions.size else 0
    return when {
        room.reconnecting -> "Reconnecting…"
        room.unavailable -> "This song isn't available to you"
        // The room holds a song until the host's phone has it: why this phone, ready, shows a spinner.
        room.waitingForHost -> "Waiting for ${host?.name ?: "the host"}…"
        room.versionMismatch -> "Your version may be seconds off" // the longer spec wording didn't fit the bar
        waiting > 0 -> if (waiting == 1) "1 suggestion waiting" else "$waiting suggestions waiting"
        room.isHost -> "You're hosting · ${room.members.size} in the room"
        host != null -> "${host.name ?: "Someone"} is hosting"
        else -> "The host will be right back"
    }
}

/** "Listening with Maya, Sam": who's here, who hosts. Tapping it opens the Session sheet. */
@Composable
fun SessionBar(room: ListenTogetherState.InRoom, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val title = sessionTitle(room)
    val waiting = if (room.isHost) room.suggestions.size else 0
    val subtitle = sessionSubtitle(room)
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(shape)
            .background(StashTheme.extendedColors.glassBackground)
            .border(1.dp, StashTheme.extendedColors.glassBorderBright, shape)
            .clickable(onClickLabel = "Open the session", onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FaceStack(room.members, room.hostId)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                // Now Playing's ink, like everything drawn straight on it: white on the dark ground and on Full art,
                // plum-black on the light one. Left to the content colour it was black everywhere, because the player
                // sheet sits outside the app's Scaffold and nothing above it provides one.
                color = com.stash.feature.nowplaying.ui.npInk(),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                // A waiting suggestion needs the host, so it stands out; everything else is quiet.
                color = if (waiting > 0 && !room.reconnecting) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = if (waiting > 0 && !room.reconnecting) FontWeight.SemiBold else null,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The mini player's sign of a session, on every screen: the room's faces, and a dot while a suggestion waits for the host. */
@Composable
internal fun MiniSessionFaces(room: ListenTogetherState.InRoom) {
    val waiting = room.isHost && room.suggestions.isNotEmpty()
    val label = sessionTitle(room) + if (waiting) ", a suggestion is waiting" else ""
    Box(Modifier.clearAndSetSemantics { contentDescription = label }) {
        Row(verticalAlignment = Alignment.CenterVertically) { FaceStack(room.members, room.hostId, faceSize = 22.dp, max = 3) }
        if (waiting) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .size(9.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape)
                    .border(1.5.dp, MaterialTheme.colorScheme.surface, CircleShape),
            )
        }
    }
}

/** "Sam's pick" under the song title while a suggested song plays; nothing for the host's own songs. */
@Composable
fun PickLine(room: ListenTogetherState.InRoom, modifier: Modifier = Modifier) {
    val by = room.track?.addedBy ?: return
    if (by == room.hostId) return
    val name = if (by == room.myId) "Your" else "${room.nameOf(by) ?: "A friend"}'s"
    Row(modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        PersonAvatar(by, room.nameOf(by), 18.dp)
        Spacer(Modifier.width(6.dp))
        Text("$name pick", style = MaterialTheme.typography.labelMedium, color = personColor(by))
    }
}

/**
 * A listener's link to the room, between the progress bar's two times: LIVE while in sync, "Back to live"
 * while paused on this phone (an unplug, a call, or their own pause). Tapping it rejoins. Sized to the
 * time labels, so it costs the screen no height. The words take [ink], the screen's text colour: an album's
 * accent can be as dark as the background behind it.
 */
@Composable
fun LivePill(pausedLocally: Boolean, accent: Color, ink: Color, onRejoin: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(50)
    // labelSmall's own line height: the default text style's 24 sp made the pill a tall row of its own.
    val label = MaterialTheme.typography.labelSmall.copy(color = ink, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp)
    if (pausedLocally) {
        Row(
            modifier
                .clip(shape)
                .border(1.dp, accent, shape)
                .clickable(role = androidx.compose.ui.semantics.Role.Button, onClickLabel = androidx.compose.ui.res.stringResource(R.string.room_rejoin), onClick = onRejoin)
                .padding(horizontal = 10.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Refresh, contentDescription = null, tint = ink, modifier = Modifier.size(12.dp))
            Spacer(Modifier.width(4.dp))
            Text(androidx.compose.ui.res.stringResource(R.string.room_back_to_live), style = label)
        }
    } else {
        Row(
            modifier.clip(shape).background(accent.copy(alpha = 0.18f)).padding(horizontal = 10.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(6.dp).background(accent, CircleShape))
            Spacer(Modifier.width(5.dp))
            Text(androidx.compose.ui.res.stringResource(R.string.room_live), style = label)
        }
    }
}

// ── Named notices ─────────────────────────────────────────────────────────────

internal fun eventText(e: SessionEvent, myId: String?, res: Resources): String {
    val who = e.name ?: res.getString(R.string.listen_someone)
    val song = e.song ?: res.getString(R.string.listen_a_song)
    return when (e.kind) {
        SessionEvent.Kind.JOINED -> res.getString(R.string.listen_event_joined, who)
        SessionEvent.Kind.LEFT -> res.getString(R.string.listen_event_left, who)
        SessionEvent.Kind.SKIPPED -> res.getString(R.string.listen_event_skipped, who)
        SessionEvent.Kind.WENT_BACK -> res.getString(R.string.listen_event_went_back, who)
        SessionEvent.Kind.PAUSED -> res.getString(R.string.listen_event_paused, who)
        SessionEvent.Kind.RESUMED -> res.getString(R.string.listen_event_resumed, who)
        SessionEvent.Kind.HOSTING ->
            if (e.memberId == myId) res.getString(R.string.listen_event_hosting_you)
            else res.getString(R.string.listen_event_hosting_other, who)
        // "Sam added Xtal", "Sam added 3 songs": a whole selection is one notice.
        SessionEvent.Kind.ADDED ->
            if (e.count <= 1 && e.song != null) res.getString(R.string.listen_added_song, who, e.song)
            else res.getQuantityString(R.plurals.listen_added_songs, e.count, who, e.count)
        SessionEvent.Kind.SKIPPED_UNAVAILABLE ->
            if (e.memberId == myId) res.getString(R.string.listen_skipped_unavailable_you, song)
            else res.getString(R.string.listen_skipped_unavailable, song, who)
    }
}

/**
 * "Maya joined", "Rawn skipped", "Sam added Xtal": a short chip with the person's face, the newest replacing the last.
 * In-app only: nobody gets a system notification for what happens in the room.
 */
@Composable
fun SessionEventChip(events: SharedFlow<SessionEvent>, myId: String?, modifier: Modifier = Modifier) {
    val res = LocalContext.current.resources
    var current by remember { mutableStateOf<SessionEvent?>(null) }
    var shown by remember { mutableStateOf<SessionEvent?>(null) } // kept through the exit fade
    LaunchedEffect(events) {
        events.collect { e ->
            current = e
            shown = e
        }
    }
    LaunchedEffect(current) {
        if (current != null) { delay(3_000); current = null }
    }
    AnimatedVisibility(
        visible = current != null,
        enter = fadeIn() + slideInVertically { -it / 2 },
        exit = fadeOut(),
        modifier = modifier,
    ) {
        val e = shown ?: return@AnimatedVisibility
        val shape = RoundedCornerShape(16.dp)
        Row(
            Modifier
                .padding(top = 8.dp)
                .clip(shape)
                .background(StashTheme.extendedColors.elevatedSurface.copy(alpha = 0.92f))
                .border(1.dp, StashTheme.extendedColors.glassBorderBright, shape)
                .padding(start = 6.dp, end = 12.dp, top = 6.dp, bottom = 6.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PersonAvatar(e.memberId, e.name, 22.dp)
            Spacer(Modifier.width(8.dp))
            Text(
                eventText(e, myId, res),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// ── The Session sheet ─────────────────────────────────────────────────────────

/** `R2YHWS55` → `R2YH-WS55`, easier to read out. */
internal fun formatCode(code: String): String = code.chunked(4).joinToString("-")

private fun statusWord(status: String, res: Resources): String? = when (status) {
    "ok" -> null
    "unavailable" -> res.getString(R.string.listen_status_unavailable)
    else -> res.getString(R.string.listen_status_catching_up) // buffering or drifting
}

/** Everything about the session in one place: people, what's next and whose it is, suggestions, invite, leave. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionSheet(
    state: ListenTogetherState,
    onDismiss: () -> Unit,
    onAnswer: (id: String, add: Boolean) -> Unit,
    onMakeHost: (String) -> Unit,
    onEditQueue: (List<SharedTrack>, Int?) -> Unit,
    onCopyLink: (String) -> Unit,
    onShare: (String) -> Unit,
    onLeave: () -> Unit,
    onEnd: () -> Unit,
    // No default: a screen that forgot to pass the phone's real mode must not compile.
    offlineMode: Boolean,
    onGuestsAddChange: (Boolean) -> Unit = {},
    onUnqueue: (track: SharedTrack, at: Int) -> Unit = { _, _ -> },
) {
    // Right after Start the state is still Idle for a moment (the command is on its way), so Idle only
    // closes the sheet at once after a session was live; a start that never happens closes it after 10 s.
    var seenSession by remember { mutableStateOf(false) }
    val idle = state is ListenTogetherState.Idle
    LaunchedEffect(idle) {
        if (idle) {
            delay(if (seenSession) 0 else 10_000)
            onDismiss()
        } else {
            seenSession = true
        }
    }
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = StashTheme.extendedColors.elevatedSurface,
        // Its bars follow the sheet, not Material's grey content colour: no white strip in dark.
        properties = com.stash.core.ui.components.sheetBarsFollow(StashTheme.extendedColors.elevatedSurface),
    ) {
        when (state) {
            is ListenTogetherState.InRoom ->
                RoomContent(state, onAnswer, onMakeHost, onEditQueue, onCopyLink, onShare, onLeave, onEnd, offlineMode, onGuestsAddChange, onUnqueue)
            else -> Column(
                Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp)
                Spacer(Modifier.height(16.dp))
                val joining = state is ListenTogetherState.Connecting && !state.hosting
                Text(
                    stringResource(if (joining) R.string.listen_joining else R.string.listen_starting_session),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
internal fun RoomContent(
    room: ListenTogetherState.InRoom,
    onAnswer: (id: String, add: Boolean) -> Unit,
    onMakeHost: (String) -> Unit,
    onEditQueue: (List<SharedTrack>, Int?) -> Unit,
    onCopyLink: (String) -> Unit,
    onShare: (String) -> Unit,
    onLeave: () -> Unit,
    onEnd: () -> Unit,
    offlineMode: Boolean,
    onGuestsAddChange: (Boolean) -> Unit,
    onUnqueue: (track: SharedTrack, at: Int) -> Unit,
) {
    val host = room.members.firstOrNull { it.id == room.hostId }
    val nameOf = { id: String -> room.nameOf(id) }
    val count = room.members.size
    val listState = rememberLazyListState()
    // The version this composition's queue is at, so an edit built from it can't read as removing a newer add.
    val upNext = rememberUpNextState(listState, room.queue, { queue -> onEditQueue(queue, room.qv) }, onUnqueue)
    LazyColumn(
        Modifier.fillMaxWidth(),
        state = listState,
        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 32.dp),
        userScrollEnabled = upNext.draggedIdx < 0,
    ) {
        item {
            Text(stringResource(R.string.listen_sheet_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                if (room.isHost) {
                    pluralStringResource(R.plurals.listen_room_count_you_hosting, count, count)
                } else {
                    pluralStringResource(
                        R.plurals.listen_room_count_other_hosting,
                        count,
                        count,
                        host?.name ?: stringResource(R.string.listen_the_host),
                    )
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                room.members.sortedBy { if (it.id == room.hostId) 0 else 1 }.forEach { m ->
                    Person(m, room, onMakeHost = if (room.isHost && m.id != room.myId) ({ onMakeHost(m.id) }) else null)
                }
            }
            // The host decides whether guests' songs go straight in (only a room that knows guest adds can).
            if (room.isHost && room.roomKnowsAdds) {
                Spacer(Modifier.height(14.dp))
                GuestsAddRow(checked = room.myGuestsAdd, onCheckedChange = onGuestsAddChange)
                // On or off alike: a suggestion the host approves gets skipped the same way a guest's own add does.
                if (offlineMode) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stringResource(R.string.listen_guests_add_offline_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        // Lines up with the words inside the card above.
                        modifier = Modifier.padding(horizontal = 14.dp),
                    )
                }
            } else if (!room.isHost && room.hostAppOutdated) {
                Spacer(Modifier.height(10.dp))
                Text(
                    host?.name?.let { stringResource(R.string.listen_host_needs_update, it) }
                        ?: stringResource(R.string.listen_host_needs_update_unnamed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // What needs you comes first: the host's waiting suggestions, or a listener's own.
        val mine = room.suggestions.filter { it.from == room.myId }
        if (room.isHost && room.suggestions.isNotEmpty()) {
            item { SectionLabel(stringResource(R.string.listen_suggestions_header, room.suggestions.size)) }
            items(room.suggestions, key = { it.id }) { s ->
                val from = nameOf(s.from) ?: stringResource(R.string.listen_someone)
                SongRow(s.track, detail = stringResource(R.string.listen_suggestion_from, from), detailColor = personColor(s.from)) {
                    TextButton(onClick = { onAnswer(s.id, false) }) { Text(stringResource(R.string.listen_dismiss)) }
                    Button(onClick = { onAnswer(s.id, true) }) { Text(stringResource(R.string.listen_play_next)) }
                }
            }
        } else if (!room.isHost && mine.isNotEmpty()) {
            item { SectionLabel(stringResource(R.string.listen_your_suggestions_header)) }
            items(mine, key = { it.id }) { s ->
                SongRow(s.track, detail = stringResource(R.string.listen_waiting_for_host, host?.name ?: stringResource(R.string.listen_the_host)))
            }
        }

        upNextItems(room, upNext)

        item {
            Spacer(Modifier.height(16.dp))
            val shape = RoundedCornerShape(14.dp)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(StashTheme.extendedColors.glassBackground)
                    .border(1.dp, StashTheme.extendedColors.glassBorder, shape)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.listen_invite_friends), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    val codeDesc = stringResource(R.string.listen_cd_room_code, room.code.toList().joinToString(" "))
                    Text(
                        formatCode(room.code),
                        style = MaterialTheme.typography.bodyMedium.copy(letterSpacing = 1.5.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { contentDescription = codeDesc },
                    )
                }
                TextButton(onClick = { onCopyLink(room.url) }) { Text(stringResource(R.string.listen_copy_link)) }
                TextButton(onClick = { onShare(room.url) }) { Text(stringResource(R.string.listen_share)) }
            }
            Spacer(Modifier.height(20.dp))
            val endColors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
            if (room.isHost && room.members.size <= 1) {
                // Alone, leaving and ending are the same thing, and there's nobody to warn.
                OutlinedButton(onClick = onEnd, modifier = Modifier.fillMaxWidth(), colors = endColors) { Text(stringResource(R.string.listen_end_session)) }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onLeave, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.listen_leave)) }
                    if (room.isHost) {
                        OutlinedButton(onClick = onEnd, modifier = Modifier.weight(1f), colors = endColors) { Text(stringResource(R.string.listen_end_for_everyone)) }
                    }
                }
            }
        }
    }
}

/**
 * The host's "Let guests add songs", in the sheet's glass-card style (the Invite card below). The whole card toggles
 * it, and TalkBack reads card and switch as one control.
 */
@Composable
private fun GuestsAddRow(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(StashTheme.extendedColors.glassBackground)
            .border(1.dp, StashTheme.extendedColors.glassBorder, shape)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.listen_guests_add_title), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(
                stringResource(if (checked) R.string.listen_guests_add_on else R.string.listen_guests_add_off),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        // No handler of its own: the card's toggleable takes the tap.
        StashSwitch(checked = checked, onCheckedChange = null)
    }
}

@Composable
internal fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 20.dp, bottom = 6.dp),
    )
}

@Composable
private fun Person(m: RoomMember, room: ListenTogetherState.InRoom, onMakeHost: (() -> Unit)?) {
    var menu by remember { mutableStateOf(false) }
    val isHost = m.id == room.hostId
    val name = m.name ?: stringResource(R.string.listen_someone)
    val label = if (m.id == room.myId) stringResource(R.string.listen_member_you, name) else name
    val status = statusWord(m.status, LocalContext.current.resources)
    val makeHostLabel = stringResource(R.string.listen_make_host)
    val hostWord = if (isHost) stringResource(R.string.listen_member_host) else null
    Box {
        Column(
            Modifier
                .widthIn(min = 56.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(enabled = onMakeHost != null, onClickLabel = makeHostLabel) { menu = true }
                .clearAndSetSemantics {
                    contentDescription = listOfNotNull(label, hostWord, status).joinToString(", ")
                }
                .padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            PersonAvatar(m.id, m.name, 40.dp, isHost = isHost)
            Spacer(Modifier.height(4.dp))
            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 72.dp))
            if (status != null) Text(status, style = MaterialTheme.typography.labelSmall, color = StashTheme.extendedColors.warning, maxLines = 1)
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.listen_make_member_host, m.name ?: stringResource(R.string.listen_them))) },
                onClick = { menu = false; onMakeHost?.invoke() },
            )
        }
    }
}

/**
 * The song's YouTube thumbnail. `mqdefault` is 320x180 with no letterbox bars, so the square crop is the
 * picture itself (for YouTube Music uploads, the album cover); `hqdefault` pads with black. The id comes
 * from whoever added the song, so it must look like a real one.
 */
internal fun thumbnailUrl(track: SharedTrack): String? =
    track.youtubeId?.takeIf(YouTubeVideoId::isValid)?.let { "https://i.ytimg.com/vi/$it/mqdefault.jpg" }

/** The cover the adder's phone shows when it came along (checked again: it's another phone's link), else the YouTube thumbnail. */
internal fun coverUrl(track: SharedTrack): String? = track.artUrl?.takeIf(ShareConfig::isAllowedCover) ?: thumbnailUrl(track)

/** A song in the sheet: its cover over a tile coloured from the title, which shows until it loads or when there's none. */
@Composable
internal fun SongRow(
    track: SharedTrack,
    modifier: Modifier = Modifier,
    detail: String? = null,
    detailColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    trailing: @Composable () -> Unit = {},
) {
    Row(modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        val c = personColor(track.title + track.artist)
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(8.dp))
                .background(Brush.linearGradient(listOf(c.copy(alpha = 0.85f), c.copy(alpha = 0.35f)))),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Default.MusicNote, contentDescription = null, tint = FACE_INK.copy(alpha = 0.6f), modifier = Modifier.size(18.dp))
            coverUrl(track)?.let { AsyncImage(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(track.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                buildAnnotatedString {
                    append(track.artist)
                    if (detail != null) {
                        append(" · ")
                        withStyle(SpanStyle(color = detailColor)) { append(detail) }
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        trailing()
    }
}
