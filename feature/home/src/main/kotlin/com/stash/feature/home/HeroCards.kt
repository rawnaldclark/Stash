package com.stash.feature.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.stash.core.data.prefs.DISCOVER_CARD_KEY
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.rememberReorderableColumnState
import com.stash.core.ui.components.reorderHandle
import com.stash.core.ui.components.reorderableColumn
import com.stash.core.ui.components.reorderableRow

/** One card of Home's hero pager. */
sealed interface HeroCard {
    /** What the saved order knows the card by. */
    val key: String

    /** Daily Discover, or its "Building…" card until its first songs land. */
    data object Discover : HeroCard {
        override val key: String get() = DISCOVER_CARD_KEY
    }

    /** One of the listener's Stash mixes. */
    data class Mix(val mix: HomeMix) : HeroCard {
        override val key: String get() = mix.id.toString()
    }
}

/**
 * The hero pager's cards: in the listener's [order], where they saved one, a card it doesn't name after the rest (a mix made
 * since). Daily Discover is the exception: it leads until it is put somewhere else.
 */
internal fun orderedHeroCards(discover: Boolean, mixes: List<HomeMix>, order: List<String>): List<HeroCard> {
    val cards = (if (discover) listOf(HeroCard.Discover) else emptyList()) + mixes.map { HeroCard.Mix(it) }
    // A stable sort: the cards the order doesn't name keep theirs
    return cards.sortedBy { card ->
        val at = order.indexOf(card.key)
        if (at >= 0) at else if (card == HeroCard.Discover) -1 else Int.MAX_VALUE
    }
}

/** [keys] with [key] taken to [to], the others closing up behind it. */
internal fun movedCard(keys: List<String>, key: String, to: Int): List<String> =
    (keys - key).toMutableList().apply { add(to.coerceIn(0, size), key) }

/**
 * "Reorder cards", from the menu of a card in Home's hero pager: the cards by name, each dragged by its handle, as the
 * sections are in Settings › Home layout. A drop is saved at once.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReorderCardsSheet(cards: List<HeroCard>, discoverTitle: String, onReorder: (List<String>) -> Unit, onDismiss: () -> Unit) {
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Text(
            stringResource(R.string.home_reorder_cards), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 8.dp),
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        val scroll = rememberScrollState()
        val names = cards.associate { card ->
            card.key to when (card) {
                HeroCard.Discover -> discoverTitle
                is HeroCard.Mix -> card.mix.title
            }
        }
        val keys = cards.map { it.key }
        val reorder = rememberReorderableColumnState(keys = keys, scrollState = scroll, onMove = { key, to -> onReorder(movedCard(keys, key, to)) }, bottomInset = 0.dp)
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(scroll)) {
            Column(Modifier.fillMaxWidth().reorderableColumn(reorder)) {
                reorder.rows.forEachIndexed { at, card ->
                    key(card) {
                        CardRow(
                            name = names[card].orEmpty(),
                            held = reorder.isDragging(card),
                            onMoveUp = { onReorder(movedCard(keys, card, at - 1)) }.takeIf { at > 0 && !reorder.isDragging },
                            onMoveDown = { onReorder(movedCard(keys, card, at + 1)) }.takeIf { at < reorder.rows.lastIndex && !reorder.isDragging },
                            modifier = Modifier.reorderableRow(reorder, card),
                            handleModifier = Modifier.reorderHandle(reorder, card),
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

/** The drag is touch only, so TalkBack and switch access move the card with its Move up and Move down actions. */
@Composable
private fun CardRow(name: String, held: Boolean, onMoveUp: (() -> Unit)?, onMoveDown: (() -> Unit)?, modifier: Modifier, handleModifier: Modifier) {
    val up = stringResource(R.string.home_reorder_move_up, name)
    val down = stringResource(R.string.home_reorder_move_down, name)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (held) Modifier.background(MaterialTheme.colorScheme.surfaceVariant) else Modifier)
            .semantics(mergeDescendants = true) {
                customActions = listOfNotNull(
                    onMoveUp?.let { move -> CustomAccessibilityAction(up) { move(); true } },
                    onMoveDown?.let { move -> CustomAccessibilityAction(down) { move(); true } },
                )
            }
            .padding(start = 20.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        Box(Modifier.size(48.dp).then(handleModifier), contentAlignment = Alignment.Center) {
            Icon(
                Icons.Default.DragHandle, contentDescription = null, modifier = Modifier.size(24.dp),
                tint = if (held) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            )
        }
    }
}
