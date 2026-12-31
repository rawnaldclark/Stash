package com.stash.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.CaratulasTransitionPreference
import com.stash.core.data.prefs.CaratulasTransitions
import com.stash.core.ui.caratulas.CaratulasFamily
import com.stash.core.ui.caratulas.CaratulasTransition
import com.stash.core.ui.caratulas.CaratulasTransitionBox
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.settings.components.SettingsValueRow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The cover transition's picker ViewModel, kept beside the screen's other small ones
 * ([LyricsSettingsViewModel] and friends) so the monolithic [SettingsViewModel] stays untouched:
 * it reads and writes the global transition through the shared `CaratulasTransitionPreference`,
 * and carries the sheet's own session Undo (punto 3) — [anchor] holds the transition the sheet
 * opened with, [canUndo] lights the top-bar button up once a different pick lands, and [undo]
 * brings that exact entry state back. The old shared Deshacer stack is gone: this Undo belongs
 * to the sheet's session alone and watches ONLY the transition selection — no switches, no other
 * settings — so the section's row left with it.
 */
@HiltViewModel
class CaratulasTransitionPickerViewModel @Inject constructor(
    private val caratulas: CaratulasTransitionPreference,
) : ViewModel() {

    /** The global transition, resolved from the stored id (unknown ids fall back to Fundido). */
    val selected: StateFlow<CaratulasTransition> = caratulas.selectedTransitionId
        .map { CaratulasTransition.fromId(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CaratulasTransition.DEFAULT)

    /**
     * The session's Undo anchor, memory ONLY — no cache, no persistence, punto 3: the
     * transition the sheet opened with, written the moment the sheet opens ([onSheetOpened])
     * and dropped the moment it closes ([onSheetClosed]), so leaving the screen forgets it
     * entirely. On the next entry the anchor is the currently saved transition again and the
     * button starts gray.
     */
    private var anchor: CaratulasTransition? = null

    private val _canUndo = MutableStateFlow(false)

    /** Whether the session's Undo has something to bring back: gray until a different pick. */
    val canUndo: StateFlow<Boolean> = _canUndo

    /** Opens the session: the anchor is the transition saved at this very moment. */
    fun onSheetOpened() {
        if (anchor != null) return // the sheet is already open — the same session continues
        viewModelScope.launch {
            anchor = CaratulasTransition.fromId(caratulas.selectedTransitionId.first())
            _canUndo.value = false
        }
    }

    /** Closes the session: the anchor and the active state are dropped — nothing survives it. */
    fun onSheetClosed() {
        anchor = null
        _canUndo.value = false
    }

    /**
     * Persists the pick and watches it against the anchor: a transition different from the one
     * the sheet opened with lights the Undo up (the theme's red), a return to that very one
     * grays it again. Nothing else moves the button — switches and other settings are not this
     * button's business.
     */
    fun onSelect(transition: CaratulasTransition) {
        viewModelScope.launch {
            // Defensive: a pick before the anchor's own read landed still anchors on the saved
            // transition — the same value onSheetOpened records, read right here if needed.
            val entry = anchor
                ?: CaratulasTransition.fromId(caratulas.selectedTransitionId.first()).also { anchor = it }
            caratulas.setSelectedTransitionId(transition.id)
            _canUndo.value = transition != entry
        }
    }

    /**
     * The single-level Undo: back to EXACTLY the transition the sheet opened with — not an
     * endless history, not a cycle between options — and then gray again until the next pick.
     */
    fun undo() {
        val restore = anchor ?: return
        viewModelScope.launch {
            caratulas.setSelectedTransitionId(restore.id)
            _canUndo.value = false
        }
    }
}

/**
 * The "Cover transition" row (rama `transiciones`): the one global transition every surface
 * plays, picked from the catalog grouped by its four families — the twenty single transitions
 * plus the four bidirectional pair blocks (punto 2), whose members no longer list loose. Its
 * duration is never a setting here — the hand-over owns a FIXED one (the 2 seconds every
 * surface plays, decoupled from any crossfade, rama «Transiciones de carátulas 2»), so there
 * is nothing to resolve or spell out. Fundido is the initial default. With [enabled] false the row grays out
 * and stops answering: nothing reproduces the transition right now, so picking one would invite
 * a contradictory state. The sheet stays open on a pick so the choice can be auditioned
 * against the others before dismissing.
 */
@Composable
internal fun CaratulasTransitionRow(
    enabled: Boolean = true,
    viewModel: CaratulasTransitionPickerViewModel = hiltViewModel(),
) {
    val selected by viewModel.selected.collectAsStateWithLifecycle()
    var sheetOpen by remember { mutableStateOf(false) }
    SettingsValueRow(
        title = stringResource(R.string.settings_caratulas_transition_title),
        subtitle = stringResource(R.string.settings_caratulas_transition_subtitle),
        value = stringResource(selected.labelRes),
        enabled = enabled,
        onClick = { sheetOpen = true },
    )
    if (sheetOpen) {
        CaratulasTransitionSheet(
            selected = selected,
            canUndo = viewModel.canUndo,
            onSelect = viewModel::onSelect,
            onUndo = viewModel::undo,
            onSessionOpen = viewModel::onSheetOpened,
            onSessionClosed = viewModel::onSheetClosed,
            onDismiss = { sheetOpen = false },
        )
    }
}

/**
 * The catalog sheet: a live preview on top, then the transitions under their four family
 * headings, one marked current. The four pair blocks (punto 2) sit in their families as ONE
 * choice each — Empuje vertical, Empuje horizontal, Soft slide & parallax, Fade & fade with
 * zoom — in place of their eight loose opposite options; the block plays its forward member
 * advancing a track and its backward member going back, both directions live in the preview.
 *
 * The top bar carries the session's Undo (punto 3), in the corner OPPOSITE the title — gray and
 * inert while this session has changed nothing, the theme's red once a different transition is
 * picked, gray again after one tap brings the entry state back. Nothing is cached: the anchor
 * lives only while the sheet does ([onSessionOpen] / [onSessionClosed]).
 *
 * The catalog SCROLLS (punto 4): twenty-four choices in four families run past a compact
 * screen's height, and the last block's items — Mosaics & reveals' own — sat cut off and
 * unreachable behind the sheet's edge. The column scrolls vertically through the whole list,
 * and the sheet's own bottom insets (navigation bar) stay respected, with the extra bottom room
 * keeping the last row clear of them.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CaratulasTransitionSheet(
    selected: CaratulasTransition,
    canUndo: StateFlow<Boolean>,
    onSelect: (CaratulasTransition) -> Unit,
    onUndo: () -> Unit,
    onSessionOpen: () -> Unit,
    onSessionClosed: () -> Unit,
    onDismiss: () -> Unit,
) {
    val undoable by canUndo.collectAsStateWithLifecycle()
    // The auditioned transition: the pick on entering, and every tapped row afterwards. A tap
    // previews the transition in the box AND keeps it (the row's Current mark moves), so several
    // can be tried before dismissing the sheet.
    var previewed by remember { mutableStateOf(selected) }
    // What the sheet marks as current: the selection itself when the picker lists it, or the
    // pair block that owns it — an old stored member id (say "empuje_arriba") points at its
    // block now, so the mark never disappears from the sheet.
    val marked = if (selected.inPicker) selected else CaratulasTransition.pairOwnerOf(selected) ?: selected
    // The session opens with the sheet and dies with it (punto 3): the Undo anchor exists only
    // while this composition does, cleared on the way out however the sheet leaves.
    DisposableEffect(Unit) {
        onSessionOpen()
        onDispose { onSessionClosed() }
    }
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = StashTheme.extendedColors.elevatedSurface,
        properties = sheetBarsFollow(StashTheme.extendedColors.elevatedSurface),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 32.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.settings_caratulas_transition_sheet_title),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).padding(vertical = 8.dp),
                )
                IconButton(onClick = onUndo, enabled = undoable) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Undo,
                        contentDescription = stringResource(R.string.settings_caratulas_undo_title),
                        tint = if (undoable) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            CaratulasTransitionPreview(
                transition = previewed,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            CaratulasFamily.entries.forEach { family ->
                Text(
                    text = stringResource(family.labelRes),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp),
                )
                CaratulasTransition.entries.filter { it.family == family && it.inPicker }.forEach { transition ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                previewed = transition
                                onSelect(transition)
                            }
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(transition.labelRes),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (transition == marked) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (transition == marked) {
                            Text(
                                text = stringResource(R.string.settings_caratulas_transition_current),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * A live look at [transition] (rama `transiciones`): two placeholder covers trade places with
 * the picked transition, on a slow loop, so the listener sees what a choice does before keeping
 * it. The preview plays at the hand-over's own FIXED beat (the same 2 s every surface plays —
 * the decoupling left nothing else to pace it by). The loop is a plain toggle on a fixed beat —
 * swap, play, one quiet beat, swap — so the restart never lands mid-flight and the cycle runs
 * without a hitch; the renderer eases every face once (the compuestos no longer ease the eased
 * progress again, which crawled the second half) and builds its blur effects once, so an idle
 * preview stays smooth at full frame rate. Everything runs in Compose on the device; nothing
 * loads or leaves it.
 */
@Composable
private fun CaratulasTransitionPreview(transition: CaratulasTransition, modifier: Modifier = Modifier) {
    var coverA by remember { mutableStateOf(true) }
    LaunchedEffect(transition) {
        coverA = !coverA // the tapped transition plays at once; then the loop keeps swapping
        while (true) {
            // The hand-over's own 2 s, plus one quiet beat before the next swap, so the loop's
            // restart never lands mid-flight (the swap always meets the box at rest).
            delay(2_400)
            coverA = !coverA
        }
    }
    CaratulasTransitionBox(
        target = coverA,
        transition = transition,
        durationMs = CaratulasTransitions.TRANSITION_MS,
        // Alternating step, so the preview plays the entry's forward variant one swap and its
        // mirrored one (the backward pair) the next — both directions of every choice, live.
        queueIndex = if (coverA) 0 else 1,
        modifier = modifier
            .padding(top = 8.dp)
            .size(96.dp)
            .clip(RoundedCornerShape(14.dp)),
    ) { current ->
        val isA = current == true
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    if (isA) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.primaryContainer,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Default.MusicNote,
                contentDescription = null,
                tint = if (isA) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onPrimaryContainer
                },
                modifier = Modifier.size(36.dp),
            )
        }
    }
}
