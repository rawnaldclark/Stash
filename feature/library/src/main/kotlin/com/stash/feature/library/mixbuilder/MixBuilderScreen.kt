package com.stash.feature.library.mixbuilder

import android.content.res.Resources
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.data.mix.MixRecipeForm
import com.stash.core.data.mix.v2.Seed
import com.stash.core.ui.ambient.rememberReducedMotion
import com.stash.core.ui.components.StashSwitch
import com.stash.core.ui.components.record.GrooveFeel
import com.stash.core.ui.components.record.MixRecord
import com.stash.core.ui.components.record.grooveBands
import com.stash.core.ui.components.record.rememberCoverTones
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.components.tvFocusRingOf
import com.stash.core.ui.components.tvOverPage
import com.stash.core.ui.components.tvPage
import com.stash.core.ui.icons.BotMood
import com.stash.core.ui.icons.StashBotFace
import com.stash.core.ui.theme.StashMotion
import com.stash.feature.library.R
import com.stash.feature.library.record.ArtistRow
import com.stash.feature.library.record.Chip
import com.stash.feature.library.record.Cta
import com.stash.feature.library.record.Dusk
import com.stash.feature.library.record.IconBtn
import com.stash.feature.library.record.Ink
import com.stash.feature.library.record.KeyboardMakesRoom
import com.stash.feature.library.record.LeaveOutSheet
import com.stash.feature.library.record.OnStage
import com.stash.feature.library.record.Paper
import com.stash.feature.library.record.STAGE_MS
import com.stash.feature.library.record.Smoke
import com.stash.feature.library.record.Soft
import com.stash.feature.library.record.StageEasing
import com.stash.feature.library.record.Veil
import com.stash.feature.library.record.Wash
import com.stash.feature.library.record.bleed
import com.stash.feature.library.record.paper
import com.stash.feature.library.record.placeFor
import com.stash.feature.library.record.question
import com.stash.feature.library.record.textScale
import kotlinx.coroutines.delay

/** What the screen can ask of its view model. */
interface MixBuilderActions {
    fun setSay(text: String)
    fun toggleGenre(tag: String)
    fun toggleMood(key: String)
    fun setEra(startYear: Int?, endYear: Int?)
    fun tapDecade(start: Int)
    fun setSeedTab(tab: SeedTab)
    fun setSeedQuery(text: String)
    fun toggleSeed(seed: Seed)
    fun removeSeed(seed: Seed)
    fun setDiscoveryRatio(value: Float)
    fun fewer()
    fun more()
    fun loadArtists()
    fun toggleLeaveOut(artist: String)
    fun setClassic(classic: Boolean)
    fun setName(name: String)
    fun goTo(step: MixStep)
    fun next()
    fun back(): Boolean
    fun save()
    fun changeMade()
    fun playOrPause()
    fun shuffleMade()
    fun playMade(song: MadeSong)
}

/**
 * New mix: the mix as a record on top, one question under it (genre, feel, when, songs), each with Next and Skip. Every answer is
 * cut into the record at once: a colored groove for each song the listener has for it, a dark one for each still to be found, bent
 * the way the feel goes. Make it, and the same record starts to turn: the mix plays with its first songs, and the dark grooves light
 * up as the others come in. Editing a mix uses the same questions, with the mix's name over them.
 *
 * @param onMadeForYou Opens Stash Bot, with a line to start from when there is one: words the "say it" line couldn't place.
 */
@Composable
fun MixBuilderScreen(
    onBack: () -> Unit,
    onMadeForYou: (String) -> Unit = {},
    onOpenMix: (Long) -> Unit = {},
    onShareMix: (Long) -> Unit = {},
    viewModel: MixBuilderViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // An edited mix is saved: back to where it was opened from.
    LaunchedEffect(Unit) { viewModel.saved.collect { onBack() } }
    // Back goes to the previous question; on the first one, and from the mix once it is made, it leaves.
    BackHandler(enabled = state.made == null && state.step != MixStep.Genre) { viewModel.back() }
    MixBuilderPage(state, viewModel, onBack, onMadeForYou, onOpenMix, onShareMix)
}

/** The headline of each question. */
@StringRes
private fun questionOf(step: MixStep): Int = when (step) {
    MixStep.Genre -> R.string.mix_builder_q_genre
    MixStep.Feel -> R.string.mix_builder_q_feel
    MixStep.When -> R.string.mix_builder_q_when
    MixStep.Songs -> R.string.mix_builder_q_songs
}

/** The height each question needs for its words and answers with the button under them, larger with large [text]; the record gets the rest. */
private fun needOf(step: MixStep, text: Float): Dp = when (step) {
    MixStep.Genre -> 470.dp
    MixStep.Feel -> 530.dp
    MixStep.When -> 460.dp
    MixStep.Songs -> 618.dp
} * text.coerceAtLeast(1f)

@Composable
internal fun MixBuilderPage(
    state: MixBuilderUiState,
    actions: MixBuilderActions,
    onBack: () -> Unit,
    onMadeForYou: (String) -> Unit,
    onOpenMix: (Long) -> Unit,
    onShareMix: (Long) -> Unit,
) {
    KeyboardMakesRoom()
    val form = state.form
    val made = state.made
    val covers = state.recordCovers
    val tones = rememberCoverTones(covers)
    val colors = remember(tones, covers) { covers.mapNotNull { tones[it] } }
    val lit = if (covers.isNotEmpty() && colors.isEmpty()) 0 else state.lit // its covers are still being read
    val asked = remember(colors, lit, form.targetLength) { grooveBands(colors, lit.coerceAtMost(form.targetLength)) + List<Color?>(form.targetLength - lit) { null } }
    val coming = rememberMadeGrooves(made)

    var allGenres by rememberSaveable { mutableStateOf(false) }
    var leavingOut by rememberSaveable { mutableStateOf(false) }

    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds().background(Ink)) {
        val whole = maxHeight
        Wash(colors.take(2))
        Box(Modifier.fillMaxSize().imePadding()) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val asking = placeFor(maxWidth, maxHeight, needOf(state.step, textScale()))
                val place = if (made != null) madePlace(maxWidth, whole, empty = made.songs.isEmpty()) else asking
                val scroll = rememberScrollState()
                val list = rememberLazyListState()
                LaunchedEffect(state.step) { scroll.scrollTo(0) }
                // The record goes up with the page.
                val scrolled = {
                    if (made == null) scroll.value.toFloat()
                    else if (list.firstVisibleItemIndex > 0) 10_000f
                    else list.firstVisibleItemScrollOffset.toFloat()
                }
                OnStage(place, scrolled) { at ->
                    MixRecord(
                        grooves = coming ?: asked,
                        feel = GrooveFeel.of(made?.moods ?: form.moodKeys),
                        size = place.size,
                        modifier = at,
                        art = made?.songs?.firstNotNullOfOrNull { it.cover } ?: covers.firstOrNull(),
                        turning = made == null || made.playing || made.songs.isEmpty(),
                        turnSeconds = if (made != null) 10 else 18,
                    )
                }
                Dusk(place.words, alpha = if (made == null) 1f else .7f)

                val page = remember { FocusRequester() }
                if (made != null) {
                    Box(Modifier.tvPage(page)) { MadeMixPage(made, words = place.words, list = list, actions = actions, onOpen = onOpenMix, onShare = onShareMix) }
                } else {
                    // While a finger is on the years slider the page does not scroll: a drag along the slider is never exactly
                    // level, and the page was taking it.
                    var onYears by remember { mutableStateOf(false) }
                    val words by animateDpAsState(place.words, tween(if (rememberReducedMotion()) 0 else STAGE_MS, easing = StageEasing), label = "words")
                    Column(Modifier.fillMaxSize().tvPage(page).verticalScroll(scroll, enabled = !onYears).padding(horizontal = 16.dp)) {
                        Spacer(Modifier.height(words))
                        Kicker(state, actions)
                        AnimatedContent(
                            targetState = state.step, label = "question",
                            transitionSpec = {
                                (fadeIn(tween(StashMotion.SCREEN_SWAP_MS)) + slideInVertically(tween(420, easing = StashMotion.EaseEnter)) { it / 14 }) togetherWith fadeOut(tween(StashMotion.DUR_SHORT_MS))
                            },
                        ) { step ->
                            Column(Modifier.fillMaxWidth()) {
                                Text(stringResource(questionOf(step)), style = question(), color = Paper, modifier = Modifier.padding(top = 2.dp).semantics { heading() })
                                if (step == MixStep.Genre && !state.isEditing) SayLine(state, actions, onMadeForYou)
                                if (step != MixStep.Genre || state.isEditing) RecipeLine(state, onGo = actions::goTo)
                                if (state.wasClassic && step == MixStep.Genre) ClassicRow(form.classic, actions::setClassic)
                                when (step) {
                                    MixStep.Genre -> GenrePane(state, actions, onAll = { allGenres = true })
                                    MixStep.Feel -> FeelPane(state, actions)
                                    MixStep.When -> WhenPane(form, actions, onHold = { onYears = it })
                                    MixStep.Songs -> SongsPane(state, actions, onLeaveOut = { actions.loadArtists(); leavingOut = true })
                                }
                            }
                        }
                        Spacer(Modifier.navigationBarsPadding().height(118.dp))
                    }
                    Footer(state, Modifier.tvOverPage(page, FocusDirection.Up), onNext = actions::next, onMake = actions::save)
                }
                Veil { (scrolled() / 260f).coerceIn(0f, 1f) }
                TopBar(state, actions, onBack, onMadeForYou, Modifier.tvOverPage(page, FocusDirection.Down))
            }
        }
    }

    if (allGenres) AllGenresSheet(state.families, form.genreTags, actions::toggleGenre) { allGenres = false }
    if (leavingOut) {
        LeaveOutSheet(state.artists.map { ArtistRow(it.name, it.image) }, form.leaveOut, stringResource(R.string.record_leave_out_mix), onToggle = actions::toggleLeaveOut) { leavingOut = false }
    }
}

// -- On top ---------------------------------------------------------------------------------------------

@Composable
private fun TopBar(state: MixBuilderUiState, actions: MixBuilderActions, onBack: () -> Unit, onMadeForYou: (String) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().statusBarsPadding().padding(start = 8.dp, end = 16.dp, top = 6.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        IconBtn(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.library_back)) { if (state.made != null || !actions.back()) onBack() }
        Spacer(Modifier.weight(1f))
        if (state.made != null) {
            Chip(stringResource(R.string.mix_made_change_it), over = true, onClick = actions::changeMade)
            return@Row
        }
        // Ask Stash Bot: a pill on a new mix's first question, the face alone from the second on.
        if (!state.isEditing) AskStashBot(wide = state.step == MixStep.Genre) { onMadeForYou("") }
        // The shortcut past the questions left. A new mix's first question has the Stash Bot pill in its place.
        if (state.canSave && state.step != MixStep.Songs && !(state.step == MixStep.Genre && !state.isEditing)) {
            Chip(stringResource(if (state.isEditing) R.string.mix_builder_save else R.string.mix_builder_make_now), over = true, onClick = actions::save)
        }
    }
}

/**
 * The way into Stash Bot from a new mix: on the first question a pill with its face and "Ask Stash Bot", from the second on the face
 * alone. Looks 40 dp tall with a 48 dp touch area.
 */
@Composable
private fun AskStashBot(wide: Boolean, onClick: () -> Unit) {
    val label = stringResource(R.string.mix_builder_ask_stash_bot)
    val source = remember { MutableInteractionSource() }
    Box(
        Modifier.heightIn(min = 48.dp).clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.tvFocusRingOf(source, CircleShape).heightIn(min = 42.dp).clip(CircleShape).background(Smoke).padding(start = 6.dp, end = if (wide) 16.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StashBotFace(mood = BotMood.Idle, size = 31.dp)
            if (wide) Text(label, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 14.sp, letterSpacing = 0.sp), color = Paper, maxLines = 1)
        }
    }
}

/** "New mix", or the name of the mix being edited with a pen beside it, and how far along the questions are. */
@Composable
private fun Kicker(state: MixBuilderUiState, actions: MixBuilderActions) {
    var renaming by rememberSaveable { mutableStateOf(false) }
    val style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 13.sp, letterSpacing = 0.sp)
    Row(Modifier.fillMaxWidth().heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (state.isEditing && renaming) {
            LineField(state.form.name, actions::setName, state.form.displayName, style.copy(fontSize = 17.sp), Modifier.weight(1f), label = stringResource(R.string.mix_builder_cd_name)) { renaming = false }
            return@Row
        }
        Text(if (state.isEditing) state.form.displayName else stringResource(R.string.mix_builder_new_mix), style = style, color = Soft, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        if (state.isEditing) {
            val rename = stringResource(R.string.mix_builder_cd_rename)
            Box(Modifier.size(32.dp).tvFocusRing(CircleShape).clip(CircleShape).clickable(role = Role.Button, onClickLabel = rename) { renaming = true }.semantics { contentDescription = rename }, contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Edit, null, tint = Soft, modifier = Modifier.size(15.dp))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            MixStep.entries.forEach { s ->
                val wide by animateDpAsState(if (s == state.step) 34.dp else 22.dp, label = "dash")
                Box(Modifier.width(wide).height(3.dp).clip(CircleShape).background(if (s == state.step) Paper else if (s < state.step) paper(.55f) else paper(.22f)))
            }
        }
    }
}

// -- One box for both -----------------------------------------------------------------------------------

/**
 * The line to say a mix on. What it understands becomes picks as it is typed. Words it can't place are offered to Stash Bot, with
 * the whole line, once the typing stops: nothing is sent anywhere before the listener says so over there.
 */
@Composable
private fun SayLine(state: MixBuilderUiState, actions: MixBuilderActions, onMadeForYou: (String) -> Unit) {
    var settled by remember { mutableStateOf(state.say) }
    LaunchedEffect(state.say) { delay(SAY_SETTLES_MS); settled = state.say }
    LineField(
        state.say, actions::setSay, stringResource(R.string.mix_builder_say_placeholder), MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium, fontSize = 18.sp, letterSpacing = 0.sp),
        Modifier.fillMaxWidth().heightIn(min = 48.dp), label = stringResource(R.string.mix_builder_cd_say),
    )
    if (state.unknown.isNotEmpty() && settled == state.say) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 10.dp).tvFocusRing(RoundedCornerShape(18.dp)).clip(RoundedCornerShape(18.dp)).background(paper(.14f))
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.mix_builder_ask_stash_bot)) { onMadeForYou(state.say.trim()) }.padding(start = 10.dp, end = 14.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StashBotFace(mood = BotMood.Idle, size = 38.dp)
            val words = state.unknown.take(3).map { stringResource(R.string.mix_builder_quoted, it) }.joinToString(", ")
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.mix_builder_ask_instead), style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = 0.sp), color = Paper)
                Text(
                    stringResource(if (state.unknown.size > 3) R.string.mix_builder_cant_place_more else R.string.mix_builder_cant_place, words),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp, letterSpacing = 0.sp), color = Soft, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(Icons.AutoMirrored.Filled.ArrowForward, null, tint = Paper, modifier = Modifier.size(20.dp))
        }
    }
}

private const val SAY_SETTLES_MS = 700L

/** A line to type on, without a box round it. */
@Composable
internal fun LineField(value: String, onChange: (String) -> Unit, hint: String, style: TextStyle, modifier: Modifier = Modifier, label: String = hint, onDone: () -> Unit = {}) {
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    BasicTextField(
        value = value, onValueChange = onChange, singleLine = true, textStyle = style.copy(color = Paper), cursorBrush = SolidColor(Paper),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { keyboard?.hide(); onDone() }),
        modifier = modifier.tvFocusRingAround(above = 0.dp).semantics { contentDescription = label },
        decorationBox = { inner ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Text(hint, style = style, color = paper(.55f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                inner()
            }
        },
    )
}

// -- The recipe so far ----------------------------------------------------------------------------------

/** What the mix holds so far, a chip for each pick; a chip goes back to the question it answers. */
@Composable
private fun RecipeLine(state: MixBuilderUiState, onGo: (MixStep) -> Unit) {
    val form = state.form
    val resources = LocalResources.current
    val chips = buildList {
        form.genreTags.forEach { add(MixStep.Genre to genreLabel(it)) }
        form.moodKeys.forEach { add(MixStep.Feel to moodLabel(it)) }
        form.eraStartYear?.let { from -> add(MixStep.When to whenLabel(from, form.eraEndYear, resources)) }
        if (form.seeds.isNotEmpty() && !form.classic) add(MixStep.Songs to resources.getQuantityString(R.plurals.library_songs_count, form.seeds.size, form.seeds.size))
    }.filter { it.first != state.step }
    // Always as tall as one row of chips, so the page does not jump when the first pick is made.
    Row(Modifier.bleed(16.dp).heightIn(min = 54.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        chips.forEach { (step, label) -> Chip(label, height = 36.dp) { onGo(step) } }
    }
}

/** The Classic switch of a mix that was made with the first engine. */
@Composable
private fun ClassicRow(classic: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.mix_builder_classic_mix), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Paper)
            Text(stringResource(R.string.mix_builder_classic_desc), style = MaterialTheme.typography.bodyMedium, color = Soft)
        }
        StashSwitch(checked = classic, onCheckedChange = onChange)
    }
}

// -- The button -----------------------------------------------------------------------------------------

/**
 * The bottom of the screen: Skip while nothing is picked, then the white button that moves on and says how many of the listener's
 * songs fit. On the last question it makes the mix, or saves it.
 */
@Composable
private fun BoxScope.Footer(state: MixBuilderUiState, modifier: Modifier, onNext: () -> Unit, onMake: () -> Unit) {
    val form = state.form
    val last = state.step == MixStep.Songs
    Box(
        modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Brush.verticalGradient(0f to Color.Transparent, .42f to Ink.copy(alpha = .94f), 1f to Ink))
            .navigationBarsPadding().padding(start = 16.dp, end = 16.dp, top = 30.dp, bottom = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        when {
            !state.canSave && last -> Cta(stringResource(R.string.mix_builder_pick_anything), enabled = false) {}
            !state.canSave -> Cta(stringResource(R.string.mix_builder_skip), onClick = onNext)
            else -> Cta(
                label = if (!last) stringResource(R.string.mix_builder_next_step, stringResource(MixStep.entries[state.step.ordinal + 1].labelRes))
                else stringResource(if (state.isEditing) R.string.mix_builder_save_mix else R.string.mix_builder_make_mix),
                sub = fitWords(state, LocalResources.current), onClick = if (last) onMake else onNext,
            )
        }
    }
}

/** How many of the listener's songs the mix can take, in words. */
internal fun fitWords(state: MixBuilderUiState, resources: Resources): String {
    val fit = state.fit
    return when {
        state.form.classic -> resources.getString(R.string.mix_builder_fit_classic)
        fit == null -> resources.getString(R.string.mix_builder_fit_counting)
        fit.count == 0 && state.noLibrary -> resources.getString(R.string.mix_builder_fit_no_library)
        fit.count == 0 -> resources.getString(R.string.mix_builder_fit_none)
        else -> {
            val words = when (fit.mode) {
                FitMode.Both -> R.plurals.mix_builder_fit_both
                FitMode.Turns -> R.plurals.mix_builder_fit_turns
                FitMode.Plain -> R.plurals.mix_builder_fit_plain
            }
            resources.getQuantityString(words, fit.count, fit.count)
        }
    }
}

/** "Yours or new": label and the share of the mix that is new songs. */
internal val SHARES: List<Pair<Int, Float>> =
    listOf(R.string.mix_builder_share_mostly_yours to 0.25f, R.string.mix_builder_share_half_and_half to 0.5f, R.string.mix_builder_share_mostly_new to 0.85f)

/** The form a new mix starts from: the record is half colored, half still to be found. */
internal val NEW_MIX = MixRecipeForm(discoveryRatio = 0.5f)
