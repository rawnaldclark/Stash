package com.stash.feature.settings.weblink

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.res.stringResource
import com.stash.core.ui.components.StashAlertDialog
import com.stash.core.ui.components.buttons.TextButton
import com.stash.feature.settings.R
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.stash.core.common.onThisDevice
import com.stash.core.data.weblibrary.ImportSelection
import com.stash.core.data.weblink.WebLinkConfig
import com.stash.core.data.weblibrary.WebLibraryContent
import com.stash.core.data.weblink.inbox.AddOutcome
import com.stash.core.data.weblink.inbox.IncomingSend
import com.stash.core.data.weblink.inbox.OpenedSend
import com.stash.core.data.weblink.inbox.WebLinkInbox
import com.stash.feature.settings.WebLibraryImportViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** A received send being chosen from (the picker), or the line saying what an Add did. */
sealed interface InboxStep {
    data class Choosing(val send: IncomingSend, val content: WebLibraryContent, val pick: LibraryPick) : InboxStep

    /** Downloading and reading it (only ever after Add or Choose). */
    data class Opening(val send: IncomingSend) : InboxStep
    data class Adding(val send: IncomingSend) : InboxStep
    data class Added(val text: String) : InboxStep
}

/**
 * Receiving a send (link-sync spec §2.3): "Chrome on Windows sent you 3 playlists and 40 likes." Add merges it as importing the
 * file does (adds, never removes); Choose opens the same picker as an import; Not now keeps it for 7 days without asking again;
 * Discard deletes it. Shared by the prompt over the app and the "Waiting for you" list on Link Stash on the web.
 */
@HiltViewModel
class InboxViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val inbox: WebLinkInbox,
    config: WebLinkConfig,
) : ViewModel() {
    private val enabled = config.enabled

    /** The send to ask about over the app, or null (also while the feature is switched off). */
    val notice: StateFlow<IncomingSend?> = inbox.notice.map { it.takeIf { enabled } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val sends: StateFlow<List<IncomingSend>> = inbox.sends

    private val _step = MutableStateFlow<InboxStep?>(null)
    val step: StateFlow<InboxStep?> = _step.asStateFlow()

    fun refresh() {
        if (enabled) viewModelScope.launch { inbox.check(force = true) }
    }

    fun addAll(send: IncomingSend) = add(send, ImportSelection.ALL)

    /** Choose what to add: the send is downloaded and read now (never before the listener asks). */
    fun choose(send: IncomingSend) {
        if (_step.value is InboxStep.Opening || _step.value is InboxStep.Adding) return
        _step.value = InboxStep.Opening(send)
        openJob = viewModelScope.launch {
            _step.value = when (val o = inbox.open(send.sendId)) {
                is OpenedSend.Ok -> InboxStep.Choosing(send, o.content, WebLibraryImportViewModel.pickOf(o.content))
                is OpenedSend.Failed -> InboxStep.Added(o.message.onThisDevice())
            }
        }
    }

    private var openJob: kotlinx.coroutines.Job? = null

    /** Cancel on "Opening…" (review N21): the download stops; the send stays listed. */
    fun cancelOpening() {
        val st = _step.value as? InboxStep.Opening ?: return
        openJob?.cancel()
        openJob = null
        _step.value = null
        viewModelScope.launch { inbox.release(st.send.sendId) }
    }

    fun updatePick(pick: LibraryPick) {
        val s = _step.value as? InboxStep.Choosing ?: return
        _step.value = s.copy(pick = pick)
    }

    fun addChosen() {
        val s = _step.value as? InboxStep.Choosing ?: return
        add(s.send, WebLibraryImportViewModel.selectionOf(s.pick))
    }

    private fun add(send: IncomingSend, selection: ImportSelection) {
        if (_step.value is InboxStep.Adding) return
        _step.value = InboxStep.Adding(send)
        viewModelScope.launch {
            val text = try {
                when (val r = inbox.add(send.sendId, selection)) {
                    is AddOutcome.Added -> WebLibraryImportViewModel.resultText(r.result, context.resources)
                    is AddOutcome.Failed -> r.message.onThisDevice()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                context.getString(R.string.web_library_inbox_add_failed)
            }
            _step.value = InboxStep.Added(text)
        }
    }

    fun later(send: IncomingSend) = inbox.later(send.sendId)

    fun discard(send: IncomingSend) {
        viewModelScope.launch { inbox.discard(send.sendId) }
    }

    fun stepDone() {
        val st = _step.value
        if (st is InboxStep.Adding || st is InboxStep.Opening) return
        if (st is InboxStep.Choosing) viewModelScope.launch { inbox.release(st.send.sendId) }
        _step.value = null
    }
}

/** The prompt over the app (StashScaffold) when a linked browser sent something here. */
@Composable
fun InboxPrompt(viewModel: InboxViewModel = hiltViewModel()) {
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    val step by viewModel.step.collectAsStateWithLifecycle()
    val s = notice
    if (step == null && s != null) {
        SendDialog(
            send = s,
            onAdd = { viewModel.addAll(s) },
            onChoose = { viewModel.choose(s) },
            onLater = { viewModel.later(s) },
            onDiscard = { viewModel.discard(s) },
        )
    }
    InboxStepDialogs(step, viewModel)
}

/** "Chrome on Windows sent you 3 playlists and 40 likes." [Add to my library] [Choose…] [Not now] [Discard]. */
@Composable
fun SendDialog(send: IncomingSend, onAdd: () -> Unit, onChoose: () -> Unit, onLater: () -> Unit, onDiscard: () -> Unit) {
    StashAlertDialog(
        onDismissRequest = onLater,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = {
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(send.name) }
                    append(" ")
                    append(stringResource(R.string.settings_inbox_sent_you, send.summary))

                },
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Text(
                send.problem ?: stringResource(R.string.settings_inbox_adding_note),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        confirmButton = {
            Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                if (send.readable) {
                    TextButton(onClick = onAdd) { Text(stringResource(R.string.settings_inbox_add_to_library)) }
                    TextButton(onClick = onChoose) { Text(stringResource(R.string.settings_inbox_choose_what_to_add)) }
                    TextButton(onClick = onLater) { Text(stringResource(R.string.settings_inbox_not_now)) }
                }
                TextButton(onClick = onDiscard, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text(stringResource(R.string.settings_inbox_discard))
                }
            }
        },
    )
}

/** The picker for "Choose what to add", the wait while adding, and what it added. */
@Composable
fun InboxStepDialogs(step: InboxStep?, viewModel: InboxViewModel) {
    when (val st = step) {
        is InboxStep.Choosing -> LibraryPickerSheet(
            title = stringResource(R.string.settings_inbox_what_to_add),
            intro = WebLibraryImportViewModel.introOf(
                st.content,
                androidx.compose.ui.platform.LocalContext.current.resources,
                stringResource(R.string.settings_inbox_who_sent, st.send.name),
            ),
            pick = st.pick,
            onPick = viewModel::updatePick,
            actions = listOf(PickerAction(stringResource(R.string.settings_inbox_add_to_library), viewModel::addChosen, primary = true)),
            onDismiss = viewModel::stepDone,
        )
        is InboxStep.Opening -> AlertDialog(
            onDismissRequest = viewModel::cancelOpening,
            containerColor = MaterialTheme.colorScheme.surface,
            text = { Text(stringResource(R.string.settings_inbox_opening_what_sent, st.send.name), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = { TextButton(onClick = viewModel::cancelOpening) { Text(stringResource(R.string.settings_cancel)) } },
        )
        is InboxStep.Adding -> AlertDialog(
            onDismissRequest = {},
            containerColor = MaterialTheme.colorScheme.surface,
            text = { Text(stringResource(R.string.settings_inbox_adding_to_library), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {},
        )
        is InboxStep.Added -> AlertDialog(
            onDismissRequest = viewModel::stepDone,
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            text = { Text(st.text, style = MaterialTheme.typography.bodyMedium) },
            confirmButton = { TextButton(onClick = viewModel::stepDone) { Text(stringResource(R.string.settings_ok)) } },
        )
        null -> Unit
    }
}
