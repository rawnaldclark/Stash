package com.stash.feature.nowplaying.listen

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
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

/** This as a letter size, for letters in a circle of a fixed size: the phone's text size would push them out of it. */
@Composable
internal fun Dp.asLetters(): TextUnit = with(LocalDensity.current) { toSp() }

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
        val letter = size * 0.4f
        Text(
            initials(name),
            color = FACE_INK,
            fontWeight = FontWeight.Bold,
            fontSize = letter.asLetters(),
            lineHeight = (letter * 1.2f).asLetters(),
            maxLines = 1,
        )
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

// ── The mini player ───────────────────────────────────────────────────────────

@Composable
private fun sessionTitle(room: ListenTogetherState.InRoom): String {
    val others = room.members.filter { it.id != room.myId }
    val someone = stringResource(R.string.listen_someone)
    return if (others.isEmpty()) stringResource(R.string.private_waiting)
    else stringResource(R.string.private_listening_with, nameList(others.map { it.name ?: someone }))
}

/** A private session's faces on the mini player, on every screen, and a dot while a suggestion waits for the host. */
@Composable
internal fun MiniSessionFaces(room: ListenTogetherState.InRoom) {
    val waiting = room.isHost && room.suggestions.isNotEmpty()
    val title = sessionTitle(room)
    val label = if (waiting) stringResource(R.string.private_listening_suggestion, title) else title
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

// ── What people did ───────────────────────────────────────────────────────────

/** What someone did in a private session, as its feed says it. [myId]: this phone's member, for "You're hosting now". */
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

// ── What the session's sheets share ────────────────────────────────────────────

/** `R2YHWS55` → `R2YH-WS55`, easier to read out. */
internal fun formatCode(code: String): String = code.chunked(4).joinToString("-")

/**
 * The host's "Let guests add songs", in the sheets' glass-card style. The whole card toggles it, and TalkBack reads card
 * and switch as one control.
 */
@Composable
internal fun GuestsAddRow(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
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
