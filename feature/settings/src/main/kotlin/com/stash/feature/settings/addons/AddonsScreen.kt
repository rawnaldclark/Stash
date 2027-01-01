package com.stash.feature.settings.addons

import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvInnerButtons
import com.stash.feature.settings.components.settingsTarget
import com.stash.feature.settings.components.SettingsKey
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.addons.MornyeVerifyFlow
import com.stash.core.addons.OfficialEntry
import com.stash.core.ui.components.StashSwitch
import com.stash.core.ui.components.rememberReorderableColumnState
import com.stash.core.ui.components.reorderHandle
import com.stash.core.ui.components.reorderableColumn
import com.stash.core.ui.components.reorderableRow
import com.stash.data.download.lossless.addon.AddonOverview
import com.stash.feature.settings.R
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsNavRow
import com.stash.feature.settings.components.SettingsRowPadH
import com.stash.feature.settings.components.SettingsScaffold
import com.stash.feature.settings.components.SettingsSectionLabel
import com.stash.feature.settings.components.settingsDivider
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Settings › Add-ons (add-ons plan phase 4 §2.1, §2.8): where songs come from, and in what order.
 *
 * **Play order**: Your Qobuz account (only when one is connected), Tidal, and each add-on that
 * plays songs, in the order Stash asks them, for streaming and for downloads alike. A row is dragged
 * by its handle, Home layout's way (TalkBack moves it with Move up / Move down); the first drag
 * saves the order. Each add-on has a switch, and says Official or Not made by Stash. Tapping a row
 * opens its page.
 *
 * **Get add-ons**: Add from a link (paste, or scan a code), and the official add-ons not added yet.
 */
@Composable
fun AddonsScreen(
    onBack: () -> Unit,
    onOpenAddon: (key: String) -> Unit,
    /** Opens Add from a link; with a link, straight at its preview (an official add-on's Add). */
    onAddFromLink: (link: String?) -> Unit,
    onOpenLosslessSources: () -> Unit,
    /** Opens Mornye extensions; with a key, at that extension's settings. */
    onOpenExtensions: (key: String?) -> Unit = {},
    modifier: Modifier = Modifier,
    /** True while a Mornye verification page is open: the app hides its bottom chrome over it. */
    onFullScreen: (Boolean) -> Unit = {},
    viewModel: AddonsViewModel = hiltViewModel(),
) {
    val soulseek: SoulseekViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val highlighted by viewModel.highlighted.collectAsStateWithLifecycle()
    val saveFailed by viewModel.saveFailed.collectAsStateWithLifecycle()
    val checkPage by viewModel.tidalCheckPage.collectAsStateWithLifecycle()
    val check by viewModel.tidalCheck.collectAsStateWithLifecycle()
    SaveFailedToast(saveFailed)
    val verify = viewModel.verify
    val verifying by (verify?.state ?: remember { MutableStateFlow<MornyeVerifyFlow.State>(MornyeVerifyFlow.State.Idle) })
        .collectAsStateWithLifecycle()
    VerifyToast(verify)
    val verifyingPage = verifying as? MornyeVerifyFlow.State.Page
    val verifyingKey = (verifying as? MornyeVerifyFlow.State.Opening)?.key
    if (verify != null && verifyingPage != null) {
        MornyeVerifyScreen(
            page = verifyingPage.url,
            isCallback = verify::isCallbackNow,
            onCaught = verify::caught,
            onDismiss = verify::closed,
            modifier = modifier,
            onFullScreen = onFullScreen,
        )
        return
    }
    val openPage = checkPage
    if (check == TidalCheck.Open && openPage != null) {
        TidalCheckScreen(
            page = openPage,
            onSolved = viewModel::onTidalCheckSolved,
            onDismiss = viewModel::onTidalCheckClosed,
            modifier = modifier,
        )
        return
    }
    // The new add-on's row stays tinted for a moment, then the mark is spent.
    LaunchedEffect(highlighted) {
        if (highlighted != null) {
            delay(HIGHLIGHT_MS)
            viewModel.onHighlightShown()
        }
    }
    AddonsContent(
        state = state,
        highlightedEntry = highlighted,
        onBack = onBack,
        onOpen = { row ->
            when (row.kind) {
                AddonOverview.Kind.QOBUZ -> onOpenLosslessSources()
                AddonOverview.Kind.SOULSEEK -> soulseek.open()
                else -> onOpenAddon(row.key)
            }
        },
        onAddFromLink = onAddFromLink,
        onDropped = viewModel::onDropped,
        onNudged = viewModel::onNudged,
        onSwitched = viewModel::onSwitched,
        onRemove = viewModel::onRemove,
        modifier = modifier,
        tidalCheck = if (checkPage != null || check is TidalCheck.Sending) check else null,
        onTidalCheck = viewModel::onTidalCheckOpened,
        onVerify = { row ->
            // A page to pass, or (for one that needs a setting) its settings.
            row.extensionKey?.let { if (row.status == AddonOverview.Status.NEEDS_SETTINGS) onOpenExtensions(it) else verify?.open(it) }
        },
        onOpenExtensions = if (viewModel.extensionsAvailable) ({ onOpenExtensions(null) }) else null,
        verifyingKey = verifyingKey,
        soulseek = { SoulseekSection(soulseek) },
    )
}

/** What verifying an extension came to, said once: verified, a page Stash will not open, or it did not work. */
@Composable
private fun VerifyToast(verify: MornyeVerifyFlow?) {
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(verify) {
        verify?.said?.collect { said ->
            val message = when (said) {
                MornyeVerifyFlow.Said.DONE -> R.string.settings_addons_verify_done
                MornyeVerifyFlow.Said.REFUSED -> R.string.settings_addons_verify_refused
                MornyeVerifyFlow.Said.FAILED -> R.string.settings_addons_verify_failed
            }
            android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }
}

/** [AddonsScreen] without its view model, for tests. */
@Composable
internal fun AddonsContent(
    state: AddonOverview.State,
    highlightedEntry: String?,
    onBack: () -> Unit,
    onOpen: (AddonOverview.Row) -> Unit,
    onAddFromLink: (String?) -> Unit,
    onDropped: (key: String, to: Int) -> Unit,
    onNudged: (key: String, up: Boolean) -> Unit,
    onSwitched: (AddonOverview.Row, Boolean) -> Unit,
    /** Remove on a row Stash turned off, after the user confirmed it. */
    onRemove: (AddonOverview.Row) -> Unit,
    modifier: Modifier = Modifier,
    /** Stash's Tidal's quick check when this phone should pass it (or it is being handed in); null: no card. */
    tidalCheck: TidalCheck? = null,
    onTidalCheck: () -> Unit = {},
    /** Verify or Sign in on a Mornye extension's row that waits for it. */
    onVerify: (AddonOverview.Row) -> Unit = {},
    /** Opens Mornye extensions; null when this build has none. */
    onOpenExtensions: (() -> Unit)? = null,
    /** The extension whose page is being asked for: its button shows progress, and no Verify button answers a tap. */
    verifyingKey: String? = null,
    /** The Soulseek section; a slot because it has its own view model. */
    soulseek: @Composable () -> Unit = {},
) {
    // The page's own scroll, so holding a dragged row near the top or bottom can scroll it.
    val scrollState = rememberScrollState()
    // The row whose Remove was tapped: it asks first.
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    SettingsScaffold(
        title = stringResource(R.string.settings_addons_title),
        onBack = onBack,
        modifier = modifier,
        scrollState = scrollState,
        pageKey = SettingsKey.ADDONS,
    ) {
        if (state.unreadable) {
            // Not an empty list: the add-ons the user added are still stored, they just couldn't be opened.
            SettingsGroupCard(
                rows = listOf(
                    {
                        Text(
                            text = stringResource(R.string.settings_addons_unreadable),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = SettingsRowPadH, vertical = 12.dp),
                        )
                    },
                ),
            )
        }
        if (tidalCheck != null) TidalCheckCard(tidalCheck, onTidalCheck)
        if (state.order.isNotEmpty()) {
            SettingsSectionLabel(stringResource(R.string.settings_addons_order_section), modifier = Modifier.settingsTarget(SettingsKey.ADDONS_ORDER))
            // One row (Tidal alone, for most people) has nothing to be dragged past: no word about
            // dragging, and no handle on it.
            val canReorder = state.order.size > 1
            if (canReorder) {
                Text(
                    text = stringResource(R.string.settings_addons_order_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            val rows = state.order.associateBy { it.key }
            // Dragged by the handle like a song in the queue; the drop saves the order once, as one move.
            val reorder = rememberReorderableColumnState(
                keys = state.order.map { it.key },
                scrollState = scrollState,
                onMove = onDropped,
            )
            SettingsGroupCard(
                rows = listOf(
                    {
                        // All the rows in one of the card's rows, each drawing its own hairline above it, so the
                        // hairlines move with the rows as they slide.
                        Column(modifier = Modifier.fillMaxWidth().reorderableColumn(reorder)) {
                            // The rows as shown, a drag's moves included. A key the list no longer has (it changed
                            // while a row was held) draws nothing.
                            val shown = reorder.rows.filter { it in rows }
                            shown.forEachIndexed { i, rowKey ->
                                val row = rows.getValue(rowKey)
                                key(rowKey) {
                                    val held = reorder.isDragging(rowKey)
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .reorderableRow(reorder, rowKey)
                                            // The queue's held row: opaque, so the rows it passes over don't show through.
                                            .then(if (held) Modifier.background(MaterialTheme.colorScheme.surfaceVariant) else Modifier),
                                    ) {
                                        // Always laid out, so a row is the same height wherever it goes; none shows
                                        // above the first row or on the held one.
                                        HorizontalDivider(
                                            color = if (i > 0 && !held) settingsDivider else Color.Transparent,
                                            thickness = 1.dp,
                                        )
                                        AddonRow(
                                            row = row,
                                            highlighted = row.entryKey != null && row.entryKey == highlightedEntry,
                                            onOpen = { onOpen(row) },
                                            onSwitched = { onSwitched(row, it) },
                                            onRemove = { removing = row.key },
                                            onVerify = { onVerify(row) },
                                            verifyingKey = verifyingKey,
                                            held = held,
                                            canMoveUp = i > 0 && !reorder.isDragging,
                                            canMoveDown = i < shown.lastIndex && !reorder.isDragging,
                                            onMoveUp = { onNudged(rowKey, true) },
                                            onMoveDown = { onNudged(rowKey, false) },
                                            handleModifier = if (canReorder) Modifier.reorderHandle(reorder, rowKey) else null,
                                        )
                                    }
                                }
                            }
                        }
                    },
                    {
                        Text(
                            text = stringResource(R.string.settings_addons_order_footer),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = SettingsRowPadH, vertical = 12.dp),
                        )
                    },
                ),
            )
        }

        if (state.others.isNotEmpty()) {
            SettingsSectionLabel(stringResource(R.string.settings_addons_other_section))
            SettingsGroupCard(
                rows = state.others.map { row ->
                    {
                        AddonRow(
                            row = row,
                            highlighted = row.entryKey != null && row.entryKey == highlightedEntry,
                            onOpen = { onOpen(row) },
                            onSwitched = { onSwitched(row, it) },
                            onRemove = { removing = row.key },
                            onVerify = { onVerify(row) },
                            verifyingKey = verifyingKey,
                        )
                    }
                },
            )
        }

        soulseek()

        SettingsSectionLabel(stringResource(R.string.settings_addons_get_section))
        SettingsGroupCard(
            rows = listOf<@Composable () -> Unit>(
                {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_addons_link_title),
                        modifier = Modifier.settingsTarget(SettingsKey.ADDONS_LINK),
                        subtitle = stringResource(R.string.settings_addons_link_subtitle),
                        leadingIcon = Icons.Rounded.Link,
                        onClick = { onAddFromLink(null) },
                    )
                },
            ) + listOfNotNull<@Composable () -> Unit>(
                onOpenExtensions?.let { open ->
                    {
                        SettingsNavRow(
                            title = stringResource(R.string.settings_addons_mornye_title),
                            subtitle = stringResource(R.string.settings_addons_mornye_subtitle),
                            leadingIcon = Icons.Rounded.Extension,
                            onClick = open,
                            modifier = Modifier.testTag("mornye_extensions_row"),
                        )
                    }
                },
            ) + state.official.map { entry ->
                {
                    val claimed = entry.id in state.claimed
                    OfficialRow(entry, claimedBy = state.claimed[entry.id], claimed = claimed, onAdd = { onAddFromLink(entry.manifestUrl) })
                }
            },
        )
        PageEndSpace()
    }

    val toRemove = removing?.let { key -> (state.order + state.others).firstOrNull { it.key == key } }
    if (toRemove != null) {
        RemoveAddonDialog(
            row = toRemove,
            title = toRemove.title(),
            onConfirm = {
                removing = null
                onRemove(toRemove)
            },
            onDismiss = { removing = null },
        )
    }
}

/**
 * One add-on (or one of the two named rows): its name, its mark and anything wrong with it, its
 * switch, and in the play order the queue's drag handle at the end ([handleModifier] makes it drag
 * the row). Tapping the text opens its page. The drag is touch only, so TalkBack and switch access
 * move the row with its Move up / Move down actions, one place at a time.
 *
 * An add-on Stash turned off has no switch: its row says so in one fixed sentence and offers Remove
 * (plan §1.6), which asks first.
 */
@Composable
private fun AddonRow(
    row: AddonOverview.Row,
    highlighted: Boolean,
    onOpen: () -> Unit,
    onSwitched: (Boolean) -> Unit,
    onRemove: () -> Unit = {},
    /** The row of an extension that waits for its verification or sign-in: its button. */
    onVerify: () -> Unit = {},
    /** The extension whose page is being asked for (null: none); while one is, no Verify button answers a tap. */
    verifyingKey: String? = null,
    held: Boolean = false,
    canMoveUp: Boolean = false,
    canMoveDown: Boolean = false,
    onMoveUp: () -> Unit = {},
    onMoveDown: () -> Unit = {},
    /** Null: a row with no place in the order, so no handle. */
    handleModifier: Modifier? = null,
) {
    val title = row.title()
    val mark = row.markLine()
    val problem = row.problemLine()
    val moveUp = stringResource(R.string.settings_addons_move_up, title)
    val moveDown = stringResource(R.string.settings_addons_move_down, title)
    val switchDesc = stringResource(R.string.settings_addons_switch_desc, title)
    val removeDesc = stringResource(R.string.settings_addons_remove_desc, title)
    val tint by animateColorAsState(
        targetValue = if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent,
        animationSpec = tween(400),
        label = "addedAddon",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(tint)
            .heightIn(min = 56.dp)
            .padding(end = if (handleModifier != null) 6.dp else SettingsRowPadH),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                // One stop for TalkBack (the name and the lines under it, with the moves); the switch stays a stop of its own.
                .tvInnerButtons()
                .tvFocusRing()
                .clickable(role = Role.Button, onClick = onOpen)
                .semantics(mergeDescendants = true) {
                    customActions = buildList {
                        if (canMoveUp) add(CustomAccessibilityAction(moveUp) { onMoveUp(); true })
                        if (canMoveDown) add(CustomAccessibilityAction(moveDown) { onMoveDown(); true })
                    }
                }
                .padding(start = SettingsRowPadH, end = 8.dp, top = 8.dp, bottom = 8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = if (row.on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (mark != null) {
                // The whole line, on as many lines as it needs (two, for a long address): never cut.
                // An address's end is the part that says whose it is; its start is whatever its owner
                // chose ("stashfm.app.login.example.net" must not read as "stashfm.app.login…").
                Text(
                    text = mark,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (problem != null) {
                Text(text = problem, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        // An extension that waits for a page or a setting gets its button, and keeps its switch (it can still be switched off).
        val waitsForAction = row.extensionKey != null &&
            (
                row.status == AddonOverview.Status.NEEDS_VERIFYING || row.status == AddonOverview.Status.NEEDS_SIGN_IN ||
                    row.status == AddonOverview.Status.NEEDS_SETTINGS
                )
        if (waitsForAction) {
            TextButton(onClick = onVerify, enabled = verifyingKey == null, modifier = Modifier.testTag("mornye_verify")) {
                if (verifyingKey != null && verifyingKey == row.extensionKey) {
                    val opening = stringResource(R.string.settings_addons_verify_opening)
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp).semantics { contentDescription = opening },
                        strokeWidth = 2.dp,
                    )
                } else Text(
                    stringResource(
                        when (row.status) {
                            AddonOverview.Status.NEEDS_SIGN_IN -> R.string.settings_addons_sign_in_action
                            AddonOverview.Status.NEEDS_SETTINGS -> R.string.settings_addons_settings_action
                            else -> R.string.settings_addons_verify_action
                        },
                    ),
                )
            }
        }
        if (row.canSwitch) {
            StashSwitch(
                checked = row.on,
                onCheckedChange = onSwitched,
                modifier = Modifier.semantics { contentDescription = switchDesc },
            )
        } else if (!waitsForAction && row.status == AddonOverview.Status.TURNED_OFF_BY_STASH && row.canRemove) {
            TextButton(
                onClick = onRemove,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.semantics { contentDescription = removeDesc },
            ) {
                Text(stringResource(R.string.settings_addons_remove))
            }
        }
        if (handleModifier != null) {
            Box(modifier = Modifier.size(HandleSize).testTag(ADDON_DRAG_HANDLE_TAG).then(handleModifier), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Default.DragHandle,
                    contentDescription = null, // TalkBack moves the row with its Move up / Move down actions
                    tint = if (held) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}

/**
 * An official add-on not added yet: its name, its Official mark with the one line the signed list says about it, and
 * Add; or, when one of the user's add-ons calls itself by its id, why it can't be added.
 */
@Composable
private fun OfficialRow(
    entry: OfficialEntry,
    /** The name of the user's add-on that calls itself by this one's id, if it has one. */
    claimedBy: String?,
    /**
     * One of the user's add-ons calls itself by this one's id: Add would only say "You already have
     * this add-on", so the row says why it can't be added and has no Add (review-885 round 2, b).
     */
    claimed: Boolean,
    onAdd: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (claimed) Modifier else Modifier.clickable(role = Role.Button, onClick = onAdd))
            .padding(horizontal = SettingsRowPadH, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AddonAvatar(entry.name, size = 32.dp)
        Spacer(modifier = Modifier.size(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = entry.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(
                text = stringResource(R.string.settings_addons_official_summary, entry.summary),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (claimed) {
                Text(
                    text = if (claimedBy != null) {
                        stringResource(R.string.settings_addons_official_claimed, claimedBy)
                    } else {
                        stringResource(R.string.settings_addons_official_claimed_unnamed)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (!claimed) {
            Text(
                text = stringResource(R.string.settings_addons_add),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/** The drag handle's touch target: the queue's. */
private val HandleSize = 48.dp

/** On each row's drag handle, so a test can count them: the handle says nothing to TalkBack (its row has the moves). */
internal const val ADDON_DRAG_HANDLE_TAG = "addon-drag-handle"

/** How long a just-added add-on's row stays tinted. */
private const val HIGHLIGHT_MS = 2_500L
