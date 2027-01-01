package com.stash.feature.sync.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.tvFocusRing
import com.stash.feature.sync.R

/** Minutes go in fives with the remote: one press each, and nobody needs the sync at 3:07. */
private const val MINUTE_STEP = 5

/**
 * The sync time for a TV's remote: the hour, the minutes and AM or PM, each with an arrow over and under it to press.
 * Material's clock is for a finger: the remote can stand on its numbers, but pressing one does nothing.
 */
@Composable
internal fun TvTimePicker(hour: Int, minute: Int, onChange: (hour: Int, minute: Int) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        Steps(
            text = "${hourOnClock(hour)}",
            up = stringResource(R.string.sync_time_hour_later),
            down = stringResource(R.string.sync_time_hour_earlier),
        ) { onChange((hour + it).mod(24), minute) }
        Text(":", style = MaterialTheme.typography.displaySmall)
        Steps(
            text = "%02d".format(minute),
            up = stringResource(R.string.sync_time_minutes_later),
            down = stringResource(R.string.sync_time_minutes_earlier),
        ) { onChange(hour, stepMinute(minute, it)) }
        val switch = stringResource(R.string.sync_time_am_pm)
        Steps(text = if (hour < 12) "AM" else "PM", up = switch, down = switch) { onChange((hour + 12).mod(24), minute) }
    }
}

@Composable
private fun Steps(text: String, up: String, down: String, onStep: (Int) -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(onClick = { onStep(1) }, modifier = Modifier.tvFocusRing(CircleShape)) {
            Icon(Icons.Default.KeyboardArrowUp, contentDescription = up)
        }
        Text(text, style = MaterialTheme.typography.displaySmall, color = MaterialTheme.colorScheme.onSurface)
        IconButton(onClick = { onStep(-1) }, modifier = Modifier.tvFocusRing(CircleShape)) {
            Icon(Icons.Default.KeyboardArrowDown, contentDescription = down)
        }
    }
}

/** 0 to 23 as a 12-hour clock says it. */
internal fun hourOnClock(hour: Int): Int = (hour + 11).mod(12) + 1

/** The next ([by] 1) or the last (-1) five minutes, round the hour: 3:07 goes to 3:10 or 3:05. The hour stays. */
internal fun stepMinute(minute: Int, by: Int): Int {
    val step = if (by > 0) minute / MINUTE_STEP + 1 else (minute + MINUTE_STEP - 1) / MINUTE_STEP - 1
    return (step * MINUTE_STEP).mod(60)
}
