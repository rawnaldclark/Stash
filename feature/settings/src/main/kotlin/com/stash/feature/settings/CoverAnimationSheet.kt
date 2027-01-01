package com.stash.feature.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.stash.core.model.CoverTransition
import com.stash.core.ui.ambient.rememberReducedMotion
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.core.ui.covers.COVER_SWAP_MS
import com.stash.core.ui.covers.CoverSwap
import com.stash.core.ui.covers.rememberCoverSwapState
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.settings.components.SettingsPickerRow
import com.stash.feature.settings.components.SettingsRowPadH
import kotlinx.coroutines.delay

/** How long the preview rests on a cover before the next one. */
private const val PREVIEW_REST_MS = 900L

@get:StringRes
internal val CoverTransition?.labelRes: Int
    get() = when (this) {
        null -> R.string.settings_cover_animation_off
        CoverTransition.FADE -> R.string.settings_cover_animation_fade
        CoverTransition.FADE_ZOOM -> R.string.settings_cover_animation_fade_zoom
        CoverTransition.FADE_BLUR -> R.string.settings_cover_animation_fade_blur
        CoverTransition.PUSH_SIDEWAYS -> R.string.settings_cover_animation_push_sideways
        CoverTransition.PUSH_UP -> R.string.settings_cover_animation_push_up
        CoverTransition.SLIDE -> R.string.settings_cover_animation_slide
        CoverTransition.SLIDE_PARALLAX -> R.string.settings_cover_animation_slide_parallax
        CoverTransition.SLIDE_DIAGONAL -> R.string.settings_cover_animation_slide_diagonal
        CoverTransition.CUBE -> R.string.settings_cover_animation_cube
        CoverTransition.FLIP_SIDEWAYS -> R.string.settings_cover_animation_flip_sideways
        CoverTransition.FLIP_UP -> R.string.settings_cover_animation_flip_up
        CoverTransition.SPIN -> R.string.settings_cover_animation_spin
        CoverTransition.MOSAIC -> R.string.settings_cover_animation_mosaic
        CoverTransition.COLUMNS -> R.string.settings_cover_animation_columns
        CoverTransition.STRIPS -> R.string.settings_cover_animation_strips
        CoverTransition.BLINDS -> R.string.settings_cover_animation_blinds
        CoverTransition.CIRCLE -> R.string.settings_cover_animation_circle
        CoverTransition.CORNER -> R.string.settings_cover_animation_corner
    }

@get:StringRes
private val CoverTransition.Family.labelRes: Int
    get() = when (this) {
        CoverTransition.Family.FADES -> R.string.settings_cover_animation_fades
        CoverTransition.Family.MOVES -> R.string.settings_cover_animation_moves
        CoverTransition.Family.TURNS -> R.string.settings_cover_animation_turns
        CoverTransition.Family.PATTERNS -> R.string.settings_cover_animation_patterns
    }

/**
 * Settings > Appearance > Cover animation: off, or one of the animations in their groups. A tap keeps one and plays it on
 * the covers above, which stay in place while the list scrolls; the sheet stays open to try the next.
 *
 * @param covers Two covers of the listener's for the preview; what is missing is a plain tile.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CoverAnimationSheet(
    selected: CoverTransition?,
    covers: List<String>,
    onSelect: (CoverTransition?) -> Unit,
    onDismiss: () -> Unit,
) {
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = StashTheme.extendedColors.elevatedSurface,
        properties = sheetBarsFollow(StashTheme.extendedColors.elevatedSurface),
    ) {
        Text(
            text = stringResource(R.string.settings_cover_animation_title),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = SettingsRowPadH + 5.dp, vertical = 4.dp),
        )
        Preview(selected, covers, Modifier.align(Alignment.CenterHorizontally).padding(vertical = 12.dp))
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).padding(horizontal = 5.dp)) {
            item { Choice(null, selected, onSelect) }
            CoverTransition.Family.entries.forEach { family ->
                item {
                    Text(
                        text = stringResource(family.labelRes),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(start = SettingsRowPadH, end = SettingsRowPadH, top = 16.dp, bottom = 4.dp)
                            .semantics { heading() },
                    )
                }
                items(CoverTransition.entries.filter { it.family == family }) { Choice(it, selected, onSelect) }
            }
            item { Box(Modifier.padding(bottom = 24.dp)) }
        }
    }
}

@Composable
private fun Choice(transition: CoverTransition?, selected: CoverTransition?, onSelect: (CoverTransition?) -> Unit) {
    SettingsPickerRow(
        selected = transition == selected,
        title = stringResource(transition.labelRes),
        onClick = { onSelect(transition) },
    )
}

/** The two covers taking turns, on and then back, as they would on the player. Still with the system's animations off. */
@Composable
private fun Preview(transition: CoverTransition?, covers: List<String>, modifier: Modifier = Modifier) {
    val still = rememberReducedMotion()
    var at by remember { mutableIntStateOf(0) }
    LaunchedEffect(transition, still) {
        while (!still) {
            at = 1 - at
            delay((if (transition == null) 0 else COVER_SWAP_MS) + PREVIEW_REST_MS)
        }
    }
    val swap = rememberCoverSwapState(cover = at, song = at, place = at, transition = transition, animate = true)
    Box(modifier.size(148.dp).clearAndSetSemantics { }) {
        CoverSwap(swap, transition, RoundedCornerShape(14.dp), Modifier.size(148.dp)) { cover, coverModifier ->
            val side = cover as Int
            val art = covers.getOrNull(side)
            if (art != null) {
                AsyncImage(model = art, contentDescription = null, contentScale = ContentScale.Crop, modifier = coverModifier)
            } else {
                val ground = if (side == 0) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.primaryContainer
                Box(coverModifier.background(ground), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Default.MusicNote,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(44.dp),
                    )
                }
            }
        }
    }
}
