package com.stash.feature.library.mixbuilder

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.PaddingValues
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.stash.core.data.mix.MixRecipeForm
import com.stash.core.data.mix.v2.Seed
import com.stash.core.ui.ambient.atmosphereBackground
import com.stash.core.ui.components.StashSwitch
import com.stash.core.ui.components.buttons.Button
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.isTv
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.components.tvInnerButtons
import com.stash.core.ui.components.tvSliderNavigation
import com.stash.core.ui.icons.BotMood
import com.stash.core.ui.icons.StashBotFace
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.library.R
import kotlin.math.abs
import kotlin.math.roundToInt

/** The years the "When" slider spans; both ends of it means any time. */
private const val FIRST_YEAR = 1950
private const val LAST_YEAR = 2029

/** The decade tiles: label and first year. */
private data class Decade(val label: String, val start: Int)

private val DECADES: List<Decade> = listOf(
    Decade("60s", 1960), Decade("70s", 1970), Decade("80s", 1980), Decade("90s", 1990),
    Decade("00s", 2000), Decade("10s", 2010), Decade("20s", 2020),
)

/** "Yours or new": label resource and the share of the mix that is new songs. */
private val SHARES: List<Pair<Int, Float>> = listOf(
    R.string.mix_builder_share_mostly_yours to 0.25f,
    R.string.mix_builder_share_half_and_half to 0.5f,
    R.string.mix_builder_share_mostly_new to 0.85f,
)

/** The headline of each question. */
@androidx.annotation.StringRes
private fun questionResOf(step: MixStep): Int = when (step) {
    MixStep.Genre -> R.string.mix_builder_q_genre
    MixStep.Feel -> R.string.mix_builder_q_feel
    MixStep.When -> R.string.mix_builder_q_when
    MixStep.Songs -> R.string.mix_builder_q_songs
}

private val TileWhite = Color.White
private val OnWhite = Color(0xFF0B0B10)

/**
 * The mix builder: one question per screen (genre, feel, when, songs), each with Next and Skip. The recipe so far
 * stays on screen as a line of chips (tap one to go back to its question), and "Make now" is there as soon as the
 * recipe holds enough to make a mix. Editing a mix uses the same screens with the mix's name as the headline.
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
    val step = state.step
    var allGenres by rememberSaveable { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var exactYears by rememberSaveable { mutableStateOf(false) }

    // Navigate back once the recipe is persisted.
    LaunchedEffect(Unit) { viewModel.saved.collect { onBack() } }
    // Back goes to the previous question; on the first one it leaves.
    BackHandler(enabled = step != MixStep.Genre) { viewModel.back() }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            Footer(
                state = state,
                onNext = viewModel::next,
                onMake = viewModel::save,
            )
        },
    ) { padding ->
        // While a finger is on the years slider the page does not scroll: a drag along the slider is never
        // exactly level, and the page was taking it.
        var onYears by remember { mutableStateOf(false) }
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .softBottomFade()
                .verticalScroll(rememberScrollState(), enabled = !onYears)
                .padding(horizontal = 16.dp),
        ) {
            // -- Back, and the Make now / Save shortcut ------------------------------------------------
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp),
            ) {
                IconButton(onClick = { if (!viewModel.back()) onBack() }, modifier = Modifier.offset(x = (-12).dp)) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.library_back),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
                Spacer(Modifier.weight(1f))
                // Ask Stash Bot: a pill on a new mix's first question, the face alone from the second on.
                if (!state.isEditing) AskStashBot(wide = step == MixStep.Genre, onClick = onMadeForYou)
                // A new mix's first question has the Stash Bot pill instead of the shortcut.
                if (state.canSave && step != MixStep.Songs && !(step == MixStep.Genre && !state.isEditing)) {
                    Spacer(Modifier.width(10.dp))
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = Color.White.copy(alpha = 0.14f),
                        modifier = Modifier
                            .clip(RoundedCornerShape(24.dp))
                            .tvFocusRing(RoundedCornerShape(24.dp))
                            .clickable(role = Role.Button, onClick = viewModel::save),
                    ) {
                        Text(
                            text = stringResource(if (state.isEditing) R.string.mix_builder_save else R.string.mix_builder_make_now),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.padding(horizontal = 22.dp, vertical = 12.dp),
                        )
                    }
                }
            }

            // -- Kicker (the mix's name when editing) with the progress dashes ------------------------
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                if (state.isEditing && renaming) {
                    TextField(
                        value = form.name,
                        onValueChange = viewModel::setName,
                        placeholder = { Text(form.displayName, color = StashTheme.extendedColors.textTertiary) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { renaming = false }),
                        modifier = Modifier.weight(1f),
                        colors = fieldColors(),
                    )
                } else {
                    Text(
                        text = (if (state.isEditing) form.displayName else stringResource(R.string.mix_builder_new_mix)).uppercase(),
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 2.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (state.isEditing) {
                        IconButton(onClick = { renaming = true }, modifier = Modifier.size(36.dp)) {
                            Icon(
                                imageVector = Icons.Filled.Edit,
                                contentDescription = stringResource(R.string.mix_builder_cd_rename),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        MixStep.entries.forEach { s ->
                            Box(
                                Modifier
                                    .width(if (s == step) 36.dp else 24.dp)
                                    .height(3.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            s == step -> Color.White
                                            s.ordinal < step.ordinal -> Color.White.copy(alpha = 0.55f)
                                            else -> Color.White.copy(alpha = 0.22f)
                                        },
                                    ),
                            )
                        }
                    }
                }
            }

            // -- The question ------------------------------------------------------------------------
            Text(
                text = stringResource(questionResOf(step)),
                style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Bold, fontSize = 38.sp, lineHeight = 44.sp),
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(top = 4.dp, bottom = 0.dp),
            )

            // Say it: on a new mix's first question.
            if (!state.isEditing && step == MixStep.Genre) {
                TextField(
                    value = state.say,
                    onValueChange = viewModel::setSay,
                    placeholder = {
                        Text(
                            text = stringResource(R.string.mix_builder_say_placeholder),
                            style = MaterialTheme.typography.titleLarge,
                            color = StashTheme.extendedColors.textTertiary,
                        )
                    },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.titleLarge,
                    modifier = Modifier
                        .fillMaxWidth()
                        .offset(x = (-16).dp),
                    colors = fieldColors(),
                )
                if (state.unknown.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.mix_builder_not_understood, state.unknown.joinToString(", ")),
                        style = MaterialTheme.typography.bodySmall,
                        color = StashTheme.extendedColors.textTertiary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }

            // Classic switch, on top, for a mix that was made with the first engine.
            if (state.wasClassic && step == MixStep.Genre) ClassicRow(form.classic, viewModel::setClassic)

            // -- The recipe so far ------------------------------------------------------------------
            RecipeLine(state = state, onGo = viewModel::goTo)

            // -- The question's answers --------------------------------------------------------------
            when (step) {
                MixStep.Genre -> GenrePane(state, viewModel, onAll = { allGenres = true })
                MixStep.Feel -> FeelPane(state, viewModel)
                MixStep.When -> WhenPane(
                    form = form,
                    exact = exactYears,
                    onExact = { exactYears = !exactYears },
                    onAny = { viewModel.setEra(null, null) },
                    onDecade = viewModel::tapDecade,
                    onChange = viewModel::setEra,
                    onHold = { onYears = it },
                    decadeCovers = state.decadeCovers,
                )
                MixStep.Songs -> SongsPane(state, viewModel)
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (allGenres) {
        val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        StashModalBottomSheet(onDismissRequest = { allGenres = false }, sheetState = sheet) {
            Column(modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
              Column(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.mix_builder_all_genres), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onBackground)
                Text(
                    text = stringResource(R.string.mix_builder_all_genres_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = StashTheme.extendedColors.textTertiary,
                    modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
                )
                state.families.forEach { family ->
                    Text(
                        text = family.name,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 14.dp, bottom = 8.dp),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        family.genres.forEach { tag ->
                            MixChip(
                                label = genreLabel(tag),
                                selected = tag in form.genreTags,
                                onClick = { viewModel.toggleGenre(tag) },
                            )
                        }
                    }
                }
              }
                // Pinned under the list, so it is always on screen.
                Button(
                    onClick = { allGenres = false },
                    modifier = Modifier
                        .padding(top = 12.dp)
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(26.dp),
                ) { Text(stringResource(R.string.mix_builder_done), style = MaterialTheme.typography.titleSmall) }
            }
        }
    }
}

/** Fades the last bit of the page into the background, so a row that runs under the footer is never cut sharp. */
private fun Modifier.softBottomFade(): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val fade = 28.dp.toPx()
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(Color.Black, Color.Transparent),
                startY = size.height - fade,
                endY = size.height,
            ),
            blendMode = BlendMode.DstIn,
        )
    }

// -- The recipe line ------------------------------------------------------------------------------------

/** What the recipe holds so far, one chip per pick; a chip goes back to the question it answers. */
@Composable
private fun RecipeLine(state: MixBuilderUiState, onGo: (MixStep) -> Unit) {
    val form = state.form
    val chips = buildList {
        form.genreTags.forEach { add(MixStep.Genre to genreLabel(it)) }
        form.moodKeys.forEach { add(MixStep.Feel to moodLabel(it)) }
        form.eraStartYear?.let { from -> add(MixStep.When to whenLabel(from, form.eraEndYear)) }
        if (form.seeds.isNotEmpty() && !form.classic) {
            add(MixStep.Songs to pluralStringResource(R.plurals.library_songs_count, form.seeds.size, form.seeds.size))
        }
    }
    // Always as tall as one row of chips, so the page does not jump when the first pick is made.
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .padding(vertical = 4.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
            chips.forEach { (step, label) ->
                val here = step == state.step
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = Color.White.copy(alpha = 0.12f),
                    border = if (here) BorderStroke(2.dp, Color.White) else null,
                    modifier = Modifier
                        .clip(RoundedCornerShape(24.dp))
                        .tvFocusRing(RoundedCornerShape(24.dp))
                        .clickable(role = Role.Button) { onGo(step) },
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }
}

/** "90s", "70s-90s" when the years are whole decades; the years themselves otherwise. */
private fun whenLabel(from: Int, to: Int?): String {
    val end = to ?: from
    fun dec(y: Int) = "%02ds".format(y % 100)
    return when {
        from % 10 == 0 && end % 10 == 9 -> if (end - from == 9) dec(from) else "${dec(from)}-${dec(end - 9)}"
        from == end -> "$from"
        else -> "$from-$end"
    }
}

// -- The four questions ---------------------------------------------------------------------------------

/** Genre: six tiles from the listener's own library, the rest under "All genres". */
@Composable
private fun GenrePane(state: MixBuilderUiState, vm: MixBuilderViewModel, onAll: () -> Unit) {
    val form = state.form
    val top = state.tiles.map { it.tag }.take(6)
        .ifEmpty { state.families.mapNotNull { it.genres.firstOrNull() }.take(6) }
    // One picked from All genres comes in first.
    val shown = (form.genreTags.filter { it !in top } + top).take(6)
    PaneHeader(stringResource(R.string.mix_builder_pick_one_or_two)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .tvFocusRingAround(above = 0.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button, onClick = onAll)
                .padding(start = 8.dp, top = 8.dp, bottom = 8.dp),
        ) {
            Text(stringResource(R.string.mix_builder_all_genres), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onBackground)
            Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onBackground, modifier = Modifier.size(20.dp))
        }
    }
    Grid(columns = 3, items = shown) { tag, modifier ->
        val tile = state.tiles.firstOrNull { it.tag == tag } ?: GenreTile(tag, 0, emptyList())
        GenreTileCard(tile, selected = tag in form.genreTags, onClick = { vm.toggleGenre(tag) }, modifier = modifier)
    }
}

/** Feel: the six feels as tiles. */
@Composable
private fun FeelPane(state: MixBuilderUiState, vm: MixBuilderViewModel) {
    PaneHeader(stringResource(R.string.mix_builder_leans_this_way))
    Grid(columns = 3, items = state.moods) { key, modifier ->
        val tint = TilePalette.FEEL[key] ?: TilePalette.OTHER
        PictureTile(
            selected = key in state.form.moodKeys,
            onClick = { vm.toggleMood(key) },
            tint = tint,
            cover = state.moodCovers[key]?.firstOrNull(),
            aspect = 0.95f,
            modifier = modifier,
        ) {
            MoodEmblems[key]?.let { Icon(it, null, tint = Color.White, modifier = Modifier.align(Alignment.TopStart).padding(12.dp).size(26.dp)) }
            Text(
                text = moodLabel(key),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.BottomStart).padding(12.dp),
            )
        }
    }
}

/** When: any time or a decade (a second decade stretches the years), or exact years on a slider. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WhenPane(
    form: MixRecipeForm,
    exact: Boolean,
    onExact: () -> Unit,
    onAny: () -> Unit,
    onDecade: (Int) -> Unit,
    onChange: (Int?, Int?) -> Unit,
    onHold: (Boolean) -> Unit,
    decadeCovers: Map<Int, List<String>>,
) {
    // "Any time" shows a few covers from across the library.
    val anyTimeCovers = decadeCovers.values.mapNotNull { it.firstOrNull() }.distinct().take(2)
    val from = form.eraStartYear
    val lo = (from ?: FIRST_YEAR).coerceIn(FIRST_YEAR, LAST_YEAR)
    val hi = (form.eraEndYear ?: from ?: LAST_YEAR).coerceIn(lo, LAST_YEAR)
    PaneHeader(
        title = when {
            from == null -> stringResource(R.string.mix_builder_when_hint)
            lo == hi -> "$lo"
            else -> "$lo–$hi"
        },
    ) {
        Text(
            text = stringResource(if (exact) R.string.mix_builder_done else R.string.mix_builder_exact_years),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier
                .tvFocusRingAround(above = 0.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button, onClick = onExact)
                .padding(start = 8.dp, top = 8.dp, bottom = 8.dp),
        )
    }
    val tiles: List<Decade?> = listOf<Decade?>(null) + DECADES
    Grid(columns = 4, items = tiles) { decade, modifier ->
        if (decade == null) {
            PictureTile(
                selected = from == null,
                onClick = onAny,
                tint = null,
                covers = anyTimeCovers,
                aspect = 1f,
                modifier = modifier,
            ) {
                Text(
                    text = stringResource(R.string.mix_builder_any_time),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = Color.White,
                    modifier = Modifier.align(Alignment.BottomStart).padding(10.dp),
                )
            }
        } else {
            PictureTile(
                selected = from != null && lo <= decade.start && hi >= decade.start + 9,
                onClick = { onDecade(decade.start) },
                tint = TilePalette.DECADE[decade.start] ?: TilePalette.OTHER,
                cover = decadeCovers[decade.start]?.firstOrNull(),
                aspect = 1f,
                modifier = modifier,
            ) {
                Text(
                    text = decade.label,
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = Color.White,
                    modifier = Modifier.align(Alignment.BottomStart).padding(10.dp),
                )
            }
        }
    }
    if (exact) {
        RangeSlider(
            value = lo.toFloat()..hi.toFloat(),
            onValueChange = { range ->
                val a = range.start.roundToInt()
                val b = range.endInclusive.roundToInt()
                if (a <= FIRST_YEAR && b >= LAST_YEAR) onChange(null, null) else onChange(a, b)
            },
            valueRange = FIRST_YEAR.toFloat()..LAST_YEAR.toFloat(),
            // Watches the touch without taking it, so the slider still gets every move.
            modifier = Modifier
                .padding(top = 16.dp)
                .tvSliderNavigation()
                .pointerInput(Unit) {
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
                thumbColor = Color.White,
                activeTrackColor = Color.White,
                inactiveTrackColor = Color.White.copy(alpha = 0.2f),
            ),
        )
        Row(Modifier.fillMaxWidth()) {
            Text("$FIRST_YEAR", style = MaterialTheme.typography.labelMedium, color = StashTheme.extendedColors.textTertiary)
            Spacer(Modifier.weight(1f))
            Text("$LAST_YEAR", style = MaterialTheme.typography.labelMedium, color = StashTheme.extendedColors.textTertiary)
        }
    }
}

/** Songs: up to five of the listener's own to start from, and how much of the mix is new. */
@Composable
private fun SongsPane(state: MixBuilderUiState, vm: MixBuilderViewModel) {
    val form = state.form
    if (form.classic) {
        Text(
            text = stringResource(R.string.mix_builder_classic_no_songs),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 12.dp),
        )
    } else {
        // Picked by the same loose key picking compares, so a song spelled a little differently on another
        // tab or in the results still shows as picked.
        val picked = remember(form.seeds) { state.pickedKeys }
        val onToggle: (SeedSong) -> Unit = { vm.toggleSeed(it.seed) }
        SeedSearchBox(query = state.seedQuery, onQuery = vm::setSeedQuery, modifier = Modifier.padding(top = 8.dp))
        if (state.seedQuery.isNotBlank()) {
            // The results take the tabs' place; clearing the box brings the tabs back.
            val results = state.seedResults
            when {
                results == null -> Spacer(Modifier.height(140.dp))
                results.isEmpty() -> Text(
                    text = stringResource(R.string.mix_seeds_search_none),
                    style = MaterialTheme.typography.bodySmall,
                    color = StashTheme.extendedColors.textTertiary,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
                else -> SeedSongRow(results, picked, state.seedsFull, onToggle)
            }
        } else {
            SeedTabs(state, onTab = vm::setSeedTab, picked = picked, onToggle = onToggle)
        }
        // Every pick, wherever it was made (another tab, a search, the mix being edited), with its remove.
        PickedSongs(form.seeds, onRemove = vm::removeSeed)
    }
    PaneHeader(stringResource(R.string.mix_builder_yours_or_new), Modifier.padding(top = 12.dp))
    Segments(
        labels = SHARES.map { stringResource(it.first) },
        selected = SHARES.indices.minBy { abs(SHARES[it].second - form.discoveryRatio) },
        onSelect = { vm.setDiscoveryRatio(SHARES[it].second) },
    )
}

/**
 * The search box over the songs: the Library search box's look (a glass field with a search icon and a clear
 * button), in this screen's field colours. Searches the listener's own songs.
 */
@Composable
private fun SeedSearchBox(query: String, onQuery: (String) -> Unit, modifier: Modifier = Modifier) {
    val extendedColors = StashTheme.extendedColors
    val keyboard = LocalSoftwareKeyboardController.current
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
            onValueChange = onQuery,
            placeholder = { Text(stringResource(R.string.mix_seeds_search_hint), color = extendedColors.textTertiary) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = extendedColors.textTertiary) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQuery("") }) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.mix_seeds_search_clear),
                            tint = extendedColors.textTertiary,
                        )
                    }
                }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            colors = fieldColors(),
            modifier = Modifier.fillMaxWidth().tvInnerButtons(onInnerOk = { onQuery("") }),
        )
    }
}

/** Most played / Recent / Liked, and the open tab's songs. */
@Composable
private fun SeedTabs(
    state: MixBuilderUiState,
    onTab: (SeedTab) -> Unit,
    picked: Set<String>,
    onToggle: (SeedSong) -> Unit,
) {
    // A TV's highlight goes round the words, so there the room between two tabs isn't part of the first one.
    val between = if (isTv()) 20.dp else 0.dp
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(between),
        modifier = Modifier.padding(top = 8.dp),
    ) {
        SeedTab.entries.forEach { tab ->
            val on = tab == state.seedTab
            Column(
                verticalArrangement = Arrangement.Center,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .tvFocusRingAround(corner = 8.dp, above = 0.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .semantics { selected = on }
                    .clickable(role = Role.Tab) { onTab(tab) }
                    .padding(end = 20.dp - between, top = 6.dp, bottom = 4.dp),
            ) {
                Text(
                    text = stringResource(tab.labelRes),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = if (on) FontWeight.Bold else FontWeight.Normal),
                    color = if (on) MaterialTheme.colorScheme.onBackground else StashTheme.extendedColors.textTertiary,
                )
                Box(
                    Modifier
                        .padding(top = 6.dp)
                        .width(32.dp)
                        .height(2.dp)
                        .background(if (on) Color.White else Color.Transparent),
                )
            }
        }
    }
    val offered = state.seedSongs[state.seedTab]
    when {
        offered == null -> Spacer(Modifier.height(140.dp))
        offered.isEmpty() -> Text(
            text = stringResource(R.string.mix_builder_nothing_here_yet),
            style = MaterialTheme.typography.bodySmall,
            color = StashTheme.extendedColors.textTertiary,
            modifier = Modifier.padding(vertical = 12.dp),
        )
        else -> SeedSongRow(offered, picked, state.seedsFull, onToggle)
    }
}

/**
 * A row of song cards to pick from: a tab's songs or the search results. Sideways, so the page still scrolls as one
 * column. With five picked ([full]), a card not picked is dimmed and can't be picked; a picked one can still come out.
 */
@Composable
private fun SeedSongRow(songs: List<SeedSong>, picked: Set<String>, full: Boolean, onToggle: (SeedSong) -> Unit) {
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        // The row cuts what's outside it, and a TV's highlight goes round the first card.
        contentPadding = PaddingValues(horizontal = if (isTv()) 8.dp else 0.dp),
        modifier = Modifier
            .padding(top = 12.dp)
            .fillMaxWidth(),
    ) {
        items(songs, key = { it.key }) { song ->
            val isPicked = song.key in picked
            SeedSongCard(
                song = song,
                selected = isPicked,
                enabled = isPicked || !full,
                onClick = { onToggle(song) },
                modifier = Modifier.width(108.dp),
            )
        }
    }
}

/**
 * The picks so far, as chips with a remove each, and how many of the five are used: every pick stays in sight and
 * can come out, also one from another tab, a search, or the mix being edited. Nothing until the first pick.
 */
@Composable
private fun PickedSongs(seeds: List<Seed>, onRemove: (Seed) -> Unit) {
    if (seeds.isEmpty()) return
    PaneHeader(stringResource(R.string.mix_seeds_picked), Modifier.padding(top = 16.dp)) {
        Text(
            text = stringResource(R.string.mix_seeds_picked_count, seeds.size, MixRecipeForm.MAX_SEEDS),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
        seeds.forEach { seed ->
            // The recipe line's chip, with the radio sheet's remove: the button is the 48 dp touch target.
            Surface(shape = RoundedCornerShape(24.dp), color = Color.White.copy(alpha = 0.12f)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 18.dp)) {
                    Column(Modifier.widthIn(max = 180.dp)) {
                        Text(
                            text = seed.title,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = seed.artist,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = { onRemove(seed) }) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.mix_seeds_remove, seed.title, seed.artist),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

// -- The footer -----------------------------------------------------------------------------------------

/**
 * The bottom of the screen. Nothing picked yet: Skip (or, on the last question, a hint). Once the recipe can make
 * a mix: the white button that moves on, saying how many of the listener's songs fit; on the last question it
 * makes (or saves) the mix.
 */
@Composable
private fun Footer(state: MixBuilderUiState, onNext: () -> Unit, onMake: () -> Unit) {
    val form = state.form
    val step = state.step
    val last = step == MixStep.Songs
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        when {
            !state.canSave && !last -> Surface(
                shape = RoundedCornerShape(30.dp),
                color = Color.White.copy(alpha = 0.10f),
                modifier = Modifier
                    .clip(RoundedCornerShape(30.dp))
                    .tvFocusRing(RoundedCornerShape(30.dp))
                    .clickable(role = Role.Button, onClick = onNext),
            ) {
                Text(
                    text = stringResource(R.string.mix_builder_skip),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(horizontal = 48.dp, vertical = 18.dp),
                )
            }
            !state.canSave -> Text(
                text = stringResource(R.string.mix_builder_pick_anything),
                style = MaterialTheme.typography.bodyLarge,
                color = StashTheme.extendedColors.textTertiary,
                modifier = Modifier.padding(vertical = 22.dp),
            )
            else -> {
                val fit = state.fit
                val sub = when {
                    form.classic -> stringResource(R.string.mix_builder_fit_classic)
                    fit == null -> stringResource(R.string.mix_builder_fit_counting)
                    fit.count == 0 && state.noLibrary -> stringResource(R.string.mix_builder_fit_no_library)
                    fit.count == 0 -> stringResource(R.string.mix_builder_fit_none)
                    fit.mode == FitMode.Both -> pluralStringResource(R.plurals.mix_builder_fit_both, fit.count, fit.count)
                    fit.mode == FitMode.Turns -> pluralStringResource(R.plurals.mix_builder_fit_turns, fit.count, fit.count)
                    else -> pluralStringResource(R.plurals.mix_builder_fit_plain, fit.count, fit.count)
                }
                val covers = if (form.classic || fit?.count == 0) emptyList() else fit?.covers.orEmpty().take(3)
                val title = when {
                    !last -> stringResource(R.string.mix_builder_next_step, stringResource(MixStep.entries[step.ordinal + 1].labelRes))
                    state.isEditing -> stringResource(R.string.mix_builder_save_mix)
                    else -> stringResource(R.string.mix_builder_make_mix)
                }
                Surface(
                    shape = RoundedCornerShape(36.dp),
                    color = TileWhite,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(36.dp))
                        .tvFocusRing(RoundedCornerShape(36.dp))
                        .clickable(role = Role.Button, onClick = if (last) onMake else onNext),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        if (covers.isNotEmpty()) {
                            Box(Modifier.width((40 + 22 * (covers.size - 1)).dp).height(40.dp)) {
                                covers.forEachIndexed { i, cover ->
                                    AsyncImage(
                                        model = cover,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .offset(x = (22 * i).dp)
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .border(2.dp, TileWhite, RoundedCornerShape(10.dp))
                                            .background(Color(0xFFDDDDE2)),
                                    )
                                }
                            }
                            Spacer(Modifier.width(14.dp))
                        } else {
                            Spacer(Modifier.width(6.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                color = OnWhite,
                                maxLines = 1,
                            )
                            Text(
                                text = sub,
                                style = MaterialTheme.typography.bodyMedium,
                                color = OnWhite.copy(alpha = 0.7f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(Icons.AutoMirrored.Filled.ArrowForward, null, tint = OnWhite, modifier = Modifier.padding(horizontal = 8.dp).size(24.dp))
                    }
                }
            }
        }
    }
}

// -- Sub-composables ------------------------------------------------------------------------------------

/** A line that introduces a question's answers, with an optional action at the right. */
@Composable
private fun PaneHeader(title: String, modifier: Modifier = Modifier, action: @Composable () -> Unit = {}) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .padding(bottom = 6.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        action()
    }
}

/** [items] laid out in rows of [columns] equal cells; the last row is padded so cells keep their width. */
@Composable
private fun <T> Grid(columns: Int, items: List<T>, cell: @Composable (T, Modifier) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items.chunked(columns).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { cell(it, Modifier.weight(1f)) }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** The Classic switch of a mix that was made with the first engine. */
@Composable
private fun ClassicRow(classic: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.mix_builder_classic_mix), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = MaterialTheme.colorScheme.onBackground)
            Text(
                text = stringResource(R.string.mix_builder_classic_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        StashSwitch(checked = classic, onCheckedChange = onChange)
    }
}

private fun genreLabel(tag: String): String = SPELLED[tag] ?: tag.replaceFirstChar { it.uppercase() }

/** Genre names that are not written as a capital and small letters. */
private val SPELLED = mapOf("idm" to "IDM", "r&b" to "R&B", "k-pop" to "K-pop")

/**
 * A tile with a ring and a tick when picked: the shape every question's answers share. It shows [cover] (or a few
 * [covers]) of the listener's own songs when there are some; without any it falls back to [tint]'s gradient, or
 * to the shared atmosphere colour when [tint] is null.
 */
@Composable
private fun PictureTile(
    selected: Boolean,
    onClick: () -> Unit,
    tint: TilePalette.Tint?,
    aspect: Float,
    modifier: Modifier = Modifier,
    cover: String? = null,
    covers: List<String> = emptyList(),
    content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    val art = covers.ifEmpty { listOfNotNull(cover) }
    Box(
        modifier = modifier
            .aspectRatio(aspect)
            .clip(shape)
            .then(
                when {
                    art.isNotEmpty() -> Modifier.background(MaterialTheme.colorScheme.surfaceVariant)
                    tint != null -> Modifier.background(Brush.verticalGradient(listOf(tint.top, tint.bottom)))
                    else -> Modifier.atmosphereBackground(MaterialTheme.colorScheme.secondary)
                },
            )
            // Before the border: over a picked tile's white one, not under it.
            .tvFocusRing(shape)
            .border(
                width = if (selected) 3.dp else 1.dp,
                color = if (selected) TileWhite else Color.White.copy(alpha = 0.08f),
                shape = shape,
            )
            .semantics { this.selected = selected }
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        if (art.isNotEmpty()) {
            Row(Modifier.fillMaxSize()) {
                art.forEach { url ->
                    AsyncImage(
                        model = url,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.weight(1f).fillMaxSize(),
                    )
                }
            }
            // Darkens toward the bottom so the label reads on any cover.
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.15f), Color.Black.copy(alpha = 0.8f)))),
            )
        }
        content()
        if (selected) TickBadge(Modifier.align(Alignment.TopEnd).padding(8.dp))
    }
}

/** The white circle with a tick that marks a pick. */
@Composable
private fun TickBadge(modifier: Modifier = Modifier, size: Int = 26) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(size.dp)
            .clip(CircleShape)
            .background(TileWhite),
    ) {
        Icon(Icons.Filled.Check, null, tint = OnWhite, modifier = Modifier.size((size - 8).dp))
    }
}

/** A genre the library has songs of, drawn from their covers (a flat tile when it has none). */
@Composable
private fun GenreTileCard(
    tile: GenreTile,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(18.dp)
    Box(
        modifier = modifier
            .aspectRatio(1f)
            .clip(shape)
            // A genre with no cover of yours takes the playing album's colour, as other art-less tiles do.
            .atmosphereBackground(MaterialTheme.colorScheme.secondary)
            // Before the border: over a picked tile's white one, not under it.
            .tvFocusRing(shape)
            .border(
                width = if (selected) 3.dp else 1.dp,
                color = if (selected) TileWhite else Color.White.copy(alpha = 0.08f),
                shape = shape,
            )
            .semantics { this.selected = selected }
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Row(Modifier.fillMaxSize()) {
            tile.covers.take(2).forEach { cover ->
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
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.15f), Color.Black.copy(alpha = 0.85f)))),
        )
        if (selected) TickBadge(Modifier.align(Alignment.TopEnd).padding(8.dp))
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(12.dp),
        ) {
            Text(
                text = genreLabel(tile.tag),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (tile.songs == 0) stringResource(R.string.mix_builder_tile_none)
                else pluralStringResource(R.plurals.mix_builder_tile_yours, tile.songs, tile.songs),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.75f),
                maxLines = 1,
            )
        }
    }
}

/**
 * One of the listener's songs, offered as a "sounds like" pick. Not [enabled] (five already picked): dimmed, as the
 * radio sheet dims a pick it can't take.
 */
@Composable
private fun SeedSongCard(
    song: SeedSong,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    // Not clipped: the round corner would cut the first letter of the artist's line.
    Column(
        modifier = modifier
            .tvFocusRingAround()
            .toggleable(value = selected, enabled = enabled, role = Role.Checkbox, onValueChange = { onClick() })
            .graphicsLayer { alpha = if (enabled) 1f else 0.4f },
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(
                    width = if (selected) 3.dp else 1.dp,
                    color = if (selected) TileWhite else Color.White.copy(alpha = 0.08f),
                    shape = shape,
                ),
        ) {
            AsyncImage(
                model = song.cover,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            if (selected) TickBadge(Modifier.align(Alignment.TopEnd).padding(6.dp), size = 28)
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
            .clip(RoundedCornerShape(26.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(26.dp))
            .padding(4.dp),
    ) {
        labels.forEachIndexed { i, label ->
            val on = i == selected
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .height(46.dp)
                    .tvFocusRing(RoundedCornerShape(22.dp))
                    .clip(RoundedCornerShape(22.dp))
                    .background(if (on) TileWhite else Color.Transparent)
                    .semantics { this.selected = on }
                    .clickable(role = Role.Tab) { onSelect(i) },
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (on) OnWhite else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * The way into Stash Bot ("Made for you": a playlist made from the listener's own listening) from a new mix. On
 * the first question a glass pill with the bot's face and "Ask Stash Bot"; from the second on, the face alone.
 * Looks 40 dp tall with a 48 dp touch area. Everything about the entry lives here, so it can be swapped in one place.
 */
@Composable
private fun AskStashBot(wide: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    val label = stringResource(R.string.mix_builder_ask_stash_bot)
    // The 48 dp touch area wraps the 40 dp look.
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .heightIn(min = 48.dp)
            .then(if (wide) Modifier else Modifier.width(48.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .height(40.dp)
                .clip(shape)
                .background(Color.White.copy(alpha = 0.14f))
                .padding(start = 5.dp, end = if (wide) 16.dp else 5.dp),
        ) {
            StashBotFace(mood = BotMood.Idle, size = 30.dp)
            if (wide) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                    color = Color.White,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun fieldColors() = TextFieldDefaults.colors(
    focusedContainerColor = Color.Transparent,
    unfocusedContainerColor = Color.Transparent,
    disabledContainerColor = Color.Transparent,
    focusedIndicatorColor = Color.Transparent,
    unfocusedIndicatorColor = Color.Transparent,
    cursorColor = MaterialTheme.colorScheme.primary,
    focusedTextColor = MaterialTheme.colorScheme.onBackground,
    unfocusedTextColor = MaterialTheme.colorScheme.onBackground,
)

/**
 * Glass selection chip used for the full genre list.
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
            .tvFocusRing(RoundedCornerShape(20.dp))
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(15.dp), tint = contentColor)
            }
            Text(text = label, style = MaterialTheme.typography.labelMedium, color = contentColor)
        }
    }
}
