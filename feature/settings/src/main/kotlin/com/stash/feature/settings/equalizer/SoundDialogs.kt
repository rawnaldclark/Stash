package com.stash.feature.settings.equalizer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.stash.core.media.equalizer.BitPerfectDac
import com.stash.core.media.equalizer.EqLooks
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.settings.R

/** The Sound sheet's dialogs: one card, as the mockup's "Use the equalizer on this DAC?" is drawn. */
@Composable
private fun SoundDialogCard(
    icon: ImageVector,
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        val shape = RoundedCornerShape(28.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(StashTheme.extendedColors.elevatedSurface)
                .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f), shape)
                .padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(24.dp))
            }
            Text(
                title,
                style = MaterialTheme.typography.headlineSmall.copy(fontSize = 22.sp, lineHeight = 28.sp),
                color = MaterialTheme.colorScheme.onSurface,
            )
            content()
        }
    }
}

/** A 48 dp button of the dialogs: filled in the accent ([primary]) or outlined. */
@Composable
private fun DialogButton(text: String, primary: Boolean, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = modifier
            .height(48.dp)
            .tvFocusRing(shape)
            .clip(shape)
            .background(if (primary) accent.copy(alpha = if (enabled) 1f else 0.35f) else onSurface.copy(alpha = 0.04f))
            .border(1.dp, if (primary) accent.copy(alpha = if (enabled) 1f else 0.35f) else onSurface.copy(alpha = 0.14f), shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
            color = when {
                !primary -> onSurface
                enabled -> MaterialTheme.colorScheme.onPrimary
                else -> MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.6f)
            },
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * "Use the equalizer on this DAC?": asked once for each DAC that can play bit-perfect, the first time the equalizer
 * would shape what it plays. Dismissed (back, outside) is "Keep bit-perfect": nothing changes from how it played.
 */
@Composable
fun DacQuestionDialog(dac: BitPerfectDac, onUse: () -> Unit, onKeep: () -> Unit) {
    SoundDialogCard(icon = Icons.Rounded.Usb, title = stringResource(R.string.sound_dac_title), onDismiss = onKeep) {
        Text(
            stringResource(R.string.sound_dac_body, dac.name),
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.82f),
        )
        Text(
            stringResource(R.string.sound_dac_note),
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DialogButton(stringResource(R.string.sound_dac_use), primary = true, modifier = Modifier.fillMaxWidth().testTag("dac_use"), onClick = onUse)
            DialogButton(stringResource(R.string.sound_dac_keep), primary = false, modifier = Modifier.fillMaxWidth().testTag("dac_keep"), onClick = onKeep)
        }
    }
}

/** Naming a look: "Save as look" (empty) or "Rename look" ([initial]); at most [EqLooks.NAME_MAX] characters. */
@Composable
internal fun LookNameDialog(
    title: String,
    confirm: String,
    initial: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    val ok = name.isNotBlank()
    SoundDialogCard(icon = Icons.Rounded.GraphicEq, title = title, onDismiss = onDismiss) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(EqLooks.NAME_MAX) },
            label = { Text(stringResource(R.string.sound_look_name)) },
            singleLine = true,
            supportingText = {
                Text("${name.length} / ${EqLooks.NAME_MAX}", modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.End)
            },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (ok) onConfirm(name.trim()) }),
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f),
            ),
            modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("look_name"),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            DialogButton(stringResource(R.string.sound_cancel), primary = false, modifier = Modifier.weight(1f), onClick = onDismiss)
            DialogButton(confirm, primary = true, enabled = ok, modifier = Modifier.weight(1f).testTag("look_name_confirm")) {
                onConfirm(name.trim())
            }
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
}

/** Twelve looks saved: delete one to save another. */
@Composable
internal fun LooksFullDialog(onDismiss: () -> Unit) {
    SoundDialogCard(icon = Icons.Rounded.GraphicEq, title = stringResource(R.string.sound_save_title), onDismiss = onDismiss) {
        Text(
            stringResource(R.string.sound_looks_full, EqLooks.MAX_SAVED),
            style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.82f),
        )
        DialogButton(stringResource(android.R.string.ok), primary = true, modifier = Modifier.fillMaxWidth(), onClick = onDismiss)
    }
}
