package com.stash.feature.nowplaying.radio

import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.tvFocusRing
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.stash.core.data.radio.RadioEngineId
import com.stash.core.data.radio.v2.RadioDepth
import com.stash.core.media.radio.RadioPick
import com.stash.core.model.RadioStartResult
import com.stash.core.ui.components.SheetNavigationBarUnscrimmed
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.R
import com.stash.core.media.R as MediaR
import com.stash.core.ui.components.tvFocusRingOf
import java.util.Locale

/**
 * Shows the Start a radio sheet whenever a radio button asked for it ([com.stash.core.media.radio.RadioSheet]).
 * Placed once, in the app's scaffold: the sheet is a window of its own, so it sits over Now Playing too.
 */
@Composable
fun StartRadioHost(viewModel: StartRadioViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    if (!state.open) return
    StartRadioSheet(
        state = state,
        onToggle = viewModel::toggle,
        onAdding = viewModel::setAdding,
        onTab = viewModel::setTab,
        onDepth = viewModel::setDepth,
        onEngine = viewModel::setEngine,
        onQuery = viewModel::setQuery,
        onStart = viewModel::start,
        onDismiss = viewModel::dismiss,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun StartRadioSheet(
    state: StartRadioState,
    onToggle: (RadioPick) -> Unit,
    onAdding: (Boolean) -> Unit,
    onTab: (RadioPickerTab) -> Unit,
    onDepth: (RadioDepth) -> Unit,
    onEngine: (RadioEngineId) -> Unit,
    onQuery: (String) -> Unit,
    onStart: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ground = StashTheme.extendedColors.elevatedSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ground,
        properties = sheetBarsFollow(ground),
    ) {
        SheetNavigationBarUnscrimmed()
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            // Everything above the button scrolls; the button stays on screen whatever is open above it.
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp),
            ) {
                Row(verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.radio_sheet_title),
                            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(stringResource(R.string.radio_sheet_subtitle), style = MaterialTheme.typography.bodyMedium, color = muted)
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, stringResource(R.string.radio_sheet_close), tint = MaterialTheme.colorScheme.onSurface)
                    }
                }

                if (state.engines.size > 1) EngineRow(state, onEngine)

                SectionLabel(stringResource(R.string.radio_sheet_from), Modifier.padding(top = 18.dp, bottom = 10.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.seeds.forEachIndexed { i, pick ->
                        SeedChip(pick, onRemove = if (i == 0) null else ({ onToggle(pick) }))
                    }
                    AddChip(adding = state.adding, onClick = { onAdding(!state.adding) })
                }

                if (state.adding) {
                    Picker(state, onTab, onQuery, onToggle, Modifier.padding(top = 14.dp))
                }

                if (state.canPreview) {
                    SectionLabel(stringResource(R.string.radio_sheet_how_far), Modifier.padding(top = 20.dp, bottom = 10.dp))
                    DepthTiles(state, onDepth)
                    FirstUp(state.preview)
                }
                Spacer(Modifier.height(12.dp))
            }

            val problem = when {
                state.emptyPlaylist && state.seeds.size == 1 -> stringResource(R.string.radio_sheet_empty_playlist)
                else -> when (state.problem) {
                    RadioStartResult.PlayerNotReady -> stringResource(com.stash.core.media.R.string.radio_failed_player_not_ready)
                    RadioStartResult.NoStation -> stringResource(com.stash.core.media.R.string.radio_failed_no_station)
                    RadioStartResult.DownloadMode -> stringResource(com.stash.core.media.R.string.radio_failed_download_mode)
                    else -> null
                }
            }
            if (problem != null) {
                Text(
                    problem,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 8.dp),
                )
            }
            // While the keyboard is up (typing in the picker's search) the results get the room: the button comes back with it away.
            if (!WindowInsets.isImeVisible) StartButton(
                text = if (state.seeds.size > 1) stringResource(R.string.radio_sheet_start_from, state.seeds.size)
                else stringResource(R.string.radio_sheet_start),
                busy = state.starting,
                onClick = onStart,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 16.dp),
            )
        }
    }
}

@Composable
private fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(Locale.getDefault()),
        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.semantics { heading() },
    )
}

@Composable
private fun Cover(url: String?, shape: Shape, modifier: Modifier = Modifier) {
    Box(modifier.clip(shape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))) {
        if (url != null) {
            AsyncImage(model = url, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        }
    }
}

private fun coverShape(pick: RadioPick, corner: Dp): Shape = if (pick is RadioPick.Artist) CircleShape else RoundedCornerShape(corner)

/** One thing the station starts from. The first has no remove: it is what the sheet was opened on. */
@Composable
private fun SeedChip(pick: RadioPick, onRemove: (() -> Unit)?) {
    val line = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
    Row(
        Modifier
            .height(44.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
            .border(1.dp, line, CircleShape)
            .padding(start = 6.dp, end = if (onRemove == null) 14.dp else 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(pick.artUrl, CircleShape, Modifier.size(32.dp))
        Text(
            pick.label,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 10.dp).widthIn(max = 170.dp),
        )
        if (onRemove != null) {
            IconButton(onClick = onRemove, modifier = Modifier.size(40.dp)) {
                Icon(
                    Icons.Default.Close,
                    stringResource(R.string.radio_sheet_remove, pick.label),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun AddChip(adding: Boolean, onClick: () -> Unit) {
    val line = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.32f)
    Row(
        Modifier
            .height(44.dp)
            .clip(CircleShape)
            .drawBehind {
                val stroke = 1.dp.toPx()
                drawRoundRect(
                    color = line,
                    topLeft = androidx.compose.ui.geometry.Offset(stroke / 2, stroke / 2),
                    size = androidx.compose.ui.geometry.Size(size.width - stroke, size.height - stroke),
                    cornerRadius = CornerRadius(size.height / 2),
                    style = Stroke(width = stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))),
                )
            }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (adding) Icons.Default.Check else Icons.Default.Add, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(18.dp))
        Text(
            stringResource(if (adding) R.string.radio_sheet_done_adding else R.string.radio_sheet_add),
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

/** Recent / Playlists / Artists, as covers to tick. Three across, like the mockup. */
@Composable
private fun Picker(
    state: StartRadioState,
    onTab: (RadioPickerTab) -> Unit,
    onQuery: (String) -> Unit,
    onToggle: (RadioPick) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        SearchField(state.query, onQuery)
        if (state.query.isNotBlank()) {
            SearchResults(state, onToggle)
            // Offline, the library tabs below keep working.
            if (state.search != RadioSearchState.Offline) return@Column
        }
        Row(Modifier.selectableGroup().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TabPill(stringResource(R.string.radio_sheet_tab_recent), state.tab == RadioPickerTab.RECENT) { onTab(RadioPickerTab.RECENT) }
            TabPill(stringResource(R.string.radio_sheet_tab_playlists), state.tab == RadioPickerTab.PLAYLISTS) { onTab(RadioPickerTab.PLAYLISTS) }
            TabPill(stringResource(R.string.radio_sheet_tab_artists), state.tab == RadioPickerTab.ARTISTS) { onTab(RadioPickerTab.ARTISTS) }
        }
        val items: List<RadioPick> = when (state.tab) {
            RadioPickerTab.RECENT -> state.recent
            RadioPickerTab.PLAYLISTS -> state.playlists
            RadioPickerTab.ARTISTS -> state.artists
        }
        val picked = remember(state.seeds) { state.seeds.map { it.key }.toSet() }
        if (items.isEmpty()) {
            Text(
                stringResource(
                    when (state.tab) {
                        RadioPickerTab.RECENT -> R.string.radio_sheet_nothing_recent
                        RadioPickerTab.PLAYLISTS -> R.string.radio_sheet_no_playlists
                        RadioPickerTab.ARTISTS -> R.string.radio_sheet_no_artists
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 20.dp),
            )
        }
        PickGrid(items, picked, state.full, onToggle)
        FullNote(state)
    }
}

/** Rows of three, not a lazy grid: the sheet scrolls as one, and these lists are short (30 songs, 60 artists). */
@Composable
private fun PickGrid(items: List<RadioPick>, picked: Set<String>, full: Boolean, onToggle: (RadioPick) -> Unit) {
    items.chunked(3).forEach { row ->
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            row.forEach { pick ->
                val isIn = pick.key in picked
                PickerItem(
                    pick = pick,
                    picked = isIn,
                    // Full: what is in can still come out; nothing more goes in.
                    enabled = isIn || !full,
                    onToggle = { onToggle(pick) },
                    modifier = Modifier.weight(1f),
                )
            }
            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun FullNote(state: StartRadioState) {
    if (!state.full) return
    Text(
        stringResource(R.string.radio_sheet_full, StartRadioViewModel.MAX_SEEDS),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 10.dp),
    )
}

/** The picker's online search: songs and artists from the same service the Search tab uses. */
@Composable
private fun SearchField(query: String, onQuery: (String) -> Unit) {
    val on = MaterialTheme.colorScheme.onSurface
    val keyboard = LocalSoftwareKeyboardController.current
    val source = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .height(48.dp)
            .tvFocusRingOf(source, CircleShape)
            .clip(CircleShape)
            .background(on.copy(alpha = 0.06f))
            .border(1.dp, on.copy(alpha = 0.14f), CircleShape)
            .padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Box(Modifier.weight(1f).padding(horizontal = 10.dp), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text(
                    stringResource(R.string.radio_sheet_search_hint),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQuery,
                interactionSource = source,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = on),
                cursorBrush = SolidColor(on),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty()) {
            IconButton(onClick = { onQuery("") }, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Default.Close, stringResource(R.string.radio_sheet_search_clear), tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun SearchResults(state: StartRadioState, onToggle: (RadioPick) -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val picked = remember(state.seeds) { state.seeds.map { it.key }.toSet() }
    when (val search = state.search) {
        RadioSearchState.Idle -> Unit
        RadioSearchState.Searching -> Row(Modifier.padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), color = muted, strokeWidth = 2.dp)
            Text(stringResource(R.string.radio_sheet_finding), style = MaterialTheme.typography.bodyMedium, color = muted, modifier = Modifier.padding(start = 10.dp))
        }
        RadioSearchState.Offline -> Text(stringResource(R.string.radio_sheet_search_offline), style = MaterialTheme.typography.bodyMedium, color = muted, modifier = Modifier.padding(vertical = 16.dp))
        RadioSearchState.Failed -> Text(stringResource(R.string.radio_sheet_search_failed), style = MaterialTheme.typography.bodyMedium, color = muted, modifier = Modifier.padding(vertical = 16.dp))
        is RadioSearchState.Results -> {
            if (search.isEmpty) {
                Text(stringResource(R.string.radio_sheet_search_none), style = MaterialTheme.typography.bodyMedium, color = muted, modifier = Modifier.padding(vertical = 16.dp))
            }
            if (search.songs.isNotEmpty()) {
                SectionLabel(stringResource(R.string.radio_sheet_search_songs), Modifier.padding(top = 16.dp))
                PickGrid(search.songs, picked, state.full, onToggle)
            }
            if (search.artists.isNotEmpty()) {
                SectionLabel(stringResource(R.string.radio_sheet_search_artists), Modifier.padding(top = 20.dp))
                PickGrid(search.artists, picked, state.full, onToggle)
            }
            FullNote(state)
        }
    }
}

/**
 * The three radio engines, picked right here: the same saved choice as Settings > Playback, with the same names and
 * rules. One that can't serve now (YouTube Music with no linked account) is dimmed, with Settings' reason under the row.
 */
@Composable
private fun EngineRow(state: StartRadioState, onEngine: (RadioEngineId) -> Unit) {
    Column(Modifier.padding(top = 14.dp)) {
        SectionLabel(stringResource(R.string.radio_sheet_engine), Modifier.padding(bottom = 10.dp))
        FlowRow(
            Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            state.engines.forEach { choice ->
                TabPill(
                    stringResource(choice.id.labelRes()),
                    selected = choice.id == state.engine,
                    enabled = choice.available,
                    role = Role.RadioButton,
                    horizontalPadding = 14.dp,
                ) { onEngine(choice.id) }
            }
        }
        if (state.engines.any { !it.available }) {
            Text(
                stringResource(R.string.radio_engine_connect_first),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

private fun RadioEngineId.labelRes(): Int = when (this) {
    RadioEngineId.STASH -> R.string.radio_engine_stash
    RadioEngineId.CLASSIC -> R.string.radio_engine_classic
    RadioEngineId.YOUTUBE_MUSIC -> R.string.radio_engine_youtube_music
}

@Composable
private fun TabPill(
    text: String,
    selected: Boolean,
    enabled: Boolean = true,
    role: Role = Role.Tab,
    horizontalPadding: Dp = 16.dp,
    onClick: () -> Unit,
) {
    val on = MaterialTheme.colorScheme.onSurface
    Box(
        Modifier
            .height(40.dp)
            .tvFocusRing(CircleShape, if (selected) StashTheme.extendedColors.elevatedSurface else null)
            .clip(CircleShape)
            .then(if (selected) Modifier.background(on) else Modifier.border(1.dp, on.copy(alpha = 0.2f), CircleShape))
            .selectable(selected = selected, enabled = enabled, role = role, onClick = onClick)
            .graphicsLayer { alpha = if (enabled) 1f else 0.4f }
            .padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = if (selected) StashTheme.extendedColors.elevatedSurface else on,
        )
    }
}

@Composable
private fun PickerItem(pick: RadioPick, picked: Boolean, enabled: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val on = MaterialTheme.colorScheme.onSurface
    val shape = coverShape(pick, 10.dp)
    Column(
        modifier
            .tvFocusRingAround(corner = 10.dp)
            .clip(RoundedCornerShape(10.dp))
            .toggleable(value = picked, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggle() })
            .graphicsLayer { alpha = if (enabled) 1f else 0.4f },
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
            Cover(
                pick.artUrl,
                shape,
                Modifier.matchParentSize().then(if (picked) Modifier.border(2.dp, on, shape) else Modifier),
            )
            if (picked) {
                Box(
                    Modifier.align(Alignment.TopEnd).padding(6.dp).size(22.dp).background(on, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Check, null, tint = StashTheme.extendedColors.elevatedSurface, modifier = Modifier.size(14.dp))
                }
            }
        }
        Text(
            pick.label,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = on,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
        (pick as? RadioPick.Song)?.let {
            Text(it.artist, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * Close / Mixed / Far out. Each tile fans three covers out, wider the further the station reaches: the picture says
 * what the words do.
 */
@Composable
private fun DepthTiles(state: StartRadioState, onDepth: (RadioDepth) -> Unit) {
    // Covers to draw with: what the station starts from, then what it found, then what was played lately.
    val covers = remember(state.seeds, state.preview, state.recent) {
        (state.seeds.map { it.artUrl } +
            ((state.preview as? RadioPreviewState.Ready)?.songs?.map { it.artUrl }.orEmpty()) +
            state.recent.map { it.artUrl }).filterNotNull().distinct()
    }
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DepthTile(RadioDepth.CLOSE, MediaR.string.radio_depth_close, MediaR.string.radio_depth_close_note, covers, 0, state.depth, onDepth, Modifier.weight(1f))
        DepthTile(RadioDepth.MIXED, MediaR.string.radio_depth_mixed, MediaR.string.radio_depth_mixed_note, covers, 1, state.depth, onDepth, Modifier.weight(1f))
        DepthTile(RadioDepth.FAR, MediaR.string.radio_depth_far, MediaR.string.radio_depth_far_note, covers, 2, state.depth, onDepth, Modifier.weight(1f))
    }
}

@Composable
private fun DepthTile(
    depth: RadioDepth,
    title: Int,
    note: Int,
    covers: List<String>,
    index: Int,
    selected: RadioDepth,
    onDepth: (RadioDepth) -> Unit,
    modifier: Modifier = Modifier,
) {
    val on = MaterialTheme.colorScheme.onSurface
    val isOn = depth == selected
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier
            .tvFocusRing(shape)
            .clip(shape)
            .background(on.copy(alpha = if (isOn) 0.08f else 0.04f))
            .border(if (isOn) 2.dp else 1.dp, if (isOn) on else on.copy(alpha = 0.12f), shape)
            .selectable(selected = isOn, role = Role.RadioButton, onClick = { onDepth(depth) })
            .padding(horizontal = 6.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CoverFan(
            // Each tile starts three covers on, so the three don't show the same picture.
            covers = if (covers.isEmpty()) emptyList() else List(3) { covers[(index * 3 + it) % covers.size] },
            spread = index,
        )
        Text(
            stringResource(title),
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
            color = on,
            modifier = Modifier.padding(top = 10.dp),
        )
        Text(
            stringResource(note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            minLines = 2,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/** Three covers, the middle one on top. [spread] 0 holds them close together, 2 throws them wide. */
@Composable
private fun CoverFan(covers: List<String>, spread: Int) {
    val step = (10 + spread * 7).dp
    val turn = 5f + spread * 6f
    val shape = RoundedCornerShape(8.dp)
    Box(Modifier.height(54.dp).width(96.dp), contentAlignment = Alignment.Center) {
        for (i in 0 until 3) {
            val side = i - 1 // -1 left, 0 middle, 1 right
            Cover(
                covers.getOrNull(i),
                shape,
                Modifier
                    .size(46.dp)
                    .offset(x = step * side)
                    .zIndex(if (side == 0) 1f else 0f)
                    .graphicsLayer { rotationZ = turn * side },
            )
        }
    }
}

@Composable
private fun FirstUp(preview: RadioPreviewState) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    when (preview) {
        RadioPreviewState.Hidden, RadioPreviewState.Unknown -> Unit
        RadioPreviewState.Loading -> Row(Modifier.padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), color = muted, strokeWidth = 2.dp)
            Text(stringResource(R.string.radio_sheet_finding), style = MaterialTheme.typography.bodyMedium, color = muted, modifier = Modifier.padding(start = 10.dp))
        }
        is RadioPreviewState.Ready -> Column {
            if (preview.leans.isNotEmpty()) {
                Text(
                    stringResource(R.string.radio_sheet_leans, names(preview.leans)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = muted,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
            SectionLabel(stringResource(R.string.radio_sheet_first_up), Modifier.padding(top = 20.dp, bottom = 4.dp))
            preview.songs.forEach { song ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Cover(song.artUrl, RoundedCornerShape(6.dp), Modifier.size(44.dp))
                    Column(Modifier.padding(start = 12.dp).weight(1f)) {
                        Text(
                            song.title,
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (song.isNew) NewBadge(Modifier.padding(end = 6.dp))
                            Text(
                                if (song.near.isEmpty()) song.artist
                                else stringResource(R.string.radio_sheet_near, song.artist, near(song.near)),
                                style = MaterialTheme.typography.bodySmall,
                                color = muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NewBadge(modifier: Modifier = Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    Text(
        stringResource(R.string.radio_sheet_new),
        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp),
        color = accent,
        modifier = modifier.clip(RoundedCornerShape(4.dp)).background(accent.copy(alpha = 0.18f)).padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** "A", "A and B", "A, B and C". */
@Composable
private fun names(all: List<String>): String = when (all.size) {
    0 -> ""
    1 -> all[0]
    else -> stringResource(R.string.radio_sheet_names_and, all.dropLast(1).joinToString(", "), all.last())
}

/** The seeds a song is near: one or two by name, more as "A and 2 more". */
@Composable
private fun near(seeds: List<String>): String = when {
    seeds.size <= 2 -> names(seeds)
    else -> pluralStringResource(R.plurals.radio_sheet_near_more, seeds.size - 1, seeds[0], seeds.size - 1)
}

/** The sheet's one button: the light pill of the mockup, always on screen. */
@Composable
private fun StartButton(text: String, busy: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val on = MaterialTheme.colorScheme.onSurface
    val ink = StashTheme.extendedColors.elevatedSurface
    Box(
        modifier
            .fillMaxWidth()
            .height(56.dp)
            .tvFocusRing(CircleShape)
            .clip(CircleShape)
            .background(on)
            .clickable(enabled = !busy, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(22.dp), color = ink, strokeWidth = 2.5.dp)
        } else {
            Text(text, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = ink)
        }
    }
}
