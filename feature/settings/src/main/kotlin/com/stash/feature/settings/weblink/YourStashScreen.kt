package com.stash.feature.settings.weblink

import com.stash.core.ui.components.StashAlertDialog
import com.stash.core.ui.components.buttons.Button
import com.stash.core.ui.components.buttons.OutlinedButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.feature.settings.components.settingsTarget
import com.stash.feature.settings.components.SettingsKey
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import com.stash.feature.settings.R
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.common.onThisDevice
import com.stash.core.data.weblink.LinkedDevice
import com.stash.core.data.weblink.PairingSession
import com.stash.core.data.weblink.PairingState
import com.stash.core.data.weblink.WebLinkCopy
import com.stash.core.data.weblink.inbox.IncomingSend
import com.stash.core.ui.components.GlassCard
import com.stash.core.ui.theme.StashTheme
import com.stash.core.data.weblink.account.AccountState
import com.stash.feature.settings.SupporterClaim
import com.stash.feature.settings.account.AccountDevices
import com.stash.feature.settings.account.AccountFooter
import com.stash.feature.settings.account.AccountHeader
import com.stash.feature.settings.account.AccountInvitation
import com.stash.feature.settings.account.AccountListening
import com.stash.feature.settings.account.AccountMemberCard
import com.stash.feature.settings.account.AccountUnreadableCard
import com.stash.feature.settings.account.AccountNotices
import com.stash.feature.settings.account.AccountPageViewModel
import com.stash.feature.settings.account.AccountSigningIn
import com.stash.feature.settings.account.AccountStart
import com.stash.feature.settings.account.DeleteAccountDialog
import com.stash.feature.settings.account.ScreenLockPass
import com.stash.feature.settings.account.confirmScreenLock
import com.stash.feature.settings.account.problemText
import com.stash.feature.settings.SupporterRow
import com.stash.feature.settings.SupporterViewModel
import com.stash.feature.settings.WebLibraryExportSheet
import com.stash.feature.settings.WebLibraryExportViewModel
import com.stash.feature.settings.cloud.accentOf
import com.stash.feature.settings.cloud.logoOf
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsNavRow
import com.stash.feature.settings.components.SettingsRowPadH
import com.stash.feature.settings.components.SettingsRowPadV
import com.stash.feature.settings.components.SettingsScaffold
import com.stash.feature.settings.components.SettingsSectionLabel
import com.stash.feature.settings.components.SettingsToggleRow

/**
 * Settings › Library & Storage › Your Stash (owner decision D21, phase P0). Your Stash is the end-to-end encrypted sync
 * space the link with Stash on the web already is: its members are your devices, and there is no account and no email.
 *
 * Top to bottom: the posture in one line; Devices (this phone and the linked browsers, each with when it was last used;
 * linking a browser by scanning its code; a device's Rename and Remove); while linked, what the link does (Pick up where
 * you left off, Mirror, Send my library, Waiting for you); Supporter (the existing Ko-fi claim); Cloud (the user's own
 * cloud accounts, opening Accounts & Sync at them); Backups (the existing Export / Import backup, started on Library &
 * Storage, where their pickers and the restore's restart live); What's coming; and, while linked, Unlink everything.
 *
 * Presentation only: every action already existed, nothing new is stored, and the only server call is the link's existing
 * read of the device list when the page resumes. [yourStashUi] decides what each section shows. The route keeps its name
 * ([WebLinkViewModel.ARG_LINK]): a pairing link opened from outside lands here and goes straight to the confirm sheet.
 *
 * @param onOpenCloud Accounts & Sync, scrolled to Cloud storage.
 * @param onBackupShortcut Library & Storage, with that backup action started.
 */
@Composable
fun YourStashScreen(
    onBack: () -> Unit,
    onOpenCloud: () -> Unit,
    onBackupShortcut: (BackupShortcut) -> Unit,
    viewModel: WebLinkViewModel = hiltViewModel(),
    exportVm: WebLibraryExportViewModel = hiltViewModel(),
    inboxVm: InboxViewModel = hiltViewModel(),
    mirrorVm: MirrorViewModel = hiltViewModel(),
    supporterVm: SupporterViewModel = hiltViewModel(),
    sources: YourStashViewModel = hiltViewModel(),
    /** Opens the account flow at one of [AccountStart]'s places; null while accounts are switched off (release builds). */
    onOpenAccount: ((String) -> Unit)? = null,
    accountVm: AccountPageViewModel = hiltViewModel(),
) {
    // Stash accounts (optional; plan 2026-11-29 A2). Off: nothing below reads or shows anything of them.
    val accountsOn = accountVm.enabled && onOpenAccount != null
    val accountState by accountVm.state.collectAsStateWithLifecycle()
    val accountBusy by accountVm.busy.collectAsStateWithLifecycle()
    val accountProblem by accountVm.problem.collectAsStateWithLifecycle()
    val accountCovers by accountVm.covers.collectAsStateWithLifecycle()
    val signedIn = if (accountsOn) accountState as? AccountState.SignedIn else null
    // In an account's space without being signed in here (added by a code, an old key), or its account can't be read just
    // now: the plain link's own choices (Mirror's directions, Unlink everything) don't apply.
    val heldByAccount = accountsOn && (accountState is AccountState.Member || accountState is AccountState.Unreadable)
    var signOutPhone by remember { mutableStateOf(false) }
    var deleteAccount by remember { mutableStateOf(false) }
    var newCodeAsk by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val lockTitle = stringResource(R.string.account_lock_title)
    val lockForPassword = stringResource(R.string.account_lock_subtitle_password)
    val lockForEverywhere = stringResource(R.string.account_lock_subtitle_everywhere)
    val mirror by mirrorVm.status.collectAsStateWithLifecycle()
    val mirrorMessage by mirrorVm.message.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()
    val pairing by viewModel.pairing.collectAsStateWithLifecycle()
    val scanning by viewModel.scanning.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val handoffOn by viewModel.handoffEnabled.collectAsStateWithLifecycle()
    val sends by inboxVm.sends.collectAsStateWithLifecycle()
    val inboxStep by inboxVm.step.collectAsStateWithLifecycle()
    val supporterRow by sources.supporter.collectAsStateWithLifecycle()
    val cloudAccounts by sources.cloudAccounts.collectAsStateWithLifecycle()
    val ui = yourStashUi(status, supporterRow, sources.cloudAvailable, sources.cloudProviders, cloudAccounts)
    var openSend by remember { mutableStateOf<IncomingSend?>(null) }
    var claimOpen by rememberSaveable { mutableStateOf(false) }

    var picked by remember { mutableStateOf<LinkedDevice?>(null) }
    var renaming by remember { mutableStateOf<LinkedDevice?>(null) }
    var removing by remember { mutableStateOf<LinkedDevice?>(null) }
    var unlinkAll by remember { mutableStateOf(false) }

    // Back on the screen (from the browser, another app): read the list again, as the web does when its tab returns.
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        viewModel.refresh()
        inboxVm.refresh()
        mirrorVm.refresh()
        if (accountsOn) accountVm.refresh()
        onPauseOrDispose { }
    }

    Box(Modifier.fillMaxSize()) {
        SettingsScaffold(title = stringResource(R.string.settings_your_stash_title), onBack = onBack, pageKey = SettingsKey.YOUR_STASH) {
            if (signedIn != null && onOpenAccount != null) {
                // Signed in (mockup Account.dc.html): who, the devices, the listening switch, signing in, and the ways out.
                val linked = ui.devices as? YourStashDevices.Linked
                AccountHeader(signedIn.name, linked?.rows?.size ?: 1, syncing = mirror.busy, covers = accountCovers)
                linked?.problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                AccountNotices(signedIn, likesQuestion = mirror.question != null, onOpen = onOpenAccount, onPasswordNoticeShown = accountVm::passwordNoticeShown)
                if (pairing != PairingState.Idle) {
                    PairingPanel(pairing, onLink = viewModel::confirm, onClose = viewModel::closePairing, onScanAgain = viewModel::startScan)
                }
                val rows = linked?.rows.orEmpty().map { it.device to seenText(it.seen) }
                AccountDevices(
                    devices = rows,
                    busy = busy || accountBusy,
                    onSignOut = { removing = it },
                    onRename = { renaming = it },
                    onAdd = viewModel::startScan,
                )
                AccountListening(signedIn.sharing, busy = accountBusy, onChange = accountVm::setSharing)
                AccountSigningIn(
                    hasRecoveryCode = signedIn.hasRecoveryCode,
                    busy = accountBusy,
                    // The screen lock first: this phone can set a new password without the old one (design 4.4). The pass
                    // lives in memory only, for a short while; the flow asks again at the action if it has gone stale.
                    onChangePassword = {
                        confirmScreenLock(
                            context, lockTitle, lockForPassword,
                            onPassed = { ScreenLockPass.grant(); onOpenAccount(AccountStart.PASSWORD) },
                            onRefused = {},
                        )
                    },
                    onRecoveryCode = { if (signedIn.hasRecoveryCode) newCodeAsk = true else onOpenAccount(AccountStart.NEW_CODE) },
                    onEverywhere = {
                        confirmScreenLock(
                            context, lockTitle, lockForEverywhere,
                            onPassed = { ScreenLockPass.grant(); onOpenAccount(AccountStart.EVERYWHERE) },
                            onRefused = {},
                        )
                    },
                )
                ui.linkFeatures?.let { link ->
                    // Everything mirrors both ways in an account: there are no directions to choose, so no Mirror section.
                    LinkFeatures(
                        canSend = link.canSend,
                        busy = busy,
                        handoffOn = handoffOn,
                        onHandoff = viewModel::setHandoffEnabled,
                        sends = sends,
                        onSendLibrary = exportVm::openPicker,
                        onOpenSend = { openSend = it },
                        mirror = { AccountLikesSection(mirror, mirrorVm) },
                    )
                }
                SupporterSection(ui.supporter, onClaim = { claimOpen = true })
                CloudSection(ui.cloud, onOpenCloud)
                BackupsSection(ui.backups, onBackupShortcut)
                AccountFooter(busy = busy || accountBusy, onSignOut = { signOutPhone = true }, onDelete = { deleteAccount = true })
            } else {
                if (accountsOn && onOpenAccount != null) {
                    // Signed out: the invitation, then everything the page had before under "Without an account".
                    when (val a = accountState) {
                        is AccountState.Member -> AccountMemberCard(a.name, a.oldKey, accountCovers, onSignIn = { onOpenAccount(AccountStart.SIGN_IN) })
                        is AccountState.SignedOut -> AccountInvitation(
                            accountCovers,
                            onCreate = { onOpenAccount(AccountStart.CREATE) },
                            onSignIn = { onOpenAccount(AccountStart.SIGN_IN) },
                        )
                        AccountState.Unreadable -> AccountUnreadableCard(busy = accountBusy, onRetry = accountVm::refresh)
                        else -> Unit
                    }
                    // Unreadable is not "without an account": the phone may well be signed in.
                    if (accountState !is AccountState.Unreadable) SettingsSectionLabel(stringResource(R.string.account_without_account))
                }
                PostureLine()
                DevicesSection(
                    devices = ui.devices,
                    pairing = pairing,
                    busy = busy,
                    onPick = { picked = it },
                    onScan = viewModel::startScan,
                    pairingPanel = {
                        PairingPanel(pairing, onLink = viewModel::confirm, onClose = viewModel::closePairing, onScanAgain = viewModel::startScan)
                    },
                )
                ui.linkFeatures?.let { link ->
                    LinkFeatures(
                        canSend = link.canSend,
                        busy = busy,
                        handoffOn = handoffOn,
                        onHandoff = viewModel::setHandoffEnabled,
                        sends = sends,
                        onSendLibrary = exportVm::openPicker,
                        onOpenSend = { openSend = it },
                        // In an account's space (this phone was added by a code) everything mirrors: nothing to choose.
                        mirror = {
                            if (!heldByAccount) MirrorSection(mirror, mirrorVm)
                            else if (accountState is AccountState.Member) AccountLikesSection(mirror, mirrorVm)
                        },
                    )
                }
                SupporterSection(ui.supporter, onClaim = { claimOpen = true })
                CloudSection(ui.cloud, onOpenCloud)
                BackupsSection(ui.backups, onBackupShortcut)
                // With accounts, a password and a recovery code are how Your Stash comes back: the passkey line is gone.
                ComingSection(if (accountsOn) ui.coming - YourStashComing.PASSKEY_RECOVERY else ui.coming)
                // An account's space is left by signing out, or deleted with the account: never unlinked from under it.
                if (ui.linkFeatures != null && !heldByAccount) UnlinkSection(busy, onUnlinkAll = { unlinkAll = true })
            }
        }
        if (scanning) {
            BackHandler(onBack = viewModel::stopScan)
            QrScannerScreen(onCode = viewModel::openLink, onClose = viewModel::stopScan)
        }
    }

    // The Ko-fi claim, the same sheet Lossless sources opens (supporterVm holds the claim's steps).
    SupporterClaim(supporterVm, ui.supporter, claimOpen, onClose = { claimOpen = false })

    // Send my library to a browser: the export picker (Save as file is there too), and a received send's choices.
    WebLibraryExportSheet(exportVm)
    openSend?.let { send ->
        SendDialog(
            send = send,
            onAdd = { openSend = null; inboxVm.addAll(send) },
            onChoose = { openSend = null; inboxVm.choose(send) },
            onLater = { openSend = null },
            onDiscard = { openSend = null; inboxVm.discard(send) },
        )
    }
    InboxStepDialogs(inboxStep, inboxVm)

    picked?.let { d ->
        DeviceActionsDialog(
            device = d,
            onRename = { picked = null; renaming = d },
            onRemove = { picked = null; removing = d },
            onDismiss = { picked = null },
        )
    }
    renaming?.let { d ->
        RenameDialog(d, onSave = { viewModel.rename(d.id, it); renaming = null }, onDismiss = { renaming = null })
    }
    removing?.let { d ->
        ConfirmDialog(
            title = if (signedIn != null) stringResource(R.string.account_device_sign_out_title, d.name) else stringResource(R.string.settings_web_link_remove_device_title, d.name),
            text = stringResource(if (signedIn != null) R.string.account_device_sign_out_body else R.string.settings_web_link_remove_device_desc),
            confirm = stringResource(if (signedIn != null) R.string.account_device_sign_out else R.string.settings_web_link_action_remove),
            onConfirm = { viewModel.remove(d.id); removing = null },
            onDismiss = { removing = null },
        )
    }
    if (unlinkAll) {
        ConfirmDialog(
            title = stringResource(R.string.settings_web_link_unlink_everything_title),
            text = stringResource(R.string.settings_web_link_unlink_everything_desc),
            confirm = stringResource(R.string.settings_web_link_action_unlink_everything),
            onConfirm = { viewModel.unlinkEverything(); unlinkAll = false },
            onDismiss = { unlinkAll = false },
        )
    }
    if (signOutPhone) {
        ConfirmDialog(
            title = stringResource(R.string.account_sign_out_phone_title),
            text = stringResource(R.string.account_sign_out_phone_body),
            confirm = stringResource(R.string.account_device_sign_out),
            onConfirm = { accountVm.signOut(); signOutPhone = false },
            onDismiss = { signOutPhone = false },
        )
    }
    if (newCodeAsk) {
        ConfirmDialog(
            title = stringResource(R.string.account_new_code_confirm_title),
            text = stringResource(R.string.account_new_code_confirm_body),
            confirm = stringResource(R.string.account_new_code_confirm_action),
            onConfirm = { newCodeAsk = false; onOpenAccount?.invoke(AccountStart.NEW_CODE) },
            onDismiss = { newCodeAsk = false },
        )
    }
    if (deleteAccount) {
        // Closes itself once the account is gone (the page turns to its signed-out self).
        if (signedIn == null) deleteAccount = false
        DeleteAccountDialog(busy = accountBusy, onDelete = accountVm::deleteAccount, onDismiss = { deleteAccount = false })
    }
    // This phone deleted its account: said once, in the account's words, as the flow says its own confirmations.
    val accountDeleted by accountVm.deleted.collectAsStateWithLifecycle()
    LaunchedEffect(accountDeleted) {
        if (accountDeleted) {
            android.widget.Toast.makeText(context, R.string.account_deleted, android.widget.Toast.LENGTH_LONG).show()
            accountVm.deletedShown()
        }
    }
    accountProblem?.let { p ->
        AlertDialog(
            onDismissRequest = accountVm::problemShown,
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            text = { Text(problemText(p, passwordOnly = accountVm.problemIsPassword), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = { TextButton(onClick = accountVm::problemShown) { Text(stringResource(R.string.settings_ok)) } },
        )
    }
    mirrorMessage?.let { m ->
        AlertDialog(
            onDismissRequest = mirrorVm::messageShown,
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            text = { Text(m.onThisDevice(), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = { TextButton(onClick = mirrorVm::messageShown) { Text(stringResource(R.string.settings_ok)) } },
        )
    }
    message?.let { m ->
        AlertDialog(
            onDismissRequest = viewModel::messageShown,
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            text = { Text(m.onThisDevice(), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = { TextButton(onClick = viewModel::messageShown) { Text(stringResource(R.string.settings_ok)) } },
        )
    }
}

/** The page's first line: what Your Stash is, and that nothing leaves the phone unencrypted. */
@Composable
private fun PostureLine() {
    Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.Top) {
        Icon(
            Icons.Outlined.Lock,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp).size(18.dp),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            stringResource(R.string.settings_your_stash_posture),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Devices: the pairing steps while a pairing runs, then this phone and the linked browsers (tap one: Rename, Remove), and
 * the scanner row. Not linked: this phone alone and "Link Stash on the web" (the name the web player's instructions use),
 * hidden while a pairing runs, as the old screen's not-linked card was.
 */
@Composable
private fun DevicesSection(
    devices: YourStashDevices,
    pairing: PairingState,
    busy: Boolean,
    onPick: (LinkedDevice) -> Unit,
    onScan: () -> Unit,
    pairingPanel: @Composable () -> Unit,
) {
    SettingsSectionLabel(stringResource(R.string.settings_your_stash_section_devices), modifier = Modifier.settingsTarget(SettingsKey.YS_DEVICES))
    val pairingIdle = pairing == PairingState.Idle
    if (!pairingIdle) pairingPanel()
    when (devices) {
        YourStashDevices.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
        YourStashDevices.ThisPhoneOnly -> if (pairingIdle) {
            val linkSubtitle = stringResource(R.string.settings_web_link_nav_subtitle) + "\n" +
                stringResource(R.string.settings_web_link_not_linked_instructions)
            SettingsGroupCard(
                rows = listOf(
                    {
                        StaticRow(
                            icon = Icons.Outlined.PhoneAndroid,
                            title = stringResource(R.string.settings_web_link_device_this_phone),
                            subtitle = stringResource(R.string.settings_your_stash_no_browser_yet),
                        )
                    },
                    {
                        SettingsNavRow(
                            title = stringResource(R.string.settings_web_link_nav_title),
                            modifier = Modifier.settingsTarget(SettingsKey.WEB_LINK),
                            subtitle = linkSubtitle,
                            leadingIcon = Icons.Outlined.QrCodeScanner,
                            onClick = onScan,
                        )
                    },
                ),
            )
        }
        is YourStashDevices.Linked -> {
            devices.problem?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            val rows = mutableListOf<@Composable () -> Unit>()
            for (r in devices.rows) {
                rows += {
                    SettingsNavRow(
                        title = r.device.name,
                        subtitle = seenText(r.seen),
                        leadingIcon = if (r.device.type == "phone") Icons.Outlined.PhoneAndroid else Icons.Outlined.Computer,
                        onClick = { if (!busy) onPick(r.device) },
                    )
                }
            }
            rows += {
                SettingsNavRow(
                    title = stringResource(R.string.settings_web_link_link_another_browser),
                    modifier = Modifier.settingsTarget(SettingsKey.WEB_LINK),
                    subtitle = stringResource(R.string.settings_web_link_up_to_four),
                    leadingIcon = Icons.Outlined.QrCodeScanner,
                    onClick = { if (!busy) onScan() },
                )
            }
            SettingsGroupCard(rows = rows)
        }
    }
}

/** A device row's second line in words. */
@Composable
private fun seenText(seen: DeviceSeen): String = when (seen) {
    DeviceSeen.ThisPhone -> stringResource(R.string.settings_web_link_device_this_phone)
    DeviceSeen.KeyChanged -> WebLinkCopy.KEY_CHANGED
    DeviceSeen.NotVerified -> WebLinkCopy.NOT_VERIFIED
    DeviceSeen.Linked -> stringResource(R.string.settings_web_link_device_linked)
    is DeviceSeen.DaysAgo -> when (seen.days) {
        0 -> stringResource(R.string.settings_web_link_device_last_used_today)
        1 -> stringResource(R.string.settings_web_link_device_last_used_yesterday)
        else -> pluralStringResource(R.plurals.settings_web_link_device_last_used_days, seen.days, seen.days)
    }
}

/** What the link does, while linked: unchanged from the old screen, in its order. */
@Composable
private fun LinkFeatures(
    canSend: Boolean,
    busy: Boolean,
    handoffOn: Boolean,
    onHandoff: (Boolean) -> Unit,
    sends: List<IncomingSend>,
    onSendLibrary: () -> Unit,
    onOpenSend: (IncomingSend) -> Unit,
    mirror: @Composable () -> Unit,
) {
    SettingsSectionLabel(stringResource(R.string.settings_web_link_section_handoff))
    SettingsGroupCard(
        rows = listOf {
            SettingsToggleRow(
                title = stringResource(R.string.settings_web_link_handoff_title),
                modifier = Modifier.settingsTarget(SettingsKey.YS_HANDOFF),
                subtitle = stringResource(R.string.settings_web_link_handoff_subtitle),
                checked = handoffOn,
                onCheckedChange = onHandoff,
            )
        },
    )
    mirror()
    SettingsSectionLabel(stringResource(R.string.settings_web_link_section_your_library))
    SettingsGroupCard(
        rows = listOf {
            SettingsNavRow(
                title = stringResource(R.string.settings_web_link_send_library_title),
                modifier = Modifier.settingsTarget(SettingsKey.YS_SEND_LIBRARY),
                subtitle = stringResource(R.string.settings_web_link_send_library_subtitle),
                leadingIcon = Icons.AutoMirrored.Outlined.Send,
                onClick = { if (!busy && canSend) onSendLibrary() },
            )
        },
    )
    if (sends.isNotEmpty()) {
        SettingsSectionLabel(stringResource(R.string.settings_web_link_section_waiting_for_you))
        SettingsGroupCard(
            rows = sends.map { s ->
                @Composable {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_web_link_sent_you_summary, s.name, s.summary),
                        subtitle = s.problem?.let { stringResource(R.string.settings_web_link_sent_problem_discard, it) } ?: stringResource(R.string.settings_web_link_sent_actions_subtitle),
                        leadingIcon = Icons.Outlined.Inbox,
                        onClick = { onOpenSend(s) },
                    )
                }
            },
        )
    }
}

/**
 * Supporter: the Ko-fi claim's state as Lossless sources shows it. Not claimed: the existing claim sheet. Claimed: says so
 * (removing the code stays on Lossless sources). No section when no owner relay is configured: there is nothing to lift.
 */
@Composable
private fun SupporterSection(row: SupporterRow, onClaim: () -> Unit) {
    if (row == SupporterRow.Hidden) return
    SettingsSectionLabel(stringResource(R.string.settings_your_stash_section_supporter), modifier = Modifier.settingsTarget(SettingsKey.YS_SUPPORTER))
    SettingsGroupCard(
        rows = listOf {
            when (row) {
                is SupporterRow.Offer -> SettingsNavRow(
                    title = stringResource(R.string.settings_supporter_offer),
                    subtitle = stringResource(R.string.settings_your_stash_supporter_offer_subtitle),
                    leadingIcon = Icons.Outlined.FavoriteBorder,
                    onClick = onClaim,
                )
                is SupporterRow.Supporter -> StaticRow(
                    icon = Icons.Outlined.Favorite,
                    title = stringResource(R.string.settings_supporter_active),
                    subtitle = if (row.hasToken) stringResource(R.string.settings_your_stash_supporter_code_here) else null,
                    titleColor = StashTheme.extendedColors.success,
                )
                SupporterRow.Hidden -> Unit
            }
        },
    )
}

/**
 * Cloud: the user's own cloud accounts, signed in on this phone (no Stash identity). Every row opens Accounts & Sync at
 * Cloud storage, where they are connected, reconnected and disconnected.
 */
@Composable
private fun CloudSection(cloud: YourStashCloud, onOpenCloud: () -> Unit) {
    val rows: List<@Composable () -> Unit> = when (cloud) {
        YourStashCloud.Hidden -> return
        is YourStashCloud.NoneConnected -> listOf {
            SettingsNavRow(
                title = stringResource(R.string.settings_your_stash_cloud_connect_title),
                // Brand names, not translated.
                subtitle = cloud.providers.joinToString(", ") { it.displayName },
                leadingIcon = Icons.Outlined.Cloud,
                onClick = onOpenCloud,
            )
        }
        is YourStashCloud.Connected -> cloud.accounts.map { row ->
            @Composable {
                val provider = row.account.provider
                SettingsNavRow(
                    title = provider.displayName,
                    subtitle = cloudRowSubtitle(
                        row,
                        several = cloud.accounts.count { it.account.provider == provider } > 1,
                        signedOut = stringResource(R.string.settings_your_stash_cloud_signed_out),
                    ),
                    leadingContent = {
                        Icon(
                            imageVector = ImageVector.vectorResource(logoOf(provider)),
                            contentDescription = null,
                            tint = accentOf(provider),
                            // Brand logos fill their 24-unit box; the same inset as the account cards.
                            modifier = Modifier.size(18.dp).padding(1.5.dp),
                        )
                    },
                    onClick = onOpenCloud,
                )
            }
        }
    }
    SettingsSectionLabel(stringResource(R.string.settings_your_stash_section_cloud))
    SettingsGroupCard(rows = rows)
}

/**
 * Backups: the existing Export backup and Import backup, offered whether linked or not. Each opens Library & Storage with
 * that action started, since the pickers, scope dialogs and a restore's restart live there. When the last backup was made
 * isn't recorded anywhere today, so there is no time to show (P1's nightly backup brings one).
 */
@Composable
private fun BackupsSection(backups: List<BackupShortcut>, onBackupShortcut: (BackupShortcut) -> Unit) {
    SettingsSectionLabel(stringResource(R.string.settings_your_stash_section_backups))
    SettingsGroupCard(
        rows = backups.map { shortcut ->
            @Composable {
                when (shortcut) {
                    BackupShortcut.BACK_UP -> SettingsNavRow(
                        title = stringResource(R.string.settings_storage_export_backup_button),
                        subtitle = stringResource(R.string.settings_storage_backup_subtitle),
                        leadingIcon = Icons.Outlined.Backup,
                        onClick = { onBackupShortcut(shortcut) },
                    )
                    BackupShortcut.RESTORE -> SettingsNavRow(
                        title = stringResource(R.string.settings_storage_import_backup_button),
                        leadingIcon = Icons.Outlined.Restore,
                        onClick = { onBackupShortcut(shortcut) },
                    )
                }
            }
        },
    )
}

/** What's coming: D21's later phases, worded as future, no dates, nothing to tap. */
@Composable
private fun ComingSection(coming: List<YourStashComing>) {
    SettingsSectionLabel(stringResource(R.string.settings_your_stash_section_coming), modifier = Modifier.settingsTarget(SettingsKey.YS_COMING))
    SettingsGroupCard(
        rows = coming.map { item ->
            @Composable {
                when (item) {
                    YourStashComing.PASSKEY_RECOVERY -> StaticRow(
                        icon = Icons.Outlined.Key,
                        title = stringResource(R.string.settings_your_stash_coming_passkey_title),
                        subtitle = stringResource(R.string.settings_your_stash_coming_passkey_desc),
                    )
                    YourStashComing.NIGHTLY_BACKUP -> StaticRow(
                        icon = Icons.Outlined.Schedule,
                        title = stringResource(R.string.settings_your_stash_coming_backup_title),
                        subtitle = stringResource(R.string.settings_your_stash_coming_backup_desc),
                    )
                    YourStashComing.RESTORE_NEW_PHONE -> StaticRow(
                        icon = Icons.Outlined.SystemUpdate,
                        title = stringResource(R.string.settings_your_stash_coming_restore_title),
                        subtitle = stringResource(R.string.settings_your_stash_coming_restore_desc),
                    )
                }
            }
        },
    )
    Text(
        stringResource(R.string.settings_your_stash_coming_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

/** Unlink everything, last on the page as a sign-out is: deletes the space; no library changes. */
@Composable
private fun UnlinkSection(busy: Boolean, onUnlinkAll: () -> Unit) {
    SettingsSectionLabel(stringResource(R.string.settings_web_link_section_unlink))
    GlassCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                stringResource(R.string.settings_web_link_unlink_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = onUnlinkAll,
                modifier = Modifier.settingsTarget(SettingsKey.YS_UNLINK),
                enabled = !busy,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(stringResource(R.string.settings_web_link_action_unlink_everything)) }
        }
    }
}

/**
 * A row that only says something: [SettingsNavRow]'s layout (icon, title, second line) with no chevron and no tap, for
 * this phone before anything is linked, a supporter's status and What's coming.
 */
@Composable
private fun StaticRow(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium, color = titleColor)
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = StashTheme.extendedColors.textTertiary,
                )
            }
        }
    }
}

/** The pairing steps: confirm sheet, waiting with the code, linked, or why it stopped (spec §2.2). */
@Composable
private fun PairingPanel(state: PairingState, onLink: () -> Unit, onClose: () -> Unit, onScanAgain: () -> Unit) {
    GlassCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (state) {
                PairingState.Idle -> Unit
                PairingState.Checking -> {
                    Text(stringResource(R.string.settings_web_link_reading_code), style = MaterialTheme.typography.titleMedium)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                is PairingState.Confirm -> {
                    Text(stringResource(R.string.settings_web_link_confirm_title, state.browserName), style = MaterialTheme.typography.titleMedium)
                    Text(
                        buildAnnotatedString {
                            append(stringResource(R.string.settings_web_link_confirm_body_before_code))
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(PairingSession.spaced(state.code)) }
                            append(
                                stringResource(
                                    if (state.computer) R.string.settings_web_link_confirm_body_after_code_computer
                                    else R.string.settings_web_link_confirm_body_after_code,
                                ),
                            )
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (state.fromLink) {
                        // An App Link can come from anyone (a chat, a web page), and the name above is the browser's own choice.
                        Text(
                            stringResource(R.string.settings_web_link_confirm_from_link_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = onClose) { Text(stringResource(R.string.settings_cancel)) }
                        Button(onClick = onLink) { Text(stringResource(R.string.settings_web_link_action_link)) }
                    }
                }
                is PairingState.Waiting -> {
                    Text(
                        buildAnnotatedString {
                            append(stringResource(R.string.settings_web_link_waiting_computer))
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(PairingSession.spaced(state.code)) }
                        },
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        stringResource(R.string.settings_web_link_waiting_desc, state.browserName),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    OutlinedButton(onClick = onClose) { Text(stringResource(R.string.settings_cancel)) }
                }
                is PairingState.Linked -> {
                    Text(stringResource(R.string.settings_web_link_linked_to, state.browserName), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(if (state.computer) R.string.settings_web_link_linked_desc_computer else R.string.settings_web_link_linked_desc),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(onClick = onClose) { Text(stringResource(R.string.settings_done)) }
                }
                is PairingState.Failed -> {
                    state.code?.let {
                        Text(
                            buildAnnotatedString {
                                append(stringResource(R.string.settings_web_link_code_label))
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(PairingSession.spaced(it)) }
                            },
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    Text(state.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = onClose) { Text(stringResource(R.string.settings_ok)) }
                        Button(onClick = onScanAgain) { Text(stringResource(R.string.settings_web_link_scan_again)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceActionsDialog(device: LinkedDevice, onRename: () -> Unit, onRemove: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = { Text(device.name, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(Modifier.padding(top = 4.dp)) {
                TextButton(onClick = onRename) { Text(stringResource(R.string.settings_web_link_action_rename)) }
                if (!device.isMe) {
                    TextButton(onClick = onRemove, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                        Text(stringResource(R.string.settings_web_link_action_remove))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_close)) } },
    )
}

@Composable
private fun RenameDialog(device: LinkedDevice, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(device.name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = { Text(stringResource(R.string.settings_web_link_rename_dialog_title), style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = text, onValueChange = { text = it.take(60) }, singleLine = true)
                Text(
                    if (device.isMe) stringResource(R.string.settings_web_link_rename_me_hint) else stringResource(R.string.settings_web_link_rename_other_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text) }, enabled = text.isNotBlank()) { Text(stringResource(R.string.settings_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_cancel)) } },
    )
}

@Composable
private fun ConfirmDialog(title: String, text: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    StashAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = { Text(text, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = onConfirm, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Text(confirm)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_cancel)) } },
    )
}
