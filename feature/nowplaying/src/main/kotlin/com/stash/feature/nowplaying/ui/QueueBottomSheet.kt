package com.stash.feature.nowplaying.ui

import com.stash.core.ui.components.SheetOptionRow
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.isTv
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvInnerButtons
import com.stash.core.ui.components.tvReorderHandle
import com.stash.core.ui.components.viewAlbumOf
import com.stash.core.ui.components.viewArtistOf
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import com.stash.feature.nowplaying.R
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import coil3.compose.AsyncImage
import com.stash.core.common.primaryArtist
import com.stash.core.model.PlaybackSource
import com.stash.core.model.Track
import com.stash.core.model.shownArt
import com.stash.core.model.shownArtist
import com.stash.core.model.shownTitle
import com.stash.core.ui.components.DragAutoScrollEdge
import com.stash.core.ui.components.DragAutoScrollMaxStep
import com.stash.core.ui.components.DragPickUpHaptic
import com.stash.core.ui.components.autoScrollStep
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import java.util.Collections
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/** A row only on this phone while a browser plays the queue (Remote v2 §6): readable, clearly not playing there. */
private const val DIMMED_ALPHA = 0.45f

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun QueueBottomSheet(
    queue: List<Track>,
    currentIndex: Int,
    accentColor: Color,
    /**
     * A queue too big for the player: its songs before and after the [queue] window (see
     * [com.stash.core.model.PlayerState.queueSongsBefore]). The header counts the whole queue, and
     * the list ends with how many more follow. [orderPosition] is the playing song's place in it
     * ([com.stash.core.model.PlayerState.queuePosition]), -1 for a queue held whole.
     */
    songsBefore: Int = 0,
    songsAfter: Int = 0,
    orderPosition: Int = -1,
    source: PlaybackSource = PlaybackSource.Unknown,
    /** #468: with shuffle on the rows are in play order and cannot be dragged (see below). */
    isShuffleEnabled: Boolean = false,
    onDismiss: () -> Unit,
    onTrackClick: (index: Int) -> Unit,
    onRemoveTrack: (index: Int) -> Unit,
    onMoveTrack: (from: Int, to: Int) -> Unit,
    // Per-track ⋮ menu actions (queue-appropriate subset — no Add to Queue /
    // Delete; swipe removes from the queue). Null = feature disabled.
    onPlayNext: ((Track) -> Unit)? = null,
    onStartRadio: ((Track) -> Unit)? = null,
    onSaveToPlaylist: ((Track) -> Unit)? = null,
    onShare: ((Track) -> Unit)? = null,
    onToggleDownload: ((Track) -> Unit)? = null,
    /**
     * Puts a song swiped out of Up next back at its row ([index] as [onRemoveTrack] took it): the
     * Undo on the "Removed <title>" snackbar each removal shows. Null = no snackbar.
     */
    onRestoreTrack: ((index: Int, track: Track) -> Unit)? = null,
    /** A linked browser plays the queue (Remote v2 §6): the header says "Playing on Chrome on Windows". */
    playingOn: String? = null,
    /**
     * While a browser plays the queue: whether a song is only on this phone (the browser can't play it, it is stepped over).
     * Its row is dimmed, and a tap says so instead of playing it. Null: everything plays here.
     */
    phoneOnly: ((Track) -> Boolean)? = null,
    /**
     * "Play on this phone" on the snackbar a dimmed row's tap shows (Remote v2 §5): the music comes back here and plays that
     * row ([index] as [onTrackClick] takes it). Null: the snackbar only says why.
     */
    onPlayOnPhone: ((index: Int) -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // The sheet is its own window, so its snackbar lives in it (see the host at the bottom).
    val snackbarHostState = remember { SnackbarHostState() }

    // The upcoming track whose ⋮ menu is open (null = closed). Opens a nested
    // TrackOptionsSheet over the queue sheet.
    var menuTrack by remember { mutableStateOf<Track?>(null) }
    // On a TV the menu also moves and removes the row: a remote can't drag or swipe it.
    var menuRow by remember { mutableStateOf<QueueRowMoves?>(null) }
    val tv = isTv()
    val menuEnabled = onPlayNext != null

    // Local mutable copy of upcoming tracks for drag reordering.
    // Swaps happen here visually during drag; committed to player on drag end.
    // Rows are keyed by song (plus which copy, for duplicates), never by position:
    // position keys made every resync after a move or removal slide other songs
    // through the rows, and let a removed row's state leak into its successor.
    // Filled synchronously so the sheet doesn't open on an empty frame.
    val upcomingSource = queue.drop(currentIndex + 1)
    val localQueue = remember { mutableStateListOf<QueueEntry>().apply { addAll(queueEntries(upcomingSource)) } }

    // Sync local queue with source when not dragging. resyncTick replays a sync
    // that was skipped mid-drag when the drop sends no move.
    var draggedIdx by remember { mutableIntStateOf(-1) }
    var resyncTick by remember { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    LaunchedEffect(upcomingSource, resyncTick) {
        if (draggedIdx < 0) {
            // LazyColumn keeps the first visible row's key in place, so a row inserted above it
            // (Play next) would land just above the viewport, unseen. A list showing its top keeps it.
            val atTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
            localQueue.clear()
            localQueue.addAll(queueEntries(upcomingSource))
            if (atTop) listState.requestScrollToItem(0)
        }
    }

    // Where the dragged row started, in local upcoming-list index space, and the
    // current song then: if the song changes mid-drag the local indices are stale.
    var dragStartIdx by remember { mutableIntStateOf(-1) }
    var dragStartCurrent by remember { mutableIntStateOf(-1) }
    // Commit closures live inside pointerInput and outlast recompositions;
    // read currentIndex through updated-state so a track advancing while
    // the sheet is open can't stale the committed absolute indices.
    val liveCurrentIndex by rememberUpdatedState(currentIndex)

    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        dragHandle = null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            QueueHeader(
                trackCount = songsBefore + queue.size + songsAfter,
                // A big queue's own count: after a repeat-all wrap no song is "before" the window.
                currentIndex = if (orderPosition >= 0) orderPosition else songsBefore + currentIndex,
                sourceLabel = source.displayLabel,
                showDragHint = !isShuffleEnabled,
                onClose = onDismiss,
                playingOn = playingOn,
            )

            if (currentIndex in queue.indices) {
                CurrentTrackRow(queue[currentIndex], accentColor)
            }

            if (localQueue.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.np_queue_up_next),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 8.dp),
                )
            }

            val phoneOnlyLabel = stringResource(R.string.play_on_queue_phone_only)
            val resources = LocalContext.current.resources
            val playOnPhoneLabel = stringResource(R.string.play_on_queue_play_here)
            var dragOffsetY by remember { mutableFloatStateOf(0f) }
            var itemHeight by remember { mutableIntStateOf(0) }

            // Edge auto-scroll (issue #319): holding a dragged row near the
            // sheet's top/bottom scrolls the list under it, so ONE gesture
            // can carry a track from deep in the queue to the top.
            val scope = rememberCoroutineScope()
            val density = LocalDensity.current
            // The light tick as a row is picked up, as in every reorderable list (DragPickUpHaptic).
            val haptics = LocalHapticFeedback.current
            val edgePx = with(density) { DragAutoScrollEdge.toPx() }
            val maxStepPx = with(density) { DragAutoScrollMaxStep.toPx() }
            var autoScrollJob by remember { mutableStateOf<Job?>(null) }
            var settleJob by remember { mutableStateOf<Job?>(null) }

            // "Removed <title> · Undo" after a swipe or TalkBack's Remove. The removal has already
            // happened (the next song can't play a song you just took out while a snackbar waits);
            // Undo puts it back on its row. One offer at a time: a new removal replaces the last.
            val offerUndo: (Int, Track) -> Unit = { index, track ->
                val restore = onRestoreTrack
                if (restore != null) {
                    scope.launch {
                        snackbarHostState.currentSnackbarData?.dismiss()
                        val result = snackbarHostState.showSnackbar(
                            message = resources.getString(R.string.np_queue_removed_track, track.title),
                            actionLabel = resources.getString(R.string.np_undo),
                            duration = SnackbarDuration.Long,
                        )
                        if (result == SnackbarResult.ActionPerformed) restore(index, track)
                    }
                }
            }

            // One swap of the dragged row with its neighbour ([dir] = -1 up, +1 down).
            // LazyColumn keeps the first visible row's key pinned when rows move, so a
            // swap at the top would scroll the list under the finger; re-requesting the
            // current position keeps it still.
            val swapDragged = { dir: Int ->
                val from = draggedIdx
                val to = from + dir
                val first = listState.firstVisibleItemIndex
                if (from == first || to == first) {
                    listState.requestScrollToItem(first, listState.firstVisibleItemScrollOffset)
                }
                Collections.swap(localQueue, from, to)
                draggedIdx = to
                dragOffsetY -= dir * itemHeight
            }

            // Swap normalization shared by finger movement AND auto-scroll:
            // whenever the accumulated offset crosses half a row, swap and
            // re-anchor. Auto-scroll moves rows under a stationary finger,
            // so it must normalize too — drag events alone would miss it.
            val normalizeSwaps = {
                if (draggedIdx >= 0 && itemHeight > 0) {
                    val half = itemHeight / 2
                    while (dragOffsetY < -half && draggedIdx > 0) swapDragged(-1)
                    while (dragOffsetY > half && draggedIdx < localQueue.lastIndex) swapDragged(1)
                }
            }

            // The whole drag commits as ONE move: its net effect is "take the
            // row from where it started to where it was dropped" — exactly the
            // remove-then-insert the player's moveInQueue performs. Replaying
            // per-slot swaps as N separate player calls raced the queue
            // round-trip and could snap the row back to its old place on drop.
            // The row then eases from the finger into its slot instead of snapping.
            val commitDrag = {
                autoScrollJob?.cancel()
                autoScrollJob = null
                val committed = dragStartIdx >= 0 && draggedIdx >= 0 && dragStartIdx != draggedIdx &&
                    liveCurrentIndex == dragStartCurrent
                if (committed) {
                    onMoveTrack(
                        liveCurrentIndex + 1 + dragStartIdx,
                        liveCurrentIndex + 1 + draggedIdx,
                    )
                }
                dragStartIdx = -1
                settleJob = scope.launch {
                    animate(dragOffsetY, 0f, animationSpec = tween(150)) { v, _ -> dragOffsetY = v }
                    draggedIdx = -1
                    // No move went out, so no player update will resync the list.
                    if (!committed) resyncTick++
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f, fill = false),
                userScrollEnabled = draggedIdx < 0,
            ) {
                itemsIndexed(
                    items = localQueue,
                    key = { _, entry -> entry.uid },
                ) { idx, entry ->
                    val track = entry.track
                    val isDragging = idx == draggedIdx
                    val dimmed = phoneOnly != null && remember(track, phoneOnly) { phoneOnly(track) }
                    val queueIndex = currentIndex + 1 + idx
                    // The item's index shifts under an active drag as rows swap;
                    // pointerInput's coroutine captures values at launch, so it
                    // reads the live index through this instead.
                    val currentIdx by rememberUpdatedState(idx)

                    // Swipe to remove, by distance only: the row leaves when it is past
                    // half its width as the finger lifts. Fling speed is ignored, so a
                    // flick or a diagonal scroll can't remove a track (Material's swipe
                    // box removed on any flick over 125 dp/s, and that can't be tuned).
                    var swipeX by remember { mutableFloatStateOf(0f) }
                    var rowWidthPx by remember { mutableIntStateOf(0) }

                    // Remove and reorder as accessibility actions: the swipe and the handle
                    // drag are touch gestures only, so TalkBack and switch-access users could
                    // neither take a song out of Up Next nor move it. Both look the row up by
                    // uid at the moment of the action, as the swipe does.
                    val removeEntry: () -> Boolean = {
                        val i = localQueue.indexOfFirst { it.uid == entry.uid }
                        if (i >= 0) {
                            localQueue.removeAt(i)
                            onRemoveTrack(liveCurrentIndex + 1 + i)
                            offerUndo(liveCurrentIndex + 1 + i, entry.track)
                        }
                        i >= 0
                    }
                    val moveEntry: (Int) -> Boolean = { dir ->
                        val i = localQueue.indexOfFirst { it.uid == entry.uid }
                        val j = i + dir
                        val canMove = i >= 0 && j in localQueue.indices && draggedIdx < 0
                        if (canMove) {
                            Collections.swap(localQueue, i, j)
                            onMoveTrack(liveCurrentIndex + 1 + i, liveCurrentIndex + 1 + j)
                        }
                        canMove
                    }
                    val openMenu: () -> Unit = {
                        menuTrack = track
                        menuRow = if (tv) QueueRowMoves(moveEntry.takeIf { !isShuffleEnabled }, removeEntry) else null
                    }

                    Box(
                        // The held row follows the finger through its offset, so it must not
                        // also get animateItem's slide: that tugged it back a row on every swap.
                        modifier = if (isDragging) Modifier
                            .zIndex(10f)
                            .offset { IntOffset(0, dragOffsetY.roundToInt()) }
                            .shadow(8.dp, RoundedCornerShape(8.dp))
                        else Modifier.animateItem().onSizeChanged { rowWidthPx = it.width },
                    ) {
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .background(
                                    MaterialTheme.colorScheme.errorContainer.copy(
                                        alpha = if (rowWidthPx > 0) (abs(swipeX) / (rowWidthPx / 2f)).coerceIn(0f, 1f) else 0f,
                                    ),
                                ),
                        )
                        Row(
                            modifier = Modifier
                                .offset { IntOffset(swipeX.roundToInt(), 0) }
                                .draggable(
                                    orientation = Orientation.Horizontal,
                                    enabled = draggedIdx < 0 && !listState.isScrollInProgress,
                                    state = rememberDraggableState { delta -> swipeX += delta },
                                    onDragStopped = {
                                        if (rowWidthPx > 0 && abs(swipeX) > rowWidthPx / 2f) {
                                            animate(swipeX, sign(swipeX) * rowWidthPx, animationSpec = tween(150)) { v, _ -> swipeX = v }
                                            // Look the row up now: the song may have changed since it was drawn.
                                            val i = localQueue.indexOfFirst { it.uid == entry.uid }
                                            if (i >= 0) {
                                                localQueue.removeAt(i)
                                                onRemoveTrack(liveCurrentIndex + 1 + i)
                                                offerUndo(liveCurrentIndex + 1 + i, entry.track)
                                            }
                                        } else {
                                            animate(swipeX, 0f) { v, _ -> swipeX = v }
                                        }
                                    },
                                )
                                .fillMaxWidth()
                                .background(
                                    if (isDragging) MaterialTheme.colorScheme.surfaceVariant
                                    else MaterialTheme.colorScheme.surface,
                                )
                                .tvInnerButtons()
                                .tvFocusRing()
                                .combinedClickable(onLongClick = openMenu.takeIf { tv && menuEnabled }) {
                                    if (dimmed) {
                                        scope.launch {
                                            snackbarHostState.currentSnackbarData?.dismiss()
                                            val result = snackbarHostState.showSnackbar(
                                                message = resources.getString(R.string.play_on_queue_phone_only_tap, track.title),
                                                actionLabel = playOnPhoneLabel.takeIf { onPlayOnPhone != null },
                                                withDismissAction = onPlayOnPhone == null,
                                                duration = SnackbarDuration.Long,
                                            )
                                            if (result == SnackbarResult.ActionPerformed) onPlayOnPhone?.invoke(queueIndex)
                                        }
                                    } else {
                                        onTrackClick(queueIndex)
                                    }
                                }
                                .semantics {
                                    customActions = buildList {
                                        add(CustomAccessibilityAction(resources.getString(R.string.np_a11y_remove_from_queue)) { removeEntry() })
                                        // No reordering under shuffle (#468), as for the drag handle.
                                        if (!isShuffleEnabled) {
                                            add(CustomAccessibilityAction(resources.getString(R.string.listen_a11y_move_up)) { moveEntry(-1) })
                                            add(CustomAccessibilityAction(resources.getString(R.string.listen_a11y_move_down)) { moveEntry(1) })
                                        }
                                    }
                                }
                                .padding(start = 20.dp, end = 4.dp, top = 8.dp, bottom = 8.dp)
                                // Only on this phone, while a browser plays: dimmed, still movable and removable.
                                .alpha(if (dimmed) DIMMED_ALPHA else 1f),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            QueueTrackArt(track)
                            Spacer(Modifier.width(12.dp))
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = track.shownTitle,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    com.stash.core.ui.components.FlacBadge(
                                        fileFormat = track.fileFormat,
                                        bitsPerSample = track.bitsPerSample,
                                        sampleRateHz = track.sampleRateHz,
                                    )
                                }
                                Text(
                                    text = if (dimmed) {
                                        phoneOnlyLabel
                                    } else {
                                        remember(track.shownArtist) { track.shownArtist.primaryArtist() }
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            // Per-track ⋮ menu (the song's actions). Disabled,
                            // not hidden, while dragging: hiding it reflowed the
                            // title at pick-up.
                            if (menuEnabled) {
                                IconButton(
                                    onClick = openMenu,
                                    enabled = !isDragging,
                                    modifier = Modifier.size(40.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.MoreVert,
                                        contentDescription = stringResource(R.string.np_cd_track_options),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                            // Drag handle - hidden under shuffle (#468): a controller cannot
                            // rewrite Media3's shuffle order, so a drag would move nothing.
                            if (isShuffleEnabled) {
                                androidx.compose.foundation.layout.Spacer(modifier = Modifier.size(48.dp))
                            } else Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .pointerInput(entry.uid) {
                                        // Starts on touch, no long press: during the long-press
                                        // wait a sideways twitch went to the swipe and removed
                                        // the row instead of dragging it.
                                        detectDragGestures(
                                            onDragStart = {
                                                settleJob?.cancel()
                                                draggedIdx = currentIdx
                                                dragStartIdx = currentIdx
                                                dragStartCurrent = liveCurrentIndex
                                                dragOffsetY = 0f
                                                haptics.performHapticFeedback(DragPickUpHaptic)
                                                // Measure item height
                                                val info = listState.layoutInfo.visibleItemsInfo
                                                    .firstOrNull { it.index == currentIdx }
                                                if (info != null) itemHeight = info.size
                                                // Frame loop for the whole drag; step is 0
                                                // while the row rides mid-viewport.
                                                autoScrollJob?.cancel()
                                                autoScrollJob = scope.launch {
                                                    while (isActive) {
                                                        withFrameNanos { }
                                                        val layout = listState.layoutInfo
                                                        val dragged = layout.visibleItemsInfo
                                                            .firstOrNull { it.index == draggedIdx }
                                                            ?: continue
                                                        val viewportPx = (layout.viewportEndOffset -
                                                            layout.viewportStartOffset).toFloat()
                                                        val step = autoScrollStep(
                                                            visualTop = dragged.offset + dragOffsetY,
                                                            visualBottom = dragged.offset + dragOffsetY + dragged.size,
                                                            viewportPx = viewportPx,
                                                            edgePx = edgePx,
                                                            maxStepPx = maxStepPx,
                                                        )
                                                        if (step != 0f) {
                                                            // scrollBy returns what actually moved —
                                                            // at the list bounds it tapers to zero.
                                                            val consumed = listState.scrollBy(step)
                                                            dragOffsetY += consumed
                                                            normalizeSwaps()
                                                        }
                                                    }
                                                }
                                            },
                                            onDrag = { change, amount ->
                                                change.consume()
                                                dragOffsetY += amount.y
                                                normalizeSwaps()
                                            },
                                            onDragEnd = { commitDrag() },
                                            // A stolen pointer (sheet grab, palm
                                            // rejection) commits the row where it
                                            // visibly sits instead of silently
                                            // snapping the whole drag back.
                                            onDragCancel = { commitDrag() },
                                        )
                                    }
                                    .tvReorderHandle { moveEntry(it) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DragHandle,
                                    contentDescription = stringResource(R.string.np_cd_drag_reorder),
                                    tint = if (isDragging) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        }
                    }
                }
                // A big queue: the player holds a window of it; the rest comes as it plays.
                if (songsAfter > 0) {
                    item(key = "more-after") {
                        Text(
                            text = moreSongsLabel(songsAfter, resources),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 12.dp),
                        )
                    }
                }
            }

            if (localQueue.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (songsAfter > 0) moreSongsLabel(songsAfter, resources) else stringResource(R.string.np_queue_no_upcoming),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            // The Undo snackbar, floating over the bottom of the list: laid out with no height
            // and drawn upward from the sheet's bottom, so it never pushes the rows around.
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.layout { measurable, constraints ->
                    val bar = measurable.measure(constraints.copy(minHeight = 0))
                    layout(bar.width, 0) { bar.place(0, -bar.height) }
                },
            ) { data ->
                Snackbar(snackbarData = data, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            }
        }
    }

    // ── Per-track options, opened over the queue by a row's ⋮ ────────────────
    // Queue-appropriate subset: Add-to-Queue and Delete are omitted (the track
    // is already queued; swipe removes it), so those rows don't render.
    // View Album / View Artist close the queue too: the page opens behind it (the player, if open, steps aside).
    val musicPages = com.stash.core.ui.components.LocalMusicPages.current
    menuTrack?.let { t ->
        val menuSheetState = rememberModalBottomSheetState()
        val row = menuRow
        StashModalBottomSheet(
            tvScrolls = true,
            onDismissRequest = { menuTrack = null },
            sheetState = menuSheetState,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            com.stash.core.ui.components.TrackOptionsSheet(
                track = t,
                onPlayNext = { onPlayNext?.invoke(it); menuTrack = null },
                onSaveToPlaylist = { onSaveToPlaylist?.invoke(it); menuTrack = null },
                onDismiss = { menuTrack = null },
                onStartRadio = onStartRadio?.let { cb -> { track: Track -> cb(track); menuTrack = null } },
                onShare = onShare?.let { cb -> { track: Track -> cb(track); menuTrack = null } },
                onViewAlbum = musicPages.viewAlbumOf { menuTrack = null; onDismiss() },
                onViewArtist = musicPages.viewArtistOf { menuTrack = null; onDismiss() },
                onDownload = onToggleDownload?.let { cb -> { track: Track -> cb(track); menuTrack = null } },
                onRemoveDownload = onToggleDownload?.let { cb -> { track: Track -> cb(track); menuTrack = null } },
                extraOptions = if (row == null) null else {
                    { QueueRowOptions(row, onRemoved = { menuTrack = null }) }
                },
            )
        }
    }
}

// ---------------------------------------------------------------------------

/** What a TV's queue menu does to its row: [move] takes -1 (up) or 1 (down) and is null under shuffle (#468). */
private class QueueRowMoves(val move: ((Int) -> Boolean)?, val remove: () -> Boolean)

/** The rows [QueueRowMoves] adds to the song's menu. Move leaves the menu open, to move the song further. */
@Composable
private fun QueueRowOptions(row: QueueRowMoves, onRemoved: () -> Unit) {
    val move = row.move
    if (move != null) {
        SheetOptionRow(Icons.Default.KeyboardArrowUp, stringResource(R.string.tv_queue_move_up), onClick = { move(-1) })
        SheetOptionRow(Icons.Default.KeyboardArrowDown, stringResource(R.string.tv_queue_move_down), onClick = { move(1) })
    }
    SheetOptionRow(
        Icons.Default.RemoveCircleOutline,
        stringResource(R.string.tv_queue_remove),
        onClick = {
            onRemoved()
            row.remove()
        },
    )
}

/**
 * A queue row with a stable identity: [uid] is the song plus which copy of it
 * this is, so it survives swaps, resyncs and removals elsewhere in the queue,
 * and LazyColumn item identity (and an active drag gesture) stays with the song.
 */
internal class QueueEntry(val uid: String, val track: Track)

/** [tracks] as rows keyed `"<track id>:<copy number>"`, unique even when a song is queued twice. */
internal fun queueEntries(tracks: List<Track>): List<QueueEntry> {
    val copies = HashMap<Long, Int>()
    return tracks.map { t -> QueueEntry("${t.id}:${copies.merge(t.id, 1) { a, b -> a + b }}", t) }
}

@Composable
private fun QueueHeader(
    trackCount: Int,
    currentIndex: Int,
    sourceLabel: String,
    showDragHint: Boolean,
    onClose: () -> Unit,
    playingOn: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 8.dp, top = 16.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.np_queue_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            if (sourceLabel.isNotBlank()) {
                Text(
                    stringResource(R.string.np_queue_playing_from, sourceLabel),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (playingOn != null) {
                Text(
                    stringResource(R.string.play_on_playing_on, playingOn),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (trackCount > 0) {
                Text(
                    stringResource(R.string.np_queue_track_position, currentIndex + 1, trackCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        // Shuffle turns dragging off (the handle is hidden), so the hint goes too.
        if (showDragHint) {
            Text(
                stringResource(R.string.np_queue_drag_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            )
        }
        IconButton(onClick = onClose) {
            Icon(Icons.Default.Close, stringResource(R.string.room_close), Modifier.size(24.dp))
        }
    }
}

@Composable
private fun CurrentTrackRow(track: Track, accentColor: Color) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(accentColor.copy(alpha = 0.1f))
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        QueueTrackArt(track)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    track.shownTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = accentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                com.stash.core.ui.components.FlacBadge(
                    fileFormat = track.fileFormat,
                    bitsPerSample = track.bitsPerSample,
                    sampleRateHz = track.sampleRateHz,
                    tint = accentColor,
                )
            }
            Text(
                remember(track.shownArtist) { track.shownArtist.primaryArtist() },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Icon(Icons.Default.GraphicEq, stringResource(R.string.np_cd_now_playing), tint = accentColor, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun QueueTrackArt(track: Track) {
    val artUrl = track.shownArt
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        if (artUrl != null) {
            AsyncImage(artUrl, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(Icons.Default.MusicNote, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
        }
    }
}

/** "And 72,000 more songs": the rest of a big queue, after the rows the sheet lists. */
internal fun moreSongsLabel(count: Int, resources: android.content.res.Resources): String =
    resources.getQuantityString(R.plurals.np_queue_more_songs, count, java.text.NumberFormat.getIntegerInstance().format(count))
