package com.stash.feature.nowplaying.session

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.model.share.ShareLinks
import com.stash.core.ui.ambient.LocalAlbumChrome
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.R
import kotlinx.coroutines.delay

/** What the Start sheet's Public choice says and does. */
internal enum class PublicStart {
    /** Go live, as the Community pages start it. */
    READY,

    /** Community is off: the choice is there, dimmed, with where to turn it on. */
    COMMUNITY_OFF,

    /** Community is on, and the server isn't offering sessions right now. */
    UNAVAILABLE,
}

internal fun publicStart(communityOn: Boolean, available: Boolean): PublicStart = when {
    available -> PublicStart.READY
    !communityOn -> PublicStart.COMMUNITY_OFF
    else -> PublicStart.UNAVAILABLE
}

/** Long enough for a slow connection's first room; the engine says why in its own words when it can't. */
private const val START_WAIT_MS = 10_000L

/** A whole invite link fits, for whoever pastes one in place of the code. */
private const val CODE_MAX = 80

/**
 * Starting a session, the one way in the app does it (2026-12-26: Listen Together and Sessions are one feature). Private
 * is chosen when it opens: it needs nothing turned on, and a quick tap can't put anyone on the air. Public leads to Go
 * live, which asks for the station's name the first time. Under them, joining someone else's by its code.
 *
 * [state]: this phone's room; once it is in one the player closes this sheet and shows the invite.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StartSessionSheet(
    state: ListenTogetherState,
    name: String,
    onNameChange: (String) -> Unit,
    goLive: GoLive?,
    onStart: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ground = StashTheme.extendedColors.elevatedSurface
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ground,
        properties = sheetBarsFollow(ground),
    ) {
        StartSessionContent(
            connecting = state is ListenTogetherState.Connecting,
            name = name,
            onNameChange = onNameChange,
            public = publicStart(goLive?.communityOn == true, goLive?.available == true),
            onStart = onStart,
            onGoLive = { onDismiss(); goLive?.begin?.invoke() },
            onJoin = goLive?.let { live -> { code: String -> onDismiss(); live.join(code) } },
        )
    }
}

/** The sheet's content, on its own for the tests. [onJoin] null: nowhere to open a code, so it isn't offered. */
@Composable
internal fun StartSessionContent(
    connecting: Boolean,
    name: String,
    onNameChange: (String) -> Unit,
    public: PublicStart,
    onStart: () -> Unit,
    onGoLive: () -> Unit,
    onJoin: ((String) -> Unit)?,
) {
    var onAir by rememberSaveable { mutableStateOf(false) }
    // From the tap until the room opens. A start that fails goes to Idle by itself, and the engine's toast says why.
    var starting by remember { mutableStateOf(false) }
    LaunchedEffect(connecting) { if (!connecting) starting = false }
    LaunchedEffect(starting) { if (starting) { delay(START_WAIT_MS); starting = false } }
    val busy = starting || connecting
    // The choice went away (Community turned off meanwhile): back to private.
    val live = onAir && public == PublicStart.READY
    val chrome = LocalAlbumChrome.current
    val scheme = MaterialTheme.colorScheme

    Column(
        Modifier
            .fillMaxWidth()
            // Outside the scroll: the keyboard makes the visible part shorter, so what is brought into view lands above it.
            .imePadding()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
    ) {
        Text(stringResource(R.string.session_start), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        Text(
            stringResource(R.string.start_body),
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
        Column(Modifier.padding(top = 16.dp).selectableGroup(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Choice(
                Icons.Rounded.Lock,
                stringResource(R.string.start_private),
                stringResource(R.string.start_private_body),
                selected = !live,
                enabled = !busy,
                onClick = { onAir = false },
            )
            Choice(
                Icons.Rounded.Sensors,
                stringResource(R.string.start_public),
                stringResource(
                    when (public) {
                        PublicStart.READY -> R.string.start_public_body
                        PublicStart.COMMUNITY_OFF -> R.string.start_public_community_off
                        PublicStart.UNAVAILABLE -> R.string.start_public_unavailable
                    },
                ),
                selected = live,
                enabled = !busy && public == PublicStart.READY,
                dimmed = public != PublicStart.READY,
                onClick = { onAir = true },
            )
        }
        // A private session has no accounts: the name others see is the only thing to give. A station has its own.
        if (!live) {
            OutlinedTextField(
                value = name,
                onValueChange = onNameChange,
                label = { Text(stringResource(R.string.start_name)) },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
            )
        }
        Box(
            Modifier
                .padding(top = 18.dp)
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .tvFocusRing(CircleShape)
                .clip(CircleShape)
                .background(chrome.accent)
                .clickable(enabled = !busy, role = Role.Button) {
                    if (live) onGoLive() else { starting = true; onStart() }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(22.dp), color = chrome.onAccent, strokeWidth = 2.dp)
            } else {
                Text(stringResource(if (live) R.string.go_live_title else R.string.start_go), style = MaterialTheme.typography.titleMedium, color = chrome.onAccent)
            }
        }
        if (onJoin != null) JoinWithCode(enabled = !busy, onJoin = onJoin)
    }
}

@Composable
private fun Choice(
    icon: ImageVector,
    title: String,
    body: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    dimmed: Boolean = false,
) {
    val ext = StashTheme.extendedColors
    val scheme = MaterialTheme.colorScheme
    val accent = LocalAlbumChrome.current.accent
    val shape = MaterialTheme.shapes.large
    Row(
        Modifier
            .fillMaxWidth()
            .tvFocusRing(shape)
            .clip(shape)
            .background(ext.glassBackground)
            .border(if (selected) 2.dp else 1.dp, if (selected) accent else ext.glassBorder, shape)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = scheme.onSurface, modifier = Modifier.size(22.dp).alpha(if (dimmed) 0.45f else 1f))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = scheme.onSurface, modifier = Modifier.alpha(if (dimmed) 0.55f else 1f))
            // Never dimmed: for a choice that can't be made, this line says what to do about it.
            Text(body, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
        // The row is the control; the button only shows which.
        RadioButton(
            selected = selected,
            onClick = null,
            enabled = enabled,
            colors = RadioButtonDefaults.colors(selectedColor = accent, disabledSelectedColor = accent.copy(alpha = 0.5f)),
        )
    }
}

/** "Join with a code": the field opens in place, and takes the code as people write it, or the whole invite link. */
@Composable
private fun JoinWithCode(enabled: Boolean, onJoin: (String) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    if (!open) {
        TextButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
            Text(stringResource(R.string.start_join))
        }
        return
    }
    var typed by rememberSaveable { mutableStateOf("") }
    var wrong by rememberSaveable { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    // Compose keeps only the field itself above the keyboard. The line that grows under it comes into view with it.
    val inView = remember { BringIntoViewRequester() }
    var rowHeight by remember { mutableIntStateOf(0) }
    LaunchedEffect(rowHeight) { if (rowHeight > 0) inView.bringIntoView() }
    val go = {
        val code = ShareLinks.roomCode(typed)
        if (code == null) wrong = true else onJoin(code)
    }
    Spacer(Modifier.height(16.dp))
    Row(
        Modifier.bringIntoViewRequester(inView).onSizeChanged { rowHeight = it.height },
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedTextField(
            value = typed,
            onValueChange = { typed = it.replace('\n', ' ').take(CODE_MAX); wrong = false },
            label = { Text(stringResource(R.string.start_code)) },
            placeholder = { Text(stringResource(R.string.start_code_example), fontFamily = FontFamily.Monospace) },
            singleLine = true,
            isError = wrong,
            supportingText = if (wrong) ({ Text(stringResource(R.string.start_code_wrong)) }) else null,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Text,
                imeAction = ImeAction.Go,
            ),
            keyboardActions = KeyboardActions(onGo = { go() }),
            modifier = Modifier.weight(1f).focusRequester(focus),
        )
        Box(
            Modifier
                // Level with the field, whose label takes the first 8 dp.
                .padding(top = 8.dp)
                .height(56.dp)
                .tvFocusRing(CircleShape)
                .clip(CircleShape)
                .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.16f), CircleShape)
                .clickable(enabled = enabled && typed.isNotBlank(), role = Role.Button, onClick = go)
                .padding(horizontal = 22.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                stringResource(R.string.start_join_go),
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (typed.isBlank()) 0.5f else 1f),
            )
        }
    }
}
