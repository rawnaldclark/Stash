package com.stash.feature.settings.equalizer

import android.view.HapticFeedbackConstants
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Contrast
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.media.equalizer.BitPerfectDac
import com.stash.core.media.equalizer.EqLooks
import com.stash.core.media.equalizer.EqMath
import com.stash.core.media.equalizer.Look
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.SongVolume
import com.stash.core.ui.components.LocalOpenSound
import com.stash.core.ui.components.LocalOpenVolumeBoost
import com.stash.core.ui.components.SheetNavigationBarUnscrimmed
import com.stash.core.ui.components.StashSwitch
import com.stash.core.ui.components.isTv
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvHoldOk
import com.stash.core.ui.components.tvHoldToStep
import com.stash.core.ui.components.tvOkKeys
import com.stash.core.ui.components.tvSliderNavigation
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.settings.R
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The Sound sheet's host, once for the app: provides [LocalOpenSound] and [LocalOpenVolumeBoost] to [content] and shows
 * the sheet over it when asked (from Now Playing, from Settings › Audio & Quality › Equalizer or Volume boost), and
 * "Use the equalizer on this DAC?" whenever a DAC that can play bit-perfect meets an equalizer that shapes the sound
 * for the first time.
 */
@Composable
fun SoundSheetHost(
    viewModel: SoundViewModel = hiltViewModel(),
    content: @Composable () -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    var atBoost by rememberSaveable { mutableStateOf(false) }
    val openSound = remember { { atBoost = false; open = true } }
    val openVolumeBoost = remember { { atBoost = true; open = true } }
    CompositionLocalProvider(LocalOpenSound provides openSound, LocalOpenVolumeBoost provides openVolumeBoost) { content() }
    if (open) SoundSheet(viewModel = viewModel, atBoost = atBoost, onDismiss = { open = false })
    val ask by viewModel.askDac.collectAsStateWithLifecycle()
    ask?.let { dac ->
        DacQuestionDialog(
            dac = dac,
            onUse = { viewModel.answerDac(dac, use = true) },
            onKeep = { viewModel.answerDac(dac, use = false) },
        )
    }
}

/**
 * The Sound sheet: the equalizer B ("the curve is the control"), under it the volume boost and the playing song's own
 * volume, over whatever is on screen. [atBoost]: opened for the boost, which a small phone has to scroll to.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SoundSheet(viewModel: SoundViewModel, onDismiss: () -> Unit, atBoost: Boolean = false) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val surface = MaterialTheme.colorScheme.surface
    val hairline = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
    val shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    val handle = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.24f)
    // A hold never outlives the sheet.
    DisposableEffect(Unit) { onDispose { viewModel.setComparing(false) } }
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = shape,
        containerColor = surface,
        dragHandle = {
            // Full width: the sheet's top edge (a hairline along the top and into its two corners, the mockup's
            // border-top), and the handle in the middle.
            Box(
                Modifier
                    .fillMaxWidth()
                    .drawBehind {
                        val r = 24.dp.toPx()
                        val half = 0.5.dp.toPx()
                        val edge = Path().apply {
                            moveTo(half, r)
                            arcTo(Rect(half, half, 2 * r, 2 * r), 180f, 90f, false)
                            lineTo(size.width - r, half)
                            arcTo(Rect(size.width - 2 * r, half, size.width - half, 2 * r), 270f, 90f, false)
                        }
                        drawPath(edge, hairline, style = Stroke(1.dp.toPx()))
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .padding(top = 8.dp, bottom = 4.dp)
                        .size(width = 36.dp, height = 4.dp)
                        .background(handle, RoundedCornerShape(2.dp)),
                )
            }
        },
        properties = sheetBarsFollow(surface),
    ) {
        SheetNavigationBarUnscrimmed()
        SoundSheetContent(
            state = state,
            actions = remember(viewModel) { SoundActions.of(viewModel) },
            atBoost = atBoost,
            onClose = {
                scope.launch { sheetState.hide() }.invokeOnCompletion { if (!sheetState.isVisible) onDismiss() }
            },
        )
    }
}

/** What the sheet's controls do. */
data class SoundActions(
    val setOn: (Boolean) -> Unit,
    val setBand: (Int, Double) -> Unit,
    val setBass: (Double) -> Unit,
    val setTreble: (Double) -> Unit,
    val pickLook: (String) -> Unit,
    val reset: () -> Unit,
    val saveLook: (String) -> Boolean,
    val renameLook: (String, String) -> Unit,
    val deleteLook: (String) -> Unit,
    val setComparing: (Boolean) -> Unit,
    val setBoost: (Float) -> Unit,
    val setSongVolume: (Long, Float) -> Unit,
) {
    companion object {
        fun of(vm: SoundViewModel) = SoundActions(
            setOn = vm::setOn,
            setBand = vm::setBand,
            setBass = vm::setBass,
            setTreble = vm::setTreble,
            pickLook = vm::pickLook,
            reset = vm::reset,
            saveLook = vm::saveLook,
            renameLook = vm::renameLook,
            deleteLook = vm::deleteLook,
            setComparing = vm::setComparing,
            setBoost = vm::setBoost,
            setSongVolume = vm::setSongVolume,
        )
    }
}

/** The sheet's content, its state handed in (what the Compose tests draw). */
@Composable
fun SoundSheetContent(
    state: SoundUiState,
    actions: SoundActions,
    onClose: () -> Unit,
    atBoost: Boolean = false,
) {
    val casting = state.castingTo != null
    val scroll = rememberScrollState()
    LaunchedEffect(atBoost) {
        // Laid out first: until then there is no end to scroll to.
        if (!atBoost) return@LaunchedEffect
        val end = snapshotFlow { scroll.maxValue }.first { it != Int.MAX_VALUE }
        scroll.animateScrollTo(end, tween(350, easing = FastOutSlowInEasing))
    }
    var naming by remember { mutableStateOf<LookNaming?>(null) }
    val sheetTitle = stringResource(R.string.sound_title)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { paneTitle = sheetTitle }
            .verticalScroll(scroll)
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Header(on = state.on, enabled = !casting, onToggle = actions.setOn, onClose = onClose)
        state.dac?.takeIf { !casting }?.let { DacLine(it, bitPerfect = !state.on) }
        if (casting) {
            CastingCard(state.castingTo.orEmpty())
        } else {
            LookChips(
                state = state,
                onPick = actions.pickLook,
                onRename = { naming = LookNaming.Rename(it) },
                onDelete = { actions.deleteLook(it.id) },
            )
        }
        CurveCard(
            state = state,
            enabled = !casting,
            onBand = actions.setBand,
        )
        if (!casting) {
            TruthRow(
                text = truthLine(state),
                others = truthLines(state),
                comparing = state.comparing,
                enabled = state.on,
                onCompare = actions.setComparing,
            )
        }
        ToneRows(state = state, enabled = !casting, onBass = actions.setBass, onTreble = actions.setTreble)
        ButtonsRow(
            state = state,
            enabled = !casting,
            onReset = actions.reset,
            onSave = { naming = if (state.canSave) LookNaming.Save else LookNaming.Full },
        )
        BoostPart(db = state.boostDb, out = state.boostOut, onChange = actions.setBoost)
        // A slider of its own for each song: a finger still on it when the next one starts lets go.
        state.song?.let { song ->
            key(song.id) { SongPart(song, reached = state.boostOut == null, onChange = { actions.setSongVolume(song.id, it) }) }
        }
    }
    when (val n = naming) {
        null -> Unit
        LookNaming.Full -> LooksFullDialog(onDismiss = { naming = null })
        LookNaming.Save -> LookNameDialog(
            title = stringResource(R.string.sound_save_title),
            confirm = stringResource(R.string.sound_save),
            initial = "",
            onConfirm = { name -> actions.saveLook(name); naming = null },
            onDismiss = { naming = null },
        )
        is LookNaming.Rename -> LookNameDialog(
            title = stringResource(R.string.sound_rename_title),
            confirm = stringResource(R.string.sound_rename),
            initial = n.look.name,
            onConfirm = { name -> actions.renameLook(n.look.id, name); naming = null },
            onDismiss = { naming = null },
        )
    }
}

private sealed interface LookNaming {
    data object Save : LookNaming
    data object Full : LookNaming
    data class Rename(val look: Look) : LookNaming
}

@Composable
private fun truthLine(state: SoundUiState): String = when {
    state.comparing -> stringResource(R.string.sound_comparing)
    !state.on && state.dac != null -> stringResource(R.string.sound_off_bit_perfect, state.dac.name)
    !state.on && (state.boostDb > 0f || (state.song?.db ?: 0f) != 0f) -> stringResource(R.string.sound_off_boosted)
    !state.on -> stringResource(R.string.sound_off)
    else -> "" // on: nothing is made quieter for the boosts (the spec of 12-17), so there is no line to say
}

/** Every line [truthLine] can come to while the sheet is open on this output: where they stand doesn't depend on which it is. */
@Composable
private fun truthLines(state: SoundUiState): List<String> = listOf(
    stringResource(R.string.sound_comparing),
    state.dac?.let { stringResource(R.string.sound_off_bit_perfect, it.name) } ?: stringResource(R.string.sound_off),
)

// ── Large text ───────────────────────────────────────────────────────────────────────────────────────────────────

/**
 * How wide the widest of [texts] is on one line, at the text size the phone is set to. The sheet's rows are the mockup's
 * while their words fit; where a word would be cut or broken, a row gives it more room or a line of its own.
 */
@Composable
private fun widest(texts: List<String>, style: TextStyle): Dp {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(measurer, density, texts, style) {
        with(density) { texts.maxOf { measurer.measure(it, style, softWrap = false, maxLines = 1).size.width }.toDp() }
    }
}

// ── Header ───────────────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun Header(on: Boolean, enabled: Boolean, onToggle: (Boolean) -> Unit, onClose: () -> Unit) {
    val title = stringResource(R.string.sound_title)
    val label = stringResource(R.string.settings_equalizer_title)
    val titleStyle = MaterialTheme.typography.headlineSmall.copy(letterSpacing = (-0.24).sp)
    val labelStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp)
    val titleText: @Composable (Modifier) -> Unit = { modifier ->
        Text(title, style = titleStyle, color = MaterialTheme.colorScheme.onSurface, modifier = modifier)
    }
    val labelText: @Composable (Modifier) -> Unit = { modifier ->
        Text(label, style = labelStyle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier)
    }
    val switch: @Composable () -> Unit = {
        StashSwitch(
            checked = on,
            onCheckedChange = onToggle,
            enabled = enabled,
            modifier = Modifier.padding(horizontal = 4.dp).semantics { contentDescription = label }.testTag("sound_switch"),
        )
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val row = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 8.dp)
        // The switch with its padding, the close button, the gaps between the four and the row's own padding.
        val rest = 60.dp + 44.dp + 12.dp + 24.dp
        if (widest(listOf(title), titleStyle) + widest(listOf(label), labelStyle) + rest <= maxWidth) {
            Row(row, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                titleText(Modifier.weight(1f))
                labelText(Modifier)
                switch()
                CloseButton(onClose)
            }
        } else {
            Column {
                Row(row, verticalAlignment = Alignment.CenterVertically) {
                    titleText(Modifier.weight(1f))
                    CloseButton(onClose)
                }
                Row(row, verticalAlignment = Alignment.CenterVertically) {
                    labelText(Modifier.weight(1f))
                    switch()
                }
            }
        }
    }
}

@Composable
private fun CloseButton(onClose: () -> Unit) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .tvFocusRing(CircleShape)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
            .clickable(role = Role.Button, onClick = onClose),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Rounded.Close,
            contentDescription = stringResource(R.string.sound_close),
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** "FiiO KA3 (USB DAC) · Bit-perfect": where the music goes, and whether the equalizer takes bit-perfect from it. */
@Composable
private fun DacLine(dac: BitPerfectDac, bitPerfect: Boolean) {
    val small = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp)
    val name = stringResource(R.string.sound_dac_line, dac.name)
    val verdict = stringResource(if (bitPerfect) R.string.sound_bit_perfect else R.string.sound_not_bit_perfect)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    BoxWithConstraints(Modifier.padding(horizontal = 16.dp).fillMaxWidth().offset(y = (-6).dp)) {
        // The icon, the dot and the gaps between the four.
        val beside = widest(listOf(name), small) + widest(listOf(verdict), small.copy(fontWeight = FontWeight.Medium)) + 14.dp + 8.dp + 24.dp <= maxWidth
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.Usb, contentDescription = null, tint = muted, modifier = Modifier.size(14.dp))
            val said: @Composable () -> Unit = {
                Text(
                    text = verdict,
                    style = small.copy(fontWeight = FontWeight.Medium),
                    color = if (bitPerfect) StashTheme.extendedColors.success else MaterialTheme.colorScheme.primary,
                )
            }
            if (beside) {
                Text(name, style = small, color = muted)
                Text("·", style = small, color = muted)
                said()
            } else {
                Column {
                    Text(name, style = small, color = muted)
                    said()
                }
            }
        }
    }
}

/** "Casting to Living room TV": the equalizer can't change a cast. */
@Composable
private fun CastingCard(device: String) {
    val primary = MaterialTheme.colorScheme.primary
    Row(
        modifier = Modifier
            .padding(horizontal = 16.dp)
            .fillMaxWidth()
            .heightIn(min = 88.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(primary.copy(alpha = 0.16f))
            .border(1.dp, primary.copy(alpha = 0.3f), RoundedCornerShape(18.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(36.dp).clip(CircleShape).background(primary.copy(alpha = 0.24f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Cast, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(18.dp))
        }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                stringResource(R.string.sound_cast_title, device),
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                stringResource(R.string.sound_cast_body),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.82f),
            )
        }
    }
}

// ── Looks ────────────────────────────────────────────────────────────────────────────────────────────────────────

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LookChips(state: SoundUiState, onPick: (String) -> Unit, onRename: (Look) -> Unit, onDelete: (Look) -> Unit) {
    val groupLabel = stringResource(R.string.sound_looks)
    // The chosen chip comes into view (a saved look sits past the built-in ones): on opening, and as it changes.
    val list = rememberLazyListState()
    val chosen = state.look?.let { id ->
        EqLooks.builtIn.indexOfFirst { it.id == id }.takeIf { it >= 0 }
            ?: state.savedLooks.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.plus(EqLooks.builtIn.size)
    }
    LaunchedEffect(chosen) {
        val i = chosen ?: return@LaunchedEffect
        val info = list.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == i }
        val start = info.viewportStartOffset + info.beforeContentPadding
        val end = info.viewportEndOffset - info.afterContentPadding
        when {
            item == null -> list.animateScrollToItem(i)
            item.offset + item.size > end -> list.animateScrollBy((item.offset + item.size - end).toFloat())
            item.offset < start -> list.animateScrollBy((item.offset - start).toFloat())
        }
    }
    LazyRow(
        state = list,
        modifier = Modifier.fillMaxWidth().height(44.dp).semantics { contentDescription = groupLabel },
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(EqLooks.builtIn, key = { it.id }) { look ->
            LookChip(name = builtInName(look), selected = state.look == look.id, onClick = { onPick(look.id) }, tag = "look_" + look.id)
        }
        items(state.savedLooks, key = { "saved:" + it.id }) { look ->
            var menu by remember { mutableStateOf(false) }
            Box {
                LookChip(
                    name = look.name,
                    selected = state.look == look.id,
                    onClick = { onPick(look.id) },
                    onLongClick = { menu = true },
                    tag = "look_" + look.id,
                )
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, modifier = Modifier.tvOkKeys()) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.sound_rename)) }, onClick = { menu = false; onRename(look) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.sound_delete)) }, onClick = { menu = false; onDelete(look) })
                }
            }
        }
    }
}

@Composable
private fun builtInName(look: Look): String = when (look.id) {
    "flat" -> stringResource(R.string.sound_look_flat)
    "bass" -> stringResource(R.string.sound_look_bass)
    "warm" -> stringResource(R.string.sound_look_warm)
    "bright" -> stringResource(R.string.sound_look_bright)
    "vocal" -> stringResource(R.string.sound_look_vocal)
    "quiet" -> stringResource(R.string.sound_look_quiet)
    else -> look.name
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LookChip(name: String, selected: Boolean, onClick: () -> Unit, onLongClick: (() -> Unit)? = null, tag: String) {
    val primary = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier = Modifier
            .height(44.dp)
            .tvFocusRing(shape)
            .clip(shape)
            .background(if (selected) primary.copy(alpha = 0.2f) else onSurface.copy(alpha = 0.04f))
            .border(1.dp, if (selected) primary.copy(alpha = 0.75f) else onSurface.copy(alpha = 0.1f), shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick, role = Role.Button)
            .semantics { this.selected = selected }
            .testTag(tag)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(name, style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium), color = onSurface, maxLines = 1)
    }
}

// ── The curve ────────────────────────────────────────────────────────────────────────────────────────────────────

/** The curve card's geometry (the mockup's, in dp), but for what makes way for its labels ([PlotLabels]). */
private object Plot {
    val HEIGHT = 232.dp

    /** 0 dB's line, from the plot's top, and the dB a dp is. */
    val ZERO = 116.dp
    val PER_12_DB = 104.dp

    /** From a band's middle to the bubble beside it on a TV: half the band, its ring and a little air. */
    val CLEAR_OF_RING = 22.dp

    /** How many points the curve is drawn through, 20 Hz to 20 kHz. */
    const val POINTS = 140
}

/** A band's step, in dB: a TV remote's press, and TalkBack's. */
private const val BAND_STEP = 0.5

/**
 * The card's labels, and the room the plot leaves them. At the ordinary text size they are the mockup's: one line above
 * the bands, one below, the dB scale in 20 dp at the left. With larger text the scale gets the width it needs, and the
 * bands' labels stand on two lines, every other band on each, so that none lies over the next.
 */
private class PlotLabels(
    /** Lines above the bands, and as many below. */
    val lines: Int,
    /** How large the labels are drawn, of the size the phone asks for: less than 1 only where that size can't fit. */
    val size: Float,
    /** One line's height. */
    val line: Dp,
    /** The dB scale's width, at the card's left. */
    val scale: Dp,
    /** From the plot to the card's right edge. */
    val right: Dp,
) {
    val left: Dp get() = scale + 6.dp

    /** From the card's top to the plot, to the frequencies under it, and to the card's end. */
    val top: Dp get() = 8.dp + line * lines + 4.dp
    val below: Dp get() = top + Plot.HEIGHT + 6.dp
    val card: Dp get() = below + line * lines + 12.dp
}

@Composable
private fun plotLabels(width: Dp, value: TextStyle, axis: TextStyle, scale: TextStyle, units: List<String>): PlotLabels {
    val density = LocalDensity.current
    val scaleWidth = maxOf(20.dp, widest(SCALE.map { it.second }, scale), widest(units, axis))
    val longest = maxOf(widest(HZ_LABELS, axis), widest(listOf("−10.5", "−12.5", "+10.5"), value)) + 2.dp
    val line = with(density) { 16.sp.toDp() }
    // The octaves are evenly apart: a band's label has this share of the plot's width to itself.
    val apart = across(EqMath.BAND_HZ[1]) - across(EqMath.BAND_HZ[0])
    val plot = width - scaleWidth - 6.dp
    val onOne = when {
        density.fontScale <= 1f -> 1f
        else -> minOf(1f, (plot - 6.dp) * apart / longest)
    }
    if (onOne >= 0.85f) return PlotLabels(1, onOne, line * onOne, scaleWidth, right = 6.dp)
    // The last band's label is wider than what is right of its rail: the plot ends earlier.
    val right = maxOf(6.dp, longest / 2 - (plot - 6.dp) * (1f - across(EqMath.BAND_HZ[9])))
    val onTwo = minOf(1f, (plot - right) * (apart * 2) / longest)
    return PlotLabels(2, onTwo, line * onTwo, scaleWidth, right)
}

/** The dB scale at the card's left. */
private val SCALE = listOf(12 to "+12", 6 to "+6", 0 to "0", -6 to "−6", -12 to "−12")

/** The band labels under the curve: 31, 62, 125, 250, 500, 1k, 2k, 4k, 8k, 16k. */
private val HZ_LABELS = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")

/** Where [hz] sits across the plot, 0 at 20 Hz to 1 at 20 kHz. */
private fun across(hz: Double): Float = (log10(hz / 20.0) / 3.0).toFloat()

/** The curve as heard: at [Plot.POINTS] points from 20 Hz to 20 kHz and at the ten centres. All 0 when off. */
private class Curve(val points: FloatArray, val atBands: FloatArray)

private fun curveOf(on: Boolean, bands: List<Double>, bass: Double, treble: Double): Curve {
    if (!on) return Curve(FloatArray(Plot.POINTS), FloatArray(10))
    val filters = EqMath.filtersOf(EqMath.solve(bands.toDoubleArray()), bass, treble)
    val points = FloatArray(Plot.POINTS) { k ->
        val hz = 20.0 * 1000.0.pow(k / (Plot.POINTS - 1.0))
        EqMath.responseDb(filters, hz, EqMath.SOLVE_RATE).toFloat()
    }
    val atBands = FloatArray(10) { EqMath.responseDb(filters, EqMath.BAND_HZ[it], EqMath.SOLVE_RATE).toFloat() }
    return Curve(points, atBands)
}

/** What Bass and Treble alone add at band [i]'s centre: a drag sets the band so the sum is under the finger. */
private fun toneAt(i: Int, bass: Double, treble: Double): Double {
    if (bass == 0.0 && treble == 0.0) return 0.0
    val tone = EqMath.filtersOf(DoubleArray(10), bass, treble)
    return EqMath.responseDb(tone, EqMath.BAND_HZ[i], EqMath.SOLVE_RATE)
}

/** Band [i] as said and shown in its bubble: "125 Hz", "1 kHz". */
@Composable
private fun bandName(i: Int): String =
    if (i < 5) stringResource(R.string.sound_band_hz, HZ_LABELS[i])
    else stringResource(R.string.sound_band_khz, HZ_LABELS[i].removeSuffix("k"))

/** "+2", "+2.4", "−0.5", "0": a sign and one decimal where needed. */
internal fun formatDb(db: Double): String {
    val tenths = (db * 10.0).roundToInt()
    if (tenths == 0) return "0"
    val sign = if (tenths > 0) "+" else "−"
    val a = abs(tenths)
    return sign + if (a % 10 == 0) "${a / 10}" else "${a / 10}.${a % 10}"
}

/**
 * [target], moved to over 350 ms when it changes (a look, Reset, the switch), or at once while [snap] (a finger on a
 * band: the curve stays under it).
 */
@Composable
private fun animatedValues(target: FloatArray, snap: Boolean): FloatArray {
    val from = remember { mutableStateOf(target) }
    val to = remember { mutableStateOf(target) }
    val t = remember { Animatable(1f) }
    LaunchedEffect(target) {
        val now = lerp(from.value, to.value, t.value)
        to.value = target
        if (snap) {
            from.value = target
            t.snapTo(1f)
        } else {
            from.value = now
            t.snapTo(0f)
            t.animateTo(1f, tween(350, easing = FastOutSlowInEasing))
        }
    }
    return if (snap) target else lerp(from.value, to.value, t.value)
}

private fun lerp(a: FloatArray, b: FloatArray, t: Float): FloatArray =
    if (t >= 1f || a === b) b else FloatArray(b.size) { a.getOrElse(it) { 0f } + (b[it] - a.getOrElse(it) { 0f }) * t }

@Composable
private fun CurveCard(state: SoundUiState, enabled: Boolean, onBand: (Int, Double) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val primary = scheme.primary
    val onSurface = scheme.onSurface
    val muted = scheme.onSurfaceVariant
    val density = LocalDensity.current
    val view = LocalView.current
    var active by remember { mutableStateOf<Int?>(null) }
    val curve = remember(state.on, state.bands, state.bass, state.treble) { curveOf(state.on, state.bands, state.bass, state.treble) }
    val points = animatedValues(curve.points, snap = active != null)
    val atBands = animatedValues(curve.atBands, snap = active != null)
    val lineAlpha by animateFloatAsState(if (state.comparing) 0.28f else 1f, tween(200), label = "line")
    val flatAlpha by animateFloatAsState(if (state.comparing) 1f else 0f, tween(200), label = "flat")
    val latest by rememberUpdatedState(state)
    val latestOnBand by rememberUpdatedState(onBand)
    val shape = RoundedCornerShape(18.dp)
    // The resting handles' ring: the accent a little lighter, as the mockup's #A78BFA is to #8B5CF6.
    val handleRing = androidx.compose.ui.graphics.lerp(primary, Color.White, 0.3f)
    val bandNames = List(10) { bandName(it) }
    val dbText = List(10) { stringResource(R.string.sound_db, formatDb(state.bands[it])) }
    val numbers = MaterialTheme.typography.titleSmall.fontFamily
    val small = MaterialTheme.typography.labelSmall
    val dbUnit = stringResource(R.string.sound_axis_db)
    val hzUnit = stringResource(R.string.sound_axis_hz)
    BoxWithConstraints(
        modifier = Modifier
            .padding(horizontal = 16.dp)
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.35f)
            .clip(shape)
            .background(onSurface.copy(alpha = 0.03f))
            .border(1.dp, onSurface.copy(alpha = 0.06f), shape)
            .testTag("sound_curve"),
    ) {
        val width = maxWidth
        val labels = plotLabels(
            width = width,
            value = small.copy(fontFamily = numbers, fontSize = 11.sp, fontWeight = FontWeight.Bold),
            axis = small.copy(fontSize = 11.sp),
            scale = small.copy(fontFamily = numbers, fontSize = 11.sp),
            units = listOf(dbUnit, hzUnit),
        )
        // Letters, lines and the space between letters, all smaller by the same.
        val sized = small.copy(fontSize = 11.sp * labels.size, lineHeight = 16.sp * labels.size, letterSpacing = small.letterSpacing * labels.size)
        val top = labels.top
        val plotWidth = width - labels.left - labels.right
        val bandX = List(10) { labels.left + plotWidth * across(EqMath.BAND_HZ[it]) }
        fun yOf(db: Float): Dp = top + Plot.ZERO - Plot.PER_12_DB * (db.coerceIn(-12.5f, 12.5f) / 12f)

        Spacer(Modifier.height(labels.card))

        // The numbers above the bands: what each plays at its centre (Bass and Treble included).
        AxisRow(top = 8.dp, unit = dbUnit, xs = bandX, labels = labels, style = sized) { i ->
            val a = active == i
            Text(
                formatDb(atBands[i].toDouble()),
                style = sized.copy(fontFamily = numbers, fontWeight = if (a) FontWeight.Bold else FontWeight.Medium),
                color = when {
                    a -> onSurface
                    abs(atBands[i]) < 0.05f -> muted
                    else -> onSurface.copy(alpha = 0.92f)
                },
                maxLines = 1,
            )
        }

        Canvas(
            modifier = Modifier
                .offset(y = top)
                .fillMaxWidth()
                .height(Plot.HEIGHT)
                .pointerInput(enabled, bandX) {
                    if (!enabled) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val xs = bandX.map { with(density) { it.toPx() } }
                        val i = xs.indices.minBy { abs(xs[it] - down.position.x) }
                        var last = latest.bands[i]
                        fun put(y: Float) {
                            val s = latest
                            val zero = with(density) { Plot.ZERO.toPx() }
                            val per12 = with(density) { Plot.PER_12_DB.toPx() }
                            val want = (zero - y) / per12 * 12.0
                            val v = EqMath.toStep(want - toneAt(i, s.bass, s.treble)).coerceIn(-12.0, 12.0)
                            if (v != last) {
                                if (v == 0.0 && last != 0.0) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                last = v
                                latestOnBand(i, v)
                            }
                        }
                        active = i
                        put(down.position.y)
                        down.consume()
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            put(change.position.y)
                            change.consume()
                        }
                        active = null
                    }
                },
        ) {
            val left = labels.left.toPx()
            val right = size.width - labels.right.toPx()
            val zero = Plot.ZERO.toPx()
            val per12 = Plot.PER_12_DB.toPx()
            val grid = onSurface.copy(alpha = 0.06f)
            for (db in floatArrayOf(12f, 6f, -6f, -12f)) {
                val y = zero - per12 * db / 12f
                drawLine(grid, Offset(left, y), Offset(right, y), 1.dp.toPx())
            }
            for (x in bandX) drawLine(onSurface.copy(alpha = 0.05f), Offset(x.toPx(), zero - per12), Offset(x.toPx(), zero + per12), 1.dp.toPx())
            drawLine(
                onSurface.copy(alpha = 0.24f), Offset(left, zero), Offset(right, zero), 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx())),
            )
            val line = Path()
            for (k in points.indices) {
                val x = left + (right - left) * k / (points.size - 1)
                val y = zero - per12 * (points[k].coerceIn(-13f, 13f) / 12f)
                if (k == 0) line.moveTo(x, y) else line.lineTo(x, y)
            }
            val area = Path().apply {
                addPath(line)
                lineTo(right, zero)
                lineTo(left, zero)
                close()
            }
            drawPath(area, primary.copy(alpha = 0.16f * lineAlpha))
            drawPath(line, primary.copy(alpha = lineAlpha), style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            if (flatAlpha > 0f) drawLine(onSurface.copy(alpha = flatAlpha), Offset(left, zero), Offset(right, zero), 2.dp.toPx())
            // The handles: on the curve at each centre; the one under the finger larger, filled, with a glow.
            val handleAlpha = if (latest.comparing) 0.3f else 1f
            for (i in 0 until 10) {
                val c = Offset(bandX[i].toPx(), zero - per12 * (atBands[i].coerceIn(-12.5f, 12.5f) / 12f))
                if (active == i) {
                    drawCircle(primary.copy(alpha = 0.28f * handleAlpha), radius = 11.dp.toPx() + 6.dp.toPx(), center = c)
                    drawCircle(primary.copy(alpha = handleAlpha), radius = 11.dp.toPx(), center = c)
                    drawCircle(onSurface.copy(alpha = handleAlpha), radius = 11.dp.toPx() - 1.25.dp.toPx(), center = c, style = Stroke(2.5.dp.toPx()))
                } else {
                    drawCircle(scheme.surface.copy(alpha = handleAlpha), radius = 8.dp.toPx(), center = c)
                    drawCircle(handleRing.copy(alpha = handleAlpha), radius = 8.dp.toPx() - 1.25.dp.toPx(), center = c, style = Stroke(2.5.dp.toPx()))
                }
            }
        }

        // The dB scale, at the left.
        val scaleLine = 14.sp * labels.size
        val halfLine = with(density) { scaleLine.toDp() } / 2
        for ((db, label) in SCALE) {
            Text(
                label,
                style = sized.copy(fontFamily = numbers, lineHeight = scaleLine),
                color = muted,
                textAlign = TextAlign.End,
                modifier = Modifier.width(labels.scale).offset(y = yOf(db.toFloat()) - halfLine),
            )
        }

        // The bands as TalkBack sliders: each its own node over its rail, adjustable by half a dB.
        for (i in 0 until 10) {
            val v = state.bands[i]
            Box(
                Modifier
                    .offset(x = bandX[i] - 16.dp, y = top)
                    .size(32.dp, Plot.HEIGHT)
                    .semantics {
                        contentDescription = bandNames[i]
                        stateDescription = dbText[i]
                        progressBarRangeInfo = ProgressBarRangeInfo(v.toFloat(), -12f..12f, steps = 47)
                        if (enabled) setProgress { target -> latestOnBand(i, target.toDouble()); true } else disabled()
                    }
                    // A TV's remote: OK takes hold of the band, up and down move it, OK lets go. The bubble shows which one.
                    .then(
                        if (!enabled || !isTv()) Modifier else Modifier
                            .onFocusChanged { if (it.isFocused) active = i else if (active == i) active = null }
                            .tvHoldToStep { latestOnBand(i, EqMath.toStep(latest.bands[i] - it * BAND_STEP).coerceIn(-12.0, 12.0)) },
                    )
                    .testTag("sound_band_$i"),
            )
        }

        // The bubble over the finger: the value and the band. A TV has a ring round the band instead: beside that.
        val tv = isTv()
        active?.let { i ->
            Bubble(
                value = stringResource(R.string.sound_db, formatDb(atBands[i].toDouble())),
                band = bandNames[i],
                centerX = if (tv) bandX[i] else bandX[i].coerceIn(40.dp, width - 40.dp),
                handleY = yOf(atBands[i]),
                plotTop = top,
                beside = if (tv) Plot.CLEAR_OF_RING else null,
            )
        }

        AxisRow(top = labels.below, unit = hzUnit, xs = bandX, labels = labels, style = sized) { i ->
            Text(HZ_LABELS[i], style = sized, color = muted, maxLines = 1)
        }

        if (state.comparing) {
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(horizontal = labels.left) // clear of the dB scale
                    .offset(y = top + 12.dp)
                    .clip(CircleShape)
                    .background(StashTheme.extendedColors.elevatedSurface.copy(alpha = 0.92f))
                    .border(1.dp, onSurface.copy(alpha = 0.14f), CircleShape)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text(
                    stringResource(R.string.sound_compare_pill),
                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                    color = onSurface,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * Labels each centred on its x, on [PlotLabels.lines] lines (every other one on each), with [unit] at the left edge of the
 * last line, right-aligned over the dB scale.
 */
@Composable
private fun AxisRow(top: Dp, unit: String, xs: List<Dp>, labels: PlotLabels, style: TextStyle, label: @Composable (Int) -> Unit) {
    Layout(
        modifier = Modifier.offset(y = top).fillMaxWidth().height(labels.line * labels.lines),
        content = {
            Text(unit, style = style, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            for (i in xs.indices) Box { label(i) }
        },
    ) { measurables, constraints ->
        val placeables = measurables.map { it.measure(Constraints(maxWidth = constraints.maxWidth)) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            fun lineTop(line: Int) = (labels.line * line).roundToPx()
            placeables[0].place(labels.scale.roundToPx() - placeables[0].width, lineTop(labels.lines - 1))
            for (i in xs.indices) {
                val p = placeables[i + 1]
                val x = xs[i].roundToPx() - p.width / 2
                p.place(x.coerceIn(0, maxOf(0, constraints.maxWidth - p.width)), lineTop(i % labels.lines))
            }
        }
    }
}

/**
 * The value and the band over the finger, whole on the card: above the handle at [handleY], or below it near the top. With
 * [beside], that far right of [centerX], or left of it where the card ends.
 */
@Composable
private fun Bubble(value: String, band: String, centerX: Dp, handleY: Dp, plotTop: Dp, beside: Dp?) {
    Layout(
        content = {
            Column(
                modifier = Modifier
                    .testTag("sound_bubble")
                    .clip(RoundedCornerShape(10.dp))
                    .background(StashTheme.extendedColors.elevatedSurface)
                    .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(value, style = MaterialTheme.typography.titleSmall.copy(fontSize = 15.sp, lineHeight = 18.sp, fontWeight = FontWeight.Bold), color = MaterialTheme.colorScheme.onSurface)
                Text(band, style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, lineHeight = 14.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
    ) { measurables, constraints ->
        val p = measurables.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        val handle = handleY.roundToPx()
        val above = handle - plotTop.roundToPx() > p.height + 20.dp.roundToPx()
        val edge = 4.dp.roundToPx()
        val x = centerX.roundToPx()
        val gap = beside?.roundToPx()
        layout(constraints.maxWidth, p.height) {
            p.place(
                x = when {
                    gap == null -> (x - p.width / 2).coerceIn(edge, maxOf(edge, constraints.maxWidth - p.width - edge))
                    x + gap + p.width <= constraints.maxWidth -> x + gap
                    else -> x - gap - p.width
                },
                y = if (above) handle - p.height - 16.dp.roundToPx() else handle + 20.dp.roundToPx(),
            )
        }
    }
}

// ── Compare, tone, buttons ───────────────────────────────────────────────────────────────────────────────────────

/**
 * What the sheet has to say of the equalizer ([text]; [others]: every line that can stand there) beside "Hold to compare",
 * or under it where the room beside it would break a word. The button never moves: a finger holds it while the line changes.
 */
@Composable
private fun TruthRow(text: String, others: List<String>, comparing: Boolean, enabled: Boolean, onCompare: (Boolean) -> Unit) {
    val style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp)
    val buttonStyle = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium)
    val line: @Composable (Modifier) -> Unit = { modifier ->
        Text(text, style = style, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier.testTag("sound_truth"))
    }
    BoxWithConstraints(Modifier.padding(horizontal = 16.dp).fillMaxWidth()) {
        // The button with its icon and padding, and the gap before it.
        val button = widest(listOf(stringResource(R.string.sound_compare)), buttonStyle) + 58.dp + 12.dp
        if (widest(others.flatMap { it.split(' ') }, style) <= maxWidth - button) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                line(Modifier.weight(1f).heightIn(min = 44.dp).wrapContentHeight())
                CompareButton(buttonStyle, comparing, enabled, onCompare)
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CompareButton(buttonStyle, comparing, enabled, onCompare)
                if (text.isNotEmpty()) line(Modifier)
            }
        }
    }
}

@Composable
private fun CompareButton(style: TextStyle, comparing: Boolean, enabled: Boolean, onCompare: (Boolean) -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val comparingState = stringResource(R.string.sound_comparing_state)
    val latest by rememberUpdatedState(onCompare)
    Row(
        modifier = Modifier
            .heightIn(min = 44.dp)
            .alpha(if (enabled) 1f else 0.4f)
            .clip(CircleShape)
            .background(if (comparing) primary.copy(alpha = 0.24f) else onSurface.copy(alpha = 0.05f))
            .border(1.dp, if (comparing) primary else onSurface.copy(alpha = 0.14f), CircleShape)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(onPress = {
                    latest(true)
                    try {
                        tryAwaitRelease()
                    } finally {
                        latest(false)
                    }
                })
            }
            .then(if (enabled) Modifier.tvHoldOk(CircleShape) { latest(it) } else Modifier)
            .semantics {
                role = Role.Button
                if (comparing) stateDescription = comparingState
                if (!enabled) disabled()
            }
            .testTag("sound_compare")
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Rounded.Contrast, contentDescription = null, tint = onSurface, modifier = Modifier.size(18.dp))
        Text(stringResource(R.string.sound_compare), style = style, color = onSurface)
    }
}

/**
 * Bass and Treble: name, slider, value. The two columns of words are as wide in both rows, wider with larger text; where
 * that leaves the sliders too short, each slider goes under its name and value, over the whole width.
 */
@Composable
private fun ToneRows(state: SoundUiState, enabled: Boolean, onBass: (Double) -> Unit, onTreble: (Double) -> Unit) {
    val bass = stringResource(R.string.sound_bass)
    val treble = stringResource(R.string.sound_treble)
    val nameStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium)
    val valueStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = MaterialTheme.typography.titleSmall.fontFamily, fontSize = 14.sp)
    BoxWithConstraints(Modifier.alpha(if (enabled) 1f else 0.4f).padding(horizontal = 16.dp).fillMaxWidth()) {
        val names = maxOf(52.dp, widest(listOf(bass, treble), nameStyle))
        val values = maxOf(56.dp, widest(listOf(stringResource(R.string.sound_db, "−5.5")), valueStyle))
        val beside = maxWidth - names - values - 24.dp >= 150.dp
        Column {
            for ((name, db, onChange) in listOf(Triple(bass, state.bass, onBass), Triple(treble, state.treble, onTreble))) {
                val said: @Composable (Modifier) -> Unit = { Text(name, style = nameStyle, color = MaterialTheme.colorScheme.onSurface, modifier = it) }
                val value: @Composable (Modifier) -> Unit = {
                    Text(
                        stringResource(R.string.sound_db, formatDb(db)),
                        style = valueStyle,
                        color = if (db != 0.0) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        modifier = it,
                    )
                }
                if (beside) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        said(Modifier.width(names))
                        ToneSlider(name, db, enabled, onChange, Modifier.weight(1f))
                        value(Modifier.width(values))
                    }
                } else {
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        said(Modifier.weight(1f))
                        value(Modifier)
                    }
                    ToneSlider(name, db, enabled, onChange, Modifier.fillMaxWidth().height(44.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToneSlider(name: String, db: Double, enabled: Boolean, onChange: (Double) -> Unit, modifier: Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val valueText = stringResource(R.string.sound_db, formatDb(db))
    Slider(
        value = db.toFloat(),
        onValueChange = { onChange(EqMath.toStep(it.toDouble())) },
        valueRange = -6f..6f,
        steps = 23,
        enabled = enabled,
        modifier = modifier
            .tvSliderNavigation()
            .semantics {
                contentDescription = name
                stateDescription = valueText
            }
            .testTag("sound_tone_$name"),
        thumb = {
            Box(Modifier.size(16.dp).clip(CircleShape).background(onSurface))
        },
        track = { s: SliderState -> ToneTrack(s.value / 6f, primary, onSurface) },
    )
}

/** Bass's and Treble's track, and the song's own volume's: grey, a tick at 0, filled from 0 to [share] (-1 to 1) in the accent. */
@Composable
private fun ToneTrack(share: Float, fill: Color, onSurface: Color) {
    Canvas(Modifier.fillMaxWidth().height(12.dp)) {
        val h = 4.dp.toPx()
        val top = (size.height - h) / 2f
        drawRoundRect(onSurface.copy(alpha = 0.14f), Offset(0f, top), Size(size.width, h), CornerRadius(h / 2f))
        val mid = size.width / 2f
        drawRoundRect(onSurface.copy(alpha = 0.3f), Offset(mid - 1.dp.toPx(), 0f), Size(2.dp.toPx(), size.height), CornerRadius(1.dp.toPx()))
        val x = mid * (1f + if (layoutDirection == LayoutDirection.Rtl) -share else share)
        if (x != mid) drawRoundRect(fill, Offset(minOf(x, mid), top), Size(abs(x - mid), h), CornerRadius(h / 2f))
    }
}

// ── Volume boost ─────────────────────────────────────────────────────────────────────────────────────────────────

/** "Off", "+6 dB". */
@Composable
internal fun boostText(db: Float): String =
    if (db > 0f) stringResource(R.string.sound_db, formatDb(db.toDouble())) else stringResource(R.string.sound_boost_off)

/**
 * The volume boost, under a line of its own: it is not the equalizer's, whose switch, Reset and looks leave it alone.
 * Off at the start; under the slider what it does, a word of care once it is up, or why it can't reach what plays
 * now ([out]; what it is set to stays, for when it can).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BoostPart(db: Float, out: BoostOut?, onChange: (Float) -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val name = stringResource(R.string.sound_boost)
    val valueText = boostText(db)
    val line = when (out) {
        is BoostOut.Elsewhere -> stringResource(R.string.sound_boost_elsewhere, out.device)
        BoostOut.TidalApp -> stringResource(R.string.sound_boost_tidal)
        is BoostOut.BitPerfect -> stringResource(R.string.sound_boost_bit_perfect, out.name)
        null -> stringResource(if (db > 0f) R.string.sound_boost_care else R.string.sound_boost_about)
    }
    val reach by animateFloatAsState(if (out == null) 1f else 0.4f, tween(350, easing = FastOutSlowInEasing), label = "reach")
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("sound_boost_part")) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(onSurface.copy(alpha = 0.08f)))
        Row(
            modifier = Modifier.alpha(reach).fillMaxWidth().padding(top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(name, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium), color = onSurface, modifier = Modifier.weight(1f))
            Text(
                valueText,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MaterialTheme.typography.titleSmall.fontFamily, fontSize = 14.sp),
                color = if (db > 0f) onSurface else muted,
            )
        }
        Slider(
            value = db,
            onValueChange = { onChange(it) },
            valueRange = 0f..LoudnessState.BOOST_MAX_DB,
            steps = LoudnessState.BOOST_MAX_DB.toInt() - 1, // whole dB
            enabled = out == null,
            modifier = Modifier
                .alpha(reach)
                .fillMaxWidth()
                .height(44.dp)
                .tvSliderNavigation()
                .semantics {
                    contentDescription = name
                    stateDescription = valueText
                }
                .testTag("sound_boost"),
            thumb = { Box(Modifier.size(16.dp).clip(CircleShape).background(onSurface)) },
            track = { s: SliderState -> BoostTrack(s.value / LoudnessState.BOOST_MAX_DB, primary, onSurface) },
        )
        // The word of care keeps its room always, and one line fades into the next: nothing on the sheet moves when they change.
        val words = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp)
        Box(Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.sound_boost_care), style = words, modifier = Modifier.alpha(0f).clearAndSetSemantics {})
            Crossfade(line, Modifier.fillMaxWidth(), tween(350, easing = FastOutSlowInEasing), label = "boost line") { said ->
                Text(said, style = words, color = muted)
            }
        }
    }
}

/**
 * The playing song's own volume, right under the boost: louder or quieter than it was made, kept for that song. The boost's
 * line above says why neither reaches what plays now ([reached] false); what the song was given stays.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SongPart(song: SoundSong, reached: Boolean, onChange: (Float) -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val name = stringResource(R.string.sound_song)
    val spoken = stringResource(R.string.sound_song_a11y, song.title)
    val valueText = stringResource(R.string.sound_db, formatDb(song.db.toDouble()))
    val reach by animateFloatAsState(if (reached) 1f else 0.4f, tween(350, easing = FastOutSlowInEasing), label = "song reach")
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("sound_song_part")) {
        Row(modifier = Modifier.alpha(reach).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(name, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium), color = onSurface, modifier = Modifier.weight(1f))
            Text(
                valueText,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MaterialTheme.typography.titleSmall.fontFamily, fontSize = 14.sp),
                color = if (song.db != 0f) onSurface else muted,
            )
        }
        Slider(
            value = song.db,
            onValueChange = onChange,
            valueRange = -SongVolume.MAX_DB..SongVolume.MAX_DB,
            steps = 2 * SongVolume.MAX_DB.toInt() - 1, // whole dB
            enabled = reached,
            modifier = Modifier
                .alpha(reach)
                .fillMaxWidth()
                .height(44.dp)
                .tvSliderNavigation()
                .semantics {
                    contentDescription = spoken
                    stateDescription = valueText
                }
                .testTag("sound_song"),
            thumb = { Box(Modifier.size(16.dp).clip(CircleShape).background(onSurface)) },
            track = { s: SliderState -> ToneTrack(s.value / SongVolume.MAX_DB, primary, onSurface) },
        )
        // The name last: a long one is what is cut.
        Text(
            stringResource(R.string.sound_song_about, song.title),
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
            color = muted,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The boost's track: Bass's and Treble's, filled from the end that is off. */
@Composable
private fun BoostTrack(share: Float, fill: Color, onSurface: Color) {
    Canvas(Modifier.fillMaxWidth().height(12.dp)) {
        val h = 4.dp.toPx()
        val top = (size.height - h) / 2f
        drawRoundRect(onSurface.copy(alpha = 0.14f), Offset(0f, top), Size(size.width, h), CornerRadius(h / 2f))
        if (share > 0f) {
            val start = if (layoutDirection == LayoutDirection.Rtl) size.width * (1f - share) else 0f
            drawRoundRect(fill, Offset(start, top), Size(size.width * share, h), CornerRadius(h / 2f))
        }
    }
}

/**
 * Reset and "Save as look" side by side, or one under the other where half the width is too little for their words. With
 * large text that goes for a saved look's name too; at the ordinary size a long one ends in dots, as it always did.
 */
@Composable
private fun ButtonsRow(state: SoundUiState, enabled: Boolean, onReset: () -> Unit, onSave: () -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val shape = RoundedCornerShape(14.dp)
    val saved = state.savedLook
    val reset = stringResource(R.string.sound_reset)
    val save = stringResource(R.string.sound_save_look)
    val savedAs = saved?.let { stringResource(R.string.sound_saved_as, it.name) }
    val largeText = LocalDensity.current.fontScale > 1f
    val resetStyle = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium)
    val saveStyle = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    val resetButton: @Composable (Modifier) -> Unit = { modifier ->
        Row(
            modifier = modifier
                .heightIn(min = 44.dp)
                .tvFocusRing(shape)
                .clip(shape)
                .background(onSurface.copy(alpha = 0.04f))
                .border(1.dp, onSurface.copy(alpha = 0.12f), shape)
                .clickable(enabled = enabled, role = Role.Button, onClick = onReset),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.RestartAlt, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(reset, style = resetStyle, color = onSurface)
        }
    }
    val saveButton: @Composable (Modifier) -> Unit = { modifier ->
        Box(
            modifier = modifier
                .heightIn(min = 44.dp)
                .tvFocusRing(shape)
                .clip(shape)
                .background(if (saved != null) primary.copy(alpha = 0.35f) else primary)
                .border(1.dp, primary, shape)
                .clickable(enabled = enabled && saved == null, role = Role.Button, onClick = onSave)
                .padding(horizontal = 12.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                savedAs ?: save,
                style = saveStyle,
                color = if (saved != null) onSurface else MaterialTheme.colorScheme.onPrimary,
                textAlign = TextAlign.Center,
                maxLines = if (largeText) 3 else 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    BoxWithConstraints(Modifier.padding(horizontal = 16.dp).fillMaxWidth().alpha(if (enabled) 1f else 0.4f)) {
        val said = if (largeText && savedAs != null) listOf(save, savedAs) else listOf(save)
        val words = maxOf(widest(listOf(reset), resetStyle) + 26.dp, widest(said, saveStyle)) + 24.dp
        if (words <= (maxWidth - 10.dp) / 2) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                resetButton(Modifier.weight(1f))
                saveButton(Modifier.weight(1f))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                resetButton(Modifier.fillMaxWidth())
                saveButton(Modifier.fillMaxWidth())
            }
        }
    }
}
