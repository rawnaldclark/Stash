package com.stash.feature.nowplaying.cast

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.buttons.TextButton
import com.stash.feature.nowplaying.R

/** What is different while a song plays in the phone's Tidal app, opened from the player's "Playing in your Tidal app" line. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TidalAppSheet(onStop: () -> Unit, onDismiss: () -> Unit) {
    val ground = com.stash.core.ui.theme.StashTheme.extendedColors.elevatedSurface
    StashModalBottomSheet(
        tvScrolls = true,
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ground,
        properties = com.stash.core.ui.components.sheetBarsFollow(ground),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 28.dp)) {
            Text(stringResource(R.string.tidal_playing_line), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(
                stringResource(R.string.tidal_sheet_lead),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
            )
            Fact(stringResource(R.string.tidal_sheet_quality), stringResource(R.string.tidal_sheet_quality_value))
            Fact(stringResource(R.string.tidal_sheet_volume), stringResource(R.string.tidal_sheet_volume_value))
            Fact(stringResource(R.string.tidal_sheet_sound), stringResource(R.string.tidal_sheet_off))
            Fact(stringResource(R.string.tidal_sheet_crossfade), stringResource(R.string.tidal_sheet_off))
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onStop, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text(stringResource(R.string.tidal_sheet_stop))
            }
        }
    }
}

@Composable
private fun Fact(name: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 11.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}
