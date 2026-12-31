package com.stash.feature.library.mixbuilder

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.stash.core.data.mix.GenreCatalog
import com.stash.core.data.mix.MixRecipeForm
import com.stash.core.data.mix.v2.Seed
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.record.GrooveMark
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.feature.library.R
import com.stash.feature.library.record.Chip
import com.stash.feature.library.record.Cta
import com.stash.feature.library.record.Ink
import com.stash.feature.library.record.Length
import com.stash.feature.library.record.Paper
import com.stash.feature.library.record.Portrait
import com.stash.feature.library.record.SearchBox
import com.stash.feature.library.record.Segments
import com.stash.feature.library.record.Sheet
import com.stash.feature.library.record.Soft
import com.stash.feature.library.record.bleed
import com.stash.feature.library.record.leaveOutLabel
import com.stash.feature.library.record.paper
import com.stash.feature.library.record.question
import com.stash.feature.library.record.small
import com.stash.feature.library.record.textScale
import kotlin.math.abs
import kotlin.math.roundToInt
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.components.tvSliderNavigation

/** The years the slider spans; both ends of it means any time. */
private const val FIRST_YEAR = 1950
private const val LAST_YEAR = 2029

/** The decade tiles: the first year of each. */
private val DECADES: List<Int> = (1960..2020 step 10).toList()

/** Genre: six from the listener's own library, the rest under "All genres". */
@Composable
internal fun GenrePane(state: MixBuilderUiState, actions: MixBuilderActions, onAll: () -> Unit) {
    val picked = state.form.genreTags
    val top = state.tiles.map { it.tag }.take(6).ifEmpty { state.families.mapNotNull { it.genres.firstOrNull() }.take(6) }
    // One picked from All genres, or typed, comes in first.
    val shown = (picked.filter { it !in top } + top).take(6)
    val word = widestWord(shown.map { genreLabel(it) }, answer())
    BoxWithConstraints {
        val half = (maxWidth - GAP) / 2
        // Two beside each other for as long as the longest word fits; the cover gives way first, then each gets a row of its own.
        val narrow = word > half - 75.dp
        val columns = if (narrow && word > half - 63.dp) 1 else 2
        val tight = narrow && columns == 2
        Grid(columns, items = shown) { tag, modifier ->
            val tile = state.tiles.firstOrNull { it.tag == tag }
            Answer(on = tag in picked, onClick = { actions.toggleGenre(tag) }, modifier = modifier.heightIn(min = 68.dp)) {
                Row(Modifier.padding(horizontal = if (tight) 8.dp else 9.dp, vertical = 8.dp).align(Alignment.CenterStart), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (tight) 9.dp else 11.dp)) {
                    Portrait(genreLabel(tag), tile?.covers?.firstOrNull(), if (tight) 38.dp else 46.dp, shape = RoundedCornerShape(9.dp))
                    Column {
                        Text(genreLabel(tag), style = answer().copy(lineHeight = 17.sp), color = Paper, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            tile?.songs?.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.mix_builder_tile_yours, it, it) } ?: stringResource(R.string.mix_builder_tile_none),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp), color = Soft, maxLines = 2,
                        )
                    }
                }
            }
        }
    }
    Row(
        Modifier.padding(top = 4.dp).tvFocusRingAround(above = 0.dp).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onAll).heightIn(min = 48.dp).padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.mix_builder_all_genres), style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp, letterSpacing = 0.sp), color = Paper)
        Icon(Icons.Filled.ChevronRight, null, tint = Paper, modifier = Modifier.size(20.dp))
    }
}

/** Feel: each with four of its grooves, the way it bends the record. */
@Composable
internal fun FeelPane(state: MixBuilderUiState, actions: MixBuilderActions) {
    val word = widestWord(state.moods.map { moodLabel(it) }, answer())
    BoxWithConstraints {
        // Three beside each other, or fewer where a feel's name wouldn't fit.
        val columns = (3 downTo 1).first { it == 1 || word <= cellWidth(maxWidth, it) - 24.dp }
        Grid(columns, items = state.moods) { key, modifier ->
            Answer(on = key in state.form.moodKeys, onClick = { actions.toggleMood(key) }, modifier = modifier.heightIn(min = 88.dp)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    GrooveMark(key, Modifier.fillMaxWidth().height(40.dp))
                    Text(moodLabel(key), style = answer(), color = Paper, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** When: any time or a decade (a second decade stretches the years), or exact years on a slider. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WhenPane(form: MixRecipeForm, actions: MixBuilderActions, onHold: (Boolean) -> Unit) {
    var exact by rememberSaveable { mutableStateOf(false) }
    val from = form.eraStartYear
    val lo = (from ?: FIRST_YEAR).coerceIn(FIRST_YEAR, LAST_YEAR)
    val hi = (form.eraEndYear ?: from ?: LAST_YEAR).coerceIn(lo, LAST_YEAR)
    val years = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 24.sp)
    val resources = LocalResources.current
    val word = widestWord(DECADES.map { decade(it, resources) }, years)
    BoxWithConstraints {
        val columns = if (word <= cellWidth(maxWidth, 4) - 18.dp) 4 else 2
        Grid(columns, items = listOf<Int?>(null) + DECADES) { start, modifier ->
            val on = if (start == null) from == null else from != null && lo <= start && hi >= start + 9
            Answer(on = on, onClick = { if (start == null) actions.setEra(null, null) else actions.tapDecade(start) }, modifier = modifier.heightIn(min = 84.dp)) {
                Text(
                    start?.let { decade(it, resources) } ?: stringResource(R.string.mix_builder_any_time), color = Paper, modifier = Modifier.align(Alignment.BottomStart).padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 6.dp),
                    style = if (start == null) answer() else years,
                )
            }
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            when {
                from == null -> stringResource(R.string.mix_builder_when_hint)
                lo == hi -> "$lo"
                else -> stringResource(R.string.mix_builder_years_range, "$lo", "$hi")
            },
            style = small(), color = Soft, modifier = Modifier.weight(1f),
        )
        Chip(stringResource(if (exact) R.string.mix_builder_done else R.string.mix_builder_exact_years), height = 36.dp) { exact = !exact }
    }
    AnimatedVisibility(exact) {
        Column {
            RangeSlider(
                value = lo.toFloat()..hi.toFloat(),
                onValueChange = { range ->
                    val a = range.start.roundToInt()
                    val b = range.endInclusive.roundToInt()
                    if (a <= FIRST_YEAR && b >= LAST_YEAR) actions.setEra(null, null) else actions.setEra(a, b)
                },
                valueRange = FIRST_YEAR.toFloat()..LAST_YEAR.toFloat(),
                // Watches the touch without taking it, so the slider still gets every move.
                modifier = Modifier.tvSliderNavigation().pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        onHold(true)
                        try {
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                            } while (event.changes.any { it.pressed })
                        } finally {
                            onHold(false)
                        }
                    }
                },
                colors = SliderDefaults.colors(thumbColor = Paper, activeTrackColor = Paper, inactiveTrackColor = paper(.2f)),
            )
            Row(Modifier.fillMaxWidth()) {
                Text("$FIRST_YEAR", style = MaterialTheme.typography.labelMedium, color = Soft)
                Spacer(Modifier.weight(1f))
                Text("$LAST_YEAR", style = MaterialTheme.typography.labelMedium, color = Soft)
            }
        }
    }
}

/** Songs: up to five of the listener's own to start from, how much of the mix is new, how long it is and who stays out. */
@Composable
internal fun SongsPane(state: MixBuilderUiState, actions: MixBuilderActions, onLeaveOut: () -> Unit) {
    val form = state.form
    if (form.classic) {
        Text(stringResource(R.string.mix_builder_classic_no_songs), style = small(), color = Soft, modifier = Modifier.padding(vertical = 12.dp))
    } else {
        // Picked by the same loose key picking compares, so a song spelled a little differently on another tab or in the results
        // still shows as picked.
        val picked = remember(form.seeds) { state.pickedKeys }
        val onToggle: (SeedSong) -> Unit = { actions.toggleSeed(it.seed) }
        SearchBox(state.seedQuery, actions::setSeedQuery, stringResource(R.string.mix_seeds_search_hint))
        val searching = state.seedQuery.isNotBlank()
        // The results take the tabs' place; clearing the box brings the tabs back.
        if (!searching) SeedTabs(state.seedTab, actions::setSeedTab) else Spacer(Modifier.height(12.dp))
        val offered = if (searching) state.seedResults else state.seedSongs[state.seedTab]
        when {
            offered == null -> Spacer(Modifier.height(152.dp))
            offered.isEmpty() -> Text(
                stringResource(if (searching) R.string.mix_seeds_search_none else R.string.mix_builder_nothing_here_yet),
                style = small(), color = Soft, modifier = Modifier.padding(vertical = 12.dp),
            )
            else -> SeedSongRow(offered, picked, state.seedsFull, onToggle)
        }
        PickedSongs(form.seeds, onRemove = actions::removeSeed)
    }
    Segments(
        labels = SHARES.map { stringResource(it.first) }, picked = SHARES.indices.minBy { abs(SHARES[it].second - form.discoveryRatio) },
        onPick = { actions.setDiscoveryRatio(SHARES[it].second) }, modifier = Modifier.padding(top = 16.dp),
    )
    var length by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Chip(pluralStringResource(R.plurals.library_songs_count, form.targetLength, form.targetLength), open = length) { length = !length }
        Chip(leaveOutLabel(form.leaveOut, LocalResources.current), Modifier.widthIn(max = 260.dp * textScale().coerceAtLeast(1f)), onClick = onLeaveOut)
    }
    AnimatedVisibility(length) { Length(form.targetLength, onFewer = actions::fewer, onMore = actions::more, modifier = Modifier.padding(top = 4.dp)) }
}

/** Most played / Recent / Liked. */
@Composable
private fun SeedTabs(open: SeedTab, onTab: (SeedTab) -> Unit) {
    Row(
        Modifier.padding(top = 4.dp).bleed(16.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        SeedTab.entries.forEach { tab ->
            val on = tab == open
            Column(
                Modifier.heightIn(min = 48.dp).tvFocusRingAround(corner = 8.dp, above = 0.dp, color = Paper).semantics { selected = on }.clickable(interactionSource = null, indication = null, role = Role.Tab) { onTab(tab) },
                verticalArrangement = Arrangement.Center,
            ) {
                Text(stringResource(tab.labelRes), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp, letterSpacing = 0.sp), color = if (on) Paper else paper(.55f))
                Box(Modifier.padding(top = 5.dp).width(24.dp).height(2.dp).background(if (on) Paper else Color.Transparent))
            }
        }
    }
}

/**
 * A row of song cards to pick from: a tab's songs or the search results. Sideways, so the page still scrolls as one column. With five
 * picked ([full]), a card not picked is dimmed and can't be picked; a picked one can still come out.
 */
@Composable
private fun SeedSongRow(songs: List<SeedSong>, picked: Set<String>, full: Boolean, onToggle: (SeedSong) -> Unit) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(horizontal = 16.dp), modifier = Modifier.bleed(16.dp)) {
        items(songs, key = { it.key }) { song ->
            val on = song.key in picked
            Column(
                Modifier.width(94.dp).tvFocusRingAround().toggleable(value = on, enabled = on || !full, role = Role.Checkbox, onValueChange = { onToggle(song) })
                    .graphicsLayer { alpha = if (on || !full) 1f else 0.4f },
            ) {
                Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(10.dp)).background(paper(.10f)).border(if (on) 3.dp else 0.dp, if (on) Paper else Color.Transparent, RoundedCornerShape(10.dp))) {
                    AsyncImage(model = song.cover, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().padding(if (on) 3.dp else 0.dp).clip(RoundedCornerShape(7.dp)))
                    if (on) Tick(Modifier.align(Alignment.TopEnd).padding(7.dp))
                }
                Text(song.title, style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, lineHeight = 17.sp, letterSpacing = 0.sp), color = Paper, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                Text(song.artist, style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp), color = Soft, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** The white circle with a tick that marks a picked cover. */
@Composable
private fun Tick(modifier: Modifier = Modifier) {
    Box(modifier.size(26.dp).clip(CircleShape).background(Paper), contentAlignment = Alignment.Center) {
        Icon(Icons.Filled.Check, null, tint = Ink, modifier = Modifier.size(17.dp))
    }
}

/**
 * The picks so far, as chips with a remove each, and how many of the five are used: every pick stays in sight and can come out, also
 * one from another tab, a search, or the mix being edited. Nothing until the first pick.
 */
@Composable
private fun PickedSongs(seeds: List<Seed>, onRemove: (Seed) -> Unit) {
    if (seeds.isEmpty()) return
    Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp)) {
        Text(stringResource(R.string.mix_seeds_picked), style = small(), color = Soft, modifier = Modifier.weight(1f))
        Text(stringResource(R.string.mix_seeds_picked_count, seeds.size, MixRecipeForm.MAX_SEEDS), style = small().copy(fontWeight = FontWeight.SemiBold), color = Paper)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.bleed(16.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        seeds.forEach { seed ->
            Row(Modifier.clip(RoundedCornerShape(24.dp)).background(paper(0.14f)).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.widthIn(max = 180.dp)) {
                    Text(seed.title, style = MaterialTheme.typography.titleSmall.copy(letterSpacing = 0.sp), color = Paper, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(seed.artist, style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp), color = Soft, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val remove = stringResource(R.string.mix_seeds_remove, seed.title, seed.artist)
                Box(Modifier.size(48.dp).tvFocusRing(CircleShape).clip(CircleShape).clickable(role = Role.Button) { onRemove(seed) }.semantics { contentDescription = remove }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Close, null, tint = Soft, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

/** Every genre Stash knows, by family. */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun AllGenresSheet(families: List<GenreCatalog.Family>, picked: Set<String>, onToggle: (String) -> Unit, onDismiss: () -> Unit) {
    StashModalBottomSheet(
        onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Sheet, properties = sheetBarsFollow(Sheet),
    ) {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.mix_builder_all_genres), style = question(26), color = Paper, modifier = Modifier.semantics { heading() })
                Text(stringResource(R.string.mix_builder_all_genres_hint), style = small(), color = Soft, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
                families.forEach { family ->
                    Text(family.name, style = small().copy(fontWeight = FontWeight.SemiBold), color = Soft, modifier = Modifier.padding(top = 14.dp, bottom = 4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        family.genres.forEach { tag -> Chip(genreLabel(tag), open = tag in picked, quiet = true, height = 38.dp) { onToggle(tag) } }
                    }
                }
            }
            // Pinned under the list, so it is always on screen.
            Box(Modifier.padding(top = 12.dp)) { Cta(stringResource(R.string.mix_builder_done), onClick = onDismiss) }
        }
    }
}

// -- Shared -----------------------------------------------------------------------------------------------

@Composable
private fun answer() = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 19.sp, letterSpacing = 0.sp)

/** One answer to a question: a glass tile, lighter and ringed in white when picked. */
@Composable
private fun Answer(on: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier.tvFocusRing(shape).clip(shape).background(paper(if (on) .20f else .09f)).border(if (on) 2.5.dp else 1.dp, if (on) Paper else paper(.08f), shape)
            .semantics { selected = on }.clickable(role = Role.Button, onClick = onClick),
        content = content,
    )
}

/** The room between the cells of a [Grid]. */
private val GAP = 8.dp

/** How wide each of [columns] cells is in a [Grid] of [width]; a pixel less than that, so that rounding never costs a word its place. */
private fun cellWidth(width: Dp, columns: Int): Dp = (width - GAP * (columns - 1)) / columns - 1.dp

/** The widest single word of [labels]: a cell narrower than that would break it in two. */
@Composable
private fun widestWord(labels: List<String>, style: TextStyle): Dp {
    val measurer = rememberTextMeasurer()
    val px = remember(labels, style, measurer) { labels.flatMap { it.split(' ') }.maxOfOrNull { measurer.measure(it, style, softWrap = false, maxLines = 1).size.width } ?: 0 }
    return with(LocalDensity.current) { px.toDp() }
}

/** [items] in rows of [columns] equal cells, each row as tall as its tallest; the last row keeps the cells' width. */
@Composable
private fun <T> Grid(columns: Int, items: List<T>, cell: @Composable (T, Modifier) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(GAP)) {
        items.chunked(columns).forEach { row ->
            // A cell is asked how tall it is at the very width it gets: a pixel less can take a word to the next line.
            Layout(content = { row.forEach { cell(it, Modifier) } }) { cells, constraints ->
                val gap = GAP.roundToPx()
                val width = (constraints.maxWidth - gap * (columns - 1)) / columns
                val height = cells.maxOf { it.minIntrinsicHeight(width) }
                val placed = cells.map { it.measure(Constraints.fixed(width, height)) }
                layout(constraints.maxWidth, height) { placed.forEachIndexed { i, one -> one.placeRelative(i * (width + gap), 0) } }
            }
        }
    }
}
