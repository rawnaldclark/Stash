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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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
import com.stash.core.ui.components.sheetBarsFollow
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
                comparing = state.comparing,
                enabled = state.on,
                onCompare = actions.setComparing,
            )
        }
        Column(Modifier.alpha(if (casting) 0.4f else 1f).padding(horizontal = 16.dp)) {
            ToneRow(stringResource(R.string.sound_bass), state.bass, enabled = !casting, onChange = actions.setBass)
            ToneRow(stringResource(R.string.sound_treble), state.treble, enabled = !casting, onChange = actions.setTreble)
        }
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

// ── Header ───────────────────────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun Header(on: Boolean, enabled: Boolean, onToggle: (Boolean) -> Unit, onClose: () -> Unit) {
    val label = stringResource(R.string.settings_equalizer_title)
    Row(
        modifier = Modifier.fillMaxWidth().height(48.dp).padding(start = 16.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.sound_title),
            style = MaterialTheme.typography.headlineSmall.copy(letterSpacing = (-0.24).sp),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        StashSwitch(
            checked = on,
            onCheckedChange = onToggle,
            enabled = enabled,
            modifier = Modifier.padding(horizontal = 4.dp).semantics { contentDescription = label }.testTag("sound_switch"),
        )
        Box(
            modifier = Modifier
                .size(44.dp)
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
}

/** "FiiO KA3 (USB DAC) · Bit-perfect": where the music goes, and whether the equalizer takes bit-perfect from it. */
@Composable
private fun DacLine(dac: BitPerfectDac, bitPerfect: Boolean) {
    Row(
        modifier = Modifier.padding(horizontal = 16.dp).offset(y = (-6).dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Rounded.Usb, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
        val small = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp)
        Text(stringResource(R.string.sound_dac_line, dac.name), style = small, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("·", style = small, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            text = stringResource(if (bitPerfect) R.string.sound_bit_perfect else R.string.sound_not_bit_perfect),
            style = small.copy(fontWeight = FontWeight.Medium),
            color = if (bitPerfect) StashTheme.extendedColors.success else MaterialTheme.colorScheme.primary,
        )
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
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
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

/** The curve card's geometry (the mockup's, in dp): the plot from [LEFT] to the card's width less [RIGHT]. */
private object Plot {
    val CARD = 294.dp
    val TOP = 28.dp
    val HEIGHT = 232.dp
    val LEFT = 26.dp
    val RIGHT = 6.dp

    /** 0 dB's line, from the plot's top, and the dB a dp is. */
    val ZERO = 116.dp
    val PER_12_DB = 104.dp

    /** How many points the curve is drawn through, 20 Hz to 20 kHz. */
    const val POINTS = 140
}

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
    BoxWithConstraints(
        modifier = Modifier
            .padding(horizontal = 16.dp)
            .fillMaxWidth()
            .height(Plot.CARD)
            .alpha(if (enabled) 1f else 0.35f)
            .clip(shape)
            .background(onSurface.copy(alpha = 0.03f))
            .border(1.dp, onSurface.copy(alpha = 0.06f), shape)
            .testTag("sound_curve"),
    ) {
        val width = maxWidth
        val plotWidth = width - Plot.LEFT - Plot.RIGHT
        val bandX = List(10) { Plot.LEFT + plotWidth * across(EqMath.BAND_HZ[it]) }
        fun yOf(db: Float): Dp = Plot.TOP + Plot.ZERO - Plot.PER_12_DB * (db.coerceIn(-12.5f, 12.5f) / 12f)

        // The numbers above the bands: what each plays at its centre (Bass and Treble included).
        AxisRow(top = 8.dp, unit = stringResource(R.string.sound_axis_db), xs = bandX) { i ->
            val a = active == i
            Text(
                formatDb(atBands[i].toDouble()),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = MaterialTheme.typography.titleSmall.fontFamily,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    fontWeight = if (a) FontWeight.Bold else FontWeight.Medium,
                ),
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
                .offset(y = Plot.TOP)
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
            val left = Plot.LEFT.toPx()
            val right = size.width - Plot.RIGHT.toPx()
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
        for ((db, label) in listOf(12 to "+12", 6 to "+6", 0 to "0", -6 to "−6", -12 to "−12")) {
            Text(
                label,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MaterialTheme.typography.titleSmall.fontFamily, fontSize = 11.sp, lineHeight = 14.sp),
                color = muted,
                textAlign = TextAlign.End,
                modifier = Modifier.width(20.dp).offset(y = yOf(db.toFloat()) - 7.dp),
            )
        }

        // The bands as TalkBack sliders: each its own node over its rail, adjustable by half a dB.
        for (i in 0 until 10) {
            val v = state.bands[i]
            Box(
                Modifier
                    .offset(x = bandX[i] - 16.dp, y = Plot.TOP)
                    .size(32.dp, Plot.HEIGHT)
                    .semantics {
                        contentDescription = bandNames[i]
                        stateDescription = dbText[i]
                        progressBarRangeInfo = ProgressBarRangeInfo(v.toFloat(), -12f..12f, steps = 47)
                        if (enabled) setProgress { target -> latestOnBand(i, target.toDouble()); true } else disabled()
                    }
                    .testTag("sound_band_$i"),
            )
        }

        // The bubble over the finger: the value and the band.
        active?.let { i ->
            val x = bandX[i].coerceIn(40.dp, width - 40.dp)
            val hy = yOf(atBands[i])
            val y = if (hy - Plot.TOP > 64.dp) hy - 60.dp else hy + 20.dp
            Bubble(value = stringResource(R.string.sound_db, formatDb(atBands[i].toDouble())), band = bandNames[i], centerX = x, top = y)
        }

        AxisRow(top = 266.dp, unit = stringResource(R.string.sound_axis_hz), xs = bandX) { i ->
            Text(HZ_LABELS[i], style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, lineHeight = 16.sp), color = muted, maxLines = 1)
        }

        if (state.comparing) {
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .offset(y = 40.dp)
                    .clip(CircleShape)
                    .background(StashTheme.extendedColors.elevatedSurface.copy(alpha = 0.92f))
                    .border(1.dp, onSurface.copy(alpha = 0.14f), CircleShape)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text(stringResource(R.string.sound_compare_pill), style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp), color = onSurface)
            }
        }
    }
}

/** A row of labels each centred on its x, with [unit] at the left edge (right-aligned in 20 dp). */
@Composable
private fun AxisRow(top: Dp, unit: String, xs: List<Dp>, label: @Composable (Int) -> Unit) {
    val density = LocalDensity.current
    Layout(
        modifier = Modifier.offset(y = top).fillMaxWidth().height(16.dp),
        content = {
            Text(unit, style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, lineHeight = 16.sp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            for (i in xs.indices) Box { label(i) }
        },
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val placeables = measurables.map { it.measure(loose) }
        layout(constraints.maxWidth, placeables.maxOf { it.height }) {
            val unitWidth = with(density) { 20.dp.roundToPx() }
            placeables[0].place(unitWidth - placeables[0].width, 0)
            for (i in xs.indices) {
                val p = placeables[i + 1]
                p.place(with(density) { xs[i].roundToPx() } - p.width / 2, 0)
            }
        }
    }
}

@Composable
private fun Bubble(value: String, band: String, centerX: Dp, top: Dp) {
    val density = LocalDensity.current
    Layout(
        modifier = Modifier.offset(y = top),
        content = {
            Column(
                modifier = Modifier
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
        layout(constraints.maxWidth, p.height) {
            p.place(with(density) { centerX.roundToPx() } - p.width / 2, 0)
        }
    }
}

// ── Compare, tone, buttons ───────────────────────────────────────────────────────────────────────────────────────

@Composable
private fun TruthRow(text: String, comparing: Boolean, enabled: Boolean, onCompare: (Boolean) -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val comparingState = stringResource(R.string.sound_comparing_state)
    val latest by rememberUpdatedState(onCompare)
    Row(
        modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth().heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).testTag("sound_truth"),
        )
        Row(
            modifier = Modifier
                .height(44.dp)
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
            Text(stringResource(R.string.sound_compare), style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium), color = onSurface)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToneRow(name: String, db: Double, enabled: Boolean, onChange: (Double) -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val valueText = stringResource(R.string.sound_db, formatDb(db))
    Row(
        modifier = Modifier.fillMaxWidth().height(44.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(name, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium), color = onSurface, modifier = Modifier.width(52.dp))
        Slider(
            value = db.toFloat(),
            onValueChange = { onChange(EqMath.toStep(it.toDouble())) },
            valueRange = -6f..6f,
            steps = 23,
            enabled = enabled,
            modifier = Modifier
                .weight(1f)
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
        Text(
            valueText,
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MaterialTheme.typography.titleSmall.fontFamily, fontSize = 14.sp),
            color = if (db != 0.0) onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.End,
            modifier = Modifier.width(56.dp),
        )
    }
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

@Composable
private fun ButtonsRow(state: SoundUiState, enabled: Boolean, onReset: () -> Unit, onSave: () -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val shape = RoundedCornerShape(14.dp)
    val saved = state.savedLook
    Row(
        modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth().alpha(if (enabled) 1f else 0.4f),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .height(44.dp)
                .clip(shape)
                .background(onSurface.copy(alpha = 0.04f))
                .border(1.dp, onSurface.copy(alpha = 0.12f), shape)
                .clickable(enabled = enabled, role = Role.Button, onClick = onReset),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.RestartAlt, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.sound_reset), style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium), color = onSurface)
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .height(44.dp)
                .clip(shape)
                .background(if (saved != null) primary.copy(alpha = 0.35f) else primary)
                .border(1.dp, primary, shape)
                .clickable(enabled = enabled && saved == null, role = Role.Button, onClick = onSave)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (saved != null) stringResource(R.string.sound_saved_as, saved.name) else stringResource(R.string.sound_save_look),
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                color = if (saved != null) onSurface else MaterialTheme.colorScheme.onPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
