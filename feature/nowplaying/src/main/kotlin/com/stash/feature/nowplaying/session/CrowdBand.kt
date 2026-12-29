package com.stash.feature.nowplaying.session

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.core.model.listen.RoomMember
import com.stash.core.ui.components.personColor
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.R
import com.stash.feature.nowplaying.listen.asLetters
import com.stash.feature.nowplaying.listen.initials

/** Dark ink on a person's colour, as every face in a room. */
internal val FaceInk = Color(0xFF10101A)

/** The host's crown and ring. */
internal val Crown = Color(0xFFFBBF24)

private val BoothFace = 38.dp
private val FloorFace = 32.dp

/** How far a floor face overlaps the one before it. */
private val FloorOverlap = 6.dp

/** How many faces the floor shows before "+N" (the mockup's four, on a phone's width). */
internal const val FLOOR_FITS = 5

/**
 * The room's crowd in one band (UX spec 2026-11-20 §4.3, the room mockup): the booth on the left (the host under
 * a crown, then co-hosts, each ringed), a hairline, then the floor's faces overlapping in the order they joined
 * and "+N" for the rest, with a line of names under them. A tap shows everyone.
 *
 * Reactions no longer rise from here: they float over the cover ([ReactionFloats]) and land in the feed.
 */
@Composable
internal fun CrowdBand(
    crowd: Crowd,
    myId: String,
    onShowEveryone: () -> Unit,
    modifier: Modifier = Modifier,
    /** A private session: with nobody else in it, "Waiting for friends to join". */
    private: Boolean = false,
) {
    val ext = StashTheme.extendedColors
    val shape = MaterialTheme.shapes.extraLarge
    val gap = MaterialTheme.colorScheme.background
    val names = crowdLine(crowd, myId, private)
    val spoken = crowdSpoken(crowd, myId, names)
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(ext.glassBackground)
            .border(1.dp, ext.glassBorder, shape)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.room_everyone), onClick = onShowEveryone)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            // Said once: the seats' own "host" would be read after this, without whose seat it is.
            .clearAndSetSemantics { contentDescription = spoken },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (crowd.booth.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (seat in crowd.booth) BoothSeat(seat, gap)
            }
            Spacer(Modifier.width(12.dp))
            Box(Modifier.width(1.dp).height(BoothFace).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)))
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                crowd.floor.forEachIndexed { i, member ->
                    Face(member = member, size = FloorFace, ring = gap, modifier = Modifier.offset(x = -FloorOverlap * i))
                }
                if (crowd.more > 0) {
                    Box(
                        Modifier
                            .offset(x = -FloorOverlap * crowd.floor.size)
                            .size(FloorFace)
                            .border(2.dp, gap, CircleShape)
                            .padding(2.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            stringResource(R.string.room_more, crowd.more),
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.dp.asLetters(),
                            lineHeight = 13.dp.asLetters(),
                            maxLines = 1,
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                names,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The host under a crown with the gold ring, or a co-host with a quieter ring; "host" or "co-host" under the face. */
@Composable
private fun BoothSeat(seat: Seat, gap: Color, modifier: Modifier = Modifier) {
    val ring = if (seat.host) Crown else personColor(seat.member.id).copy(alpha = 0.55f)
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.TopCenter) {
            Box(Modifier.padding(top = 6.dp).size(BoothFace + 6.dp).border(2.dp, ring, CircleShape).padding(3.dp)) {
                Face(seat.member, size = BoothFace, ring = gap)
            }
            if (seat.host) {
                Icon(Icons.Rounded.Star, contentDescription = null, tint = Crown, modifier = Modifier.size(14.dp))
            }
        }
        Spacer(Modifier.height(3.dp))
        Text(
            stringResource(if (seat.host) R.string.room_host else R.string.room_cohost),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 12.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/** One person: their room colour and initials, ringed in the ground's colour so overlapping faces read apart. */
@Composable
internal fun Face(member: RoomMember, size: Dp, ring: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(size)) {
        Box(
            Modifier.matchParentSize().border(2.dp, ring, CircleShape).padding(2.dp).clip(CircleShape).background(personColor(member.id)),
            contentAlignment = Alignment.Center,
        ) {
            val letter = size * 0.36f
            Text(
                initials(member.name),
                color = FaceInk,
                fontWeight = FontWeight.Bold,
                fontSize = letter.asLetters(),
                lineHeight = (letter * 1.2f).asLetters(),
                maxLines = 1,
                modifier = Modifier.clearAndSetSemantics { },
            )
        }
        // A regular at this station: a small star on the face's corner.
        if (member.regular) {
            val star = size * 0.42f
            Box(
                Modifier.align(Alignment.BottomEnd).size(star).background(ring, CircleShape).padding(1.dp).background(RegularGold, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Star, contentDescription = null, tint = FaceInk, modifier = Modifier.size(star * 0.7f).clearAndSetSemantics { })
            }
        }
    }
}

/** The regular's star. */
private val RegularGold = Color(0xFFF2C14E)

/**
 * "You, Lee, Jo and 8 more": this phone first when it's on the floor, then the floor's first names, then how many
 * others are there. With nobody on the floor: "Nobody's tuned in yet", or in a [private] session "Waiting for friends
 * to join".
 */
@Composable
internal fun crowdLine(crowd: Crowd, myId: String, private: Boolean = false): String {
    val you = stringResource(R.string.room_you)
    val someone = stringResource(R.string.listen_someone)
    if (crowd.floor.isEmpty() && crowd.more == 0) return stringResource(if (private) R.string.private_waiting else R.string.room_nobody)
    // "You" leads when this phone is on the floor, wherever it joined (even past "+N"): the line is about who you're with.
    val onFloor = crowd.booth.none { it.member.id == myId } && crowd.everyone.any { it.id == myId }
    val others = crowd.floor.filter { it.id != myId }.map { it.name?.takeIf(String::isNotBlank) ?: someone }
    val named = if (onFloor) listOf(you) + others.take(NAMES_SHOWN - 1) else others.take(NAMES_SHOWN)
    val rest = crowd.floor.size + crowd.more - named.size
    val list = named.joinToString(", ")
    return if (rest > 0) pluralStringResource(R.plurals.room_names_more, rest, list, rest) else list
}

private const val NAMES_SHOWN = 3

/**
 * What TalkBack says for the band: "Lee, host. Jo, co-host. You, Mia and 8 more". The booth by name first, which the
 * eye gets from the faces and the crown, then [line], the names under the floor ([crowdLine]).
 */
@Composable
private fun crowdSpoken(crowd: Crowd, myId: String, line: String): String {
    val you = stringResource(R.string.room_you)
    val someone = stringResource(R.string.listen_someone)
    val seats = crowd.booth.map { seat ->
        val name = if (seat.member.id == myId) you else seat.member.name?.takeIf(String::isNotBlank) ?: someone
        stringResource(if (seat.host) R.string.room_host_spoken else R.string.room_cohost_spoken, name)
    }
    return (seats + line).joinToString(". ")
}
