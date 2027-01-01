package com.stash.core.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stash.core.ui.R
import com.stash.core.ui.components.streaming.ModeGlyphSpec
import com.stash.core.ui.components.streaming.ModeIcons

/**
 * Two-tile picker for the one mode switch: "Online" vs "Offline" (called
 * "Stream only" / "Download" until 2026-11-01; the preference and its names
 * in code kept the old words). Offline: only downloaded songs play, while Sync
 * still saves switched-on playlists over the network. Online: everything plays
 * and what isn't downloaded streams. Each tile says so in one short line
 * under its word ("Streams and plays downloads" / "Downloads only"); the
 * sheet's old explainer paragraph is gone (2026-11-04). Selected tile wears a white
 * ring and a tick (owner's pick "A", 2026-12-12); the other is quieter. Tapping either
 * fires [onSelect] with the chosen mode (`true` = Online, `false` =
 * Offline). Re-tapping the already-selected tile is a no-op via the
 * caller's responsibility (we still emit, which the caller can dedupe).
 *
 * Used in the bottom sheet that opens from the [StreamingModeChip] on
 * Home and on the artist/album heroes; the Sync tab's switch and the
 * Settings › Playback segmented control write the same preference. The
 * owner keeps all of them on purpose (2026-09-19): a flip should never
 * need a trip back to one page.
 *
 * Stays presentation-only: no state, no DI, no preference reading.
 * Callers hand in the current value and a callback.
 */
@Composable
fun OnlineOfflinePicker(
    streamingEnabled: Boolean,
    onSelect: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    // IntrinsicSize.Min + fillMaxHeight: the Online caption can wrap to two lines on
    // a narrow phone or a large font while "Downloads only" stays on one; both tiles
    // still take the taller one's height so they read as a pair.
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ModeTile(
            icon = ModeIcons.Online,
            label = stringResource(R.string.mode_online),
            caption = stringResource(R.string.mode_online_caption),
            selected = streamingEnabled,
            onClick = { onSelect(true) },
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        )
        ModeTile(
            icon = ModeIcons.Offline,
            label = stringResource(R.string.mode_offline),
            caption = stringResource(R.string.mode_offline_caption),
            selected = !streamingEnabled,
            onClick = { onSelect(false) },
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        )
    }
}

@Composable
private fun ModeTile(
    icon: ImageVector,
    label: String,
    caption: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val ink = colors.onSurface

    // The mode that is on: a 1.5 dp ring in the ink colour, a slightly lighter fill, the mark and
    // word at full strength, and a tick in the corner. The other tile is quieter, but its caption
    // stays above 4.5:1 (it is what you read before choosing).
    Box(
        modifier = modifier
            .tvFocusRing(shape)
            .clip(shape)
            .background(ink.copy(alpha = if (selected) 0.08f else 0.04f))
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) ink else ink.copy(alpha = 0.07f),
                shape = shape,
            )
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { this.selected = selected },
    ) {
        Column(
            modifier = Modifier.padding(start = 14.dp, top = 14.dp, end = 14.dp, bottom = 15.dp),
            horizontalAlignment = Alignment.Start,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) ink else ink.copy(alpha = 0.6f),
                modifier = Modifier.size(28.dp),
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = if (selected) ink else ink.copy(alpha = 0.8f),
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = caption,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant.copy(alpha = if (selected) 1f else 0.9f),
            )
        }
        if (selected) {
            val tick = remember { PathParser().parsePathString(ModeGlyphSpec.TICK).toPath() }
            val tickInk = colors.background
            Canvas(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 12.dp, end = 12.dp)
                    .size(22.dp),
            ) {
                drawCircle(ink)
                // The tick is drawn on the 24-unit grid, 14 dp across, centred in the 22 dp disc.
                val u = 14.dp.toPx() / 24f
                translate(left = (size.width - 24f * u) / 2f, top = (size.height - 24f * u) / 2f) {
                    scale(u, u, pivot = Offset.Zero) {
                        drawPath(
                            tick,
                            tickInk,
                            style = Stroke(ModeGlyphSpec.TICK_STROKE, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }
                }
            }
        }
    }
}
