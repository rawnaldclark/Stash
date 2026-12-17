package com.stash.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.media.bluetooth.BluetoothCodecUiState
import com.stash.core.media.bluetooth.CodecAccessState
import com.stash.core.media.bluetooth.RestoreResult
import com.stash.core.model.bluetooth.BluetoothCodecNames
import com.stash.core.model.bluetooth.BluetoothCodecProfile
import com.stash.core.model.bluetooth.BluetoothCodecTypes
import com.stash.feature.settings.components.SettingsKey
import com.stash.feature.settings.components.SettingsValueRow
import com.stash.feature.settings.components.settingsTarget

/**
 * Audio & Quality > Output > Bluetooth codec: one row opening [BluetoothCodecScreen].
 *
 * Its value is what the connected headphones are on right now ("LDAC · 990 kbps"),
 * or "Off" while the feature is switched off and "No headphones connected" when
 * there are none. The subtitle says when a restore is waiting or went wrong:
 * the reason the controller last gave (no Bluetooth permission, a device
 * permission the system still has to confirm, a phone that doesn't allow it), a
 * saved codec these headphones no longer offer, or a saved codec that differs
 * from the current one and is restored on the next reconnect or before the next
 * song. Nothing while all is well: the value already says it.
 */
@Composable
fun BluetoothCodecRow(
    onClick: () -> Unit,
    viewModel: BluetoothCodecViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    SettingsValueRow(
        title = stringResource(R.string.settings_bluetooth_codec_title),
        modifier = Modifier.settingsTarget(SettingsKey.BLUETOOTH_CODEC),
        value = codecRowValue(state),
        subtitle = codecRowSubtitle(state),
        onClick = onClick,
    )
}

@Composable
private fun codecRowValue(state: BluetoothCodecUiState): String {
    val current = state.status?.current
    return when {
        !state.enabled -> stringResource(R.string.settings_bluetooth_codec_value_off)
        state.device == null -> stringResource(R.string.settings_bluetooth_codec_value_none)
        current == null -> stringResource(R.string.settings_bluetooth_codec_value_reading)
        else -> codecLabel(current)
    }
}

@Composable
private fun codecRowSubtitle(state: BluetoothCodecUiState): String? {
    val saved = state.saved
    val current = state.status?.current
    return when {
        state.access == CodecAccessState.UNSUPPORTED -> stringResource(R.string.settings_bluetooth_codec_subtitle_unsupported)
        state.access == CodecAccessState.NO_PERMISSION -> stringResource(R.string.settings_bluetooth_codec_subtitle_needs_permission)
        state.access == CodecAccessState.NEEDS_ASSOCIATION -> stringResource(R.string.settings_bluetooth_codec_subtitle_needs_association)
        state.lastResult == RestoreResult.FAILED_NO_ASSOCIATION -> stringResource(R.string.settings_bluetooth_codec_subtitle_needs_association)
        state.lastResult == RestoreResult.FAILED -> stringResource(R.string.settings_bluetooth_codec_subtitle_failed)
        state.lastResult == RestoreResult.NOT_APPLICABLE -> stringResource(R.string.settings_bluetooth_codec_subtitle_not_applicable)
        saved != null && current != null && !saved.matches(current) ->
            stringResource(R.string.settings_bluetooth_codec_subtitle_waiting, saved.describe())
        else -> null
    }
}

/** "LDAC · 990 kbps", "aptX HD": the codec, and for LDAC its playback quality. The full settings are [BluetoothCodecProfile.describe]. */
internal fun codecLabel(profile: BluetoothCodecProfile): String {
    val quality = if (profile.codecType == BluetoothCodecTypes.LDAC) BluetoothCodecNames.ldacQuality(profile.codecSpecific1) else null
    return listOfNotNull(profile.codecName(), quality).joinToString(" · ")
}
