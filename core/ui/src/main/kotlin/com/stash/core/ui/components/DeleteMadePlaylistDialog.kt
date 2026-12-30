package com.stash.core.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.stash.core.ui.R
import com.stash.core.ui.components.buttons.TextButton

/**
 * Asks before a playlist Stash Bot made is deleted, from its card on Home or its own page: it can't be brought back, and its
 * shared link goes with it. Home asks the same way before a mix is deleted.
 *
 * @param everywhere It is deleted on all the listener's devices (a Stash account's space), and the question says so.
 * @param text What stays and what goes.
 */
@Composable
fun DeleteMadePlaylistDialog(
    name: String,
    everywhere: Boolean,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    text: String = stringResource(R.string.made_playlist_delete_text),
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.made_playlist_delete_title, name)) },
        text = {
            Column {
                Text(text)
                if (everywhere) {
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.made_playlist_delete_everywhere), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDelete) {
                Text(stringResource(R.string.made_playlist_delete_confirm), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}
