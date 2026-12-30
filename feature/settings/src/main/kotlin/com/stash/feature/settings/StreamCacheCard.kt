package com.stash.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.data.prefs.StreamCacheLimitPreference
import com.stash.core.ui.components.buttons.OutlinedButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsSliderRow
import java.text.NumberFormat

/**
 * Settings > Library & Storage > Song cache: a phone-storage bar, the limit slider, what the cache holds, and Clear.
 * It governs only the streamed-song cache. [downloadsBytes] is the library's size, shown for scale; downloads are
 * never touched here. [downloadsOnPhone] is false when they live on an SD card or USB drive, which the phone-storage
 * bar below does not measure.
 */
@Composable
fun StreamCacheCard(
    downloadsBytes: Long,
    downloadsOnPhone: Boolean,
    modifier: Modifier = Modifier,
    viewModel: StreamCacheViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // The figure is read when the screen opens (and again after each change).
    LaunchedEffect(viewModel) { viewModel.refresh() }

    val stops = StreamCacheLimitPreference.STOPS_MB
    var dragIndex by remember { mutableFloatStateOf(stopIndex(state.limitMb).toFloat()) }
    var dragging by remember { mutableStateOf(false) }
    // Follow the saved limit unless the thumb is in the user's hand.
    LaunchedEffect(state.limitMb) { if (!dragging) dragIndex = stopIndex(state.limitMb).toFloat() }
    val shownMb = stops[dragIndex.toInt().coerceIn(0, stops.lastIndex)]
    var confirmClear by rememberSaveable { mutableStateOf(false) }

    SettingsGroupCard(
        modifier = modifier,
        rows = listOf(
            {
                PhoneStorageMeter(
                    downloadsBytes = downloadsBytes,
                    downloadsOnPhone = downloadsOnPhone,
                    cacheBytes = state.usedBytes,
                    phoneTotal = state.phoneTotalBytes,
                    phoneFree = state.phoneFreeBytes,
                    stashBytes = downloadsBytes + state.usedBytes,
                )
            },
            {
                Column {
                    SettingsSliderRow(
                        title = stringResource(R.string.settings_cache_limit_title),
                        subtitle = stringResource(R.string.settings_cache_limit_desc),
                        valueLabel = stopLabel(shownMb),
                        value = dragIndex,
                        onValueChange = { dragging = true; dragIndex = it.toInt().toFloat() },
                        onValueChangeFinished = {
                            dragging = false
                            val mb = stops[dragIndex.toInt().coerceIn(0, stops.lastIndex)]
                            if (mb != state.limitMb) viewModel.setLimitMb(mb)
                        },
                        valueRange = 0f..stops.lastIndex.toFloat(),
                        steps = stops.size - 2,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 15.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stopLabel(stops.first()),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stopLabel(stops.last()),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val room = NumberFormat.getIntegerInstance().format(songsRoom(shownMb))
                    Text(
                        text = if (state.usedBytes > 0) {
                            stringResource(R.string.settings_cache_using, formatCacheSize(state.usedBytes), stopLabel(shownMb), room)
                        } else {
                            stringResource(R.string.settings_cache_empty, room)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 15.dp, end = 15.dp, top = 6.dp, bottom = 14.dp),
                    )
                }
            },
            {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 15.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_cache_clear_title),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (state.usedBytes > 0) {
                                stringResource(R.string.settings_cache_clear_frees, formatCacheSize(state.usedBytes))
                            } else {
                                stringResource(R.string.settings_cache_clear_nothing)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = { confirmClear = true },
                        enabled = state.usedBytes > 0 && !state.clearing,
                    ) { Text(stringResource(R.string.settings_cache_clear_button)) }
                }
            },
        ),
    )

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.settings_cache_clear_dialog_title)) },
            text = { Text(stringResource(R.string.settings_cache_clear_dialog_body)) },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; viewModel.clear() }) {
                    Text(stringResource(R.string.settings_cache_clear_button))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.settings_cancel)) }
            },
        )
    }
}

/** "Stash: 14.7 GB" over a bar of the phone's storage: downloads, the song cache, other apps' share, the rest free. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PhoneStorageMeter(
    downloadsBytes: Long,
    downloadsOnPhone: Boolean,
    cacheBytes: Long,
    phoneTotal: Long,
    phoneFree: Long,
    stashBytes: Long,
) {
    val downloadsColor = MaterialTheme.colorScheme.primary
    val cacheColor = MaterialTheme.colorScheme.tertiary
    val otherColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    // Downloads on an SD card or USB drive are not on the phone's storage this bar measures.
    val barDownloads = if (downloadsOnPhone) downloadsBytes else 0L
    val otherBytes = (phoneTotal - phoneFree - barDownloads - cacheBytes).coerceAtLeast(0L)

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 14.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.settings_cache_stash_total, formatCacheSize(stashBytes)),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (phoneTotal > 0) {
                Text(
                    text = stringResource(R.string.settings_cache_phone_free, formatCacheSize(phoneFree)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (phoneTotal > 0) {
            Row(
                modifier = Modifier
                    .padding(top = 10.dp)
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
            ) {
                // The cache's share keeps a sliver so a small cache is still visible.
                val parts = listOf(
                    otherBytes to otherColor,
                    barDownloads to downloadsColor,
                    cacheBytes to cacheColor,
                )
                parts.forEach { (bytes, color) ->
                    if (bytes > 0) {
                        val w = (bytes.toFloat() / phoneTotal).coerceIn(0.006f, 1f)
                        Box(modifier = Modifier.weight(w).height(8.dp).background(color))
                    }
                }
                val free = 1f - parts.sumOf { it.first }.toFloat() / phoneTotal
                if (free > 0.001f) Box(modifier = Modifier.weight(free).height(8.dp))
            }
        }
        FlowRow(
            modifier = Modifier.padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            LegendItem(downloadsColor, stringResource(R.string.settings_cache_legend_downloads), formatCacheSize(downloadsBytes))
            LegendItem(cacheColor, stringResource(R.string.settings_cache_legend_song_cache), formatCacheSize(cacheBytes))
            if (phoneTotal > 0) LegendItem(otherColor, stringResource(R.string.settings_cache_legend_other), formatCacheSize(otherBytes))
        }
    }
}

@Composable
private fun LegendItem(color: Color, label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(color))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 6.dp, end = 6.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
