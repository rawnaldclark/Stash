package com.stash.feature.library

import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.PlaylistAddCheck
import androidx.compose.material.icons.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.stash.core.data.mix.MixBuildState
import com.stash.core.media.BulkPlayAction
import com.stash.core.model.MusicSource
import com.stash.core.model.Playlist
import com.stash.core.model.PlaylistType
import com.stash.core.model.Track
import com.stash.core.ui.components.VerticalScrollbar
import com.stash.core.ui.components.NowPlayingJumpChip
import com.stash.core.ui.components.DetailTrackRow
import com.stash.core.ui.components.SearchFilterBar
import com.stash.core.ui.components.SourceIndicator
import com.stash.core.ui.components.buttons.Button
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.buttons.OutlinedButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.playlistSourceMarks
import com.stash.core.ui.components.TrackOptionsSheet
import com.stash.core.ui.components.LocalMusicPages
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.components.tvReorderHandle
import com.stash.core.ui.components.viewAlbumOf
import com.stash.core.ui.components.viewArtistOf
import com.stash.core.ui.selection.RemoveDownloadsConfirmDialog
import com.stash.core.ui.selection.SelectionAction
import com.stash.core.ui.selection.removeDownloadsNeedsConfirm
import com.stash.core.ui.selection.SelectionScaffoldOverlay
import com.stash.core.ui.selection.rememberSelectionState
import com.stash.core.ui.theme.StashTheme
import com.stash.core.ui.util.formatTotalDuration
import com.stash.core.ui.components.bottomChromePadding
import com.stash.core.ui.components.isTv
import com.stash.core.ui.components.sheetBarsFollow

/**
 * Playlist Detail screen entry point.
 *
 * Displays the playlist header (artwork, name, source, action buttons)
 * followed by a scrollable track list. Tapping a track starts playback;
 * long-pressing opens a bottom sheet with queue actions.
 *
 * @param onBack   Callback invoked when the back arrow is tapped.
 * @param viewModel Injected via Hilt; extracts `playlistId` from nav args.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistDetailScreen(
    onBack: () -> Unit,
    onSelectionModeChanged: (Boolean) -> Unit = {},
    /**
     * A toggle the app hands in for a Stash Mix's page, beside its Download button: today Daily Discover's "Your record"
     * (feature:record decides whether this mix is Daily Discover and whether there is an import, and draws nothing
     * otherwise). It gets the playlist id and a modifier.
     */
    stashMixRow: (@Composable (playlistId: Long, modifier: Modifier) -> Unit)? = null,
    viewModel: PlaylistDetailViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val tappedTrackId by viewModel.tappedTrackId.collectAsStateWithLifecycle()
    val buildState by viewModel.buildState.collectAsStateWithLifecycle()
    val bulkPlayInFlight by viewModel.bulkPlayInFlight.collectAsStateWithLifecycle()
    // An active follow (spec §6) is read-only: no delete, no batch delete, no cover change.
    val follow by viewModel.follow.collectAsStateWithLifecycle()
    val readOnly = follow?.readOnly == true
    // A saved album (Library › Albums) keeps the album's own order and cover: no Edit order, no
    // cover change. Its header names the album's artist.
    val savedAlbum = state.playlist?.let { com.stash.core.data.album.SavedAlbums.isSavedAlbum(it) } == true
    val albumArtist = remember(savedAlbum, state.tracks) {
        if (savedAlbum) com.stash.core.data.album.SavedAlbums.leadArtist(state.tracks.map { it.artist }) else null
    }
    // The page's Download button (#474); null on pages that have none.
    val downloadButton by viewModel.downloadButton.collectAsStateWithLifecycle()
    val extendedColors = StashTheme.extendedColors

    // Bottom sheet state for the ⋮ track menu.
    var selectedTrack by remember { mutableStateOf<Track?>(null) }
    var trackToShare by remember { mutableStateOf<Track?>(null) }
    var trackToSave by remember { mutableStateOf<Track?>(null) }
    var trackToDelete by remember { mutableStateOf<Track?>(null) }
    var showShareSheet by rememberSaveable { mutableStateOf(viewModel.openShare) }
    val sheetState = rememberModalBottomSheetState()

    // Multi-select state. `isActive` (non-empty selection) drives the contextual
    // chrome and is signalled out so the host can hide the mini-player (Task 7).
    val selection = rememberSelectionState()
    LaunchedEffect(selection.isActive) { onSelectionModeChanged(selection.isActive) }
    BackHandler(enabled = selection.isActive) { selection.clear() }

    // Batch-flow flags: distinguish the batch Save / Delete surfaces from the
    // single-track paths that share the same sheet/dialog composables.
    var showBatchSave by remember { mutableStateOf(false) }
    var showBatchDelete by remember { mutableStateOf(false) }

    // Snackbar for the cascade-removal summary so users see what
    // happened (e.g. "Kept on disk — also in Liked Songs").
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        viewModel.userMessages.collect { snackbarHostState.showSnackbar(it) }
    }
    val userPlaylists by viewModel.userPlaylists.collectAsStateWithLifecycle(initialValue = emptyList())

    // The listener's own playlist: its name is theirs to change, and while it is empty the page says how to fill it.
    val canRename = !readOnly && state.playlist?.let { com.stash.core.data.repository.OwnPlaylists.canRename(it) } == true
    var renaming by rememberSaveable { mutableStateOf(false) }
    if (renaming) state.playlist?.let { playlist ->
        com.stash.core.ui.components.PlaylistNameDialog(
            title = stringResource(R.string.playlist_rename),
            confirmLabel = stringResource(R.string.playlist_rename_confirm),
            initialName = playlist.name,
            onConfirm = { renaming = false; viewModel.renamePlaylist(it) },
            onDismiss = { renaming = false },
        )
    }

    // The sort sheet: the Library's own, with this page's sorts only.
    var sortOpen by remember { mutableStateOf(false) }
    if (sortOpen) {
        LibrarySortFilterSheet(
            sortOrder = state.sortOrder,
            sortList = SortList.PLAYLIST_PAGE,
            showSourceFilter = false,
            onSortSelected = viewModel::setSortOrder,
            onDismiss = { sortOpen = false },
            title = stringResource(R.string.library_sort_sheet_title_sort_only),
        )
    }

    // Image picker for custom playlist cover art
    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        val playlist = state.playlist ?: return@rememberLauncherForActivityResult
        if (uri != null) {
            viewModel.setPlaylistImage(playlist.id, uri)
        }
    }

    val listState = rememberLazyListState()

    // ── Edit order ──────────────────────────────────────────────────────────
    val editingOrder by viewModel.editingOrder.collectAsStateWithLifecycle()
    val customOrder by viewModel.customOrder.collectAsStateWithLifecycle()
    BackHandler(enabled = editingOrder) { viewModel.stopEditOrder() }
    var confirmResetOrder by remember { mutableStateOf(false) }
    // The rows while editing: a drag swaps them here; the drop saves one move.
    val orderRows = remember { mutableStateListOf<Track>() }
    var draggedIdx by remember { mutableIntStateOf(-1) }
    var dragStartIdx by remember { mutableIntStateOf(-1) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var rowHeight by remember { mutableIntStateOf(0) }
    var resyncTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.tracks, resyncTick) {
        if (draggedIdx < 0) {
            orderRows.clear()
            orderRows.addAll(state.tracks)
        }
    }
    val dragScope = rememberCoroutineScope()
    var edgeScrollJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val swapDragged = { by: Int ->
        val to = draggedIdx + by
        orderRows.add(to, orderRows.removeAt(draggedIdx))
        draggedIdx = to
        dragOffsetY -= by * rowHeight
    }
    val normalizeSwaps = {
        if (draggedIdx >= 0 && rowHeight > 0) {
            val half = rowHeight / 2
            while (dragOffsetY < -half && draggedIdx > 0) swapDragged(-1)
            while (dragOffsetY > half && draggedIdx < orderRows.lastIndex) swapDragged(1)
        }
    }
    /** Saves the drag as one move, by the neighbours it was dropped between. */
    val commitOrderDrag = {
        edgeScrollJob?.cancel()
        val from = dragStartIdx
        val to = draggedIdx
        if (from >= 0 && to >= 0 && from != to) {
            viewModel.moveTrack(orderRows[to].id, orderRows.getOrNull(to + 1)?.id, orderRows.getOrNull(to - 1)?.id)
        }
        dragStartIdx = -1
        dragScope.launch {
            androidx.compose.animation.core.animate(dragOffsetY, 0f, animationSpec = androidx.compose.animation.core.tween(150)) { v, _ -> dragOffsetY = v }
            draggedIdx = -1
            if (from == to) resyncTick++
        }
    }
    /** TalkBack's moves: one place, or to either end. */
    val moveByAction = { idx: Int, to: Int ->
        val target = to.coerceIn(0, orderRows.lastIndex)
        if (target != idx) {
            orderRows.add(target, orderRows.removeAt(idx))
            viewModel.moveTrack(orderRows[target].id, orderRows.getOrNull(target + 1)?.id, orderRows.getOrNull(target - 1)?.id)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        if (state.isLoading) {
            // -- Loading indicator centered on screen --
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = MaterialTheme.colorScheme.primary,
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                userScrollEnabled = draggedIdx < 0,
                // Task 7 hides the mini-player while selecting, but the bottom
                // selection bar (~100dp + nav insets) then takes its place. Pad
                // enough that the last row clears it in either state.
                contentPadding = PaddingValues(bottom = bottomChromePadding(if (selection.isActive) 140.dp else 120.dp)),
            ) {
                // ── Header section ──────────────────────────────────────
                item(key = "header") {
                    PlaylistHeader(
                        state = state,
                        bulkPlayInFlight = bulkPlayInFlight,
                        onBack = onBack,
                        onPlayAll = { viewModel.playAll() },
                        onShuffle = { viewModel.shuffleAll() },
                        onToggleSearch = { viewModel.toggleSearch() },
                        onShare = { showShareSheet = true },
                        readOnly = readOnly,
                        albumArtist = albumArtist,
                        onRename = { renaming = true }.takeIf { canRename },
                        onSetImage = {
                            imagePickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                    )
                }

                // ── Download button (#474), and beside it a Stash Mix's own toggle (Daily Discover: Your record) ──
                // A followed mix has its Download in its follow block.
                val mix = state.playlist?.takeIf { it.type == PlaylistType.STASH_MIX }
                // With no songs there is nothing to download, and "Downloaded" would be said of nothing.
                val button = downloadButton?.takeIf { !it.followed && !state.noSongs }
                if (button != null || (stashMixRow != null && mix != null)) {
                    item(key = "download") {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(start = HeaderGutter, end = HeaderGutter, bottom = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // The Download button gives way first on a narrow screen (its label ellipsizes).
                            button?.let {
                                DownloadButton(
                                    state = it,
                                    onClick = { viewModel.toggleDownload() },
                                    onTurnOff = { viewModel.turnDownloadOff() },
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                            }
                            if (stashMixRow != null && mix != null) stashMixRow(mix.id, Modifier)
                        }
                    }
                }

                // ── Followed mix: sharer, Download, Unfollow ────────────
                follow?.takeIf { it.readOnly }?.let { f ->
                    item(key = "follow") {
                        Column(Modifier.fillMaxWidth().padding(horizontal = HeaderGutter, vertical = 8.dp)) {
                            val sharer = f.sharedBy ?: stringResource(R.string.playlist_following_friend)
                            Text(
                                stringResource(R.string.playlist_following_from, sharer),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            downloadButton?.takeIf { it.followed }?.let { button ->
                                DownloadButton(
                                    state = button,
                                    onClick = { viewModel.toggleDownload() },
                                    onTurnOff = { viewModel.turnDownloadOff() },
                                    modifier = Modifier.padding(top = 8.dp),
                                )
                            }
                            // Unfollow removes the playlist (and can take its downloads): second tap confirms.
                            var confirmUnfollow by remember { mutableStateOf(false) }
                            TextButton(onClick = { if (confirmUnfollow) viewModel.unfollow(onBack) else confirmUnfollow = true }) {
                                Text(
                                    stringResource(if (confirmUnfollow) R.string.playlist_unfollow_confirm else R.string.playlist_unfollow),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }

                // ── Search filter bar ───────────────────────────────────
                if (state.showSearch) {
                    item(key = "search") {
                        SearchFilterBar(
                            query = state.searchQuery,
                            onQueryChanged = viewModel::onSearchQueryChanged,
                            onClear = viewModel::clearSearch,
                        )
                    }
                }

                // ── Edit order ──────────────────────────────────────────
                if (editingOrder) {
                    item(key = "order-bar") {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(start = HeaderGutter, end = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                stringResource(R.string.playlist_order_drag_hint),
                                style = MaterialTheme.typography.bodyMedium,
                                color = extendedColors.textTertiary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { viewModel.stopEditOrder() }) { Text(stringResource(R.string.playlist_order_done)) }
                        }
                    }
                } else if (!savedAlbum && !selection.isActive && state.searchQuery.isEmpty() && state.tracks.size >= 2) {
                    item(key = "order-edit") {
                        // 8dp and a text button's own 12dp line the sort up with the header's text.
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = HeaderGutter - 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // It gives way first on a narrow screen (its label ellipsizes).
                            TextButton(onClick = { sortOpen = true }, modifier = Modifier.weight(1f, fill = false)) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Sort,
                                    contentDescription = stringResource(R.string.library_sort_artist_page_button),
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = stringResource(SortList.PLAYLIST_PAGE.labelRes(state.sortOrder)),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(onClick = { selection.clear(); viewModel.startEditOrder() }) { Text(stringResource(R.string.playlist_order_edit)) }
                        }
                    }
                }

                // ── Empty search results ───────────────────────────────
                if (state.tracks.isEmpty() && state.searchQuery.isNotEmpty()) {
                    item(key = "no-results") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 48.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.library_no_matching_songs),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                // ── Custom-mix building / empty state ───────────────────
                // A freshly created mix populates asynchronously; show a
                // "Building…" state instead of a blank body, and a clear
                // "found nothing" state if discovery comes up empty.
                if (state.tracks.isEmpty() && state.searchQuery.isEmpty()) {
                    when (buildState) {
                        MixBuildState.BUILDING -> item(key = "mix-building") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 56.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                                Text(
                                    text = stringResource(R.string.playlist_mix_building_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(R.string.playlist_mix_building_body),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    modifier = Modifier.padding(horizontal = 32.dp),
                                )
                            }
                        }
                        MixBuildState.EMPTY -> item(key = "mix-empty") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 56.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.playlist_mix_empty_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(R.string.playlist_mix_empty_body),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    modifier = Modifier.padding(horizontal = 32.dp),
                                )
                            }
                        }
                        MixBuildState.READY -> if (state.noSongs && canRename) item(key = "playlist-empty") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 56.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.playlist_empty_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(R.string.playlist_empty_hint),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    modifier = Modifier.padding(horizontal = 32.dp),
                                )
                            }
                        }
                    }
                }

                // ── Track list: editing ─────────────────────────────────
                if (editingOrder) itemsIndexed(
                    items = orderRows,
                    key = { _, track -> track.id },
                ) { index, track ->
                    val isDragging = index == draggedIdx
                    val liveIdx by rememberUpdatedState(index)
                    Column(
                        Modifier
                            .zIndex(if (isDragging) 1f else 0f)
                            .graphicsLayer {
                                if (isDragging) {
                                    translationY = dragOffsetY
                                    shadowElevation = 8.dp.toPx()
                                }
                            }
                            .background(if (isDragging) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent),
                    ) {
                        DetailTrackRow(
                            track = track,
                            trackNumber = index + 1,
                            isPlaying = track.id == state.currentlyPlayingTrackId,
                            onClick = {},
                            onLongPress = {},
                            trailing = {
                                val moveDesc = stringResource(R.string.playlist_cd_move_song, track.title)
                                val moveUpLabel = stringResource(R.string.playlist_a11y_move_up)
                                val moveDownLabel = stringResource(R.string.playlist_a11y_move_down)
                                val moveBeginningLabel = stringResource(R.string.playlist_a11y_move_beginning)
                                val moveEndLabel = stringResource(R.string.playlist_a11y_move_end)
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .semantics {
                                            contentDescription = moveDesc
                                            customActions = listOf(
                                                CustomAccessibilityAction(moveUpLabel) { moveByAction(liveIdx, liveIdx - 1); true },
                                                CustomAccessibilityAction(moveDownLabel) { moveByAction(liveIdx, liveIdx + 1); true },
                                                CustomAccessibilityAction(moveBeginningLabel) { moveByAction(liveIdx, 0); true },
                                                CustomAccessibilityAction(moveEndLabel) { moveByAction(liveIdx, orderRows.lastIndex); true },
                                            )
                                        }
                                        .pointerInput(track.id) {
                                            detectDragGestures(
                                                onDragStart = {
                                                    draggedIdx = liveIdx
                                                    dragStartIdx = liveIdx
                                                    dragOffsetY = 0f
                                                    listState.layoutInfo.visibleItemsInfo
                                                        .firstOrNull { it.key == track.id }?.let { rowHeight = it.size }
                                                    // Near the top or bottom edge the list scrolls under the finger.
                                                    edgeScrollJob?.cancel()
                                                    edgeScrollJob = dragScope.launch {
                                                        while (true) {
                                                            androidx.compose.runtime.withFrameNanos { }
                                                            val layout = listState.layoutInfo
                                                            val row = layout.visibleItemsInfo
                                                                .firstOrNull { it.key == orderRows.getOrNull(draggedIdx)?.id } ?: continue
                                                            val top = row.offset + dragOffsetY
                                                            val bottom = top + row.size
                                                            val edge = row.size.toFloat()
                                                            val step = when {
                                                                top < layout.viewportStartOffset + edge -> -(edge - (top - layout.viewportStartOffset)).coerceIn(0f, edge) / 4
                                                                bottom > layout.viewportEndOffset - edge -> (edge - (layout.viewportEndOffset - bottom)).coerceIn(0f, edge) / 4
                                                                else -> 0f
                                                            }
                                                            if (step != 0f) {
                                                                dragOffsetY += listState.scrollBy(step)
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
                                                onDragEnd = { commitOrderDrag() },
                                                onDragCancel = { commitOrderDrag() },
                                            )
                                        }
                                        .tvReorderHandle { moveByAction(liveIdx, liveIdx + it) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        Icons.Default.DragHandle,
                                        contentDescription = null,
                                        tint = if (isDragging) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                            },
                        )
                        if (index < orderRows.lastIndex) {
                            HorizontalDivider(
                                modifier = Modifier.padding(start = 80.dp, end = 20.dp),
                                thickness = 0.5.dp,
                                color = extendedColors.glassBorder,
                            )
                        }
                    }
                }
                if (editingOrder && customOrder) {
                    item(key = "order-reset") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
                            TextButton(onClick = { confirmResetOrder = true }) { Text(stringResource(orderSourceLabelRes(state.playlist))) }
                        }
                    }
                }

                // ── Track list ──────────────────────────────────────────
                if (!editingOrder) itemsIndexed(
                    items = state.tracks,
                    key = { _, track -> track.id },
                ) { index, track ->
                    DetailTrackRow(
                        track = track,
                        trackNumber = index + 1,
                        isPlaying = track.id == state.currentlyPlayingTrackId,
                        onClick = {
                            if (selection.isActive) selection.toggle(track.id)
                            else viewModel.playTrack(track.id)
                        },
                        onLongPress = { if (!selection.isActive) selection.enter(track.id) },
                        isResolving = track.id == tappedTrackId,
                        selectionActive = selection.isActive,
                        selected = selection.isSelected(track.id),
                        onMoreClick = { selectedTrack = track },
                    )

                    // Subtle divider between rows (skip after last item).
                    if (index < state.tracks.lastIndex) {
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 80.dp, end = 20.dp),
                            thickness = 0.5.dp,
                            color = extendedColors.glassBorder,
                        )
                    }
                }
            }
            VerticalScrollbar(state = listState)
            // "Now playing ↑/↓" while the playing song is scrolled out of sight.
            NowPlayingJumpChip(
                listState = listState,
                trackIndex = remember(state.tracks, state.currentlyPlayingTrackId) {
                    state.tracks.indexOfFirst { it.id == state.currentlyPlayingTrackId }
                },
                trackCount = state.tracks.size,
                enabled = !selection.isActive,
            )
        }

        // ── Selection chrome (overlaid contextual top + bottom bars) ────────
        val selectedTracks = state.tracks.filter { it.id in selection.selectedIds }
        val selectedIds = selection.selectedIds.toList()

        // Aggregate download state: if every selected track is already on disk,
        // offer Remove download; otherwise offer Download.
        val allDownloaded = selectedTracks.isNotEmpty() && selectedTracks.all { it.isDownloaded }

        // Action order: Delete must stay within the first four (visible) and
        // Play next collapses into the ⋮ overflow as the least-used action.
        // In a Listen Together session "Add to queue" hides; Play next says what it does there (as in TrackOptionsSheet).
        val listenRole = com.stash.core.ui.components.LocalListenTogetherRole.current
        // Batch "Remove download" deletes files that can take hours to fetch again (a whole
        // Select all, one mis-tap from the confirmed Delete): confirm it first (shared dialog).
        var confirmRemoveDownloads by remember { mutableStateOf<List<Track>?>(null) }
        confirmRemoveDownloads?.let { tracks ->
            RemoveDownloadsConfirmDialog(
                count = tracks.size,
                totalBytes = tracks.sumOf { it.fileSizeBytes },
                onConfirm = {
                    viewModel.removeDownloadsForSelected(tracks.map { it.id })
                    selection.clear()
                    confirmRemoveDownloads = null
                },
                onDismiss = { confirmRemoveDownloads = null },
            )
        }
        val selectionActions = listOfNotNull(
            SelectionAction("add_queue", stringResource(R.string.library_action_add_to_queue), Icons.Default.PlaylistAdd) {
                viewModel.addSelectedToQueue(selectedTracks); selection.clear()
            }.takeIf { listenRole.canQueue }, // a guest who suggests has no queue to add to
            SelectionAction("add_playlist", stringResource(R.string.library_action_add_to_playlist), Icons.Default.PlaylistAddCheck) {
                showBatchSave = true
            },
            if (allDownloaded) {
                SelectionAction("remove_download", stringResource(R.string.library_action_remove_download), Icons.Default.DownloadDone) {
                    if (removeDownloadsNeedsConfirm(selectedTracks.size)) {
                        confirmRemoveDownloads = selectedTracks
                    } else {
                        viewModel.removeDownloadsForSelected(selectedIds); selection.clear()
                    }
                }
            } else {
                SelectionAction("download", stringResource(R.string.library_download), Icons.Default.Download) {
                    viewModel.downloadSelected(selectedIds); selection.clear()
                }
            },
            // A saved album is a release: no song is taken out of it (Remove the album instead).
            if (readOnly || savedAlbum) null else SelectionAction("delete", stringResource(R.string.library_action_delete), Icons.Default.Delete) {
                showBatchDelete = true
            },
            SelectionAction("play_next", com.stash.core.ui.components.playNextLabel(listenRole, stringResource(R.string.library_action_play_next)), Icons.Default.PlaylistPlay) {
                viewModel.playSelectedNext(selectedTracks); selection.clear()
            },
        )

        SelectionScaffoldOverlay(
            selection = selection,
            allIds = state.tracks.map { it.id },
            actions = selectionActions,
        )
    }

    // ── Track options bottom sheet ───────────────────────────────────────
    val musicPages = LocalMusicPages.current
    if (selectedTrack != null) {
        StashModalBottomSheet(
            tvScrolls = true,
            onDismissRequest = { selectedTrack = null },
            sheetState = sheetState,
            containerColor = extendedColors.elevatedSurface,
            properties = sheetBarsFollow(extendedColors.elevatedSurface),
        ) {
            TrackOptionsSheet(
                track = selectedTrack!!,
                onPlayNext = {
                    viewModel.playNext(it)
                    selectedTrack = null
                },
                onAddToQueue = {
                    viewModel.addToQueue(it)
                    selectedTrack = null
                },
                onStartRadio = {
                    viewModel.startRadio(it)
                    selectedTrack = null
                },
                onSaveToPlaylist = {
                    trackToSave = it
                    selectedTrack = null
                },
                onDismiss = { selectedTrack = null },
                onDelete = { t: Track ->
                    // Hand off to the confirmation dialog so the user can
                    // choose "delete only" vs "delete and block future
                    // syncs". Closing the sheet here prevents it from
                    // lingering behind the dialog.
                    trackToDelete = t
                    selectedTrack = null
                }.takeUnless { readOnly || savedAlbum },
                onDownload = {
                    viewModel.queueDownload(it.id)
                    selectedTrack = null
                },
                onRemoveDownload = {
                    viewModel.removeDownload(it.id)
                    selectedTrack = null
                },
                onShare = { trackToShare = it; selectedTrack = null },
                // A saved album's page is that album's own page: no View Album there.
                onViewAlbum = musicPages.viewAlbumOf { selectedTrack = null }?.takeUnless { savedAlbum },
                onViewArtist = musicPages.viewArtistOf { selectedTrack = null },
            )
        }
    }

    // ── Share mix sheet ──
    if (showShareSheet) state.playlist?.let { p ->
        com.stash.feature.library.share.ShareMixSheet(p.id, p.name, p.trackCount, onDismiss = { showShareSheet = false })
    }

    // ── Share links sheet ──────────────────────────────────────────────────
    trackToShare?.let { t ->
        com.stash.core.ui.components.ShareTrackSheet(
            track = t,
            onDismiss = { trackToShare = null },
        )
    }

    // ── Save to Playlist sheet ─────────────────────────────────────────────
    if (trackToSave != null) {
        com.stash.core.ui.components.SaveToPlaylistSheet(
            playlists = userPlaylists.map {
                com.stash.core.ui.components.PlaylistInfo(it.id, it.name, it.trackCount)
            },
            onSaveToPlaylist = { playlistId ->
                viewModel.saveTrackToPlaylist(trackToSave!!.id, playlistId)
                trackToSave = null
            },
            onCreatePlaylist = { name ->
                viewModel.createPlaylistAndAddTrack(name, trackToSave!!.id)
                trackToSave = null
            },
            onDismiss = { trackToSave = null },
        )
    }

    // ── Batch Save to Playlist sheet ───────────────────────────────────────
    // Reuses the same composable as the single-track path; the batch flag picks
    // the multi-id callbacks and clears the selection once the save dispatches.
    if (showBatchSave) {
        val batchIds = selection.selectedIds.toList()
        com.stash.core.ui.components.SaveToPlaylistSheet(
            playlists = userPlaylists.map {
                com.stash.core.ui.components.PlaylistInfo(it.id, it.name, it.trackCount)
            },
            onSaveToPlaylist = { playlistId ->
                viewModel.saveSelectedToPlaylist(batchIds, playlistId)
                showBatchSave = false
                selection.clear()
            },
            onCreatePlaylist = { name ->
                viewModel.createPlaylistAndAddTracks(name, batchIds)
                showBatchSave = false
                selection.clear()
            },
            onDismiss = { showBatchSave = false },
        )
    }

    // ── Delete track confirmation dialog ──────────────────────────────────
    trackToDelete?.let { track ->
        val isDownloadsMix = state.playlist?.type == PlaylistType.DOWNLOADS_MIX
        var alsoBlacklist by remember(track.id) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { trackToDelete = null },
            title = {
                Text(
                    if (isDownloadsMix) stringResource(R.string.playlist_delete_library_song_dialog_title)
                    else stringResource(R.string.playlist_remove_song_dialog_title, track.title),
                )
            },
            text = {
                Column {
                    Text(
                        text = stringResource(
                            if (isDownloadsMix) R.string.playlist_delete_library_song_dialog_body
                            else removeSongBody(alsoBlacklist),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (!isDownloadsMix) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.tvFocusRingAround().clickable { alsoBlacklist = !alsoBlacklist },
                        ) {
                            Checkbox(
                                checked = alsoBlacklist,
                                onCheckedChange = { alsoBlacklist = it },
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.library_block_single_song),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    text = stringResource(R.string.playlist_block_future_syncs_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteTrackFromPlaylist(track, alsoBlacklist)
                        trackToDelete = null
                    },
                ) {
                    Text(
                        text = stringResource(
                            if (!isDownloadsMix && alsoBlacklist) R.string.playlist_delete_and_block
                            else R.string.library_action_delete,
                        ),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { trackToDelete = null }) { Text(stringResource(R.string.library_cancel)) }
            },
        )
    }

    // ── Batch delete confirmation dialog ──────────────────────────────────
    // Mirrors the single-track dialog (same wording / "also block" toggle),
    // pluralised across the current selection.
    if (showBatchDelete) {
        val isDownloadsMix = state.playlist?.type == PlaylistType.DOWNLOADS_MIX
        val batchTracks = state.tracks.filter { it.id in selection.selectedIds }
        val n = batchTracks.size
        var alsoBlacklist by remember(showBatchDelete) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showBatchDelete = false },
            title = {
                Text(
                    pluralStringResource(
                        if (isDownloadsMix) R.plurals.playlist_delete_library_dialog_title
                        else R.plurals.playlist_remove_playlist_dialog_title,
                        n,
                        n,
                    ),
                )
            },
            text = {
                Column {
                    Text(
                        text = stringResource(
                            if (isDownloadsMix) R.string.playlist_delete_library_dialog_body
                            else removeSongsBody(alsoBlacklist),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (!isDownloadsMix) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.tvFocusRingAround().clickable { alsoBlacklist = !alsoBlacklist },
                        ) {
                            Checkbox(
                                checked = alsoBlacklist,
                                onCheckedChange = { alsoBlacklist = it },
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.playlist_block_future_syncs),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    text = stringResource(R.string.playlist_block_future_syncs_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteSelected(batchTracks, alsoBlacklist)
                        showBatchDelete = false
                        selection.clear()
                    },
                ) {
                    Text(
                        text = stringResource(
                            if (isDownloadsMix) R.string.library_action_delete
                            else if (alsoBlacklist) R.string.playlist_delete_and_block
                            else R.string.library_action_delete,
                        ),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDelete = false }) { Text(stringResource(R.string.library_cancel)) }
            },
        )
    }

    if (confirmResetOrder) {
        val label = stringResource(orderSourceLabelRes(state.playlist))
        AlertDialog(
            onDismissRequest = { confirmResetOrder = false },
            title = { Text(stringResource(R.string.playlist_reset_order_title, label)) },
            text = { Text(stringResource(R.string.playlist_reset_order_body)) },
            confirmButton = {
                TextButton(onClick = { confirmResetOrder = false; viewModel.resetOrder() }) { Text(stringResource(R.string.playlist_reset_order_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirmResetOrder = false }) { Text(stringResource(R.string.library_cancel)) } },
        )
    }

    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 16.dp),
    ) { data -> Snackbar(snackbarData = data) }
}

/** Edit order's way back to the order the playlist came in: named after where that order comes from. */
@androidx.annotation.StringRes
private fun orderSourceLabelRes(playlist: Playlist?): Int = when {
    playlist == null -> R.string.playlist_order_original
    playlist.type == PlaylistType.DAILY_MIX || playlist.type == PlaylistType.STASH_MIX -> R.string.playlist_order_mix
    playlist.sourceId.startsWith("album:") -> R.string.playlist_order_album
    playlist.source == MusicSource.SPOTIFY -> R.string.playlist_order_spotify
    playlist.source == MusicSource.YOUTUBE -> R.string.playlist_order_youtube
    else -> R.string.playlist_order_original
}

// ── Header composable ───────────────────────────────────────────────────────

/** Side padding of the header's text, shared by the Download button and follow block under it so they line up. */
private val HeaderGutter = 20.dp

/**
 * Displays the playlist artwork, title, metadata subtitle, and action buttons.
 * A gradient scrim overlays the bottom of the artwork for text readability.
 */
@Composable
private fun PlaylistHeader(
    state: PlaylistDetailUiState,
    bulkPlayInFlight: BulkPlayAction?,
    onBack: () -> Unit,
    onPlayAll: () -> Unit,
    onShuffle: () -> Unit,
    onToggleSearch: () -> Unit,
    onShare: () -> Unit,
    readOnly: Boolean,
    /** A saved album's artist: the header says "Album · artist", and the cover stays the album's. Null for a playlist. */
    albumArtist: String? = null,
    /** Opens the rename dialog; null for a playlist whose name is not the listener's to change. */
    onRename: (() -> Unit)? = null,
    onSetImage: () -> Unit,
) {
    val playlist = state.playlist ?: return
    val extendedColors = StashTheme.extendedColors

    Column(modifier = Modifier.fillMaxWidth()) {
        // -- Artwork with back button and gradient scrim --
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
        ) {
            // Album art or gradient placeholder
            if (playlist.artUrl != null) {
                AsyncImage(
                    model = playlist.artUrl,
                    contentDescription = stringResource(R.string.library_cd_album_artwork, playlist.name),
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                // Gradient placeholder with music icon
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.linearGradient(
                                colors = listOf(
                                    MaterialTheme.colorScheme.primaryContainer,
                                    MaterialTheme.colorScheme.tertiary.copy(alpha = 0.6f),
                                ),
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.MusicNote,
                        contentDescription = null,
                        modifier = Modifier.size(72.dp),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.5f),
                    )
                }
            }

            // Gradient scrim at the bottom for text readability
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(160.dp)
                    .align(Alignment.BottomCenter)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Transparent,
                                MaterialTheme.colorScheme.background,
                            ),
                        ),
                    ),
            )

            // Back button — statusBarsPadding ensures it sits below the system bar
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(start = 8.dp, top = 8.dp)
                    .align(Alignment.TopStart)
                    .size(48.dp)
                    .background(
                        color = extendedColors.glassBackground,
                        shape = CircleShape,
                    ),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.library_back),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        // -- Playlist info below artwork --
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = HeaderGutter),
        ) {
            // Playlist name, and the pencil that changes it
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = playlist.name,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (onRename != null) {
                    IconButton(onClick = onRename) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = stringResource(R.string.playlist_rename),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            if (albumArtist != null) {
                Text(
                    text = if (albumArtist.isBlank()) stringResource(R.string.playlist_album_label)
                    else stringResource(R.string.playlist_album_by, albumArtist),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Source indicator + track count + total duration
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // A list Stash makes names no service ("38 tracks \u2022 1 hr 34 min"); a link import
                // names its songs' services, a synced list its own.
                val sources = remember(playlist.sourceId, playlist.source, state.tracks) {
                    playlistSourceMarks(playlist.source, playlist.sourceId, state.tracks)
                }
                if (sources.isNotEmpty()) {
                    sources.forEach { SourceIndicator(source = it, size = 8.dp, showLabel = true) }
                    Text(
                        text = "\u2022",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                val trackCount = state.tracks.size
                Text(
                    text = pluralStringResource(R.plurals.library_tracks_count, trackCount, trackCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                val totalDuration = state.tracks.sumOf { it.durationMs }
                if (totalDuration > 0) {
                    Text(
                        text = "\u2022",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = formatTotalDuration(totalDuration),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Action buttons: Play All + Shuffle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                BulkPlayButtonBox(
                    modifier = Modifier.weight(1f),
                    showProgress = bulkPlayInFlight == BulkPlayAction.PLAY_ALL,
                ) {
                    Button(
                        onClick = onPlayAll,
                        enabled = !state.noSongs,
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        IconLabel(Icons.Default.PlayArrow, stringResource(R.string.library_action_play_all))
                    }
                }

                BulkPlayButtonBox(
                    modifier = Modifier.weight(1f),
                    showProgress = bulkPlayInFlight == BulkPlayAction.SHUFFLE_ALL,
                ) {
                    OutlinedButton(
                        onClick = onShuffle,
                        enabled = !state.noSongs,
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        IconLabel(Icons.Default.Shuffle, stringResource(R.string.library_action_shuffle))
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))
                IconButton(
                    onClick = onToggleSearch,
                    modifier = Modifier
                        .tvFocusRing(RoundedCornerShape(12.dp))
                        .size(48.dp)
                        .background(
                            color = extendedColors.glassBackground,
                            shape = RoundedCornerShape(12.dp),
                        ),
                ) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = stringResource(R.string.library_cd_filter_tracks),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }

                IconButton(
                    onClick = onShare,
                    modifier = Modifier
                        .tvFocusRing(RoundedCornerShape(12.dp))
                        .size(48.dp)
                        .background(
                            color = extendedColors.glassBackground,
                            shape = RoundedCornerShape(12.dp),
                        ),
                ) {
                    Icon(
                        imageVector = Icons.Default.Share,
                        contentDescription = stringResource(R.string.playlist_cd_share_mix),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }

                if (playlist.type == PlaylistType.CUSTOM && !readOnly && albumArtist == null) {
                    IconButton(
                        onClick = onSetImage,
                        modifier = Modifier
                            .tvFocusRing(RoundedCornerShape(12.dp))
                            .size(48.dp)
                            .background(
                                color = extendedColors.glassBackground,
                                shape = RoundedCornerShape(12.dp),
                            ),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Image,
                            contentDescription = stringResource(R.string.playlist_cd_set_cover),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

/**
 * A header button's icon + label that never wraps. With three icon buttons beside them (an editable
 * playlist), Play All and Shuffle get ~70dp each on a 392dp phone (Pixel 5, default scale), less than
 * icon + gap + "Shuffle", so the label broke as "Shuffl / e". The icon drops out when both don't fit,
 * measured against the real text, so it adapts to font scale and language.
 */
@Composable
private fun IconLabel(icon: ImageVector, text: String) {
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(contentAlignment = Alignment.Center) {
        val textWidth = with(density) { measurer.measure(text, style, maxLines = 1).size.width.toDp() }
        val showIcon = textWidth + 28.dp <= maxWidth // 20dp icon + 8dp gap
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (showIcon) {
                Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(text = text, style = style, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * The page's Download button (#474), after Spotify's: "Download" while off; "Downloading 3 of 12"
 * with a ring that fills as songs land; "Downloaded", in the primary color (Spotify's green), once
 * every song is on the phone. Shaped like the header's Shuffle button, but in the plain text color
 * until it's done, so it stays quieter than Play All. It wraps its label and resizes smoothly.
 * "Download 12 more" when it is on with songs missing and none on its way (Clear queue stopped
 * them): its tap queues them, so "Turn off" sits beside it ([onTurnOff]).
 */
@Composable
private fun DownloadButton(
    state: DownloadButtonState,
    onClick: () -> Unit,
    onTurnOff: () -> Unit,
    modifier: Modifier = Modifier,
) = Row(modifier, verticalAlignment = Alignment.CenterVertically) {
    val color = if (state.complete) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
    val stateDesc = stringResource(if (state.on) R.string.playlist_state_on else R.string.playlist_state_off)
    OutlinedButton(
        onClick = onClick,
        // TalkBack: "Downloading 3 of 12, On, Button", as the switch it replaced said On/Off.
        // It gives way first on a narrow screen (its label ellipsizes), so "Turn off" always fits.
        modifier = Modifier
            .weight(1f, fill = false)
            // It cuts what's outside it: on a TV, the ends of the highlight's ring.
            .then(if (isTv()) Modifier else Modifier.animateContentSize())
            .semantics { stateDescription = stateDesc },
        shape = RoundedCornerShape(12.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = color),
    ) {
        // One 20dp slot for the icon or the ring, so the label never shifts between states.
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
            when {
                // Stalled: nothing is downloading, so no ring; the tap downloads, as when off.
                !state.on || state.stalled -> Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(20.dp))
                state.complete -> Icon(Icons.Default.CheckCircle, contentDescription = null, modifier = Modifier.size(20.dp))
                else -> CircularProgressIndicator(
                    progress = { state.downloaded.toFloat() / state.total },
                    // The label already says how far along it is; "25 percent" would repeat it.
                    modifier = Modifier.size(18.dp).clearAndSetSemantics {},
                    strokeWidth = 2.dp,
                    trackColor = StashTheme.extendedColors.glassBorderBright,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        val resources = LocalResources.current
        Text(state.label(resources), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    if (state.stalled) {
        Spacer(Modifier.width(8.dp))
        TextButton(onClick = onTurnOff) { Text(stringResource(R.string.playlist_download_turn_off), style = MaterialTheme.typography.labelLarge) }
    }
}
