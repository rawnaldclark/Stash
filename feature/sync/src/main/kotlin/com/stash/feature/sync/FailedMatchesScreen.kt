package com.stash.feature.sync

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.stash.core.data.db.dao.UnmatchedTrackView
import com.stash.core.media.preview.PreviewState
import com.stash.core.ui.components.buttons.Button
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.buttons.OutlinedButton
import com.stash.core.ui.components.isTv
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvInnerButtons
import com.stash.core.ui.theme.StashTheme
import com.stash.data.download.matching.ResyncCandidate
import com.stash.feature.sync.components.ApprovedDownloadsBanner
import com.stash.feature.sync.components.ManualMatchFinder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Screen displaying tracks that could not be matched on YouTube during sync.
 *
 * Users can review unmatched songs, trigger a resync to find new candidates,
 * preview and approve matches, or dismiss individual tracks so they are no
 * longer retried on future syncs. A confirmation dialog prevents accidental
 * dismissals. Tapping a song opens "find it yourself" under it (#19): a search
 * whose results preview and approve like the automatic candidates.
 *
 * @param onBack   Callback invoked when the back arrow is tapped.
 * @param focusTrackId The song to open "find it yourself" on as the screen opens, scrolled to:
 *   Now Playing's "Find a better match" (the song was just flagged). Null from the Sync tab.
 * @param viewModel Injected via Hilt; provides unmatched track data.
 */
@Composable
fun FailedMatchesScreen(
    onBack: () -> Unit,
    focusTrackId: Long? = null,
    viewModel: FailedMatchesViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val previewState by viewModel.previewState.collectAsStateWithLifecycle()
    val approvedDownloads by viewModel.approvedDownloads.collectAsStateWithLifecycle()
    val manualSearch by viewModel.manualSearch.collectAsStateWithLifecycle()
    val extendedColors = StashTheme.extendedColors
    val previewingId = (previewState as? PreviewState.Playing)?.videoId

    // Track pending dismiss confirmation dialog.
    var trackToDismiss by remember { mutableStateOf<UnmatchedTrackView?>(null) }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        viewModel.userMessages.collect { snackbarHostState.showSnackbar(it) }
    }

    // "Find it yourself" opens under its song's row, wherever that is in the
    // list; the song is scrolled up to just under the status bar (the list runs
    // under it; only the header pads for it), so its results show below it and
    // the keyboard, once the box is tapped, can't cover the box.
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val revealOffset = -(WindowInsets.statusBars.getTop(density) + with(density) { 8.dp.roundToPx() })
    fun reveal(rowKey: Any) {
        // Usually the row was just tapped (or its box was), so it is on screen. Opened from Now
        // Playing it can be far below (the flagged section sits under every unmatched song, up to
        // hundreds), so it is found by its place in the list, the keys the LazyColumn below uses.
        val visible = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == rowKey }?.index
        val index = visible
            ?: failedMatchesListKeys(state.tracks, state.flaggedTracks, approvedDownloads.active)
                .indexOf(rowKey).takeIf { it >= 0 }
            ?: return
        scope.launch {
            // A list opened a moment ago may not have laid out its items yet; a scroll asked of it
            // then does nothing. Bounded: a row that left the list meanwhile is no reason to wait.
            if (visible == null) {
                withTimeoutOrNull(LAYOUT_WAIT_MS) {
                    snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > index }
                } ?: return@launch
            }
            listState.animateScrollToItem(index, revealOffset)
        }
    }
    val openTrackId = manualSearch?.trackId
    // Again once YouTube Music answers: while a search runs the box has no rows
    // under it, so when the song is the last in the list (one flagged song, the
    // usual case) the list can't scroll it up yet and the rows land below the fold.
    val musicAnswered = manualSearch?.searchingMusic == false
    LaunchedEffect(openTrackId, musicAnswered) {
        val trackId = openTrackId ?: return@LaunchedEffect
        // The row keys used below: an unmatched row's, else the flagged row's.
        reveal(state.tracks.firstOrNull { it.trackId == trackId }?.let(::unmatchedRowKey) ?: flaggedRowKey(trackId))
    }
    // From Now Playing's "Find a better match": the song's finder opens once, searching, and the
    // effect above scrolls to it. Saved, so a rotation (or coming back) never opens it again.
    var focusHandled by rememberSaveable { mutableStateOf(false) }
    // On a TV the highlight goes along to that song: it landed on Back, which the scroll takes off the screen.
    val tv = isTv()
    val songStop = remember { FocusRequester() }
    var songHasIt by remember { mutableStateOf(false) }
    fun Modifier.songStop(trackId: Long) =
        if (tv && trackId == focusTrackId) focusRequester(songStop).onFocusChanged { songHasIt = it.isFocused } else this
    LaunchedEffect(focusTrackId) {
        if (focusTrackId != null && !focusHandled) {
            focusHandled = true
            viewModel.openFinderFor(focusTrackId)
            if (!tv) return@LaunchedEffect
            // Asked again until the song keeps it: the page can't take it while the player still closes over it, and gets its
            // own first highlight just after. Not while the list scrolls, which bringing the song into view would stop.
            withTimeoutOrNull(HIGHLIGHT_WAIT_MS) {
                var kept = 0
                while (kept < HIGHLIGHT_KEPT) {
                    delay(HIGHLIGHT_EVERY_MS)
                    if (songHasIt) {
                        kept++
                    } else if (viewModel.manualSearch.value != null && !listState.isScrollInProgress) {
                        kept = 0
                        runCatching { songStop.requestFocus() }
                    }
                }
            }
        }
    }
    // The song left the list (Approve All, or a sync matched it): its finder goes with it.
    val openRowGone = openTrackId != null && !state.isLoading &&
        state.tracks.none { it.trackId == openTrackId } &&
        state.flaggedTracks.none { it.trackId == openTrackId }
    LaunchedEffect(openRowGone) {
        if (openRowGone) viewModel.closeManualSearch()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        when {
            // -- Loading state --
            state.isLoading -> {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            // -- Empty state: all caught up --
            state.tracks.isEmpty() && state.flaggedTracks.isEmpty() -> {
                // Back button pinned to top-left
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
                        contentDescription = stringResource(R.string.sync_back),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }

                if (approvedDownloads.active) {
                    // Approve All empties the list at once while the songs are
                    // still downloading: say that, not "All caught up!".
                    ApprovedDownloadsBanner(
                        downloads = approvedDownloads,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 24.dp),
                    )
                } else {
                    // Centered empty message
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(72.dp),
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f),
                        )

                        Spacer(modifier = Modifier.height(16.dp))

                        Text(
                            text = stringResource(R.string.sync_failed_downloads_empty_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onBackground,
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        Text(
                            text = stringResource(R.string.sync_failed_matches_empty_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // -- Content: header + track list --
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = PaddingValues(bottom = 120.dp),
                ) {
                    // -- Header --
                    item(key = HEADER_KEY) {
                        FailedMatchesHeader(
                            trackCount = state.tracks.size,
                            flaggedCount = state.flaggedTracks.size,
                            isResyncing = state.isResyncing,
                            resyncProgress = state.resyncProgress,
                            resyncCandidateCount = state.resyncCandidates.size,
                            onBack = onBack,
                            onResync = { viewModel.resync() },
                            onApproveAll = { viewModel.approveAll() },
                            onDismissAll = { viewModel.dismissAll() },
                        )
                    }

                    // -- Approved matches still downloading --
                    if (approvedDownloads.active) {
                        item(key = APPROVED_DOWNLOADS_KEY) {
                            ApprovedDownloadsBanner(
                                downloads = approvedDownloads,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                            )
                        }
                    }

                    // -- Track list --
                    itemsIndexed(
                        items = state.tracks,
                        key = { _, track -> unmatchedRowKey(track) },
                    ) { index, track ->
                        val candidate = state.resyncCandidates[track.trackId]
                        val isPreviewPlaying = previewState is PreviewState.Playing &&
                            (previewState as PreviewState.Playing).videoId == candidate?.videoId
                        val isPreviewLoading = state.previewLoading == candidate?.videoId
                        val finder = manualSearch?.takeIf { it.trackId == track.trackId }

                        // An open finder shares a quiet band with its song, so its
                        // results read as that song's, not as more songs.
                        Column(
                            modifier = if (finder != null) {
                                Modifier.background(extendedColors.glassBackground)
                            } else {
                                Modifier
                            },
                        ) {
                            UnmatchedTrackRow(
                                track = track,
                                candidate = candidate,
                                resyncAttempted = state.resyncProgress.isNotEmpty(),
                                isPreviewPlaying = isPreviewPlaying,
                                isPreviewLoading = isPreviewLoading,
                                onClick = {
                                    viewModel.toggleManualSearch(track.trackId, track.artist, track.title)
                                },
                                onPreview = { videoId -> viewModel.previewRejectedMatch(videoId) },
                                onStopPreview = { viewModel.stopPreview() },
                                onApprove = {
                                    candidate?.let {
                                        viewModel.approveMatch(track.trackId, track.id, it)
                                    }
                                },
                                onDismiss = { trackToDismiss = track },
                                modifier = Modifier.songStop(track.trackId),
                            )
                            if (finder != null) {
                                ManualMatchFinder(
                                    search = finder,
                                    afterAutomatic = candidate != null,
                                    previewingId = previewingId,
                                    previewLoadingId = state.previewLoading,
                                    onSearch = viewModel::searchManually,
                                    onFieldFocused = { reveal(unmatchedRowKey(track)) },
                                    onPreview = viewModel::previewRejectedMatch,
                                    onStopPreview = viewModel::stopPreview,
                                    onPick = viewModel::pickManualMatch,
                                )
                            }
                        }

                        // Subtle divider between rows (skip after last item).
                        if (index < state.tracks.lastIndex) {
                            HorizontalDivider(
                                modifier = Modifier.padding(start = 80.dp, end = 20.dp),
                                thickness = 0.5.dp,
                                color = extendedColors.glassBorder,
                            )
                        }
                    }

                    // -- Flagged-as-wrong-match section --
                    // User-flagged (via Now Playing overflow) tracks that
                    // downloaded fine but play the wrong song. Same resync
                    // + preview infrastructure; approve SWAPS the file
                    // rather than downloading fresh.
                    if (state.flaggedTracks.isNotEmpty()) {
                        item(key = FLAGGED_HEADER_KEY) {
                            Spacer(modifier = Modifier.height(16.dp))
                            Column(modifier = Modifier.padding(horizontal = 20.dp)) {
                                Text(
                                    text = stringResource(R.string.sync_flagged_section_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onBackground,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = stringResource(R.string.sync_flagged_section_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                        }

                        itemsIndexed(
                            items = state.flaggedTracks,
                            key = { _, row -> flaggedRowKey(row.trackId) },
                        ) { index, row ->
                            val candidate = state.resyncCandidates[row.trackId]
                            val isPreviewPlaying = previewState is PreviewState.Playing &&
                                (previewState as PreviewState.Playing).videoId == candidate?.videoId
                            val isPreviewLoading = state.previewLoading == candidate?.videoId
                            val isSwapping = row.trackId in state.swappingTrackIds
                            val finder = manualSearch?.takeIf { it.trackId == row.trackId && !isSwapping }

                            Column(
                                modifier = if (finder != null) {
                                    Modifier.background(extendedColors.glassBackground)
                                } else {
                                    Modifier
                                },
                            ) {
                                FlaggedTrackListItem(
                                    row = row,
                                    candidate = candidate,
                                    isSwapping = isSwapping,
                                    resyncAttempted = state.resyncProgress.isNotEmpty(),
                                    isPreviewPlaying = isPreviewPlaying,
                                    isPreviewLoading = isPreviewLoading,
                                    onClick = {
                                        viewModel.toggleManualSearch(row.trackId, row.artist, row.title)
                                    },
                                    onPreview = { videoId -> viewModel.previewRejectedMatch(videoId) },
                                    onStopPreview = { viewModel.stopPreview() },
                                    onApprove = {
                                        candidate?.let { viewModel.approveSwap(row, it) }
                                    },
                                    onUnflag = { viewModel.unflagTrack(row.trackId) },
                                    modifier = Modifier.songStop(row.trackId),
                                )
                                if (finder != null) {
                                    ManualMatchFinder(
                                        search = finder,
                                        afterAutomatic = candidate != null,
                                        previewingId = previewingId,
                                        previewLoadingId = state.previewLoading,
                                        onSearch = viewModel::searchManually,
                                        onFieldFocused = { reveal(flaggedRowKey(row.trackId)) },
                                        onPreview = viewModel::previewRejectedMatch,
                                        onStopPreview = viewModel::stopPreview,
                                        onPick = viewModel::pickManualMatch,
                                    )
                                }
                            }

                            if (index < state.flaggedTracks.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 80.dp, end = 20.dp),
                                    thickness = 0.5.dp,
                                    color = extendedColors.glassBorder,
                                )
                            }
                        }
                    }
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        ) { data -> Snackbar(snackbarData = data) }
    }

    // -- Dismiss confirmation dialog --
    if (trackToDismiss != null) {
        val track = trackToDismiss!!
        AlertDialog(
            onDismissRequest = { trackToDismiss = null },
            title = {
                Text(
                    text = stringResource(R.string.sync_dismiss_dialog_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                // It used to send people to Search, which can't link a song to
                // this track; the right version can now be picked right here.
                Text(
                    text = stringResource(R.string.failed_matches_dismiss_body, track.artist, track.title),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.dismissTrack(track.trackId)
                        trackToDismiss = null
                    },
                ) {
                    Text(stringResource(R.string.sync_confirm))
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { trackToDismiss = null }) {
                    Text(stringResource(R.string.sync_cancel))
                }
            },
            containerColor = extendedColors.elevatedSurface,
        )
    }
}

// -- The list's item keys ----------------------------------------------------

private const val HEADER_KEY = "header"
private const val APPROVED_DOWNLOADS_KEY = "approved-downloads"
private const val FLAGGED_HEADER_KEY = "flagged_header"

/** How long a reveal by position waits for a list that hasn't laid out its items yet. */
private const val LAYOUT_WAIT_MS = 2_000L

/** On a TV: how long the highlight is asked for the song opened from the player, how often, and how many times it must still be there. */
private const val HIGHLIGHT_WAIT_MS = 8_000L
private const val HIGHLIGHT_EVERY_MS = 100L
private const val HIGHLIGHT_KEPT = 3

/** An unmatched song's row key: its download-queue entry id. */
internal fun unmatchedRowKey(track: UnmatchedTrackView): Long = track.id

/** A flagged song's row key. */
internal fun flaggedRowKey(trackId: Long): String = "flagged_$trackId"

/**
 * Every item key of the Failed Matches list, in the order the LazyColumn lays them out: the
 * header, the approved-downloads banner while it shows, the unmatched songs, then the flagged
 * section's header and songs. A reveal scrolls to a key's index here when its row is off screen
 * (opened from Now Playing). The LazyColumn takes its keys from the same helpers, so the two
 * can't name rows differently; a new item there belongs here too, in its place.
 */
internal fun failedMatchesListKeys(
    tracks: List<UnmatchedTrackView>,
    flagged: List<FlaggedTrackRow>,
    approvedBanner: Boolean,
): List<Any> = buildList {
    add(HEADER_KEY)
    if (approvedBanner) add(APPROVED_DOWNLOADS_KEY)
    tracks.forEach { add(unmatchedRowKey(it)) }
    if (flagged.isNotEmpty()) {
        add(FLAGGED_HEADER_KEY)
        flagged.forEach { add(flaggedRowKey(it.trackId)) }
    }
}

// -- Header composable -------------------------------------------------------

/**
 * Displays the back button, screen title, subtitle, track count, and a
 * resync button that triggers a fresh YouTube search for all unmatched tracks.
 */
@Composable
private fun FailedMatchesHeader(
    trackCount: Int,
    flaggedCount: Int,
    isResyncing: Boolean,
    resyncProgress: String,
    resyncCandidateCount: Int,
    onBack: () -> Unit,
    onResync: () -> Unit,
    onApproveAll: () -> Unit,
    onDismissAll: () -> Unit,
) {
    val extendedColors = StashTheme.extendedColors

    Column(modifier = Modifier.fillMaxWidth()) {
        // Back button -- statusBarsPadding ensures it sits below the system bar
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(start = 8.dp, top = 8.dp),
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(48.dp)
                    .background(
                        color = extendedColors.glassBackground,
                        shape = CircleShape,
                    ),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.sync_back),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Title, subtitle, track count, and resync button
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
        ) {
            // Dynamic title + subtitle so the screen reads accurately
            // whether the user arrived here because sync couldn't match
            // songs, because they flagged a track from Now Playing, or
            // both at once. Previously the header always said "Unmatched
            // Songs" which was wrong when the only reason to be here was
            // a flagged track.
            val totalReview = trackCount + flaggedCount
            val title = when {
                trackCount > 0 && flaggedCount > 0 -> stringResource(R.string.sync_failed_matches_title_review)
                flaggedCount > 0 -> stringResource(R.string.sync_failed_matches_title_flagged)
                else -> stringResource(R.string.sync_failed_matches_title_unmatched)
            }
            val subtitle = when {
                trackCount > 0 && flaggedCount > 0 ->
                    stringResource(R.string.sync_failed_matches_sub_review)
                flaggedCount > 0 ->
                    stringResource(R.string.sync_failed_matches_sub_flagged)
                else ->
                    stringResource(R.string.sync_failed_matches_sub_unmatched)
            }
            val countLine = when {
                trackCount > 0 && flaggedCount > 0 ->
                    stringResource(R.string.sync_failed_matches_count_both, trackCount, flaggedCount, totalReview)
                flaggedCount > 0 ->
                    pluralStringResource(R.plurals.sync_failed_matches_count_flagged, flaggedCount, flaggedCount)
                else ->
                    pluralStringResource(R.plurals.sync_tracks_count, trackCount, trackCount)
            }

            Text(
                text = title,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
            )

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = countLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // A song row opens "find it yourself" when tapped; nothing on the
            // row itself says so (a fourth button would squeeze every title).
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = stringResource(R.string.failed_matches_find_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Resync button -- triggers a fresh YouTube search for all tracks
            Button(
                onClick = onResync,
                enabled = !isResyncing,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                if (isResyncing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        // The disabled button's own content colour: onPrimary is meant for the enabled fill.
                        color = androidx.compose.material3.LocalContentColor.current,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.sync_failed_matches_searching, resyncProgress))
                } else {
                    Icon(Icons.Default.Refresh, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.sync_failed_matches_resync))
                }
            }

            // Approve All button — visible when resync found candidates
            if (resyncCandidateCount > 0 && !isResyncing) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onApproveAll,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Default.Check, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.sync_failed_matches_approve_all, resyncCandidateCount))
                }
            }

            // Dismiss All button — permanently stop retrying all tracks
            if (!isResyncing) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onDismissAll,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.error.copy(alpha = 0.5f),
                    ),
                ) {
                    Icon(Icons.Default.Close, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.sync_failed_matches_dismiss_all))
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

// -- Unmatched track row composable ------------------------------------------

/**
 * A single row for an unmatched track. Shows album art (or gradient
 * placeholder), original track info, optional resync candidate info,
 * preview/approve/dismiss buttons.
 *
 * @param track            The unmatched track data to display.
 * @param candidate        The resync candidate for this track, if one was found.
 * @param resyncAttempted  Whether a resync has been run (to show "No match found").
 * @param isPreviewPlaying Whether this track's candidate is currently playing.
 * @param isPreviewLoading Whether the preview URL is currently being extracted.
 * @param onClick          Callback invoked when the row itself is tapped: opens or
 *                         closes "find it yourself" under it.
 * @param onPreview        Callback invoked with the videoId to start preview.
 * @param onStopPreview    Callback invoked to stop the current preview.
 * @param onApprove        Callback invoked when the approve (checkmark) button is tapped.
 * @param onDismiss        Callback invoked when the dismiss (X) button is tapped.
 */
@Composable
private fun UnmatchedTrackRow(
    track: UnmatchedTrackView,
    candidate: ResyncCandidate?,
    resyncAttempted: Boolean,
    isPreviewPlaying: Boolean,
    isPreviewLoading: Boolean,
    onClick: () -> Unit,
    onPreview: (String) -> Unit,
    onStopPreview: () -> Unit,
    onApprove: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .tvInnerButtons()
            .tvFocusRing()
            .clickable(
                onClickLabel = stringResource(R.string.failed_matches_find_label),
                onClick = onClick,
            )
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Album art: show candidate thumbnail if available, otherwise gradient placeholder
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(8.dp))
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
            if (candidate?.thumbnailUrl != null) {
                AsyncImage(
                    model = candidate.thumbnailUrl,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Icon(
                    imageVector = Icons.Default.MusicNote,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.5f),
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        // Text column: original track info + candidate info
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            // Line 1: original track title and artist
            Text(
                text = "${track.title} \u2014 ${track.artist}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            // Line 2: candidate info or "No match found"
            if (candidate != null) {
                Text(
                    text = "${candidate.title} \u2014 ${candidate.artist}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else if (resyncAttempted) {
                Text(
                    text = stringResource(R.string.sync_failed_matches_no_match_found),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    maxLines = 1,
                )
            }
        }

        // Preview button -- only shown when a candidate exists
        if (candidate != null) {
            IconButton(
                onClick = if (isPreviewPlaying) onStopPreview else {
                    { onPreview(candidate.videoId) }
                },
                modifier = Modifier.size(40.dp),
            ) {
                when {
                    isPreviewLoading -> CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                    isPreviewPlaying -> Icon(
                        imageVector = Icons.Default.Stop,
                        contentDescription = stringResource(R.string.failed_matches_find_stop_preview),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    else -> Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = stringResource(R.string.sync_failed_matches_cd_preview_match),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Approve button -- only shown when a candidate exists
        if (candidate != null) {
            IconButton(
                onClick = onApprove,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = stringResource(R.string.sync_failed_matches_cd_approve_match),
                    tint = Color(0xFF4CAF50),
                )
            }
        }

        // Dismiss button -- always shown
        IconButton(
            onClick = onDismiss,
            modifier = Modifier.size(40.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = stringResource(R.string.sync_failed_matches_cd_dismiss),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Row composable for a user-flagged track (see [FlaggedTrackRow]). Mirrors
 * [UnmatchedTrackRow] but with a distinct approve/unflag surface — the track
 * already has an audio file on disk, so "approve" triggers a swap rather than
 * a fresh download, and "unflag" clears the wrong-match flag without entering
 * the permanent-dismiss lane. While an approved swap runs ([isSwapping]) the
 * row stays put and says so; it leaves the list once the swap is done. Tapping
 * the row ([onClick]) opens "find it yourself" under it, except mid-swap.
 */
@Composable
private fun FlaggedTrackListItem(
    row: FlaggedTrackRow,
    candidate: ResyncCandidate?,
    isSwapping: Boolean,
    resyncAttempted: Boolean,
    isPreviewPlaying: Boolean,
    isPreviewLoading: Boolean,
    onClick: () -> Unit,
    onPreview: (String) -> Unit,
    onStopPreview: () -> Unit,
    onApprove: () -> Unit,
    onUnflag: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .tvInnerButtons()
            .tvFocusRing()
            // A pick mid-swap would be dropped (one swap per track), so no finder then.
            .clickable(
                enabled = !isSwapping,
                onClickLabel = stringResource(R.string.failed_matches_find_label),
                onClick = onClick,
            )
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(8.dp))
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
            val art = candidate?.thumbnailUrl ?: row.albumArtUrl
            if (art != null) {
                AsyncImage(
                    model = art,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Icon(
                    imageVector = Icons.Default.MusicNote,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.5f),
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = "${row.title} \u2014 ${row.artist}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (isSwapping) {
                Text(
                    text = stringResource(R.string.sync_flagged_swapping),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
            } else if (candidate != null) {
                Text(
                    text = stringResource(R.string.sync_flagged_replacement_format, candidate.title, candidate.artist),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else if (resyncAttempted) {
                Text(
                    text = stringResource(R.string.sync_flagged_no_replacement),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    maxLines = 1,
                )
            } else {
                Text(
                    text = stringResource(R.string.sync_flagged_tap_resync_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    maxLines = 1,
                )
            }
        }

        if (isSwapping) {
            Box(modifier = Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
            }
        } else if (candidate != null) {
            IconButton(
                onClick = if (isPreviewPlaying) onStopPreview else {
                    { onPreview(candidate.videoId) }
                },
                modifier = Modifier.size(40.dp),
            ) {
                when {
                    isPreviewLoading -> CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                    isPreviewPlaying -> Icon(
                        imageVector = Icons.Default.Stop,
                        contentDescription = stringResource(R.string.failed_matches_find_stop_preview),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    else -> Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = stringResource(R.string.sync_flagged_cd_preview_replacement),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (candidate != null && !isSwapping) {
            IconButton(
                onClick = onApprove,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = stringResource(R.string.sync_flagged_cd_swap),
                    tint = Color(0xFF4CAF50),
                )
            }
        }

        // No unflag while it swaps: the swap clears the flag when it is done.
        if (!isSwapping) {
            IconButton(
                onClick = onUnflag,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.sync_flagged_cd_unflag),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
