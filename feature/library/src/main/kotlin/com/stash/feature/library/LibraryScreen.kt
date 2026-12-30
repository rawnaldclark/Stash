package com.stash.feature.library

import android.net.Uri
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import kotlin.math.absoluteValue
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.ImageNotSupported
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.PlaylistAddCheck
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.stash.core.ui.icons.StashBot
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import com.stash.core.model.Playlist
import com.stash.core.model.PlaylistType
import com.stash.core.ui.components.BlurredCoverBackdrop
import com.stash.core.ui.components.MadePlaylistCover
import com.stash.core.ui.components.record.MixPicture
import com.stash.core.data.db.PlaylistCoverFiles
import com.stash.core.ui.components.LocalMusicPages
import com.stash.core.ui.components.MusicPageLinks
import com.stash.core.ui.components.viewAlbumOf
import com.stash.core.ui.components.viewArtistOf
import com.stash.core.model.MusicPageQuery
import com.stash.core.ui.components.isMadeForYou
import com.stash.core.model.Track
import com.stash.core.ui.ambient.LocalAlbumChrome
import com.stash.core.ui.components.GlassCard
import com.stash.core.ui.components.NowPlayingJumpChip
import com.stash.core.ui.components.SourceIndicator
import com.stash.core.ui.components.playlistSourceMark
import com.stash.core.ui.components.TrackListItem
import com.stash.core.ui.components.VerticalScrollbar
import com.stash.core.ui.selection.RemoveDownloadsConfirmDialog
import com.stash.core.ui.components.fastScrollSectionLetter
import com.stash.core.ui.selection.SelectionAction
import com.stash.core.ui.selection.removeDownloadsNeedsConfirm
import com.stash.core.ui.selection.SelectionScaffoldOverlay
import com.stash.core.ui.selection.SelectionState
import com.stash.core.ui.theme.StashTheme
import com.stash.core.common.extensions.pluralize
import com.stash.core.ui.components.bottomChromePadding
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.ui.res.stringResource
import com.stash.feature.library.allsongs.AllSongsViewModel
import com.stash.feature.library.allsongs.OnThisDeviceSelectionBar
import com.stash.feature.library.allsongs.OnThisDeviceTab

/**
 * Library screen entry point. Injects the [LibraryViewModel] via Hilt
 * and delegates rendering to the stateless [LibraryContent] composable.
 *
 * Multi-select applies to the Tracks and Liked tabs. The [selection]
 * state is hoisted here so the contextual chrome ([SelectionScaffoldOverlay])
 * and the batch Save/Delete surfaces can sit in this screen's root Box. The
 * selection is cleared whenever the active tab changes so it can never strand
 * across tabs (or hide the nav bar while a non-selectable tab is showing).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    modifier: Modifier = Modifier,
    onNavigateToPlaylist: (Long) -> Unit = {},
    /** A playlist made for the listener opens on its own page, where it can be changed. */
    onOpenMadeForYou: (Long) -> Unit = onNavigateToPlaylist,
    onNavigateToArtist: (String) -> Unit = {},
    onSelectionModeChanged: (Boolean) -> Unit = {},
    // An empty library's ways in (see LibraryEmptyState): the Sync tab, the Search tab, and
    // Settings › Accounts to connect a service.
    onNavigateToSync: () -> Unit = {},
    onNavigateToSearch: () -> Unit = {},
    onNavigateToAccounts: () -> Unit = {},
    /** "+" › Add from a link: the pasted Spotify / YouTube link's preview. */
    onOpenLink: (String) -> Unit = {},
    /** "+" › Import a playlist file: the picked document's address, for the same preview a link opens. */
    onOpenPlaylistFile: (String) -> Unit = {},
    viewModel: LibraryViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // Bound to the search field directly. NOT state.searchQuery — that value
    // round-trips through the off-Main filter pipeline and arrives too late to
    // render the keystroke, which made typing drop characters (see
    // LibraryViewModel.searchQuery).
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val importState by viewModel.localImportState.collectAsStateWithLifecycle()
    val userPlaylists by viewModel.userPlaylists.collectAsStateWithLifecycle(initialValue = emptyList())
    val ownMixes by viewModel.ownMixes.collectAsStateWithLifecycle()
    val likedTracks by viewModel.likedTracks.collectAsStateWithLifecycle()
    val likedFilter by viewModel.likedFilter.collectAsStateWithLifecycle()
    val likedSources by viewModel.likedSources.collectAsStateWithLifecycle()

    // "On this device" (the folder scan): its own ViewModel, steered by this screen's search and sort.
    val deviceViewModel: AllSongsViewModel = hiltViewModel()
    LaunchedEffect(searchQuery) { deviceViewModel.setQuery(searchQuery) }
    // Its sort is kept with the Library's others (SortList.DEVICE), and only ever one it offers.
    LaunchedEffect(state.sorts.device) { deviceViewModel.setSortOrder(state.sorts.device) }
    // Library shown (or the app back on screen): with the Genre sort saved, take the genres found
    // since and ask for the rest to be fetched.
    LifecycleResumeEffect(viewModel) {
        viewModel.onLibraryShown()
        onPauseOrDispose {}
    }

    // Home's Liked card queued a focus before the tab switch: land on Liked.
    // The tab is ALSO handed to the content pager — on a cold restore the
    // pager re-emits its SAVED page through the settled-page push-back and
    // would clobber this selectTab (device-reproduced); the pager must be
    // scrolled explicitly, not just the ViewModel state.
    var deepLinkFocusTab by remember { mutableStateOf<LibraryTab?>(null) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        if (viewModel.consumeDeepLinkFocus() == com.stash.core.data.navigation.LibraryFocus.LIKED) {
            deepLinkFocusTab = LibraryTab.LIKED
            viewModel.selectTab(LibraryTab.LIKED)
        }
    }

    // Multi-select state — Tracks and Liked tabs. `isActive` signals out so the
    // host can hide the mini-player (Task 7), and the selection is force-cleared
    // on every tab change so it can't leak onto Playlists/Artists/Albums.
    val selection = com.stash.core.ui.selection.rememberSelectionState()
    androidx.compose.runtime.LaunchedEffect(selection.isActive) { onSelectionModeChanged(selection.isActive) }
    androidx.compose.runtime.LaunchedEffect(state.activeTab) { selection.clear() }
    androidx.activity.compose.BackHandler(enabled = selection.isActive) { selection.clear() }

    // Batch-flow flags for the Save / Delete / FLAC-upgrade surfaces.
    var showBatchSave by remember { mutableStateOf(false) }
    var showBatchDelete by remember { mutableStateOf(false) }
    var showFlacConfirm by remember { mutableStateOf(false) }

    // Snackbar for the batch roll-up summaries.
    val snackbarHostState = remember { androidx.compose.material3.SnackbarHostState() }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        viewModel.userMessages.collect { snackbarHostState.showSnackbar(it) }
    }

    // A row's "Remove download" is staged in the ViewModel and deleted only when this Undo
    // snackbar goes away without Undo (LibraryViewModel.removeDownloadWithUndo). The snackbar's
    // own lifetime is the clock, so Undo is never offered for a file already gone: TalkBack
    // lengthens a snackbar that has an action, and the delete waits for it.
    val pendingRemoval by viewModel.pendingDownloadRemoval.collectAsStateWithLifecycle()
    val resources = LocalResources.current
    LaunchedEffect(pendingRemoval?.id) {
        val track = pendingRemoval ?: return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(
            message = resources.getString(R.string.library_undo_remove_download, track.title),
            actionLabel = resources.getString(R.string.library_undo),
            duration = androidx.compose.material3.SnackbarDuration.Short,
        )
        if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
            viewModel.undoRemoveDownload(track.id)
        } else {
            viewModel.commitPendingDownloadRemoval(track.id)
        }
    }
    // Leaving Library (another tab, a detail screen, Back) takes the Undo with it: delete now.
    androidx.compose.runtime.DisposableEffect(viewModel) {
        onDispose { viewModel.commitPendingDownloadRemoval() }
    }


    val followedPlaylistIds by viewModel.followedPlaylistIds.collectAsStateWithLifecycle()
    // Derived lists are remembered: this screen recomposes on every keystroke of the search.
    val playlistInfos = remember(userPlaylists) {
        userPlaylists.map { com.stash.core.ui.components.PlaylistInfo(it.id, it.name, it.trackCount) }
    }
    Box(modifier = modifier.fillMaxSize()) {
        LibraryContent(
            state = state,
            ownMixes = ownMixes,
            searchQuery = searchQuery,
            importState = importState,
            onShuffleLibrary = { viewModel.shuffleSongs(state) },
            onShuffleLiked = viewModel::shuffleLiked,
            onShuffleDevice = deviceViewModel::shuffle,
            onTabSelected = viewModel::selectTab,
            onSearchQueryChanged = viewModel::setSearchQuery,
            onSortOrderChanged = viewModel::setSortOrder,
            onSourceFilterChanged = viewModel::setSourceFilter,
            onFlacRateChanged = viewModel::setFlacRate,
            onLibraryOnlyChanged = viewModel::setLibraryOnly,
            onListScrolling = viewModel::setListScrolling,
            onTrackClick = { track -> viewModel.playTrack(track, state.tracks) },
            onPlayNext = viewModel::playNext,
            onAddToQueue = viewModel::addToQueue,
            onStartRadio = viewModel::startRadio,
            onDeleteTrack = viewModel::deleteTrack,
            onPlayPlaylist = { playlist -> if (isMadeForYou(playlist.sourceId)) onOpenMadeForYou(playlist.id) else onNavigateToPlaylist(playlist.id) },
            onAddPlaylistToQueue = viewModel::addPlaylistToQueue,
            onRemovePlaylist = viewModel::removePlaylist,
            onDeletePlaylist = viewModel::deletePlaylist,
            isMirrored = viewModel::isMirrored,
            canDeleteEverywhere = viewModel::canDeleteEverywhere,
            deleteGoesEverywhere = viewModel::deleteGoesEverywhere,
            followedPlaylistIds = followedPlaylistIds,
            onUnfollowPlaylist = viewModel::unfollowPlaylist,
            onSetPlaylistImage = viewModel::setPlaylistImage,
            onRemovePlaylistImage = viewModel::removePlaylistImage,
            onRenamePlaylist = viewModel::renamePlaylist,
            onCreatePlaylist = { name -> viewModel.createPlaylist(name, onCreated = onNavigateToPlaylist) },
            onTogglePlaylistPinned = viewModel::togglePlaylistPinned,
            onTogglePlaylistOnHome = viewModel::togglePlaylistOnHome,
            onPlayArtist = onNavigateToArtist,
            onAddArtistToQueue = viewModel::addArtistToQueue,
            onDeleteArtist = viewModel::deleteArtist,
            onPlayAlbum = viewModel::playAlbum,
            onAddAlbumToQueue = viewModel::addAlbumToQueue,
            onRemoveAlbum = viewModel::removeAlbum,
            // A saved album opens its own page: every song, in album order.
            onOpenAlbum = { album -> onNavigateToPlaylist(album.playlistId) },
            onStartImport = viewModel::startLocalImport,
            onCancelImport = viewModel::cancelLocalImport,
            onDismissImport = viewModel::dismissLocalImport,
            selection = selection,
            // Single-track sheet actions reuse the batch VM methods with
            // one-element lists — no separate single-track VM surface.
            userPlaylists = playlistInfos,
            onSaveToPlaylist = { trackId, playlistId -> viewModel.saveSelectedToPlaylist(listOf(trackId), playlistId) },
            onCreatePlaylistWithTrack = { name, trackId -> viewModel.createPlaylistAndAddTracks(name, listOf(trackId)) },
            onDownloadTrack = { viewModel.downloadSelected(listOf(it)) },
            // Staged with Undo (see the snackbar above); the batch path confirms instead.
            onRemoveDownloadTrack = viewModel::removeDownloadWithUndo,
            likedTracks = likedTracks,
            likedFilter = likedFilter,
            likedSources = likedSources,
            onSelectLikedSource = viewModel::setLikedFilter,
            onPlayLikedTrack = viewModel::playLiked,
            deepLinkFocusTab = deepLinkFocusTab,
            onOpenSync = onNavigateToSync,
            onOpenSearch = onNavigateToSearch,
            onOpenAccounts = onNavigateToAccounts,
            onOpenLink = onOpenLink,
            onOpenPlaylistFile = onOpenPlaylistFile,
            deviceContent = {
                OnThisDeviceTab(
                    viewModel = deviceViewModel,
                    selection = selection,
                    alphabetical = state.sorts.device == SortOrder.ALPHABETICAL,
                    onClearSearch = { viewModel.setSearchQuery("") },
                )
            },
        )

        // ── Selection chrome — meaningful on the Tracks and Liked tabs. Selection
        // can only be entered from a TrackListItem (those tabs' rows), and we clear
        // on tab change, so guarding the overlay on activeTab is belt-and-braces.
        val activeSelectableTracks =
            if (state.activeTab == LibraryTab.LIKED) likedTracks else state.tracks
        val selectedTracks = activeSelectableTracks.filter { it.id in selection.selectedIds }
        val selectedIds = selection.selectedIds.toList()
        val allDownloaded = selectedTracks.isNotEmpty() && selectedTracks.all { it.isDownloaded }

        // In a Listen Together session "Add to queue" hides; Play next says what it does there (as in TrackOptionsSheet).
        val listenRole = com.stash.core.ui.components.LocalListenTogetherRole.current
        // Batch "Remove download" deletes files that can take hours to fetch again (a whole
        // Select all, one mis-tap from the confirmed Delete): confirm it first (shared dialog).
        var confirmRemoveDownloads by remember { mutableStateOf<List<Track>?>(null) }
        var confirmDownloadIds by remember { mutableStateOf<List<Long>?>(null) }
        confirmDownloadIds?.let { ids ->
            AlertDialog(
                onDismissRequest = { confirmDownloadIds = null },
                title = { Text(pluralStringResource(R.plurals.library_confirm_download_title, ids.size, ids.size)) },
                text = { Text(pluralStringResource(R.plurals.library_confirm_download_body, ids.size, ids.size)) },
                confirmButton = {
                    TextButton(onClick = {
                        viewModel.downloadSelected(ids); selection.clear(); confirmDownloadIds = null
                    }) { Text(stringResource(R.string.library_download)) }
                },
                dismissButton = { TextButton(onClick = { confirmDownloadIds = null }) { Text(stringResource(R.string.library_cancel)) } },
            )
        }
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
                    // Only the rows that still need downloading, and a confirm past 100.
                    val ids = selectedTracks.filter { !it.isDownloaded }.map { it.id }
                    if (ids.size > 100) confirmDownloadIds = ids
                    else { viewModel.downloadSelected(ids); selection.clear() }
                }
            },
            SelectionAction("delete", stringResource(R.string.library_action_delete), Icons.Default.Delete) {
                showBatchDelete = true
            },
            SelectionAction("play_next", com.stash.core.ui.components.playNextLabel(listenRole, stringResource(R.string.library_action_play_next)), Icons.Default.PlaylistPlay) {
                viewModel.playSelectedNext(selectedTracks); selection.clear()
            },
            // Lands in the selection bar's More overflow (6 > 4) — by design.
            SelectionAction("upgrade_flac", stringResource(R.string.library_action_upgrade_flac), Icons.Default.HighQuality) {
                showFlacConfirm = true
            },
        )

        if (state.activeTab == LibraryTab.TRACKS || state.activeTab == LibraryTab.LIKED) {
            SelectionScaffoldOverlay(
                selection = selection,
                allIds = remember(activeSelectableTracks) { activeSelectableTracks.map { it.id } },
                actions = selectionActions,
            )
        }

        if (state.activeTab == LibraryTab.DEVICE) {
            OnThisDeviceSelectionBar(selection = selection, viewModel = deviceViewModel)
        }

        androidx.compose.material3.SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(bottom = bottomChromePadding(16.dp)),
        ) { data -> androidx.compose.material3.Snackbar(snackbarData = data) }
    }

    // ── Batch Save to Playlist sheet (its own ModalBottomSheet) ────────────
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

    // ── Batch delete confirmation dialog ──────────────────────────────────
    // Mirrors the single-track Library delete dialog (same "also block" toggle
    // and "Delete & Block" wording), pluralised across the current selection.
    if (showBatchDelete) {
        // Source from the active tab's list — state.tracks is downloaded-only,
        // so a Liked-tab selection holding undownloaded likes would under-count
        // and silently skip those rows if sourced from it.
        val batchTracks = (if (state.activeTab == LibraryTab.LIKED) likedTracks else state.tracks)
            .filter { it.id in selection.selectedIds }
        val n = batchTracks.size
        var alsoBlacklist by remember(showBatchDelete) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showBatchDelete = false },
            title = { Text(pluralStringResource(R.plurals.library_batch_delete_title, n, n)) },
            text = {
                Column {
                    Text(
                        pluralStringResource(
                            if (batchTracks.any { it.isDownloaded }) R.plurals.library_batch_delete_body_disk
                            else R.plurals.library_batch_delete_body,
                            n,
                            n,
                        ),
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { alsoBlacklist = !alsoBlacklist },
                    ) {
                        androidx.compose.material3.Checkbox(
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
                        text = stringResource(if (alsoBlacklist) R.string.playlist_delete_and_block else R.string.library_action_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDelete = false }) { Text(stringResource(R.string.library_cancel)) }
            },
        )
    }

    // ── Upgrade-to-FLAC confirmation dialog (spec §3) ─────────────────────
    // Pre-flight honesty: eligible count, duration-based size estimate, and
    // a free-space heads-up. Warning only — never hard-blocks the confirm.
    if (showFlacConfirm) {
        val batchTracks = (if (state.activeTab == LibraryTab.LIKED) likedTracks else state.tracks)
            .filter { it.id in selection.selectedIds }
        val eligible = eligibleForFlacUpgrade(batchTracks)
        val skipped = batchTracks.size - eligible.size
        val bytes = estimateFlacBytes(eligible)
        val context = androidx.compose.ui.platform.LocalContext.current
        val freeBytes = remember {
            runCatching {
                android.os.StatFs(context.filesDir.path).availableBytes
            }.getOrDefault(Long.MAX_VALUE)
        }
        AlertDialog(
            onDismissRequest = { showFlacConfirm = false },
            title = { Text(stringResource(R.string.library_flac_dialog_title)) },
            text = {
                Column {
                    val summaryText = pluralStringResource(
                        R.plurals.library_flac_dialog_summary,
                        eligible.size,
                        eligible.size,
                        formatGb(bytes),
                    )
                    val skippedText = if (skipped > 0) {
                        "\n\n" + pluralStringResource(R.plurals.library_flac_dialog_skipped, skipped, skipped)
                    } else {
                        ""
                    }
                    Text(summaryText + skippedText)
                    if (bytes > freeBytes * 8 / 10) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.library_flac_dialog_space_warning, formatGb(freeBytes)),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = eligible.isNotEmpty(),
                    onClick = {
                        viewModel.upgradeSelectedToFlac(eligible.map { it.id })
                        showFlacConfirm = false
                        selection.clear()
                    },
                ) { Text(stringResource(R.string.library_flac_dialog_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showFlacConfirm = false }) { Text(stringResource(R.string.library_cancel)) }
            },
        )
    }
}

// ── Stateless content composable ─────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryContent(
    state: LibraryUiState,
    /** The mixes made in New mix, by playlist, with their feels (see [LibraryViewModel.ownMixes]). */
    ownMixes: Map<Long, List<String>> = emptyMap(),
    onOpenLink: (String) -> Unit = {},
    onOpenPlaylistFile: (String) -> Unit = {},
    /** Field-facing query — updates this frame; see LibraryViewModel.searchQuery. */
    searchQuery: String,
    importState: com.stash.data.download.files.LocalImportState,
    onShuffleLibrary: () -> Unit,
    onShuffleLiked: () -> Unit,
    onShuffleDevice: () -> Unit,
    onTabSelected: (LibraryTab) -> Unit,
    onSearchQueryChanged: (String) -> Unit,
    onSortOrderChanged: (LibraryTab, SortOrder) -> Unit,
    onSourceFilterChanged: (SourceFilter) -> Unit,
    /** The FLAC filter's sample rate, in Hz; null = any. */
    onFlacRateChanged: (Int?) -> Unit = {},
    /** Artists' "In your library" choice (Stream only). */
    onLibraryOnlyChanged: (Boolean) -> Unit = {},
    /** The Songs list started or stopped scrolling (the Genre grouping waits for it to rest). */
    onListScrolling: (Boolean) -> Unit = {},
    onTrackClick: (Track) -> Unit,
    onPlayNext: (Track) -> Unit,
    onAddToQueue: (Track) -> Unit,
    onStartRadio: (Track) -> Unit,
    onDeleteTrack: (Track, Boolean) -> Unit,
    onPlayPlaylist: (Playlist) -> Unit,
    onAddPlaylistToQueue: (Playlist) -> Unit,
    onRemovePlaylist: (Playlist) -> Unit,
    onDeletePlaylist: (Playlist, Boolean, Boolean) -> Unit,
    isMirrored: (Long) -> Boolean = { false },
    canDeleteEverywhere: (Long) -> Boolean = { false },
    /** A Stash account's space: a delete or Remove of the playlist goes to every device, with nothing to choose. */
    deleteGoesEverywhere: (Long) -> Boolean = { false },
    followedPlaylistIds: Set<Long> = emptySet(),
    onUnfollowPlaylist: (Playlist) -> Unit = {},
    onSetPlaylistImage: (Long, Uri) -> Unit,
    onRemovePlaylistImage: (Long) -> Unit,
    onRenamePlaylist: (Playlist, String) -> Unit = { _, _ -> },
    /** "+" › New playlist: a playlist of this name with nothing in it, which then opens. */
    onCreatePlaylist: (String) -> Unit = {},
    onTogglePlaylistPinned: (Playlist) -> Unit,
    onTogglePlaylistOnHome: (Playlist) -> Unit,
    onPlayArtist: (String) -> Unit,
    onAddArtistToQueue: (String) -> Unit,
    onDeleteArtist: (String) -> Unit,
    onPlayAlbum: (AlbumInfo) -> Unit,
    onAddAlbumToQueue: (AlbumInfo) -> Unit,
    onRemoveAlbum: (AlbumInfo) -> Unit = {},
    onOpenAlbum: (AlbumInfo) -> Unit,
    onStartImport: (List<Uri>) -> Unit,
    onCancelImport: () -> Unit,
    onDismissImport: () -> Unit,
    selection: SelectionState,
    userPlaylists: List<com.stash.core.ui.components.PlaylistInfo>,
    onSaveToPlaylist: (trackId: Long, playlistId: Long) -> Unit,
    onCreatePlaylistWithTrack: (name: String, trackId: Long) -> Unit,
    onDownloadTrack: (Long) -> Unit,
    onRemoveDownloadTrack: (Track) -> Unit,
    likedTracks: List<Track>,
    likedFilter: LikedFilter,
    likedSources: Set<LikedFilter>,
    onSelectLikedSource: (LikedFilter) -> Unit,
    onPlayLikedTrack: (Track) -> Unit,
    deepLinkFocusTab: LibraryTab? = null,
    onOpenSync: () -> Unit = {},
    onOpenSearch: () -> Unit = {},
    onOpenAccounts: () -> Unit = {},
    /** The "On this device" page (the folder scan); see OnThisDeviceTab. */
    deviceContent: @Composable () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(top = 16.dp),
    ) {
        // -- Heading + Import action --
        // SAF audio picker launched from the "Add tracks" icon button in
        // the heading row. Returns a List<Uri> that we hand directly to
        // the coordinator; no persistable permission needed because we
        // copy the bytes immediately at import time.
        val importPicker = androidx.activity.compose.rememberLauncherForActivityResult(
            contract = androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments(),
        ) { uris: List<Uri>? ->
            if (!uris.isNullOrEmpty()) onStartImport(uris)
        }
        // "+" › Import a playlist file: one document, read once by the preview it opens (no lasting permission kept).
        val playlistFilePicker = androidx.activity.compose.rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri: Uri? ->
            if (uri != null) onOpenPlaylistFile(uri.toString())
        }
        // Opens already showing a query the ViewModel kept (back on this tab, or after a
        // rotation): a hidden field over a still-filtered list was a dead end.
        var searchOpen by remember { mutableStateOf(searchQuery.isNotEmpty()) }
        var sortFilterOpen by remember { mutableStateOf(false) }

        // Recent-downloads rail — the scrolling leading content of the Songs
        // landing (scrolls away while the compact header + category chips stay
        // pinned). The old purple shuffle hero is gone — it duplicated the
        // header's shuffle action.
        // Songs landing only — noise above the other grids. Handed ONLY to
        // TracksTab: with the pager, neighbor pages compose mid-swipe, so
        // gating on activeTab here would flash the rail onto other pages.
        val libraryHeader: @Composable () -> Unit = {
            Column {
                if (state.recentlyAdded.isNotEmpty()) {
                    RecentlyDownloadedRail(
                        tracks = state.recentlyAdded.take(12),
                        onTrackClick = onTrackClick,
                    )
                }
                Spacer(Modifier.height(4.dp))
            }
        }

        // "On this device" opens from the header's disk icon, not a chip: it's a different place
        // (files in folders you picked), not another view of the library. The disk icon (or Back)
        // returns to the library page you came from.
        val deviceTabActive = state.activeTab == LibraryTab.DEVICE
        var lastLibraryTab by rememberSaveable { mutableStateOf(LibraryTab.TRACKS) }
        LaunchedEffect(state.activeTab) {
            if (state.activeTab != LibraryTab.DEVICE) lastLibraryTab = state.activeTab
        }
        androidx.activity.compose.BackHandler(enabled = deviceTabActive && !selection.isActive) {
            onTabSelected(lastLibraryTab)
        }

        // Compact header: On this device, shuffle, Import (+), search, and sort/filter icons, on the
        // right. No "Library" title: the tab bar already says where you are.
        val chrome = LocalAlbumChrome.current
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
        ) {
            // Shuffle stays in the always-visible header so it's reachable even
            // once the hero has scrolled away. It shuffles what you're looking
            // at: the liked list on the Liked tab (issue #402 — it used to
            // shuffle the whole library there), what Songs shows on Songs, the
            // whole library on the pages with no song list.
            val likedTabActive = state.activeTab == LibraryTab.LIKED
            IconButton(
                onClick = { onTabSelected(if (deviceTabActive) lastLibraryTab else LibraryTab.DEVICE) },
                modifier = Modifier.semantics { this.selected = deviceTabActive },
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .background(
                            color = if (deviceTabActive) {
                                chrome.accent.copy(alpha = 0.18f)
                            } else {
                                Color.Transparent
                            },
                            shape = CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Save,
                        contentDescription = stringResource(R.string.library_cd_on_device),
                        tint = if (deviceTabActive) {
                            chrome.accent
                        } else {
                            LocalContentColor.current
                        },
                    )
                }
            }
            IconButton(
                onClick = when {
                    likedTabActive -> onShuffleLiked
                    deviceTabActive -> onShuffleDevice
                    else -> onShuffleLibrary
                },
            ) {
                Icon(
                    Icons.Filled.Shuffle,
                    contentDescription = stringResource(
                        when {
                            likedTabActive -> R.string.library_shuffle_liked
                            deviceTabActive -> R.string.library_shuffle_device
                            else -> R.string.library_shuffle_all
                        },
                    ),
                    tint = chrome.accent,
                )
            }
            // "+": a new playlist, a Spotify / YouTube link, a playlist file another app exported, or audio files from the phone.
            Box {
                var addMenu by remember { mutableStateOf(false) }
                var newPlaylist by rememberSaveable { mutableStateOf(false) }
                var pasteLink by remember { mutableStateOf(false) }
                IconButton(onClick = { addMenu = true }) {
                    Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.library_cd_add_music))
                }
                DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.library_new_playlist)) },
                        leadingIcon = { Icon(Icons.Filled.PlaylistAdd, contentDescription = null) },
                        onClick = { addMenu = false; newPlaylist = true },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.library_add_from_link)) },
                        leadingIcon = { Icon(Icons.Filled.Link, contentDescription = null) },
                        onClick = { addMenu = false; pasteLink = true },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.library_import_audio_files)) },
                        leadingIcon = { Icon(Icons.Filled.AudioFile, contentDescription = null) },
                        onClick = { addMenu = false; importPicker.launch(arrayOf("audio/*")) },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.library_import_playlist_file)) },
                        leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, contentDescription = null) },
                        onClick = { addMenu = false; playlistFilePicker.launch(PLAYLIST_FILE_TYPES) },
                    )
                }
                if (newPlaylist) {
                    com.stash.core.ui.components.CreatePlaylistDialog(
                        onConfirm = { newPlaylist = false; onCreatePlaylist(it) },
                        onDismiss = { newPlaylist = false },
                    )
                }
                if (pasteLink) {
                    com.stash.feature.library.share.PasteLinkDialog(
                        onDismiss = { pasteLink = false },
                        onOpen = { pasteLink = false; onOpenLink(it) },
                    )
                }
            }
            // Closing the search clears it: it used to only hide the field, leaving every tab
            // silently filtered by a query the user could no longer see.
            IconButton(onClick = {
                if (searchOpen) onSearchQueryChanged("")
                searchOpen = !searchOpen
            }) {
                Icon(Icons.Filled.Search, contentDescription = stringResource(R.string.library_cd_search))
            }
            IconButton(onClick = { sortFilterOpen = true }) {
                Icon(Icons.Filled.Tune, contentDescription = stringResource(R.string.library_cd_sort_filter))
            }
        }

        // -- Import progress strip (only when Running / Done / Error) --
        LocalImportStrip(
            state = importState,
            onCancel = onCancelImport,
            onDismiss = onDismissImport,
        )

        // -- Inline search (toggled by the header 🔍) — no permanent bar --
        if (searchOpen) {
            GlassSearchBar(
                query = searchQuery,
                onQueryChange = onSearchQueryChanged,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }

        // An empty tab's "Show everything" (see noMatchMessage). The source filter only narrows
        // Songs, so only Songs clears it.
        val clearSearch: () -> Unit = {
            onSearchQueryChanged("")
            searchOpen = false
        }
        val clearSearchAndFilter: () -> Unit = {
            clearSearch()
            onSourceFilterChanged(SourceFilter.ALL)
        }
        // Artists: "Show everything" also drops "In your library".
        val clearSearchAndLibraryOnly: () -> Unit = {
            clearSearch()
            if (state.libraryOnly) onLibraryOnlyChanged(false)
        }
        // Albums lists saved albums, all in the library already: "In your library" is Artists' only.
        val artistsTab = state.activeTab == LibraryTab.ARTISTS

        // -- Active source filter, on the tab it narrows. It's persisted and re-applied every
        // launch, and since the chip rows moved into the sheet nothing on screen showed it: a
        // FLAC filter from days ago left Songs at 40 of 5,000 with no hint why. Tap to clear.
        val resources = LocalResources.current
        val activeFilterLabel = activeFilterChipLabel(state.sourceFilter, resources, state.flacRate)
        if (activeFilterLabel != null && state.activeTab == LibraryTab.TRACKS) {
            ActiveFilterChip(
                label = activeFilterLabel,
                onClear = { onSourceFilterChanged(SourceFilter.ALL) },
            )
        }
        // -- "In your library" on Artists, persisted the same way: shown while it narrows.
        if (state.libraryOnly && artistsTab) {
            ActiveFilterChip(label = stringResource(R.string.library_chip_showing_library_only), onClear = { onLibraryOnlyChanged(false) })
        }

        // -- Category chips (pinned): Songs / Playlists / Artists / Albums. None is lit while On
        // this device (the header's disk icon) is open; a chip tap goes back to the library.
        val chipTabs = listOf(
            stringResource(R.string.library_tab_songs) to LibraryTab.TRACKS,
            stringResource(R.string.library_tab_liked) to LibraryTab.LIKED,
            stringResource(R.string.library_tab_playlists) to LibraryTab.PLAYLISTS,
            stringResource(R.string.library_tab_artists) to LibraryTab.ARTISTS,
            stringResource(R.string.library_tab_albums) to LibraryTab.ALBUMS,
        )
        com.stash.core.ui.components.CrispChipRow(
            chips = chipTabs.map { it.first },
            selected = chipTabs.firstOrNull { it.second == state.activeTab }?.first.orEmpty(),
            onSelect = { label -> onTabSelected(chipTabs.first { it.first == label }.second) },
            modifier = Modifier.padding(vertical = 4.dp),
            // 15% larger than the standard chip (owner, 2026-10-22): the library's main switch.
            scale = 1.15f,
        )

        Spacer(modifier = Modifier.height(4.dp))

        // -- Sort & filter sheet (toggled by the header ⇅) --
        if (sortFilterOpen) {
            // Each tab has its own sort, and offers only the orders its rows have.
            val sortTab = state.activeTab
            LibrarySortFilterSheet(
                sortOrder = state.sorts[sortTab],
                sortList = sortTab.sortList,
                sourceFilter = state.sourceFilter,
                // The source filter narrows Songs only; offered elsewhere it looked broken.
                showSourceFilter = state.activeTab == LibraryTab.TRACKS,
                showAvailabilityFilter = state.streamingMode,
                // Kept while it is the active filter, so it can be seen and cleared.
                showCloudFilter = state.hasCloudSongs || state.sourceFilter == SourceFilter.CLOUD,
                // Download lists only downloaded songs, all in the library already.
                showLibraryOnly = state.streamingMode && artistsTab,
                libraryOnly = state.libraryOnly,
                onLibraryOnlySelected = onLibraryOnlyChanged,
                onSortSelected = { order -> onSortOrderChanged(sortTab, order) },
                onFilterSelected = onSourceFilterChanged,
                flacRates = state.flacRates,
                flacRate = state.flacRate,
                onFlacRateSelected = onFlacRateChanged,
                onDismiss = { sortFilterOpen = false },
            )
        }

        // -- Content area --
        val anyServiceConnected = state.spotifyConnected || state.youTubeConnected
        if (deviceTabActive) {
            // Outside the pager: swiping is for the library's own pages.
            Box(modifier = Modifier.fillMaxSize().weight(1f)) { deviceContent() }
        } else if (state.isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
        } else {
            // Swiping left/right moves between the category pages too — the
            // pager and the chip row drive the same activeTab state: a chip
            // tap animates the pager here; a settled swipe pushes the tab
            // back to the ViewModel (both sync no-ops when already aligned).
            val pagerState = rememberPagerState(
                initialPage = chipTabs.indexOfFirst { it.second == state.activeTab }.coerceAtLeast(0),
            ) { chipTabs.size }
            LaunchedEffect(state.activeTab) {
                val idx = chipTabs.indexOfFirst { it.second == state.activeTab }
                if (idx >= 0 && idx != pagerState.currentPage) pagerState.animateScrollToPage(idx)
            }
            LaunchedEffect(pagerState) {
                snapshotFlow { pagerState.settledPage }.collect { page ->
                    onTabSelected(chipTabs[page].second)
                }
            }
            // Deep link (Home's Liked card) must beat the restored pager
            // page: on a cold restore the push-back above re-emits the SAVED
            // page and overwrites the deep-link's selectTab. Scrolling the
            // pager directly is deterministic — the settled emission then
            // pushes the same tab back, self-consistently.
            LaunchedEffect(deepLinkFocusTab) {
                val idx = chipTabs.indexOfFirst { it.second == deepLinkFocusTab }
                if (idx >= 0) pagerState.scrollToPage(idx)
            }
            // In an order by name (each page's own sort), its scrollbar shows that name's letter
            // in a bubble while it's dragged.
            val sorts = state.sorts
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                when (chipTabs[page].second) {
                    LibraryTab.PLAYLISTS -> PlaylistsGrid(
                        playlists = state.playlists,
                        ownMixes = ownMixes,
                        anyServiceConnected = anyServiceConnected,
                        onPlayPlaylist = onPlayPlaylist,
                        onAddPlaylistToQueue = onAddPlaylistToQueue,
                        onRemovePlaylist = onRemovePlaylist,
                        onDeletePlaylist = onDeletePlaylist,
                        isMirrored = isMirrored,
                        canDeleteEverywhere = canDeleteEverywhere,
                        deleteGoesEverywhere = deleteGoesEverywhere,
                        followedPlaylistIds = followedPlaylistIds,
                        onUnfollowPlaylist = onUnfollowPlaylist,
                        onSetPlaylistImage = onSetPlaylistImage,
                        onRemovePlaylistImage = onRemovePlaylistImage,
                        onRenamePlaylist = onRenamePlaylist,
                        onTogglePlaylistPinned = onTogglePlaylistPinned,
                        onTogglePlaylistOnHome = onTogglePlaylistOnHome,
                        header = {},
                        noMatch = noMatchMessage(EmptyTab.PLAYLISTS, state.searchQuery, resources),
                        onClearFilters = clearSearch,
                        alphabetical = sorts.playlists == SortOrder.ALPHABETICAL,
                    )
                    LibraryTab.TRACKS -> TracksTab(
                        tracks = state.tracks,
                        genreSections = state.genreSections,
                        onListScrolling = onListScrolling,
                        currentlyPlayingTrackId = state.currentlyPlayingTrackId,
                        onTrackClick = onTrackClick,
                        onPlayNext = onPlayNext,
                        onAddToQueue = onAddToQueue,
                        onStartRadio = onStartRadio,
                        onDeleteTrack = onDeleteTrack,
                        anyServiceConnected = anyServiceConnected,
                        selection = selection,
                        userPlaylists = userPlaylists,
                        onSaveToPlaylist = onSaveToPlaylist,
                        onCreatePlaylistWithTrack = onCreatePlaylistWithTrack,
                        onDownloadTrack = onDownloadTrack,
                        onRemoveDownloadTrack = onRemoveDownloadTrack,
                        header = libraryHeader,
                        noMatch = noMatchMessage(EmptyTab.SONGS, state.searchQuery, resources, state.sourceFilter, state.flacRate),
                        onClearFilters = clearSearchAndFilter,
                        sectionName = songSectionName(sorts.songs),
                        onImport = { importPicker.launch(arrayOf("audio/*")) },
                        onOpenSync = onOpenSync,
                        onOpenSearch = onOpenSearch,
                        onOpenAccounts = onOpenAccounts,
                    )
                    LibraryTab.LIKED -> LikedTab(
                        tracks = likedTracks,
                        filter = likedFilter,
                        sources = likedSources,
                        currentlyPlayingTrackId = state.currentlyPlayingTrackId,
                        onSelectSource = onSelectLikedSource,
                        onTrackClick = onPlayLikedTrack,
                        onPlayNext = onPlayNext,
                        onAddToQueue = onAddToQueue,
                        onStartRadio = onStartRadio,
                        onDeleteTrack = onDeleteTrack,
                        selection = selection,
                        userPlaylists = userPlaylists,
                        onSaveToPlaylist = onSaveToPlaylist,
                        onCreatePlaylistWithTrack = onCreatePlaylistWithTrack,
                        onDownloadTrack = onDownloadTrack,
                        onRemoveDownloadTrack = onRemoveDownloadTrack,
                        noMatch = noMatchMessage(EmptyTab.LIKED_SONGS, state.searchQuery, resources),
                        onClearFilters = clearSearch,
                        sectionName = songSectionName(sorts.liked),
                    )
                    LibraryTab.ARTISTS -> ArtistsGrid(
                        artists = state.artists,
                        singleTrackArtists = state.singleTrackArtists,
                        anyServiceConnected = anyServiceConnected,
                        onPlayArtist = onPlayArtist,
                        onAddArtistToQueue = onAddArtistToQueue,
                        onDeleteArtist = onDeleteArtist,
                        header = {},
                        noMatch = noMatchMessage(EmptyTab.ARTISTS, state.searchQuery, resources),
                        onClearFilters = clearSearchAndLibraryOnly,
                        alphabetical = sorts.artists == SortOrder.ALPHABETICAL,
                    )
                    LibraryTab.ALBUMS -> AlbumsGrid(
                        albums = state.albums,
                        emptyMessage = stringResource(albumsEmptyMessage(downloadMode = !state.streamingMode)),
                        onPlayAlbum = onPlayAlbum,
                        onAddAlbumToQueue = onAddAlbumToQueue,
                        onRemoveAlbum = onRemoveAlbum,
                        onOpenAlbum = onOpenAlbum,
                        header = {},
                        noMatch = noMatchMessage(EmptyTab.ALBUMS, state.searchQuery, resources),
                        onClearFilters = clearSearch,
                        sectionName = albumSectionName(sorts.albums),
                    )
                    LibraryTab.DEVICE -> Unit // shown above, outside the pager
                }
            }
        }
    }
}

// ── Recently downloaded rail ─────────────────────────────────────────────────

/** A persisted filter that narrows the open tab, said on screen: tap it (or its close icon) to clear. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ActiveFilterChip(label: String, onClear: () -> Unit) {
    androidx.compose.material3.InputChip(
        selected = true,
        onClick = onClear,
        label = { Text(label) },
        trailingIcon = {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = stringResource(R.string.library_cd_clear_filter),
                modifier = Modifier.size(18.dp),
            )
        },
        modifier = Modifier.padding(horizontal = 20.dp),
    )
}

@Composable
private fun RecentlyDownloadedRail(
    tracks: List<Track>,
    onTrackClick: (Track) -> Unit,
) {
    Column {
        Text(
            text = stringResource(R.string.library_recently_downloaded),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 8.dp),
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(tracks, key = { it.id }) { track ->
                com.stash.core.ui.components.AlbumSquareCard(
                    title = track.title,
                    artist = track.artist,
                    // The cover kept on the phone first, as every song row draws it: offline the URL may show nothing (#928).
                    thumbnailUrl = track.albumArtPath ?: track.albumArtUrl,
                    year = null,
                    isLossless = track.fileFormat.equals("flac", ignoreCase = true),
                    onClick = { onTrackClick(track) },
                )
            }
        }
    }
}

// ── Liked subcategory (browse + sift likes by origin) ───────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LikedTab(
    tracks: List<Track>,
    filter: LikedFilter,
    sources: Set<LikedFilter>,
    currentlyPlayingTrackId: Long?,
    onSelectSource: (LikedFilter) -> Unit,
    onTrackClick: (Track) -> Unit,
    onPlayNext: (Track) -> Unit,
    onAddToQueue: (Track) -> Unit,
    onStartRadio: (Track) -> Unit,
    onDeleteTrack: (Track, Boolean) -> Unit,
    selection: SelectionState,
    userPlaylists: List<com.stash.core.ui.components.PlaylistInfo>,
    onSaveToPlaylist: (trackId: Long, playlistId: Long) -> Unit,
    onCreatePlaylistWithTrack: (name: String, trackId: Long) -> Unit,
    onDownloadTrack: (Long) -> Unit,
    onRemoveDownloadTrack: (Track) -> Unit,
    /** Empty-state line when the search emptied the list (see [noMatchMessage]). */
    noMatch: String? = null,
    onClearFilters: () -> Unit = {},
    /** Sorted by this name: the scrollbar shows its letter in a bubble while dragged ([songSectionName]). */
    sectionName: ((Track) -> String)? = null,
) {
    // Sift chips: "All" plus only the origins that actually have likes.
    val allLabel = stringResource(R.string.library_filter_all)
    val sift = buildList {
        add(allLabel to LikedFilter.ALL)
        if (LikedFilter.STASH in sources) add(stringResource(R.string.library_liked_source_stash) to LikedFilter.STASH)
        if (LikedFilter.SPOTIFY in sources) add(stringResource(R.string.library_filter_spotify) to LikedFilter.SPOTIFY)
        if (LikedFilter.YOUTUBE in sources) add(stringResource(R.string.library_filter_youtube) to LikedFilter.YOUTUBE)
        if (LikedFilter.SOUNDCLOUD in sources) add(stringResource(R.string.library_liked_source_soundcloud) to LikedFilter.SOUNDCLOUD)
    }

    // Track selected for the context-menu bottom sheet (opened via the ⋮ now;
    // long-press enters multi-select instead).
    var selectedTrack by remember { mutableStateOf<Track?>(null) }
    // Track whose share sheet is open (fork issue ParaliyzedEvo/Stash#40).
    var trackToShare by remember { mutableStateOf<Track?>(null) }
    trackToShare?.let { t ->
        com.stash.core.ui.components.ShareTrackSheet(
            track = t,
            onDismiss = { trackToShare = null },
        )
    }
    // Track whose Save-to-Playlist sheet is open (single-track path).
    var trackToSave by remember { mutableStateOf<Track?>(null) }
    // Track pending delete confirmation.
    var trackToDelete by remember { mutableStateOf<Track?>(null) }

    // Downloaded likes carry the check when the list mixes downloaded and streaming songs (the Songs tab's rule).
    val mixed = remember(tracks) { tracks.any { it.isDownloaded } && tracks.any { !it.isDownloaded } }
    val listState = rememberLazyListState()
    Box(Modifier.fillMaxSize()) {
        // The rows share one width reading and text measurer (TrackListItem's fit).
        com.stash.core.ui.components.TrackRowFitScope {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(bottom = bottomChromePadding(if (selection.isActive) 140.dp else 0.dp)),
            ) {
                // Only offer the sift when there's more than one origin to pick between.
                if (sift.size > 2) {
                    item {
                        com.stash.core.ui.components.CrispChipRow(
                            chips = sift.map { it.first },
                            selected = sift.firstOrNull { it.second == filter }?.first ?: allLabel,
                            onSelect = { label -> onSelectSource(sift.first { it.first == label }.second) },
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }
                }
                if (tracks.isEmpty()) {
                    item {
                        EmptyTabMessage(
                            noMatch = noMatch,
                            fallback = stringResource(R.string.library_liked_empty_hint),
                            onClear = onClearFilters,
                        )
                    }
                }
                items(tracks, key = { it.id }) { track ->
                    TrackListItem(
                        track = track,
                        onClick = {
                            if (selection.isActive) selection.toggle(track.id)
                            else onTrackClick(track)
                        },
                        isPlaying = track.id == currentlyPlayingTrackId,
                        onLongPress = { if (!selection.isActive) selection.enter(track.id) },
                        selectionActive = selection.isActive,
                        selected = selection.isSelected(track.id),
                        showAvailabilityTag = mixed,
                        onMoreClick = { selectedTrack = track },
                    )
                }
            }
        }
        VerticalScrollbar(
            state = listState,
            // The sift row (when shown) is the one item above the likes.
            sectionLabel = sectionName?.let { name ->
                alphabeticalSectionLabel(tracks, leadingItems = if (sift.size > 2) 1 else 0, name = name)
            },
        )
        // "Now playing ↑/↓" while the playing like is scrolled out of sight.
        NowPlayingJumpChip(
            listState = listState,
            trackIndex = remember(tracks, currentlyPlayingTrackId) {
                tracks.indexOfFirst { it.id == currentlyPlayingTrackId }
            },
            trackCount = tracks.size,
            enabled = !selection.isActive,
        )
    }

    // ── Context-menu bottom sheet (shared component) ────────────────────
    val musicPages = LocalMusicPages.current
    selectedTrack?.let { track ->
        val sheetState = rememberModalBottomSheetState()
        StashModalBottomSheet(
            onDismissRequest = { selectedTrack = null },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            com.stash.core.ui.components.TrackOptionsSheet(
                track = track,
                onPlayNext = { onPlayNext(it); selectedTrack = null },
                onAddToQueue = { onAddToQueue(it); selectedTrack = null },
                onStartRadio = { onStartRadio(it); selectedTrack = null },
                onSaveToPlaylist = { trackToSave = it; selectedTrack = null },
                onDismiss = { selectedTrack = null },
                onShare = { trackToShare = it; selectedTrack = null },
                onViewAlbum = musicPages.viewAlbumOf { selectedTrack = null },
                onViewArtist = musicPages.viewArtistOf { selectedTrack = null },
                onDownload = { onDownloadTrack(it.id); selectedTrack = null },
                onRemoveDownload = { onRemoveDownloadTrack(it); selectedTrack = null },
                onDelete = { trackToDelete = it; selectedTrack = null },
            )
        }
    }

    // ── Save to Playlist sheet (single-track) ───────────────────────────
    trackToSave?.let { track ->
        com.stash.core.ui.components.SaveToPlaylistSheet(
            playlists = userPlaylists,
            onSaveToPlaylist = { playlistId ->
                onSaveToPlaylist(track.id, playlistId)
                trackToSave = null
            },
            onCreatePlaylist = { name ->
                onCreatePlaylistWithTrack(name, track.id)
                trackToSave = null
            },
            onDismiss = { trackToSave = null },
        )
    }

    // ── Delete confirmation dialog ──────────────────────────────────────
    trackToDelete?.let { track ->
        var alsoBlacklist by remember(track.id) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { trackToDelete = null },
            title = { Text(stringResource(R.string.library_delete_track_title, track.title)) },
            text = {
                Column {
                    Text(
                        stringResource(
                            if (track.isDownloaded) R.string.library_delete_track_body_disk
                            else R.string.library_delete_track_body,
                            track.title,
                            track.artist,
                        ),
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { alsoBlacklist = !alsoBlacklist },
                    ) {
                        androidx.compose.material3.Checkbox(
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
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteTrack(track, alsoBlacklist)
                        trackToDelete = null
                    },
                ) {
                    Text(
                        text = stringResource(if (alsoBlacklist) R.string.playlist_delete_and_block else R.string.library_action_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { trackToDelete = null }) {
                    Text(stringResource(R.string.library_cancel))
                }
            },
        )
    }
}

// ── Search bar ───────────────────────────────────────────────────────────────

@Composable
private fun GlassSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val extendedColors = StashTheme.extendedColors

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp)),
        color = extendedColors.glassBackground,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, extendedColors.glassBorder),
    ) {
        TextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = {
                Text(
                    stringResource(R.string.library_search_hint),
                    color = extendedColors.textTertiary,
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = stringResource(R.string.library_cd_search_icon),
                    tint = extendedColors.textTertiary,
                )
            },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.library_cd_clear_search),
                            tint = extendedColors.textTertiary,
                        )
                    }
                }
            },
            singleLine = true,
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                cursorColor = MaterialTheme.colorScheme.primary,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                focusedTextColor = MaterialTheme.colorScheme.onBackground,
                unfocusedTextColor = MaterialTheme.colorScheme.onBackground,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

// ── Local import progress strip ─────────────────────────────────────────────

/**
 * Compact banner that appears below the Library header while
 * [LocalImportState] is non-Idle. Shows progress during a batch import,
 * a summary after Done, or an error + dismiss after Error. Hides
 * completely when [state] is [LocalImportState.Idle].
 */
@Composable
private fun LocalImportStrip(
    state: com.stash.data.download.files.LocalImportState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (state) {
        com.stash.data.download.files.LocalImportState.Idle -> Unit
        is com.stash.data.download.files.LocalImportState.Running -> {
            Spacer(modifier = Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.library_importing_progress, state.current, state.total),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    androidx.compose.material3.TextButton(onClick = onCancel) {
                        Text(stringResource(R.string.library_cancel))
                    }
                }
                androidx.compose.material3.LinearProgressIndicator(
                    progress = {
                        if (state.total == 0) 0f
                        else state.current.toFloat() / state.total.toFloat()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        is com.stash.data.download.files.LocalImportState.Done -> {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val importedText = pluralStringResource(R.plurals.library_imported_tracks, state.imported, state.imported)
                Text(
                    text = if (state.failed > 0) stringResource(R.string.library_imported_with_failures, importedText, state.failed) else importedText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                androidx.compose.material3.TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.library_dismiss))
                }
            }
        }
        is com.stash.data.download.files.LocalImportState.Error -> {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.library_import_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        text = state.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                androidx.compose.material3.TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.library_dismiss))
                }
            }
        }
    }
}

// ── Playlists tab (2-column grid) ────────────────────────────────────────────

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun PlaylistsGrid(
    playlists: List<Playlist>,
    /** The mixes made in New mix, by playlist, with their feels: each is shown as its record. */
    ownMixes: Map<Long, List<String>> = emptyMap(),
    anyServiceConnected: Boolean,
    onPlayPlaylist: (Playlist) -> Unit,
    onAddPlaylistToQueue: (Playlist) -> Unit,
    onRemovePlaylist: (Playlist) -> Unit,
    onDeletePlaylist: (Playlist, Boolean, Boolean) -> Unit,
    isMirrored: (Long) -> Boolean = { false },
    canDeleteEverywhere: (Long) -> Boolean = { false },
    /** A Stash account's space: a delete or Remove of the playlist goes to every device, with nothing to choose. */
    deleteGoesEverywhere: (Long) -> Boolean = { false },
    followedPlaylistIds: Set<Long> = emptySet(),
    onUnfollowPlaylist: (Playlist) -> Unit = {},
    onSetPlaylistImage: (Long, Uri) -> Unit,
    onRemovePlaylistImage: (Long) -> Unit,
    onRenamePlaylist: (Playlist, String) -> Unit = { _, _ -> },
    onTogglePlaylistPinned: (Playlist) -> Unit,
    onTogglePlaylistOnHome: (Playlist) -> Unit,
    header: @Composable () -> Unit = {},
    /** Empty-state line when the search emptied the grid (see [noMatchMessage]). */
    noMatch: String? = null,
    onClearFilters: () -> Unit = {},
    /** Sorted A–Z: the scrollbar shows a letter bubble while dragged. */
    alphabetical: Boolean = false,
) {
    // Playlist selected for the context-menu bottom sheet.
    var selectedPlaylist by remember { mutableStateOf<Playlist?>(null) }
    // Playlist whose share sheet is open.
    // Held as an id so the sheet survives rotation; the Playlist is looked up from the list shown.
    var sharePlaylistId by rememberSaveable { mutableStateOf<Long?>(null) }
    // Playlist being renamed. An id, as above.
    var renamePlaylistId by rememberSaveable { mutableStateOf<Long?>(null) }
    // Playlist pending delete confirmation.
    var playlistToDelete by remember { mutableStateOf<Playlist?>(null) }
    // Playlist pending remove confirmation (the list goes; its songs stay).
    var playlistToRemove by remember { mutableStateOf<Playlist?>(null) }
    // Playlist awaiting image picker result.
    var playlistForImagePick by remember { mutableStateOf<Playlist?>(null) }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null && playlistForImagePick != null) {
            onSetPlaylistImage(playlistForImagePick!!.id, uri)
        }
        playlistForImagePick = null
    }

    val gridState = rememberLazyGridState()
    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(2),
            contentPadding = PaddingValues(start = 20.dp, top = 8.dp, end = 20.dp, bottom = bottomChromePadding(8.dp)),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Full-width leading header (Shuffle hero + recent rail, Songs-tab only).
            item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                header()
            }
            if (playlists.isEmpty()) {
                item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                    EmptyTabMessage(
                        noMatch = noMatch,
                        fallback = stringResource(
                            if (anyServiceConnected) R.string.library_playlists_empty_connected
                            else R.string.library_playlists_empty_disconnected,
                        ),
                        onClear = onClearFilters,
                    )
                }
            }
            items(playlists, key = { it.id }) { playlist ->
                if (isMadeForYou(playlist.sourceId)) {
                    MadePlaylistCard(playlist, onClick = { onPlayPlaylist(playlist) }, onLongClick = { selectedPlaylist = playlist })
                } else if (playlist.id in ownMixes && playlist.artUrl != null && !PlaylistCoverFiles.isPicked(playlist.artUrl)) {
                    MixRecordCard(playlist, ownMixes.getValue(playlist.id), onClick = { onPlayPlaylist(playlist) }, onLongClick = { selectedPlaylist = playlist })
                } else if (playlist.artUrl != null) {
                    // Playlist with artwork: image background + dark overlay
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .combinedClickable(
                                onClick = { onPlayPlaylist(playlist) },
                                onLongClick = { selectedPlaylist = playlist },
                            ),
                    ) {
                        AsyncImage(
                            model = playlist.artUrl,
                            contentDescription = stringResource(R.string.library_cd_album_artwork, playlist.name),
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                        // Dark scrim overlay for text legibility
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(
                                            Color.Transparent,
                                            Color.Black.copy(alpha = 0.7f),
                                        ),
                                        startY = 40f,
                                    ),
                                ),
                        )
                        // Text pinned to bottom
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = playlist.name,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color.White,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                // A list Stash makes (or a link import) names no service here.
                                playlistSourceMark(playlist.source, playlist.sourceId)?.let { SourceIndicator(source = it) }
                                Text(
                                    text = pluralStringResource(R.plurals.library_tracks_count, playlist.trackCount, playlist.trackCount),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.White.copy(alpha = 0.8f),
                                )
                            }
                        }
                        // Inside the artwork Box, so TopEnd is the card's corner. It used to sit
                        // after the Box, straight in the grid item, where align() resolved to an
                        // outer BoxScope, did nothing, and the pin landed at the cell's top-start.
                        if (playlist.pinned) {
                            Icon(
                                imageVector = Icons.Default.PushPin,
                                contentDescription = stringResource(R.string.library_cd_pinned),
                                tint = Color.White,
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(8.dp)
                                    .size(16.dp),
                            )
                        }
                    }
                } else {
                    // No artwork: keep the original GlassCard look
                    GlassCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = { onPlayPlaylist(playlist) },
                                onLongClick = { selectedPlaylist = playlist },
                            ),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            // A pinned playlist without art showed no pin at all.
                            Row(verticalAlignment = Alignment.Top) {
                                Text(
                                    text = playlist.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (playlist.pinned) {
                                    Icon(
                                        imageVector = Icons.Default.PushPin,
                                        contentDescription = stringResource(R.string.library_cd_pinned),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .padding(start = 4.dp)
                                            .size(16.dp),
                                    )
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                // A list Stash makes (or a link import) names no service here.
                                playlistSourceMark(playlist.source, playlist.sourceId)?.let { SourceIndicator(source = it) }
                                Text(
                                    text = pluralStringResource(R.plurals.library_tracks_count, playlist.trackCount, playlist.trackCount),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
        VerticalScrollbar(
            state = gridState,
            // Pinned playlists lead (A–Z among themselves), so the letters run A–Z twice:
            // each bubble is still the letter of the playlist under it.
            sectionLabel = if (alphabetical) {
                alphabeticalSectionLabel(playlists, leadingItems = 1) { it.name }
            } else {
                null
            },
        )
    }

    // ── Context-menu bottom sheet ───────────────────────────────────────
    selectedPlaylist?.let { playlist ->
        val sheetState = rememberModalBottomSheetState()
        StashModalBottomSheet(
            onDismissRequest = { selectedPlaylist = null },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            // Header: playlist name + track count
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 8.dp),
            ) {
                Text(
                    text = playlist.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = pluralStringResource(R.plurals.library_tracks_count, playlist.trackCount, playlist.trackCount),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            BottomSheetActionRow(
                icon = if (playlist.pinned) Icons.Default.PushPin else Icons.Outlined.PushPin,
                label = stringResource(if (playlist.pinned) R.string.library_playlist_unpin else R.string.library_playlist_pin),
                onClick = {
                    onTogglePlaylistPinned(playlist)
                    selectedPlaylist = null
                },
            )

            // On a mix the Home pin is its Favorite, so it says so, as on Home.
            val onHome = playlist.pinnedToHomeAt != null
            val isMix = playlist.isMix()
            BottomSheetActionRow(
                icon = when {
                    isMix && onHome -> Icons.Filled.Favorite
                    isMix -> Icons.Filled.FavoriteBorder
                    onHome -> Icons.Filled.Home
                    else -> Icons.Outlined.Home
                },
                label = stringResource(
                    when {
                        isMix && onHome -> R.string.library_playlist_remove_favorites
                        isMix -> R.string.library_playlist_favorite
                        onHome -> R.string.library_playlist_remove_home
                        else -> R.string.library_playlist_show_home
                    },
                ),
                onClick = {
                    onTogglePlaylistOnHome(playlist)
                    selectedPlaylist = null
                },
            )

            BottomSheetActionRow(
                icon = Icons.Default.PlayArrow,
                label = stringResource(R.string.library_action_play_all),
                onClick = {
                    onPlayPlaylist(playlist)
                    selectedPlaylist = null
                },
            )
            BottomSheetActionRow(
                icon = Icons.Default.PlaylistAdd,
                label = com.stash.core.ui.components.playNextLabel(com.stash.core.ui.components.LocalListenTogetherRole.current, stringResource(R.string.library_action_add_to_queue_caps)), // session: queue or suggest
                onClick = {
                    onAddPlaylistToQueue(playlist)
                    selectedPlaylist = null
                },
            )
            BottomSheetActionRow(
                icon = Icons.Default.Share,
                label = stringResource(R.string.playlist_cd_share_mix),
                onClick = {
                    sharePlaylistId = playlist.id
                    selectedPlaylist = null
                },
            )
            // Save to Google Drive: only while Drive is connected; the playlist's downloads go.
            com.stash.core.ui.components.LocalSaveToCloud.current?.let { save ->
                BottomSheetActionRow(
                    icon = Icons.Default.CloudUpload,
                    label = com.stash.core.ui.components.SAVE_TO_CLOUD_LABEL,
                    onClick = {
                        save(com.stash.core.ui.components.CloudSaveTarget.Playlist(playlist.id))
                        selectedPlaylist = null
                    },
                )
            }
            // An active follow is read-only (spec §6): no image edits, and Unfollow replaces Remove/Delete.
            val followed = playlist.id in followedPlaylistIds
            // The listener's own playlists only: a synced one takes its name from the service again at each sync.
            if (!followed && com.stash.core.data.repository.OwnPlaylists.canRename(playlist)) {
                BottomSheetActionRow(
                    icon = Icons.Default.Edit,
                    label = stringResource(R.string.playlist_rename),
                    onClick = {
                        renamePlaylistId = playlist.id
                        selectedPlaylist = null
                    },
                )
            }
            // Image options — only for custom playlists
            if (playlist.type == PlaylistType.CUSTOM && !followed) {
                BottomSheetActionRow(
                    icon = Icons.Default.Image,
                    label = stringResource(if (playlist.artUrl != null) R.string.library_playlist_change_image else R.string.library_playlist_add_image),
                    onClick = {
                        playlistForImagePick = playlist
                        selectedPlaylist = null
                        imagePickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                )

                // Remove Image — only shown when a custom image is set
                if (playlist.artUrl != null) {
                    BottomSheetActionRow(
                        icon = Icons.Default.ImageNotSupported,
                        label = stringResource(R.string.library_playlist_remove_image),
                        onClick = {
                            onRemovePlaylistImage(playlist.id)
                            selectedPlaylist = null
                        },
                    )
                }
            }

            if (followed) {
                // Unfollow removes the playlist (and can take its downloads): second tap confirms.
                var confirmUnfollow by remember(playlist.id) { mutableStateOf(false) }
                BottomSheetActionRow(
                    icon = Icons.Default.RemoveCircleOutline,
                    label = stringResource(if (confirmUnfollow) R.string.playlist_unfollow_confirm else R.string.playlist_unfollow),
                    tint = MaterialTheme.colorScheme.error,
                    onClick = {
                        if (confirmUnfollow) {
                            onUnfollowPlaylist(playlist)
                            selectedPlaylist = null
                        } else {
                            confirmUnfollow = true
                        }
                    },
                )
            } else {
                BottomSheetActionRow(
                    icon = Icons.Default.RemoveCircleOutline,
                    label = stringResource(R.string.library_playlist_remove),
                    // Confirmed like its neighbours (Delete's dialog, Unfollow's second tap): a
                    // removed custom playlist can't be brought back, and its shared link dies too.
                    onClick = {
                        playlistToRemove = playlist
                        selectedPlaylist = null
                    },
                )
                BottomSheetActionRow(
                    icon = Icons.Default.Delete,
                    label = stringResource(R.string.library_playlist_delete_and_songs),
                    tint = MaterialTheme.colorScheme.error,
                    onClick = {
                        playlistToDelete = playlist
                        selectedPlaylist = null
                    },
                )
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    renamePlaylistId?.let { id -> playlists.firstOrNull { it.id == id } }?.let { playlist ->
        com.stash.core.ui.components.PlaylistNameDialog(
            title = stringResource(R.string.playlist_rename),
            confirmLabel = stringResource(R.string.playlist_rename_confirm),
            initialName = playlist.name,
            onConfirm = { renamePlaylistId = null; onRenamePlaylist(playlist, it) },
            onDismiss = { renamePlaylistId = null },
        )
    }

    sharePlaylistId?.let { id -> playlists.firstOrNull { it.id == id } }?.let {
        com.stash.feature.library.share.ShareMixSheet(it.id, it.name, it.trackCount, onDismiss = { sharePlaylistId = null })
    }

    // ── Remove confirmation dialog ──────────────────────────────────────
    playlistToRemove?.let { playlist ->
        // A Stash account's space: removing it here removes it on every device (sync-v1 §11.6), said before anything goes.
        val allDevices = remember(playlist.id) { deleteGoesEverywhere(playlist.id) }
        AlertDialog(
            onDismissRequest = { playlistToRemove = null },
            title = { Text(stringResource(R.string.library_remove_playlist_title, playlist.name)) },
            text = {
                Column {
                    Text(stringResource(R.string.library_remove_playlist_body))
                    if (allDevices) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(stringResource(R.string.library_playlist_removed_on_all_devices), style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRemovePlaylist(playlist)
                        playlistToRemove = null
                    },
                ) {
                    Text(stringResource(R.string.library_remove), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { playlistToRemove = null }) {
                    Text(stringResource(R.string.library_cancel))
                }
            },
        )
    }

    // ── Delete confirmation dialog ──────────────────────────────────────
    playlistToDelete?.let { playlist ->
        var alsoBlacklist by remember(playlist.id) { mutableStateOf(false) }
        // A playlist that mirrors with Stash on the web (spec §2.4): delete it everywhere, or only here (it stops mirroring).
        val mirrored = remember(playlist.id) { isMirrored(playlist.id) }
        // "Everywhere" only when this phone sends playlists and has joined them, or for a read-only one (as the web; R-S4).
        val offerEverywhere = remember(playlist.id) { canDeleteEverywhere(playlist.id) }
        // A Stash account's space: there is no "only here" (sync-v1 §11.6). No choice, one line, and it goes everywhere.
        val allDevices = remember(playlist.id) { deleteGoesEverywhere(playlist.id) }
        var everywhere by remember(playlist.id) { mutableStateOf(allDevices) }
        AlertDialog(
            onDismissRequest = { playlistToDelete = null },
            title = { Text(stringResource(R.string.library_delete_playlist_title, playlist.name)) },
            text = {
                Column {
                    Text(stringResource(deletePlaylistBody(alsoBlacklist), playlist.name))
                    if (allDevices) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(stringResource(R.string.library_playlist_deleted_on_all_devices), style = MaterialTheme.typography.bodySmall)
                    }
                    if (!allDevices && mirrored && !offerEverywhere) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            stringResource(R.string.library_delete_playlist_only_here_note),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (!allDevices && mirrored && offerEverywhere) {
                        Spacer(modifier = Modifier.height(12.dp))
                        listOf(
                            true to stringResource(R.string.library_delete_playlist_everywhere),
                            false to stringResource(R.string.library_delete_playlist_only_here),
                        ).forEach { (all, label) ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().clickable { everywhere = all },
                            ) {
                                androidx.compose.material3.RadioButton(selected = everywhere == all, onClick = { everywhere = all })
                                Text(label, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { alsoBlacklist = !alsoBlacklist },
                    ) {
                        androidx.compose.material3.Checkbox(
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
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeletePlaylist(playlist, alsoBlacklist, everywhere)
                        playlistToDelete = null
                    },
                ) {
                    Text(
                        text = stringResource(if (alsoBlacklist) R.string.playlist_delete_and_block else R.string.library_action_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { playlistToDelete = null }) {
                    Text(stringResource(R.string.library_cancel))
                }
            },
        )
    }
}

// ── Tracks tab (lazy column of TrackListItems) ──────────────────────────────

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun TracksTab(
    tracks: List<Track>,
    /** Under the Genre sort: [tracks] cut into genre sections (sticky headers); empty = a flat list. */
    genreSections: List<GenreSection> = emptyList(),
    onListScrolling: (Boolean) -> Unit = {},
    currentlyPlayingTrackId: Long?,
    onTrackClick: (Track) -> Unit,
    onPlayNext: (Track) -> Unit,
    onAddToQueue: (Track) -> Unit,
    onStartRadio: (Track) -> Unit,
    onDeleteTrack: (Track, Boolean) -> Unit,
    anyServiceConnected: Boolean,
    selection: SelectionState,
    userPlaylists: List<com.stash.core.ui.components.PlaylistInfo>,
    onSaveToPlaylist: (trackId: Long, playlistId: Long) -> Unit,
    onCreatePlaylistWithTrack: (name: String, trackId: Long) -> Unit,
    onDownloadTrack: (Long) -> Unit,
    onRemoveDownloadTrack: (Track) -> Unit,
    header: @Composable () -> Unit = {},
    /** Empty-state line when the search or source filter emptied the list (see [noMatchMessage]). */
    noMatch: String? = null,
    onClearFilters: () -> Unit = {},
    /** Sorted by this name: the scrollbar shows its letter in a bubble while dragged ([songSectionName]). */
    sectionName: ((Track) -> String)? = null,
    // The empty library's ways in (see LibraryEmptyState).
    onImport: () -> Unit = {},
    onOpenSync: () -> Unit = {},
    onOpenSearch: () -> Unit = {},
    onOpenAccounts: () -> Unit = {},
) {
    if (tracks.isEmpty()) {
        Column {
            header()
            if (noMatch != null) {
                // The listener's own search or filter emptied it: one tap undoes that.
                EmptyTabMessage(noMatch, onClearFilters)
            } else {
                // Nothing narrows the list, so nothing is downloaded at all: say how music gets here.
                LibraryEmptyState(
                    anyServiceConnected = anyServiceConnected,
                    onOpenSync = onOpenSync,
                    onOpenAccounts = onOpenAccounts,
                    onOpenSearch = onOpenSearch,
                    onImport = onImport,
                )
            }
        }
        return
    }

    // Tag rows Offline/Online only when the list actually mixes both.
    val mixed = remember(tracks) {
        tracks.any { it.isDownloaded } && tracks.any { !it.isDownloaded }
    }

    // Track selected for the context-menu bottom sheet (opened via the ⋮ now;
    // long-press enters multi-select instead).
    var selectedTrack by remember { mutableStateOf<Track?>(null) }
    // Track whose share sheet is open (fork issue ParaliyzedEvo/Stash#40).
    var trackToShare by remember { mutableStateOf<Track?>(null) }
    trackToShare?.let { t ->
        com.stash.core.ui.components.ShareTrackSheet(
            track = t,
            onDismiss = { trackToShare = null },
        )
    }
    // Track whose Save-to-Playlist sheet is open (single-track path).
    var trackToSave by remember { mutableStateOf<Track?>(null) }
    // Track pending delete confirmation.
    var trackToDelete by remember { mutableStateOf<Track?>(null) }

    val listState = rememberLazyListState()
    val grouped = genreSections.isNotEmpty()
    // Genre order: the list item at each index, for the scrollbar's genre label and the Now
    // playing jump (a header, the "No genre yet" note and the songs are all lazy items).
    val noGenreLabel = stringResource(R.string.library_genre_none)
    val genreLayout = remember(genreSections, noGenreLabel) {
        if (genreSections.isEmpty()) null else GenreListLayout.of(genreSections, noGenreLabel)
    }
    // The Genre grouping waits for the list to rest before taking newly found genres.
    val currentOnListScrolling by rememberUpdatedState(onListScrolling)
    LaunchedEffect(listState, grouped) {
        if (grouped) {
            snapshotFlow { listState.isScrollInProgress }.collect { currentOnListScrolling(it) }
        } else {
            currentOnListScrolling(false)
        }
    }
    Box(Modifier.fillMaxSize()) {
        // The rows share one width reading and text measurer (TrackListItem's fit).
        com.stash.core.ui.components.TrackRowFitScope {
            LazyColumn(
                state = listState,
                // While selecting, the mini-player hides (Task 7) but the bottom
                // selection bar takes its place — pad enough that the last row clears
                // it in either state.
                contentPadding = PaddingValues(bottom = bottomChromePadding(if (selection.isActive) 140.dp else 0.dp)),
            ) {
                item { header() }
                val trackRow: @Composable (Track) -> Unit = { track ->
                    TrackListItem(
                        track = track,
                        onClick = {
                            if (selection.isActive) selection.toggle(track.id)
                            else onTrackClick(track)
                        },
                        isPlaying = track.id == currentlyPlayingTrackId,
                        onLongPress = { if (!selection.isActive) selection.enter(track.id) },
                        selectionActive = selection.isActive,
                        selected = selection.isSelected(track.id),
                        showAvailabilityTag = mixed,
                        onMoreClick = { selectedTrack = track },
                    )
                }
                if (grouped) {
                    for (section in genreSections) {
                        stickyHeader(key = "genre:${section.key}", contentType = "genreHeader") {
                            GenreHeader(name = section.name ?: noGenreLabel, count = section.tracks.size)
                        }
                        if (section.artistsLookingUp > 0) {
                            item(key = "genre-looking-up", contentType = "genreLookingUp") {
                                LookingUpGenresLine(section.artistsLookingUp)
                            }
                        }
                        if (section.isNoGenre && section.hasCheckedWithoutGenre) {
                            item(key = "genre-none-note", contentType = "genreNote") { NoGenreNote() }
                        }
                        items(section.tracks, key = { it.id }, contentType = { "track" }) { track -> trackRow(track) }
                    }
                } else {
                    items(tracks, key = { it.id }) { track -> trackRow(track) }
                }
            }
        }
        VerticalScrollbar(
            state = listState,
            // Item 0 is the recently-downloaded header. By a name: its letter; Genre: the genre.
            sectionLabel = when {
                genreLayout != null -> genreLayout::labelAt
                sectionName != null -> alphabeticalSectionLabel(tracks, leadingItems = 1, name = sectionName)
                else -> null
            },
        )
        // "Now playing ↑/↓" while the playing song is scrolled out of sight: one tap back
        // to it from anywhere in a long library.
        if (genreLayout != null) {
            // Headers sit between the songs, so the chip is given the playing row's own item
            // index: one "track" with everything after it counted as trailing items.
            val playingItem = remember(genreLayout, currentlyPlayingTrackId) {
                genreLayout.itemIndexOfTrack(currentlyPlayingTrackId)
            }
            NowPlayingJumpChip(
                listState = listState,
                trackIndex = if (playingItem >= 0) 0 else -1,
                trackCount = 1,
                enabled = !selection.isActive,
                trailingItemCount = if (playingItem >= 0) genreLayout.itemCount - 1 - playingItem else 0,
            )
        } else {
            NowPlayingJumpChip(
                listState = listState,
                trackIndex = remember(tracks, currentlyPlayingTrackId) {
                    tracks.indexOfFirst { it.id == currentlyPlayingTrackId }
                },
                trackCount = tracks.size,
                enabled = !selection.isActive,
            )
        }
    }

    // ── Context-menu bottom sheet (shared component) ────────────────────
    val musicPages = LocalMusicPages.current
    selectedTrack?.let { track ->
        val sheetState = rememberModalBottomSheetState()
        StashModalBottomSheet(
            onDismissRequest = { selectedTrack = null },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            com.stash.core.ui.components.TrackOptionsSheet(
                track = track,
                onPlayNext = { onPlayNext(it); selectedTrack = null },
                onAddToQueue = { onAddToQueue(it); selectedTrack = null },
                onStartRadio = { onStartRadio(it); selectedTrack = null },
                onSaveToPlaylist = { trackToSave = it; selectedTrack = null },
                onDismiss = { selectedTrack = null },
                onShare = { trackToShare = it; selectedTrack = null },
                onViewAlbum = musicPages.viewAlbumOf { selectedTrack = null },
                onViewArtist = musicPages.viewArtistOf { selectedTrack = null },
                onDownload = { onDownloadTrack(it.id); selectedTrack = null },
                onRemoveDownload = { onRemoveDownloadTrack(it); selectedTrack = null },
                onDelete = { trackToDelete = it; selectedTrack = null },
            )

            // Bottom padding for gesture navigation inset
            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    // ── Save to Playlist sheet (single-track) ───────────────────────────
    trackToSave?.let { track ->
        com.stash.core.ui.components.SaveToPlaylistSheet(
            playlists = userPlaylists,
            onSaveToPlaylist = { playlistId ->
                onSaveToPlaylist(track.id, playlistId)
                trackToSave = null
            },
            onCreatePlaylist = { name ->
                onCreatePlaylistWithTrack(name, track.id)
                trackToSave = null
            },
            onDismiss = { trackToSave = null },
        )
    }

    // ── Delete confirmation dialog ──────────────────────────────────────
    trackToDelete?.let { track ->
        var alsoBlacklist by remember(track.id) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { trackToDelete = null },
            title = { Text(stringResource(R.string.library_delete_track_title, track.title)) },
            text = {
                Column {
                    Text(
                        stringResource(
                            if (track.isDownloaded) R.string.library_delete_track_body_disk
                            else R.string.library_delete_track_body,
                            track.title,
                            track.artist,
                        ),
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { alsoBlacklist = !alsoBlacklist },
                    ) {
                        androidx.compose.material3.Checkbox(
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
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteTrack(track, alsoBlacklist)
                        trackToDelete = null
                    },
                ) {
                    Text(
                        text = stringResource(if (alsoBlacklist) R.string.playlist_delete_and_block else R.string.library_action_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { trackToDelete = null }) {
                    Text(stringResource(R.string.library_cancel))
                }
            },
        )
    }
}

/**
 * A single action row inside the track context-menu bottom sheet.
 *
 * @param icon  Leading icon for the action.
 * @param label Human-readable label.
 * @param tint  Icon and label color. Defaults to [MaterialTheme.colorScheme.onSurface].
 * @param onClick Callback when the row is tapped.
 */
@Composable
private fun BottomSheetActionRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    tint: Color = MaterialTheme.colorScheme.onSurface,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = tint,
        )
    }
}

// ── Artists tab (2-column grid) ──────────────────────────────────────────────

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun ArtistsGrid(
    artists: List<ArtistInfo>,
    singleTrackArtists: List<ArtistInfo>,
    anyServiceConnected: Boolean,
    onPlayArtist: (String) -> Unit,
    onAddArtistToQueue: (String) -> Unit,
    onDeleteArtist: (String) -> Unit,
    header: @Composable () -> Unit = {},
    /** Empty-state line when the search emptied the grid (see [noMatchMessage]). */
    noMatch: String? = null,
    onClearFilters: () -> Unit = {},
    /** Sorted A–Z: the scrollbar shows a letter bubble while dragged. */
    alphabetical: Boolean = false,
) {
    if (artists.isEmpty() && singleTrackArtists.isEmpty()) {
        Column {
            header()
            EmptyTabMessage(
                noMatch = noMatch,
                fallback = stringResource(
                    if (anyServiceConnected) R.string.library_artists_empty_connected
                    else R.string.library_artists_empty_disconnected,
                ),
                onClear = onClearFilters,
            )
        }
        return
    }

    var artistToDelete by remember { mutableStateOf<ArtistInfo?>(null) }
    var selectedArtist by remember { mutableStateOf<ArtistInfo?>(null) }
    var showSingleTrack by remember { mutableStateOf(false) }

    val displayList = if (showSingleTrack) artists + singleTrackArtists else artists

    val gridState = rememberLazyGridState()
    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(2),
            contentPadding = PaddingValues(start = 20.dp, top = 8.dp, end = 20.dp, bottom = bottomChromePadding(8.dp)),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) { header() }
            items(displayList, key = { it.name }) { artist ->
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp)
                        .combinedClickable(
                            onClick = { onPlayArtist(artist.name) },
                            onLongClick = { selectedArtist = artist },
                        ),
                ) {
                    ArtistAvatar(
                        name = artist.name,
                        photoUrl = artist.photoUrl,
                        artUrl = artist.artUrl,
                        size = 72.dp,
                    )
                    Text(
                        text = artist.name,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = pluralStringResource(R.plurals.library_tracks_count, artist.trackCount, artist.trackCount),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Collapsible section for single-track artists
            if (singleTrackArtists.isNotEmpty()) {
                item(span = { GridItemSpan(2) }) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                            .clickable { showSingleTrack = !showSingleTrack },
                        color = StashTheme.extendedColors.glassBackground,
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp, StashTheme.extendedColors.glassBorder,
                        ),
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = if (showSingleTrack) stringResource(R.string.library_hide_single_track_artists)
                                else pluralStringResource(R.plurals.library_single_track_artists_count, singleTrackArtists.size, singleTrackArtists.size),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = if (showSingleTrack) Icons.Default.ExpandLess
                                else Icons.Default.ExpandMore,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        VerticalScrollbar(
            state = gridState,
            // Item 0 is the header; the "artists with 1 track" toggle after the grid shows no letter.
            sectionLabel = if (alphabetical) {
                alphabeticalSectionLabel(displayList, leadingItems = 1) { it.name }
            } else {
                null
            },
        )
    }

    // ── Context-menu bottom sheet ───────────────────────────────────────
    selectedArtist?.let { artist ->
        val sheetState = rememberModalBottomSheetState()
        StashModalBottomSheet(
            onDismissRequest = { selectedArtist = null },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            // Header: artist name + track count
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 8.dp),
            ) {
                Text(
                    text = artist.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = pluralStringResource(R.plurals.library_tracks_count, artist.trackCount, artist.trackCount),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            BottomSheetActionRow(
                icon = Icons.Default.PlayArrow,
                label = stringResource(R.string.library_artist_play_all),
                onClick = {
                    onPlayArtist(artist.name)
                    selectedArtist = null
                },
            )
            BottomSheetActionRow(
                icon = Icons.Default.PlaylistAdd,
                label = com.stash.core.ui.components.playNextLabel(com.stash.core.ui.components.LocalListenTogetherRole.current, stringResource(R.string.library_action_add_to_queue_caps)), // session: queue or suggest
                onClick = {
                    onAddArtistToQueue(artist.name)
                    selectedArtist = null
                },
            )
            // Deletes downloaded songs only: an artist with none (Stream only lists them) has
            // nothing on the phone to delete.
            if (artist.downloadedCount > 0) {
                BottomSheetActionRow(
                    icon = Icons.Default.Delete,
                    label = stringResource(R.string.library_artist_delete_all),
                    tint = MaterialTheme.colorScheme.error,
                    onClick = {
                        artistToDelete = artist
                        selectedArtist = null
                    },
                )
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    // Delete artist confirmation
    artistToDelete?.let { artist ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { artistToDelete = null },
            title = { Text(stringResource(R.string.library_artist_delete_all_title, artist.name)) },
            // downloadedCount, not trackCount: the card counts every song its page lists, but
            // this deletes only the downloaded ones it leads (LibraryViewModel.deleteArtist).
            text = {
                Text(
                    pluralStringResource(R.plurals.library_artist_delete_all_body, artist.downloadedCount, artist.downloadedCount),
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        onDeleteArtist(artist.name)
                        artistToDelete = null
                    },
                ) {
                    Text(stringResource(R.string.library_action_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { artistToDelete = null }) {
                    Text(stringResource(R.string.library_cancel))
                }
            },
        )
    }
}

// ── Albums tab (2-column grid) ───────────────────────────────────────────────

/**
 * Library › Albums: saved albums only (owner, 2026-11-02), each card opening its own tracklist in
 * album order. Cards are keyed by the saved album's row, so two albums sharing a title and artist
 * can never collide (the #244 crash).
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun AlbumsGrid(
    albums: List<AlbumInfo>,
    /** What the tab says with no saved album to list ([albumsEmptyMessage]). */
    emptyMessage: String,
    onPlayAlbum: (AlbumInfo) -> Unit,
    onAddAlbumToQueue: (AlbumInfo) -> Unit,
    onRemoveAlbum: (AlbumInfo) -> Unit,
    onOpenAlbum: (AlbumInfo) -> Unit,
    header: @Composable () -> Unit = {},
    /** Empty-state line when the search emptied the grid (see [noMatchMessage]). */
    noMatch: String? = null,
    onClearFilters: () -> Unit = {},
    /** Sorted by this name: the scrollbar shows its letter in a bubble while dragged ([albumSectionName]). */
    sectionName: ((AlbumInfo) -> String)? = null,
) {
    if (albums.isEmpty()) {
        Column {
            header()
            EmptyTabMessage(noMatch = noMatch, fallback = emptyMessage, onClear = onClearFilters)
        }
        return
    }

    var selectedAlbum by remember { mutableStateOf<AlbumInfo?>(null) }
    var albumToRemove by remember { mutableStateOf<AlbumInfo?>(null) }

    val gridState = rememberLazyGridState()
    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Fixed(2),
            contentPadding = PaddingValues(start = 20.dp, top = 8.dp, end = 20.dp, bottom = bottomChromePadding(8.dp)),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) { header() }
            items(albums, key = { it.playlistId }) { album ->
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .combinedClickable(
                            onClick = { onOpenAlbum(album) },
                            onLongClick = { selectedAlbum = album },
                        ),
                ) {
                    // Album art: the remote URL, else the fallback icon. AlbumArtwork also falls
                    // back to the icon while the image loads or after it errors.
                    AlbumArtwork(
                        model = album.artUrl,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(120.dp)
                            .clip(RoundedCornerShape(8.dp)),
                    ) {
                        Surface(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(8.dp)
                                .size(32.dp)
                                .clip(CircleShape)
                                .clickable { onPlayAlbum(album) },
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                            shape = CircleShape,
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = stringResource(R.string.library_cd_play_album, album.name),
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(4.dp),
                            )
                        }
                    }
                    Text(
                        text = album.name,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = album.artist,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Text(
                            text = stringResource(R.string.library_album_tracks_dot, album.trackCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        VerticalScrollbar(
            state = gridState,
            // Item 0 is the header.
            sectionLabel = sectionName?.let { name -> alphabeticalSectionLabel(albums, leadingItems = 1, name = name) },
        )
    }

    // ── Context-menu bottom sheet ───────────────────────────────────────
    val musicPages = LocalMusicPages.current
    selectedAlbum?.let { album ->
        val sheetState = rememberModalBottomSheetState()
        StashModalBottomSheet(
            onDismissRequest = { selectedAlbum = null },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            // Header: album name + artist
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 8.dp),
            ) {
                Text(
                    text = album.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = album.artist,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            BottomSheetActionRow(
                icon = Icons.Default.PlayArrow,
                label = stringResource(R.string.library_album_play),
                onClick = {
                    onPlayAlbum(album)
                    selectedAlbum = null
                },
            )
            BottomSheetActionRow(
                icon = Icons.Default.PlaylistAdd,
                label = com.stash.core.ui.components.playNextLabel(com.stash.core.ui.components.LocalListenTogetherRole.current, stringResource(R.string.library_action_add_to_queue_caps)), // session: queue or suggest
                onClick = {
                    onAddAlbumToQueue(album)
                    selectedAlbum = null
                },
            )
            // The album's artist page, as a song's View Artist opens it (online, else this library's own).
            val albumArtistPage = MusicPageQuery(title = "", artist = album.artist, album = album.name)
            if (musicPages != null && MusicPageLinks.showArtist(albumArtistPage)) {
                BottomSheetActionRow(
                    icon = Icons.Default.Person,
                    label = stringResource(R.string.library_album_view_artist),
                    onClick = {
                        musicPages.viewArtist(albumArtistPage)
                        selectedAlbum = null
                    },
                )
            }
            // Save to Google Drive: only while Drive is connected; the album's downloads go.
            com.stash.core.ui.components.LocalSaveToCloud.current?.let { save ->
                BottomSheetActionRow(
                    icon = Icons.Default.CloudUpload,
                    label = com.stash.core.ui.components.SAVE_TO_CLOUD_LABEL,
                    onClick = {
                        save(com.stash.core.ui.components.CloudSaveTarget.Playlist(album.playlistId))
                        selectedAlbum = null
                    },
                )
            }
            // Saved albums left the Playlists tab, so taking one out of the library is here now.
            BottomSheetActionRow(
                icon = Icons.Default.RemoveCircleOutline,
                label = stringResource(R.string.library_album_remove),
                onClick = {
                    albumToRemove = album
                    selectedAlbum = null
                },
            )

            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    albumToRemove?.let { album ->
        AlertDialog(
            onDismissRequest = { albumToRemove = null },
            title = { Text(stringResource(R.string.library_remove_playlist_title, album.name)) },
            text = { Text(stringResource(R.string.library_album_remove_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRemoveAlbum(album)
                        albumToRemove = null
                    },
                ) { Text(stringResource(R.string.library_remove), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { albumToRemove = null }) { Text(stringResource(R.string.library_cancel)) } },
        )
    }
}

/**
 * Album artwork with a graceful fallback. Shows the image once it actually
 * loads; while a remote image is loading, and after it errors, a placeholder
 * album icon renders on the elevated surface instead of an empty grey box.
 */
@Composable
private fun AlbumArtwork(
    model: Any?,
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit = {},
) {
    Box(
        modifier = modifier.background(StashTheme.extendedColors.elevatedSurface),
        contentAlignment = Alignment.Center,
    ) {
        if (model != null) {
            val painter = rememberAsyncImagePainter(model = model)
            val state by painter.state.collectAsState()
            if (state is AsyncImagePainter.State.Success) {
                Image(
                    painter = painter,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Icon(
                    imageVector = Icons.Default.Album,
                    contentDescription = null,
                    tint = StashTheme.extendedColors.textTertiary,
                    modifier = Modifier.size(40.dp),
                )
            }
        } else {
            Icon(
                imageVector = Icons.Default.Album,
                contentDescription = null,
                tint = StashTheme.extendedColors.textTertiary,
                modifier = Modifier.size(40.dp),
            )
        }
        content()
    }
}

/**
 * What "+" › Import a playlist file offers: the playlist types (M3U, PLS, XSPF, CSV, tab-separated, text), and every file as
 * well, because phones and apps label an .m3u or a .csv differently (often just "application/octet-stream").
 */
private val PLAYLIST_FILE_TYPES = arrayOf(
    "audio/x-mpegurl",
    "audio/mpegurl",
    "application/x-mpegurl",
    "application/vnd.apple.mpegurl",
    "audio/x-scpls",
    "application/xspf+xml",
    "text/csv",
    "text/comma-separated-values",
    "text/tab-separated-values",
    "text/plain",
    "*/*",
)

// ── Artist gradient helper ───────────────────────────────────────────────────

/**
 * Pre-defined gradient pairs used for artist avatar backgrounds.
 * A deterministic pair is picked based on the hash of the artist name,
 * giving each artist a unique-ish but consistent color.
 */
private val artistGradientPalette = listOf(
    listOf(Color(0xFF6366F1), Color(0xFF8B5CF6)),  // Indigo -> Violet
    listOf(Color(0xFFEC4899), Color(0xFFF43F5E)),  // Pink -> Rose
    listOf(Color(0xFF14B8A6), Color(0xFF06B6D4)),  // Teal -> Cyan
    listOf(Color(0xFFF97316), Color(0xFFEAB308)),  // Orange -> Yellow
    listOf(Color(0xFF3B82F6), Color(0xFF6366F1)),  // Blue -> Indigo
    listOf(Color(0xFF10B981), Color(0xFF14B8A6)),  // Emerald -> Teal
    listOf(Color(0xFFE11D48), Color(0xFFDB2777)),  // Rose -> Pink
    listOf(Color(0xFF8B5CF6), Color(0xFFA855F7)),  // Violet -> Purple
)

/**
 * Returns a gradient color list for a given artist name.
 * The selection is deterministic so the same artist always gets the same gradient.
 */
private fun artistGradient(name: String): List<Color> {
    val index = name.hashCode().absoluteValue % artistGradientPalette.size
    return artistGradientPalette[index]
}

/**
 * Artist circular avatar for the Artists grid: the cached official photo
 * ([ArtistInfo.photoUrl]) when available, else the album-art proxy
 * ([ArtistInfo.artUrl]), else a gradient-initial circle. Coil draws the photo;
 * while it loads (or if it errors) the gradient initial is shown so a failed
 * fetch never leaves an empty ring.
 */
@Composable
private fun ArtistAvatar(
    name: String,
    photoUrl: String?,
    artUrl: String?,
    size: Dp,
) {
    val model = photoUrl ?: artUrl
    if (model != null) {
        val painter = rememberAsyncImagePainter(model = model)
        val state by painter.state.collectAsState()
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (state is AsyncImagePainter.State.Success) {
                Image(
                    painter = painter,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                ArtistInitialFallback(name, size)
            }
        }
    } else {
        ArtistInitialFallback(name, size)
    }
}

/** Gradient circle with the artist's first letter — the no-photo fallback. */
@Composable
private fun ArtistInitialFallback(name: String, size: Dp) {
    val gradientColors = remember(name) { artistGradient(name) }
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(Brush.linearGradient(gradientColors)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = name.firstOrNull()?.uppercaseChar()?.toString() ?: "?",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = Color.White,
        )
    }
}

// ── Genre order: sticky headers ──────────────────────────────────────────────

/** A genre section's sticky header: the name in small tracked capitals, the song count beside it. */
@Composable
private fun GenreHeader(name: String, count: Int) {
    val description = androidx.compose.ui.res.pluralStringResource(R.plurals.library_genre_header_description, count, name, count)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 6.dp)
            .semantics(mergeDescendants = true) {
                heading()
                contentDescription = description
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = name.uppercase(),
            style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 1.2.sp, fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Under "No genre yet" while some of its artists have not been looked up yet: plain text, no card. */
@Composable
private fun LookingUpGenresLine(artists: Int) {
    Text(
        text = androidx.compose.ui.res.pluralStringResource(R.plurals.library_genre_looking_up, artists, artists),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
    )
}

/** Under "No genre yet", for the artists Last.fm was asked about and has no genre for: why. */
@Composable
private fun NoGenreNote() {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 4.dp),
        color = StashTheme.extendedColors.glassBackground,
        shape = RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, StashTheme.extendedColors.glassBorder),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = stringResource(R.string.library_genre_none_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The lazy list's item numbering under the Genre sort: item 0 is the screen's header, then per
 * section its sticky header, the "No genre yet" note (that section only) and its songs. Built once
 * per grouping, so the scrollbar bubble and the Now playing jump can answer per index while a
 * finger drags.
 */
internal class GenreListLayout private constructor(
    private val labels: List<String>,
    private val itemOfTrack: Map<Long, Int>,
) {
    /** The lazy item count, the screen's header included. */
    val itemCount: Int get() = labels.size

    /** The genre the item at [index] is under (the screen's header borrows the first section's). */
    fun labelAt(index: Int): String? = labels.getOrNull(index)

    /** The lazy item index of the song [trackId], or -1. */
    fun itemIndexOfTrack(trackId: Long?): Int = trackId?.let { itemOfTrack[it] } ?: -1

    companion object {
        fun of(sections: List<GenreSection>, noGenreLabel: String): GenreListLayout {
            val labels = ArrayList<String>()
            val itemOfTrack = HashMap<Long, Int>()
            labels += sections.first().name ?: noGenreLabel // item 0, the screen's header
            for (section in sections) {
                val label = section.name ?: noGenreLabel
                labels += label // the sticky header
                repeat(section.noteCount) { labels += label } // the notes under the no-genre header
                for (track in section.tracks) {
                    itemOfTrack[track.id] = labels.size
                    labels += label
                }
            }
            return GenreListLayout(labels, itemOfTrack)
        }
    }
}

// ── A–Z scrollbar bubble ─────────────────────────────────────────────────────

/**
 * The scrollbar bubble's letter for each lazy item of a Library list that shows [items] after
 * [leadingItems] header items (the recently-downloaded rail, the Liked sift row). The letter is
 * read from the item's [name], the very string the list was sorted by under [alphabeticalOrder],
 * so the bubble's letters always run in the list's own order. A header borrows the first item's
 * letter; an item past the end (the "with 1 track" toggle under a grid) has none.
 */
private fun <T> alphabeticalSectionLabel(
    items: List<T>,
    leadingItems: Int,
    name: (T) -> String,
): (Int) -> String? = { index ->
    items.getOrNull((index - leadingItems).coerceAtLeast(0))
        ?.let { fastScrollSectionLetter(name(it)) }
}

// ── Empty state placeholder ──────────────────────────────────────────────────

@Composable
private fun EmptyTabMessage(message: String, onClear: (() -> Unit)? = null) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            // A two-line message (Albums' how-to) wraps clear of the screen edges, centred.
            modifier = Modifier.padding(horizontal = 32.dp),
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyLarge,
                color = StashTheme.extendedColors.textTertiary,
                textAlign = TextAlign.Center,
            )
            // Emptied by the user's own search/filter (see noMatchMessage): one tap undoes it.
            if (onClear != null) {
                TextButton(onClick = onClear) { Text(stringResource(R.string.library_show_everything)) }
            }
        }
    }
}

/**
 * The Songs tab with nothing downloaded at all (a first run, or every download removed). The
 * library is downloads-only, so a bare "Sync your library" line left a new listener guessing; this
 * names the three real ways music arrives and makes each one a button:
 *
 * - Sync: with a service connected, the Sync tab (Sync now, and what each playlist keeps); with
 *   none, Settings › Accounts to connect Spotify or YouTube Music first. Leading with Sync when
 *   nothing is connected would land on a Sync now that has nothing to fetch.
 * - Search: find any song, stream it, download it.
 * - Import: audio files already on this phone (the same picker as the header's + button).
 *
 * Scrolls when it doesn't fit (a small phone at a large font size) and pads its end clear of the
 * glass mini player and tab bar.
 */
@Composable
private fun LibraryEmptyState(
    anyServiceConnected: Boolean,
    onOpenSync: () -> Unit,
    onOpenAccounts: () -> Unit,
    onOpenSearch: () -> Unit,
    onImport: () -> Unit,
) {
    val prompt = emptyLibraryPrompt(anyServiceConnected)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 32.dp, end = 32.dp, top = 48.dp, bottom = bottomChromePadding(24.dp)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = Icons.Default.LibraryMusic,
            contentDescription = null,
            modifier = Modifier.size(72.dp),
            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f),
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.library_empty_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(prompt.body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(onClick = if (prompt.connectFirst) onOpenAccounts else onOpenSync) {
            Icon(
                imageVector = if (prompt.connectFirst) Icons.Default.Link else Icons.Default.Sync,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(prompt.primaryLabel))
        }
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(onClick = onOpenSearch) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.library_empty_search))
        }
        Spacer(modifier = Modifier.height(4.dp))
        TextButton(onClick = onImport) {
            Text(stringResource(R.string.library_empty_import))
        }
    }
}

/** [EmptyTabMessage] for a tab: [noMatch] (with a Clear action) when set, else [fallback]. */
@Composable
private fun EmptyTabMessage(noMatch: String?, fallback: String, onClear: () -> Unit) {
    if (noMatch != null) EmptyTabMessage(noMatch, onClear) else EmptyTabMessage(fallback)
}

/** A playlist Stash Bot made, in the Playlists grid: its record half out of its sleeve, as on Home and on its own page, and the bot's mark by its count. */
@Composable
private fun MadePlaylistCard(playlist: Playlist, onClick: () -> Unit, onLongClick: () -> Unit) = RecordCard(playlist, bot = true, onClick, onLongClick) {
    MadePlaylistCover(playlist.artTileUrls, Modifier.fillMaxSize(), record = 82.dp, lift = 20.dp)
}

/** A mix made in New mix, in the Playlists grid: its record, bent the way it feels. */
@Composable
private fun MixRecordCard(playlist: Playlist, feels: List<String>, onClick: () -> Unit, onLongClick: () -> Unit) = RecordCard(playlist, bot = false, onClick, onLongClick) {
    BlurredCoverBackdrop(playlist.artUrl, Modifier.fillMaxSize())
    // Bigger than the card, so it runs off the top and the name stands under it.
    MixPicture(playlist.artTileUrls, feels, size = 150.dp, modifier = Modifier.align(Alignment.Center).offset(y = (-26).dp))
}

/** A playlist shown as a record, with its name over the dark at the bottom. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecordCard(playlist: Playlist, bot: Boolean, onClick: () -> Unit, onLongClick: () -> Unit, picture: @Composable BoxScope.() -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(140.dp)
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        picture()
        // Dark enough under the name for bright grooves.
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.4f to Color.Transparent, 0.72f to Color.Black.copy(alpha = 0.7f), 1f to Color.Black.copy(alpha = 0.88f))))
        Column(modifier = Modifier.align(Alignment.BottomStart).padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text = playlist.name, style = MaterialTheme.typography.bodyMedium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                if (bot) Icon(imageVector = StashBot.Glyph, contentDescription = stringResource(R.string.library_cd_stash_bot), tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(16.dp))
                Text(text = pluralStringResource(R.plurals.library_tracks_count, playlist.trackCount, playlist.trackCount), style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.8f))
            }
        }
        if (playlist.pinned) {
            Icon(imageVector = Icons.Default.PushPin, contentDescription = stringResource(R.string.library_cd_pinned), tint = Color.White, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).size(16.dp))
        }
    }
}
