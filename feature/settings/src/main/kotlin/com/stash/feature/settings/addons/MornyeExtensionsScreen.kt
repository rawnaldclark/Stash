package com.stash.feature.settings.addons

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.addons.MornyeAction
import com.stash.core.addons.MornyeActionResult
import com.stash.core.addons.MornyeField
import com.stash.core.addons.MornyeForm
import com.stash.core.mornye.MornyeAccess
import com.stash.core.mornye.MornyeCatalogueEntry
import com.stash.core.mornye.MornyeExtension
import com.stash.core.mornye.MornyeRepository
import com.stash.core.ui.components.StashAlertDialog
import com.stash.core.ui.components.StashSwitch
import com.stash.core.ui.components.buttons.Button
import com.stash.core.ui.components.buttons.OutlinedButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.feature.settings.R
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsRowPadH
import com.stash.feature.settings.components.SettingsRowPadV
import com.stash.feature.settings.components.SettingsScaffold
import com.stash.feature.settings.components.SettingsSectionLabel
import com.stash.feature.settings.components.settingsDivider

/**
 * Settings › Add-ons › Mornye extensions: the PC's Mornye settings (installed list, what the repositories offer, install from
 * a file, one extension's settings and sign-in, repositories), in Stash's own settings rows and cards. An extension is
 * switched on and off right here (one switch: the play order's follows it), and ordered in the play order on the Add-ons
 * page like any other source.
 *
 * FFmpeg: the PC offers to download it for Amazon Music and SoundCloud. The phone already carries the one its downloader
 * uses and hands it to the engine, so there is nothing to fetch here.
 */
@Composable
fun MornyeExtensionsScreen(
    onBack: () -> Unit,
    /** The extension to open at the start (from its row or its page); null for the list alone. */
    openKey: String?,
    modifier: Modifier = Modifier,
    /** Opened to verify [openKey] (the notice that it ran out): its page opens at once, if it still needs it. */
    verifyAtOnce: Boolean = false,
    /** True while a verification page is open: the app hides its bottom chrome over it. */
    onFullScreen: (Boolean) -> Unit = {},
    viewModel: MornyeExtensionsViewModel = hiltViewModel(),
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val panel by viewModel.panel.collectAsStateWithLifecycle()
    val replaced by viewModel.keyWasReplaced.collectAsStateWithLifecycle()
    val verifying by viewModel.verify.state.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.LaunchedEffect(viewModel) {
        viewModel.verify.said.collect { said ->
            val words = when (said) {
                // A page an extension's action opened is a sign-in; the Verify button's is a verification.
                com.stash.core.addons.MornyeVerifyFlow.Said.DONE ->
                    if (viewModel.pageIsSignIn) R.string.settings_mornye_signed_in_done else R.string.settings_addons_verify_done
                com.stash.core.addons.MornyeVerifyFlow.Said.REFUSED -> R.string.settings_addons_verify_refused
                com.stash.core.addons.MornyeVerifyFlow.Said.FAILED -> R.string.settings_addons_verify_failed
            }
            android.widget.Toast.makeText(context, words, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    // Opened on an extension (from its row): its panel starts open, once. Kept above the page below, which leaves the
    // composition while a verification page is open: the panel must not open again (or shut) when it comes back.
    var opened by rememberSaveable { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(ui.loaded, openKey) {
        val extension = ui.installed.firstOrNull { it.key == openKey }
        if (!opened && ui.loaded && openKey != null && extension != null) {
            opened = true
            viewModel.openPanel(openKey)
            if (verifyAtOnce && !extension.access.ready) viewModel.verifyNow(openKey)
        }
    }
    // The page of a verification, in its own screen (https only, in its own cookie store): the same one the Add-ons list opens.
    val page = verifying as? com.stash.core.addons.MornyeVerifyFlow.State.Page
    if (page != null) {
        MornyeVerifyScreen(
            page = page.url,
            isCallback = viewModel.verify::isCallbackNow,
            onCaught = viewModel.verify::caught,
            onDismiss = viewModel.verify::closed,
            modifier = modifier,
            onFullScreen = onFullScreen,
        )
        return
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(viewModel::installFrom) }
    MornyeExtensionsContent(
        ui = ui,
        panel = panel,
        keyWasReplaced = replaced,
        onBack = onBack,
        onSwitched = viewModel::setEnabled,
        onVerify = viewModel::verifyNow,
        onUpdate = viewModel::install,
        onTogglePanel = viewModel::togglePanel,
        onRemove = viewModel::remove,
        onInstall = viewModel::install,
        onFromFile = { picker.launch(arrayOf("*/*")) },
        onRefresh = viewModel::refresh,
        onAddRepository = viewModel::addRepository,
        onRemoveRepository = viewModel::removeRepository,
        onEdit = viewModel::edit,
        onSave = viewModel::save,
        onAction = viewModel::runAction,
        onEditForm = viewModel::editForm,
        onSubmitForm = viewModel::submitForm,
        onSignOut = viewModel::signOut,
        onResetSeen = viewModel::resetNoticeSeen,
        modifier = modifier,
    )
}

/** [MornyeExtensionsScreen] without its view model, the picker or the verification page, for tests. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MornyeExtensionsContent(
    ui: MornyeExtensionsViewModel.Ui,
    panel: MornyeExtensionsViewModel.Panel?,
    keyWasReplaced: Boolean,
    onBack: () -> Unit,
    onSwitched: (key: String, on: Boolean) -> Unit,
    onVerify: (key: String) -> Unit,
    onUpdate: (repository: String, id: String) -> Unit,
    onTogglePanel: (key: String) -> Unit,
    onRemove: (key: String) -> Unit,
    onInstall: (repository: String, id: String) -> Unit,
    onFromFile: () -> Unit,
    onRefresh: () -> Unit,
    onAddRepository: (url: String) -> Unit,
    onRemoveRepository: (id: String) -> Unit,
    onEdit: (field: String, value: Any?) -> Unit,
    onSave: () -> Unit,
    onAction: (action: String) -> Unit,
    onEditForm: (field: String, value: Any?) -> Unit,
    onSubmitForm: () -> Unit,
    onSignOut: (key: String) -> Unit,
    /** "OK" on the sign-ins-were-reset notice. */
    onResetSeen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    SettingsScaffold(title = stringResource(R.string.settings_mornye_title), onBack = onBack, modifier = modifier) {
        if (!ui.available) {
            NoteCard(stringResource(R.string.settings_mornye_unavailable))
            return@SettingsScaffold
        }
        // ---- installed
        SettingsSectionLabel(stringResource(R.string.settings_mornye_installed))
        if (!ui.loaded) {
            NoteCard(stringResource(R.string.settings_mornye_loading))
        } else if (ui.installed.isEmpty()) {
            NoteCard(stringResource(R.string.settings_mornye_none))
        } else {
            SettingsGroupCard(
                rows = ui.installed.map { extension ->
                    {
                        val update = ui.catalogue.firstOrNull { it.id == extension.name && it.update }
                        InstalledRow(
                            extension = extension,
                            update = update,
                            busy = ui.busy,
                            open = panel?.key == extension.key,
                            onSwitched = { onSwitched(extension.key, it) },
                            onVerify = { onVerify(extension.key) },
                            onUpdate = { update?.let { onUpdate(it.repository, it.id) } },
                            onTogglePanel = { onTogglePanel(extension.key) },
                            onRemove = { removing = extension.key },
                        )
                        if (panel != null && panel.key == extension.key) {
                            HorizontalDivider(color = settingsDivider, thickness = 1.dp)
                            PanelContent(
                                extension = extension, panel = panel,
                                onVerify = { onVerify(extension.key) }, onEdit = onEdit, onSave = onSave, onAction = onAction,
                                onEditForm = onEditForm, onSubmitForm = onSubmitForm, onSignOut = { onSignOut(extension.key) },
                            )
                        }
                    }
                },
            )
        }
        ui.wrong?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp).semantics { contentDescription = it },
            )
        }

        // ---- available: the main action of the page stays on screen (Install at the end of its row)
        SettingsSectionLabel(stringResource(R.string.settings_mornye_available))
        val available = ui.catalogue.filter { it.installed == null }
        SettingsGroupCard(
            rows = buildList<@Composable () -> Unit> {
                add {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsRowPadH, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = onFromFile,
                            enabled = ui.busy == null,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("mornye_from_file"),
                        ) {
                            Text(stringResource(if (ui.busy == MornyeExtensionsViewModel.FILE) R.string.settings_mornye_installing else R.string.settings_mornye_from_file))
                        }
                        OutlinedButton(
                            onClick = onRefresh,
                            enabled = ui.busy == null,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("mornye_refresh"),
                        ) {
                            Text(stringResource(if (ui.busy == MornyeExtensionsViewModel.REFRESH) R.string.settings_mornye_refreshing else R.string.settings_mornye_refresh))
                        }
                    }
                }
                if (available.isEmpty()) {
                    add {
                        Text(
                            stringResource(if (ui.loaded) R.string.settings_mornye_all_installed else R.string.settings_mornye_loading),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsRowPadH, vertical = 12.dp),
                        )
                    }
                }
                available.forEach { entry ->
                    add {
                        AvailableRow(
                            entry = entry,
                            from = ui.repositories.takeIf { it.size > 1 }?.firstOrNull { it.id == entry.repository }?.let(::repoName),
                            busy = ui.busy,
                            onInstall = { onInstall(entry.repository, entry.id) },
                        )
                    }
                }
            },
        )

        // ---- repositories (the PC keeps them under Advanced)
        var advanced by rememberSaveable { mutableStateOf(false) }
        SettingsSectionLabel(stringResource(R.string.settings_mornye_advanced))
        SettingsGroupCard(
            rows = buildList<@Composable () -> Unit> {
                add {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsRowPadH, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.settings_mornye_repositories),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { advanced = !advanced }, modifier = Modifier.testTag("mornye_repos_toggle")) {
                            Text(stringResource(if (advanced) R.string.settings_mornye_hide else R.string.settings_mornye_show))
                        }
                    }
                }
                if (advanced) {
                    ui.repositories.forEach { repo ->
                        add { RepositoryRow(repo, enabled = ui.busy == null, onRemove = { onRemoveRepository(repo.id) }) }
                    }
                    add { AddRepository(enabled = ui.busy == null, onAdd = onAddRepository) }
                }
            },
        )
        PageEndSpace()
    }

    if (keyWasReplaced) {
        AlertDialog(
            onDismissRequest = onResetSeen,
            title = { Text(stringResource(R.string.settings_mornye_reset_title)) },
            text = { Text(stringResource(R.string.settings_mornye_reset_body)) },
            confirmButton = {
                TextButton(onClick = onResetSeen, modifier = Modifier.testTag("mornye_reset_ok")) {
                    Text(stringResource(R.string.settings_mornye_reset_ok))
                }
            },
        )
    }

    val toRemove = removing?.let { key -> ui.installed.firstOrNull { it.key == key } }
    if (toRemove != null) {
        StashAlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.settings_mornye_remove_title, extensionName(toRemove))) },
            text = { Text(stringResource(R.string.settings_mornye_remove_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        removing = null
                        onRemove(toRemove.key)
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.settings_addons_remove)) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.settings_cancel)) } },
        )
    }
}

// An extension's and a repository's own words are someone else's: cut and cleaned before they are shown.
private fun extensionName(x: MornyeExtension) = MornyeForm.clean(x.displayName.ifBlank { x.name }, 80)

private fun repoName(r: MornyeRepository) = if (r.official) "Mornye" else MornyeForm.clean(r.name ?: r.url, 120)

@Composable
private fun NoteCard(text: String) {
    SettingsGroupCard(
        rows = listOf {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV),
            )
        },
    )
}

/** What an installed extension says about itself in one line. */
@Composable
private fun stateLine(a: MornyeExtension): String = when {
    !a.enabled -> stringResource(R.string.settings_mornye_state_off)
    a.access.ready -> stringResource(R.string.settings_mornye_state_ready)
    a.access.missing.isNotEmpty() -> stringResource(R.string.settings_mornye_state_needs, a.access.missing.joinToString(", "))
    a.access.kind == "verification" -> stringResource(R.string.settings_addons_status_verify)
    a.access.kind == "login" -> stringResource(R.string.settings_addons_status_sign_in)
    else -> stringResource(R.string.settings_mornye_state_ready)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InstalledRow(
    extension: MornyeExtension,
    update: MornyeCatalogueEntry?,
    busy: String?,
    open: Boolean,
    onSwitched: (Boolean) -> Unit,
    onVerify: () -> Unit,
    onUpdate: () -> Unit,
    onTogglePanel: () -> Unit,
    onRemove: () -> Unit,
) {
    val name = extensionName(extension)
    Column(modifier = Modifier.fillMaxWidth().padding(start = SettingsRowPadH, end = 8.dp, top = 8.dp, bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AddonAvatar(name)
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (extension.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val line = buildString {
                    append(stringResource(R.string.settings_addons_version, extension.version))
                    append(" · ")
                    append(stateLine(extension))
                    if (!extension.playable) append(" · ").append(stringResource(R.string.settings_mornye_no_search))
                }
                Text(text = line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val switchDesc = stringResource(R.string.settings_addons_switch_desc, name)
            StashSwitch(
                checked = extension.enabled,
                onCheckedChange = onSwitched,
                enabled = busy == null,
                modifier = Modifier.semantics { contentDescription = switchDesc }.testTag("mornye_switch_${extension.key}"),
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val needsVerify = extension.enabled && !extension.access.ready && extension.access.kind in setOf("verification", "login") && !extension.access.verified
            if (needsVerify) {
                val verifyDesc = stringResource(R.string.settings_mornye_verify_desc, name)
                TextButton(onClick = onVerify, modifier = Modifier.semantics { contentDescription = verifyDesc }.testTag("mornye_verify_${extension.key}")) {
                    Text(stringResource(if (extension.access.kind == "login") R.string.settings_addons_sign_in_action else R.string.settings_addons_verify_action))
                }
            }
            if (update != null) {
                val updateDesc = stringResource(R.string.settings_mornye_update_desc, name, update.version)
                TextButton(
                    onClick = onUpdate,
                    enabled = busy == null && update.compatible,
                    modifier = Modifier.semantics { contentDescription = updateDesc }.testTag("mornye_update_${extension.key}"),
                ) {
                    Text(
                        if (busy == MornyeExtensionsViewModel.installKey(update.repository, update.id)) stringResource(R.string.settings_mornye_updating)
                        else stringResource(R.string.settings_mornye_update_to, update.version),
                    )
                }
            }
            val settingsDesc = stringResource(R.string.settings_mornye_settings_desc, name)
            TextButton(onClick = onTogglePanel, modifier = Modifier.semantics { contentDescription = settingsDesc }.testTag("mornye_settings_${extension.key}")) {
                Text(stringResource(if (open) R.string.settings_mornye_close else R.string.settings_mornye_settings))
            }
            val removeDesc = stringResource(R.string.settings_mornye_remove_desc, name)
            TextButton(
                onClick = onRemove,
                enabled = busy == null,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.semantics { contentDescription = removeDesc }.testTag("mornye_remove_${extension.key}"),
            ) { Text(stringResource(R.string.settings_addons_remove)) }
        }
    }
}

@Composable
private fun AvailableRow(entry: MornyeCatalogueEntry, from: String?, busy: String?, onInstall: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = SettingsRowPadH, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = MornyeForm.clean(entry.displayName.ifBlank { entry.id }, 80),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val detail = buildString {
                append(stringResource(R.string.settings_addons_version, entry.version))
                if (entry.description.isNotBlank()) append(" · ").append(MornyeForm.clean(entry.description))
                if (from != null) append(" · ").append(stringResource(R.string.settings_mornye_from, from))
            }
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!entry.compatible) {
                Text(
                    stringResource(R.string.settings_addons_status_newer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        val key = MornyeExtensionsViewModel.installKey(entry.repository, entry.id)
        Button(
            onClick = onInstall,
            enabled = busy == null && entry.compatible,
            modifier = Modifier.heightIn(min = 48.dp).testTag("mornye_install_${entry.id}"),
        ) {
            Text(stringResource(if (busy == key) R.string.settings_mornye_installing else R.string.settings_mornye_install))
        }
    }
}

@Composable
private fun RepositoryRow(repo: MornyeRepository, enabled: Boolean, onRemove: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = SettingsRowPadH, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = repoName(repo),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(if (repo.official) R.string.settings_mornye_repo_count_builtin else R.string.settings_mornye_repo_count, repo.count),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            repo.error?.let {
                Text(text = MornyeForm.clean(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        if (!repo.official) {
            val desc = stringResource(R.string.settings_mornye_remove_desc, repoName(repo))
            TextButton(
                onClick = onRemove,
                enabled = enabled,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.semantics { contentDescription = desc },
            ) { Text(stringResource(R.string.settings_addons_remove)) }
        }
    }
}

@Composable
private fun AddRepository(enabled: Boolean, onAdd: (String) -> Unit) {
    var link by rememberSaveable { mutableStateOf("") }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsRowPadH, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = link,
            onValueChange = { link = it },
            singleLine = true,
            placeholder = { Text(stringResource(R.string.settings_mornye_repo_link)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.weight(1f).testTag("mornye_repo_link"),
        )
        Button(
            onClick = {
                onAdd(link.trim())
                link = ""
            },
            enabled = enabled && link.isNotBlank(),
            modifier = Modifier.heightIn(min = 48.dp).testTag("mornye_repo_add"),
        ) { Text(stringResource(R.string.settings_mornye_repo_add)) }
    }
}

/** One extension's open panel: its status, sign-in, its own form and actions. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PanelContent(
    extension: MornyeExtension,
    panel: MornyeExtensionsViewModel.Panel,
    onVerify: () -> Unit,
    onEdit: (String, Any?) -> Unit,
    onSave: () -> Unit,
    onAction: (String) -> Unit,
    onEditForm: (String, Any?) -> Unit,
    onSubmitForm: () -> Unit,
    onSignOut: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = SettingsRowPadH, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (panel.loading) {
            Text(stringResource(R.string.settings_mornye_loading), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        // What it is, and what it does here: said plainly, true to what it can do.
        if (extension.description.isNotBlank()) {
            Text(MornyeForm.clean(extension.description), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
        val access = panel.access ?: extension.access
        val statusWords = when {
            access.kind == "verification" -> stringResource(if (access.verified) R.string.settings_mornye_verified else R.string.settings_mornye_not_verified)
            access.kind == "login" -> stringResource(if (access.verified) R.string.settings_mornye_signed_in else R.string.settings_mornye_not_signed_in)
            else -> null
        }
        statusWords?.let {
            Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (access.kind == "verification") {
                OutlinedButton(onClick = onVerify, enabled = !panel.working, modifier = Modifier.heightIn(min = 48.dp).testTag("mornye_panel_verify")) {
                    Text(stringResource(if (access.verified) R.string.settings_mornye_verify_again else R.string.settings_addons_verify_action))
                }
                if (access.verified) {
                    TextButton(onClick = onSignOut, enabled = !panel.working, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.settings_mornye_forget)) }
                }
            } else if (access.kind == "login") {
                if (!access.verified) {
                    OutlinedButton(onClick = onVerify, enabled = !panel.working, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.settings_addons_sign_in_action)) }
                } else {
                    TextButton(onClick = onSignOut, enabled = !panel.working, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.settings_mornye_sign_out)) }
                }
            }
        }
        // Stash picks the quality (the play order, Data saver and the Lossless switches decide), so the extension's own
        // quality choice is not offered here: it would be ignored. Said once, plainly.
        Text(
            stringResource(R.string.settings_mornye_quality_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // Keeps songs only when it has a lossless quality; a lossy one only plays them, and says nothing here.
        if (com.stash.core.addons.MornyeAddons.isLossless(extension.qualityOptions)) {
            Text(
                stringResource(R.string.settings_mornye_keeps_yes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        panel.fields.forEach { field ->
            FieldView(field, panel, onEdit, onAction)
        }
        if (panel.fields.any { it.type != MornyeField.Type.BUTTON }) {
            Button(
                onClick = onSave,
                enabled = panel.edited.isNotEmpty() && !panel.working,
                modifier = Modifier.heightIn(min = 48.dp).testTag("mornye_save"),
            ) { Text(stringResource(R.string.settings_mornye_save)) }
        }
        panel.actions.forEach { action ->
            OutlinedButton(onClick = { onAction(action.action) }, enabled = !panel.working, modifier = Modifier.heightIn(min = 48.dp)) { Text(action.label) }
        }
        panel.form?.let { form -> FormView(form, panel, onEditForm, onSubmitForm) }
        panel.said?.let {
            Text(text = it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.testTag("mornye_said"))
        }
    }
}

/** One field of the extension's own form. A password is never shown back: it says "Saved" and takes a new value. */
@Composable
private fun FieldView(field: MornyeField, panel: MornyeExtensionsViewModel.Panel, onEdit: (String, Any?) -> Unit, onAction: (String) -> Unit) {
    val value: Any? = if (field.key in panel.edited) panel.edited[field.key] else panel.saved[field.key]
    when (field.type) {
        MornyeField.Type.BUTTON ->
            OutlinedButton(onClick = { onAction(field.action ?: field.key) }, enabled = !panel.working, modifier = Modifier.heightIn(min = 48.dp)) { Text(field.label) }
        MornyeField.Type.CHECKBOX ->
            CheckRow(field.label, value == true) { onEdit(field.key, it) }
        MornyeField.Type.SELECT -> SelectField(field, value?.toString(), onChange = { onEdit(field.key, it) })
        else -> {
            val saved = field.secret && panel.saved[field.key] == MornyeForm.Saved && field.key !in panel.edited
            OutlinedTextField(
                value = if (field.secret) (panel.edited[field.key]?.toString().orEmpty()) else value?.toString().orEmpty(),
                onValueChange = { onEdit(field.key, it) },
                singleLine = true,
                label = { Text(field.label + if (field.required) " *" else "") },
                placeholder = {
                    Text(if (saved) stringResource(R.string.settings_mornye_saved_type) else field.placeholder.orEmpty())
                },
                visualTransformation = if (field.secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (field.type == MornyeField.Type.NUMBER) KeyboardType.Number else if (field.secret) KeyboardType.Password else KeyboardType.Text,
                    autoCorrectEnabled = !field.secret,
                ),
                modifier = Modifier.fillMaxWidth().testTag("mornye_field_${field.key}"),
            )
        }
    }
    field.help?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A checkbox with its label: the whole row is the control (one target for TalkBack, a larger one to tap). */
@Composable
private fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).tvFocusRingAround(above = 0.dp).toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Spacer(modifier = Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun SelectField(field: MornyeField, current: String?, onChange: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val shown = field.options.firstOrNull { it.value == current }?.label ?: current.orEmpty()
    Column {
        Text(field.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(shown.ifEmpty { "—" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            field.options.forEach { o ->
                DropdownMenuItem(text = { Text(o.label) }, onClick = {
                    open = false
                    onChange(o.value)
                })
            }
        }
    }
}

/** The form an action asked for next (a sign-in with an address and a code, say). */
@Composable
private fun FormView(form: MornyeActionResult.Form, panel: MornyeExtensionsViewModel.Panel, onEdit: (String, Any?) -> Unit, onSubmit: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (form.title.isNotBlank()) Text(form.title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        form.fields.forEach { f ->
            if (f.options.isNotEmpty()) {
                SelectField(f, panel.formValues[f.key]?.toString(), onChange = { onEdit(f.key, it) })
            } else if (f.type == MornyeField.Type.CHECKBOX) {
                CheckRow(f.label, panel.formValues[f.key] == true) { onEdit(f.key, it) }
            } else {
                OutlinedTextField(
                    value = panel.formValues[f.key]?.toString().orEmpty(),
                    onValueChange = { onEdit(f.key, it) },
                    singleLine = true,
                    label = { Text(f.label) },
                    visualTransformation = if (f.secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = if (f.secret) KeyboardType.Password else KeyboardType.Text,
                        autoCorrectEnabled = !f.secret,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        Button(onClick = onSubmit, enabled = !panel.working, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.settings_mornye_continue)) }
    }
}
