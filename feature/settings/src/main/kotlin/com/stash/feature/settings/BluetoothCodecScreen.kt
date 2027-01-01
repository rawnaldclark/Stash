package com.stash.feature.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.stash.core.ui.components.StashAlertDialog
import com.stash.core.ui.components.buttons.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.media.bluetooth.CodecAccessState
import com.stash.core.media.bluetooth.RestoreResult
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsRowPadH
import com.stash.feature.settings.components.SettingsRowPadV
import com.stash.feature.settings.components.SettingsScaffold
import com.stash.feature.settings.components.SettingsSectionLabel
import com.stash.feature.settings.components.SettingsToggleRow

@Composable
fun BluetoothCodecScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: BluetoothCodecViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val devices by viewModel.devices.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // The system's device-permission dialog is launched from an Activity; the context is usually one, wrapped or not.
    val activity = context.findActivity()
    val permission = viewModel.requiredPermission
    // Registered whatever the Android version (a launcher is a composable call); launched only where the
    // permission is asked for at runtime.
    var denied by rememberSaveable { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        denied = !granted
        // Granted or not, the controller looks again: its state says which it was.
        viewModel.refresh()
    }
    LifecycleResumeEffect(viewModel) {
        if (state.enabled) viewModel.refresh()
        onPauseOrDispose { }
    }
    val connected = state.device.takeIf { state.enabled }
    var forgetting by rememberSaveable { mutableStateOf<String?>(null) }

    SettingsScaffold(title = stringResource(R.string.settings_bluetooth_codec_title), onBack = onBack, modifier = modifier) {
        // -- The switch ---------------------------------------------------------
        SettingsGroupCard(
            rows = listOf {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_bluetooth_codec_switch_title),
                    subtitle = stringResource(R.string.settings_bluetooth_codec_switch_subtitle),
                    checked = state.enabled,
                    onCheckedChange = viewModel::setEnabled,
                )
            },
        )

        if (state.enabled) {
            // -- Connected now ------------------------------------------------------
            SettingsSectionLabel(stringResource(R.string.settings_bluetooth_codec_connected_section))
            val status = mutableListOf<@Composable () -> Unit>()
            connected?.let { device ->
                status += {
                    // Right after connecting the stack has no codec status for a moment: say so rather than show nothing.
                    val now = state.status?.current?.describe() ?: stringResource(R.string.settings_bluetooth_codec_value_reading)
                    CodecDeviceRow(
                        name = device.name,
                        line = stringResource(R.string.settings_bluetooth_codec_now, now),
                    )
                }
            }
            if (connected != null && state.status != null) {
                status += {
                    TextButton(
                        onClick = viewModel::saveCurrent,
                        enabled = !state.busy && state.access != CodecAccessState.UNSUPPORTED,
                        modifier = Modifier.padding(horizontal = SettingsRowPadH - 12.dp),
                    ) { Text(stringResource(R.string.settings_bluetooth_codec_save_current)) }
                }
            }
            when (state.access) {
                CodecAccessState.NO_PERMISSION -> status += {
                    CodecActionRow(
                        text = stringResource(R.string.settings_bluetooth_codec_no_permission_body),
                        button = stringResource(R.string.settings_bluetooth_codec_allow_access),
                        enabled = !state.busy,
                        onClick = {
                            when {
                                // Granted since the last look, in Android's settings say: look again.
                                permission == null || viewModel.hasBluetoothPermission(context) -> viewModel.refresh()
                                // Denied for good: Android answers without showing its dialog, so open the app's settings instead.
                                denied && activity != null && !ActivityCompat.shouldShowRequestPermissionRationale(activity, permission) ->
                                    context.startActivity(
                                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                                    )
                                else -> permissionLauncher.launch(permission)
                            }
                        },
                    )
                }
                CodecAccessState.NEEDS_ASSOCIATION -> status += {
                    CodecActionRow(
                        title = stringResource(R.string.settings_bluetooth_codec_authorize),
                        text = stringResource(R.string.settings_bluetooth_codec_needs_association_body),
                        button = stringResource(R.string.settings_bluetooth_codec_authorize_action),
                        enabled = !state.busy && activity != null,
                        onClick = { viewModel.requestAssociation(activity) },
                    )
                }
                CodecAccessState.UNSUPPORTED -> status += {
                    CodecTextRow(stringResource(R.string.settings_bluetooth_codec_unsupported_body))
                }
                CodecAccessState.NO_DEVICE -> if (connected == null) {
                    status += { CodecTextRow(stringResource(R.string.settings_bluetooth_codec_no_device_body)) }
                }
                CodecAccessState.READY -> Unit
            }
            if (status.isNotEmpty()) SettingsGroupCard(rows = status)
        }

        if (devices.isNotEmpty()) {
            SettingsSectionLabel(stringResource(R.string.settings_bluetooth_codec_saved_section))
        }
        devices.forEach { (address, profile) ->
            val isConnected = address.equals(connected?.address, ignoreCase = true)
            val name = connected?.takeIf { isConnected }?.name ?: profile.deviceName ?: address
            SettingsGroupCard(
                rows = listOf(
                    {
                        CodecDeviceRow(
                            name = name,
                            line = stringResource(R.string.settings_bluetooth_codec_saved, profile.describe()),
                            supporting = if (isConnected) {
                                if (state.busy) stringResource(R.string.settings_bluetooth_codec_busy) else restoreResultLabel(state.lastResult)
                            } else {
                                null
                            },
                            supportingIsError = isConnected && !state.busy && isError(state.lastResult),
                        )
                    },
                    {
                        TextButton(
                            onClick = { forgetting = address },
                            enabled = !isConnected || !state.busy,
                            modifier = Modifier.padding(horizontal = SettingsRowPadH - 12.dp),
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text(stringResource(R.string.settings_bluetooth_codec_forget)) }
                    },
                ),
            )
        }
    }

    forgetting?.let { address ->
        val name = connected?.takeIf { address.equals(it.address, ignoreCase = true) }?.name ?: devices[address]?.deviceName ?: address
        StashAlertDialog(
            onDismissRequest = { forgetting = null },
            title = { Text(stringResource(R.string.settings_bluetooth_codec_forget_title)) },
            text = { Text(stringResource(R.string.settings_bluetooth_codec_forget_body, name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        forgetting = null
                        viewModel.forget(address)
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.settings_bluetooth_codec_forget)) }
            },
            dismissButton = {
                TextButton(onClick = { forgetting = null }) { Text(stringResource(R.string.settings_cancel)) }
            },
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private fun isError(result: RestoreResult?): Boolean =
    result == RestoreResult.FAILED || result == RestoreResult.FAILED_NO_ASSOCIATION || result == RestoreResult.NOT_APPLICABLE

/** How the last restore went, in words; null when none has run for this connection. */
@Composable
internal fun restoreResultLabel(result: RestoreResult?): String? = when (result) {
    RestoreResult.APPLIED -> stringResource(R.string.settings_bluetooth_codec_result_applied)
    RestoreResult.ALREADY_SET -> stringResource(R.string.settings_bluetooth_codec_result_already_set)
    RestoreResult.NOT_APPLICABLE -> stringResource(R.string.settings_bluetooth_codec_result_not_applicable)
    RestoreResult.FAILED_NO_ASSOCIATION -> stringResource(R.string.settings_bluetooth_codec_result_failed_no_association)
    RestoreResult.FAILED -> stringResource(R.string.settings_bluetooth_codec_result_failed)
    null -> null
}

/** A headphones' name with a line under it, in a card: what it is on now, or what is saved for it. */
@Composable
private fun CodecDeviceRow(
    name: String,
    line: String,
    supporting: String? = null,
    supportingIsError: Boolean = false,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV),
    ) {
        Text(
            text = name,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = line,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (supporting != null) {
            Text(
                text = supporting,
                style = MaterialTheme.typography.bodySmall,
                color = if (supportingIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** A paragraph in a card with nothing to tap: what's in the way, or what to do next. */
@Composable
private fun CodecTextRow(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV),
    )
}

/**
 * What's in the way and the button that gets past it, on one row: the text wraps in what's left of
 * the width, the button stays at the end. The button brings its own 12 dp of padding, so the row's
 * end stops short by as much for its label to line up with the card's other text.
 */
@Composable
private fun CodecActionRow(
    text: String,
    button: String,
    onClick: () -> Unit,
    title: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = SettingsRowPadH, end = SettingsRowPadH - 12.dp, top = SettingsRowPadV, bottom = SettingsRowPadV),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            if (title != null) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        TextButton(onClick = onClick, enabled = enabled) { Text(button) }
    }
}
