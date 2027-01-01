package com.stash.feature.settings.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.stash.core.data.listenbrainz.ListenBrainzPlaylistKind
import com.stash.core.ui.components.buttons.TextButton
import com.stash.feature.settings.R
import com.stash.core.ui.R as UiR

/** Connection state for the ListenBrainz section. Mirrors LastFmAuthState's shape. */
sealed interface ListenBrainzState {
    data object Disconnected : ListenBrainzState
    data object Validating : ListenBrainzState
    data class Connected(val pendingListens: Int, val nowPlayingEnabled: Boolean) : ListenBrainzState
    data class Error(val message: String) : ListenBrainzState
}

/** The weekly playlists ListenBrainz makes for the connected listener (issue #1113), as the card shows them. */
sealed interface ListenBrainzWeekly {
    /** Not connected, or not asked yet: no rows. */
    data object Hidden : ListenBrainzWeekly
    data object Loading : ListenBrainzWeekly

    /** Connected, and ListenBrainz has made none yet (it needs about a week of listens). */
    data object NoneYet : ListenBrainzWeekly

    /** ListenBrainz couldn't be reached: a row to try again. */
    data object Unavailable : ListenBrainzWeekly
    data class Ready(val playlists: List<ListenBrainzWeeklyPlaylist>) : ListenBrainzWeekly
}

/** One of this week's playlists: which it is, and its page, which Add from a link opens. */
data class ListenBrainzWeeklyPlaylist(val kind: ListenBrainzPlaylistKind, val url: String)

/** ListenBrainz's brand orange. */
private val ListenBrainzOrange = Color(0xFFEB743B)

/**
 * ListenBrainz on Accounts & Sync, in the same card as every other account.
 *
 * Auth is a pasted user token rather than an OAuth handshake, so Connect opens
 * a small dialog for it instead of keeping a text field on the screen. The
 * token is validated before it is stored, so a typo fails in the dialog rather
 * than silently never scrobbling; the dialog closes once it connects.
 *
 * Connecting starts from now: Stash keeps every play it has recorded, and
 * submitting that backlog would flood the listener's history (the drain has a
 * cutoff). The dialog says so in one line.
 *
 * Pure presentation; the caller owns all state.
 */
@Composable
fun ListenBrainzAccountCard(
    state: ListenBrainzState,
    tokenInput: String,
    onTokenInputChange: (String) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onNowPlayingToggle: (Boolean) -> Unit,
    onSyncNow: () -> Unit,
    isDraining: Boolean,
    modifier: Modifier = Modifier,
    weekly: ListenBrainzWeekly = ListenBrainzWeekly.Hidden,
    /** Opens a weekly playlist's page in Add from a link. */
    onOpenWeekly: (String) -> Unit = {},
    onRetryWeekly: () -> Unit = {},
) {
    var showTokenDialog by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state) {
        if (state is ListenBrainzState.Connected) showTokenDialog = false
    }
    if (showTokenDialog) {
        ListenBrainzTokenDialog(
            state = state,
            tokenInput = tokenInput,
            onTokenInputChange = onTokenInputChange,
            onConnect = onConnect,
            onDismiss = {
                // Leave nothing behind: reopening shows an empty field, not the
                // last attempt and its error.
                onTokenInputChange("")
                showTokenDialog = false
            },
        )
    }

    val (statusText, tone) = when (state) {
        is ListenBrainzState.Connected ->
            stringResource(R.string.settings_listenbrainz_connected) to AccountStatusTone.CONNECTED
        // While the dialog is up it shows the check and the error itself.
        else -> stringResource(R.string.settings_account_not_connected) to AccountStatusTone.NEUTRAL
    }
    AccountCard(
        serviceName = stringResource(R.string.settings_listenbrainz_title),
        icon = ImageVector.vectorResource(UiR.drawable.ic_brand_listenbrainz),
        accentColor = ListenBrainzOrange,
        statusText = statusText,
        statusTone = tone,
        modifier = modifier,
        extraContent = (state as? ListenBrainzState.Connected)?.let { connected ->
            {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_listenbrainz_now_playing_title),
                    checked = connected.nowPlayingEnabled,
                    onCheckedChange = onNowPlayingToggle,
                )
                ScrobbleQueueRow(
                    pending = connected.pendingListens,
                    draining = isDraining,
                    message = null,
                    onSendNow = onSyncNow,
                )
                ListenBrainzWeeklyRows(weekly, onOpenWeekly, onRetryWeekly)
            }
        },
    ) {
        if (state is ListenBrainzState.Connected) {
            AccountDisconnectButton(onDisconnect)
        } else {
            AccountConnectButton(ListenBrainzOrange, onClick = { showTokenDialog = true })
        }
    }
}

@Composable
private fun ListenBrainzTokenDialog(
    state: ListenBrainzState,
    tokenInput: String,
    onTokenInputChange: (String) -> Unit,
    onConnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    val validating = state is ListenBrainzState.Validating
    // Bound to local state, not the ViewModel's flow: a flow-backed value lags a
    // frame behind typing and the field drops characters / jumps the cursor.
    var text by rememberSaveable { mutableStateOf(tokenInput) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = { Text(stringResource(R.string.settings_listenbrainz_dialog_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.settings_listenbrainz_paste_token),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        onTokenInputChange(it)
                    },
                    label = { Text(stringResource(R.string.settings_listenbrainz_user_token_label)) },
                    singleLine = true,
                    enabled = !validating,
                    isError = state is ListenBrainzState.Error,
                    supportingText = (state as? ListenBrainzState.Error)?.let { { Text(it.message) } },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (text.isNotBlank()) onConnect() }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConnect, enabled = text.isNotBlank() && !validating) {
                Text(
                    if (validating) {
                        stringResource(R.string.settings_listenbrainz_validating)
                    } else {
                        stringResource(R.string.settings_account_connect)
                    },
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_cancel)) }
        },
    )
}

/**
 * This week's Weekly Jams and Weekly Exploration (and Daily Jams, for those who follow troi-bot), one row each with Open,
 * which goes to Add from a link: the playlist is added as a pasted one is, and next week's is a playlist of its own.
 */
@Composable
internal fun ListenBrainzWeeklyRows(
    weekly: ListenBrainzWeekly,
    onOpen: (String) -> Unit,
    onRetry: () -> Unit,
) {
    when (weekly) {
        ListenBrainzWeekly.Hidden -> Unit
        ListenBrainzWeekly.Loading -> WeeklyRow(stringResource(R.string.settings_listenbrainz_weekly_loading)) {
            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.padding(12.dp).size(20.dp))
        }
        ListenBrainzWeekly.NoneYet -> WeeklyRow(stringResource(R.string.settings_listenbrainz_weekly_none_yet), muted = true) {}
        ListenBrainzWeekly.Unavailable -> WeeklyRow(stringResource(R.string.settings_listenbrainz_weekly_unavailable), muted = true) {
            TextButton(onClick = onRetry) { Text(stringResource(R.string.settings_listenbrainz_weekly_retry)) }
        }
        is ListenBrainzWeekly.Ready -> weekly.playlists.forEach { playlist ->
            WeeklyRow(stringResource(weeklyTitle(playlist.kind))) {
                TextButton(onClick = { onOpen(playlist.url) }) { Text(stringResource(R.string.settings_listenbrainz_weekly_open)) }
            }
        }
    }
}

internal fun weeklyTitle(kind: ListenBrainzPlaylistKind): Int = when (kind) {
    ListenBrainzPlaylistKind.WEEKLY_JAMS -> R.string.settings_listenbrainz_weekly_jams
    ListenBrainzPlaylistKind.WEEKLY_EXPLORATION -> R.string.settings_listenbrainz_weekly_exploration
    ListenBrainzPlaylistKind.DAILY_JAMS -> R.string.settings_listenbrainz_daily_jams
    ListenBrainzPlaylistKind.OTHER -> R.string.settings_listenbrainz_playlist
}

@Composable
private fun WeeklyRow(text: String, muted: Boolean = false, end: @Composable () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = SettingsRowPadH, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f).padding(vertical = if (muted) 8.dp else 0.dp),
        )
        end()
    }
}
