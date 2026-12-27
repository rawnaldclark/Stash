package com.stash.feature.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.stash.core.data.backup.AutoBackupEvery
import com.stash.core.data.backup.AutoBackupProblem
import com.stash.core.data.backup.AutoBackupState
import com.stash.core.data.backup.AutoBackups
import com.stash.feature.settings.components.SettingsChoice
import com.stash.feature.settings.components.SettingsChoiceSheet
import com.stash.feature.settings.components.SettingsKey
import com.stash.feature.settings.components.SettingsValueRow
import com.stash.feature.settings.components.settingsTarget
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Settings › Library & Storage › Automatic backups ([AutoBackups]). */
@HiltViewModel
class AutoBackupViewModel @Inject constructor(private val backups: AutoBackups) : ViewModel() {
    val state: StateFlow<AutoBackupState> = backups.state.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AutoBackupState())

    /** Off for null. [needsFolder] is called when there is no folder to save to yet, or not any more. */
    fun choose(every: AutoBackupEvery?, needsFolder: (AutoBackupEvery) -> Unit) {
        viewModelScope.launch {
            if (every == null) backups.turnOff() else if (!backups.turnOn(every)) needsFolder(every)
        }
    }

    fun setFolder(folder: Uri, every: AutoBackupEvery) {
        viewModelScope.launch { backups.setFolder(folder, every) }
    }
}

/** What the row says under its name. */
internal sealed interface AutoBackupLine {
    data class Words(@StringRes val text: Int) : AutoBackupLine

    /** "Last saved: 3 hours ago, 3:12 AM". */
    data class Saved(val at: Long) : AutoBackupLine
}

internal fun autoBackupLine(state: AutoBackupState, now: Long = System.currentTimeMillis()): AutoBackupLine = when {
    state.every == null -> AutoBackupLine.Words(R.string.settings_auto_backup_off_subtitle)
    state.problem == AutoBackupProblem.FOLDER -> AutoBackupLine.Words(R.string.settings_auto_backup_folder_gone_subtitle)
    state.problem == AutoBackupProblem.NOT_SAVED -> AutoBackupLine.Words(R.string.settings_auto_backup_not_saved_subtitle)
    else -> when (val at = state.lastSavedAt) {
        null -> AutoBackupLine.Words(R.string.settings_auto_backup_first_subtitle)
        // Android's own words for it are "0 minutes ago".
        in now - DateUtils.MINUTE_IN_MILLIS + 1..now -> AutoBackupLine.Words(R.string.settings_auto_backup_just_saved_subtitle)
        else -> AutoBackupLine.Saved(at)
    }
}

/**
 * The rows of the automatic backups, for the Backup & transfer card: how often, and while they are on, the folder. Choosing a
 * rhythm with no folder yet opens Android's folder picker; closing that without a pick leaves them as they were.
 */
@Composable
internal fun autoBackupRows(viewModel: AutoBackupViewModel): List<@Composable () -> Unit> {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var choosing by rememberSaveable { mutableStateOf(false) }
    // What to turn on once a folder is picked. Saveable: the picker is another app's screen, and this one can be made anew behind it.
    var pending by rememberSaveable { mutableStateOf(AutoBackupEvery.DAY) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            // Kept across restarts of the phone; without it the next backup couldn't be written.
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            viewModel.setFolder(uri, pending)
        }
    }
    val noPicker = stringResource(R.string.settings_auto_backup_no_picker)
    fun pickFolder(every: AutoBackupEvery) {
        pending = every
        try {
            picker.launch(state.folder)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, noPicker, Toast.LENGTH_LONG).show()
        }
    }

    if (choosing) {
        SettingsChoiceSheet<AutoBackupEvery?>(
            title = stringResource(R.string.settings_auto_backup_title),
            choices = listOf(
                SettingsChoice(null, stringResource(R.string.settings_auto_backup_off)),
                SettingsChoice(AutoBackupEvery.DAY, stringResource(R.string.settings_auto_backup_every_day)),
                SettingsChoice(AutoBackupEvery.WEEK, stringResource(R.string.settings_auto_backup_every_week)),
            ),
            selected = state.every,
            onSelect = { every -> viewModel.choose(every) { pickFolder(it) } },
            onDismiss = { choosing = false },
            footer = stringResource(R.string.settings_auto_backup_footer, AutoBackups.KEEP),
        )
    }

    val rhythm: @Composable () -> Unit = {
        SettingsValueRow(
            title = stringResource(R.string.settings_auto_backup_title),
            value = stringResource(
                when (state.every) {
                    null -> R.string.settings_auto_backup_off
                    AutoBackupEvery.DAY -> R.string.settings_auto_backup_every_day
                    AutoBackupEvery.WEEK -> R.string.settings_auto_backup_every_week
                },
            ),
            subtitle = when (val line = autoBackupLine(state)) {
                is AutoBackupLine.Words -> stringResource(line.text)
                is AutoBackupLine.Saved -> stringResource(
                    R.string.settings_auto_backup_saved_subtitle,
                    DateUtils.getRelativeDateTimeString(context, line.at, DateUtils.MINUTE_IN_MILLIS, DateUtils.WEEK_IN_MILLIS, 0).toString(),
                )
            },
            onClick = { choosing = true },
            modifier = Modifier.settingsTarget(SettingsKey.AUTO_BACKUP),
        )
    }
    val every = state.every ?: return listOf(rhythm)
    return listOf(
        rhythm,
        {
            SettingsValueRow(
                title = stringResource(R.string.settings_auto_backup_folder_title),
                value = state.folderName ?: stringResource(R.string.settings_auto_backup_folder_none),
                onClick = { pickFolder(every) },
            )
        },
    )
}
