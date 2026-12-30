package com.stash.feature.nowplaying.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.lazy.LazyListScope
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.isTv
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingOf
import com.stash.core.ui.components.tvInnerButtons
import com.stash.core.ui.theme.StashTheme
import com.stash.core.ui.util.formatDuration
import com.stash.feature.nowplaying.BetterMatchViewModel
import com.stash.feature.nowplaying.PICKING_ORIGINAL
import com.stash.feature.nowplaying.R
import com.stash.feature.nowplaying.VersionRow
import com.stash.feature.nowplaying.isSameLength
import com.stash.feature.nowplaying.versionRows
import java.util.Locale

/**
 * ⋮ › Find a better match (mockup 1A): the song's length, the version playing now, the other versions YouTube has
 * (each with its kind, channel, length and how far that is from the song's, the nearest marked Closest), a preview
 * on each, a search box for what isn't listed, and a footnote. Tapping a version plays it in the song's place from
 * where the song is ([BetterMatchViewModel.pick]); the screen closes the sheet once it plays and offers Undo. While a
 * version picked here plays, "Back to the original" at the top puts back what the song had before the first pick
 * ([BetterMatchViewModel.restoreOriginal]).
 *
 * Leaving the composition (dismissed, the song changed) stops a preview and plays the song on if a preview paused it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BetterMatchSheet(
    viewModel: BetterMatchViewModel,
    accent: Color,
    onDismiss: () -> Unit,
) {
    val song by viewModel.song.collectAsStateWithLifecycle()
    val search by viewModel.search.collectAsStateWithLifecycle()
    val previewing by viewModel.previewing.collectAsStateWithLifecycle()
    val previewLoading by viewModel.previewLoadingId.collectAsStateWithLifecycle()
    val picking by viewModel.picking.collectAsStateWithLifecycle()
    val canRestoreOriginal by viewModel.canRestoreOriginal.collectAsStateWithLifecycle()
    val trackId = song?.track?.id
    LaunchedEffect(trackId) { song?.track?.let(viewModel::open) }
    DisposableEffect(viewModel) { onDispose { viewModel.close() } }

    val songMs = song?.songMs ?: 0L
    val playingMs = song?.playingMs ?: 0L
    val rows = remember(search?.results, songMs, song?.playingVideoId, playingMs) {
        versionRows(search?.results.orEmpty(), songMs, song?.playingVideoId, playingMs)
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val surface = StashTheme.extendedColors.elevatedSurface
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = surface,
        // Its bars follow the sheet, not Material's grey content colour: no white strip in dark.
        properties = com.stash.core.ui.components.sheetBarsFollow(surface),
    ) {
        // On a TV the first arrow goes to a version: on the search field, the keyboard would come up over them. The field is
        // over them there, clear of the keyboard, and up goes to it; it's the first stop when nothing was found.
        val tv = isTv()
        var listFocused by remember { mutableStateOf(false) }
        // The versions come a moment after the sheet, which then had nothing to highlight: the first one gets it, and again
        // when what had it is gone (a version picked, a new search).
        val firstVersion = remember { FocusRequester() }
        val firstId = rows.others.firstOrNull()?.match?.candidate?.videoId
        if (tv) {
            LaunchedEffect(firstId, listFocused, picking) {
                if (firstId == null || listFocused || picking != null) return@LaunchedEffect
                withFrameNanos { }
                runCatching { firstVersion.requestFocus() }
            }
        }
        val nothingFound = rows.others.isEmpty() && search?.let { !it.searchingMusic && !it.searchingYouTube } == true
        val searchItem: LazyListScope.() -> Unit = {
            item(key = "search") {
                SearchField(
                    resetKey = trackId,
                    onSearch = viewModel::searchFor,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp)
                        .then(if (tv && !listFocused && !nothingFound) Modifier.focusProperties { canFocus = false } else Modifier),
                )
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().imePadding()
                .then(if (tv) Modifier.onFocusChanged { listFocused = it.hasFocus } else Modifier),
        ) {
            item(key = "head") {
                Column(modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 4.dp)) {
                    Text(
                        text = stringResource(R.string.better_match_title),
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = if (songMs > 0) {
                            stringResource(R.string.better_match_header, formatDuration(songMs))
                        } else {
                            stringResource(R.string.better_match_header_no_length)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }

            if (tv) searchItem()

            // A version picked here plays: the way back to what the song had, however many picks ago.
            if (canRestoreOriginal) {
                item(key = "original") {
                    BackToOriginalRow(
                        accent = accent,
                        busy = picking == PICKING_ORIGINAL,
                        onClick = if (picking == null) viewModel::restoreOriginal else null,
                    )
                }
            }

            item(key = "cap-now") { Caption(stringResource(R.string.better_match_playing_now)) }
            item(key = "now") {
                val found = rows.playing
                val s = song
                when {
                    found != null -> VersionItem(
                        row = found,
                        current = true,
                        accent = accent,
                        previewState = PreviewButtonState.HIDDEN,
                        onPick = null,
                        onPreview = {},
                    )
                    s != null -> VersionLine(
                        title = s.track.title,
                        channel = s.track.artist,
                        thumbnailUrl = s.track.albumArtUrl,
                        isSong = null,
                        lengthMs = s.playingMs,
                        diffSeconds = rows.playingDiffSeconds,
                        closest = false,
                        current = true,
                        accent = accent,
                        previewState = PreviewButtonState.HIDDEN,
                        onPick = null,
                        onPreview = {},
                    )
                }
            }

            item(key = "cap-other") { Caption(stringResource(R.string.better_match_other_versions)) }
            items(rows.others, key = { "v-" + it.match.candidate.videoId }) { row ->
                val id = row.match.candidate.videoId
                VersionItem(
                    row = row,
                    current = false,
                    accent = accent,
                    previewState = when {
                        picking == id -> PreviewButtonState.PICKING
                        previewLoading == id -> PreviewButtonState.LOADING
                        previewing == id -> PreviewButtonState.PLAYING
                        else -> PreviewButtonState.IDLE
                    },
                    // One pick at a time: the others wait for it.
                    onPick = if (picking == null) ({ viewModel.pick(row.match) }) else null,
                    onPreview = { if (previewing == id) viewModel.stopPreview() else viewModel.preview(id) },
                    modifier = if (tv && id == firstId) Modifier.focusRequester(firstVersion) else Modifier,
                )
            }

            item(key = "status") {
                val open = search
                when {
                    open == null || (open.searchingMusic && open.results.isEmpty()) ->
                        Status(stringResource(R.string.better_match_searching), busy = true)
                    open.searchingYouTube && !open.searchingMusic ->
                        Status(stringResource(R.string.better_match_searching_youtube), busy = true)
                    open.failed -> Status(stringResource(R.string.better_match_search_failed), busy = false)
                    !open.searchingMusic && !open.searchingYouTube && rows.others.isEmpty() ->
                        Status(stringResource(R.string.better_match_nothing), busy = false)
                }
            }

            if (!tv) searchItem()

            item(key = "foot") {
                Row(
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 36.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = null,
                        tint = StashTheme.extendedColors.textTertiary,
                        modifier = Modifier.padding(top = 1.dp).size(16.dp),
                    )
                    Text(
                        text = stringResource(R.string.better_match_footnote),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** What a version row's trailing button shows. */
private enum class PreviewButtonState { HIDDEN, IDLE, LOADING, PLAYING, PICKING }

/**
 * "Back to the original", at the sheet's top while a version picked here plays: what the song had before the first
 * pick (the Tidal FLAC, say), which the list of versions never shows. [busy] while it is being played in.
 */
@Composable
private fun BackToOriginalRow(accent: Color, busy: Boolean, onClick: (() -> Unit)?) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 12.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(accent.copy(alpha = 0.12f))
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = Icons.Default.Restore,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.better_match_back_to_original),
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.better_match_back_to_original_detail),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = accent)
        }
    }
}

@Composable
private fun Caption(text: String) {
    Text(
        text = text.uppercase(Locale.getDefault()),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 6.dp)
            .semantics { heading() },
    )
}

@Composable
private fun VersionItem(
    row: VersionRow,
    current: Boolean,
    accent: Color,
    previewState: PreviewButtonState,
    onPick: (() -> Unit)?,
    onPreview: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val candidate = row.match.candidate
    VersionLine(
        title = candidate.title,
        channel = candidate.artist,
        thumbnailUrl = candidate.thumbnailUrl,
        isSong = row.match.isSong,
        lengthMs = (candidate.durationSeconds * 1_000).toLong(),
        diffSeconds = row.diffSeconds,
        closest = row.closest,
        current = current,
        accent = accent,
        previewState = previewState,
        onPick = onPick,
        onPreview = onPreview,
        modifier = modifier,
    )
}

/**
 * One version: its art (a release's square cover, or a video's 16:9 frame), the title with Closest when it is,
 * "Song · channel · 4:50 · +1 s", and a preview button (the version playing now shows its level bars instead).
 * The whole row picks it.
 */
@Composable
private fun VersionLine(
    title: String,
    channel: String,
    thumbnailUrl: String?,
    isSong: Boolean?,
    lengthMs: Long,
    diffSeconds: Int?,
    closest: Boolean,
    current: Boolean,
    accent: Color,
    previewState: PreviewButtonState,
    onPick: (() -> Unit)?,
    onPreview: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val variant = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp)
            .then(if (current) Modifier.background(accent.copy(alpha = 0.12f)) else Modifier)
            .then(if (onPick != null) Modifier.tvInnerButtons().tvFocusRing().clickable(role = Role.Button, onClick = onPick) else Modifier)
            .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Thumbnail(url = thumbnailUrl, video = isSong == false)
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (closest) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.better_match_closest),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = accent,
                        maxLines = 1,
                        modifier = Modifier
                            .background(accent.copy(alpha = 0.16f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp),
                    )
                }
            }
            Row(modifier = Modifier.padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                val kind = when (isSong) {
                    true -> stringResource(R.string.better_match_song)
                    false -> stringResource(R.string.better_match_video)
                    null -> null
                }
                Text(
                    text = listOfNotNull(kind, channel.takeIf { it.isNotBlank() }).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = variant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (lengthMs > 0) {
                    Text(
                        text = " · ${formatDuration(lengthMs)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = variant,
                        maxLines = 1,
                    )
                }
                if (diffSeconds != null) {
                    val same = isSameLength(diffSeconds)
                    Text(
                        text = " · ",
                        style = MaterialTheme.typography.bodySmall,
                        color = StashTheme.extendedColors.textTertiary,
                        maxLines = 1,
                    )
                    Text(
                        text = when {
                            same -> stringResource(R.string.better_match_same_length)
                            diffSeconds > 0 -> stringResource(R.string.better_match_longer, diffSeconds)
                            else -> stringResource(R.string.better_match_shorter, -diffSeconds)
                        },
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = if (same) FontWeight.Medium else FontWeight.Normal),
                        color = if (same) accent else variant,
                        maxLines = 1,
                    )
                }
            }
        }
        when (previewState) {
            PreviewButtonState.HIDDEN -> if (current) {
                Icon(
                    imageVector = Icons.Default.GraphicEq,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.padding(end = 8.dp).size(24.dp),
                )
            }
            PreviewButtonState.PICKING, PreviewButtonState.LOADING -> Box(
                modifier = Modifier.size(40.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = accent)
            }
            PreviewButtonState.PLAYING -> IconButton(
                onClick = onPreview,
                modifier = Modifier
                    .size(40.dp)
                    .background(MaterialTheme.colorScheme.onSurface, CircleShape),
            ) {
                Icon(
                    imageVector = Icons.Default.Stop,
                    contentDescription = stringResource(R.string.better_match_stop_preview),
                    tint = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.size(20.dp),
                )
            }
            PreviewButtonState.IDLE -> IconButton(
                onClick = onPreview,
                modifier = Modifier
                    .tvFocusRing(CircleShape)
                    .size(40.dp)
                    .border(1.dp, StashTheme.extendedColors.glassBorderBright, CircleShape),
            ) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = stringResource(R.string.better_match_preview),
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/** A release's square cover (48dp), or a video's 16:9 frame (64 × 36dp) marked with a small play triangle. */
@Composable
private fun Thumbnail(url: String?, video: Boolean) {
    Box(modifier = Modifier.width(64.dp).height(48.dp), contentAlignment = Alignment.Center) {
        val shape = RoundedCornerShape(if (video) 4.dp else 6.dp)
        Box(
            modifier = Modifier
                .then(if (video) Modifier.width(64.dp).height(36.dp) else Modifier.size(48.dp))
                .clip(shape)
                .background(StashTheme.extendedColors.glassBackgroundHover),
            contentAlignment = Alignment.Center,
        ) {
            if (url != null) {
                AsyncImage(
                    model = url,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = Icons.Default.MusicNote,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
            if (video) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.92f),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/** A quiet line under the versions: still searching, or why there are none. */
@Composable
private fun Status(text: String, busy: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
        }
        Text(text = text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * "Not here? Search YouTube": the box under the versions. Its words are this screen's own state, so typing never
 * waits on a flow; they are searched on the keyboard's Search key, and the versions above become what they found.
 */
@Composable
private fun SearchField(resetKey: Long?, onSearch: (String) -> Unit, modifier: Modifier = Modifier) {
    var text by rememberSaveable(resetKey) { mutableStateOf("") }
    val source = remember { MutableInteractionSource() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .tvFocusRingOf(source, RoundedCornerShape(12.dp))
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, StashTheme.extendedColors.glassBorderBright, RoundedCornerShape(12.dp))
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = Icons.Default.Search,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Box(modifier = Modifier.weight(1f)) {
            if (text.isEmpty()) {
                Text(
                    text = stringResource(R.string.better_match_search_hint),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                interactionSource = source,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(
                    onSearch = {
                        // Down goes the keyboard so the versions it covered show.
                        keyboard?.hide()
                        focusManager.clearFocus()
                        if (text.isNotBlank()) onSearch(text)
                    },
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (text.isNotEmpty()) {
            IconButton(onClick = { text = "" }) {
                Icon(
                    imageVector = Icons.Default.Clear,
                    contentDescription = stringResource(R.string.better_match_clear),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
