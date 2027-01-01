package com.stash.feature.sync.components

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stash.core.data.sync.DayOfWeekSet
import com.stash.core.ui.components.GlassCard
import com.stash.core.ui.components.isTv
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.feature.sync.R

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ScheduleCard(
    autoSyncEnabled: Boolean,
    syncDays: DayOfWeekSet,
    syncHour: Int,
    syncMinute: Int,
    wifiOnly: Boolean,
    onToggleAutoSync: () -> Unit,
    onSyncDaysChanged: (DayOfWeekSet) -> Unit,
    onTimeChanged: (Int, Int) -> Unit,
    onToggleWifiOnly: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var daysExpanded by remember { mutableStateOf(false) }
    var showTimeSheet by remember { mutableStateOf(false) }
    val emptyDays = syncDays.isEmpty
    val errorColor = Color(0xFFEF4444)

    GlassCard(modifier = modifier) {
        // It cuts what's outside it while it's there: on a TV, the highlight's ring round what starts at its edge.
        Column(modifier = if (isTv()) Modifier else Modifier.animateContentSize()) {
            // Auto-sync row — never dimmed, so users can always re-enable
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.sync_auto_sync), style = MaterialTheme.typography.bodyLarge)
                com.stash.core.ui.components.StashSwitch(
                    checked = autoSyncEnabled,
                    onCheckedChange = { onToggleAutoSync() },
                )
            }
            Spacer(Modifier.height(12.dp))
            // Everything below dims when auto-sync is off
            Column(modifier = Modifier.alpha(if (autoSyncEnabled) 1f else 0.5f)) {
                if (emptyDays) {
                    Text(
                        text = stringResource(R.string.sync_schedule_not_scheduled),
                        style = MaterialTheme.typography.bodyMedium,
                        color = errorColor,
                        modifier = Modifier.tvFocusRingAround().clickable { daysExpanded = true },
                    )
                } else {
                    val presetText = when {
                        syncDays.isDaily -> stringResource(R.string.sync_schedule_daily)
                        syncDays.isWeekdays -> stringResource(R.string.sync_schedule_weekdays)
                        syncDays.isWeekends -> stringResource(R.string.sync_schedule_weekends)
                        syncDays.isEmpty -> stringResource(R.string.sync_schedule_none)
                        else -> syncDays.compactLabel()
                    }
                    val networkText = stringResource(
                        if (wifiOnly) R.string.sync_schedule_wifi_only else R.string.sync_schedule_any_network,
                    )
                    val template = stringResource(
                        R.string.sync_schedule_summary,
                        SCHEDULE_TOKEN_DAYS,
                        SCHEDULE_TOKEN_TIME,
                        SCHEDULE_TOKEN_NET,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.Start,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        for ((part, spaceAfter) in scheduleParts(template)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                when (part) {
                                    SCHEDULE_TOKEN_DAYS -> ScheduleChip(
                                        text = presetText,
                                        active = daysExpanded,
                                        onClick = { daysExpanded = !daysExpanded },
                                    )
                                    SCHEDULE_TOKEN_TIME -> ScheduleChip(
                                        text = formatTime(syncHour, syncMinute),
                                        active = false,
                                        onClick = { showTimeSheet = true },
                                    )
                                    SCHEDULE_TOKEN_NET -> ScheduleChip(
                                        text = networkText,
                                        active = false,
                                        onClick = { onToggleWifiOnly() },
                                        muted = true,
                                    )
                                    else -> Text(part, style = MaterialTheme.typography.bodyMedium)
                                }
                                if (spaceAfter.isNotEmpty()) {
                                    // Nothing for a screen reader to stop at.
                                    Text(spaceAfter, Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                }

                if (daysExpanded) {
                    Spacer(Modifier.height(10.dp))
                    DayOfWeekPanel(
                        selection = syncDays,
                        onSelectionChanged = onSyncDaysChanged,
                    )
                }

                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.sync_schedule_tap_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } // end of dimmed Column
        }
    }

    if (showTimeSheet) {
        SyncTimeBottomSheet(
            initialHour = syncHour,
            initialMinute = syncMinute,
            onConfirm = { hour, minute ->
                onTimeChanged(hour, minute)
                showTimeSheet = false
            },
            onDismiss = { showTimeSheet = false },
        )
    }
}

@Composable
private fun ScheduleChip(
    text: String,
    active: Boolean,
    onClick: () -> Unit,
    muted: Boolean = false,
) {
    val purple = MaterialTheme.colorScheme.primary
    val (bg, fg, border) = when {
        muted -> Triple(Color.White.copy(alpha = 0.05f), MaterialTheme.colorScheme.onSurfaceVariant, Color.Transparent)
        active -> Triple(purple.copy(alpha = 0.28f), purple, purple.copy(alpha = 0.55f))
        else -> Triple(purple.copy(alpha = 0.18f), purple, purple.copy(alpha = 0.35f))
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = fg,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .background(bg, RoundedCornerShape(999.dp))
            .border(1.dp, border, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

private fun formatTime(hour: Int, minute: Int): String {
    val period = if (hour < 12) "AM" else "PM"
    val display = when (hour) {
        0 -> 12
        in 13..23 -> hour - 12
        else -> hour
    }
    return String.format("%d:%02d %s", display, minute, period)
}

private const val SCHEDULE_TOKEN_DAYS = "\u0000DAYS\u0000"
private const val SCHEDULE_TOKEN_TIME = "\u0000TIME\u0000"
private const val SCHEDULE_TOKEN_NET = "\u0000NET\u0000"
private val SCHEDULE_TOKEN_REGEX = Regex("(\u0000DAYS\u0000|\u0000TIME\u0000|\u0000NET\u0000)")

/** Words of the schedule sentence or a chip's token, and the space between it and the words that come next. */
internal data class SchedulePart(val text: String, val spaceAfter: String = "")

/**
 * The sentence's words and chips in order. The space in front of words goes with the chip before them: when the
 * sentence wraps there, it ends the line and the next one starts with the words, in line with the one above.
 */
internal fun scheduleParts(template: String): List<SchedulePart> {
    val pieces = splitScheduleTemplate(template)
    return pieces.mapIndexedNotNull { i, piece ->
        val text = if (i > 0) piece.trimStart(' ') else piece
        if (text.isEmpty()) null else SchedulePart(text, pieces.getOrNull(i + 1)?.takeWhile { it == ' ' }.orEmpty())
    }
}

/** Splits a formatted schedule template into alternating literal text and chip-token segments. */
internal fun splitScheduleTemplate(template: String): List<String> = buildList {
    var cursor = 0
    for (match in SCHEDULE_TOKEN_REGEX.findAll(template)) {
        if (match.range.first > cursor) {
            add(template.substring(cursor, match.range.first))
        }
        add(match.value)
        cursor = match.range.last + 1
    }
    if (cursor < template.length) {
        add(template.substring(cursor))
    }
}
