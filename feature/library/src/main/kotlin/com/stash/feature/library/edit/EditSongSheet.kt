package com.stash.feature.library.edit

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.stash.core.ui.components.LocalAppSnackbar
import com.stash.core.ui.components.LocalEditSong
import com.stash.core.ui.components.StashAlertDialog
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.core.ui.theme.StashTheme
import com.stash.data.download.files.CoverChoice
import com.stash.data.download.files.NewCover
import com.stash.feature.library.R

/** Gives every song menu under it "Edit details" ([LocalEditSong]), and shows the sheet that opens. */
@Composable
fun EditSongHost(viewModel: EditSongViewModel = hiltViewModel(), content: @Composable () -> Unit) {
    val open = remember(viewModel) { viewModel::open }
    CompositionLocalProvider(LocalEditSong provides open) { content() }

    val context = LocalContext.current
    val snackbar by rememberUpdatedState(LocalAppSnackbar.current)
    LaunchedEffect(viewModel) { viewModel.said.collect { snackbar?.show(context.getString(it.words)) } }

    val form by viewModel.form.collectAsStateWithLifecycle()
    form?.let {
        when {
            !it.away -> EditSongSheet(it, viewModel)
            // Put away with a change on it, not saving: nothing is lost before this is answered.
            !it.saving -> DiscardChangesDialog(onKeep = viewModel::stay, onDiscard = viewModel::close)
        }
    }
}

/** Asks before what was typed in Edit details is thrown away. Anything but Discard goes back to it. */
@Composable
internal fun DiscardChangesDialog(onKeep: () -> Unit, onDiscard: () -> Unit) {
    StashAlertDialog(
        onDismissRequest = onKeep,
        title = { Text(stringResource(R.string.edit_song_discard_title)) },
        text = { Text(stringResource(R.string.edit_song_discard_text)) },
        confirmButton = {
            TextButton(onClick = onDiscard) { Text(stringResource(R.string.edit_song_discard), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onKeep) { Text(stringResource(R.string.edit_song_keep_editing)) } },
    )
}

@get:StringRes
private val EditSaid.words: Int
    get() = when (this) {
        EditSaid.SAVED -> R.string.edit_song_saved
        EditSaid.IN_FILE -> R.string.edit_song_saved_in_file
        EditSaid.FILE_LATER -> R.string.edit_song_file_later
        EditSaid.FILE_FAILED -> R.string.edit_song_file_failed
        EditSaid.NOT_SAVED -> R.string.edit_song_save_failed
        EditSaid.NOT_IN_LIBRARY -> R.string.edit_song_not_in_library
        EditSaid.ORIGINAL_BACK -> R.string.edit_song_original_is_back
        EditSaid.ORIGINAL_FILE_LATER -> R.string.edit_song_original_file_later
        EditSaid.ORIGINAL_FILE_FAILED -> R.string.edit_song_original_file_failed
    }

/** Leaves the screen whichever way it is closed, and [EditSongViewModel.leave] says what that means: a new one opens to go back to it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditSongSheet(form: EditForm, viewModel: EditSongViewModel) {
    val surface = StashTheme.extendedColors.elevatedSurface
    StashModalBottomSheet(
        onDismissRequest = viewModel::leave,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = surface,
        properties = sheetBarsFollow(surface),
    ) {
        EditSongContent(
            form = form,
            onTitle = viewModel::title,
            onArtist = viewModel::artist,
            onAlbum = viewModel::album,
            onChangeFile = viewModel::changeFile,
            onPhoto = viewModel::photo,
            onFindCovers = viewModel::findCovers,
            onPick = viewModel::pick,
            onSameCover = viewModel::sameCover,
            onSave = viewModel::save,
            onPutBack = viewModel::putBack,
        )
    }
}

@Composable
internal fun EditSongContent(
    form: EditForm,
    onTitle: (String) -> Unit,
    onArtist: (String) -> Unit,
    onAlbum: (String) -> Unit,
    onChangeFile: (Boolean) -> Unit,
    onPhoto: (android.net.Uri) -> Unit,
    onFindCovers: () -> Unit,
    onPick: (CoverChoice) -> Unit,
    onSameCover: () -> Unit,
    onSave: () -> Unit,
    onPutBack: () -> Unit,
) {
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let(onPhoto) }
    // Save stays above what scrolls: with the covers and the keyboard on screen, reaching it by dragging back down closed the sheet.
    Column(Modifier.fillMaxWidth().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.edit_song_title), Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
            )
            if (form.saving) CircularProgressIndicator(Modifier.padding(end = 20.dp).size(20.dp), strokeWidth = 2.dp)
            else TextButton(onClick = onSave, enabled = form.canSave) { Text(stringResource(R.string.edit_song_save), fontWeight = FontWeight.SemiBold) }
        }

        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                Cover(form.picture, stringResource(R.string.edit_song_cover), Modifier.size(112.dp))
                Column {
                    TextButton(
                        onClick = { photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        enabled = !form.saving,
                    ) { Text(stringResource(R.string.edit_song_from_photos)) }
                    TextButton(onClick = onFindCovers, enabled = !form.saving && form.others != OtherCovers.Looking) {
                        Text(stringResource(R.string.edit_song_find_covers))
                    }
                    if (form.cover != NewCover.Same) {
                        TextButton(onClick = onSameCover, enabled = !form.saving) { Text(stringResource(R.string.edit_song_same_cover)) }
                    }
                }
            }

            CoversFound(form, onPick)
            form.problem?.let {
                Line(
                    when (it) {
                        EditProblem.PHOTO -> R.string.edit_song_photo_failed
                        EditProblem.COVER -> R.string.edit_song_cover_failed
                        EditProblem.SAVE -> R.string.edit_song_save_failed
                    },
                    error = true,
                )
            }

            Field(R.string.edit_song_field_title, form.title, onTitle)
            Field(R.string.edit_song_field_artist, form.artist, onArtist)
            Field(R.string.edit_song_field_album, form.album, onAlbum, last = true)

            if (form.song.hasFile) {
                Row(
                    Modifier.fillMaxWidth().toggleable(form.changeFile, enabled = !form.saving, role = Role.Switch, onValueChange = onChangeFile)
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                    Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.edit_song_file), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            stringResource(R.string.edit_song_file_why), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = form.changeFile, onCheckedChange = null, enabled = !form.saving)
                }
            }
            if (form.song.edited) {
                TextButton(onClick = onPutBack, enabled = !form.saving, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text(stringResource(R.string.edit_song_put_back), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun CoversFound(form: EditForm, onPick: (CoverChoice) -> Unit) = when (val others = form.others) {
    OtherCovers.NotAsked -> Unit
    OtherCovers.Looking -> Line(R.string.edit_song_looking)
    OtherCovers.None -> Line(R.string.edit_song_no_covers)
    OtherCovers.Failed -> Line(R.string.edit_song_covers_failed)
    is OtherCovers.Found -> LazyRow(
        Modifier.fillMaxWidth().padding(bottom = 12.dp),
        contentPadding = PaddingValues(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(others.covers, key = { it.url }) { choice ->
            val chosen = (form.cover as? NewCover.Found)?.url == choice.url
            val shape = RoundedCornerShape(10.dp)
            Cover(
                choice.url,
                if (choice.album.isBlank()) stringResource(R.string.edit_song_a_cover) else stringResource(R.string.edit_song_cover_of, choice.album),
                Modifier.size(76.dp).then(if (chosen) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape) else Modifier)
                    .semantics { selected = chosen }.clickable(enabled = !form.saving, role = Role.Button) { onPick(choice) },
                shape,
            )
        }
    }
}

@Composable
private fun Cover(picture: Any?, name: String, modifier: Modifier, shape: RoundedCornerShape = RoundedCornerShape(12.dp)) {
    Box(modifier.clip(shape).background(StashTheme.extendedColors.glassBackground), contentAlignment = Alignment.Center) {
        Icon(Icons.Default.MusicNote, contentDescription = null, tint = StashTheme.extendedColors.textTertiary)
        if (picture != null) AsyncImage(picture, contentDescription = name, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
private fun Line(@StringRes text: Int, error: Boolean = false) = Text(
    stringResource(text), Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp), style = MaterialTheme.typography.bodyMedium,
    color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun Field(@StringRes label: Int, value: String, onChange: (String) -> Unit, last: Boolean = false) {
    val name = stringResource(label)
    val shape = RoundedCornerShape(14.dp)
    BasicTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 5.dp).semantics { contentDescription = name },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = if (last) ImeAction.Done else ImeAction.Next),
        decorationBox = { inner ->
            Column(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(shape).background(StashTheme.extendedColors.glassBackground)
                    .border(1.dp, StashTheme.extendedColors.glassBorder, shape).padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(name, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                inner()
            }
        },
    )
}
