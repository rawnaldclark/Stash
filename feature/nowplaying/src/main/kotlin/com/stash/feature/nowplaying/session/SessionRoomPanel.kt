package com.stash.feature.nowplaying.session

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddReaction
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.model.community.Station
import com.stash.core.model.listen.RoomProtocol
import com.stash.core.ui.ambient.LocalAlbumChrome
import com.stash.core.ui.components.personColor
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingOf
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.R
import com.stash.feature.nowplaying.listen.PersonAvatar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/*
 * The pull-up room: a session's room as a panel at the foot of Now Playing. Closed it peeks (who is here, the
 * newest thing in the room, a few faces to send); pulled up it is the whole room, over the lower part of the
 * player. The numbers and the drag rule are RoomPanelMath's (unit-tested); what the room lists is roomSections'.
 */

// ── Where the panel is ───────────────────────────────────────────────────────

/**
 * The panel's position, between the peek and the open room. [fraction] is snapshot state that is read only where
 * the panel is placed and drawn, so a drag or the settle animation re-places it without recomposing the room, let
 * alone the player behind it. Main thread only.
 */
@Stable
internal class RoomPanelState(private val scope: CoroutineScope) {
    private val value = mutableFloatStateOf(0f)
    private val travel = mutableFloatStateOf(1f)
    private val restTop = mutableFloatStateOf(Float.MAX_VALUE)

    /** 0 the peek, 1 the open room. */
    val fraction: Float get() = value.floatValue

    /** Where the panel is going, or resting: the open room, or the peek. */
    var isOpen by mutableStateOf(false)
        private set

    /**
     * Anything but resting closed: the room's body is composed, the player behind is dimmed and takes no touches,
     * and Back lowers the room. Changes twice a pull, not every frame of one.
     */
    val raised: Boolean by derivedStateOf { isOpen || value.floatValue > 0f }

    /** How far the panel travels between its two ends, px. The layer sets it from its own height. */
    var travelPx: Float
        get() = travel.floatValue
        set(px) { travel.floatValue = px.coerceAtLeast(1f) }

    /** The closed panel's top edge in the layer, px. */
    var restTopPx: Float
        get() = restTop.floatValue
        set(px) { restTop.floatValue = px }

    /** The panel's top edge in the layer right now, px: the reactions rise from above it. */
    val topPx: Float get() = restTop.floatValue - value.floatValue * travel.floatValue

    var density: Float = 1f

    /** Animations are off on this phone: the panel goes to its end at once. */
    var reducedMotion: Boolean = false

    private var job: Job? = null

    fun open() = settle(toOpen = true)

    fun close() = settle(toOpen = false)

    fun toggle() = settle(toOpen = !isOpen)

    /** Closed, at once: the session ended, or the player went down to the mini player. */
    fun reset() {
        job?.cancel()
        value.floatValue = 0f
        isOpen = false
    }

    /** Moves the panel with a finger that moved [dyDownPx] (+ down). Returns how much of it the panel took. */
    fun dragBy(dyDownPx: Float): Float {
        job?.cancel()
        val before = value.floatValue
        val after = (before - dyDownPx / travel.floatValue).coerceIn(0f, 1f)
        value.floatValue = after
        return (before - after) * travel.floatValue
    }

    /** The finger lifted, moving at [velocityDownPxS]: the panel goes where [RoomPanelMath.settlesOpen] says. */
    fun release(velocityDownPxS: Float) {
        val toOpen = RoomPanelMath.settlesOpen(value.floatValue, velocityUpDpS = -velocityDownPxS / density)
        settle(toOpen, velocity = -velocityDownPxS / travel.floatValue)
    }

    private fun settle(toOpen: Boolean, velocity: Float = 0f) {
        isOpen = toOpen
        job?.cancel()
        val target = if (toOpen) 1f else 0f
        if (reducedMotion || value.floatValue == target) {
            value.floatValue = target
            return
        }
        job = scope.launch {
            // No bounce: an overshoot would show the player through a gap under the room.
            animate(value.floatValue, target, velocity, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)) { v, _ ->
                value.floatValue = v.coerceIn(0f, 1f)
            }
        }
    }
}

@Composable
internal fun rememberRoomPanelState(): RoomPanelState {
    val scope = rememberCoroutineScope()
    return remember(scope) { RoomPanelState(scope) }
}

// ── The drag ─────────────────────────────────────────────────────────────────

/**
 * A vertical drag here moves the room. It sits inside the player sheet's own drag ([com.stash.feature.nowplaying
 * .sheet.playerSheetDrag]), and the two never pull against each other:
 *
 * - Both wait for the touch slop. This one is the deeper, so it sees each move first: a drag that is the room's
 *   ([RoomPanelMath.takesDrag]: upward, or any way once the room is up) is consumed, and the sheet gives up on a
 *   consumed move. A downward drag on the closed room is left alone, so it lowers the player as it does anywhere.
 * - A child that claimed the move first (the faces' sideways scroll, the open room's own scroll) keeps it.
 * - Once it has the drag it takes every move before the children (Initial pass), as the sheet does.
 *
 * Movement is summed from each event's change, which is true to the screen while the panel moves under the finger.
 */
internal fun Modifier.roomPanelDrag(state: RoomPanelState): Modifier = pointerInput(state) { detectRoomDrag(state) }

private suspend fun PointerInputScope.detectRoomDrag(state: RoomPanelState) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false)
    val slop = viewConfiguration.touchSlop
    val pointer = down.id
    val tracker = VelocityTracker()
    var moved = Offset.Zero
    tracker.addPosition(down.uptimeMillis, moved)

    // 1) Wait for a vertical move past the touch slop that nothing inside claimed, and that is the room's to take.
    while (true) {
        val event = awaitPointerEvent()
        val change = event.changes.firstOrNull { it.id == pointer } ?: return@awaitEachGesture
        if (!change.pressed) return@awaitEachGesture // a tap: the clickable's
        if (change.isConsumed) return@awaitEachGesture // a child took it
        moved += change.positionChange()
        tracker.addPosition(change.uptimeMillis, moved)
        if (abs(moved.y) > slop && abs(moved.y) >= abs(moved.x)) {
            if (!RoomPanelMath.takesDrag(dyDown = moved.y, fraction = state.fraction)) return@awaitEachGesture // the player sheet's
            change.consume()
            state.dragBy(moved.y - sign(moved.y) * slop)
            break
        }
        if (abs(moved.x) > slop) return@awaitEachGesture // sideways: not ours
    }

    // 2) Ours: follow the finger until it lifts.
    var released = false
    try {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == pointer } ?: break
            if (!change.pressed) {
                change.consume()
                break
            }
            val step = change.positionChange()
            moved += step
            tracker.addPosition(change.uptimeMillis, moved)
            if (step.y != 0f) state.dragBy(step.y)
            change.consume()
        }
        released = true
        state.release(tracker.calculateVelocity().y)
    } finally {
        // Cancelled mid-drag (the screen went away): don't leave the room hanging between its ends.
        if (!released) state.release(0f)
    }
}

/**
 * The open room scrolls, and the panel takes what the scroll doesn't: a pull down with the list at its top lowers
 * the room, and a release anywhere short of all the way up settles it.
 */
private class RoomScroll(private val state: RoomPanelState) : NestedScrollConnection {
    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
        // Not yet all the way up: an upward pull raises the room before it scrolls the list.
        if (source == NestedScrollSource.UserInput && available.y < 0f && state.fraction < 1f) Offset(0f, state.dragBy(available.y)) else Offset.Zero

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
        if (source == NestedScrollSource.UserInput && available.y > 0f) Offset(0f, state.dragBy(available.y)) else Offset.Zero

    override suspend fun onPreFling(available: Velocity): Velocity {
        // All the way up: the list's own fling. Anywhere else the finger was moving the room, down to the peek
        // included (the room is still "open" there until this says where it goes), so the room takes the release.
        if (state.fraction >= 1f) return Velocity.Zero
        state.release(available.y)
        return available
    }
}

// ── The panel ────────────────────────────────────────────────────────────────

private val PanelCorner = 24.dp
private val PanelSide = 20.dp

/**
 * The panel itself: laid out at the open room's height against the foot of its parent, and moved down by what is
 * not pulled up, so only its [header] shows when closed. The [body] is composed only while the room is raised.
 * [navInset] is the navigation bar's, which the closed panel's ground runs under.
 */
@Composable
internal fun RoomPanel(
    state: RoomPanelState,
    openHeight: Dp,
    navInset: Dp,
    modifier: Modifier = Modifier,
    header: @Composable ColumnScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    val ext = StashTheme.extendedColors
    val shape = RoundedCornerShape(topStart = PanelCorner, topEnd = PanelCorner)
    val title = stringResource(R.string.room_pane)
    val raised = state.raised
    Column(
        modifier
            .fillMaxWidth()
            .height(openHeight)
            // Placement only: a frame of the pull re-places the panel and recomposes nothing.
            .offset { IntOffset(0, ((1f - state.fraction) * state.travelPx).roundToInt()) }
            .roomPanelDrag(state)
            .clip(shape)
            // A hairline along the top edge, then the ground.
            .background(ext.glassBorderBright)
            .padding(top = 1.dp)
            .background(ext.elevatedSurface, shape)
            .then(if (raised) Modifier.semantics { paneTitle = title } else Modifier),
    ) {
        header()
        if (raised) {
            val scroll = remember(state) { RoomScroll(state) }
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .nestedScroll(scroll)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = PanelSide)
                    .padding(bottom = navInset + 20.dp),
                content = body,
            )
        }
    }
}

// ── The header: what the closed room shows ───────────────────────────────────

private val HostFace = 30.dp
private val PeekFace = 30.dp

/**
 * The room's header, which is all of the closed room: the handle; the host (gold ring) and a couple of listeners
 * beside the newest thing in the room ([latest]; who is here when nothing is new); then the faces to send. The
 * handle and the line are one button that pulls the room up or lowers it.
 *
 * [compact]: a short screen or large text, where the faces wait until the room is up. [quick]: how many faces fit
 * the closed row. [faces]: how many listeners' faces fit beside the host. [waiting]: requests waiting, for whoever
 * answers them.
 */
@Composable
internal fun RoomPeek(
    state: RoomPanelState,
    crowd: Crowd,
    myId: String,
    latest: Feed.Entry?,
    waiting: Int,
    compact: Boolean,
    quick: Int,
    faces: Int,
    wordy: Boolean,
    /** The faces the room takes, the quick ones first ([roomFaces]). */
    send: List<String>,
    /** A private session. */
    private: Boolean,
    onReact: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val ground = StashTheme.extendedColors.elevatedSurface
    val raised = state.raised
    val action = stringResource(if (raised) R.string.room_lower else R.string.room_pull_up)
    val standing = stringResource(if (raised) R.string.room_state_up else R.string.room_state_down)
    val words = latest?.let { feedWords(it.line) }
    val here = crowdLine(crowd, myId, private)
    Column(
        Modifier
            .fillMaxWidth()
            .tvFocusRing()
            .clickable(interactionSource = null, indication = null, role = Role.Button, onClickLabel = action, onClick = state::toggle)
            .semantics { stateDescription = standing }
            .padding(horizontal = PanelSide),
    ) {
        Box(Modifier.fillMaxWidth().height(RoomPanelMath.HANDLE_DP.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(width = 36.dp, height = 4.dp).background(scheme.onSurface.copy(alpha = 0.28f), CircleShape))
        }
        Row(Modifier.fillMaxWidth().height(RoomPanelMath.ROW_DP.dp), verticalAlignment = Alignment.CenterVertically) {
            val host = crowd.booth.firstOrNull { it.host }?.member
            val listeners = crowd.everyone.filter { it.id != host?.id }.take(faces)
            if (host != null) {
                Box(Modifier.size(HostFace + 6.dp).border(2.dp, Crown, CircleShape).padding(3.dp)) { Face(host, size = HostFace, ring = ground) }
            }
            listeners.forEachIndexed { i, member ->
                // Each overlaps the face before it, as on the crowd's band.
                Face(member, size = PeekFace, ring = ground, modifier = Modifier.offset(x = -6.dp * (i + if (host != null) 1 else 0)))
            }
            if (host != null || listeners.isNotEmpty()) Spacer(Modifier.width(6.dp))
            Text(
                words?.styled() ?: androidx.compose.ui.text.AnnotatedString(here),
                style = MaterialTheme.typography.bodyMedium,
                color = if (words != null) scheme.onSurface else scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    // The closed room says what happens in it; once it is up, the feed's own lines do.
                    .semantics {
                        contentDescription = words?.spoken ?: here
                        if (!raised) liveRegion = LiveRegionMode.Polite
                    },
            )
            if (waiting > 0) {
                val asked = pluralStringResource(if (private) R.plurals.private_suggestions_line else R.plurals.dj_requests_line, waiting, waiting)
                Text(
                    waiting.toString(),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    color = FaceInk,
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .clip(CircleShape)
                        .background(personColor("requests"))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                        .semantics { contentDescription = asked },
                )
            }
            Row(Modifier.padding(start = 8.dp).clearAndSetSemantics { }, verticalAlignment = Alignment.CenterVertically) {
                if (wordy) {
                    Text(
                        stringResource(if (raised) R.string.room_close else R.string.room_open_hint),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Icon(
                    if (raised) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.KeyboardArrowUp,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
    Spacer(Modifier.height(RoomPanelMath.GAP_DP.dp))
    if (!compact || raised) FaceStrip(send, raised = raised, quick = quick, named = raised && wordy, onReact = onReact, onMore = state::open)
    Spacer(Modifier.height(RoomPanelMath.FOOT_DP.dp))
}

/**
 * The faces to send, [faces]. Closed: the [quick] first ones, a tap each, and a button for the rest. With the room up the row
 * scrolls sideways through all of them (the big ones last), each over its name ([named]; not with large text,
 * which the row has no height for), where the React tray used to cover the room: the feed stays in sight under
 * it while people react.
 */
@Composable
private fun FaceStrip(faces: List<String>, raised: Boolean, quick: Int, named: Boolean, onReact: (String) -> Unit, onMore: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val scroll = rememberScrollState()
    // Lowered again: back to the quick ones.
    LaunchedEffect(raised) { if (!raised) scroll.scrollTo(0) }
    val send: (String) -> Unit = { id ->
        haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
        onReact(id)
    }
    val gap = RoomPanelMath.GAP_DP.dp
    val target = RoomPanelMath.FACES_DP.dp
    BoxWithConstraints(Modifier.fillMaxWidth().height(target)) {
        // The quick ones share the row with the button for the rest, and keep that width when the row scrolls.
        val pill = ((maxWidth - PanelSide * 2 - target - gap * quick) / quick).coerceAtLeast(target)
        val first = faces.take(quick)
        Row(
            Modifier.fillMaxSize().horizontalScroll(scroll, enabled = raised),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.width(PanelSide - gap))
            first.forEach { id -> FacePill(id, named, Modifier.width(pill), onClick = { send(id) }) }
            if (!raised) {
                val more = stringResource(R.string.room_all_reactions)
                Box(
                    Modifier
                        .size(target)
                        .clip(CircleShape)
                        .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f), CircleShape)
                        .clickable(role = Role.Button, onClickLabel = more, onClick = onMore),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.AddReaction, contentDescription = more, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(20.dp))
                }
            } else {
                val (big, small) = faces.drop(quick).partition(::isBigFace)
                small.forEach { id -> FacePill(id, named, Modifier.widthIn(min = pill), onClick = { send(id) }) }
                if (big.isNotEmpty()) Box(Modifier.width(1.dp).height(24.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)))
                big.forEach { id -> FacePill(id, named, Modifier.widthIn(min = pill), onClick = { send(id) }) }
            }
            Spacer(Modifier.width(PanelSide - gap))
        }
    }
}

/**
 * One face to send, a full touch target tall; [named]: over its name ("/shrug"), as the React tray had it. A screen
 * reader says the name, not the face's characters.
 */
@Composable
private fun FacePill(id: String, named: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val face = faceText(id) ?: return
    val name = faceName(id)
    val said = if (isBigFace(id)) stringResource(R.string.room_face_big, faceSpoken(id)) else faceSpoken(id)
    val style = MaterialTheme.typography.titleSmall
    val shape = if (named) MaterialTheme.shapes.medium else CircleShape
    Column(
        modifier
            .height(RoomPanelMath.FACES_DP.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            .tvFocusRing(shape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = said }
            .padding(horizontal = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            face,
            style = style,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            softWrap = false,
            // A wide face on a narrow phone shrinks to its pill rather than losing an end.
            autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = style.fontSize),
            modifier = Modifier.clearAndSetSemantics { },
        )
        if (named && name != null) {
            Text(
                name,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.clearAndSetSemantics { },
            )
        }
    }
}

// ── The body: the open room ──────────────────────────────────────────────────

/** What the open room shows, and what its parts do. The sheets they open are SessionSheets', through [ui]. */
internal class RoomBodyState(
    val room: ListenTogetherState.InRoom,
    val sections: RoomSections,
    val feed: Feed,
    val now: Long,
    val activity: ActivityLog,
    val greet: Boolean,
    val energy: Int,
    val crowd: Crowd,
    val decks: DecksUi?,
    val station: Station?,
)

/**
 * The open room, from the top: what the listener should know right now, the feed (faces included), the phrases,
 * the playing song's crowd line, Up next, the booth's requests (or where the host is, for a listener), the decks,
 * the crowd, and the station (a private session's invite in its place, or at the top while nobody else is here).
 */
@Composable
internal fun ColumnScope.RoomBody(
    s: RoomBodyState,
    ui: SessionUiState,
    onSay: (String) -> Unit,
    onFollow: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val ink = scheme.onSurface
    val muted = scheme.onSurfaceVariant
    val room = s.room

    noticeText(s.sections.notice, room)?.let { RoomNotice(it) }
    if (s.sections.invite == InvitePlace.TOP) InviteCard(room.code, onClick = { ui.invite = true }, modifier = Modifier.padding(top = 10.dp))

    RoomLabel(stringResource(R.string.room_feed_label))
    if (s.feed.lines.isEmpty()) {
        Text(stringResource(R.string.room_feed_empty), style = MaterialTheme.typography.bodyMedium, color = muted, modifier = Modifier.padding(vertical = 6.dp))
    } else {
        val newest = s.feed.lines.last().id
        s.feed.lines.forEach { entry -> key(entry.id) { FeedRow(entry, s.now, newest = entry.id == newest) } }
    }
    // The host keeps everything the room did: a face floats for seconds and the feed keeps a few lines (owner 12-02).
    if (s.sections.seeAll) SeeAllActivity(s.activity, ink = ink, onClick = { ui.activity = true }, modifier = Modifier.heightIn(min = 48.dp))

    if (s.sections.phrases) {
        RoomLabel(stringResource(R.string.room_say_label))
        Phrases(greet = s.greet, onSay = onSay)
    }

    if (s.sections.songCrowd) {
        SongCrowdLine(room.songStats, accent = LocalAlbumChrome.current.accent, muted = muted, modifier = Modifier.fillMaxWidth().padding(top = 14.dp))
    }

    RoomUpNext(room, ink = ink, muted = muted, onClick = { ui.upNext = true }, modifier = Modifier.padding(top = 14.dp))
    s.sections.presence?.let { presence ->
        Text(
            stringResource(
                when (presence) {
                    HostPresence.BOOTH -> R.string.dj_presence_booth
                    HostPresence.BOOTH_AUTO -> R.string.dj_presence_booth_auto
                    HostPresence.AWAY_WAIT -> R.string.dj_presence_away_wait
                    HostPresence.AWAY_AUTO -> R.string.dj_presence_away_auto
                },
                hostName(room) ?: stringResource(R.string.dj_the_host),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = muted,
            modifier = Modifier.padding(top = 6.dp, start = 2.dp),
        )
    }
    s.sections.guestSongs?.let { note ->
        Text(guestSongsText(note, hostName(room)), style = MaterialTheme.typography.bodySmall, color = muted, modifier = Modifier.padding(top = 6.dp, start = 2.dp))
    }
    if (s.sections.requests) {
        RequestsLine(room, ink = ink, muted = muted, onClick = { ui.requests = true }, modifier = Modifier.padding(top = 4.dp).heightIn(min = 48.dp), energy = s.energy)
    }

    if (s.decks != null) DecksCard(s.decks, ink = ink, muted = muted, modifier = Modifier.padding(top = 10.dp))

    CrowdBand(crowd = s.crowd, myId = room.myId, onShowEveryone = { ui.everyone = true }, modifier = Modifier.padding(top = 10.dp), private = room.isPrivate)
    if (s.sections.invite == InvitePlace.FOOT) InviteCard(room.code, onClick = { ui.invite = true }, modifier = Modifier.padding(top = 10.dp))

    if (s.station != null) StationRow(s.station, follow = s.sections.follow, onFollow = onFollow, onAbout = { ui.about = true }, modifier = Modifier.padding(top = 10.dp))
}

@Composable
private fun RoomLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 14.dp, bottom = 6.dp).semantics { heading() },
    )
}

/** What a notice says in full, in the open room; null for none, and for the host being away (the line under Up next says that). */
@Composable
private fun noticeText(notice: SessionNotice?, room: ListenTogetherState.InRoom): String? {
    val host = hostName(room) ?: stringResource(R.string.dj_the_host)
    return when (notice) {
        null, SessionNotice.HOST_AWAY -> null
        SessionNotice.RECONNECTING -> stringResource(R.string.room_notice_reconnecting_long)
        SessionNotice.HOST_PAUSED -> stringResource(if (room.isPrivate) R.string.private_host_paused else R.string.room_host_paused)
        SessionNotice.NOTHING_PLAYING ->
            if (room.isHost) stringResource(R.string.room_notice_nothing_host) else stringResource(R.string.room_notice_nothing_long, host)
        SessionNotice.UNAVAILABLE -> room.track?.let { stringResource(R.string.room_notice_unavailable_long, "${it.title} · ${it.artist}") }
            ?: stringResource(R.string.room_notice_unavailable)
        SessionNotice.WAITING_FOR_HOST -> stringResource(R.string.room_notice_waiting_long, host)
        SessionNotice.LAST_SONG -> stringResource(R.string.room_notice_last_song_long)
        SessionNotice.HOST_GONE -> stringResource(R.string.private_notice_host_gone_long)
        SessionNotice.OTHER_VERSION -> stringResource(R.string.private_notice_version_long)
    }
}

/** What a private session's guest reads under Up next about the songs they add. [host]: the host's name, when known. */
@Composable
internal fun guestSongsText(note: GuestSongsNote, host: String?): String = when (note) {
    GuestSongsNote.ADDS -> stringResource(R.string.private_songs_go_in)
    GuestSongsNote.APPROVED -> stringResource(R.string.private_songs_approved, host ?: stringResource(R.string.dj_the_host))
    GuestSongsNote.HOST_NEEDS_UPDATE ->
        if (host != null) stringResource(R.string.listen_host_needs_update, host) else stringResource(R.string.listen_host_needs_update_unnamed)
}

@Composable
private fun RoomNotice(text: String) {
    val ext = StashTheme.extendedColors
    val shape = MaterialTheme.shapes.medium
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 4.dp)
            .clip(shape)
            .background(ext.glassBackground)
            .border(1.dp, ext.glassBorder, shape)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.Rounded.Info, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

/**
 * One line of the feed: whose it is (their face; the station's mark for the room's own lines), the words, how long
 * ago. The [newest] line is said politely as it arrives or grows, and only it: pulling the room up doesn't read
 * out every line there.
 */
@Composable
private fun FeedRow(entry: Feed.Entry, now: Long, newest: Boolean) {
    val words = feedWords(entry.line) ?: return
    val scheme = MaterialTheme.colorScheme
    val min = minutesAgo(entry.at, now)
    val ago = when {
        min < 1 -> stringResource(R.string.activity_now)
        min < 60 -> stringResource(R.string.activity_minutes, min.toInt())
        else -> stringResource(R.string.activity_hours, (min / 60).toInt(), (min % 60).toString().padStart(2, '0'))
    }
    // A phrase several people said is the room's line, not the first one's.
    val who = entry.who?.takeUnless { (entry.line as? FeedLine.Said)?.let { it.count > 1 } == true }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 34.dp)
            // A face is said by its name.
            .clearAndSetSemantics {
                contentDescription = words.spoken
                if (newest) liveRegion = LiveRegionMode.Polite
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (who != null) {
            PersonAvatar(who, entry.line.personName(), 26.dp)
        } else {
            Box(Modifier.size(26.dp).background(scheme.onSurface.copy(alpha = 0.08f), CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Sensors, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
            }
        }
        Text(
            words.styled(),
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(ago, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, maxLines = 1)
    }
}

/** The 10 phrases, a tap each. "Hi all" is lit for a newcomer's first seconds ([greet]). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Phrases(greet: Boolean, onSay: (String) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val scheme = MaterialTheme.colorScheme
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        RoomProtocol.PHRASES.forEach { id ->
            val words = phraseRes(id)
            val lit = greet && id == "hi"
            // A 40 dp chip in a 48 dp touch target. A phrase this app can't word (a newer app's) isn't offered.
            if (words != null) {
                val source = remember { MutableInteractionSource() }
                Box(
                    Modifier
                        .heightIn(min = 48.dp)
                        .clickable(interactionSource = source, indication = null, role = Role.Button) {
                            haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            onSay(id)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(words),
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = if (lit) scheme.onPrimary else scheme.onSurface,
                        maxLines = 1,
                        modifier = Modifier
                            .heightIn(min = 40.dp)
                            .tvFocusRingOf(source, CircleShape)
                            .clip(CircleShape)
                            .background(if (lit) scheme.primary else scheme.onSurface.copy(alpha = 0.08f))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

/** The station the room belongs to: its name and line, Follow on someone else's, and a tap for the rest (its vote). */
@Composable
private fun StationRow(station: Station, follow: Boolean, onFollow: () -> Unit, onAbout: () -> Unit, modifier: Modifier = Modifier) {
    val ext = StashTheme.extendedColors
    val shape = MaterialTheme.shapes.large
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .tvFocusRing(shape)
            .clip(shape)
            .background(ext.glassBackground)
            .border(1.dp, ext.glassBorder, shape)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.room_about), onClick = onAbout)
            .heightIn(min = 56.dp)
            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(station.name, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val line = station.vibe?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.room_vibe, it) }
                ?: station.hostName?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.room_about_host, it) }
            if (line != null) Text(line, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (follow) FollowPill(following = station.following, ink = scheme.onSurface, onClick = onFollow)
    }
}
