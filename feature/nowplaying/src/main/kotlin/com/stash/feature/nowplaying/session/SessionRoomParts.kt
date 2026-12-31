package com.stash.feature.nowplaying.session

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.stash.core.ui.components.StashAlertDialog
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.model.community.Station
import com.stash.core.model.share.ShareConfig
import com.stash.core.model.share.SharedTrack
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.personColor
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.R
import com.stash.feature.nowplaying.listen.asLetters
import com.stash.feature.nowplaying.listen.rememberUpNextState
import com.stash.feature.nowplaying.listen.upNextItems

/*
 * The pieces of a session's room that the pull-up room (SessionLayer, SessionRoomPanel) and its sheets share:
 * whose pick the song is, Follow, Up next, everyone here, About, and ending the session. The room used to be a
 * screen of its own here, in place of Now Playing (SessionRoom); it is a layer on the player now.
 */

/** What the player knows about the room's song on this phone, for the song's card: the room's own state has the rest. */
internal class SessionSong(
    val title: String,
    val artist: String,
    /** The album as this phone has it; null when it has none. */
    val album: String?,
    /** The cover as this phone has it (a file's own art, or the stream's). */
    val art: Any?,
    /** In Liked Songs; null when the song can't be liked (no library row yet). */
    val liked: Boolean?,
)

/** "End the session for everyone?": now, or after the playing song (everyone sees "Last song" until it finishes). */
@Composable
internal fun EndSessionDialog(room: ListenTogetherState.InRoom, onEndNow: () -> Unit, onLastSong: (Boolean) -> Unit, onDismiss: () -> Unit) {
    val listeners = room.session?.listeners ?: (room.members.size - 1)
    val last = room.session?.lastSong == true
    StashAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.room_end_title)) },
        text = {
            Column {
                Text(
                    when {
                        listeners > 0 -> pluralStringResource(R.plurals.room_end_body, listeners, listeners)
                        room.isPrivate -> stringResource(R.string.private_end_body_alone)
                        else -> stringResource(R.string.room_end_body_empty)
                    },
                )
                // After this song: everyone sees "Last song" and the session ends when it finishes. A public one's.
                if (room.track != null && !room.isPrivate) {
                    TextButton(
                        onClick = { onDismiss(); onLastSong(!last) },
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                        modifier = Modifier.padding(top = 8.dp).tvFocusRingAround(corner = 20.dp, above = 0.dp),
                    ) { Text(stringResource(if (last) R.string.room_end_not_after else R.string.room_end_after)) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onEndNow() }) { Text(stringResource(R.string.room_end_now), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.np_tuning_cancel)) } },
    )
}

/** A private session's host leaving it to the others: who hosts next, and that the music plays on. */
@Composable
internal fun LeaveToOthersDialog(room: ListenTogetherState.InRoom, onLeave: () -> Unit, onDismiss: () -> Unit) {
    // Whom the room picks: whoever has been here longest.
    val next = room.members.filter { it.id != room.myId }.minByOrNull { it.joinedAt }?.name?.takeIf(String::isNotBlank) ?: stringResource(R.string.listen_someone)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.private_leave_title)) },
        text = { Text(stringResource(R.string.private_leave_body, next)) },
        confirmButton = { TextButton(onClick = { onDismiss(); onLeave() }) { Text(stringResource(R.string.room_leave)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.np_tuning_cancel)) } },
    )
}

/** "LIVE" as words over the player's ground: soft red on dark, deep red on the light theme. */
@Composable
internal fun liveInk(): Color = if (com.stash.feature.nowplaying.ui.npIsLight()) Color(0xFFB91C1C) else Color(0xFFF4A3A3)

/** Follow, or Following (a tap unfollows): the pill itself, in a touch target of at least 48 dp. */
@Composable
internal fun FollowPill(following: Boolean, ink: Color, onClick: () -> Unit) {
    Box(
        Modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            stringResource(if (following) R.string.room_following else R.string.room_follow),
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = if (following) ink.copy(alpha = 0.7f) else ink,
            maxLines = 1,
            modifier = Modifier
                .clip(CircleShape)
                .border(1.dp, ink.copy(alpha = if (following) 0.14f else 0.22f), CircleShape)
                .padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}

/** "Lee's pick", in Lee's colour with their face: whose song the room is playing. */
@Composable
internal fun PickChip(pick: Pick, modifier: Modifier = Modifier) {
    val color = personColor(pick.memberId)
    val label = when {
        pick.mine -> stringResource(R.string.room_pick_yours)
        pick.name.isNullOrBlank() -> stringResource(R.string.room_pick_someone)
        else -> stringResource(R.string.room_pick, pick.name)
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.clip(CircleShape).background(color.copy(alpha = 0.14f)).padding(start = 3.dp, end = 9.dp, top = 3.dp, bottom = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(18.dp).background(color, CircleShape), contentAlignment = Alignment.Center) {
                Text(
                    com.stash.feature.nowplaying.listen.initials(pick.name).take(1),
                    color = FaceInk,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.dp.asLetters(),
                    lineHeight = 12.dp.asLetters(),
                    maxLines = 1,
                )
            }
            Text(label, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold), color = color, maxLines = 1)
        }
    }
}

/** UP NEXT and the next song, on one line; a tap shows the songs ahead. "Nothing queued yet" when the queue is empty. */
@Composable
internal fun RoomUpNext(room: ListenTogetherState.InRoom, ink: Color, muted: Color, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val ext = StashTheme.extendedColors
    val shape = MaterialTheme.shapes.large
    val next = room.queue.firstOrNull()
    Row(
        modifier
            .fillMaxWidth()
            .tvFocusRing(shape)
            .clip(shape)
            .background(ext.glassBackground)
            .border(1.dp, ext.glassBorder, shape)
            .clickable(enabled = next != null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SongArt(next, Modifier.size(38.dp))
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.room_up_next).uppercase(),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp),
                color = muted,
            )
            Text(
                next?.let { "${it.title} · ${it.artist}" } ?: stringResource(R.string.room_up_next_empty),
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = if (next != null) ink else muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (next != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = muted, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun SongArt(track: SharedTrack?, modifier: Modifier = Modifier) {
    Box(modifier.clip(RoundedCornerShape(8.dp)).background(StashTheme.extendedColors.glassBackground), contentAlignment = Alignment.Center) {
        Icon(Icons.Rounded.MusicNote, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        track?.artUrl?.takeIf(ShareConfig::isAllowedCover)?.let {
            AsyncImage(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

/** Everyone in the room, by name: the booth first, then the floor in the order they joined. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EveryoneSheet(
    room: ListenTogetherState.InRoom,
    crowd: Crowd,
    dj: SessionDjViewModel,
    onMakeHost: (memberId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val ground = StashTheme.extendedColors.elevatedSurface
    val cohosts = room.session?.cohosts.orEmpty()
    // The host taps someone for Co-host or Boot (Make host in a private session): one person's row open at a time.
    var open by remember { mutableStateOf<String?>(null) }
    StashModalBottomSheet(onDismissRequest = onDismiss, containerColor = ground, properties = com.stash.core.ui.components.sheetBarsFollow(ground)) {
        Text(
            pluralStringResource(R.plurals.room_here, crowd.everyone.size, crowd.everyone.size),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = 20.dp).semantics { heading() },
        )
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding().padding(top = 8.dp, bottom = 16.dp)) {
            itemsIndexed(crowd.everyone, key = { _, m -> m.id }) { _, member ->
                val actions = memberActions(room, member.id)
                Row(
                    Modifier.fillMaxWidth()
                        .then(if (actions != null) Modifier.clickable(role = Role.Button) { open = if (open == member.id) null else member.id } else Modifier)
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Face(member, size = 36.dp, ring = ground)
                    Text(
                        when {
                            member.id == room.myId -> stringResource(R.string.room_you)
                            else -> member.name?.takeIf(String::isNotBlank) ?: stringResource(R.string.listen_someone)
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // Among friends, who isn't hearing the song and why. A public session says nothing of its listeners.
                    val trouble = if (room.isPrivate) memberTrouble(member.status) else null
                    if (trouble != null) {
                        Text(stringResource(trouble), style = MaterialTheme.typography.labelMedium, color = StashTheme.extendedColors.warning, maxLines = 1)
                    }
                    val part = when {
                        member.id == room.hostId -> R.string.room_host
                        member.id in cohosts -> R.string.room_cohost
                        else -> null
                    }
                    if (part != null) {
                        Text(stringResource(part), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    // The host's alone: how often this listener has stayed for a session here before.
                    val visits = room.visits[member.id] ?: 0
                    if (visits > 0 && member.id != room.hostId) {
                        Text(
                            pluralStringResource(R.plurals.room_visits, visits, visits),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                if (actions?.canHost == true && open == member.id) {
                    MakeHostRow(onClick = { onMakeHost(member.id); open = null })
                } else if (actions != null && open == member.id) {
                    MemberActionsRow(member, actions, dj, onDone = { open = null }, onDecks = room.isHost && onDecksOrLine(room, member.id))
                }
            }
        }
    }
}

/** What keeps a friend from hearing the song, from their phone's own report; null while they hear it. */
private fun memberTrouble(status: String): Int? = when (status) {
    "ok" -> null
    "unavailable" -> R.string.private_member_cant_play
    else -> R.string.private_member_catching_up // buffering or drifting
}

/**
 * The songs ahead, each with who added it. The host drags them into another order and swipes any away; a guest swipes
 * away their own, a co-host anyone's. The room's reply is what stays on the screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UpNextSheet(
    room: ListenTogetherState.InRoom,
    onEditQueue: (queue: List<SharedTrack>, qv: Int?) -> Unit,
    onUnqueue: (track: SharedTrack, at: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val ground = StashTheme.extendedColors.elevatedSurface
    StashModalBottomSheet(onDismissRequest = onDismiss, containerColor = ground, properties = com.stash.core.ui.components.sheetBarsFollow(ground)) {
        val listState = rememberLazyListState()
        // The version this composition's queue is at, so an edit built from it can't read as removing a newer add.
        val upNext = rememberUpNextState(listState, room.queue, { queue -> onEditQueue(queue, room.qv) }, onUnqueue)
        LazyColumn(
            Modifier.fillMaxWidth().navigationBarsPadding(),
            state = listState,
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 16.dp),
            userScrollEnabled = upNext.draggedIdx < 0,
        ) {
            item {
                Text(
                    stringResource(R.string.room_up_next),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = 8.dp).semantics { heading() },
                )
            }
            upNextItems(room, upNext)
        }
    }
}

/** About this station: who hosts it, its line, and how it stands. */
@Composable
internal fun AboutStation(station: Station, viewModel: SessionRoomViewModel, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(station.name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                station.hostName?.takeIf { it.isNotBlank() }?.let { Text(stringResource(R.string.room_about_host, it)) }
                station.vibe?.takeIf { it.isNotBlank() }?.let { Text(stringResource(R.string.room_vibe, it)) }
                // The pill under it has the score: this line is the followers alone.
                Text(
                    pluralStringResource(R.plurals.room_about_followers, station.followers, station.followers),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // The station's vote: dimmed until you've listened 2 minutes in its sessions.
                StationVote(viewModel, Modifier.fillMaxWidth().padding(top = 10.dp))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.room_close)) } },
    )
}
