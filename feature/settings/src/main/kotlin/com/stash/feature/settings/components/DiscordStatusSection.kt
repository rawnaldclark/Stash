package com.stash.feature.settings.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.stash.core.data.prefs.DiscordStatusLine
import com.stash.core.data.prefs.DiscordStatusOptions
import com.stash.core.data.prefs.DiscordStatusPreference
import com.stash.core.data.prefs.DiscordStatusVerb
import com.stash.feature.settings.R

/**
 * How the Discord status reads, inside the Discord card once it's connected: Listening or Playing, what the short
 * status in the member list shows, and the title on the profile's card. Each choice says how the status will read.
 *
 * Pure presentation; the caller owns the options.
 */
@Composable
fun DiscordStatusSection(
    options: DiscordStatusOptions,
    onVerb: (DiscordStatusVerb) -> Unit,
    onLine: (DiscordStatusLine) -> Unit,
    onTitle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var choosingVerb by rememberSaveable { mutableStateOf(false) }
    var choosingLine by rememberSaveable { mutableStateOf(false) }
    var editingTitle by rememberSaveable { mutableStateOf(false) }

    val title = options.title.ifBlank { stringResource(R.string.settings_discord_status_title_default) }
    Column(modifier = modifier.fillMaxWidth()) {
        SettingsValueRow(
            title = stringResource(R.string.settings_discord_status_verb),
            value = verbName(options.verb),
            onClick = { choosingVerb = true },
        )
        SettingsValueRow(
            title = stringResource(R.string.settings_discord_status_line),
            value = lineName(options.line),
            onClick = { choosingLine = true },
        )
        SettingsValueRow(
            title = stringResource(R.string.settings_discord_status_title),
            value = title,
            onClick = { editingTitle = true },
        )
    }

    if (choosingVerb) {
        SettingsChoiceSheet(
            title = stringResource(R.string.settings_discord_status_verb),
            choices = DiscordStatusVerb.entries.map { SettingsChoice(it, verbName(it), reads(it, options.line, title)) },
            selected = options.verb,
            onSelect = onVerb,
            onDismiss = { choosingVerb = false },
        )
    }
    if (choosingLine) {
        SettingsChoiceSheet(
            title = stringResource(R.string.settings_discord_status_line),
            choices = DiscordStatusLine.entries.map { SettingsChoice(it, lineName(it), reads(options.verb, it, title)) },
            selected = options.line,
            onSelect = onLine,
            onDismiss = { choosingLine = false },
            footer = stringResource(R.string.settings_discord_status_line_footer),
        )
    }
    if (editingTitle) {
        DiscordTitleDialog(
            current = options.title,
            onSave = {
                onTitle(it)
                editingTitle = false
            },
            onDismiss = { editingTitle = false },
        )
    }
}

@Composable
private fun verbName(verb: DiscordStatusVerb): String = stringResource(
    when (verb) {
        DiscordStatusVerb.LISTENING -> R.string.settings_discord_status_listening
        DiscordStatusVerb.PLAYING -> R.string.settings_discord_status_playing
    },
)

@Composable
private fun lineName(line: DiscordStatusLine): String = stringResource(
    when (line) {
        DiscordStatusLine.TITLE -> R.string.settings_discord_status_title
        DiscordStatusLine.SONG -> R.string.settings_discord_status_song
        DiscordStatusLine.ARTIST -> R.string.settings_discord_status_artist
    },
)

/** The short status as friends will read it: "Listening to Stash", "Playing [song name]". */
@Composable
private fun reads(verb: DiscordStatusVerb, line: DiscordStatusLine, title: String): String = stringResource(
    when (verb) {
        DiscordStatusVerb.LISTENING -> R.string.settings_discord_status_reads_listening
        DiscordStatusVerb.PLAYING -> R.string.settings_discord_status_reads_playing
    },
    when (line) {
        DiscordStatusLine.TITLE -> title
        DiscordStatusLine.SONG -> stringResource(R.string.settings_discord_status_example_song)
        DiscordStatusLine.ARTIST -> stringResource(R.string.settings_discord_status_example_artist)
    },
)

/** The title in a dialog of its own, so nothing half typed reaches the profile. */
@Composable
private fun DiscordTitleDialog(
    current: String,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = { Text(stringResource(R.string.settings_discord_status_title_dialog)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.settings_discord_status_title_dialog_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(DiscordStatusPreference.TITLE_MAX) },
                    placeholder = { Text(stringResource(R.string.settings_discord_status_title_default)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { onSave(text) }),
                    modifier = Modifier.fillMaxWidth().testTag(DISCORD_TITLE_FIELD_TAG),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(text) }) { Text(stringResource(R.string.settings_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_cancel)) }
        },
    )
}

internal const val DISCORD_TITLE_FIELD_TAG = "discord_status_title"
