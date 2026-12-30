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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.stash.core.data.db.entity.ScanFolderEntity
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.buttons.TextButton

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
        title = { Text("Scan folders") },
        text = {
            Column {
                if (folders.isEmpty()) {
                    Text("No folders yet. Songs in the folders you add (and their subfolders) show up here.")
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
                            Icon(Icons.Filled.Close, contentDescription = "Remove ${folder.displayName}")
                        }
                    }
                }
                if (folders.isNotEmpty()) {
                    TextButton(onClick = onRescan, enabled = !scanning) { Text("Rescan now") }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(value = playFirst, role = Role.Switch, onValueChange = onPlayFirstChange)
                            .padding(vertical = 8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Play these first", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "A playlist's song plays from your file when you have it, so it isn't streamed or downloaded.",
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
                Text("Add folder")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}