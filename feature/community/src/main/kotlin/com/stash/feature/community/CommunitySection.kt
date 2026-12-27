package com.stash.feature.community

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.feature.community.sessions.FirstTuneIn
import com.stash.feature.community.sessions.SessionsViewModel

/**
 * Home's Community section (redrawn 2026-12-26): Front row, with the stations on the air and this week's top posts taking
 * turns in it. A skeleton as tall while the first list loads, a card with Retry and "Share something" when it can't, "Be
 * the first" when there's nothing: there's always a way to post. Composed only while Community is on, so nothing here
 * runs, or asks the Worker anything, while it's off.
 *
 * Until the Worker says Sessions is on, nothing about it shows. [onOpenPlayer] opens the player on the room after a
 * tune-in; [onOpenStation] opens a station's page.
 */
@Composable
fun CommunitySection(
    onOpenPost: (String) -> Unit,
    onSeeAll: () -> Unit,
    onPost: () -> Unit,
    onOpenPlayer: () -> Unit = {},
    onOpenStation: (String) -> Unit = {},
    viewModel: CommunityViewModel = hiltViewModel(),
    sessions: SessionsViewModel = hiltViewModel(),
    front: FrontRowViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val sessionsState by sessions.state.collectAsStateWithLifecycle()
    val frontState by front.state.collectAsStateWithLifecycle()
    val listened by front.listened.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // Each time Home resumes (first open, back from another screen or from the background) the ages catch up and
    // the lists reload; the ViewModels throttle the reloads.
    LifecycleResumeEffect(Unit) {
        now = System.currentTimeMillis()
        viewModel.onShown()
        sessions.onShown()
        onPauseOrDispose {}
    }
    CommunitySnackbar(state.message, viewModel::messageShown)
    CommunitySnackbar(voteNoteText(state.voteNote), viewModel::voteNoteShown)
    CommunitySnackbar(sessionsState.message, sessions::messageShown)
    CommunitySnackbar(sessionsNoteText(sessionsState.note), sessions::noteShown)
    CommunitySnackbar(frontState.note?.let { stringResource(it.text) }, front::noteShown)
    FirstTuneIn(sessionsState.naming, onTuneIn = sessions::confirmName, onDismiss = sessions::cancelName)

    val ui = listUi(state, segment = null, now = now)
    val live = sessionsState.live.takeIf { sessionsState.on }.orEmpty()
    val items = frontRow((ui as? ListUi.Ready)?.chartPosts().orEmpty(), live)
    val header = @Composable { FrontHomeHeader(onPost = onPost, onSeeAll = onSeeAll) }
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        when {
            items.isNotEmpty() -> FrontRow(
                items = items,
                now = now,
                state = frontState,
                listened = listened,
                tuningIn = sessionsState.tuningIn,
                actions = communityActions(viewModel, front, sessions, onOpenPost, onOpenStation, onOpenPlayer),
                top = StageTop.HEADER,
                onPost = onPost,
                header = header,
            )
            ui == ListUi.Loading -> FrontSkeleton(StageTop.HEADER, header = header)
            else -> {
                val gutter = Modifier.padding(horizontal = 20.dp)
                header()
                Spacer(Modifier.height(8.dp))
                if (ui == ListUi.Failed) {
                    ErrorCard(onRetry = { viewModel.show(CommunityViewModel.Tab.HOME) }, modifier = gutter, onPost = onPost)
                } else {
                    EmptyCard(segment = null, onPost = onPost, modifier = gutter)
                }
            }
        }
    }
}

/** What Front row and the rows can do, on [posts]' list. */
internal fun communityActions(
    posts: CommunityViewModel,
    front: FrontRowViewModel,
    sessions: SessionsViewModel,
    onOpenPost: (String) -> Unit,
    onOpenStation: (String) -> Unit,
    onOpenPlayer: () -> Unit,
) = CommunityActions(
    openPost = { onOpenPost(it.id) },
    play = front::playOrPause,
    save = front::save,
    vote = posts::vote,
    wake = posts::wake,
    openStation = { onOpenStation(it.id) },
    tuneIn = { sessions.tuneIn(it, onOpenPlayer) },
    follow = front::follow,
)

/** What a Sessions note says. */
@Composable
internal fun sessionsNoteText(note: SessionsViewModel.Note?): String? = when (note) {
    SessionsViewModel.Note.END_YOURS_FIRST -> stringResource(R.string.sessions_end_yours_first)
    null -> null
}
