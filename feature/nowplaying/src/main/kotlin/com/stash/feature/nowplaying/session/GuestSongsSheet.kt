package com.stash.feature.nowplaying.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.personColor
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.nowplaying.R
import com.stash.feature.nowplaying.listen.GuestsAddRow
import com.stash.feature.nowplaying.listen.SongRow

/** A private session's host and the songs their guests want: whether they go straight in, and the ones waiting for a yes. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GuestSongsSheet(
    room: ListenTogetherState.InRoom,
    offline: Boolean,
    onGuestsAddChange: (Boolean) -> Unit,
    onAnswer: (id: String, add: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val ground = StashTheme.extendedColors.elevatedSurface
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ground,
        properties = sheetBarsFollow(ground),
    ) {
        GuestSongsContent(room, offline, onGuestsAddChange, onAnswer)
    }
}

/** The sheet's content, on its own for the tests. Only the host has a switch and answers. */
@Composable
internal fun GuestSongsContent(
    room: ListenTogetherState.InRoom,
    offline: Boolean,
    onGuestsAddChange: (Boolean) -> Unit,
    onAnswer: (id: String, add: Boolean) -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    LazyColumn(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "title") {
            Text(stringResource(R.string.private_guest_songs), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        }
        // Only a room that knows guest adds can take them.
        if (room.isHost && room.roomKnowsAdds) {
            item(key = "switch") {
                Column(Modifier.padding(top = 4.dp)) {
                    GuestsAddRow(checked = room.myGuestsAdd, onCheckedChange = onGuestsAddChange)
                    // On or off alike: a suggestion the host approves gets skipped the same way a guest's own add does.
                    if (offline) {
                        Text(
                            stringResource(R.string.listen_guests_add_offline_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = muted,
                            // Lines up with the words inside the card above.
                            modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp),
                        )
                    }
                }
            }
        }
        if (room.isHost) {
            val waiting = waitingRequests(room)
            if (waiting.isEmpty()) {
                item(key = "none") {
                    Text(
                        stringResource(if (room.myGuestsAdd && room.roomKnowsAdds) R.string.private_suggestions_none_open else R.string.private_suggestions_none),
                        style = MaterialTheme.typography.bodyMedium,
                        color = muted,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            items(waiting, key = { it.id }) { song ->
                val from = room.suggestions.firstOrNull { it.id == song.id }?.from
                Column(Modifier.fillMaxWidth()) {
                    SongRow(
                        song.track,
                        detail = stringResource(R.string.private_from, song.from ?: stringResource(R.string.listen_someone)),
                        detailColor = from?.let(::personColor) ?: muted,
                    )
                    // Under the song, in line with its title: beside it they leave a long title no room.
                    Row(Modifier.padding(start = 52.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RowButton(stringResource(R.string.private_play_next), onClick = { onAnswer(song.id, true) })
                        RowButton(stringResource(R.string.private_dismiss), onClick = { onAnswer(song.id, false) }, strong = false)
                    }
                }
            }
        }
    }
}
