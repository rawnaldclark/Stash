package com.stash.feature.library.share

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.data.playlistfile.PlaylistTextExport
import com.stash.core.model.community.PostTarget
import com.stash.core.ui.components.LocalPostToCommunity
import com.stash.core.ui.components.buttons.Button
import com.stash.core.ui.components.buttons.OutlinedButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.feature.library.R

/** Spec §5 share sheet. Keyed per playlist so each playlist gets its own ViewModel. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareMixSheet(
    playlistId: Long,
    playlistName: String,
    trackCount: Int,
    onDismiss: () -> Unit,
    viewModel: ShareMixViewModel = hiltViewModel(key = "share-$playlistId"),
) {
    LaunchedEffect(playlistId) { viewModel.bind(playlistId, playlistName) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Stash Community (spec 2026-09-26 §3): offered in both states while Community is on.
    val postToCommunity = LocalPostToCommunity.current
    // Spec §5: "Create link" goes straight on to the Android share sheet once the link exists.
    var justCreated by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state) {
        val s = state
        if (justCreated && s is ShareMixUiState.Shared) { justCreated = false; sendLink(context, s.name, trackCount, s.url) }
        if (s is ShareMixUiState.NotShared && s.error != null) justCreated = false
    }
    StashModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text(stringResource(R.string.share_mix_title), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(12.dp))
            when (val s = state) {
                ShareMixUiState.Loading -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                is ShareMixUiState.NotShared -> {
                    var name by rememberSaveable { mutableStateOf(s.defaultName) }
                    var display by rememberSaveable { mutableStateOf(s.displayName.orEmpty()) }
                    var auto by rememberSaveable { mutableStateOf(true) }
                    OutlinedTextField(name, { name = it.take(100) }, label = { Text(stringResource(R.string.share_mix_name_label)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(display, { display = it.take(40) }, label = { Text(stringResource(R.string.share_mix_display_name_label)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.share_mix_keep_updated), Modifier.weight(1f))
                        Switch(checked = auto, onCheckedChange = { auto = it })
                    }
                    s.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Button(onClick = { justCreated = true; viewModel.create(name, display.ifBlank { null }, auto) }, enabled = !s.working, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(if (s.working) R.string.share_mix_creating_link else R.string.share_mix_create_link))
                    }
                    postToCommunity?.let { post ->
                        OutlinedButton(onClick = { onDismiss(); post(PostTarget.Playlist(playlistId)) }, enabled = !s.working, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.share_mix_post_community)) }
                    }
                }
                is ShareMixUiState.Shared -> {
                    Text(s.url, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { sendLink(context, s.name, trackCount, s.url) }) { Text(stringResource(R.string.share_mix_share_again)) }
                        OutlinedButton(onClick = { copy(context, s.url) }) { Text(stringResource(R.string.share_mix_copy_link)) }
                    }
                    postToCommunity?.let { post ->
                        OutlinedButton(onClick = { onDismiss(); post(PostTarget.Playlist(playlistId)) }) { Text(stringResource(R.string.share_mix_post_community)) }
                    }
                    if (s.canManage) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.share_mix_keep_updated), Modifier.weight(1f))
                            Switch(checked = s.autoUpdate, onCheckedChange = viewModel::setAutoUpdate)
                        }
                        var confirm by remember { mutableStateOf(false) }
                        TextButton(onClick = { if (confirm) viewModel.stopSharing(onDismiss) else confirm = true }) {
                            Text(stringResource(if (confirm) R.string.share_mix_stop_sharing_confirm else R.string.share_mix_stop_sharing), color = MaterialTheme.colorScheme.error)
                        }
                    }
                    s.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
            ExportSection(playlistId, playlistName, trackCount)
        }
    }
}

/**
 * Save as text file (issue #1111): the playlist as a song a line, "Artist - Title", saved where the listener picks, to keep
 * or to take to another app. Offered whether or not the mix has a link.
 */
@Composable
private fun ExportSection(
    playlistId: Long,
    playlistName: String,
    trackCount: Int,
    viewModel: PlaylistExportViewModel = hiltViewModel(key = "export-$playlistId"),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(PlaylistTextExport.MIME_TYPE)) { uri ->
        viewModel.save(playlistId, uri?.toString())
    }
    Spacer(Modifier.height(16.dp))
    HorizontalDivider()
    Spacer(Modifier.height(12.dp))
    Text(stringResource(R.string.share_mix_export_title), style = MaterialTheme.typography.titleMedium)
    Text(
        stringResource(R.string.share_mix_export_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))
    OutlinedButton(
        onClick = { picker.launch(viewModel.fileName(playlistName)) },
        enabled = !state.working && trackCount > 0,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(if (state.working) R.string.share_mix_saving else R.string.share_mix_save_text_file)) }
    state.message?.let {
        Text(it, color = if (state.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
    YouTubeMusicExport(playlistId, playlistName, trackCount, viewModel)
}

/**
 * Add to YouTube Music (issue #1111): a private copy of the playlist in the YouTube profile Stash is signed in to. Offered only
 * with a YouTube sign-in; songs that aren't in it are listed after, so nothing goes missing unsaid.
 */
@Composable
private fun YouTubeMusicExport(playlistId: Long, playlistName: String, trackCount: Int, viewModel: PlaylistExportViewModel) {
    LaunchedEffect(Unit) { viewModel.checkYouTube() }
    val yt by remember(viewModel, playlistId) { viewModel.youTubeState(playlistId) }.collectAsStateWithLifecycle(YouTubeExportUiState())
    val context = LocalContext.current
    if (!yt.available && yt.message == null) return
    Spacer(Modifier.height(8.dp))
    if (yt.available) {
        OutlinedButton(
            onClick = { viewModel.addToYouTubeMusic(playlistId, playlistName) },
            enabled = !yt.working && trackCount > 0,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                when {
                    !yt.working -> stringResource(if (yt.playlistUrl != null) R.string.youtube_export_add_another else R.string.youtube_export_add)
                    yt.total > 0 -> stringResource(R.string.youtube_export_finding_progress, yt.done, yt.total)
                    else -> stringResource(R.string.youtube_export_adding)
                },
            )
        }
    }
    yt.message?.let {
        Text(it, color = if (yt.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
    yt.playlistUrl?.let { url ->
        TextButton(onClick = { openUrl(context, url) }) { Text(stringResource(R.string.youtube_export_open)) }
    }
    if (yt.missing.isNotEmpty()) {
        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.youtube_export_missing_header, yt.missingTitle.orEmpty(), yt.missing.size), style = MaterialTheme.typography.labelLarge)
        yt.missing.take(MAX_MISSING_SHOWN).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (yt.missing.size > MAX_MISSING_SHOWN) {
            val extra = yt.missing.size - MAX_MISSING_SHOWN
            Text(pluralStringResource(R.plurals.youtube_export_and_more, extra, extra), style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = { copyList(context, yt.missing) }) { Text(stringResource(R.string.youtube_export_copy_list)) }
    }
}

private const val MAX_MISSING_SHOWN = 8

private fun openUrl(context: Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
}

private fun copyList(context: Context, lines: List<String>) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
        .setPrimaryClip(ClipData.newPlainText(context.getString(R.string.youtube_export_clipboard_label), lines.joinToString("\n")))
}

private fun sendLink(context: Context, name: String, count: Int, url: String) {
    val text = context.resources.getQuantityString(R.plurals.share_mix_send_text, count, name, count, url)
    val intent = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }
    context.startActivity(Intent.createChooser(intent, context.getString(R.string.share_mix_chooser_title, name)))
}

private fun copy(context: Context, url: String) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
        .setPrimaryClip(ClipData.newPlainText(context.getString(R.string.share_mix_clipboard_label), url))
}
