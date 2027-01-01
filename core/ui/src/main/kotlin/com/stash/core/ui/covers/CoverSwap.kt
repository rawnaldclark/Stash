package com.stash.core.ui.covers

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.stash.core.model.CoverTransition
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How long a new cover's picture may keep the old one waiting: the swap then goes ahead without it. */
private const val PICTURE_WAIT_MS = 800L

/** A swap under way: the covers in drawing order, and whether the new one is the upper one. */
internal data class Swap(val lower: Any?, val upper: Any?, val on: Boolean) {
    val from: Any? get() = if (on) lower else upper
    val to: Any? get() = if (on) upper else lower
}

/**
 * Which covers a [CoverSwap] shows, kept above the composables that draw them, which can be rebuilt halfway (another album
 * brings its own pages).
 */
@Stable
class CoverSwapState internal constructor(cover: Any?, song: Any?, place: Int) {
    /** The cover asked for, and whether it is shown at once, whatever the swap is at. */
    internal var cover by mutableStateOf(cover)
    internal var atOnce by mutableStateOf(true)

    /** The cover that stands still: what a swap starts from. */
    internal var settled by mutableStateOf(cover)
    internal var swap by mutableStateOf<Swap?>(null)
    internal var lastPlace = place

    /** The song [settled] was shown for. */
    internal var lastSong = song

    /** How far the swap has come, 0 to 1, eased. */
    internal val done = Animatable(0f)

    /** How far from the lower cover to the upper one. */
    internal fun between(swap: Swap): Float = if (swap.on) done.value else 1f - done.value

    /** [cover] at once. */
    internal suspend fun show(cover: Any?, song: Any?, place: Int) {
        settled = cover
        swap = null
        lastSong = song
        lastPlace = place
        done.snapTo(0f)
    }

    /**
     * To [cover], from wherever the covers are now. A newer cover during a swap takes the new one's place and the
     * movement carries on; the old cover again, and the swap goes back the way it came.
     */
    internal suspend fun swapTo(cover: Any?, song: Any?, place: Int, durationMs: Int = COVER_SWAP_MS) {
        val on = goesOn(lastPlace, place)
        lastPlace = place
        val running = swap
        if (cover == settled) {
            if (running != null) {
                done.animateTo(0f, tween((durationMs * done.value).toInt(), easing = LinearOutSlowInEasing))
                swap = null
            }
            lastSong = song
            return
        }
        swap = when {
            running == null -> if (on) Swap(settled, cover, on = true) else Swap(cover, settled, on = false)
            running.on -> running.copy(upper = cover)
            else -> running.copy(lower = cover)
        }
        // Picked up halfway it is already moving: no slow start again.
        val easing = if (done.value == 0f) CoverSwapEasing else LinearOutSlowInEasing
        done.animateTo(1f, tween((durationMs * (1f - done.value)).toInt(), easing = easing))
        settled = cover
        lastSong = song
        swap = null
        done.snapTo(0f)
    }
}

/**
 * The state behind a [CoverSwap] of [cover], a song at [place] in the queue: when [cover] changes the new one comes in
 * with [transition], or at once without one.
 *
 * @param song Which song it is, null for none: the first one has no cover to take over from. One song's cover can change
 *   its address once more is known about it: that is no new cover, and moves nothing.
 * @param animate Read as the cover changes: false when something else already carries the new cover in (a swipe), or when
 *   nothing should move.
 * @param ready Returns once the new cover's picture is in memory: a card never turns over to an empty side.
 */
@Composable
fun rememberCoverSwapState(
    cover: Any?,
    song: Any?,
    place: Int,
    transition: CoverTransition?,
    animate: Boolean,
    ready: suspend (Any?) -> Unit = {},
): CoverSwapState {
    val state = remember { CoverSwapState(cover, song, place) }
    // As it was when this cover came: a swipe ending a moment later doesn't start an animation.
    val animated = remember(cover) { animate && transition != null && state.lastSong != null }
    val currentSong by rememberUpdatedState(song)
    val currentPlace by rememberUpdatedState(place)
    val currentReady by rememberUpdatedState(ready)
    // The movement goes on by itself: a newer cover may have to wait for its picture, and nothing stops meanwhile.
    val movement = rememberCoroutineScope()
    LaunchedEffect(cover, transition == null) {
        if (!animated || transition == null) {
            state.show(cover, currentSong, currentPlace)
            return@LaunchedEffect
        }
        if (cover != state.settled) withTimeoutOrNull(PICTURE_WAIT_MS) { currentReady(cover) }
        if (state.swap == null && currentSong == state.lastSong) {
            state.show(cover, currentSong, currentPlace)
        } else {
            movement.launch { state.swapTo(cover, currentSong, currentPlace) }
        }
    }
    // The next song can carry the same cover: its place still counts for the way the one after it goes.
    LaunchedEffect(song, place) {
        if (state.swap == null && cover == state.settled) {
            state.lastSong = song
            state.lastPlace = place
        }
    }
    state.cover = cover
    state.atOnce = !animated
    return state
}

/**
 * The cover of [state], or the two changing places, clipped to [shape]. [content] draws one with the modifier it is
 * handed. Without a [transition] it is called once, with [modifier]: as if this weren't here.
 */
@Composable
fun CoverSwap(
    state: CoverSwapState,
    transition: CoverTransition?,
    shape: Shape,
    modifier: Modifier = Modifier,
    content: @Composable (cover: Any?, Modifier) -> Unit,
) {
    if (transition == null) {
        content(state.cover, modifier.clip(shape))
        return
    }
    val atOnce = state.atOnce
    val swap = if (atOnce) null else state.swap
    val covers = when {
        atOnce -> listOf(state.cover)
        swap == null -> listOf(state.settled)
        else -> listOf(swap.lower, swap.upper)
    }
    val turns = swap != null && transition.turns
    val path = remember { Path() }
    Box(
        modifier.graphicsLayer {
            // One window the covers move behind; turning, each carries its own corners and may stand out of it.
            clip = !turns
            this.shape = shape
        },
    ) {
        covers.forEachIndexed { i, cover ->
            // By cover: the new one is the same composable when it has settled, its picture never loaded again.
            key(cover) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .then(if (cover == state.cover) Modifier else Modifier.clearAndSetSemantics { })
                        .graphicsLayer {
                            if (swap != null) {
                                val (lower, upper) = CoverFace.pair(transition, state.between(swap))
                                show(if (i == 0) lower else upper)
                            }
                            clip = turns
                            this.shape = shape
                        }
                        .drawWithContent {
                            if (swap != null && i == 1) {
                                drawThroughWindows(transition, state.between(swap), path) { this@drawWithContent.drawContent() }
                            } else {
                                drawContent()
                            }
                        },
                ) { content(cover, Modifier.fillMaxSize()) }
            }
        }
    }
}
