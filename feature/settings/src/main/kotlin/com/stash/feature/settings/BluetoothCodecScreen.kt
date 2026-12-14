package com.stash.feature.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.media.bluetooth.CodecAccessState
import com.stash.core.media.bluetooth.ConnectedCodecDevice
import com.stash.core.media.bluetooth.RestoreResult
import com.stash.core.model.bluetooth.BluetoothCodecNames
import com.stash.core.model.bluetooth.BluetoothCodecProfile
import com.stash.core.model.bluetooth.BluetoothCodecTypes
import com.stash.core.model.bluetooth.LdacQuality
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.settings.components.SettingsChoice
import com.stash.feature.settings.components.SettingsChoiceSheet
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsRowPadH
import com.stash.feature.settings.components.SettingsRowPadV
import com.stash.feature.settings.components.SettingsScaffold
import com.stash.feature.settings.components.SettingsSectionLabel
import com.stash.feature.settings.components.SettingsToggleRow

// The flags of `BluetoothCodecConfig`. Each is a single bit, so what a device supports
// arrives as a bitmask and is tested with `and`; what Stash saves is one flag from here, or null.
private val SAMPLE_RATE_FLAGS = listOf(1, 2, 4, 8, 16, 32)
private val BITS_PER_SAMPLE_FLAGS = listOf(1, 2, 4)
private val CHANNEL_MODE_FLAGS = listOf(1, 2)
/** LDAC's playback qualities, from adaptive to the lowest bitrate; what "Use current settings" saves as 0 counts as adaptive too. */
private val LDAC_QUALITIES = listOf(LdacQuality.ADAPTIVE, LdacQuality.Kbps_990, LdacQuality.Kbps_660, LdacQuality.Kbps_330)
/** Every codec the editor offers headphones that aren't connected to say which ones they take. */
private val KNOWN_CODEC_TYPES = listOf(
    BluetoothCodecTypes.SBC,
    BluetoothCodecTypes.AAC,
    BluetoothCodecTypes.APTX,
    BluetoothCodecTypes.APTX_HD,
    BluetoothCodecTypes.LDAC,
    BluetoothCodecTypes.LC3,
    BluetoothCodecTypes.OPUS,
)

/** The sheet the editor has open: one per field of a headphones' saved settings. */
private enum class CodecField { CODEC, SAMPLE_RATE, BITS_PER_SAMPLE, CHANNEL_MODE, LDAC_QUALITY }

/** One headphones on the list: the address its settings are kept under, its name when it is the one connected, and its settings. */
private data class SavedHeadphones(val address: String, val connectedName: String?, val profile: BluetoothCodecProfile?)

/**
 * A draft for [rememberSaveable], so the editor survives a rotation: each optional flag as 0 when it
 * is null (no real flag is 0); an empty list is no draft.
 */
private val ProfileSaver = listSaver<BluetoothCodecProfile?, Any>(
    save = { profile ->
        if (profile == null) {
            emptyList()
        } else {
            listOf(
                profile.codecType,
                profile.sampleRate ?: 0,
                profile.bitsPerSample ?: 0,
                profile.channelMode ?: 0,
                profile.codecSpecific1,
                profile.codecSpecific2,
                profile.codecSpecific3,
                profile.codecSpecific4,
                profile.platformCodecId ?: -1L,
                profile.platformCodecName.orEmpty(),
            )
        }
    },
    restore = { values ->
        if (values.isEmpty()) {
            null
        } else {
            BluetoothCodecProfile(
                codecType = values[0] as Int,
                sampleRate = (values[1] as Int).takeIf { it != 0 },
                bitsPerSample = (values[2] as Int).takeIf { it != 0 },
                channelMode = (values[3] as Int).takeIf { it != 0 },
                codecSpecific1 = values[4] as Long,
                codecSpecific2 = values[5] as Long,
                codecSpecific3 = values[6] as Long,
                codecSpecific4 = values[7] as Long,
                platformCodecId = (values.getOrNull(8) as? Long)?.takeUnless { it == -1L },
                platformCodecName = (values.getOrNull(9) as? String)?.takeIf { it.isNotEmpty() },
            )
        }
    },
)

/**
 * Settings > Audio & Quality > Output > Bluetooth codec: the switch, what the connected headphones
 * are on right now (and what to do when Stash can't change it), and the settings kept per
 * headphones with "Use current", "Apply now", an editor and "Forget" (spec
 * 2026-12-13 bluetooth-codec-restore).
 *
 * The editor is a dialog with one line per field; each opens the same choice sheet the rest of
 * Settings uses. Its choices come from the connected headphones' own capabilities (the codec
 * status's `selectable` entries, which carry a bitmask per field), so nothing unsupported can be
 * picked; headphones that aren't connected can't say, so every known value is offered and the
 * controller reports when a saved one turns out not to apply. "Automatic" is saved as null and
 * sent to the headphones as "any".
 */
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
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Granted or not, the controller looks again: its state says which it was.
        viewModel.refresh()
    }
    // Back from the system settings with Bluetooth allowed, or from the quick settings with Bluetooth
    // turned on (the controller had no adapter to talk to): what was missing may be in place now.
    LifecycleResumeEffect(Unit) {
        if (viewModel.hasBluetoothPermission(context)) viewModel.refresh()
        onPauseOrDispose { }
    }

    val connected = state.device
    val headphones = listedDevices(devices, connected).map { entry ->
        val saved = entry.profile
        val reported = if (entry.connectedName != null && saved != null) {
            state.status?.selectable?.firstOrNull(saved::sameCodecAs)
                ?: state.status?.current?.takeIf(saved::sameCodecAs)
        } else null
        if (saved != null && reported != null) entry.copy(profile = saved.withCodec(reported)) else entry
    }
    var forgetting by rememberSaveable { mutableStateOf<String?>(null) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var draft by rememberSaveable(stateSaver = ProfileSaver) { mutableStateOf<BluetoothCodecProfile?>(null) }
    var field by rememberSaveable { mutableStateOf<CodecField?>(null) }
    // The editor starts from the saved settings, or for headphones that have none from what they are on now.
    val openEditor: (SavedHeadphones) -> Unit = { entry ->
        draft = entry.profile ?: state.status?.current ?: BluetoothCodecProfile(codecType = BluetoothCodecTypes.SBC)
        editing = entry.address
    }

    SettingsScaffold(title = stringResource(R.string.settings_bluetooth_codec_title), onBack = onBack, modifier = modifier) {
        // -- The switch ---------------------------------------------------------
        SettingsGroupCard(
            rows = listOf {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_bluetooth_codec_switch_title),
                    subtitle = stringResource(R.string.settings_bluetooth_codec_switch_subtitle),
                    checked = state.enabled,
                    // A phone that doesn't let apps change the codec: the switch stays off, as the card below says.
                    enabled = state.access != CodecAccessState.UNSUPPORTED,
                    onCheckedChange = viewModel::setEnabled,
                )
            },
        )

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
        state.status?.selectable?.map { it.codecName() }?.distinct()?.takeIf { it.isNotEmpty() }?.let { codecs ->
            status += {
                CodecDeviceRow(
                    name = stringResource(R.string.settings_bluetooth_codec_available),
                    line = codecs.joinToString(", "),
                )
            }
        }
        when (state.access) {
            CodecAccessState.NO_PERMISSION -> status += {
                CodecActionRow(
                    text = stringResource(R.string.settings_bluetooth_codec_no_permission_body),
                    button = stringResource(R.string.settings_bluetooth_codec_allow_access),
                    enabled = !state.busy,
                    onClick = {
                        // The permission already granted and still no access (Bluetooth off, no adapter): looking again is all there is to do.
                        if (permission != null && !viewModel.hasBluetoothPermission(context)) {
                            permissionLauncher.launch(permission)
                        } else {
                            viewModel.refresh()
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

        // -- Saved headphones ---------------------------------------------------
        if (headphones.isNotEmpty()) {
            SettingsSectionLabel(stringResource(R.string.settings_bluetooth_codec_saved_section))
        }
        headphones.forEach { entry ->
            val isConnected = entry.connectedName != null
            SettingsGroupCard(
                rows = listOf(
                    {
                        CodecDeviceRow(
                            name = entry.connectedName ?: entry.address,
                            line = entry.profile
                                ?.let { stringResource(R.string.settings_bluetooth_codec_saved, it.describe()) }
                                ?: stringResource(R.string.settings_bluetooth_codec_not_set),
                            // How the last restore went is said for the headphones it was for, where it matters.
                            supporting = if (isConnected) {
                                if (state.busy) stringResource(R.string.settings_bluetooth_codec_busy) else restoreResultLabel(state.lastResult)
                            } else {
                                null
                            },
                            supportingIsError = isConnected && !state.busy && isError(state.lastResult),
                        )
                    },
                    {
                        CodecButtonsRow(
                            connected = isConnected,
                            saved = entry.profile != null,
                            busy = state.busy,
                            // Reading and changing the codec needs the stack's answer, so only once it is being read.
                            canChange = state.access == CodecAccessState.READY,
                            onUseCurrent = viewModel::saveCurrent,
                            onApplyNow = viewModel::applyNow,
                            onEdit = { openEditor(entry) },
                            onForget = { forgetting = entry.address },
                        )
                    },
                ),
            )
        }
    }

    // -- Dialogs and sheets (each its own window, so they sit over the page) --------------------
    forgetting?.let { address ->
        val name = headphones.firstOrNull { it.address == address }?.connectedName ?: address
        AlertDialog(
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

    val editingAddress = editing
    val profile = draft
    if (editingAddress != null && profile != null) {
        val name = headphones.firstOrNull { it.address == editingAddress }?.connectedName ?: editingAddress
        val automatic = stringResource(R.string.settings_bluetooth_codec_automatic)
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(stringResource(R.string.settings_bluetooth_codec_editor_title, name)) },
            text = {
                Column {
                    CodecFieldRow(
                        title = stringResource(R.string.settings_bluetooth_codec_field_codec),
                        value = profile.codecName(),
                        onClick = { field = CodecField.CODEC },
                    )
                    CodecFieldRow(
                        title = stringResource(R.string.settings_bluetooth_codec_field_sample_rate),
                        value = profile.sampleRate?.let(BluetoothCodecNames::sampleRate) ?: automatic,
                        onClick = { field = CodecField.SAMPLE_RATE },
                    )
                    CodecFieldRow(
                        title = stringResource(R.string.settings_bluetooth_codec_field_bit_depth),
                        value = profile.bitsPerSample?.let(BluetoothCodecNames::bitsPerSample) ?: automatic,
                        onClick = { field = CodecField.BITS_PER_SAMPLE },
                    )
                    CodecFieldRow(
                        title = stringResource(R.string.settings_bluetooth_codec_field_channel_mode),
                        value = profile.channelMode?.let(BluetoothCodecNames::channelMode) ?: automatic,
                        onClick = { field = CodecField.CHANNEL_MODE },
                    )
                    if (profile.codecType == BluetoothCodecTypes.LDAC) {
                        CodecFieldRow(
                            title = stringResource(R.string.settings_bluetooth_codec_field_ldac_quality),
                            value = BluetoothCodecNames.ldacQuality(profile.codecSpecific1) ?: automatic,
                            onClick = { field = CodecField.LDAC_QUALITY },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        editing = null
                        viewModel.saveProfile(editingAddress, profile)
                    },
                    enabled = !state.busy,
                ) { Text(stringResource(R.string.settings_bluetooth_codec_save)) }
            },
            dismissButton = {
                TextButton(onClick = { editing = null }) { Text(stringResource(R.string.settings_cancel)) }
            },
        )
    }

    // The editor's sheets: over its dialog, which is still there when one closes.
    if (editingAddress != null && profile != null) {
        val selectable = state.status?.selectable.takeIf { editingAddress.equals(state.device?.address, ignoreCase = true) }
        val automatic = stringResource(R.string.settings_bluetooth_codec_automatic)
        val automaticHint = stringResource(R.string.settings_bluetooth_codec_automatic_hint)
        val dismiss = { field = null }
        when (field) {
            CodecField.CODEC -> SettingsChoiceSheet(
                title = stringResource(R.string.settings_bluetooth_codec_field_codec),
                choices = codecChoices(selectable).map { SettingsChoice(it, it.codecName()) },
                selected = codecChoices(selectable).firstOrNull(profile::sameCodecAs) ?: profile,
                onSelect = { draft = profile.withCodec(it) },
                onDismiss = dismiss,
            )
            CodecField.SAMPLE_RATE -> SettingsChoiceSheet(
                title = stringResource(R.string.settings_bluetooth_codec_field_sample_rate),
                choices = flagChoices(selectable, profile, SAMPLE_RATE_FLAGS, { it.sampleRate }, BluetoothCodecNames::sampleRate, automatic, automaticHint),
                selected = profile.sampleRate,
                onSelect = { draft = profile.copy(sampleRate = it) },
                onDismiss = dismiss,
            )
            CodecField.BITS_PER_SAMPLE -> SettingsChoiceSheet(
                title = stringResource(R.string.settings_bluetooth_codec_field_bit_depth),
                choices = flagChoices(selectable, profile, BITS_PER_SAMPLE_FLAGS, { it.bitsPerSample }, BluetoothCodecNames::bitsPerSample, automatic, automaticHint),
                selected = profile.bitsPerSample,
                onSelect = { draft = profile.copy(bitsPerSample = it) },
                onDismiss = dismiss,
            )
            CodecField.CHANNEL_MODE -> SettingsChoiceSheet(
                title = stringResource(R.string.settings_bluetooth_codec_field_channel_mode),
                choices = flagChoices(selectable, profile, CHANNEL_MODE_FLAGS, { it.channelMode }, BluetoothCodecNames::channelMode, automatic, automaticHint),
                selected = profile.channelMode,
                onSelect = { draft = profile.copy(channelMode = it) },
                onDismiss = dismiss,
            )
            CodecField.LDAC_QUALITY -> {
                val adaptiveHint = stringResource(R.string.settings_bluetooth_codec_ldac_adaptive_hint)
                SettingsChoiceSheet(
                    title = stringResource(R.string.settings_bluetooth_codec_field_ldac_quality),
                    choices = LDAC_QUALITIES.map { quality ->
                        SettingsChoice(quality, BluetoothCodecNames.ldacQuality(quality) ?: quality.toString(), if (quality == LdacQuality.ADAPTIVE) adaptiveHint else null)
                    },
                    // A 0 saved by "Use current settings" is adaptive too, so it is the one selected.
                    selected = if (profile.codecSpecific1 == 0L) LdacQuality.ADAPTIVE else profile.codecSpecific1,
                    onSelect = { draft = profile.copy(codecSpecific1 = it) },
                    onDismiss = dismiss,
                )
            }
            null -> Unit
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * The headphones on the list: the connected one first (with its saved settings when it has some),
 * then every other one Stash keeps settings for, by address. The store keys by uppercase MAC; the
 * connected device's address may come in any case, so they are matched ignoring it, and saved
 * settings are changed under the key they are already kept by.
 */
private fun listedDevices(devices: Map<String, BluetoothCodecProfile>, connected: ConnectedCodecDevice?): List<SavedHeadphones> {
    val savedOfConnected = connected?.let { device -> devices.entries.firstOrNull { it.key.equals(device.address, ignoreCase = true) } }
    val others = devices
        .filterKeys { address -> connected?.address?.equals(address, ignoreCase = true) != true }
        .toList()
        .sortedBy { it.first }
        .map { (address, profile) -> SavedHeadphones(address, connectedName = null, profile) }
    val first = connected?.let { SavedHeadphones(savedOfConnected?.key ?: it.address, it.name, savedOfConnected?.value) }
    return if (first != null) listOf(first) + others else others
}

/** The codecs to offer: those the connected headphones report, or every known one when they aren't connected. */
private fun codecChoices(selectable: List<BluetoothCodecProfile>?): List<BluetoothCodecProfile> =
    selectable?.distinctBy { it.platformCodecId ?: it.codecType }
        ?: KNOWN_CODEC_TYPES.map { BluetoothCodecProfile(it) }

/**
 * "Automatic" (null: the headphones pick) and then every [flags] value the headphones report for
 * [profile]: [maskOf] reads that field of the codec's `selectable` entry, which carries a
 * bitmask. No entry for the codec (headphones not connected, or the stack still reading) means
 * nothing is known, so every value is offered; an entry with a zero mask means the headphones
 * said they take none, so only "Automatic" is.
 */
private fun flagChoices(
    selectable: List<BluetoothCodecProfile>?,
    profile: BluetoothCodecProfile,
    flags: List<Int>,
    maskOf: (BluetoothCodecProfile) -> Int?,
    label: (Int) -> String?,
    automatic: String,
    automaticHint: String,
): List<SettingsChoice<Int?>> {
    val mask = selectable?.firstOrNull(profile::sameCodecAs)?.let(maskOf)
    return listOf(SettingsChoice<Int?>(null, automatic, automaticHint)) + flags
        .filter { mask == null || (mask and it) != 0 }
        .mapNotNull { flag -> label(flag)?.let { SettingsChoice<Int?>(flag, it) } }
}

/**
 * The settings moved to [codec]. The codec-specific fields belong to the codec, so another
 * codec starts them over; LDAC's first one is its playback quality, which starts at adaptive.
 */
private fun BluetoothCodecProfile.withCodec(codec: BluetoothCodecProfile): BluetoothCodecProfile =
    if (sameCodecAs(codec)) {
        copy(codecType = codec.codecType, platformCodecId = codec.platformCodecId ?: platformCodecId,
            platformCodecName = codec.platformCodecName ?: platformCodecName)
    } else {
        BluetoothCodecProfile(codec.codecType, platformCodecId = codec.platformCodecId, platformCodecName = codec.platformCodecName)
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

/**
 * A headphones' actions, as text buttons that wrap onto another line when the card is narrow.
 * [canChange] is off while something is already being applied or the stack isn't answering: the
 * buttons about the headphones' current codec wait for that; editing and forgetting saved settings don't.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CodecButtonsRow(
    connected: Boolean,
    saved: Boolean,
    busy: Boolean,
    canChange: Boolean,
    onUseCurrent: () -> Unit,
    onApplyNow: () -> Unit,
    onEdit: () -> Unit,
    onForget: () -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(start = SettingsRowPadH - 12.dp, end = SettingsRowPadH - 12.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        // Only for the headphones that are connected: they are about what the headphones are on now.
        if (connected) {
            TextButton(onClick = onUseCurrent, enabled = canChange) { Text(stringResource(R.string.settings_bluetooth_codec_use_current)) }
            if (saved) {
                TextButton(onClick = onApplyNow, enabled = canChange) { Text(stringResource(R.string.settings_bluetooth_codec_apply_now)) }
            }
        }
        TextButton(onClick = onEdit, enabled = !busy) { Text(stringResource(R.string.settings_bluetooth_codec_edit)) }
        // Nothing to forget until something is saved.
        if (saved) {
            TextButton(
                onClick = onForget,
                enabled = !busy,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(stringResource(R.string.settings_bluetooth_codec_forget)) }
        }
    }
}

/** One field of the editor: its name, its value in the accent colour and a chevron. Tapping it opens the field's sheet. */
@Composable
private fun CodecFieldRow(title: String, value: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = StashTheme.extendedColors.textTertiary,
        )
    }
}
