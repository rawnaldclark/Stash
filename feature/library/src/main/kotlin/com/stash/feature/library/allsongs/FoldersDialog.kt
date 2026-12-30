package com.stash.feature.library.allsongs

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.stash.core.data.db.entity.ScanFolderEntity
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.feature.library.R

/** The folders "On this device" scans: add, remove, rescan. */
@Composable
internal fun FoldersDialog(
    folders: List<ScanFolderEntity>,
    scanning: Boolean,
    onAddFolder: () -> Unit,
    onRemoveFolder: (ScanFolderEntity) -> Unit,
    onRescan: () -> Unit,
    playFirst: Boolean,
    onPlayFirstChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.allsongs_folders_dialog_title)) },
        text = {
            Column {
                if (folders.isEmpty()) {
                    Text(stringResource(R.string.allsongs_folders_dialog_empty))
                }
                folders.forEach { folder ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = folder.displayName,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { onRemoveFolder(folder) }) {
                            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.allsongs_cd_remove_folder, folder.displayName))
                        }
                    }
                }
                if (folders.isNotEmpty()) {
                    TextButton(onClick = onRescan, enabled = !scanning) { Text(stringResource(R.string.allsongs_rescan_now)) }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(value = playFirst, role = Role.Switch, onValueChange = onPlayFirstChange)
                            .padding(vertical = 8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.allsongs_play_first), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                stringResource(R.string.allsongs_play_first_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(checked = playFirst, onCheckedChange = null)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onAddFolder) {
                Icon(Icons.Filled.CreateNewFolder, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.allsongs_add_folder))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.allsongs_done)) } },
    )
}