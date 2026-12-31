package com.stash.feature.community

import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import com.stash.core.model.community.CommunityPost
import com.stash.core.model.community.LiveSession
import com.stash.core.model.community.Station
import com.stash.core.model.share.ShareConfig
import com.stash.core.ui.ambient.PaletteCache
import com.stash.core.ui.ambient.rememberCoverRoles
import com.stash.core.ui.ambient.rememberLoopsStill
import com.stash.core.ui.ambient.rememberReducedMotion
import com.stash.core.ui.components.LikeIcons
import com.stash.core.ui.components.MinTouch
import com.stash.core.ui.components.ShimmerPlaceholder
import com.stash.core.ui.components.VotePill
import com.stash.core.ui.components.isTv
import com.stash.core.ui.components.motion.pressScale
import com.stash.core.ui.components.personColor
import com.stash.core.ui.components.rememberPageActive
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.components.tvInnerButtons
import com.stash.core.ui.components.tvSkipped
import com.stash.feature.community.sessions.LiveDot
import com.stash.feature.community.sessions.LiveRed
import kotlinx.coroutines.delay

/*
 * Front row (Community redrawn 2026-12-26, Rawn's pick): what people are playing and posting, one at a time. The cover
 * fills the section and fades into the page, the sentence that says who did what stands on it ("Maya made Late night
 * drive"), and it plays right there. Three more wait under it; one tapped comes to the front. Left alone it moves on by
 * itself, slowly, until someone touches it. Its rules are in FrontRowUi.kt.
 */

/** What can be done from Front row and from the rows under it. */
@Immutable
internal class CommunityActions(
    val openPost: (CommunityPost) -> Unit,
    val play: (CommunityPost) -> Unit,
    val save: (CommunityPost) -> Unit,
    val vote: (CommunityPost, Int) -> Unit,
    /** The quiet votes of a post not heard yet. */
    val wake: (CommunityPost) -> Unit,
    val openStation: (Station) -> Unit,
    val tuneIn: (LiveSession) -> Unit,
    val follow: (Station) -> Unit,
)

/** Wide enough for the cover, the sentence and the next three side by side. */
private val WIDE = 640.dp
private val WIDER = 900.dp

/**
 * A waiting row's height: one for all of them, as the list slides by it. It grows with a large font: by its two lines
 * (15 and 12 sp, a third taller than their letters), since the phone makes each size of text grow by its own measure.
 */
@Composable
private fun nextRowHeight(): Dp = maxOf(62.dp, with(LocalDensity.current) { (15.sp.toDp() + 12.sp.toDp()) * (4f / 3f) } + 22.dp)

private const val SLIDE_MS = 900
private val SlideEasing = CubicBezierEasing(0.3f, 0.75f, 0.2f, 1f)

@Composable
internal fun FrontRow(
    items: List<FrontItem>,
    now: Long,
    state: FrontRowViewModel.UiState,
    listened: Map<String, CommunityListenTracker.Listened>,
    tuningIn: String?,
    actions: CommunityActions,
    /** What [header] is: Home's section header, or a page's own title. */
    top: StageTop,
    modifier: Modifier = Modifier,
    /** With fewer than three waiting, a last row that opens the posting picker. Null: none. */
    onPost: (() -> Unit)? = null,
    header: @Composable () -> Unit,
) {
    if (items.isEmpty()) return
    var frontId by rememberSaveable { mutableStateOf<String?>(null) }
    // Once someone has touched the row it stays where they leave it.
    var touched by rememberSaveable { mutableStateOf(false) }
    // How many rows the waiting list has to slide up by after the last change.
    var jump by remember { mutableIntStateOf(0) }
    val index = items.frontIndex(frontId)
    val item = items[index]
    val opening = remember { item.id }
    var moved by remember { mutableStateOf(false) }
    val toFront = { at: Int ->
        jump = (at - index).mod(items.size)
        frontId = items[at].id
        moved = true
    }
    if (movesOn(items.size, rememberPageActive(), rememberLoopsStill(), touched, rememberTalkBackOn())) {
        val moveOn by rememberUpdatedState({ toFront((index + 1) % items.size) })
        LaunchedEffect(item.id) {
            delay(FRONT_EVERY_MS)
            moveOn()
        }
    }
    val touching = CommunityActions(
        openPost = { touched = true; actions.openPost(it) },
        play = { touched = true; actions.play(it) },
        save = { touched = true; actions.save(it) },
        vote = { post, tapped -> touched = true; actions.vote(post, tapped) },
        wake = { touched = true; actions.wake(it) },
        openStation = { touched = true; actions.openStation(it) },
        tuneIn = { touched = true; actions.tuneIn(it) },
        follow = { touched = true; actions.follow(it) },
    )
    val next = items.nextAfter(index)
    val cover = item.frontCover()?.takeIf(ShareConfig::isAllowedCover)
    val roles = rememberCoverRoles(cover)
    val fallback = if (item is FrontItem.Live) personColor(item.session.station.id) else roles.accent
    val accent by animateColorAsState(roles.accent, tween(SLIDE_MS), label = "frontAccent")
    val onAccent by animateColorAsState(roles.onAccent, tween(SLIDE_MS), label = "frontOnAccent")
    val lightIn = moved || item.id != opening

    val saying = @Composable { FrontWords(item, now, lightIn, onOpen = { touching.open(item) }) }
    val go = @Composable { FrontGo(item, state, listened, tuningIn, accent, onAccent, touching) }
    val waiting = @Composable { waitingModifier: Modifier ->
        FrontNext(
            next = next,
            turn = item.id,
            jump = jump,
            onSlid = { jump = 0 },
            onFront = { row -> touched = true; toFront(items.frontIndex(row.id)) },
            onPost = onPost.takeIf { next.size < FRONT_NEXT },
            modifier = waitingModifier,
        )
    }

    // A TV's highlight in it is a touch too: the row would move on under the button that's about to be pressed.
    val stays = if (isTv()) Modifier.onFocusChanged { if (it.hasFocus) touched = true } else Modifier
    BoxWithConstraints(modifier.fillMaxWidth().then(stays)) {
        val stage = rememberStageText()
        if (maxWidth < WIDE) {
            // A little taller than wide, so a sentence of three lines still leaves the cover its room.
            val artHeight = stageHeight(maxWidth, top)
            NextCovers(next, maxWidth, artHeight)
            CoverStage(cover, { stage.y }, top, fallback, Modifier.fillMaxWidth().height(artHeight))
            Column(Modifier.fillMaxWidth()) {
                Column(
                    stage.block(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = artHeight - 4.dp)
                            // The cover opens it too. TalkBack has the sentence for that, so this says nothing.
                            .pointerInput(item.id) { detectTapGestures { touching.open(item) } },
                    ),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    header()
                    Column(stage.text(Modifier.fillMaxWidth().padding(horizontal = 20.dp))) {
                        saying()
                        Spacer(Modifier.height(14.dp))
                        go()
                    }
                }
                Spacer(Modifier.height(14.dp))
                waiting(Modifier.padding(horizontal = 8.dp))
            }
        } else {
            val coverSize = 248.dp
            NextCovers(next, coverSize, coverSize)
            CoverStage(cover, { stage.y }, top, fallback, Modifier.fillMaxWidth().matchParentSize(), soft = true)
            Column(Modifier.fillMaxWidth()) {
                header()
                Row(
                    Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                ) {
                    AnimatedContent(
                        targetState = cover,
                        transitionSpec = { (fadeIn(tween(COVER_DISSOLVE_MS)) togetherWith fadeOut(tween(1, delayMillis = COVER_DISSOLVE_MS))) using null },
                        label = "frontCover",
                    ) { url ->
                        CoverArt(listOfNotNull(url), Modifier.size(coverSize).tvSkipped().clickable(onClick = { touching.open(item) }).clearAndSetSemantics { }, corner = 12.dp)
                    }
                    Column(Modifier.weight(1f)) {
                        saying()
                        Spacer(Modifier.height(18.dp))
                        go()
                    }
                    if (this@BoxWithConstraints.maxWidth >= WIDER) waiting(Modifier.width(320.dp))
                }
                if (this@BoxWithConstraints.maxWidth < WIDER) waiting(Modifier.padding(horizontal = 12.dp))
            }
        }
    }
}

/** What a tap on the sentence or the cover opens: a post's page, or a station's. */
private fun CommunityActions.open(item: FrontItem) = when (item) {
    is FrontItem.Post -> openPost(item.post)
    is FrontItem.Live -> openStation(item.session.station)
}

/** Loads the waiting ones' covers and colours ahead, so the next one comes up whole and in its own colour. */
@Composable
private fun NextCovers(next: List<FrontItem>, width: Dp, height: Dp) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val covers = next.mapNotNull { it.frontCover()?.takeIf(ShareConfig::isAllowedCover) }
    LaunchedEffect(covers, width) {
        val (w, h) = with(density) { width.roundToPx() to height.roundToPx() }
        for ((i, url) in covers.withIndex()) {
            // The very next at full size, the others when they get there. Their colours are small reads.
            if (i == 0) SingletonImageLoader.get(context).enqueue(ImageRequest.Builder(context).data(url).size(w, h).build())
            PaletteCache.load(context, url)
        }
    }
}

// ── The one in front ─────────────────────────────────────────────────────────

/** When it was (or that it's live), the sentence, and what it is. The old words go quickly, the new light up one by one. */
@Composable
private fun FrontWords(item: FrontItem, now: Long, lightIn: Boolean, onOpen: () -> Unit) {
    val still = rememberReducedMotion()
    AnimatedContent(
        targetState = item,
        contentKey = { it.id },
        contentAlignment = Alignment.BottomStart,
        transitionSpec = {
            if (still) (fadeIn(tween(0)) togetherWith fadeOut(tween(0))) using null
            else (fadeIn(tween(420, delayMillis = 200)) togetherWith fadeOut(tween(260))) using null
        },
        modifier = Modifier.fillMaxWidth(),
        label = "frontWords",
    ) { shown ->
        val res = words()
        Column(Modifier.fillMaxWidth()) {
            Kicker(
                when (shown) {
                    is FrontItem.Live -> stringResource(R.string.sessions_live_now)
                    is FrontItem.Post -> res.ageText(ageOf(shown.post.createdAt, now), long = true)
                },
                live = shown is FrontItem.Live,
            )
            LitSentence(
                pieces = res.sentenceOf(shown),
                lightIn = lightIn,
                modifier = Modifier
                    .padding(top = 4.dp, bottom = 4.dp)
                    .tvFocusRingAround(above = 0.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Button,
                        onClickLabel = stringResource(if (shown is FrontItem.Live) R.string.sessions_open_station else R.string.community_open_post),
                        onClick = onOpen,
                    ),
            )
            Text(
                res.factsOf(shown),
                style = MaterialTheme.typography.bodyMedium.onCover(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The small line over a sentence: "3 days ago", or the red dot and "Live now". */
@Composable
internal fun Kicker(text: String, live: Boolean, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (live) {
            LiveDot(8.dp)
            Spacer(Modifier.width(7.dp))
        }
        Text(
            text,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold).onCover(),
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Play (or Tune in) in the cover's own colour, keep it, and the votes. */
@Composable
private fun FrontGo(
    item: FrontItem,
    state: FrontRowViewModel.UiState,
    listened: Map<String, CommunityListenTracker.Listened>,
    tuningIn: String?,
    accent: Color,
    onAccent: Color,
    actions: CommunityActions,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        when (item) {
            is FrontItem.Post -> {
                val post = item.post
                val playing = state.current == post.id && state.playing
                RoundGo(
                    icon = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    label = stringResource(if (playing) R.string.community_pause else R.string.community_play),
                    busy = state.starting == post.id,
                    accent = accent,
                    onAccent = onAccent,
                    onClick = { actions.play(post) },
                )
                Spacer(Modifier.width(8.dp))
                val saved = post.id in state.saved
                KeepRing(
                    kept = saved,
                    busy = post.id in state.saving,
                    accent = accent,
                    label = stringResource(
                        when {
                            post.kind == "song" -> if (saved) R.string.community_liked else R.string.community_like
                            saved -> R.string.community_saved
                            else -> R.string.community_save_copy
                        },
                    ),
                    onClick = { actions.save(post) },
                )
                Spacer(Modifier.weight(1f))
                PostVotes(post, listened[post.id], accent, onVote = { actions.vote(post, it) }, onWake = { actions.wake(post) })
            }
            is FrontItem.Live -> {
                val session = item.session
                RoundGo(
                    icon = Icons.Rounded.Sensors,
                    label = stringResource(R.string.sessions_tune_in),
                    busy = tuningIn == session.station.id,
                    accent = accent,
                    onAccent = onAccent,
                    onClick = { actions.tuneIn(session) },
                )
                Spacer(Modifier.width(8.dp))
                KeepRing(
                    kept = session.station.following,
                    busy = false,
                    accent = accent,
                    label = stringResource(if (session.station.following) R.string.sessions_following else R.string.station_follow),
                    onClick = { actions.follow(session.station) },
                )
            }
        }
    }
}

/** The round button that starts it: 52 dp in the cover's colour. Progress takes the glyph's place while it's opening. */
@Composable
internal fun RoundGo(icon: ImageVector, label: String, busy: Boolean, accent: Color, onAccent: Color, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(52.dp)
            .pressScale(interaction, ringOnIt = CircleShape)
            .clip(CircleShape)
            .background(accent)
            .clickable(interactionSource = interaction, indication = ripple(), enabled = !busy, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(22.dp), color = onAccent, strokeWidth = 2.5.dp)
        } else {
            Crossfade(icon, animationSpec = tween(240), label = "roundGo") { glyph ->
                Icon(glyph, contentDescription = null, tint = onAccent, modifier = Modifier.size(28.dp))
            }
        }
    }
}

/** The app's own plus in a ring, and its check once it's kept. */
@Composable
internal fun KeepRing(kept: Boolean, busy: Boolean, accent: Color, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(MinTouch)
            .pressScale(interaction, ringOnIt = CircleShape)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled && !busy, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(24.dp), color = MaterialTheme.colorScheme.onBackground, strokeWidth = 2.dp)
        } else {
            Icon(
                if (kept) LikeIcons.Added else LikeIcons.Add,
                contentDescription = null,
                tint = if (kept) accent else MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.size(34.dp),
            )
        }
    }
}

// ── Votes ────────────────────────────────────────────────────────────────────

/**
 * A post's votes: only their number until you've heard 30 s of it, with a line under it filling as you listen; then the
 * arrows, where the number was. Your own post keeps the number.
 */
@Composable
internal fun PostVotes(
    post: CommunityPost,
    listened: CommunityListenTracker.Listened?,
    accent: Color,
    onVote: (Int) -> Unit,
    onWake: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    // A vote from before the listening rule stays yours to take back.
    val awake = !post.mine && (post.heard || post.myVote != 0)
    Crossfade(awake, modifier, animationSpec = tween(500), label = "postVotes") { arrows ->
        if (arrows) VotePill(post.votePill(), onVote, compact = compact) else QuietVotes(post, listened, accent, onWake)
    }
}

@Composable
private fun QuietVotes(post: CommunityPost, listened: CommunityListenTracker.Listened?, accent: Color, onWake: () -> Unit) {
    val score = post.up - post.down
    val filled = remember(post.id) { Animatable(0f) }
    LaunchedEffect(post.id, listened) {
        val whole = CommunityListenTracker.HEARD_AFTER_MS.toFloat()
        val since = listened?.since
        val played = (listened?.bankedMs ?: 0L) + (since?.let { SystemClock.elapsedRealtime() - it } ?: 0L).coerceAtLeast(0L)
        filled.snapTo((played / whole).coerceIn(0f, 1f))
        if (since != null) filled.animateTo(1f, tween((whole - played).toInt().coerceAtLeast(1), easing = LinearEasing))
    }
    val track = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.18f)
    val hint = stringResource(com.stash.core.ui.R.string.vote_listen_first)
    Box(
        Modifier
            .heightIn(min = MinTouch)
            .then(
                if (post.mine) Modifier
                else Modifier.tvFocusRing(CircleShape).clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Button,
                    onClickLabel = hint,
                    onClick = onWake,
                ),
            )
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            pluralStringResource(com.stash.core.ui.R.plurals.votes, score, score),
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.drawBehind {
                val at = filled.value
                if (at <= 0f || post.mine) return@drawBehind
                val line = Size(size.width, 2.dp.toPx())
                val from = Offset(0f, size.height + 3.dp.toPx())
                val round = CornerRadius(line.height / 2)
                drawRoundRect(track, from, line, round)
                drawRoundRect(accent, from, line.copy(width = line.width * at), round)
            },
        )
    }
}

// ── The ones waiting ─────────────────────────────────────────────────────────

/** The next three. After a change the list slides up by as many rows as went to the front ([jump]), new ones following. */
@Composable
private fun FrontNext(
    next: List<FrontItem>,
    turn: String,
    jump: Int,
    onSlid: () -> Unit,
    onFront: (FrontItem) -> Unit,
    onPost: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val still = rememberReducedMotion()
    // Starts where the rows were, in the same frame they change, so nothing jumps before it slides.
    val slide = remember(turn) { Animatable(if (still) 0f else jump.toFloat()) }
    LaunchedEffect(slide) {
        slide.animateTo(0f, tween(SLIDE_MS, easing = SlideEasing))
        onSlid()
    }
    val rowHeight = nextRowHeight()
    Column(modifier.fillMaxWidth()) {
        // The new ones come up from under the edge, never across "Post something" below them.
        Box(Modifier.clipToBounds()) {
            Column(Modifier.graphicsLayer { translationY = slide.value * rowHeight.toPx() }) {
                for (item in next) NextRow(item, Modifier.height(rowHeight), onClick = { onFront(item) })
            }
        }
        if (onPost != null) PostSomethingRow(onPost, Modifier.height(rowHeight))
    }
}

@Composable
private fun NextRow(item: FrontItem, modifier: Modifier, onClick: () -> Unit) {
    val res = words()
    SentenceRow(
        lead = { CoverArt(listOfNotNull(item.frontCover()), Modifier.size(46.dp), corner = 8.dp) },
        pieces = res.sentenceOf(item),
        facts = res.factsOf(item),
        live = item is FrontItem.Live,
        clickLabel = stringResource(R.string.community_bring_to_front),
        onClick = onClick,
        modifier = modifier,
    )
}

/** "Post something": what a short row ends with. */
@Composable
internal fun PostSomethingRow(onPost: () -> Unit, modifier: Modifier = Modifier) {
    SentenceRow(
        lead = {
            Box(
                Modifier.size(46.dp).background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.08f), MaterialTheme.shapes.small),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, tint = MaterialTheme.colorScheme.onBackground)
            }
        },
        pieces = listOf(Piece(stringResource(R.string.community_post_something), strong = true)),
        facts = stringResource(R.string.community_post_something_body),
        live = false,
        clickLabel = null,
        onClick = onPost,
        modifier = modifier,
    )
}

/** A row that reads as a sentence: its cover, who did what (names bright), and what it is under it. */
@Composable
internal fun SentenceRow(
    lead: (@Composable () -> Unit)?,
    pieces: List<Piece>,
    facts: String,
    live: Boolean,
    clickLabel: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    maxLines: Int = 1,
    /** A last line in the error colour ("Hidden by votes"). */
    warning: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val ink = MaterialTheme.colorScheme.onBackground
    val large = LocalDensity.current.fontScale >= LARGE_TEXT
    Row(
        modifier
            .fillMaxWidth()
            .tvInnerButtons()
            .tvFocusRing()
            .clip(MaterialTheme.shapes.medium)
            .clickable(
                interactionSource = interaction,
                indication = ripple(),
                enabled = enabled,
                role = Role.Button,
                onClickLabel = clickLabel,
                onClick = onClick,
            )
            // The room over and under keeps two rows apart when large text fills them.
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        lead?.invoke()
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (live) {
                    Box(Modifier.size(7.dp).background(LiveRed, CircleShape))
                    Spacer(Modifier.width(7.dp))
                }
                val text = pieces.inked(ink, quiet = MaterialTheme.colorScheme.onSurfaceVariant, nameWeight = FontWeight.SemiBold)
                val style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = 0.sp)
                if (maxLines > 1) {
                    WholeWords(text, style) { fitted -> Text(text, style = fitted, maxLines = maxLines, overflow = TextOverflow.Ellipsis) }
                } else {
                    Text(text, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Text(
                facts,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
            )
            if (warning != null) Text(warning, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            if (trailing != null && large) Row(verticalAlignment = Alignment.CenterVertically, content = trailing)
        }
        if (trailing != null && !large) trailing()
    }
}

// ── Its headers, and while it loads ──────────────────────────────────────────

/** Home's section header over the cover: Community, then Post and See all. */
@Composable
internal fun FrontHomeHeader(onPost: () -> Unit, onSeeAll: () -> Unit) {
    TitleBar(
        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, top = 8.dp),
        title = {
            Text(
                stringResource(R.string.community_title),
                style = MaterialTheme.typography.titleMedium.onCover(),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(end = 6.dp).semantics { heading() },
            )
        },
        buttons = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                for ((label, onClick) in listOf(R.string.community_post to onPost, R.string.community_see_all to onSeeAll)) {
                    Box(
                        Modifier.heightIn(min = MinTouch).clip(CircleShape).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            stringResource(label),
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold).onCover(),
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                }
            }
        },
    )
}

/** Front row while the first list loads: as tall as the real one, so nothing under it moves when it comes. */
@Composable
internal fun FrontSkeleton(top: StageTop, modifier: Modifier = Modifier, header: @Composable () -> Unit) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val height = if (maxWidth < WIDE) stageHeight(maxWidth, top) - 4.dp else 300.dp
        Column(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().heightIn(min = height), verticalArrangement = Arrangement.SpaceBetween) {
                header()
                Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val line = MaterialTheme.shapes.extraSmall
                    ShimmerPlaceholder(Modifier.width(84.dp).height(12.dp), shape = line)
                    ShimmerPlaceholder(Modifier.fillMaxWidth(0.82f).height(26.dp), shape = line)
                    ShimmerPlaceholder(Modifier.fillMaxWidth(0.56f).height(26.dp), shape = line)
                    ShimmerPlaceholder(Modifier.width(132.dp).height(12.dp), shape = line)
                    ShimmerPlaceholder(Modifier.padding(top = 4.dp).size(52.dp), shape = CircleShape)
                }
            }
            Spacer(Modifier.height(14.dp))
            val rowHeight = nextRowHeight()
            repeat(FRONT_NEXT) {
                Row(
                    Modifier.fillMaxWidth().height(rowHeight).padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(13.dp),
                ) {
                    ShimmerPlaceholder(Modifier.size(46.dp), shape = MaterialTheme.shapes.small)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ShimmerPlaceholder(Modifier.width(190.dp).height(13.dp), shape = MaterialTheme.shapes.extraSmall)
                        ShimmerPlaceholder(Modifier.width(110.dp).height(10.dp), shape = MaterialTheme.shapes.extraSmall)
                    }
                }
            }
        }
    }
}
