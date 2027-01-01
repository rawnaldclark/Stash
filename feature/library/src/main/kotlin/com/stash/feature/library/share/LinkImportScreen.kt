package com.stash.feature.library.share

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.LibraryAdd
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.data.link.LinkKind
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.ui.components.bottomChromePadding
import com.stash.core.ui.components.buttons.Button
import com.stash.core.ui.components.buttons.OutlinedButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.theme.StashTheme
import com.stash.core.ui.util.formatDuration
import com.stash.core.ui.util.formatTotalDuration
import com.stash.feature.library.R

/**
 * A pasted or shared Spotify / YouTube link: its cover full width as a shared mix shows it, what it is and how long, a
 * Download switch and Add to library, then its songs. Once added, Open goes to the playlist it became. A playlist file picked
 * from the Library's "+" shows here the same way, "From a file".
 */
@Composable
fun LinkImportScreen(
    onBack: () -> Unit,
    onOpenPlaylist: (Long) -> Unit,
    viewModel: LinkImportViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val s = when (val st = state) {
        LinkImportUiState.Loading -> {
            BareScreen(onBack) { CircularProgressIndicator() }
            return
        }
        is LinkImportUiState.Failed -> {
            BareScreen(onBack) {
                Text(
                    st.messageRes?.let { stringResource(it) } ?: st.message,
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
                if (st.retryable) { Spacer(Modifier.height(16.dp)); Button(onClick = viewModel::load) { Text(stringResource(R.string.link_import_retry)) } }
            }
            return
        }
        is LinkImportUiState.Ready -> st
    }
    val p = s.preview
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottomChromePadding(24.dp))) {
        item {
            SharedHeroCover(listOfNotNull(p.coverUrl), onBack)
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
                Text(
                    // A file has no service: just what it is.
                    if (p.fromFile) stringResource(R.string.playlist_file_kind)
                    else stringResource(R.string.link_import_kind_format, p.service, stringResource(kindWordRes(p.kind))),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    p.name,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                val total = p.songs.sumOf { it.durationMs ?: 0L }
                Text(
                    listOfNotNull(
                        p.byline ?: if (p.fromFile) stringResource(R.string.playlist_file_from) else null,
                        pluralStringResource(R.plurals.library_songs_count, p.songs.size, p.songs.size).takeIf { p.kind != LinkKind.SONG },
                        total.takeIf { it > 0 }?.let { if (p.kind == LinkKind.SONG) formatDuration(it) else formatTotalDuration(it) },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (p.soundCloudSongs?.any { it.preview } == true) {
                    Text(stringResource(R.string.link_import_previews_note), style = MaterialTheme.typography.bodySmall)
                }
                if (p.partial) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (p.service == "Spotify") {
                            pluralStringResource(R.plurals.link_import_partial_spotify, p.songs.size, p.songs.size)
                        } else {
                            pluralStringResource(R.plurals.link_import_partial, p.songs.size, p.songs.size)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = StashTheme.extendedColors.textTertiary,
                    )
                }
                Spacer(Modifier.height(16.dp))
                DownloadRow(
                    on = s.download,
                    enabled = s.progress == null && s.added == null && (p.soundCloudSongs?.any { !it.preview } ?: true),
                    kind = p.kind,
                    onChange = viewModel::setDownload,
                )
                Spacer(Modifier.height(12.dp))
                Actions(s, onOpenPlaylist, viewModel::add)
                if (p.fromList != null && s.added == null && s.progress == null) {
                    TextButton(onClick = viewModel::openList) { Text(stringResource(R.string.link_import_add_whole_playlist)) }
                }
                s.message?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                Spacer(Modifier.height(12.dp))
            }
        }
        if (p.kind != LinkKind.SONG) itemsIndexed(p.songs) { i, song -> LinkSongRow(i + 1, song) }
    }
}

@androidx.annotation.StringRes
private fun kindWordRes(kind: LinkKind): Int = when (kind) {
    LinkKind.PLAYLIST -> R.string.link_kind_playlist
    LinkKind.ALBUM -> R.string.link_kind_album
    LinkKind.SONG -> R.string.link_kind_song
}

/** Download: keep the playlist it becomes on this phone (its Download switch, turned on with the add). */
@Composable
private fun DownloadRow(on: Boolean, enabled: Boolean, kind: LinkKind, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.library_download), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(
                stringResource(if (kind == LinkKind.SONG) R.string.link_import_download_song_desc else R.string.link_import_download_list_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = on, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun Actions(s: LinkImportUiState.Ready, onOpenPlaylist: (Long) -> Unit, onAdd: () -> Unit) {
    val progress = s.progress
    val added = s.added
    // An album saved already (any service, any way): nothing to add, only to download.
    val savedAlbum = s.existingId != null && s.preview.kind == LinkKind.ALBUM
    when {
        progress != null -> Column {
            val (done, total) = progress
            LinearProgressIndicator(
                progress = { if (total > 0) done.toFloat() / total else 0f },
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                pluralStringResource(R.plurals.link_import_adding_progress, total, done, total),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        added != null -> Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    when {
                        added.songsAdded > 0 -> pluralStringResource(R.plurals.link_import_added_songs, added.songsAdded, added.songsAdded)
                        savedAlbum && s.download -> stringResource(R.string.link_import_already_downloading)
                        savedAlbum -> stringResource(R.string.link_import_already_in_library)
                        else -> stringResource(R.string.link_import_all_in_library)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { onOpenPlaylist(added.playlistId) },
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 12.dp),
                shape = RoundedCornerShape(12.dp),
            ) { Text(stringResource(R.string.link_import_open_in_library)) }
        }
        else -> Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
            if (!savedAlbum || s.download) Button(
                onClick = onAdd,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(vertical = 12.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(if (savedAlbum) Icons.Default.Download else Icons.Default.LibraryAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                // In the library already (pasted before): adding again brings only what it lacks. A saved album is
                // never saved twice (LinkImporter.add): Download keeps the copy already here on the phone.
                Text(
                    stringResource(
                        when {
                            savedAlbum -> R.string.library_download
                            s.existingId != null && s.preview.kind != LinkKind.SONG -> R.string.link_import_add_whats_new
                            else -> R.string.link_import_add_to_library
                        },
                    ),
                )
            }
            if (s.existingId != null) {
                OutlinedButton(
                    onClick = { onOpenPlaylist(s.existingId) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(vertical = 12.dp),
                    shape = RoundedCornerShape(12.dp),
                ) { Text(stringResource(R.string.library_open)) }
            }
        }
    }
}

/** A song of the link: its number, cover, title and artist, and length. */
@Composable
private fun LinkSongRow(number: Int, song: WireSong) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            "$number",
            style = MaterialTheme.typography.bodyMedium,
            color = StashTheme.extendedColors.textTertiary,
            textAlign = TextAlign.Center,
            modifier = Modifier.width(24.dp),
        )
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(6.dp))) {
            SharedCover(song.artwork.take(1), Modifier.fillMaxSize(), quiet = true)
        }
        Column(Modifier.weight(1f)) {
            Text(song.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                song.artist,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        song.durationMs?.takeIf { it > 0 }?.let {
            Text(formatDuration(it), style = MaterialTheme.typography.bodySmall, color = StashTheme.extendedColors.textTertiary)
        }
    }
}
