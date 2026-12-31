package com.stash.core.ui.components

import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.onFocusedBoundsChanged
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalDensity
import com.stash.core.ui.R
import kotlinx.coroutines.launch
import com.stash.core.ui.theme.TvRingRoom
import com.stash.core.ui.theme.TvRinged
import com.stash.core.ui.theme.TvRowInset
import com.stash.core.ui.theme.TvSeenRing
import com.stash.core.ui.theme.drawTvRing
import com.stash.core.ui.theme.drawTvRowRing

/** The answer for this app's package manager; a test's next app has its own. */
@Volatile private var tvAnswer: Pair<PackageManager, Boolean>? = null

/**
 * Whether Stash runs on a TV (Android TV's leanback feature). Asked of the system once: before Android 11 every
 * question is a call to another process, and rows and cards ask as they scroll in.
 */
fun Context.isTv(): Boolean {
    val packages = applicationContext?.packageManager ?: packageManager
    tvAnswer?.let { (asked, answer) -> if (asked === packages) return answer }
    return packages.hasSystemFeature(PackageManager.FEATURE_LEANBACK).also { tvAnswer = packages to it }
}

@Composable
@ReadOnlyComposable
fun isTv(): Boolean = LocalContext.current.isTv()

/**
 * Outline an existing clickable/selectable/focusable target on TV. Install immediately before
 * the target's interactive modifier; no extra focus target is introduced. The highlight also comes back
 * here when the listener returns to this page ([tvReturnsHere]).
 *
 * [shape] is the target's own, for a card or a button; without one it's a row, whose ring runs a little in from its edge.
 * A shape's ring goes before its clip, fill and border.
 */
fun Modifier.tvFocusRing(shape: Shape? = null, color: Color? = null): Modifier = composed {
    if (!isTv()) return@composed this
    var focused by remember { mutableStateOf(false) }
    tvReturnsHere()
        .onFocusChanged { focused = it.isFocused }
        .then(TvRinged)
        .then(
            when {
                !focused -> Modifier
                shape != null -> Modifier.tvRing(shape, color ?: MaterialTheme.colorScheme.primary)
                else -> Modifier.tvRowRing(color ?: MaterialTheme.colorScheme.primary)
            },
        )
}

private fun Modifier.tvRowRing(color: Color): Modifier = drawWithContent {
    drawContent()
    drawTvRowRing(color)
}

/** As [tvFocusRing], for a Material chip: on the chip itself, not on the taller box round it that a finger may touch. */
fun Modifier.tvChipRing(): Modifier = composed {
    if (!isTv()) return@composed this
    var focused by remember { mutableStateOf(false) }
    val color = MaterialTheme.colorScheme.primary
    // A chip is 32 dp high, or as high as its words when the text is large.
    val chip = with(LocalDensity.current) { maxOf(32.dp, 20.sp.toDp()) }
    tvReturnsHere()
        .onFocusChanged { focused = it.isFocused }
        .then(TvRinged)
        .drawWithContent {
            drawContent()
            if (focused) drawTvRing(color, corner = 8.dp.toPx(), above = ((chip.toPx() - size.height) / 2).coerceAtMost(0f))
        }
}

/**
 * As [tvFocusRing], but round what's there and not on it: for words or a cover that reach the edge of their click, which the
 * ring would run over. [corner] is what's there's own; [above] is 0 for a row that has room of its own over and under its
 * words. Goes before a clip, which would cut it off.
 */
fun Modifier.tvFocusRingAround(corner: Dp = 12.dp, above: Dp = TvRingRoom, color: Color? = null): Modifier = composed {
    if (!isTv()) return@composed this
    var focused by remember { mutableStateOf(false) }
    tvReturnsHere()
        .onFocusChanged { focused = it.isFocused }
        .then(TvRinged)
        // Over what comes next to it, which is drawn later and would lie over the ring.
        .zIndex(if (focused) 1f else 0f)
        .then(if (focused) Modifier.tvRingAround(corner, color ?: MaterialTheme.colorScheme.primary, above) else Modifier)
}

/** The ring of [tvFocusRingAround]. */
internal fun Modifier.tvRingAround(corner: Dp, color: Color, above: Dp = TvRingRoom): Modifier = drawWithContent {
    drawContent()
    drawTvRing(color, corner = (corner + TvRingRoom).toPx(), beside = TvRingRoom.toPx(), above = above.toPx())
}

/**
 * The ring for a control whose click is on something else than what's seen (a bigger touch target): goes on what's seen, with
 * the click's [source], and like [tvFocusRing] before its clip, fill and Material's tint, which would lie over the ring.
 */
fun Modifier.tvFocusRingOf(source: InteractionSource, shape: Shape, color: Color? = null): Modifier = composed {
    if (!isTv()) return@composed this
    val focused by source.collectIsFocusedAsState()
    if (focused) tvRing(shape, color ?: MaterialTheme.colorScheme.primary) else this
}

/**
 * As [tvFocusRing], for a Material button or clickable surface: its modifier is round the 48 dp a finger may touch, and the
 * ring goes on the button seen in there, which can be smaller. With a ring of its own further out, that one is enough.
 */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.tvSeenRing(shape: Shape, color: Color? = null): Modifier = composed {
    if (!isTv()) return@composed this
    val seen = remember { mutableStateOf<LayoutCoordinates?>(null) }
    onFocusedBoundsChanged { seen.value = it }.then(TvSeenRing(seen, shape, color ?: MaterialTheme.colorScheme.primary))
}

/** The ring itself, on [shape]'s edge and just over it: goes before a clip, a fill and a border, or a line of them shows along it. */
internal fun Modifier.tvRing(shape: Shape, color: Color): Modifier = drawWithContent {
    drawContent()
    val edge = shape.createOutline(size, layoutDirection, this)
    drawTvRing(color, (edge as? Outline.Rounded)?.roundRect ?: RoundRect(edge.bounds))
}

/**
 * Back on a TV returns the highlight to what was opened, not to the top of the page. The page's saved state keeps which
 * element had it: a page left for another is no longer resumed as the highlight moves on, which is how leaving the page is
 * told from moving within it. Install before the focus target, like [tvFocusRing], which has it already.
 */
internal fun Modifier.tvReturnsHere(): Modifier = composed {
    val page = LocalLifecycleOwner.current.lifecycle
    val requester = remember { FocusRequester() }
    var here by rememberSaveable { mutableStateOf(false) }
    // Only as the page comes back (it isn't resumed yet): a row that turns up later must not take the highlight.
    val wasHere = remember { here && page.currentState != Lifecycle.State.RESUMED }
    LaunchedEffect(requester) {
        if (!wasHere) return@LaunchedEffect
        withFrameNanos { }
        runCatching { requester.requestFocus() }
    }
    focusRequester(requester).onFocusChanged {
        // A button inside a row counts as the row (its menu's View album); one with its own return gets it, as it asks last.
        if (it.hasFocus) here = true else if (page.currentState == Lifecycle.State.RESUMED) here = false
    }
}

/**
 * A row that is one target with buttons inside it (a song and its Download and menu): on a TV, right goes from the row to
 * its first button, and left from there back to the row. The arrows look for targets beside the one they're on, never
 * inside it, so those buttons couldn't be reached. Install before the row's own click.
 *
 * [onInnerOk] is for a text field with one button in it (its X): the field takes every OK inside it to bring up the
 * keyboard, so OK on that button is caught out here, and does this; the field then has the highlight, as the X goes.
 */
fun Modifier.tvInnerButtons(onInnerOk: (() -> Unit)? = null): Modifier = composed {
    if (!isTv()) return@composed this
    val manager = LocalFocusManager.current
    val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val back = if (ltr) FocusDirection.Left else FocusDirection.Right
    val row = remember { FocusRequester() }
    var onRow by remember { mutableStateOf(false) }
    val innerOk by rememberUpdatedState(onInnerOk)
    focusRequester(row)
        .focusProperties { onExit = { if (!onRow && requestedFocusDirection == back) row.requestFocus() } }
        .onFocusChanged { onRow = it.isFocused }
        .onPreviewKeyEvent { event ->
            val ok = innerOk
            if (!onRow && ok != null && event.isOk) {
                if (event.type == KeyEventType.KeyUp) {
                    row.requestFocus()
                    ok()
                }
                return@onPreviewKeyEvent true
            }
            onRow && event.type == KeyEventType.KeyDown &&
                event.key == (if (ltr) Key.DirectionRight else Key.DirectionLeft) &&
                manager.moveFocus(FocusDirection.Enter)
        }
        .onKeyEvent { event ->
            // With nothing further that way (a sheet has no side list) the highlight never leaves the row, so onExit isn't asked.
            !onRow && event.type == KeyEventType.KeyDown &&
                event.key == (if (ltr) Key.DirectionLeft else Key.DirectionRight) &&
                (manager.moveFocus(back) || row.requestFocus())
        }
}

/**
 * The list of tabs beside a TV's page. The arrow towards it lands on [landing]. Up and down at the page's edge ([pageHasIt])
 * don't slip into it: the highlight stays where it is. And when what had the highlight goes away, Android puts it on the
 * first thing of the window, which is this list's first tab: [intoPage] sends it into the page instead, and says whether
 * it could.
 */
fun Modifier.tvSideList(landing: FocusRequester, pageHasIt: () -> Boolean, intoPage: () -> Boolean): Modifier = composed {
    val towards = if (LocalLayoutDirection.current == LayoutDirection.Ltr) FocusDirection.Left else FocusDirection.Right
    val inPage by rememberUpdatedState(pageHasIt)
    val toPage by rememberUpdatedState(intoPage)
    focusProperties {
        onEnter = {
            when {
                requestedFocusDirection == towards -> landing.requestFocus()
                inPage() -> cancelFocusChange()
                !toPage() -> landing.requestFocus()
            }
        }
    }.focusGroup()
}

/**
 * Something drawn over the page that isn't a window of its own: on a TV the highlight goes into it as it opens and stays in
 * it, or the remote would walk the page underneath. Its own click catcher, if it has one, wants [tvSkipped].
 */
fun Modifier.tvOverlay(): Modifier = composed {
    if (!isTv()) return@composed this
    val inside = remember { FocusRequester() }
    LaunchedEffect(inside) {
        repeat(2) { withFrameNanos { } }
        runCatching { inside.requestFocus(FocusDirection.Enter) }
    }
    focusRequester(inside).focusProperties { onExit = { cancelFocusChange() } }.focusGroup()
}

/**
 * Something lying over a page that scrolls under it (a pinned Back button, the mini player): the arrow [towards] the page
 * goes into it. The arrows look for a target that starts beyond the one they're on, and a page that reaches past both
 * edges of the button over it never does, so the highlight was stuck there. With [pageFirst] the arrow always means the
 * page; without, what lies over it can have more than one row, and its own next one comes first. [page] is on the page's
 * scrolling part ([tvPage]).
 */
fun Modifier.tvOverPage(page: FocusRequester, towards: FocusDirection, pageFirst: Boolean = true): Modifier = composed {
    if (!isTv()) return@composed this
    val manager = LocalFocusManager.current
    val arrow = if (towards == FocusDirection.Up) Key.DirectionUp else Key.DirectionDown
    val go: (KeyEvent) -> Boolean = { event ->
        event.type == KeyEventType.KeyDown && event.key == arrow &&
            ((!pageFirst && manager.moveFocus(towards)) || runCatching { page.requestFocus(towards) }.getOrDefault(false))
    }
    if (pageFirst) onPreviewKeyEvent(go) else onKeyEvent(go)
}

/** The scrolling part of a page that something lies over, for [tvOverPage]. */
fun Modifier.tvPage(page: FocusRequester): Modifier = composed { if (isTv()) focusRequester(page).focusGroup() else this }

/**
 * A row that can move by itself while it has the highlight (its switch puts it first in the list): on a TV the page goes
 * along with it, as nothing else would bring it back on screen. [place] is where the row stands.
 */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.tvFollow(place: Any): Modifier = composed {
    if (!isTv()) return@composed this
    val view = remember { BringIntoViewRequester() }
    var here by remember { mutableStateOf(false) }
    LaunchedEffect(place) {
        // Moved once its new place is laid out.
        repeat(2) { withFrameNanos { } }
        if (here) view.bringIntoView()
    }
    bringIntoViewRequester(view).onFocusChanged { here = it.hasFocus }
}

/**
 * Something that opens a page shown in this one's place (a sign-in page), not one of the NavHost's: on a TV, [back] true as
 * this page shows again puts the highlight into it, and [onBack] says it's done.
 */
fun Modifier.tvPutBack(back: Boolean, onBack: () -> Unit): Modifier = composed {
    if (!isTv()) return@composed this
    val inside = remember { FocusRequester() }
    var here by remember { mutableStateOf(false) }
    val done by rememberUpdatedState(onBack)
    LaunchedEffect(back) {
        if (!back) return@LaunchedEffect
        // Android puts the highlight somewhere of its own as the other page's web view goes, so more than once.
        repeat(5) {
            repeat(3) { withFrameNanos { } }
            if (!here) runCatching { inside.requestFocus(FocusDirection.Enter) }
        }
        done()
    }
    // No focusGroup: a group as wide as the page drew the arrows away from the narrow button above it.
    focusRequester(inside).onFocusChanged { here = it.hasFocus }
}

/**
 * A page of words with its buttons pinned under them: on a TV, up and down first read the words on or back, [scroll] being
 * theirs, and only then go to the next button. Words can't have the highlight, so a remote couldn't reach what's out of view.
 */
fun Modifier.tvReadsOn(scroll: ScrollState): Modifier = composed {
    if (!isTv()) return@composed this
    val scope = rememberCoroutineScope()
    onPreviewKeyEvent { event ->
        val down = event.key == Key.DirectionDown
        if (event.type != KeyEventType.KeyDown || !(if (down) scroll.canScrollForward else event.key == Key.DirectionUp && scroll.canScrollBackward)) return@onPreviewKeyEvent false
        // Two thirds, so the last lines read are still there above the new ones.
        scope.launch { scroll.animateScrollBy(scroll.viewportSize * (if (down) 2f else -2f) / 3f) }
        true
    }
}

/** A click that only catches touches (a panel's own ground): no stop for a TV's remote. Install before that click. */
fun Modifier.tvSkipped(): Modifier = composed { if (isTv()) focusProperties { canFocus = false } else this }

private val KeyEvent.isOk: Boolean get() = key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter

/**
 * One press of the remote's OK is one click, however long it's held. Android repeats a held key, and Compose takes an OK
 * nobody handles as "go inside", so holding OK on a song slid onto the Download button inside its row and pressed that.
 * Letting go of a key that was pressed in another window (the page, whose long press opened this menu) isn't a click here
 * either, and the page is told that its key was let go: the song would think it's still held, and not take the next OK. On
 * the root of each window: the app, its sheets, and the menus a long press opens.
 */
fun Modifier.tvOkKeys(): Modifier = composed {
    if (!isTv()) return@composed this
    // The OK that went down in this window and isn't up yet, as Android's key code; 0 for none.
    val down = remember { IntArray(1) }
    val view = LocalView.current
    val inFront = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(inFront) {
        if (!inFront && down[0] != 0) view.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, down[0]))
    }
    onPreviewKeyEvent { event ->
        if (!event.isOk) return@onPreviewKeyEvent false
        when (event.type) {
            KeyEventType.KeyDown -> (event.nativeKeyEvent.repeatCount > 0).also { repeat -> if (!repeat) down[0] = event.nativeKeyEvent.keyCode }
            KeyEventType.KeyUp -> (down[0] == 0).also { down[0] = 0 }
            else -> false
        }
    }
}

/** What holding a song's row does: its [menu] on a TV, where there is one; elsewhere [hold], which picks songs. */
@Composable
@ReadOnlyComposable
internal fun tvMenuOr(hold: (() -> Unit)?, menu: (() -> Unit)?): (() -> Unit)? = if (menu != null && isTv()) menu else hold

/**
 * A drag handle for a TV's remote: OK picks the row up, up and down move it a place at a time, OK puts it down. [onMove]
 * gets -1 or 1. Touch keeps its own drag beside this; off a TV this adds nothing.
 */
fun Modifier.tvReorderHandle(onMove: (Int) -> Unit): Modifier = composed {
    if (!isTv()) return@composed this
    var held by remember { mutableStateOf(false) }
    val label = stringResource(if (held) R.string.tv_reorder_held else R.string.tv_reorder_pick_up)
    semantics { contentDescription = label }
        .tvHoldToStep(CircleShape, onHeld = { held = it }, onStep = onMove)
}

/**
 * Something up and down change, on a TV where they also move the highlight: OK takes hold of it, up (-1) and down (1) then go
 * to [onStep], and OK lets go. Moving on lets go too.
 */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.tvHoldToStep(
    shape: Shape = RoundedCornerShape(12.dp),
    onHeld: (Boolean) -> Unit = {},
    onStep: (Int) -> Unit,
): Modifier = composed {
    if (!isTv()) return@composed this
    val step by rememberUpdatedState(onStep)
    val tellHeld by rememberUpdatedState(onHeld)
    var held by remember { mutableStateOf(false) }
    val view = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    fun hold(on: Boolean) {
        if (held == on) return
        held = on
        tellHeld(on)
    }
    tvFocusRing(shape)
        .bringIntoViewRequester(view)
        .onFocusChanged { if (!it.isFocused) hold(false) }
        .onPreviewKeyEvent { event ->
            val direction = when (event.key) {
                Key.DirectionUp -> -1
                Key.DirectionDown -> 1
                else -> 0
            }
            if (event.isOk) {
                if (event.type == KeyEventType.KeyUp) hold(!held)
                true
            } else if (held && direction != 0) {
                if (event.type == KeyEventType.KeyDown) {
                    step(direction)
                    // A row has moved once its new place is laid out: keep it on screen.
                    scope.launch {
                        withFrameNanos { }
                        withFrameNanos { }
                        view.bringIntoView()
                    }
                }
                true
            } else {
                false
            }
        }
        .background(if (held) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f) else Color.Transparent, shape)
        .focusable()
}

/** A button that works while it's held (the equalizer's Compare), for a TV's remote: [onPress] gets true as OK goes down, false as it's let go. */
fun Modifier.tvHoldOk(shape: Shape, onPress: (Boolean) -> Unit): Modifier = composed {
    if (!isTv()) return@composed this
    val press by rememberUpdatedState(onPress)
    val down = remember { BooleanArray(1) }
    fun set(on: Boolean) {
        if (down[0] != on) press(on)
        down[0] = on
    }
    tvFocusRing(shape)
        .onFocusChanged { if (!it.isFocused) set(false) }
        .onPreviewKeyEvent { event -> event.isOk.also { ok -> if (ok) set(event.type == KeyEventType.KeyDown) } }
        .focusable()
}

/**
 * A slider drawn by hand, for a TV's remote: left and right move it a step (more while held), and the value goes out as the
 * key is let go, like a finger's drag. [onStep] gets the steps as they come, [onDone] the release.
 */
fun Modifier.tvStepKeys(onStep: (Int) -> Unit, onDone: () -> Unit = {}): Modifier = composed {
    if (!isTv()) return@composed this
    val step by rememberUpdatedState(onStep)
    val done by rememberUpdatedState(onDone)
    val moving = remember { BooleanArray(1) }
    fun finish() {
        if (moving[0]) done()
        moving[0] = false
    }
    // Round the bar's two ends, which reach the edge of what's touched.
    tvFocusRingAround(above = -TvRowInset)
        // Moved away with the key still down: what was reached counts.
        .onFocusChanged { if (!it.isFocused) finish() }
        .onPreviewKeyEvent { event ->
            val direction = when (event.key) {
                Key.DirectionLeft -> -1
                Key.DirectionRight -> 1
                else -> return@onPreviewKeyEvent false
            }
            if (event.type == KeyEventType.KeyDown) {
                moving[0] = true
                val repeats = event.nativeKeyEvent.repeatCount
                step(direction * (if (repeats > 20) 4 else if (repeats > 8) 2 else 1))
            } else if (event.type == KeyEventType.KeyUp) {
                finish()
            }
            true
        }
        .focusable()
}

/** A horizontal value control must not interpret vertical D-pad keys as value changes on TV. */
fun Modifier.tvSliderNavigation(): Modifier = composed {
    if (!isTv()) return@composed this
    val manager = LocalFocusManager.current
    tvFocusRingAround(above = 0.dp).onPreviewKeyEvent { event ->
        val direction = when (event.key) {
            Key.DirectionUp -> FocusDirection.Up
            Key.DirectionDown -> FocusDirection.Down
            else -> return@onPreviewKeyEvent false
        }
        if (event.type == KeyEventType.KeyDown) manager.moveFocus(direction)
        true
    }
}
