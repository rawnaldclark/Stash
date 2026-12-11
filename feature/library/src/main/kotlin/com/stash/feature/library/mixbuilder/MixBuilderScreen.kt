package com.stash.feature.library.mixbuilder

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.stash.core.ui.components.StashSwitch
import com.stash.core.ui.theme.StashTheme
import kotlin.math.abs
import kotlin.math.roundToInt

/** The years the "When" slider spans; both ends of it means any time. */
private const val FIRST_YEAR = 1950
private const val LAST_YEAR = 2029

/** The decade shortcuts under the slider: label and first year. */
private val DECADES: List<Pair<String, Int>> = listOf(
    "60s" to 1960, "70s" to 1970, "80s" to 1980, "90s" to 1990, "00s" to 2000, "10s" to 2010, "20s" to 2020,
)

/** "Yours or new": label and the share of the mix that is new songs. */
private val SHARES: List<Pair<String, Float>> = listOf("Mostly yours" to 0.25f, "Half and half" to 0.5f, "Mostly new" to 0.85f)

/**
 * The mix builder: one screen where a mix can be said in words, picked with pictures, or both. Every way fills in
 * the same recipe ([MixBuilderViewModel]); the dock at the bottom never scrolls away and counts the library songs
 * that fit as the recipe changes.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun MixBuilderScreen(
    onBack: () -> Unit,
    onMadeForYou: () -> Unit = {},
    viewModel: MixBuilderViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val form = state.form
    var allGenres by rememberSaveable { mutableStateOf(false) }

    // Navigate back once the recipe is persisted.
    LaunchedEffect(Unit) { viewModel.saved.collect { onBack() } }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (state.isEditing) "Edit mix" else "New mix",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
            )
        },
        bottomBar = {
            Dock(
                state = state,
                onMake = viewModel::save,
                onBlend = { viewModel.setBlend(true) },
            )
        },
    ) { padding ->
        // While a finger is on the years slider the page does not scroll: a drag along the slider is never
        // exactly level, and the page was taking it.
        var onYears by remember { mutableStateOf(false) }
        val scroll = rememberScrollState()
        // Picking a year adds a chip at the top, which pushes everything down. While the slider is held the page
        // is moved by the same amount, so the slider stays under the finger.
        val sliderY = remember { floatArrayOf(Float.NaN) }
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(scroll, enabled = !onYears)
                .padding(horizontal = 16.dp),
        ) {
            // Supporter playlists: Stash makes the whole playlist from the listener's own listening.
            if (!state.isEditing) MadeForYouCard(onClick = onMadeForYou)

            // ── 1) Say it ──────────────────────────────────────────────────
            Text(
                text = "What should it play?",
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(top = 4.dp),
            )
            TextField(
                value = state.say,
                onValueChange = viewModel::setSay,
                placeholder = {
                    Text(
                        text = "Say it: shoegaze from the 80s",
                        style = MaterialTheme.typography.titleMedium,
                        color = StashTheme.extendedColors.textTertiary,
                    )
                },
                singleLine = true,
                textStyle = MaterialTheme.typography.titleMedium,
                modifier = Modifier.fillMaxWidth(),
                colors = fieldColors(),
            )

            // What the recipe holds so far, however it was picked.
            val picks = picksOf(state)
            if (picks.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    picks.forEach { pick ->
                        PickChip(
                            kind = pick.kind,
                            label = pick.label,
                            onRemove = {
                                when (pick.kind) {
                                    "Genre" -> viewModel.toggleGenre(pick.key)
                                    "Feel" -> viewModel.toggleMood(pick.key)
                                    else -> viewModel.setEra(null, null)
                                }
                            },
                        )
                    }
                }
            }
            if (state.unknown.isNotEmpty()) {
                Text(
                    text = "Not understood: " + state.unknown.joinToString(", "),
                    style = MaterialTheme.typography.bodySmall,
                    color = StashTheme.extendedColors.textTertiary,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            AnimatedVisibility(visible = form.genreTags.size == 2 && !form.classic) {
                Segments(
                    labels = listOf("Songs that are both", "A blend of each"),
                    selected = if (form.blend) 1 else 0,
                    onSelect = { viewModel.setBlend(it == 1) },
                    modifier = Modifier.padding(top = 12.dp),
                )
            }

            // ── 2) Pick with pictures ──────────────────────────────────────
            Row(verticalAlignment = Alignment.Bottom) {
                EyebrowLabel("Sounds like", Modifier.weight(1f))
                Text(
                    text = "Pick one or two",
                    style = MaterialTheme.typography.labelSmall,
                    color = StashTheme.extendedColors.textTertiary,
                    modifier = Modifier.padding(bottom = 10.dp),
                )
            }
            if (state.tiles.isEmpty() && !allGenres) {
                // Nothing in the library to picture: one genre of each family, and whatever is picked.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    (state.families.mapNotNull { it.genres.firstOrNull() } + form.genreTags).distinct().forEach { tag ->
                        MixChip(
                            label = genreLabel(tag),
                            selected = form.genreTags.contains(tag),
                            onClick = { viewModel.toggleGenre(tag) },
                        )
                    }
                }
            }
            if (state.tiles.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.tiles.chunked(2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            pair.forEach { tile ->
                                GenreTileCard(
                                    tile = tile,
                                    selected = tile.tag in form.genreTags,
                                    onClick = { viewModel.toggleGenre(tile.tag) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
            // A typed genre that is not on the menu ("disco") still needs a chip, to see it and to take it out.
            val listed = buildSet {
                state.tiles.forEach { add(it.tag) }
                if (allGenres) state.families.forEach { addAll(it.genres) }
                if (state.tiles.isEmpty() && !allGenres) addAll(form.genreTags)
            }
            val typed = form.genreTags.filter { it !in listed }
            if (typed.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 8.dp),
                ) {
                    typed.forEach { tag ->
                        MixChip(label = genreLabel(tag), selected = true, onClick = { viewModel.toggleGenre(tag) })
                    }
                }
            }
            run {
                Text(
                    text = if (allGenres) "Fewer genres" else "All genres",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button) { allGenres = !allGenres }
                        .padding(horizontal = 4.dp, vertical = 12.dp),
                )
            }
            if (allGenres) {
                state.families.forEachIndexed { index, family ->
                    if (index > 0) Spacer(Modifier.height(14.dp))
                    Text(
                        text = family.name,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        family.genres.forEach { tag ->
                            MixChip(
                                label = genreLabel(tag),
                                selected = form.genreTags.contains(tag),
                                onClick = { viewModel.toggleGenre(tag) },
                            )
                        }
                    }
                }
            }

            // ── 3) When ────────────────────────────────────────────────────
            EyebrowLabel("When")
            When(
                from = form.eraStartYear,
                to = form.eraEndYear,
                onChange = viewModel::setEra,
                onHold = { onYears = it },
                slider = Modifier.onGloballyPositioned { at ->
                    val y = at.positionInRoot().y
                    val was = sliderY[0]
                    if (onYears && !was.isNaN() && y != was) {
                        val moved = scroll.dispatchRawDelta(y - was)
                        sliderY[0] = y - moved
                    } else {
                        sliderY[0] = y
                    }
                },
            )

            // ── 4) Feel ────────────────────────────────────────────────────
            Row(verticalAlignment = Alignment.Bottom) {
                EyebrowLabel("Feel", Modifier.weight(1f))
                Text(
                    text = "The mix leans this way",
                    style = MaterialTheme.typography.labelSmall,
                    color = StashTheme.extendedColors.textTertiary,
                    modifier = Modifier.padding(bottom = 10.dp),
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                state.moods.forEach { key ->
                    MixChip(
                        label = moodLabel(key),
                        icon = MoodEmblems[key],
                        selected = form.moodKeys.contains(key),
                        onClick = { viewModel.toggleMood(key) },
                    )
                }
            }

            // ── 5) Sounds like these songs ─────────────────────────────────
            if (!form.classic) {
                Row(verticalAlignment = Alignment.Bottom) {
                    EyebrowLabel("Sounds like these songs", Modifier.weight(1f))
                    Text(
                        text = "Up to five of yours",
                        style = MaterialTheme.typography.labelSmall,
                        color = StashTheme.extendedColors.textTertiary,
                        modifier = Modifier.padding(bottom = 10.dp),
                    )
                }
                if (form.seeds.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(bottom = 12.dp),
                    ) {
                        form.seeds.forEach { seed ->
                            PickChip(kind = "Song", label = seed.title, onRemove = { viewModel.toggleSeed(seed) })
                        }
                    }
                }
                Segments(
                    labels = SeedTab.entries.map { it.label },
                    selected = state.seedTab.ordinal,
                    onSelect = { viewModel.setSeedTab(SeedTab.entries[it]) },
                )
                val offered = state.seedSongs[state.seedTab]
                when {
                    offered == null -> Spacer(Modifier.height(12.dp))
                    offered.isEmpty() -> Text(
                        text = "Nothing here yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = StashTheme.extendedColors.textTertiary,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    else -> Column(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(top = 12.dp),
                    ) {
                        val picked = form.seeds.mapTo(HashSet()) { it.artist to it.title }
                        offered.chunked(3).forEach { three ->
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                three.forEach { song ->
                                    SeedSongCard(
                                        song = song,
                                        selected = (song.artist to song.title) in picked,
                                        onClick = { viewModel.toggleSeed(song.seed) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                repeat(3 - three.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }

            // ── 6) Yours or new ────────────────────────────────────────────
            EyebrowLabel("Yours or new")
            Segments(
                labels = SHARES.map { it.first },
                selected = SHARES.indices.minBy { abs(SHARES[it].second - form.discoveryRatio) },
                onSelect = { viewModel.setDiscoveryRatio(SHARES[it].second) },
            )

            // ── 7) Name, and the first engine for a mix that was made with it ──
            EyebrowLabel("Name")
            TextField(
                value = form.name,
                onValueChange = viewModel::setName,
                placeholder = {
                    Text(
                        text = if (form.isValid) form.displayName else "Optional",
                        style = MaterialTheme.typography.titleMedium,
                        color = StashTheme.extendedColors.textTertiary,
                    )
                },
                singleLine = true,
                textStyle = MaterialTheme.typography.titleMedium,
                modifier = Modifier.fillMaxWidth(),
                colors = fieldColors(),
            )
            if (state.wasClassic) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 18.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Classic mix",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Text(
                            text = "Keep this mix picking songs the way it always has.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    StashSwitch(checked = form.classic, onCheckedChange = viewModel::setClassic)
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

// ── The dock ───────────────────────────────────────────────────────────────

/** Stays at the bottom of the screen: what fits so far, and the button that makes the mix. */
@Composable
private fun Dock(
    state: MixBuilderUiState,
    onMake: () -> Unit,
    onBlend: () -> Unit,
) {
    val form = state.form
    val fit = state.fit
    val bothAtOnce = form.genreTags.size == 2 && !form.blend && !form.classic
    val (title, sub) = when {
        !form.isValid -> "Nothing picked yet" to "Say it, or pick a genre, a feel or a few songs."
        form.classic -> form.displayName to "A classic mix. New songs are found when you save it."
        fit == null -> form.displayName to "Counting your songs…"
        fit.count == 0 && state.noLibrary -> form.displayName to "Its songs are found when you make it."
        fit.count == 0 && bothAtOnce -> "None of your songs are both" to "Few songs are two genres at once."
        fit.count == 0 -> "None of your songs fit" to "New ones are found when you make it."
        fit.count == 1 -> "1 of your songs fits" to "New ones are found when you make it."
        else -> "${fit.count} of your songs fit" to "New ones are found when you make it."
    }
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .border(BorderStroke(1.dp, Color.White.copy(alpha = 0.10f)), RoundedCornerShape(0.dp))
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val covers = fit?.covers.orEmpty()
                if (covers.isNotEmpty()) {
                    Box(Modifier.width((40 + 26 * (covers.size - 1)).dp).height(40.dp)) {
                        covers.forEachIndexed { i, cover ->
                            AsyncImage(
                                model = cover,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .offset(x = (26 * i).dp)
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .border(2.dp, MaterialTheme.colorScheme.background, RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = sub,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (fit != null && fit.count == 0 && bothAtOnce) {
                    Spacer(Modifier.width(8.dp))
                    MixChip(label = "Blend them", selected = false, onClick = onBlend)
                }
            }
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onMake,
                enabled = state.canSave,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(26.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            ) {
                Text(
                    text = if (state.isEditing) "Save the mix" else "Make the mix",
                    style = MaterialTheme.typography.titleSmall,
                )
            }
        }
    }
}

// ── Sub-composables ────────────────────────────────────────────────────────

/** One thing the recipe holds, as the chips under the "Say it" line show it. */
private data class Pick(val kind: String, val label: String, val key: String)

private fun picksOf(state: MixBuilderUiState): List<Pick> {
    val form = state.form
    val years = form.eraStartYear?.let { from ->
        val to = form.eraEndYear ?: from
        Pick("Years", if (from == to) "$from" else "$from–$to", "years")
    }
    return form.genreTags.map { Pick("Genre", genreLabel(it), it) } +
        form.moodKeys.map { Pick("Feel", moodLabel(it), it) } +
        listOfNotNull(years)
}

private fun genreLabel(tag: String): String = SPELLED[tag] ?: tag.replaceFirstChar { it.uppercase() }

/** Genre names that are not written as a capital and small letters. */
private val SPELLED = mapOf("idm" to "IDM", "r&b" to "R&B", "k-pop" to "K-pop")

/** A pick with its kind in small capitals and a button that takes it out. */
@Composable
private fun PickChip(kind: String, label: String, onRemove: () -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    Surface(
        shape = RoundedCornerShape(19.dp),
        color = primary.copy(alpha = 0.18f),
        border = BorderStroke(1.dp, primary.copy(alpha = 0.5f)),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 14.dp),
        ) {
            Text(
                text = kind.uppercase(),
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp),
                color = primary,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            IconButton(onClick = onRemove, modifier = Modifier.size(40.dp)) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Take out $label",
                    tint = primary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/** A genre the library has songs of, drawn from their covers. */
@Composable
private fun GenreTileCard(
    tile: GenreTile,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(16.dp)
    val primary = MaterialTheme.colorScheme.primary
    Box(
        modifier = modifier
            .aspectRatio(1.7f)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) primary else Color.White.copy(alpha = 0.08f),
                shape = shape,
            )
            .semantics { this.selected = selected }
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Row(Modifier.fillMaxSize()) {
            tile.covers.forEach { cover ->
                AsyncImage(
                    model = cover,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize(),
                )
            }
        }
        // Darkens toward the bottom so the name reads on any cover.
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.25f), Color.Black.copy(alpha = 0.85f)))),
        )
        if (selected) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(primary),
            ) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(12.dp),
        ) {
            Text(
                text = genreLabel(tile.tag),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (tile.songs == 1) "1 of yours" else "${tile.songs} of yours",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.75f),
            )
        }
    }
}

/** One of the listener's songs, offered as a "sounds like" pick. */
@Composable
private fun SeedSongCard(
    song: SeedSong,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val primary = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(12.dp)
    // Not clipped: the round corner would cut the first letter of the artist's line.
    Column(
        modifier = modifier
            .semantics { this.selected = selected }
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) primary else Color.White.copy(alpha = 0.08f),
                    shape = shape,
                ),
        ) {
            AsyncImage(
                model = song.cover,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            if (selected) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)))
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(primary),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        Text(
            text = song.title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
        Text(
            text = song.artist,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The years: a slider with two ends, and the decades under it as shortcuts. Both ends of the slider at its limits
 * is any time (no years in the recipe).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun When(
    from: Int?,
    to: Int?,
    onChange: (from: Int?, to: Int?) -> Unit,
    onHold: (Boolean) -> Unit = {},
    slider: Modifier = Modifier,
) {
    val lo = (from ?: FIRST_YEAR).coerceIn(FIRST_YEAR, LAST_YEAR)
    val hi = (to ?: from ?: LAST_YEAR).coerceIn(lo, LAST_YEAR)
    Text(
        text = when {
            from == null -> "Any time"
            lo == hi -> "$lo"
            else -> "$lo–$hi"
        },
        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
        color = MaterialTheme.colorScheme.onBackground,
    )
    RangeSlider(
        value = lo.toFloat()..hi.toFloat(),
        onValueChange = { range ->
            val a = range.start.roundToInt()
            val b = range.endInclusive.roundToInt()
            if (a <= FIRST_YEAR && b >= LAST_YEAR) onChange(null, null) else onChange(a, b)
        },
        valueRange = FIRST_YEAR.toFloat()..LAST_YEAR.toFloat(),
        // Watches the touch without taking it, so the slider still gets every move.
        modifier = slider.pointerInput(Unit) {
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
        colors = SliderDefaults.colors(
            thumbColor = MaterialTheme.colorScheme.primary,
            activeTrackColor = MaterialTheme.colorScheme.primary,
            inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    )
    Row(Modifier.fillMaxWidth()) {
        DECADES.forEach { (label, start) ->
            val on = from != null && lo <= start && hi >= start + 9
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .semantics { selected = on }
                    .clickable(role = Role.Button) {
                        // A decade that is the whole pick is taken out by a second tap.
                        if (lo == start && hi == start + 9 && from != null) onChange(null, null) else onChange(start, start + 9)
                    },
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (on) MaterialTheme.colorScheme.onBackground else StashTheme.extendedColors.textTertiary,
                )
            }
        }
    }
}

/** A row of choices where one is picked. */
@Composable
private fun Segments(
    labels: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(22.dp))
            .padding(3.dp),
    ) {
        labels.forEachIndexed { i, label ->
            val on = i == selected
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .height(42.dp)
                    .clip(RoundedCornerShape(19.dp))
                    .background(if (on) Color.White.copy(alpha = 0.16f) else Color.Transparent)
                    .semantics { this.selected = on }
                    .clickable(role = Role.Tab) { onSelect(i) },
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (on) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** The way into "Made for you" (supporter playlists) from the top of a new mix. */
@Composable
private fun MadeForYouCard(onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = Modifier
            .padding(top = 4.dp, bottom = 18.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(Brush.horizontalGradient(listOf(Color(0xFF8B5CF6).copy(alpha = 0.30f), Color(0xFF8B5CF6).copy(alpha = 0.08f))))
            .border(BorderStroke(1.dp, Color.White.copy(alpha = 0.10f)), shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = "Ask Stash Bot instead",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                text = "Say what you want to hear and it makes a playlist from your listening. Supporters get Claude Opus 5.5.",
                style = MaterialTheme.typography.bodySmall,
                color = StashTheme.extendedColors.textTertiary,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(start = 12.dp).size(20.dp),
        )
    }
}

@Composable
private fun fieldColors() = TextFieldDefaults.colors(
    focusedContainerColor = Color.Transparent,
    unfocusedContainerColor = Color.Transparent,
    disabledContainerColor = Color.Transparent,
    focusedIndicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f),
    unfocusedIndicatorColor = Color.White.copy(alpha = 0.12f),
    cursorColor = MaterialTheme.colorScheme.primary,
    focusedTextColor = MaterialTheme.colorScheme.onBackground,
    unfocusedTextColor = MaterialTheme.colorScheme.onBackground,
)

/**
 * Uppercase eyebrow label that introduces each section of the builder.
 */
@Composable
private fun EyebrowLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelSmall.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.4.sp,
        ),
        color = StashTheme.extendedColors.textTertiary,
        modifier = modifier.padding(top = 22.dp, bottom = 10.dp),
    )
}

/**
 * Glass selection chip used for moods and the full genre list.
 *
 * Selected chips fill with a soft wash of the theme's primary, a brighter border and primary content; unselected
 * chips are transparent with a faint hairline border and tertiary-text content.
 */
@Composable
private fun MixChip(
    label: String,
    icon: ImageVector? = null,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val primary = MaterialTheme.colorScheme.primary
    val contentColor = if (selected) primary else StashTheme.extendedColors.textTertiary
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (selected) primary.copy(alpha = 0.14f) else Color.Transparent,
        border = BorderStroke(
            1.dp,
            if (selected) primary.copy(alpha = 0.4f) else Color.White.copy(alpha = 0.10f),
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .semantics { this.selected = selected }
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = contentColor,
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = contentColor,
            )
        }
    }
}
