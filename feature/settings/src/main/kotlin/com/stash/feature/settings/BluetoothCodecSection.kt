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
    if (!state.enabled) return null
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
