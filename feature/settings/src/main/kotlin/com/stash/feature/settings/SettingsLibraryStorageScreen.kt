package com.stash.feature.settings

import com.stash.core.ui.components.StashAlertDialog
import com.stash.core.ui.components.buttons.OutlinedButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.feature.settings.components.settingsTarget
import com.stash.feature.settings.components.SettingsKey
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.annotation.StringRes
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.data.db.BackupExportScope
import com.stash.core.data.db.BackupImportScope
import com.stash.core.data.weblibrary.WebLibraryFile
import com.stash.core.model.DownloadNetworkMode
import com.stash.core.ui.components.GlassCard
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsValueRow
import com.stash.feature.settings.components.SettingsRowPadV
import com.stash.feature.settings.components.SettingsRowPadH
import com.stash.feature.settings.components.SettingsChoiceSheet
import com.stash.feature.settings.components.SettingsChoice
import com.stash.feature.settings.components.SettingsNavRow
import com.stash.feature.settings.components.SettingsScaffold
import com.stash.feature.settings.components.SettingsSectionLabel
import com.stash.feature.settings.components.SettingsToggleRow

/**
 * One radio choice of the import dialog (issue #235).
 *
 * @property scope        What the backup restores — passed straight to the VM.
 * @property labelRes     Short option title resource.
 * @property descriptionRes One-line consequence summary shown under the label.
 * @property confirmLabelRes Verb on the confirm button ("Merge", "Overwrite All"…).
 * @property destructive  True when the action REPLACES existing data; renders
 *                        the row and the confirm button in the error color.
 */
/** One choice in the export dialog: what to carry, and what to call the file. */
private data class ExportScopeOption(
    val scope: BackupExportScope,
    @param:StringRes val labelRes: Int,
    @param:StringRes val descriptionRes: Int,
    val fileName: String,
)

/**
 * Export was all-or-nothing: the whole database plus every settings file,
 * 12.7 MB on a real library and mostly machinery nobody wants to move. Likes
 * first, because it is the one most people actually want to carry.
 */
private val exportScopeOptions = listOf(
    ExportScopeOption(
        scope = BackupExportScope.LIKES_ONLY,
        labelRes = R.string.settings_backup_export_scope_likes_only_label,
        descriptionRes = R.string.settings_backup_export_scope_likes_only_desc,
        fileName = "stash-likes.zip",
    ),
    ExportScopeOption(
        scope = BackupExportScope.EVERYTHING,
        labelRes = R.string.settings_backup_export_scope_everything_label,
        descriptionRes = R.string.settings_backup_export_scope_everything_desc,
        fileName = "stash-backup.zip",
    ),
    ExportScopeOption(
        scope = BackupExportScope.LIBRARY_ONLY,
        labelRes = R.string.settings_backup_export_scope_library_only_label,
        descriptionRes = R.string.settings_backup_export_scope_library_only_desc,
        fileName = "stash-library.zip",
    ),
    ExportScopeOption(
        scope = BackupExportScope.SETTINGS_ONLY,
        labelRes = R.string.settings_backup_export_scope_settings_only_label,
        descriptionRes = R.string.settings_backup_export_scope_settings_only_desc,
        fileName = "stash-settings.zip",
    ),
)

private data class ImportScopeOption(
    val scope: BackupImportScope,
    @param:StringRes val labelRes: Int,
    @param:StringRes val descriptionRes: Int,
    @param:StringRes val confirmLabelRes: Int,
    val destructive: Boolean,
)

private val importScopeOptions = listOf(
    ImportScopeOption(
        scope = BackupImportScope.LIBRARY_MERGE,
        labelRes = R.string.settings_backup_import_scope_merge_label,
        descriptionRes = R.string.settings_backup_import_scope_merge_desc,
        confirmLabelRes = R.string.settings_backup_import_scope_merge_confirm,
        destructive = false,
    ),
    ImportScopeOption(
        scope = BackupImportScope.LIBRARY_REPLACE,
        labelRes = R.string.settings_backup_import_scope_replace_library_label,
        descriptionRes = R.string.settings_backup_import_scope_replace_library_desc,
        confirmLabelRes = R.string.settings_backup_import_scope_replace_library_confirm,
        destructive = true,
    ),
    ImportScopeOption(
        scope = BackupImportScope.SETTINGS_REPLACE,
        labelRes = R.string.settings_backup_import_scope_restore_settings_label,
        descriptionRes = R.string.settings_backup_import_scope_restore_settings_desc,
        confirmLabelRes = R.string.settings_backup_import_scope_restore_settings_confirm,
        destructive = true,
    ),
    ImportScopeOption(
        scope = BackupImportScope.EVERYTHING_REPLACE,
        labelRes = R.string.settings_backup_import_scope_replace_everything_label,
        descriptionRes = R.string.settings_backup_import_scope_replace_everything_desc,
        confirmLabelRes = R.string.settings_backup_import_scope_replace_everything_confirm,
        destructive = true,
    ),
)

@Composable
private fun DownloadNetworkMode.displayLabel(): String = when (this) {
    DownloadNetworkMode.WIFI_AND_CHARGING -> stringResource(R.string.settings_download_mode_wifi_charging_label)
    DownloadNetworkMode.WIFI_ANY -> stringResource(R.string.settings_download_mode_wifi_any_label)
    DownloadNetworkMode.ANY_NETWORK -> stringResource(R.string.settings_download_mode_any_network_label)
}

@Composable
private fun DownloadNetworkMode.displayDescription(): String = when (this) {
    DownloadNetworkMode.WIFI_AND_CHARGING -> stringResource(R.string.settings_download_mode_wifi_charging_desc)
    DownloadNetworkMode.WIFI_ANY -> stringResource(R.string.settings_download_mode_wifi_any_desc)
    DownloadNetworkMode.ANY_NETWORK -> stringResource(R.string.settings_download_mode_any_network_desc)
}

@Composable
private fun com.stash.core.data.prefs.LibraryLayout.displayLabel(): String = when (this) {
    com.stash.core.data.prefs.LibraryLayout.ARTIST_ALBUM -> stringResource(R.string.settings_storage_layout_artist_album_label)
    com.stash.core.data.prefs.LibraryLayout.SINGLE_FOLDER -> stringResource(R.string.settings_storage_layout_single_folder_label)
    com.stash.core.data.prefs.LibraryLayout.PLAYLIST -> stringResource(R.string.settings_storage_layout_playlist_label)
}

@Composable
private fun com.stash.core.data.prefs.LibraryLayout.displayDescription(): String = when (this) {
    com.stash.core.data.prefs.LibraryLayout.ARTIST_ALBUM -> stringResource(R.string.settings_storage_layout_artist_album_desc)
    com.stash.core.data.prefs.LibraryLayout.SINGLE_FOLDER -> stringResource(R.string.settings_storage_layout_single_folder_desc)
    com.stash.core.data.prefs.LibraryLayout.PLAYLIST -> stringResource(R.string.settings_storage_layout_playlist_desc)
}

/**
 * The Library & Storage spoke of the hub-and-spoke Settings redesign.
 *
 * Behavior-preserving relocation of the Downloads-network-mode picker, the
 * Stash Mixes (beta) toggle, the Library Health drilldown, and the full
 * Storage section (database backup, storage meter, download-location picker,
 * and the move-library state machine) from the monolithic [SettingsScreen].
 *
 * This is the most STATEFUL relocation: it re-homes the canonical host-level
 * [treePicker] (which handles both [LibStoragePickerIntent]s; an import's
 * restored folder is asked for by [RestoredFolderQuestion]), the export/import
 * activity-result launchers, and both backup dialogs. Every control calls the SAME
 * [SettingsViewModel] method the old screen used; no logic is changed.
 *
 * Transient duplication: [LibStoragePickerIntent], [LibStorageMoveLibrarySection],
 * and [libStorageFormatBytes] are copied verbatim from [SettingsScreen] (only
 * renamed with a `LibStorage`/`libStorage` prefix — top-level `private`
 * declarations still collide on name across files in the same package, so the
 * monolith's `PickerIntent` / `MoveLibrarySection` / `formatBytes` would clash).
 * The monolith keeps its copies until the Task D1 cutover deletes them there.
 */
@Composable
fun SettingsLibraryStorageScreen(
    onBack: () -> Unit,
    onNavigateToLibraryHealth: () -> Unit,
    modifier: Modifier = Modifier,
    /** Shrink my library: the downloads converted to smaller files. */
    onNavigateToShrinkLibrary: () -> Unit = {},
    /**
     * Your Stash, the link's page (spec 2026-10-10 link-sync §2.1, where it was "Link Stash on the web"; owner decision D21);
     * null while the link is switched off in this build.
     */
    onNavigateToYourStash: (() -> Unit)? = null,
    /** Opened from Your Stash's Backups: that existing action starts once on arrival (the export choice, or the file picker). */
    backupShortcut: com.stash.feature.settings.weblink.BackupShortcut? = null,
    /** Your record, full screen (its Settings rows open it once something was imported); null where it can't be opened. */
    onOpenRecord: (() -> Unit)? = null,
    /** Your record's Last.fm rows (feature:record's, handed over by the app so Settings needs no dependency on it). */
    yourRecordLastfm: (@Composable () -> List<@Composable () -> Unit>)? = null,
    /** Your record's rows for the mixes (feature:record's: "Use your record in mixes", "Kept out of your mixes"). */
    yourRecordInMixes: (@Composable () -> List<@Composable () -> Unit>)? = null,
    /** Stash Bot's page: while it is off, that is where it asks to be turned on. */
    onOpenStashBot: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
    webExport: WebLibraryExportViewModel = hiltViewModel(),
    webImport: WebLibraryImportViewModel = hiltViewModel(),
    listeningHistory: ListeningHistorySettingsViewModel = hiltViewModel(),
    stashBot: StashBotSettingsViewModel = hiltViewModel(),
    yourRecord: YourRecordSettingsViewModel = hiltViewModel(),
    autoBackup: AutoBackupViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val webExportState by webExport.state.collectAsStateWithLifecycle()
    val extendedColors = StashTheme.extendedColors

    LaunchedEffect(viewModel) {
        viewModel.refreshStorageUsage()
    }
    RestoredFolderQuestion(viewModel)

    SettingsScaffold(title = stringResource(R.string.settings_library_storage_title), onBack = onBack, modifier = modifier) {
        val context = LocalContext.current
        val contentResolver = context.contentResolver
        // Tracks what action the user intended when they tapped the folder
        // picker. "SetOnly" = redirect new downloads; "SetAndMove" = also start
        // the library migration to the picked folder as soon as it's granted.
        // Saveable: rotating (or "Don't keep activities") while the picker is
        // up used to reset this to SetOnly. A restore's re-grant has a picker
        // of its own ([RestoredFolderQuestion]).
        var pendingLibStoragePickerIntent by rememberSaveable { mutableStateOf(LibStoragePickerIntent.SetOnly) }
        val treePicker = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocumentTree(),
        ) { uri ->
            if (uri != null) {
                // Take a persistable permission BEFORE handing the URI to the
                // VM — without this, the permission is revoked when the app
                // is backgrounded and the persisted URI becomes useless.
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
                viewModel.setExternalStorageUri(uri)
                when (pendingLibStoragePickerIntent) {
                    LibStoragePickerIntent.SetAndMove -> viewModel.startMoveLibrary(uri)
                    LibStoragePickerIntent.SetOnly -> Unit
                }
            }
            pendingLibStoragePickerIntent = LibStoragePickerIntent.SetOnly
        }
        // Survives the file picker (and process death behind it), which is why
        // it is saveable rather than a plain remember.
        var exportScopeName by rememberSaveable { mutableStateOf(BackupExportScope.LIKES_ONLY.name) }
        var showExportScopeDialog by rememberSaveable { mutableStateOf(false) }
        val exportLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/zip"),
        ) { uri ->
            if (uri != null) viewModel.onExportDatabase(uri, BackupExportScope.valueOf(exportScopeName))
        }
        // "Import from Stash on the web": a library file from the web player (or another phone), then the picker.
        val webImportLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri -> if (uri != null) webImport.read(uri) }
        val importLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri -> if (uri != null) viewModel.onImportDatabase(uri) }

        // Your Stash's Backups rows land here with their action already started, once: not again after a rotation, or
        // when Back returns to this page.
        var backupShortcutDone by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(backupShortcut) {
            if (backupShortcut == null || backupShortcutDone) return@LaunchedEffect
            backupShortcutDone = true
            when (backupShortcut) {
                com.stash.feature.settings.weblink.BackupShortcut.BACK_UP -> showExportScopeDialog = true
                com.stash.feature.settings.weblink.BackupShortcut.RESTORE -> importLauncher.launch(BACKUP_FILE_TYPES)
            }
        }

        // -- Discovery: Stash Mixes, Stash Bot, when background work may run, Qobuz on Home --
        var showNetworkSheet by rememberSaveable { mutableStateOf(false) }
        SettingsSectionLabel(stringResource(R.string.settings_discovery_section))
        SettingsGroupCard(
            rows = listOf(
                {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_stash_mixes_title),
                        modifier = Modifier.settingsTarget(SettingsKey.STASH_MIXES),
                        subtitle = if (uiState.stashMixesEnabled) {
                            stringResource(R.string.settings_stash_mixes_subtitle_enabled)
                        } else {
                            stringResource(R.string.settings_stash_mixes_subtitle_disabled)
                        },
                        checked = uiState.stashMixesEnabled,
                        onCheckedChange = viewModel::onStashMixesEnabledChanged,
                    )
                },
                {
                    val botOn by stashBot.on.collectAsStateWithLifecycle()
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_stash_bot_title),
                        modifier = Modifier.settingsTarget(SettingsKey.STASH_BOT),
                        subtitle = stringResource(if (botOn) R.string.settings_stash_bot_subtitle_on else R.string.settings_stash_bot_subtitle_off),
                        checked = botOn,
                        onCheckedChange = { on -> if (on) onOpenStashBot() else stashBot.turnOff() },
                    )
                },
                {
                    // Gates the background discovery + tag-enrichment workers (constraintsFor).
                    SettingsValueRow(
                        title = stringResource(R.string.settings_download_recommendations_title),
                        modifier = Modifier.settingsTarget(SettingsKey.DOWNLOAD_RECOMMENDATIONS),
                        value = uiState.downloadNetworkMode.displayLabel(),
                        onClick = { showNetworkSheet = true },
                    )
                },
                {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_qobuz_discovery_title),
                        modifier = Modifier.settingsTarget(SettingsKey.QOBUZ_DISCOVERY),
                        subtitle = if (uiState.qobuzDiscoveryEnabled) {
                            stringResource(R.string.settings_qobuz_discovery_subtitle_enabled)
                        } else {
                            stringResource(R.string.settings_qobuz_discovery_subtitle_disabled)
                        },
                        checked = uiState.qobuzDiscoveryEnabled,
                        onCheckedChange = viewModel::onQobuzDiscoveryEnabledChanged,
                    )
                },
            ),
        )
        if (showNetworkSheet) {
            SettingsChoiceSheet(
                title = stringResource(R.string.settings_download_recommendations_title),
                choices = DownloadNetworkMode.entries.map { SettingsChoice(it, it.displayLabel(), it.displayDescription()) },
                selected = uiState.downloadNetworkMode,
                onSelect = viewModel::onDownloadNetworkModeChanged,
                onDismiss = { showNetworkSheet = false },
            )
        }

        // -- Library Health ---------------------------------------------------
        SettingsSectionLabel(stringResource(R.string.settings_library_section))
        var showListeningHistory by rememberSaveable { mutableStateOf(false) }
        val libraryRows = mutableListOf<@Composable () -> Unit>(
            {
                SettingsNavRow(
                    title = stringResource(R.string.settings_library_health_title),
                    modifier = Modifier.settingsTarget(SettingsKey.LIBRARY_HEALTH),
                    onClick = onNavigateToLibraryHealth,
                )
            },
        )
        // Pick 3: pause or clear what this phone remembers about what you play.
        libraryRows += {
            val historyPaused by listeningHistory.paused.collectAsStateWithLifecycle()
            SettingsNavRow(
                title = stringResource(R.string.settings_listening_history_title),
                modifier = Modifier.settingsTarget(SettingsKey.LISTENING_HISTORY),
                subtitle = if (historyPaused) {
                    stringResource(R.string.settings_listening_history_paused_subtitle)
                } else {
                    stringResource(R.string.settings_listening_history_active_subtitle)
                },
                onClick = { showListeningHistory = true },
            )
        }
        if (onNavigateToYourStash != null) {
            libraryRows += {
                SettingsNavRow(
                    title = stringResource(R.string.settings_your_stash_title),
                    subtitle = stringResource(R.string.settings_your_stash_nav_subtitle),
                    onClick = onNavigateToYourStash,
                )
            }
        }
        SettingsGroupCard(rows = libraryRows)
        if (showListeningHistory) {
            com.stash.feature.settings.components.ListeningHistorySheet(
                viewModel = listeningHistory,
                onDismiss = { showListeningHistory = false },
            )
        }

        // -- Your record: a Spotify export brought in, a newer copy, removing it, the Home card's invitation --
        YourRecordSettingsSection(yourRecord, onOpenRecord, yourRecordLastfm, yourRecordInMixes)

        // -- Cloud folders (Dropbox / OneDrive; only once an account is connected) --
        com.stash.feature.settings.cloud.CloudFoldersSection(
            viewModel = androidx.hilt.navigation.compose.hiltViewModel(),
        )

        // -- Storage ----------------------------------------------------------
        SettingsSectionLabel(stringResource(R.string.settings_storage_section))

        val externalTree = uiState.externalTreeUri
        val externalFolderFallback = stringResource(R.string.settings_storage_external_folder_fallback)
        // Derive a human-readable folder name from the tree URI without
        // pulling the documentfile dep into this module. Tree URIs look like
        // `content://com.android.externalstorage.documents/tree/primary%3AMusic%2FStash`
        // — after decoding, the last path segment after the colon is the
        // visible folder.
        val externalFolderName = remember(externalTree, externalFolderFallback) {
            externalTree?.lastPathSegment
                ?.substringAfterLast(':', "")
                ?.substringAfterLast('/', "")
                ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
                ?.takeIf { it.isNotBlank() }
                ?: externalTree?.let { externalFolderFallback }
                ?: ""
        }
        val internalPath = remember(context) {
            java.io.File(context.filesDir, "music").absolutePath
        }

        val databaseBackupState = uiState.databaseBackupState
        if (databaseBackupState !is DatabaseBackupState.Idle) {
            AlertDialog(
                onDismissRequest = {
                    viewModel.onDismissDatabaseBackupStatus(byButton = false)
                },
                containerColor = MaterialTheme.colorScheme.surface,
                shape = MaterialTheme.shapes.large,
                title = {
                    Text(
                        text = when (databaseBackupState) {
                            DatabaseBackupState.Exporting -> stringResource(R.string.settings_backup_status_exporting_title)
                            DatabaseBackupState.Importing -> stringResource(R.string.settings_backup_status_importing_title)
                            is DatabaseBackupState.Success -> stringResource(R.string.settings_backup_status_success_title)
                            is DatabaseBackupState.Error -> stringResource(R.string.settings_backup_status_error_title)
                        },
                        style = MaterialTheme.typography.titleLarge,
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        when (val state = databaseBackupState) {
                            DatabaseBackupState.Exporting, DatabaseBackupState.Importing -> {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Text(
                                    text = stringResource(R.string.settings_backup_status_processing),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            is DatabaseBackupState.Success -> {
                                Text(
                                    text = state.message,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            is DatabaseBackupState.Error -> {
                                Text(
                                    text = state.message,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    if (databaseBackupState is DatabaseBackupState.Success ||
                        databaseBackupState is DatabaseBackupState.Error) {
                        TextButton(onClick = { viewModel.onDismissDatabaseBackupStatus() }) {
                            Text(stringResource(R.string.settings_backup_status_ok))
                        }
                    }
                },
            )
        }

        // "Export for Stash on the web": the picker, then a file (or a send to a linked browser), then what went.
        WebLibraryExportSheet(webExport)
        WebLibraryImportSheets(webImport)

        if (showExportScopeDialog) {
            var selected by remember { mutableStateOf(BackupExportScope.valueOf(exportScopeName)) }
            val chosen = exportScopeOptions.first { it.scope == selected }
            AlertDialog(
                onDismissRequest = { showExportScopeDialog = false },
                containerColor = MaterialTheme.colorScheme.surface,
                shape = MaterialTheme.shapes.large,
                title = { Text(text = stringResource(R.string.settings_backup_export_dialog_title), style = MaterialTheme.typography.titleLarge) },
                text = {
                    Column {
                        Text(
                            text = stringResource(R.string.settings_backup_export_dialog_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Column(modifier = Modifier.selectableGroup()) {
                            exportScopeOptions.forEach { option ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .tvFocusRingAround(above = 0.dp)
                                        .selectable(
                                            selected = selected == option.scope,
                                            role = Role.RadioButton,
                                            onClick = { selected = option.scope },
                                        )
                                        .padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(selected = selected == option.scope, onClick = null)
                                    Column(modifier = Modifier.padding(start = 8.dp)) {
                                        Text(
                                            text = stringResource(option.labelRes),
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = stringResource(option.descriptionRes),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            exportScopeName = selected.name
                            showExportScopeDialog = false
                            exportLauncher.launch(chosen.fileName)
                        },
                    ) { Text(stringResource(R.string.settings_backup_export_choose_file_button)) }
                },
                dismissButton = {
                    TextButton(onClick = { showExportScopeDialog = false }) { Text(stringResource(R.string.settings_cancel)) }
                },
            )
        }

        if (uiState.showImportConfirmation) {
            // Issue #235: importing is no longer all-or-nothing. The user picks
            // WHAT the backup restores — merge-into-library is the default
            // because it can't destroy anything. Selection lives in composition
            // on purpose: dismissing/reopening the dialog resets to Merge.
            var selectedScope by remember { mutableStateOf(BackupImportScope.LIBRARY_MERGE) }
            val option = importScopeOptions.first { it.scope == selectedScope }

            StashAlertDialog(
                onDismissRequest = viewModel::onCancelImportDatabase,
                containerColor = MaterialTheme.colorScheme.surface,
                shape = MaterialTheme.shapes.large,
                title = {
                    Text(
                        text = stringResource(R.string.settings_backup_import_dialog_title),
                        style = MaterialTheme.typography.titleLarge,
                    )
                },
                text = {
                    Column {
                        Text(
                            text = stringResource(R.string.settings_backup_import_dialog_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Column(modifier = Modifier.selectableGroup()) {
                            importScopeOptions.forEach { option ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .tvFocusRingAround(above = 0.dp)
                                        .selectable(
                                            selected = selectedScope == option.scope,
                                            role = Role.RadioButton,
                                            onClick = { selectedScope = option.scope },
                                        )
                                        .padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(
                                        selected = selectedScope == option.scope,
                                        onClick = null,
                                    )
                                    Column(modifier = Modifier.padding(start = 8.dp)) {
                                        Text(
                                            text = stringResource(option.labelRes),
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = if (option.destructive) {
                                                MaterialTheme.colorScheme.error
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            },
                                        )
                                        Text(
                                            text = stringResource(option.descriptionRes),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                        if (option.destructive) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.settings_backup_import_destructive_warning),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = { viewModel.onConfirmImportDatabase(selectedScope) },
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = if (option.destructive) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        ),
                    ) {
                        Text(stringResource(option.confirmLabelRes))
                    }
                },
                dismissButton = {
                    TextButton(onClick = viewModel::onCancelImportDatabase) {
                        Text(stringResource(R.string.settings_cancel))
                    }
                },
            )
        }

        // -- Storage: where downloads go and how they are filed ---------------------------
        var showLayoutSheet by rememberSaveable { mutableStateOf(false) }
        val storageRows = mutableListOf<@Composable () -> Unit>()
        storageRows += {
            StorageInfoRow(
                modifier = Modifier.settingsTarget(SettingsKey.STORAGE_USED),
                title = stringResource(R.string.settings_storage_used_label),
                value = pluralStringResource(R.plurals.settings_storage_tracks, uiState.totalTracks, uiState.totalTracks) +
                    " · " + libStorageFormatBytes(uiState.totalStorageBytes),
            )
        }
        storageRows += {
            val run by hiltViewModel<com.stash.feature.settings.shrink.ShrinkRowViewModel>().run.collectAsStateWithLifecycle()
            SettingsNavRow(
                title = stringResource(R.string.shrink_title),
                modifier = Modifier.settingsTarget(SettingsKey.SHRINK_LIBRARY),
                subtitle = com.stash.feature.settings.shrink.shrinkRowSubtitle(run),
                onClick = onNavigateToShrinkLibrary,
            )
        }
        storageRows += {
            SettingsValueRow(
                title = stringResource(R.string.settings_storage_download_location_label),
                modifier = Modifier.settingsTarget(SettingsKey.DOWNLOAD_LOCATION),
                value = when {
                    externalTree == null -> stringResource(R.string.settings_storage_location_internal)
                    externalFolderName.isBlank() -> stringResource(R.string.settings_storage_location_external_unknown)
                    else -> externalFolderName
                },
                subtitle = if (externalTree != null) {
                    stringResource(R.string.settings_storage_location_external_desc)
                } else {
                    stringResource(R.string.settings_storage_new_downloads_location_note)
                },
                onClick = {
                    pendingLibStoragePickerIntent = LibStoragePickerIntent.SetOnly
                    treePicker.launch(null)
                },
            )
        }
        if (externalTree != null) {
            storageRows += {
                SettingsNavRow(
                    title = stringResource(R.string.settings_storage_use_internal_button),
                    onClick = { viewModel.setExternalStorageUri(null) },
                )
            }
        }
        // Applies to new downloads immediately; existing files move only when the
        // user runs Reorganize below.
        storageRows += {
            SettingsValueRow(
                title = stringResource(R.string.settings_storage_folder_structure_label),
                modifier = Modifier.settingsTarget(SettingsKey.FOLDER_STRUCTURE),
                value = uiState.libraryLayout.displayLabel(),
                onClick = { showLayoutSheet = true },
            )
        }
        // Move library — rendered only when there's work to do. We
        // refresh the count reactively after each move (state
        // transition to Idle) and when the user picks a new folder.
        // If everything is already in the external target the
        // section simply disappears so the button isn't a dead-end.
        var movableCount by remember { mutableStateOf<Int?>(null) }
        LaunchedEffect(uiState.moveLibraryState, externalTree) {
            if (uiState.moveLibraryState !is com.stash.data.download.files.MoveLibraryState.Running) {
                movableCount = runCatching { viewModel.countMovableTracks() }.getOrNull()
            }
        }

        val showMoveSection = when (uiState.moveLibraryState) {
            com.stash.data.download.files.MoveLibraryState.Idle ->
                (movableCount ?: 0) > 0
            else -> true  // show progress/done/error regardless of count
        }

        if (showMoveSection) storageRows += {
            Column(modifier = Modifier.settingsTarget(SettingsKey.MOVE_LIBRARY).padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV)) { LibStorageMoveLibrarySection(
                state = uiState.moveLibraryState,
                hasExternalFolder = externalTree != null,
                movableCount = movableCount ?: 0,
                onStart = {
                    if (externalTree != null) {
                        viewModel.startMoveLibrary(externalTree)
                    } else {
                        pendingLibStoragePickerIntent = LibStoragePickerIntent.SetAndMove
                        treePicker.launch(null)
                    }
                },
                onCancel = viewModel::cancelMoveLibrary,
                onDismiss = viewModel::dismissMoveLibrary,
            ) }
        }

        // Reorganize library (#198/#104) — relocate already-downloaded
        // tracks into the chosen Folder structure, within whichever
        // destination they're in. Hidden when everything already
        // matches and no pass is running.
        var misplacedCount by remember { mutableStateOf<Int?>(null) }
        LaunchedEffect(uiState.libraryLayout, uiState.reorganizeLibraryState) {
            if (uiState.reorganizeLibraryState !is com.stash.data.download.files.ReorganizeLibraryState.Running) {
                misplacedCount = runCatching { viewModel.countMisplacedTracks() }.getOrNull()
            }
        }

        val showReorganizeSection = when (uiState.reorganizeLibraryState) {
            com.stash.data.download.files.ReorganizeLibraryState.Idle ->
                (misplacedCount ?: 0) > 0
            is com.stash.data.download.files.ReorganizeLibraryState.Done -> true
            is com.stash.data.download.files.ReorganizeLibraryState.Error -> true
            is com.stash.data.download.files.ReorganizeLibraryState.Running -> true
        }

        if (showReorganizeSection) storageRows += {
            Column(modifier = Modifier.settingsTarget(SettingsKey.REORGANIZE).padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV)) { LibStorageReorganizeSection(
                state = uiState.reorganizeLibraryState,
                misplacedCount = misplacedCount ?: 0,
                layoutLabel = uiState.libraryLayout.displayLabel(),
                onStart = viewModel::startReorganize,
                onCancel = viewModel::cancelReorganize,
                onDismiss = viewModel::dismissReorganize,
            ) }
        }

        // Send to computer: the downloads copied where a computer finds them over USB, for Stash for desktop.
        storageRows += {
            Column(modifier = Modifier.settingsTarget(SettingsKey.SEND_TO_COMPUTER)) {
                SendToComputerSection(modifier = Modifier.padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV))
            }
        }

        SettingsGroupCard(rows = storageRows)
        // The streamed-song cache: its limit, its size, Clear. Downloads are only shown for scale.
        Spacer(Modifier.height(12.dp))
        StreamCacheCard(
            downloadsBytes = uiState.totalStorageBytes,
            downloadsInStashBytes = uiState.storageInStashBytes,
            modifier = Modifier.settingsTarget(SettingsKey.CACHE_LIMIT),
        )
        if (showLayoutSheet) {
            SettingsChoiceSheet(
                title = stringResource(R.string.settings_storage_folder_structure_label),
                choices = com.stash.core.data.prefs.LibraryLayout.entries.map {
                    SettingsChoice(it, it.displayLabel(), it.displayDescription())
                },
                selected = uiState.libraryLayout,
                onSelect = viewModel::setLibraryLayout,
                onDismiss = { showLayoutSheet = false },
            )
        }

        // -- Backup & transfer ---------------------------------------------------------
        val autoBackupRows = autoBackupRows(autoBackup)
        SettingsSectionLabel(stringResource(R.string.settings_backup_section))
        SettingsGroupCard(
            rows = listOf<@Composable () -> Unit>(
                {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_storage_export_backup_button),
                        modifier = Modifier.settingsTarget(SettingsKey.BACKUP),
                        subtitle = stringResource(R.string.settings_storage_backup_subtitle),
                        onClick = { showExportScopeDialog = true },
                    )
                },
                {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_storage_import_backup_button),
                        onClick = { importLauncher.launch(BACKUP_FILE_TYPES) },
                    )
                },
            ) + autoBackupRows + listOf<@Composable () -> Unit>(
                {
                    SettingsNavRow(
                        title = stringResource(R.string.web_library_export_button),
                        subtitle = stringResource(R.string.web_library_export_subtitle),
                        onClick = { if (webExportState !is WebLibraryExportState.Working) webExport.openPicker() },
                    )
                },
                {
                    SettingsNavRow(
                        title = stringResource(R.string.web_library_import_button),
                        onClick = { webImportLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream", "*/*")) },
                    )
                },
            ),
        )
    }
}

/** What the backup file picker offers: a Stash backup is a zip, which some file providers label loosely. */
private val BACKUP_FILE_TYPES = arrayOf("application/zip", "application/octet-stream", "*/*")

/** A read-only line in a settings card: a label and its value. */
@Composable
private fun StorageInfoRow(title: String, value: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Tracks what the user meant when they tapped the SAF folder-picker.
 * [SetOnly] = redirect new downloads; [SetAndMove] = also start the
 * library migration to the picked folder as soon as it's granted.
 *
 * Verbatim copy of the file-private enum in [SettingsScreen] (transient
 * duplication; removed there at the Task D1 cutover).
 */
private enum class LibStoragePickerIntent { SetOnly, SetAndMove }

/**
 * A restore's folder re-grant: once the backup's settings are in place, asks for the folder they name, and hands the answer to
 * [viewModel], which restarts the app for EVERY outcome, cancel included, and records a changed folder for the next start
 * instead of writing it through the stale in-memory DataStore (see [SettingsViewModel.onRestoreFolderRegrantResult]).
 *
 * The view model holds the question until it can be asked: when the restore ends the screen may be about to be drawn anew
 * (a rotation), or behind another app. And it is told when the screen is gone, since it restarts without an answer then.
 */
@Composable
internal fun RestoredFolderQuestion(viewModel: SettingsViewModel) {
    val contentResolver = LocalContext.current.contentResolver
    val activity = LocalActivity.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
        viewModel.onRestoreFolderRegrantResult(uri)
    }
    val folder by viewModel.restoredFolderToAskFor.collectAsStateWithLifecycle()
    LaunchedEffect(folder) {
        val restored = folder ?: return@LaunchedEffect
        viewModel.onRestoredFolderAsked()
        try {
            picker.launch(restored)
        } catch (e: ActivityNotFoundException) {
            // No folder picker on this device: still restart.
            viewModel.onRestoreFolderRegrantResult(null)
        }
    }
    DisposableEffect(viewModel) {
        viewModel.onScreenOpened()
        onDispose { viewModel.onScreenClosed(comesBack = activity?.comesBack() == true) }
    }
}

/**
 * True while the system takes this activity down only to make it anew: at once after a rotation, or when the listener comes
 * back to it ("Don't keep activities", little memory). One that is still there, with the screen left for another page, or one
 * that is finished (the app swiped away) brings no screen back by itself.
 */
private fun Activity.comesBack(): Boolean =
    !isFinishing && (this as? LifecycleOwner)?.lifecycle?.currentState == Lifecycle.State.DESTROYED

/**
 * Renders the "Move existing library" action inside the Storage card.
 *
 * Shows four visual states driven by the underlying
 * [com.stash.data.download.files.MoveLibraryState]:
 * - **Idle** — prompt + "Move library to this folder" button.
 * - **Running(c, t)** — live progress ("Moving c of t...") + linear bar + Cancel.
 * - **Done(moved, failed)** — result summary + Dismiss.
 * - **Error(msg)** — error text + Dismiss.
 *
 * Verbatim copy of the file-private helper in [SettingsScreen] (transient
 * duplication; removed there at the Task D1 cutover).
 */
@Composable
private fun LibStorageMoveLibrarySection(
    state: com.stash.data.download.files.MoveLibraryState,
    hasExternalFolder: Boolean,
    movableCount: Int,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (state) {
        com.stash.data.download.files.MoveLibraryState.Idle -> {
            Text(
                text = stringResource(R.string.settings_storage_move_library_title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (hasExternalFolder) {
                    pluralStringResource(
                        R.plurals.settings_storage_move_library_has_external_desc,
                        movableCount,
                        movableCount,
                    )
                } else {
                    pluralStringResource(
                        R.plurals.settings_storage_move_library_no_external_desc,
                        movableCount,
                        movableCount,
                    )
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onStart,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.primary,
                ),
            ) {
                Text(
                    text = if (hasExternalFolder) {
                        pluralStringResource(
                            R.plurals.settings_storage_move_library_to_folder_button,
                            movableCount,
                            movableCount,
                        )
                    } else {
                        stringResource(R.string.settings_storage_move_library_pick_dest_button)
                    },
                )
            }
        }
        is com.stash.data.download.files.MoveLibraryState.Running -> {
            Text(
                text = stringResource(R.string.settings_storage_move_library_progress, state.current, state.total),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(6.dp))
            androidx.compose.material3.LinearProgressIndicator(
                progress = {
                    if (state.total == 0) 0f
                    else state.current.toFloat() / state.total.toFloat()
                },
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.settings_cancel))
            }
        }
        is com.stash.data.download.files.MoveLibraryState.Done -> {
            val movedText = pluralStringResource(
                R.plurals.settings_storage_move_library_done_moved,
                state.moved,
                state.moved,
            )
            val failedText = if (state.failed > 0) {
                stringResource(R.string.settings_storage_move_library_done_failed, state.failed)
            } else ""
            Text(
                text = "$movedText$failedText",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (state.failed > 0) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.settings_storage_move_library_failed_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.settings_storage_dismiss_button))
            }
        }
        is com.stash.data.download.files.MoveLibraryState.Error -> {
            Text(
                text = stringResource(R.string.settings_storage_move_library_error_title),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = state.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.settings_storage_dismiss_button))
            }
        }
    }
}

/**
 * Renders the "Reorganize existing library" action inside the Storage card
 * (issue #198 / #104). Relocates already-downloaded tracks into the chosen
 * folder structure without changing their storage destination.
 *
 * Four visual states driven by [ReorganizeLibraryState]:
 * - **Idle** — prompt + start button (shown only when [misplacedCount] > 0).
 * - **Running(c, t)** — live progress + linear bar + Cancel.
 * - **Done(moved, skipped, failed)** — result summary + Dismiss.
 * - **Error(msg)** — error text + Dismiss.
 */
@Composable
private fun LibStorageReorganizeSection(
    state: com.stash.data.download.files.ReorganizeLibraryState,
    misplacedCount: Int,
    layoutLabel: String,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (state) {
        com.stash.data.download.files.ReorganizeLibraryState.Idle -> {
            Text(
                text = stringResource(R.string.settings_storage_reorganize_title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = pluralStringResource(
                    R.plurals.settings_storage_reorganize_desc,
                    misplacedCount,
                    misplacedCount,
                    layoutLabel,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onStart,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.primary,
                ),
            ) {
                Text(
                    pluralStringResource(
                        R.plurals.settings_storage_reorganize_button,
                        misplacedCount,
                        misplacedCount,
                        layoutLabel,
                    ),
                )
            }
        }
        is com.stash.data.download.files.ReorganizeLibraryState.Running -> {
            Text(
                text = stringResource(R.string.settings_storage_reorganize_progress, state.current, state.total),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(6.dp))
            androidx.compose.material3.LinearProgressIndicator(
                progress = {
                    if (state.total == 0) 0f
                    else state.current.toFloat() / state.total.toFloat()
                },
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.settings_cancel))
            }
        }
        is com.stash.data.download.files.ReorganizeLibraryState.Done -> {
            val movedText = pluralStringResource(
                R.plurals.settings_storage_reorganize_done_moved,
                state.moved,
                state.moved,
            )
            val skippedText = if (state.skipped > 0) {
                stringResource(R.string.settings_storage_reorganize_done_skipped, state.skipped)
            } else ""
            val failedText = if (state.failed > 0) {
                stringResource(R.string.settings_storage_reorganize_done_failed, state.failed)
            } else ""
            Text(
                text = "$movedText$skippedText$failedText",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (state.failed > 0) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.settings_storage_reorganize_failed_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.settings_storage_dismiss_button))
            }
        }
        is com.stash.data.download.files.ReorganizeLibraryState.Error -> {
            Text(
                text = stringResource(R.string.settings_storage_reorganize_error_title),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = state.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.settings_storage_dismiss_button))
            }
        }
    }
}

/**
 * Formats a byte count into a human-readable string (B, KB, MB, GB).
 *
 * Verbatim copy of the file-private helper in [SettingsScreen] (transient
 * duplication; removed there at the Task D1 cutover).
 */
private fun libStorageFormatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt()
    val safeIndex = digitGroups.coerceIn(0, units.lastIndex)
    return "%.1f %s".format(bytes / Math.pow(1024.0, safeIndex.toDouble()), units[safeIndex])
}

