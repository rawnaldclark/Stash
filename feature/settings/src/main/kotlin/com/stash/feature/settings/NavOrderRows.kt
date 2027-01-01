package com.stash.feature.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.stash.core.data.prefs.NavTab
import com.stash.core.ui.components.rememberReorderableColumnState
import com.stash.core.ui.components.reorderHandle
import com.stash.core.ui.components.reorderableColumn
import com.stash.core.ui.components.reorderableRow
import com.stash.feature.settings.components.SettingsRowPadH
import com.stash.feature.settings.components.settingsDivider

/**
 * The bottom bar's tabs as draggable rows (top = leftmost). Dragged by the handle like Home
 * layout's sections; TalkBack uses the Move up / Move down actions instead.
 */
@Composable
internal fun NavOrderRows(
    order: List<NavTab>,
    scrollState: ScrollState,
    onMove: (NavTab, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reorder = rememberReorderableColumnState(keys = order, scrollState = scrollState, onMove = onMove)
    Column(modifier = modifier.fillMaxWidth().reorderableColumn(reorder)) {
        reorder.rows.forEachIndexed { i, tab ->
            key(tab) {
                val held = reorder.isDragging(tab)
                val label = tab.label()
                val moveUp = stringResource(R.string.settings_home_section_move_up, label)
                val moveDown = stringResource(R.string.settings_home_section_move_down, label)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .reorderableRow(reorder, tab)
                        .then(if (held) Modifier.background(MaterialTheme.colorScheme.surfaceVariant) else Modifier),
                ) {
                    HorizontalDivider(
                        color = if (i > 0 && !held) settingsDivider else Color.Transparent,
                        thickness = 1.dp,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics(mergeDescendants = true) {
                                customActions = buildList {
                                    if (i > 0) add(CustomAccessibilityAction(moveUp) { onMove(tab, i - 1); true })
                                    if (i < reorder.rows.lastIndex) {
                                        add(CustomAccessibilityAction(moveDown) { onMove(tab, i + 1); true })
                                    }
                                }
                            }
                            .padding(start = SettingsRowPadH, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            modifier = Modifier.size(48.dp).reorderHandle(reorder, tab),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Default.DragHandle,
                                contentDescription = null,
                                tint = if (held) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                },
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NavTab.label(): String = stringResource(
    when (this) {
        NavTab.HOME -> R.string.settings_start_tab_home
        NavTab.LIBRARY -> R.string.settings_start_tab_library
        NavTab.SEARCH -> R.string.settings_start_tab_search
        NavTab.SYNC -> R.string.settings_nav_tab_sync
        NavTab.SETTINGS -> R.string.settings_nav_tab_settings
    },
)
