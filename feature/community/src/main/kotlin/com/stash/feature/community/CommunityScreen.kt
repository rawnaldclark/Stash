package com.stash.feature.community

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.onConsumedWindowInsetsChanged
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.model.community.CommunityPost
import com.stash.core.model.listen.SessionRecap
import com.stash.core.ui.ambient.LocalAlbumChrome
import com.stash.core.ui.ambient.rememberReducedMotion
import com.stash.core.ui.components.CrispChipRow
import com.stash.core.ui.components.MinTouch
import com.stash.core.ui.components.bottomChromePadding
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingOf
import com.stash.feature.community.sessions.FirstTuneIn
import com.stash.feature.community.sessions.ListLabel
import com.stash.feature.community.sessions.LiveDot
import com.stash.feature.community.sessions.LiveListActions
import com.stash.feature.community.sessions.RecentRecapsViewModel
import com.stash.feature.community.sessions.SessionsViewModel
import com.stash.feature.community.sessions.UpcomingViewModel
import com.stash.feature.community.sessions.listRow
import com.stash.feature.community.sessions.liveList
import kotlinx.coroutines.launch

/** Where the lists' chips are in the page's list: under Front row. */
private const val CHIPS_AT = 1

/**
 * The Community page (redrawn 2026-12-26, one page for See all and All sessions): Front row to the top edge, then the
 * lists behind their chips: Everything (this week's top as sentences, then everything older), New, Live (who's on the
 * air, your station, the ones you follow, recaps), Playlists, Songs and Yours. The chips stay at the top once they're
 * scrolled up to, with Back. Pull to refresh; skeletons while the first list loads; a card with Retry, or one that asks
 * you to post, instead of an empty page.
 *
 * It opens on Yours with [mine] and on Live with [live].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CommunityScreen(
    mine: Boolean,
    onBack: () -> Unit,
    onOpenPost: (String) -> Unit,
    onPost: () -> Unit,
    live: Boolean = false,
    onOpenPlayer: () -> Unit = {},
    onGoLive: () -> Unit = {},
    onYourStation: () -> Unit = {},
    onOpenStation: (String) -> Unit = {},
    /** Opens a kept recap again. */
    onOpenRecap: (SessionRecap) -> Unit = {},
    viewModel: CommunityViewModel = hiltViewModel(),
    /** Your own posts, a list of their own: Front row above them keeps everyone's. */
    mineModel: CommunityViewModel = hiltViewModel(key = "mine"),
    sessions: SessionsViewModel = hiltViewModel(),
    front: FrontRowViewModel = hiltViewModel(),
    recent: RecentRecapsViewModel = hiltViewModel(),
    upcomingModel: UpcomingViewModel = hiltViewModel(),
) {
    var segment by rememberSaveable { mutableStateOf(if (mine) Segment.MINE else if (live) Segment.LIVE else Segment.TOP) }
    LaunchedEffect(Unit) { viewModel.show(CommunityViewModel.Tab.ALL) }
    LaunchedEffect(segment) { if (segment == Segment.MINE) mineModel.show(CommunityViewModel.Tab.MINE) }
    val everyone by viewModel.state.collectAsStateWithLifecycle()
    val yours by mineModel.state.collectAsStateWithLifecycle()
    val sessionsState by sessions.state.collectAsStateWithLifecycle()
    val room by sessions.room.collectAsStateWithLifecycle()
    val frontState by front.state.collectAsStateWithLifecycle()
    val listened by front.listened.collectAsStateWithLifecycle()
    val upcoming by upcomingModel.upcoming.collectAsStateWithLifecycle()
    val recaps by recent.recaps.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // Back from the background or the player, the ages catch up and who's on the air is asked again.
    LifecycleResumeEffect(Unit) {
        now = System.currentTimeMillis()
        sessions.onShown(all = true)
        upcomingModel.load()
        onPauseOrDispose {}
    }
    for (model in listOf(viewModel to everyone, mineModel to yours)) {
        CommunitySnackbar(model.second.message, model.first::messageShown)
        CommunitySnackbar(voteNoteText(model.second.voteNote), model.first::voteNoteShown)
    }
    CommunitySnackbar(sessionsState.message, sessions::messageShown)
    CommunitySnackbar(sessionsNoteText(sessionsState.note), sessions::noteShown)
    CommunitySnackbar(frontState.note?.let { stringResource(it.text) }, front::noteShown)
    FirstTuneIn(sessionsState.naming, onTuneIn = sessions::confirmName, onDismiss = sessions::cancelName)

    val onAir = (room as? ListenTogetherState.InRoom)?.let { it.session != null && it.isHost } == true
    val goLive = if (onAir) onOpenPlayer else onGoLive
    val chart = listUi(everyone, Segment.TOP, now)
    val items = frontRow(
        (chart as? ListUi.Ready)?.chartPosts().orEmpty(),
        sessionsState.live.takeIf { sessionsState.on }.orEmpty(),
        PAGE_FRONT_POSTS,
        PAGE_FRONT_LIVE,
    )
    val actions = communityActions(viewModel, front, sessions, onOpenPost, onOpenStation, onOpenPlayer)
    val yourActions = communityActions(mineModel, front, sessions, onOpenPost, onOpenStation, onOpenPlayer)
    // Sessions off on the server: no Live list, but for a page opened on it, which then says so.
    val segments = Segment.entries.filter { it != Segment.LIVE || !sessionsState.off || segment == Segment.LIVE }
    val labels = segments.map { stringResource(it.label) }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // The status bar's room, less what's around the page has taken of it already: in the app's frame (StashScaffold) the
    // page starts below the clock and nothing is left, and that's all statusBarsPadding pads too. Read only while the page
    // is laid out and drawn, since it can change then.
    val bars = WindowInsets.statusBars
    var taken by remember { mutableStateOf(WindowInsets(0, 0, 0, 0)) }
    val density = LocalDensity.current
    val statusBar = { bars.exclude(taken).getTop(density) }
    // Front row has gone: the chips are at the top, and stay there, with Back.
    val pinned by remember { derivedStateOf { listState.firstVisibleItemIndex >= CHIPS_AT } }
    val pick = { label: String ->
        val picked = segments[labels.indexOf(label)]
        if (picked != segment) {
            segment = picked
            // A new list starts at its top (Back from a post keeps the place: this runs on a tap only).
            if (pinned) scope.launch { listState.scrollToItem(CHIPS_AT) }
        }
    }

    val refreshing = when (segment) {
        Segment.MINE -> yours.refreshing
        Segment.LIVE -> sessionsState.refreshing
        else -> everyone.refreshing
    }
    val refresh = {
        when (segment) {
            Segment.MINE -> mineModel.refresh()
            Segment.LIVE -> { upcomingModel.load(); sessions.refresh() }
            else -> { sessions.onShown(all = true); viewModel.refresh() }
        }
    }
    val header = @Composable {
        PageHeader(
            onBack = onBack,
            onPost = onPost,
            onGoLive = goLive.takeIf { !sessionsState.off },
            onAir = onAir,
        )
    }
    Box(Modifier.fillMaxSize().onConsumedWindowInsetsChanged { taken = it }) {
        PullToRefreshBox(isRefreshing = refreshing, onRefresh = refresh, modifier = Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = bottomChromePadding(120.dp))) {
                item(key = "front") {
                    // The chips' row starts higher by the status bar it keeps clear once it's at the top, so it lies over
                    // the end of this one (it's clear there).
                    Box(Modifier.shorterBy(statusBar).padding(bottom = 12.dp)) {
                        when {
                            items.isNotEmpty() -> FrontRow(
                                items = items,
                                now = now,
                                state = frontState,
                                listened = listened,
                                tuningIn = sessionsState.tuningIn,
                                actions = actions,
                                top = StageTop.TITLE,
                                onPost = onPost,
                                header = header,
                            )
                            chart == ListUi.Loading -> FrontSkeleton(StageTop.TITLE, header = header)
                            else -> header()
                        }
                    }
                }
                stickyHeader(key = "chips") {
                    ChipsBar(
                        pinned = pinned,
                        above = { listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == CHIPS_AT }?.offset ?: 0 },
                        statusBar = statusBar,
                        labels = labels,
                        selected = stringResource(segment.label),
                        onPick = pick,
                        onBack = onBack,
                    )
                }
                when (segment) {
                    Segment.LIVE -> liveList(
                        state = sessionsState,
                        upcoming = upcoming,
                        recaps = recaps,
                        now = now,
                        onAir = onAir,
                        actions = LiveListActions(
                            onTuneIn = { sessions.tuneIn(it, onOpenPlayer) },
                            onStation = { onOpenStation(it.id) },
                            onYourStation = onYourStation,
                            onGoLive = goLive,
                            onRecap = onOpenRecap,
                            onRetry = sessions::retry,
                        ),
                    )
                    else -> postList(
                        segment = segment,
                        ui = listUi(if (segment == Segment.MINE) yours else everyone, segment, now),
                        inFront = items,
                        now = now,
                        front = frontState,
                        listened = listened,
                        actions = if (segment == Segment.MINE) yourActions else actions,
                        startingChart = everyone.startingChart,
                        onPlayChart = viewModel::playChart,
                        onPost = onPost,
                        onRetry = { (if (segment == Segment.MINE) mineModel else viewModel).show(segment.tab) },
                    )
                }
            }
        }
    }
}

/** As tall as it is less [px], drawn whole: the next item lies over its end. */
private fun Modifier.shorterBy(px: () -> Int): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, (placeable.height - px()).coerceAtLeast(0)) { placeable.place(0, 0) }
}

/** The chips' row makes room for Back in this long. */
private const val BAR_MS = 260

/**
 * The lists' chips. There is one row of them, in the page's list: it stays at the top once Front row has scrolled away
 * ([pinned]), under the status bar, and slides over to make room for Back. [above] is how far it still is from the top: over
 * the last [statusBar] of it a ground comes up behind the clock, and once it's there behind the chips too, so nothing shows
 * through either. Until then the end of Front row stands between the clock and the chips, and nothing is drawn over that.
 */
@Composable
private fun ChipsBar(pinned: Boolean, above: () -> Int, statusBar: () -> Int, labels: List<String>, selected: String, onPick: (String) -> Unit, onBack: () -> Unit) {
    val still = rememberReducedMotion()
    val room by animateFloatAsState(if (pinned) 1f else 0f, tween(if (still) 0 else BAR_MS), label = "chipsBack")
    val ground = MaterialTheme.colorScheme.background
    Row(
        Modifier
            .fillMaxWidth()
            .drawBehind {
                val at = above()
                val bar = statusBar()
                if (at <= 0) {
                    drawRect(ground)
                } else if (at < bar) {
                    // From this row's own top, the clock's place is higher up by as much as the row still is from it.
                    drawRect(ground, topLeft = Offset(0f, -at.toFloat()), size = Size(size.width, bar.toFloat()), alpha = 1f - at / bar.toFloat())
                }
            }
            // At the top, a tap beside a chip stops here: it isn't for the row hidden behind.
            .then(if (pinned) Modifier.pointerInput(Unit) {} else Modifier)
            .statusBarsPadding()
            .padding(vertical = 4.dp)
            // As tall without Back as with it, so the list below doesn't move when Back comes in.
            .heightIn(min = MinTouch),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (room > 0f) {
            Box(Modifier.width(MinTouch * room).graphicsLayer { alpha = room }) {
                IconButton(onClick = onBack, modifier = Modifier.requiredSize(MinTouch)) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.community_back),
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
            }
        }
        CrispChipRow(
            labels,
            selected,
            onPick,
            Modifier.weight(1f),
            contentPadding = PaddingValues(start = 20.dp * (1f - room), end = 20.dp),
            scale = 1.18f,
        )
    }
}

/**
 * The posts of [segment]. Everything leaves out the ones [inFront] of you already, right above it. Play all and Shuffle
 * play the whole chart, those included.
 */
private fun LazyListScope.postList(
    segment: Segment,
    ui: ListUi,
    inFront: List<FrontItem>,
    now: Long,
    front: FrontRowViewModel.UiState,
    listened: Map<String, CommunityListenTracker.Listened>,
    actions: CommunityActions,
    startingChart: Boolean,
    onPlayChart: (shuffle: Boolean, posts: List<CommunityPost>) -> Unit,
    onPost: () -> Unit,
    onRetry: () -> Unit,
) {
    val gutter = Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp)
    when (ui) {
        ListUi.Loading -> items(SKELETON_ROWS) { RowSkeleton() }
        ListUi.Failed -> item(key = "error") { ErrorCard(onRetry = onRetry, modifier = gutter) }
        ListUi.Empty -> item(key = "empty") { EmptyCard(segment, onPost = onPost, modifier = gutter) }
        is ListUi.Ready -> {
            val above = if (segment == Segment.TOP) inFront.mapNotNullTo(HashSet<String>()) { (it as? FrontItem.Post)?.post?.id } else emptySet<String>()
            val rows = ui.chartPosts().filter { it.id !in above }
            if (rows.isNotEmpty() && ui.hero != null) {
                item(key = "chart_label") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ListLabel(stringResource(if (ui.thisWeek) R.string.community_this_week else R.string.community_top_posts), Modifier.weight(1f))
                        if (showsChartPlay(segment, ui)) ChartPlay(starting = startingChart, onPlay = { onPlayChart(it, ui.chartPosts()) })
                    }
                }
            }
            items(rows, key = { it.id }) { PostSentenceRow(it, now, front, listened[it.id], actions, ownList = segment == Segment.MINE) }
            // The posts older than the week.
            if (ui.earlier.isNotEmpty()) {
                item(key = "earlier_label") { ListLabel(stringResource(R.string.community_earlier)) }
                items(ui.earlier, key = { it.id }) { PostSentenceRow(it, now, front, listened[it.id], actions) }
            }
        }
    }
}

/**
 * One post as a sentence: its cover, which plays it right there, "Maya made Late night drive", what it is and when it
 * went up, and its votes. On Yours ([ownList]) also how long it has left, and whether votes have hidden it.
 */
@Composable
internal fun PostSentenceRow(
    post: CommunityPost,
    now: Long,
    front: FrontRowViewModel.UiState,
    listened: CommunityListenTracker.Listened?,
    actions: CommunityActions,
    ownList: Boolean = false,
    /** False leaves the votes to the post's own page. */
    showVotes: Boolean = true,
) {
    val res = words()
    SentenceRow(
        lead = { PlayCover(post, front, onPlay = { actions.play(post) }) },
        pieces = res.sentenceOf(post),
        facts = listOf(res.factsOf(FrontItem.Post(post)), res.whenLine(post, now, ownList)).filter { it.isNotBlank() }.joinToString(SEP),
        live = false,
        clickLabel = stringResource(R.string.community_open_post),
        onClick = { actions.openPost(post) },
        maxLines = 2,
        warning = if (post.hidden) stringResource(R.string.community_hidden) else null,
        modifier = Modifier.listRow(),
        trailing = {
            if (showVotes) {
                PostVotes(post, listened, LocalAlbumChrome.current.accent, onVote = { actions.vote(post, it) }, onWake = { actions.wake(post) }, compact = true)
            }
        },
    )
}

/** A row's cover with a small play on it: the post plays where it is. Its own button, inside the row that opens the post. */
@Composable
private fun PlayCover(post: CommunityPost, front: FrontRowViewModel.UiState, onPlay: () -> Unit) {
    val playing = front.current == post.id && front.playing
    val label = stringResource(if (playing) R.string.community_pause else R.string.community_play)
    Box(
        Modifier
            .size(RowCoverSize)
            .tvFocusRing(MaterialTheme.shapes.small)
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = onPlay)
            .semantics { contentDescription = label },
    ) {
        CoverArt(post.coverUrls(), Modifier.fillMaxSize(), corner = 8.dp)
        Box(
            Modifier.align(Alignment.BottomEnd).padding(4.dp).size(22.dp).background(Color.Black.copy(alpha = 0.6f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (front.starting == post.id) {
                CircularProgressIndicator(Modifier.size(12.dp), color = Color.White, strokeWidth = 1.5.dp)
            } else {
                Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
            }
        }
    }
}

/** Play all and Shuffle, beside "This week": a taste of the chart (see [CommunityChartPlayer]). */
@Composable
private fun ChartPlay(starting: Boolean, onPlay: (shuffle: Boolean) -> Unit) {
    val ink = MaterialTheme.colorScheme.onBackground
    Row(Modifier.padding(end = 10.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (starting) {
            Box(Modifier.size(MinTouch), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(20.dp), color = ink, strokeWidth = 2.dp) }
        } else {
            IconButton(onClick = { onPlay(false) }) { Icon(Icons.Rounded.PlayArrow, contentDescription = stringResource(R.string.community_play_all), tint = ink) }
        }
        IconButton(onClick = { onPlay(true) }, enabled = !starting) {
            Icon(Icons.Rounded.Shuffle, contentDescription = stringResource(R.string.community_shuffle), tint = ink, modifier = Modifier.size(20.dp))
        }
    }
}

/** The page's own top, over the cover: Back, Community, Post and Go live ("On the air" while this phone is). */
@Composable
internal fun PageHeader(onBack: () -> Unit, onPost: () -> Unit, onGoLive: (() -> Unit)?, onAir: Boolean) {
    TitleBar(
        modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(start = 4.dp, end = 14.dp),
        back = { StageButton(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.community_back), onBack) },
        title = {
            Text(
                stringResource(R.string.community_title),
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 21.sp).onCover(),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 4.dp, end = 6.dp).semantics { heading() },
            )
        },
        buttons = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StagePill(stringResource(R.string.community_post), onPost)
                if (onGoLive != null) {
                    Spacer(Modifier.width(8.dp))
                    StagePill(stringResource(if (onAir) R.string.sessions_on_air else R.string.sessions_go_live), onGoLive, live = true, pulsing = onAir)
                }
            }
        },
    )
}

/** A small pill over a cover, in the page's own colour so its words read on any cover. Its tap area is 48 dp high. */
@Composable
internal fun StagePill(text: String, onClick: () -> Unit, live: Boolean = false, pulsing: Boolean = false) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier.heightIn(min = MinTouch).clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .tvFocusRingOf(interaction, CircleShape)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.background.copy(alpha = 0.6f))
                .border(1.dp, MaterialTheme.colorScheme.onBackground.copy(alpha = 0.16f), CircleShape)
                .indication(interaction, ripple())
                .padding(horizontal = 13.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (live) {
                LiveDot(7.dp, pulsing = pulsing)
                Spacer(Modifier.width(7.dp))
            }
            Text(
                text,
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
            )
        }
    }
}

/** Skeleton rows while a list loads. */
private const val SKELETON_ROWS = 5
