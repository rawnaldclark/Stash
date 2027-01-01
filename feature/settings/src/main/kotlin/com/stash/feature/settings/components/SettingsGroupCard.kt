package com.stash.feature.settings.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import com.stash.core.ui.theme.StashTheme

/**
 * A card whose direct children are settings rows. Draws a hairline divider
 * between consecutive rows. A row that takes no height (one with nothing to
 * show right now) gets none, so there's never a line with nothing under it.
 *
 * Bespoke [Surface] copying GlassCard's visual params but with ZERO outer
 * padding (unlike GlassCard's 16dp Box inset), so rows own their own padding
 * and dividers span edge-to-edge.
 */
@Composable
fun SettingsGroupCard(
    modifier: Modifier = Modifier,
    rows: List<@Composable () -> Unit>,
) {
    val extendedColors = StashTheme.extendedColors
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large),
        color = extendedColors.glassBackground,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, extendedColors.glassBorder),
    ) {
        val dividers: @Composable () -> Unit = {
            repeat(rows.size - 1) { HorizontalDivider(color = settingsDivider, thickness = 1.dp) }
        }
        Layout(contents = rows + dividers, modifier = Modifier.fillMaxWidth()) { measurables, constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val rowParts = measurables.dropLast(1).map { row -> row.map { it.measure(loose) } }
            val shown = rowParts.count { row -> row.any { it.height > 0 } }
            val lines = measurables.last().take(maxOf(shown - 1, 0)).map { it.measure(loose) }
            val height = rowParts.sumOf { row -> row.sumOf { it.height } } + lines.sumOf { it.height }
            val width = rowParts.maxOfOrNull { row -> row.maxOfOrNull { it.width } ?: 0 } ?: 0
            layout(constraints.constrainWidth(width), constraints.constrainHeight(height)) {
                var y = 0
                var above = 0
                rowParts.forEach { row ->
                    if (row.any { it.height > 0 }) {
                        if (above > 0) lines[above - 1].let { it.placeRelative(0, y); y += it.height }
                        above++
                    }
                    row.forEach { it.placeRelative(0, y); y += it.height }
                }
            }
        }
    }
}
