package com.stash.feature.nowplaying.listen

import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.stash.feature.nowplaying.R
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.EventBusy
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.ui.theme.StashTheme
import com.stash.core.ui.components.personColor
import com.stash.feature.nowplaying.R

/** Where an invite link lands: who's hosting, what's playing, your name, and one big Join (spec §5–§6). */
@Composable
fun JoinSessionScreen(onBack: () -> Unit, onJoined: () -> Unit, viewModel: JoinSessionViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val current by viewModel.current.collectAsStateWithLifecycle()
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp),
    ) {
        IconButton(onClick = onBack, modifier = Modifier.padding(top = 4.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.listen_back))
        }
        AnimatedContent(targetState = state, transitionSpec = { fadeIn(androidx.compose.animation.core.tween(com.stash.core.ui.theme.StashMotion.SCREEN_SWAP_MS)) togetherWith fadeOut(androidx.compose.animation.core.tween(com.stash.core.ui.theme.StashMotion.SCREEN_SWAP_MS)) }, label = "join") { s ->
            when (s) {
                JoinSessionViewModel.UiState.Loading -> Box(Modifier.fillMaxWidth().height(320.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                is JoinSessionViewModel.UiState.Ready -> Ready(s, viewModel, current, onJoined)
                JoinSessionViewModel.UiState.Full -> Problem(
                    Icons.Default.Groups,
                    stringResource(R.string.listen_session_full_title),
                    stringResource(R.string.listen_session_full_body),
                    action = stringResource(R.string.room_close),
                    onAction = onBack,
                )
                JoinSessionViewModel.UiState.Ended -> Problem(
                    Icons.Default.EventBusy,
                    stringResource(R.string.listen_session_ended_title),
                    stringResource(R.string.listen_session_ended_body),
                    action = stringResource(R.string.room_close),
                    onAction = onBack,
                )
                JoinSessionViewModel.UiState.NoSuchCode -> Problem(
                    Icons.Default.SearchOff, stringResource(R.string.join_no_such_code), stringResource(R.string.join_no_such_code_body),
                    action = stringResource(R.string.room_close), onAction = onBack,
                )
                JoinSessionViewModel.UiState.RateLimited -> Problem(
                    Icons.Default.HourglassTop,
                    stringResource(R.string.listen_session_rate_limited_title),
                    stringResource(R.string.listen_session_rate_limited_body),
                    action = stringResource(R.string.listen_try_again),
                    onAction = viewModel::retry,
                )
                JoinSessionViewModel.UiState.Failed -> Problem(
                    Icons.Default.CloudOff,
                    stringResource(R.string.listen_session_failed_title),
                    stringResource(R.string.listen_session_failed_body),
                    action = stringResource(R.string.listen_try_again),
                    onAction = viewModel::retry,
                )
            }
        }
    }
}

@Composable
private fun Ready(
    s: JoinSessionViewModel.UiState.Ready,
    viewModel: JoinSessionViewModel,
    current: ListenTogetherState,
    onJoined: () -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val host = s.hostName ?: stringResource(R.string.listen_friend)
    // Not while joining: the room lets us in a moment before Now Playing opens, and the form shouldn't jump.
    val here = viewModel.alreadyHere && !viewModel.joining
    Column(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        // The host's face; their room colour comes from their member id, which the preview doesn't carry.
        Box(
            Modifier.size(84.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary).border(3.dp, HOST_RING, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                initials(s.hostName),
                color = MaterialTheme.colorScheme.onPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 32.dp.asLetters(),
                lineHeight = 38.dp.asLetters(),
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(20.dp))
        Text(
            stringResource(if (here) R.string.listen_you_are_in_session else R.string.listen_join_session, host),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(StashTheme.extendedColors.success, CircleShape))
            Spacer(Modifier.width(6.dp))
            Text(pluralStringResource(R.plurals.listen_listening_now, s.memberCount, s.memberCount), style = MaterialTheme.typography.bodyMedium, color = muted)
        }
        s.track?.let { t ->
            Spacer(Modifier.height(24.dp))
            val shape = RoundedCornerShape(16.dp)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(StashTheme.extendedColors.glassBackground)
                    .border(1.dp, StashTheme.extendedColors.glassBorder, shape)
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(48.dp).clip(RoundedCornerShape(10.dp)).background(personColor(t.title + t.artist).copy(alpha = 0.7f)),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Default.MusicNote, contentDescription = null, tint = Color(0xFF0D0D18).copy(alpha = 0.6f)) }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.listen_now_playing_label), style = MaterialTheme.typography.labelSmall, color = muted, fontWeight = FontWeight.Bold)
                    Text(t.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(t.artist, style = MaterialTheme.typography.bodySmall, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        if (!here) {
            OutlinedTextField(
                value = viewModel.name,
                onValueChange = viewModel::onNameChange,
                label = { Text(stringResource(R.string.listen_show_my_name_as)) },
                singleLine = true,
                enabled = !viewModel.joining,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { viewModel.join(onJoined) }),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(16.dp))
        }
        Button(
            onClick = { viewModel.join(onJoined) },
            enabled = !viewModel.joining,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            if (viewModel.joining) {
                // The disabled button's own content colour: onPrimary is meant for the enabled fill.
                CircularProgressIndicator(
                    Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = androidx.compose.material3.LocalContentColor.current,
                )
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.listen_joining))
            } else {
                Text(stringResource(if (here) R.string.listen_open_session else R.string.listen_join))
            }
        }
        val note = when {
            here -> null
            current is ListenTogetherState.InRoom && (current as ListenTogetherState.InRoom).isHost ->
                stringResource(R.string.listen_join_note_hosting)
            current !is ListenTogetherState.Idle -> stringResource(R.string.listen_join_note_in_other)
            else -> stringResource(R.string.listen_join_note_queue)
        }
        if (note != null) {
            Spacer(Modifier.height(12.dp))
            Text(note, style = MaterialTheme.typography.bodySmall, color = muted, textAlign = TextAlign.Center)
        }
    }
}

/** A room that can't be joined: what happened, in plain words, and one way on. */
@Composable
private fun Problem(icon: ImageVector, title: String, body: String, action: String, onAction: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(top = 64.dp, bottom = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(72.dp).clip(CircleShape).background(StashTheme.extendedColors.glassBackground),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(32.dp)) }
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        Spacer(Modifier.height(4.dp))
        OutlinedButton(onClick = onAction) { Text(action) }
    }
}
