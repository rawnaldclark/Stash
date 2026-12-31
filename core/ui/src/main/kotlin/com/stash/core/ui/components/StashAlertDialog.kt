package com.stash.core.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape

/**
 * Material's AlertDialog with a [text] that scrolls once it is taller than the room left between the title and the buttons,
 * and fades at the edge where it goes on. Material cuts it there: at the largest text size "Delete Playlist & Songs" ended
 * in the middle of what its tick does, with no way to the rest.
 *
 * Every question that deletes, removes or ends something is this one (`QuestionsScrollTest`). Not for a [text] that scrolls
 * by itself, such as a list: that needs Material's own.
 */
@Composable
fun StashAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    shape: Shape = AlertDialogDefaults.shape,
    containerColor: Color = AlertDialogDefaults.containerColor,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        modifier = modifier,
        dismissButton = dismissButton,
        title = title,
        text = text?.let { words -> @Composable { ScrollingWords(words) } },
        shape = shape,
        containerColor = containerColor,
    )
}

@Composable
private fun ScrollingWords(words: @Composable () -> Unit) {
    val scroll = rememberScrollState()
    Column(Modifier.fadingEdges(scroll).verticalScroll(scroll)) { words() }
}
