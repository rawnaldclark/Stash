package com.stash.feature.community

import android.widget.Toast
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.rounded.LibraryAdd
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.focusable
import com.stash.core.model.community.CommunityPost
import com.stash.core.model.share.ShareConfig
import com.stash.core.model.share.SharedTrack
import com.stash.core.ui.ambient.AccentRoles
import com.stash.core.ui.ambient.rememberCoverRoles
import com.stash.core.ui.components.LocalAppSnackbar
import com.stash.core.ui.components.StashAlertDialog
import com.stash.core.ui.components.bottomChromePadding
import com.stash.core.ui.components.buttons.Button
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.isTv
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.feature.community.CommunityPostViewModel.UiState
import com.stash.feature.community.sessions.ListLabel
import com.stash.feature.community.sessions.listRow

/**
 * One post (spec 2026-09-26 §3, redrawn 2026-12-26 as Front row's inside): its cover to the top edge, fading into the
 * page, and standing on it who made it and when, the title, what it is, and what you can do, with the votes.
 *
 *  - A playlist or mix: Play and Shuffle, Save a copy, then its songs as posted.
 *  - A song: Play (the song, then a radio grows from it) and Like; the artist's name opens their artist
 *    page; then "More from Community".
 */
@Composable
fun CommunityPostScreen(
    onBack: () -> Unit,
    onOpenPlaylist: (Long) -> Unit,
    onOpenPost: (String) -> Unit,
    onOpenArtist: (id: String, name: String, avatarUrl: String?) -> Unit,
    viewModel: CommunityPostViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val related by viewModel.related.collectAsStateWithLifecycle()
    val openingArtist by viewModel.openingArtist.collectAsStateWithLifecycle()
    val loaded = state as? UiState.Loaded
    val snackbar = LocalAppSnackbar.current
    val context = LocalContext.current
    val takenDown = stringResource(R.string.community_taken_down)
    // Saveable, so the dialog survives rotation.
    var confirmTakeDown by rememberSaveable { mutableStateOf(false) }
    CommunitySnackbar(loaded?.message, viewModel::messageShown)
    CommunitySnackbar(voteNoteText(loaded?.voteNote), viewModel::voteNoteShown)
    when (val s = state) {
        is UiState.Loaded -> PostBody(
            s = s,
            related = related,
            openingArtist = openingArtist,
            viewModel = viewModel,
            onBack = onBack,
            onOpenPlaylist = onOpenPlaylist,
            onOpenPost = onOpenPost,
            onOpenArtist = onOpenArtist,
            onTakeDown = { confirmTakeDown = true },
        )
        else -> Column(Modifier.fillMaxSize().statusBarsPadding()) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.community_back)) }
            when (s) {
                UiState.Loading -> Centered { CircularProgressIndicator() }
                UiState.Gone -> Centered {
                    Text(stringResource(R.string.community_post_gone), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                }
                is UiState.Failed -> Centered {
                    Text(s.message, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = viewModel::load) { Text(stringResource(R.string.community_retry)) }
                }
                is UiState.Loaded -> Unit
            }
        }
    }
    // Waits for the post: after the app is restored, the saved dialog can come back before it loads.
    if (confirmTakeDown && loaded != null) {
        StashAlertDialog(
            onDismissRequest = { confirmTakeDown = false },
            title = { Text(stringResource(R.string.community_take_down_title)) },
            text = {
                // The Worker counts a post toward the daily two for 24 hours.
                val countsToday = System.currentTimeMillis() - loaded.post.createdAt < 86_400_000L
                Text(stringResource(if (countsToday) R.string.community_take_down_body_today else R.string.community_take_down_body))
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmTakeDown = false
                    viewModel.takeDown {
                        // On the app's snackbar, so it stays up over the screen Back lands on (a toast outside the scaffold).
                        snackbar?.show(takenDown) ?: Toast.makeText(context, takenDown, Toast.LENGTH_SHORT).show()
                        onBack()
                    }
                }) { Text(stringResource(R.string.community_take_down)) }
            },
            dismissButton = { TextButton(onClick = { confirmTakeDown = false }) { Text(stringResource(R.string.community_cancel)) } },
        )
    }
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) { content() }
}

@Composable
private fun PostBody(
    s: UiState.Loaded,
    related: List<CommunityPost>,
    openingArtist: Boolean,
    viewModel: CommunityPostViewModel,
    onBack: () -> Unit,
    onOpenPlaylist: (Long) -> Unit,
    onOpenPost: (String) -> Unit,
    onOpenArtist: (id: String, name: String, avatarUrl: String?) -> Unit,
    onTakeDown: () -> Unit,
) {
    val post = s.post
    val song = post.kind == "song"
    val cover = post.coverUrls().firstOrNull(ShareConfig::isAllowedCover)
    val roles = rememberCoverRoles(cover)
    val listened by viewModel.listened.collectAsStateWithLifecycle()
    // Refreshed each time the screen resumes, so "Posted … ago" never freezes.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LifecycleResumeEffect(Unit) { now = System.currentTimeMillis(); onPauseOrDispose {} }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottomChromePadding(120.dp))) {
        item {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val height = stageHeight(maxWidth, StageTop.BACK)
                // The words start here whatever their length: the page scrolls, so nothing has to fit under them.
                val wordsAt = height * 0.7f
                val wordsAtPx = with(LocalDensity.current) { wordsAt.toPx() }
                CoverStage(cover, { wordsAtPx }, StageTop.BACK, roles.accent, Modifier.fillMaxWidth().height(height))
                Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = wordsAt)) {
                    PostWords(post, now, openingArtist, onArtist = { viewModel.openArtist(onOpenArtist) })
                    Spacer(Modifier.height(16.dp))
                    PostGo(s, roles, listened[post.id], viewModel, onOpenPlaylist)
                    // A 500-song Play or Save a copy can take seconds. Its space is kept, so the songs don't jump when it shows.
                    Box(Modifier.fillMaxWidth().padding(top = 12.dp).height(4.dp)) {
                        if (s.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = roles.accent)
                    }
                    if (!song) {
                        Text(
                            stringResource(R.string.community_as_posted, post.name),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp, bottom = 8.dp),
                        )
                    }
                }
                Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 6.dp, vertical = 4.dp)) {
                    StageButton(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.community_back), onBack)
                    Spacer(Modifier.weight(1f))
                    if (post.mine) {
                        var menu by remember { mutableStateOf(false) }
                        Box {
                            // Off while an action runs: it would drop a take-down confirmed meanwhile.
                            StageButton(Icons.Default.MoreVert, stringResource(R.string.community_more_options), onClick = { menu = true }, enabled = !s.busy)
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.community_take_down_menu)) }, onClick = { menu = false; onTakeDown() })
                            }
                        }
                    }
                }
            }
        }
        if (!song) items(post.tracks) { Box(Modifier.padding(horizontal = 20.dp)) { SongLine(it) } }
        if (song && related.isNotEmpty()) {
            item { ListLabel(stringResource(R.string.community_more_from)) }
            items(related, key = { it.id }) { p ->
                // Voted on, and played, from its own page.
                SentenceRow(
                    lead = { CoverArt(p.coverUrls(), Modifier.size(RowCoverSize), corner = 8.dp) },
                    pieces = words().sentenceOf(p),
                    facts = words().factsOf(FrontItem.Post(p)),
                    live = false,
                    clickLabel = stringResource(R.string.community_open_post),
                    onClick = { onOpenPost(p.id) },
                    maxLines = 2,
                    modifier = Modifier.listRow(),
                )
            }
        }
    }
}

/** "Maya made this 3 days ago", the title, and what it is: a song's artist opens their page. */
@Composable
private fun PostWords(post: CommunityPost, now: Long, openingArtist: Boolean, onArtist: () -> Unit) {
    val song = post.kind == "song"
    val res = words()
    val age = res.ageText(ageOf(post.createdAt, now), long = true)
    Kicker(
        when {
            post.mine -> stringResource(if (song) R.string.community_you_posted_this else R.string.community_you_made_this, age)
            else -> stringResource(if (song) R.string.community_posted_this else R.string.community_made_this, post.name, age)
        },
        live = false,
    )
    WholeWords(AnnotatedString(post.title), SentenceStyle.copy(fontSize = 34.sp, lineHeight = 38.sp).onCover()) { fitted ->
        Text(
            post.title,
            style = fitted,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp).semantics { heading() },
        )
    }
    if (!song) {
        Text(
            res.postHeadline(post),
            style = MaterialTheme.typography.bodyMedium.onCover(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    // The artist opens their artist page (looked up by name; a spinner while it is).
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .heightIn(min = 40.dp)
            .tvFocusRingAround(corner = 8.dp, above = 0.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = !openingArtist, role = Role.Button, onClick = onArtist),
    ) {
        Text(
            res.postHeadline(post),
            style = MaterialTheme.typography.titleMedium.onCover(),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (openingArtist) {
            Spacer(Modifier.width(8.dp))
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
        } else {
            Icon(Icons.Default.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onBackground)
        }
    }
}

/** Play in the cover's colour, Shuffle and Save a copy (a song: Like), and the votes at the end. */
@Composable
private fun PostGo(
    s: UiState.Loaded,
    roles: AccentRoles,
    listened: CommunityListenTracker.Listened?,
    viewModel: CommunityPostViewModel,
    onOpenPlaylist: (Long) -> Unit,
) {
    val post = s.post
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Button(
            onClick = viewModel::play,
            enabled = !s.busy,
            colors = ButtonDefaults.buttonColors(containerColor = roles.accent, contentColor = roles.onAccent),
            contentPadding = PaddingValues(start = 18.dp, end = 24.dp),
            shape = CircleShape,
            modifier = Modifier.height(48.dp),
        ) {
            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.community_play), style = MaterialTheme.typography.titleSmall)
        }
        Spacer(Modifier.width(10.dp))
        if (post.kind == "song") {
            KeepRing(
                kept = s.liked,
                busy = false,
                accent = roles.accent,
                label = stringResource(if (s.liked) R.string.community_liked else R.string.community_like),
                enabled = !s.busy && !s.liked,
                onClick = viewModel::like,
            )
        } else {
            RingButton(Icons.Rounded.Shuffle, stringResource(R.string.community_shuffle), enabled = !s.busy, onClick = viewModel::shuffle)
            Spacer(Modifier.width(8.dp))
            RingButton(Icons.Rounded.LibraryAdd, stringResource(R.string.community_save_copy), enabled = !s.busy, onClick = { viewModel.saveCopy(onOpenPlaylist) })
        }
        Spacer(Modifier.weight(1f))
        PostVotes(post, listened, roles.accent, onVote = viewModel::vote, onWake = viewModel::wake)
    }
}

/** A quiet round button beside Play: a hairline ring and its glyph. */
@Composable
internal fun RingButton(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp)) {
        Box(
            Modifier.size(44.dp).border(1.dp, MaterialTheme.colorScheme.onBackground.copy(alpha = 0.22f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = label, tint = MaterialTheme.colorScheme.onBackground, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun SongLine(t: SharedTrack) {
    Row(
        // Nothing to press here, but a remote moves down a long list only from one stop to the next.
        Modifier.fillMaxWidth().then(if (isTv()) Modifier.tvFocusRingAround(above = 0.dp).focusable() else Modifier).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CoverArt(listOfNotNull(t.artUrl), Modifier.size(46.dp), corner = 6.dp)
        Column(Modifier.weight(1f)) {
            Text(t.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                t.artist,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
