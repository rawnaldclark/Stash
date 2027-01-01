package com.stash.feature.library.madeforyou

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.core.ui.ambient.rememberReducedMotion
import com.stash.feature.library.R
import com.stash.feature.library.record.Cta
import com.stash.feature.library.record.Kick
import com.stash.feature.library.record.LARGE_TEXT
import com.stash.feature.library.record.Paper
import com.stash.feature.library.record.Soft
import com.stash.feature.library.record.SongLine
import com.stash.feature.library.record.paper
import com.stash.feature.library.record.question
import com.stash.feature.library.record.small
import com.stash.feature.library.record.textScale
import com.stash.core.ui.components.tvFocusRing
// ── Making it ───────────────────────────────────────────────────────────────────────────────────

/** The playlist under the story, and shorter once the button is there too. */
private val PLAYLIST_HEIGHT = 196.dp
private val PLAYLIST_HEIGHT_READY = 126.dp

/** The story's soft edges: under the header, and above the playlist (where the Latest pill sits). */
private val STORY_FADE_TOP = 20.dp
private val STORY_FADE_BOTTOM = 40.dp

/** Fades this content to transparent over [top] and [bottom] at its edges (the backdrop shows through). */
internal fun Modifier.fadeEdges(top: Dp, bottom: Dp): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val t = top.toPx()
        val b = bottom.toPx()
        drawRect(Brush.verticalGradient(0f to Color.Transparent, 1f to Color.Black, startY = 0f, endY = t), size = Size(size.width, t), blendMode = BlendMode.DstIn)
        drawRect(
            Brush.verticalGradient(0f to Color.Black, 1f to Color.Transparent, startY = size.height - b, endY = size.height),
            topLeft = Offset(0f, size.height - b), size = Size(size.width, b), blendMode = BlendMode.DstIn,
        )
    }

/**
 * How far the end of the story is below the bottom of the list, in px: 0 when the last line is fully in view. A
 * line that is not laid out yet counts as a few hundred px each, which the next frame corrects.
 */
private fun LazyListState.distanceBelow(): Float {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull() ?: return 0f
    val unseen = info.totalItemsCount - 1 - last.index
    val edge = (last.offset + last.size - (info.viewportEndOffset - info.afterContentPadding)).toFloat()
    return (edge + unseen * 400f).coerceAtLeast(0f)
}

/** What the story shows, for the record above it: it is cut as the songs land in the list, and stands back once there is something to read. */
@Stable
internal class MakingStage {
    var docked by mutableStateOf(false)
    var slots by mutableIntStateOf(0)
    var full by mutableStateOf(false)
}

/**
 * The playlist being made, in two places (round B of the 2026-12-12 mockups), under its record. The story: Stash Bot's
 * thinking, written at a reader's pace. Below it the playlist, filling on its own clock, a groove cut for each song. A
 * [Pacer] decides what is shown from the feed the session keeps; nothing it shows is taken back, and nothing is capped.
 *
 * @param pacer Kept by the session: a page that comes back to a story shows at once what it had, and goes on from there.
 */
@Composable
internal fun MakingPane(state: MadeForYouUiState, pacer: Pacer, stage: MakingStage, words: Dp, onOpen: () -> Unit) {
    val making = state.making
    val reduced = rememberReducedMotion()
    val feed by rememberUpdatedState(making.feed)
    val ready by rememberUpdatedState(making.ready)
    val open by rememberUpdatedState(onOpen)
    val listState = rememberLazyListState()
    val density = LocalDensity.current
    val followPx = with(density) { Pace.FOLLOW_DP.dp.toPx() }
    val followMinPx = with(density) { 3.dp.toPx() }
    // Follows the newest line only while at (within 28 dp of) the bottom; scrolling back lets go until it is reached again.
    var follow by remember { mutableStateOf(true) }
    // Goes up when what the pacer shows changes.
    var frame by remember { mutableIntStateOf(0) }

    LaunchedEffect(pacer) {
        // Come back to: all that was said meanwhile is there, and only what comes next is written out.
        if (pacer.shown > 0f) pacer.showNow(feed)
        var last = 0L
        var drawn = -1L
        var openFor = 0f
        while (true) {
            withFrameNanos { now ->
                val dt = if (last == 0L) 0f else ((now - last) / 1e9f).coerceIn(0f, 0.05f)
                last = now
                pacer.step(dt, feed, fast = ready)
                val away = listState.distanceBelow()
                when {
                    listState.isScrollInProgress -> follow = away <= followPx
                    // Eased, so a thought that lands whole slides into view instead of jumping the story up.
                    follow -> if (away > 0f) listState.dispatchRawDelta(if (reduced) away else minOf(away, maxOf(away * dt * FOLLOW_EASE, followMinPx)))
                    away <= followPx -> follow = true
                }
                // Done, everything read, nothing waiting and at the bottom: the playlist opens itself after a beat.
                val songs = feed.count { it is Feed.Song }
                openFor = if (ready && pacer.caughtUp(feed) && pacer.slots >= songs && follow) openFor + dt else 0f
                if (openFor >= Pace.OPEN_AFTER_S) { openFor = Float.NEGATIVE_INFINITY; open() }
                // Only when something shown moved: a pause between two sentences costs nothing.
                val shows = pacer.shown.toLong() * 1_000 + pacer.slots * 2 + if (pacer.showNowVisible(feed)) 1 else 0
                if (shows != drawn) { drawn = shows; frame++ }
            }
        }
    }

    // Read here: everything below redraws as the pacer moves.
    @Suppress("UNUSED_VARIABLE") val tick = frame
    val visible = pacer.visible(feed)
    val story = visible.filter { it.entry !is Feed.Song }
    val docked = story.any { it.entry is Feed.Heading || it.entry is Feed.Para }
    val songs = making.landed.size
    // Whole and every song on the list: only then is it Ready (before that, the list is still filling).
    val listFull = ready && pacer.slots >= songs
    // What it says before the first thought is written down.
    val reading = stringResource(if (making.change) R.string.madeforyou_building_changing else R.string.madeforyou_building_reading)
    val phase = when {
        listFull -> stringResource(R.string.madeforyou_building_ready, making.count)
        pacer.slots > 0 -> stringResource(R.string.madeforyou_building_choosing)
        story.any { (it.entry as? Feed.Note)?.about == Feed.Note.About.Refill } -> stringResource(R.string.madeforyou_building_swapping)
        story.any { (it.entry as? Feed.Note)?.about == Feed.Note.About.Looking } -> stringResource(R.string.madeforyou_building_looking)
        docked -> stringResource(R.string.madeforyou_building_thinking)
        else -> reading
    }
    SideEffect {
        stage.docked = docked
        stage.slots = pacer.slots.coerceAtMost(songs)
        stage.full = listFull
    }
    val fade by animateFloatAsState(if (docked) 1f else 0f, tween(if (reduced) 0 else 350, delayMillis = if (reduced) 0 else 300), label = "fade")
    val blink by rememberInfiniteTransition(label = "caret").animateFloat(1f, 0f, infiniteRepeatable(tween(520, easing = LinearEasing), RepeatMode.Reverse), label = "blink")
    val lastText = story.lastOrNull { it.entry is Feed.Para }?.index

    Box(Modifier.fillMaxSize()) {
        // The record and the bar at the top are drawn by the screen.
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            Spacer(Modifier.height(words))
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).heightIn(min = 54.dp).graphicsLayer { alpha = fade }.semantics(mergeDescendants = true) { heading() }) {
                Kick(phase)
                Text(
                    making.title, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold, fontSize = 22.sp, lineHeight = 27.sp, letterSpacing = (-0.3).sp),
                    color = Paper, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp),
                )
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                // The story fades out at both edges, so no line is cut off hard under the header or behind the pill.
                LazyColumn(Modifier.fillMaxSize().graphicsLayer { alpha = fade }.fadeEdges(top = STORY_FADE_TOP, bottom = STORY_FADE_BOTTOM), state = listState, contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 22.dp)) {
                    items(story, key = { it.index }) { line ->
                        val typing = !reduced && line === story.last() && line.entry !is Feed.Note && (line.chars < line.entry.units || (line.entry as? Feed.Para)?.open == true)
                        // A thought that lands whole fades in; one being typed starts from its first letter anyway.
                        Box(if (reduced) Modifier else Modifier.animateItem(fadeInSpec = tween(LAND_FADE_MS), placementSpec = null, fadeOutSpec = null)) {
                            StoryLine(line, first = line === story.first(), current = line.index == lastText, typing = typing, blink = { blink })
                        }
                    }
                }
                if (!follow && docked) {
                    // Inside the faded zone at the bottom, so it never sits on readable text; the touch target is 48 dp.
                    Box(Modifier.align(Alignment.BottomCenter).heightIn(min = 48.dp).tvFocusRing(RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).clickable(role = Role.Button, onClickLabel = stringResource(R.string.madeforyou_cd_jump_latest)) { follow = true }.padding(horizontal = 6.dp), contentAlignment = Alignment.BottomCenter) {
                        Row(
                            Modifier.padding(bottom = 4.dp).heightIn(min = 36.dp).clip(CircleShape).background(Color(0xF0161620)).border(1.dp, paper(0.16f), CircleShape).padding(start = 10.dp, end = 16.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(Icons.Filled.ArrowDownward, contentDescription = null, tint = Paper, modifier = Modifier.size(18.dp))
                            Text(stringResource(R.string.madeforyou_latest), style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 14.sp), color = Paper)
                        }
                    }
                }
            }

            // Its own row under the story, so it never covers a line.
            if (pacer.showNowVisible(feed)) {
                val waiting = pacer.waitingThoughts(feed)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 20.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (waiting > 0) pluralStringResource(R.plurals.madeforyou_thoughts_waiting, waiting, waiting) else stringResource(R.string.madeforyou_thought_waiting_more),
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 20.sp), color = Soft, modifier = Modifier.weight(1f),
                    )
                    Box(
                        Modifier.heightIn(min = 48.dp).tvFocusRing(RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).clickable(role = Role.Button, onClickLabel = stringResource(R.string.madeforyou_show_now_cd)) { pacer.showNow(feed); follow = true }.padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text(stringResource(R.string.madeforyou_show_now), style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 14.sp), color = Paper) }
                }
            }

            // The playlist, on its own clock. With large text it grows a little, and leaves the story its room.
            val grown = textScale().coerceIn(1f, 1.25f)
            val height by animateDpAsState(if (ready) PLAYLIST_HEIGHT_READY * grown else if (docked || songs > 0) PLAYLIST_HEIGHT * grown else 0.dp, tween(if (reduced) 0 else 400, easing = FastOutSlowInEasing), label = "list")
            Column(Modifier.fillMaxWidth().height(height).clipToBounds()) {
                val got = pacer.slots.coerceAtMost(songs)
                val fresh = making.landed.take(got).count { it.isNew }
                Box(Modifier.fillMaxWidth().height(1.dp).background(paper(0.1f)))
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (textScale() < LARGE_TEXT) Kick(stringResource(R.string.madeforyou_the_playlist)) // the count says enough where there is no room for both
                    Text(making.tally(got, LocalResources.current), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold, fontSize = 17.sp), color = Paper)
                    Spacer(Modifier.weight(1f))
                    if (fresh > 0) Text(pluralStringResource(R.plurals.record_new_to_you, fresh, fresh), style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp), color = Soft)
                }
                // The newest song at the top.
                val rows = making.landed.take(got).asReversed()
                val top = rememberLazyListState()
                // A song that lands goes in over the first row, which the list would keep in place; unless someone is looking further down.
                LaunchedEffect(got) { if (top.firstVisibleItemIndex <= 1 && !top.isScrollInProgress) top.animateScrollToItem(0) }
                LazyColumn(Modifier.fillMaxWidth().weight(1f).clipToBounds(), state = top) {
                    items(rows, key = { it.key }) { pick -> SongLine(pick.title, pick.artist, pick.art, Modifier.animateItem().padding(horizontal = 16.dp), isNew = pick.isNew) }
                }
            }
            AnimatedVisibility(visible = ready, enter = fadeIn(tween(300)) + slideInVertically(tween(400)) { it / 3 }) {
                Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 14.dp)) {
                    Cta(stringResource(R.string.madeforyou_open_playlist), onClick = onOpen)
                }
            }
        }

        // Until the first thought is written down: what it starts from, under the record.
        if (fade < 1f) {
            val note = story.firstOrNull { it.entry is Feed.Note }?.text.orEmpty()
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 28.dp).offset(y = words).graphicsLayer { alpha = 1f - fade },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(reading, style = question(28), color = Paper, textAlign = TextAlign.Center)
                Text(note, style = small().copy(fontSize = 15.sp, lineHeight = 22.sp), color = Soft, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
                Text(stringResource(R.string.madeforyou_can_leave), style = small(), color = paper(.55f), textAlign = TextAlign.Center, modifier = Modifier.padding(top = 14.dp))
            }
        }
    }
}

/** How fast the story closes the distance to its newest line while following: this share of it per second. */
private const val FOLLOW_EASE = 12f

/** A line of the story fades in over this long. */
private const val LAND_FADE_MS = 260

/** One line of the story: the app's own note, a heading, a thought, or the thought a song carries (named by the song). */
@Composable
private fun StoryLine(line: Shown, first: Boolean, current: Boolean, typing: Boolean, blink: () -> Float) {
    val full = line.entry
    // The rest of the word being written, invisible, so the word wraps from its first letter instead of jumping.
    val ghost = if (typing && line.chars < full.units) {
        val whole = when (full) { is Feed.Para -> full.text; is Feed.Heading -> full.text; else -> "" }
        val end = whole.indexOf(' ', line.chars).let { if (it < 0) whole.length else it }
        whole.substring(line.chars, end)
    } else ""
    when (full) {
        is Feed.Note -> Text(line.text, style = MaterialTheme.typography.bodySmall.copy(fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.2.sp), color = paper(0.66f), modifier = Modifier.padding(bottom = 14.dp))
        is Feed.Heading -> TypedText(
            line.text.uppercase(), ghost.uppercase(), typing, blink,
            MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 11.sp, lineHeight = 16.sp, letterSpacing = 2.2.sp), paper(0.62f),
            Modifier.padding(top = if (first) 10.dp else 24.dp, bottom = 8.dp),
        )
        is Feed.Para -> Column(Modifier.padding(bottom = 14.dp)) {
            full.ref?.let { Text(it, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.2.sp), color = paper(0.6f), modifier = Modifier.padding(bottom = 3.dp)) }
            TypedText(
                line.text, ghost, typing, blink,
                MaterialTheme.typography.bodyLarge.copy(fontSize = if (full.ref != null) 16.sp else 18.sp, lineHeight = if (full.ref != null) 24.sp else 28.sp, letterSpacing = 0.05.sp),
                // Older thoughts dim, so the newest reads as the one being said.
                if (current) Paper else paper(0.62f),
            )
        }
        is Feed.Song -> Unit
    }
}

/** [text] as written so far, with a blinking caret where the writing is while [typing] (and [ghost], the rest of the word, unseen). */
@Composable
private fun TypedText(text: String, ghost: String, typing: Boolean, blink: () -> Float, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    // The caret sits after the last letter: a space at the end (the beat between words) is laid out unseen, so it cannot wrap the caret onto a line of its own.
    val written = text.trimEnd()
    val shown = remember(text, ghost) { buildAnnotatedString { append(written); withStyle(SpanStyle(color = Color.Transparent)) { append(text.substring(written.length) + ghost) } } }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    Text(
        shown, style = style, color = color, onTextLayout = { layout = it },
        modifier = modifier.fillMaxWidth().drawWithContent {
            drawContent()
            val l = layout
            if (typing && l != null && blink() > 0.5f) {
                val r = l.getCursorRect(written.length.coerceAtMost(l.layoutInput.text.length))
                drawRect(Color.White, Offset(r.left + 3.dp.toPx(), r.top + 3.dp.toPx()), Size(2.dp.toPx(), (r.height - 6.dp.toPx()).coerceAtLeast(2.dp.toPx())))
            }
        },
    )
}
