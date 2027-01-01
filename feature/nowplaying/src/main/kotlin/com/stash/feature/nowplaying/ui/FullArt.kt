package com.stash.feature.nowplaying.ui

import android.app.Activity
import androidx.compose.ui.res.stringResource
import com.stash.feature.nowplaying.R
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import coil3.SingletonImageLoader
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.toBitmap
import com.stash.core.ui.caratulas.CaratulasFamily
import com.stash.core.ui.caratulas.CaratulasSweepSync
import com.stash.core.ui.caratulas.CaratulasTransition
import com.stash.core.ui.caratulas.CaratulasTransitionBox
import com.stash.core.ui.caratulas.LocalCaratulasSongFadeMs
import com.stash.core.ui.caratulas.drawCompoundWindows
import com.stash.core.ui.caratulas.faceGeometry
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.theme.LocalIsDarkTheme
import com.stash.core.ui.theme.LocalStashColors
import com.stash.core.ui.theme.StashDarkColorScheme
import com.stash.core.ui.theme.StashExtendedColorsDark
import com.stash.feature.nowplaying.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt
import com.stash.core.ui.theme.TvHighlight

/** The crossfade from one page to the next. */
private const val PAGE_FADE_MS = 2_200L

/**
 * A new song's front over the last song's page: quick, since the song changed (a skip is a
 * tap that wants an answer). The slow crossfade is for pages taking turns within a song.
 */
private const val SONG_FADE_MS = 300L

/** The art growing from its square to the full width, and back. */
private const val GROW_MS = 650

/**
 * The art fading out as lyrics open (quickly, under the cover flying to the header) and back in as
 * they close (a beat slower, as the cover lands).
 */
private const val ART_OUT_MS = 180
private const val ART_IN_MS = 320

/**
 * Where the art starts melting into the blend under it, of its height. Internal: the blend's
 * z-index mask (v5) and its tests lean on the very same line.
 */
internal const val ART_FADE_FROM = 0.55f

/** The blend: the page drawn this small and stretched, softened further where Android can blur. */
private const val BLEND_DECODE_PX = 48
private val BLEND_BLUR = 28.dp

/** The solid blend: the page's bottom edge color, this much of its brightness (as on the mockup). */
private const val SOLID_BLEND_DARKEN = 0.62f

/**
 * The blend's transition-only scrim, at its mid-sweep peak — **the APK B variant's contrast
 * veil** (rama «Transiciones de carátulas 2», v4): a subtle shadow riding the middle of the
 * interpolation, biased to where the controls sit, so white type keeps its contrast while the
 * two sides of the blend trade places — on *Arte difuminado*, where two half-blurred pages
 * dissolve into each other, and on *Color sólido*, where the interpolated base colour can
 * pass through its paler stretch. Compiled in only when `stash.blendSweepScrim` is true
 * ([com.stash.feature.nowplaying.BuildConfig.BLEND_SWEEP_SCRIM], the default): APK A ships
 * without it, APK B with it. Zero at both ends of the sweep — never there at rest, and never
 * part of the resting blend's own look.
 */
private const val BLEND_SCRIM_PEAK = 0.12f

/**
 * The Color sólido side's clean gradient at the cover's lower edge, at its mid-sweep peak: the
 * arriving color leading the way at the foot while the sweep runs, easing away to nothing by
 * the settle so the resting flat blend lands exactly as it always drew.
 */
private const val BLEND_EDGE_PEAK = 0.35f

/** A gap this wide between the drawn clock and the player's own is a seek, followed at once. */
private const val RESYNC_MS = 700L

/** The most pages drawn at once: the one showing and the ones still fading out under it. */
private const val MAX_SHOWN = 3

/**
 * With the loops still (Remove animations, or Battery Saver) nothing pans or fades, so the clock
 * ticks this often instead of every frame: a page's cut lands within half a second of its time. So
 * it does whenever nothing moves: paused, or playing with nothing to pan (Full art pan off, or
 * lyrics up over the art), with no page fading in. A page turned by hand, a new song's front, a
 * page just loaded, full art opening, or the pan starting again (play resuming, the pan turned
 * back on, lyrics closed) wakes it at once ([FullArtState.wake]).
 */
internal const val STILL_TICK_MS = 500L

/** The longest step the clocks take in one tick: a frame's hiccup, or a still tick running late. */
private const val MAX_STEP_MS = 100L
private const val STILL_MAX_STEP_MS = 2 * STILL_TICK_MS

/**
 * Just after a song changes the player can still report the last one's position for a tick: for
 * this long, only a position near the start is believed.
 */
private const val NEW_SONG_SETTLE_MS = 1_000L
private const val NEW_SONG_START_MS = 3_000L

/**
 * How long the held hand-over waits for the arriving song's front to load before giving up on
 * the overlay sweep and falling back to the plain fade: the square art just drew this very
 * cover, so its bitmap is nearly always already in hand and the wait is instant.
 */
private const val FRONT_WAIT_MS = 2_500L

/**
 * How many recently armed fronts the sweep keeps (v4, background-driven): the cover it is
 * revealing, the one a skip back home is still revealing, and one to spare for a chained
 * retreat — small enough that keeping them can never grow without bound, enough that a
 * retract always finds the very cover it is folding away.
 */
private const val SWEEP_FRONTS_KEPT = 3

/**
 * The page full art opens on not in hand this long after opening (a slow back or inside page), the
 * art opens on the front instead: the square art just drew it, so it's in memory.
 */
internal const val FIRST_PAGE_GRACE_MS = 400L

/** One page full art can show: the front first, then the back and the pages inside. */
@Immutable
internal class FullArtPage(
    val key: String,
    val request: ImageRequest,
    /** What TalkBack reads for it. */
    val description: String,
    /** Its Discogs page when its image comes from Discogs (the credit links there), else null. */
    val discogsPage: String? = null,
)

/**
 * A page's image in hand, a tiny copy of it stretched into the blurred blend under the controls,
 * and the color of its bottom edge, darkened, for the solid one.
 */
private class LoadedPage(val image: ImageBitmap, val small: ImageBitmap, val solid: Color)

/**
 * A page on screen: fading in from [bornMs] (frame time) over [fadeMs], its pan timed from
 * [atPlayMs] (playing time).
 */
internal class Shown(
    val page: FullArtPage,
    val bornMs: Long,
    val atPlayMs: Long,
    val direction: Int,
    val fadeMs: Long = PAGE_FADE_MS,
)

/**
 * Full art's state, hoisted so Now Playing can hide its square art while the full art is out:
 * [grow] (0 the square, 1 the full width), the page on screen and the ones fading out under it,
 * and the song's clock, smoothed between the player's 250ms ticks so the pan never steps. Changes
 * only on the frame loop and gestures, both on the main thread.
 */
@Stable
internal class FullArtState {
    val grow = Animatable(0f)

    internal val shown = mutableStateListOf<Shown>()

    /** The frame clock: the art pans on it. */
    internal var frameMs by mutableLongStateOf(0L)

    /** Moves only while a page fades in: the blend redraws then, and is still otherwise. */
    internal var fadeMs by mutableLongStateOf(0L)

    /**
     * The page on screen is in hand: the art grows out only then, so the square never leaves a gap.
     * Cleared when full art closes ([close]), so a reopen waits for its own page; a page that fails
     * or is slow at opening gives way to the front ([tick]), so it is always reached.
     */
    var ready by mutableStateOf(false)
        private set

    /** When it last opened (frame time): the page it opened on has [FIRST_PAGE_GRACE_MS] from here. */
    private var openedMs = 0L

    /** Time spent playing (it stands still while paused): the pan's clock. */
    internal var playMs = 0L
    private var songMs = 0L
    private var lastFrameMs = 0L
    private var settleUntilMs = 0L
    private var segment = -1
    private var offset = 0
    private var turns = 0
    private var pending: FullArtPage? = null

    /** The last tick found nothing moving: the loop rested, so this tick comes a still tick later. */
    private var resting = false

    /** [pending] is a new song's front, or this song's new cover: it fades in over [songFadeMs]. */
    private var pendingIsNewSong = false

    /**
     * The selected transition owns the hand-over (the unification, rama «Transiciones de
     * carátulas 2»): while this holds, the tick keeps the LAST song's page on screen — no
     * promotion, no fade — because the overlay box draws both covers trading places above
     * it, with the very style, direction, curve and beat the mini player and the square art
     * play. [releaseHandOver] lets the canvas take the new front the instant the box comes
     * to rest, its final frame and the canvas's first one the same picture.
     */
    internal var handOverHold by mutableStateOf(false)
        private set

    /** Set from the layer on each composition: the song [pages] are of. */
    internal var song: Any? = null

    /** The song the page on screen was put there for: until [newSong], [pages] can be the next song's already. */
    private var songShown: Any? = null

    /**
     * A new song's front fades in over this many ms — the cover hand-over's own fixed duration,
     * passed in live by the screen (the hand-over's own 2 s, decoupled from any audio blend),
     * so the fullscreen art keeps the same beat as the mini player and the big art instead of its
     * own shorter, out-of-step one. The [SONG_FADE_MS] intrinsic default stands when the
     * hand-over is off.
     */
    internal var songFadeMs = SONG_FADE_MS
        private set

    /** Wakes a still frame loop ([awaitWake]) at once: a page is pending, or one just loaded. */
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private var reported = -1

    /** Set from the layer on each composition: what a page turned by hand turns through. */
    internal var pages: List<FullArtPage> = emptyList()
    internal var schedule: FullArtSchedule = fullArtSchedule(0L, 1)
    internal var loaded: Map<String, *> = emptyMap<String, Any>()

    /** The page on screen's index, told to [onPage] when it changes. */
    internal var onPage: (Int) -> Unit = {}

    private fun pageFor(segment: Int): FullArtPage? =
        if (pages.isEmpty()) null else pages[(schedule.pageAt(segment) + offset).mod(pages.size)]

    /** Opened on [start] (the page the square art was showing); the pages go on from there. */
    fun open(now: Long, position: Long, start: Int) {
        if (pages.isEmpty()) return
        songShown = song
        songMs = position
        lastFrameMs = now
        openedMs = now
        segment = schedule.segmentAt(position)
        // Reopened: the overlay that owned any hold left with the close (the layer drops it),
        // so no stale hold may freeze the pages this fresh session cycles through.
        handOverHold = false
        val first = start.coerceIn(0, pages.size - 1)
        // Fresh, it's unready already ([close]). Turned back on before it had shrunk away, it stays
        // ready only if this page is in hand: never the square hidden over a page not drawn.
        if (pages[first].key !in loaded) ready = false
        showFirst(first, now)
        // A loop resting between still ticks would see the page (and grow the art out) up to
        // STILL_TICK_MS later: reopened while paused, the pages are usually in hand already.
        wake()
    }

    /** [index] on screen at once, nothing under it, the pages going on from it. */
    private fun showFirst(index: Int, now: Long) {
        offset = (index - schedule.pageAt(segment.coerceAtLeast(0))).mod(pages.size)
        shown.clear()
        pending = null
        shown.add(Shown(pages[index], now - PAGE_FADE_MS, playMs, direction()))
    }

    /**
     * Full art gone: shrunk back into the square, or Now Playing off the top of the sheet. The next
     * open starts unready, so it waits for its own first page instead of growing over an empty one.
     */
    fun close() {
        ready = false
        shown.clear()
        pending = null
        handOverHold = false
        // The next open tells the square art its page again, whatever page this one ended on.
        reported = -1
    }

    /**
     * A new song: its front, faded to over the page the last one ended on, over [fadeMs].
     *
     * [hold] true and the canvas does not fade at all: the overlay box owns the hand-over
     * (the unification, rama «Transiciones de carátulas 2»), so the tick HOLDS the last
     * song's page until [releaseHandOver] — the selected transition draws both covers
     * trading places above it, the very same sweep every other surface plays, and the
     * plain fade stands only when the hand-over is off or the front never comes in.
     */
    fun newSong(now: Long, fadeMs: Long = SONG_FADE_MS, hold: Boolean = false) {
        songShown = song
        songFadeMs = fadeMs.coerceAtLeast(0L)
        songMs = 0L
        settleUntilMs = now + NEW_SONG_SETTLE_MS
        offset = 0
        pendingIsNewSong = true
        handOverHold = hold
        if (pages.isEmpty()) {
            // No pages yet (a Listen Together session just ended, or the song has no art): nothing to
            // fade to. The first tick that has pages finds segment -1 and takes this song's front.
            segment = -1
            pending = null
        } else {
            segment = 0
            pending = pageFor(0)
        }
        wake()
    }

    /** A page turned by hand ([step] 1 the next, -1 the one before): the pages go on from it. */
    fun turn(step: Int) {
        if (pages.size < 2) return
        val at = pages.indexOfFirst { it.key == shown.lastOrNull()?.page?.key }.coerceAtLeast(0)
        val next = (at + step).mod(pages.size)
        offset = (next - schedule.pageAt(segment.coerceAtLeast(0))).mod(pages.size)
        pending = pages[next]
        pendingIsNewSong = false
        wake()
    }

    /** Something for the frame loop to do now (a page pending or loaded): a still loop ticks at once. */
    fun wake() {
        wakeups.trySend(Unit)
    }

    /**
     * The still frame loop's pause between ticks: [ms], or less when [wake]d. A page turned by hand
     * (or a new song's front) then cuts in at once rather than up to [STILL_TICK_MS] later.
     */
    suspend fun awaitWake(ms: Long) {
        withTimeoutOrNull(ms) { wakeups.receive() }
    }

    /**
     * One frame: the clocks move, and the page the song has reached comes in once it's loaded.
     * Returns whether the art moves on from here (it pans while playing, a page fades in): the
     * frame loop ticks every frame only then.
     *
     * @param pans The art is up and pans: Full art pan isn't off and lyrics aren't over it. Playing
     *   without it, nothing moves but a page fading in.
     */
    fun tick(
        now: Long,
        position: Long,
        playing: Boolean,
        failed: Set<String>,
        still: Boolean,
        pans: Boolean = true,
    ): Boolean {
        // Resting, a step is a still tick long and real: the clocks keep up with a song playing with
        // nothing to pan. Not when the pan starts again from a rest (play resuming): most of that
        // step was paused, and a frame's step is all the pan may jump.
        val maxStep = if (still || (resting && !(playing && pans))) STILL_MAX_STEP_MS else MAX_STEP_MS
        val dt = if (lastFrameMs == 0L) 0L else (now - lastFrameMs).coerceIn(0L, maxStep)
        lastFrameMs = now
        if (playing) playMs += dt
        // The last song's position, still reported a moment after the change, is passed over.
        val believed = now >= settleUntilMs || position < NEW_SONG_START_MS
        songMs = when {
            !believed -> songMs + if (playing) dt else 0L
            playing -> (songMs + dt).let { if (abs(it - position) > RESYNC_MS) position else it }
            else -> position
        }
        if (pages.isEmpty()) return movesOn(now, still, playing, pans, fading = false)

        val at = schedule.segmentAt(songMs)
        if (at != segment) {
            // Still a new song's front when [newSong] came before its pages did.
            val newSongFront = segment == -1 && pendingIsNewSong
            segment = at
            pending = pageFor(at)
            pendingIsNewSong = newSongFront
        } else if (pending == null && song == songShown && shown.lastOrNull()?.let { top -> pages.none { it.key == top.page.key } } == true) {
            // The song on screen has another cover now (the listener chose one): not at its next turn, which can be 20 s away.
            pending = pageFor(at)
            pendingIsNewSong = true
        }
        // A page that can't load is passed over for the one after it.
        var skips = 0
        while (pending?.key in failed && skips < pages.size) {
            offset++
            skips++
            pending = pageFor(segment)
        }
        val next = pending
        if (next != null && next.key in loaded && !handOverHold) {
            pending = null
            val fade = if (pendingIsNewSong) songFadeMs else PAGE_FADE_MS
            pendingIsNewSong = false
            val current = shown.lastOrNull()
            if (current == null || current.page.key != next.key) {
                shown.add(Shown(next, if (still) now - fade else now, playMs, direction(), fade))
                while (shown.size > MAX_SHOWN) shown.removeAt(0)
            }
        }
        // Not out yet, the page it opened on failed, or isn't in hand FIRST_PAGE_GRACE_MS after
        // opening: it opens on the front instead (or the first page after it that hasn't failed),
        // so the art always comes out. Every page failed, the square art stays.
        val opening = shown.lastOrNull()
        if (!ready && opening != null && opening.page.key !in loaded &&
            (opening.page.key in failed || now - openedMs >= FIRST_PAGE_GRACE_MS)
        ) {
            val standIn = pages.indexOfFirst { it.key !in failed }
            if (standIn >= 0 && pages[standIn].key != opening.page.key) showFirst(standIn, now)
        }
        val top = shown.lastOrNull()
        if (!ready && top != null && top.page.key in loaded) {
            ready = true
            fadeMs = now
        }
        val fading = top != null && now - top.bornMs < top.fadeMs
        if (fading) fadeMs = now
        // Pages fully covered by the one fading in over them are let go.
        if (top != null && shown.size > 1 && now - top.bornMs >= top.fadeMs) {
            shown.removeRange(0, shown.size - 1)
            fadeMs = now
        }
        val index = pages.indexOfFirst { it.key == top?.page?.key }
        if (index >= 0 && index != reported) {
            reported = index
            onPage(index)
        }
        return movesOn(now, still, playing, pans, fading)
    }

    /**
     * Moves the frame clock, which the art is drawn on, when the art moves this frame, and says
     * whether it does. Still, it neither pans nor fades; paused, or playing with nothing to pan
     * ([pans] false), only a page fading in moves. Otherwise nothing is redrawn per tick (a cut, or
     * the covered pages let go after a fade, redraws by itself): a paused Now Playing drew every
     * frame for nothing, and so did one playing with the pan off or lyrics up.
     */
    private fun movesOn(now: Long, still: Boolean, playing: Boolean, pans: Boolean, fading: Boolean): Boolean {
        val moving = !still && ((playing && pans) || fading)
        if (moving) frameMs = now
        resting = !moving
        return moving
    }

    /** The pan's side, alternating page to page. */
    private fun direction(): Int = if (turns++ % 2 == 0) 1 else -1

    /** The pan's side for the NEXT page put on screen, without spending the turn. */
    internal fun peekPanDirection(): Int = if (turns % 2 == 0) 1 else -1

    /**
     * The overlay box has come to rest: the canvas takes the new song's front AT ONCE — born
     * fully landed, its pan's clock starting now — so its first frame after the hand-over is
     * the very frame the box ended on, and the overlay leaves without a seam. A pending page
     * still loading promotes the ordinary way once it lands, with the plain fade.
     */
    fun releaseHandOver(now: Long) {
        if (!handOverHold) return
        handOverHold = false
        val next = pending
        if (next != null && next.key in loaded) {
            pending = null
            val fade = if (pendingIsNewSong) songFadeMs else PAGE_FADE_MS
            pendingIsNewSong = false
            val current = shown.lastOrNull()
            if (current == null || current.page.key != next.key) {
                shown.add(Shown(next, now - fade.coerceAtLeast(1L), playMs, direction(), fade))
                while (shown.size > MAX_SHOWN) shown.removeAt(0)
                fadeMs = now
            }
        }
        wake()
    }
}

@Composable
internal fun rememberFullArtState(): FullArtState = remember { FullArtState() }

/**
 * Where full art's grow heads: 1 out of the square, 0 back into it, null held where it is. Out only
 * once the page on screen is in hand ([FullArtState.ready]), so the square never leaves a gap; back
 * in (turned off, or Now Playing leaving the top of the sheet) at any time.
 */
internal fun fullArtGrowTo(target: Boolean, visible: Boolean, ready: Boolean): Float? = when {
    !visible -> 0f
    target && !ready -> null
    target -> 1f
    else -> 0f
}

/**
 * Now Playing's colours while full art is out: the dark theme's, whatever the app's, since the
 * controls sit on the art's darkened blend, wearing the song's accent as the rest of the app does
 * (it used to be the literal dark scheme, so full art turned the accents back to the idle colour).
 * Always composed (with [on] false it passes the theme through) so turning full art on or off never
 * rebuilds the screen under it.
 */
@Composable
internal fun FullArtTheme(on: Boolean, content: @Composable () -> Unit) {
    val dark = com.stash.core.ui.ambient.rememberDarkAccentScheme(StashDarkColorScheme)
    val scheme = if (on) dark else MaterialTheme.colorScheme
    CompositionLocalProvider(
        LocalIsDarkTheme provides (on || LocalIsDarkTheme.current),
        LocalStashColors provides (if (on) StashExtendedColorsDark else LocalStashColors.current),
    ) {
        MaterialTheme(colorScheme = scheme, typography = MaterialTheme.typography, shapes = MaterialTheme.shapes) { TvHighlight(content) }
    }
}

/**
 * Full art: Now Playing's art across the whole width and down behind the controls, the album's
 * pages taking turns as the song plays ([fullArtSchedule]), each panning slowly across what its
 * crop hides ([panCrop]) with a long crossfade between them. The art melts at its foot into a
 * blend of the same page, blurred and darkened, which runs to the bottom under the controls. It
 * grows out of the square art when turned on (and when Now Playing opens with it on) and shrinks
 * back into it when turned off.
 *
 * Drawn behind Now Playing's controls, which stay as they are, in white.
 *
 * A track change with the art out plays the SELECTED transition (the unification, rama
 * «Transiciones de carátulas 2»): the same style, direction, curve and duration the mini
 * player and the square art run, over the canvas — which holds the last song's page still
 * until the sweep settles, then takes the new front at once, the overlay's final frame and
 * the canvas's first one the same picture. Chained changes carry the sweep on without a
 * restart, and a change back home retracts it — the very behaviour every other surface has.
 *
 * The blend — the «Mezcla de portada completa» — is not a follower anymore: the transition
 * is **background-driven** (v4, rama «Transiciones de carátulas 2»). One long-lived
 * hand-over box serves the whole art session, and its ONE progress and direction —
 * published through [CaratulasSweepSync] — carry the cover and the background together:
 * the blend draws its resting stack and reveals the arriving page over it on that shared
 * beat, through the very windows the cover reveals through when the style is a compuesto
 * (Corner reveal, Mosaic, blinds...), so the background wipes in perfect lockstep — never
 * ahead of the cover, never behind, no hard cut at the settle, no flash of the track it
 * left on a retract. Both ends are jump-free by construction: at progress 0 the blend
 * draws exactly the resting picture, and at 1 exactly what the canvas takes over.
 * *Color sólido* interpolates its base color continuously — the arriving color composites
 * over the stack on a smooth curve — with a clean gradient at the cover's lower edge;
 * *Arte difuminado* cross-dissolves its blur and tint on the same curve, with a subtle,
 * transition-only scrim for the controls in the APK B build only. With the master off
 * there is no sweep and no blend animation either: the front changes directly, on the
 * art's own intrinsic crossfade, as it always did.
 *
 * @param active Full art is on.
 * @param visible Now Playing is settled at the top of the sheet: drawn only then.
 * @param artShown The art is up, not lyrics. With lyrics up only the blend stays, under them,
 *   so opening and closing lyrics never snaps the screen back to the square art.
 * @param running Now Playing is in sight: the pan's frame loop runs only then.
 * @param pages The front, then the back and the pages inside, those that are known.
 * @param startPage The page the square art shows: full art opens on it.
 * @param cycle Settings' Cycle album art: off, the pages don't turn by themselves (a swipe still turns them).
 * @param trackKey The playing song: a new one starts on its front.
 * @param origin The square art in window coordinates: full art grows from it and back into it.
 * @param originCornerPx The square art's corner radius.
 * @param onPage Told the index of the page on screen when it changes.
 * @param zoom How close the art shows the album: a square cover this many screen widths across.
 * @param panDpPerS How fast a page pans across what its crop hides; 0 holds it still, centred.
 * @param solidBlend The blend is a color from each page's bottom edge, not the page blurred.
 * @param transition The selected cover transition for the expanded art's hand-over: a track
 *   change with the art out plays THIS sweep — the very one the mini player and the square
 *   art run. Null (the hand-over off, or the surface not fed one) keeps the intrinsic
 *   crossfade the art always had.
 * @param topText The top row carries small type, not only icons (a session's station name and LIVE
 *   line): the shade under it is the deeper one ([topShade]).
 */
@Composable
internal fun FullArtLayer(
    state: FullArtState,
    active: Boolean,
    visible: Boolean,
    artShown: Boolean,
    running: Boolean,
    pages: List<FullArtPage>,
    startPage: Int,
    cycle: Boolean,
    trackKey: Any?,
    positionMs: () -> Long,
    durationMs: Long,
    isPlaying: Boolean,
    origin: () -> Rect?,
    originCornerPx: Float,
    onPage: (Int) -> Unit,
    zoom: Float,
    panDpPerS: Float,
    solidBlend: Boolean,
    /** A new song's front fades in over this — null (the default) reads [LocalCaratulasSongFadeMs], provided at the app's root with the hand-over's resolved duration. */
    songFadeMs: Long? = null,
    /** The selected cover transition the expanded art plays on a track change — the same sweep every surface runs. Null keeps the intrinsic crossfade. */
    transition: CaratulasTransition? = null,
    modifier: Modifier = Modifier,
    topText: Boolean = false,
) {
    // Growing out and the art's fade are one-shot transitions: they snap only with "Remove
    // animations". The cycle (the frame loop, pans and page fades) is a loop: it also stands still
    // under Battery Saver.
    val reducedMotion = rememberNpReducedMotion()
    val loopsStill = rememberNpLoopsStill()
    val target = active && visible && pages.isNotEmpty()
    LaunchedEffect(target, visible, reducedMotion, state.ready) {
        // Held (null) until its first page is in hand.
        val to = fullArtGrowTo(target, visible, state.ready) ?: return@LaunchedEffect
        // Leaving the top of the sheet (or for lyrics): the square takes the art back at once.
        if (!visible || reducedMotion) {
            state.grow.snapTo(to)
        } else {
            state.grow.animateTo(to, tween(GROW_MS, easing = FastOutSlowInEasing))
        }
    }
    val artAlpha = remember { Animatable(if (artShown) 1f else 0f) }
    LaunchedEffect(artShown, reducedMotion) {
        val to = if (artShown) 1f else 0f
        if (reducedMotion) artAlpha.snapTo(to) else artAlpha.animateTo(to, tween(if (artShown) ART_IN_MS else ART_OUT_MS))
    }
    if (!target && state.grow.value == 0f) return
    // Leaving (shrunk back into the square, or Now Playing off the top of the sheet): the next open
    // starts unready, so it never grows over a page not yet in hand.
    DisposableEffect(state) { onDispose { state.close() } }

    val schedule = remember(durationMs, pages.size, cycle) { fullArtSchedule(durationMs, pages.size, cycle) }
    val loaded = remember { mutableStateMapOf<String, LoadedPage>() }
    val failed = remember { mutableStateMapOf<String, Boolean>() }
    val currentOnPage by rememberUpdatedState(onPage)
    SideEffect {
        state.pages = pages
        state.song = trackKey
        state.schedule = schedule
        state.loaded = loaded
        state.onPage = { currentOnPage(it) }
    }
    val currentPosition by rememberUpdatedState(positionMs)
    val currentPlaying by rememberUpdatedState(isPlaying)
    val currentStart by rememberUpdatedState(startPage)
    // The open waits a frame: by then the song (and its pages) may have changed.
    val currentPages by rememberUpdatedState(pages)
    val currentTrack by rememberUpdatedState(trackKey)
    val currentSchedule by rememberUpdatedState(schedule)
    // Nothing to pan with Full art pan off, or with lyrics up over the (invisible) art.
    val pans = panDpPerS > 0f && artShown
    val currentPans by rememberUpdatedState(pans)

    // The fullscreen art's new-song hand-over: the caller's own beat, or the app-root local's —
    // the hand-over's resolved duration (the same one the mini player and the big art keep)
    // while it plays, and the art's own intrinsic 300 ms crossfade when it does not.
    val songFade = songFadeMs ?: LocalCaratulasSongFadeMs.current
    // Another song: with the unified system on and the art out, the SELECTED transition owns
    // the hand-over (the unification, rama «Transiciones de carátulas 2») — the canvas HOLDS
    // the last song's page under the sweep and takes the new front the instant it rests.
    // Otherwise the front simply fades in over the page the last song ended on, as it always
    // did.
    var lastTrack by remember { mutableStateOf(trackKey) }
    // The sweep's target (v4, background-driven): the newest song whose front page is in
    // hand. ONE long-lived hand-over box serves the whole art session — its target advances
    // only once the arriving front's bitmap is there, so the sweep never starts over a page
    // it cannot draw, and nothing is composed per change: no (from, to) pair to replace
    // mid-flight, no box to dispose and recompose, no late overlay for the background to
    // chase. The box's own debounce, chaining, retract and direction logic carries every
    // change; the canvas below holds the last song's page until the sweep rests.
    var sweepTarget by remember { mutableStateOf<Any?>(trackKey) }
    // The front page each swept-to song showed, KEPT for the sweep (v4): the arriving side
    // — the blend below, and the overlay's front face — resolves by the SWEEP's own
    // arriving song ([CaratulasSweepSync.arriving], or the key it just settled on), even
    // mid-retract, when `pages` already belong to the earlier song and its loader left
    // [loaded]. The last [SWEEP_FRONTS_KEPT] arms stay; older ones let go, and a resolution
    // that finds nothing draws nothing — the canvas's own picture stands in beneath.
    val sweepFrontPages = remember { mutableStateMapOf<Any?, LoadedPage>() }
    val sweepFrontOrder = remember { ArrayDeque<Any?>() }
    fun armSweepFront(song: Any?, page: LoadedPage) {
        sweepFrontOrder.remove(song)
        sweepFrontOrder.addLast(song)
        sweepFrontPages[song] = page
        while (sweepFrontOrder.size > SWEEP_FRONTS_KEPT) {
            sweepFrontOrder.removeFirstOrNull()?.let { sweepFrontPages.remove(it) }
        }
    }
    // The sweep has come to rest: the key it settled on, held for the frame or two until the
    // canvas takes the settled cover over. The blend reads it to hold the sweep's landing —
    // full when it settled on the arriving song, none when it retracted home — and the
    // overlay stays drawn through the hand-back, its final frame and the canvas's first one
    // the same picture.
    var settleOn by remember { mutableStateOf<Any?>(null) }
    var settlePending by remember { mutableStateOf(false) }
    // The key the box was settled on before this sweep, and whether the sweep that just
    // rested came back HOME to it (a skip back mid-flight): a home retract's hand-back
    // needs no overlay — the canvas beneath never left the right page and the release is a
    // no-op — so the layer goes dark at once instead of holding a frame.
    var boxSettledOn by remember { mutableStateOf<Any?>(sweepTarget) }
    var settleHome by remember { mutableStateOf(false) }
    // The ONE shared source of the sweep's progress and direction (the blend integration,
    // rama «Transiciones de carátulas 2»): the hand-over box publishes its own live tween
    // here, and the blend above plays the very same beat — one clock for the cover and the
    // background, nothing to drift apart, no second hand-off to wait for.
    val blendSweep = remember { CaratulasSweepSync() }
    // The blend's own path for the compuesto windows: the background reveals through the
    // very geometry the cover reveals through, on the same progress and direction.
    val blendPath = remember { Path() }
    // The blend's mask path (the z-index round, v5): the rounded stage the erase follows —
    // its own Path, so it can never share state with the windows'.
    val blendMaskPath = remember { Path() }

    // Opened (or reopened with the sheet): the page the square art was showing.
    LaunchedEffect(target) {
        if (target) {
            val now = withFrameMillis { it }
            state.pages = currentPages
            state.song = currentTrack
            state.schedule = currentSchedule
            state.open(now, currentPosition(), currentStart)
            // The sweep starts out settled on the song the art opened on: its front is what
            // the blend and the faces resolve for it, whenever it already is in hand.
            currentPages.firstOrNull()?.let { front ->
                val page = loaded[front.key]
                if (page != null) armSweepFront(currentTrack, page)
            }
        } else {
            // Closing (or leaving the top of the sheet): no overlay outlives the art — the hold
            // left with the pages it was holding ([FullArtState.close]), and the box with it.
            settleOn = null
            settlePending = false
        }
    }
    LaunchedEffect(trackKey, songFade, transition, artShown) {
        if (trackKey != lastTrack) {
            lastTrack = trackKey
            val out = artShown && state.ready && state.grow.value >= 1f && pages.isNotEmpty()
            if (transition != null && out) {
                // A settle still pending when the next change lands: the canvas takes THAT
                // settled cover first, synchronously, so the hold the new song is about to
                // place stands on the page the sweep actually ended on — never under it.
                if (settlePending) {
                    state.releaseHandOver(withFrameMillis { it })
                    settlePending = false
                    settleOn = null
                }
                // The canvas holds the last song's page while the sweep plays.
                state.newSong(withFrameMillis { it }, songFade, hold = true)
                // The arriving front's bitmap in hand before the target advances, so the
                // sweep never reveals a page it cannot draw: the square art just showed
                // this very cover, so it is nearly always already in memory. A page that
                // fails — or never lands — releases the hold with no sweep, and the plain
                // fade stands.
                val front = pages.first()
                var armed = false
                try {
                    val inHand = withTimeoutOrNull(FRONT_WAIT_MS) {
                        snapshotFlow { loaded[front.key] != null || front.key in failed }.first { it }
                    }
                    val page = if (inHand == null || front.key in failed) null else loaded[front.key]
                    if (page == null) {
                        state.releaseHandOver(withFrameMillis { it })
                    } else {
                        // The ONE box sweeps to the new song — the blend and the faces follow
                        // through the sync, on the very same beat, through the very same windows.
                        armSweepFront(trackKey, page)
                        sweepTarget = trackKey
                        armed = true
                    }
                } finally {
                    // Cancelled mid-wait (another change, lyrics, the layer leaving): the hold
                    // this change placed finds no sweep of its own — release it, or the canvas
                    // would hold the last song's page with nothing ever coming.
                    if (!armed && state.handOverHold) state.releaseHandOver(state.frameMs)
                }
            } else {
                state.newSong(withFrameMillis { it }, songFade)
            }
        }
    }
    LaunchedEffect(settleOn) {
        if (settlePending) {
            state.releaseHandOver(withFrameMillis { it })
            settlePending = false
            settleOn = null
        }
    }
    // The frame loop: while it's out and in sight. It ticks every frame only while the art moves
    // (a pan while playing, a page fading in). Otherwise (motion still, paused, or nothing to pan)
    // every STILL_TICK_MS: the pages only cut, so nothing needs the display's refresh rate.
    LaunchedEffect(running, loopsStill) {
        if (!running) return@LaunchedEffect
        while (true) {
            val moving = withFrameMillis { now ->
                state.tick(now, currentPosition(), currentPlaying, failed.keys, loopsStill, currentPans)
            }
            if (!moving) state.awaitWake(STILL_TICK_MS)
        }
    }
    // The pan starting again (play resuming, the pan turned back on, lyrics closed): a loop waiting
    // out a still tick picks it up at once.
    LaunchedEffect(isPlaying, pans) {
        if (isPlaying && pans) state.wake()
    }

    // The pages in hand: those on screen, the front and the back, and the page after the one up
    // (the pages go in order). A page leaving is let go; Coil keeps its own copy while memory allows.
    val onScreen = state.shown.toList()
    val wanted = remember(pages, onScreen) {
        val at = pages.indexOfFirst { it.key == onScreen.lastOrNull()?.page?.key }
        val next = if (at >= 0 && pages.isNotEmpty()) pages[(at + 1) % pages.size] else null
        (onScreen.map { it.page } + pages.take(2) + listOfNotNull(next)).distinctBy { it.key }
    }
    wanted.forEach { page ->
        key(page.key) {
            PageLoader(
                page,
                onLoaded = { loaded[page.key] = it; state.wake() },
                onFailed = { failed[page.key] = true; state.wake() },
            )
            DisposableEffect(page.key) { onDispose { loaded.remove(page.key) } }
        }
    }

    LightStatusBarIcons(on = state.grow.value > 0.5f)

    var layerOrigin by remember { mutableStateOf(Offset.Zero) }
    val panSpeedPx = with(LocalDensity.current) { panDpPerS.dp.toPx() }
    val blur = with(LocalDensity.current) { BLEND_BLUR.toPx() }
    val topPage = state.shown.lastOrNull()?.page

    Box(
        modifier = modifier
            .fillMaxSize()
            .onGloballyPositioned { layerOrigin = it.positionInWindow() },
    ) {
        // The art: from the square to the full width. Its foot no longer fades here — the
        // blend ABOVE it (the z-index round, v5) erases itself exactly where the art's own
        // coverage lives, so the melt reads the same as it always did while no sharp layer
        // can ever paint over the background.
        val artDescription = topPage?.description ?: stringResource(R.string.np_cd_album_art)
        val nextPageLabel = stringResource(R.string.np_a11y_next_page)
        val prevPageLabel = stringResource(R.string.np_a11y_prev_page)
        Spacer(
            modifier = Modifier
                .fillMaxSize()
                .semantics {
                    contentDescription = artDescription
                    if (pages.size > 1) {
                        customActions = listOf(
                            CustomAccessibilityAction(nextPageLabel) { state.turn(1); true },
                            CustomAccessibilityAction(prevPageLabel) { state.turn(-1); true },
                        )
                    }
                }
                .graphicsLayer { alpha = artAlpha.value }
                .drawBehind {
                    val t = state.grow.value
                    val (full, extraZoom) = fullArtBox(size.width, size.height, zoom)
                    val from = origin()?.translate(-layerOrigin) ?: full
                    val stage = lerpRect(from, full, t)
                    val corner = originCornerPx * (1f - t)
                    val now = state.frameMs
                    val clip = Path().apply { addRoundRect(RoundRect(stage, CornerRadius(corner))) }
                    clipPath(clip) {
                        state.shown.forEachIndexed { index, shown ->
                            val page = loaded[shown.page.key] ?: return@forEachIndexed
                            val alpha = fadeAlpha(index, now, shown, loopsStill)
                            if (alpha <= 0f) return@forEachIndexed
                            val w = page.image.width.toFloat()
                            val h = page.image.height.toFloat()
                            val square = coverCrop(w, h, from.width, from.height).translate(from.topLeft)
                            val panned = panCrop(
                                w, h, full.width, full.height,
                                elapsedS = if (loopsStill) 0f else (state.playMs - shown.atPlayMs) / 1000f,
                                direction = shown.direction,
                                holdS = state.schedule.holdMs / 1000f,
                                speedPxPerS = if (loopsStill) 0f else panSpeedPx,
                                zoom = extraZoom,
                            )
                            drawPage(page.image, lerpRect(square, panned, t), alpha)
                        }
                    }
                },
        )

        // The hand-over's own layer (v4, background-driven, rama «Transiciones de carátulas
        // 2»): ONE long-lived [CaratulasTransitionBox] serves the whole art session — the
        // very same component the mini player and the square art run, one style, one
        // direction, one curve, one beat — with [sweepTarget] as its target, so every
        // change, chain and retract flows through the box's own debounce and memory and
        // nothing is ever recomposed mid-flight. At rest the layer is transparent and the
        // canvas beneath is the whole picture; the sweep's first frame (arriving published)
        // and the hand-back after the settle draw the same picture the canvas holds, so the
        // layer's coming and going never shows. The leaving face keeps its pan's live clock
        // (the canvas's own math, read here), and the arriving face starts its pan exactly
        // where the canvas will take it up — never a seam, never a tirón.
        if (transition != null) {
            // The queue place the art opened on — the track key carries it — so the box's
            // FIRST sweep resolves its direction the way a long-lived surface would.
            val settledQueueIndex = (sweepTarget as? Pair<*, *>)?.second as? Int
            // The sweep's layer leaving without resting — the master switched off mid-flight —
            // means no onSettled will ever come: whatever hold the running sweep placed is
            // released here, so the canvas is never left frozen on a page whose song is gone
            // (the art CLOSING needs no such rescue: [FullArtState.close] clears the hold).
            DisposableEffect(Unit) {
                onDispose {
                    if (state.handOverHold) state.releaseHandOver(state.frameMs)
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        // Drawn only while a sweep runs or a NON-HOME settle waits for its
                        // hand-back: at rest the canvas beneath is the whole picture (its own
                        // final frame and the box's are one), so the layer costs nothing and
                        // can never double-paint the still art. A retract that came home goes
                        // dark at once — the canvas never left the page it lands on. The
                        // faces need no foot melt of their own any more (v5): the blend above
                        // erases over the resting melt line, so a face crossing the lower
                        // screen passes UNDER the background and can never show raw art over
                        // the controls.
                        alpha = artAlpha.value * state.grow.value *
                            if (blendSweep.arriving != null || (settlePending && !settleHome)) 1f else 0f
                    },
            ) {
                CaratulasTransitionBox(
                    target = sweepTarget,
                    transition = transition,
                    durationMs = songFade,
                    // Only the box's FIRST composition reads these: the art session's opening
                    // song and its queue place. From there the box owns its settled state.
                    settledKey = sweepTarget,
                    settledQueueIndex = settledQueueIndex,
                    active = true,
                    // The blend rides this very box's own progress and direction (the
                    // integration): the sync it publishes is the one clock both draw on.
                    sync = blendSweep,
                    onSettled = { settled ->
                        // Home is a sweep that came back to the cover it left — the canvas
                        // beneath is already the landing, and the release ahead is a no-op.
                        val home = settled != null && settled == boxSettledOn
                        boxSettledOn = settled
                        settleOn = settled
                        settleHome = home
                        settlePending = true
                    },
                ) { faceKey ->
                    // The sweep's front side: the cover it is revealing — or, through the
                    // hand-back, the one it just landed on. The faces take their roles from
                    // THIS, never from the current song: a skip back home leaves the sweep
                    // revealing the song it was LEAVING, whose front left `pages` with the
                    // change and stays only in the arms.
                    val frontKey = blendSweep.arriving ?: settleOn
                    FullArtHandOverFace(
                        key = faceKey,
                        frontKey = frontKey,
                        front = sweepFrontPages[frontKey],
                        state = state,
                        loaded = loaded,
                        zoom = zoom,
                        panSpeedPx = panSpeedPx,
                        still = loopsStill,
                    )
                }
            }
        }

        // The blend — the background the art melts into under the controls (Settings >
        // Appearance > Full art blend: the page stretched from a tiny copy and softened, or
        // the color of its bottom edge) — now the TOPMOST of the art layers (the z-index
        // round, v5, rama «Transiciones de carátulas 2»): it rides ABOVE the canvas and the
        // sweep's faces, erased exactly where the resting art's own coverage lives — the
        // complement of the melt the canvas used to paint over it, clip for clip and stop
        // for stop — so the resting picture is the same as it always was, and NO sharp layer
        // can ever draw over the background: a pushed, sliding or swinging face passes UNDER
        // the blend and only ever surfaces inside the art's own bounds. Sin excepción —
        // normal playback, skips forward and back, automatic transitions alike.
        //
        // And the background plays the very SAME animation the cover plays (the sync, v5):
        // its two sides — the stack the canvas is holding (the leaving background) and the
        // arriving page's blend — ride the very [faceGeometry] the sharp faces ride, on the
        // very same progress and direction the box publishes: a push pushes the background,
        // a 3D swing turns it, a fade dissolves it, and a compuesto reveals it through the
        // same [drawCompoundWindows] — one function, one clock, one geometry, nothing to
        // drift apart. The washes (Color sólido's foot gradient and the APK B scrim) still
        // ride their own bump, zero at both ends; the erase mask goes LAST, so the
        // background's own animation stays under the resting melt line while it plays.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    alpha = state.grow.value
                    // Offscreen: the erase mask below composites against THIS layer's own
                    // content only — never against the art it covers.
                    compositingStrategy = CompositingStrategy.Offscreen
                }
                .drawWithContent {
                    drawContent()
                    drawBlendWashes(
                        sweep = blendSweep,
                        transition = transition,
                        settledKey = settleOn,
                        target = sweepTarget,
                        fronts = sweepFrontPages,
                        solidBlend = solidBlend,
                    )
                    // The erase mask: the complement of the art's coverage, on the very
                    // stage the canvas draws in — whole over the stage above the melt line,
                    // easing to the art's own (1 - grow) at the foot's end, clipped to the
                    // same rounded stage, scaled by the art's own fade (the lyrics) so the
                    // art's absence hands the whole screen back to the background. Where
                    // the mask keeps the blend, NOTHING under it can show: that is the
                    // z-index rule, enforced in the drawing itself.
                    val t = state.grow.value
                    val (full, _) = fullArtBox(size.width, size.height, zoom)
                    val from = origin()?.translate(-layerOrigin) ?: full
                    val stage = lerpRect(from, full, t)
                    blendMaskPath.rewind()
                    blendMaskPath.addRoundRect(RoundRect(stage, CornerRadius(originCornerPx * (1f - t))))
                    clipPath(blendMaskPath) {
                        drawRect(
                            brush = Brush.verticalGradient(
                                0f to Color.Black.copy(alpha = artAlpha.value),
                                ART_FADE_FROM to Color.Black.copy(alpha = artAlpha.value),
                                1f to Color.Black.copy(alpha = artAlpha.value * (1f - t)),
                                startY = stage.top,
                                endY = stage.bottom,
                            ),
                            topLeft = stage.topLeft,
                            size = stage.size,
                            blendMode = BlendMode.DstOut,
                        )
                    }
                },
        ) {
            // The leaving side: the canvas's own stack — the held pages at their live fade
            // alphas, exactly the resting picture — riding the outgoing geometry while a
            // sweep runs. faceGeometry is the identity at progress 0 on every family, so at
            // rest this side simply IS the blend as it always drew; the compuestos never
            // move it (their reveal draws over it through the windows).
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer {
                        if (transition != null && transition.family != CaratulasFamily.COMPUESTOS) {
                            faceGeometry(
                                this, transition, blendSweep.forward,
                                outgoing = true,
                                p = blendSweep.blendProgress(settleOn, sweepTarget),
                            )
                        }
                        // The blend's own softness stays the blend's: whatever effect a fade
                        // family put on the scope, the layer keeps ITS blur — the background
                        // never changes texture mid-sweep.
                        renderEffect = if (!solidBlend && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            BlurEffect(blur, blur, TileMode.Clamp)
                        } else {
                            null
                        }
                    }
                    .drawBehind {
                        val now = state.fadeMs
                        state.shown.forEachIndexed { index, shown ->
                            val page = loaded[shown.page.key] ?: return@forEachIndexed
                            val alpha = fadeAlpha(index, now, shown, loopsStill)
                            if (alpha <= 0f) return@forEachIndexed
                            if (solidBlend) {
                                drawRect(page.solid, alpha = alpha)
                            } else {
                                val crop = coverCrop(page.small.width.toFloat(), page.small.height.toFloat(), size.width, size.height)
                                drawPage(page.small, crop, alpha)
                            }
                        }
                    },
            )
            // The arriving side: the sweep's own cover — resolved by the SWEEP's arriving
            // song, even mid-retract, or the end it just settled on — drawn only while a
            // sweep runs or a NON-HOME settle waits for its hand-back. A compuesto reveals
            // it through the very windows the cover reveals through; every other family
            // rides the arriving face's own geometry: EXACTLY the animation the sharp side
            // plays, on the same beat.
            val arrivingKey = blendArrivingKey(blendSweep.arriving, settleOn, sweepTarget)
            val arrivingPage = arrivingKey?.let { sweepFrontPages[it] }
            val blendTransition = transition
            val blendPage = arrivingPage
            if (blendTransition != null && blendPage != null &&
                (blendSweep.arriving != null || (settlePending && !settleHome))
            ) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .graphicsLayer {
                            if (blendTransition.family != CaratulasFamily.COMPUESTOS) {
                                faceGeometry(
                                    this, blendTransition, blendSweep.forward,
                                    outgoing = false,
                                    p = blendSweep.blendProgress(settleOn, sweepTarget),
                                )
                            }
                            renderEffect = if (!solidBlend && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                BlurEffect(blur, blur, TileMode.Clamp)
                            } else {
                                null
                            }
                        }
                        .drawBehind {
                            val p = blendSweep.blendProgress(settleOn, sweepTarget).coerceIn(0f, 1f)
                            if (blendTransition.family == CaratulasFamily.COMPUESTOS) {
                                drawCompoundWindows(blendTransition, p, blendSweep.forward, blendPath) {
                                    drawBlendPage(blendPage, solidBlend)
                                }
                            } else {
                                drawBlendPage(blendPage, solidBlend)
                            }
                        },
                )
            }
        }

        // Shade: at the top under the top row, and from the art's middle down under the controls,
        // so white type reads on a white page. Deeper under a top row of small type ([topText]).
        val shadeDensity = LocalDensity.current
        val statusBarDp = with(shadeDensity) { WindowInsets.statusBars.getTop(this).toDp().value }
        val shade = remember(statusBarDp, topText, shadeDensity.fontScale) { topShade(statusBarDp, topText, shadeDensity.fontScale) }
        val topBrush = remember(shade) {
            Brush.verticalGradient(*shade.stops.map { (at, dark) -> at to Color.Black.copy(alpha = dark) }.toTypedArray())
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(shade.heightDp.dp)
                .graphicsLayer { alpha = state.grow.value }
                .background(topBrush),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = state.grow.value }
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.3f to Color.Transparent,
                        0.55f to Color.Black.copy(alpha = 0.5f),
                        1f to Color.Black.copy(alpha = 0.72f),
                    ),
                ),
        )

        // Discogs' API terms: "Data provided by Discogs." directly next to its data, linked to its
        // page there (the exact words are theirs). Quiet, so it sits in the art. A page still fading out
        // under the next one shows its picture too, so its credit stays until it is covered.
        val discogs = discogsOnScreen(state.shown)
        if (discogs != null) {
            val uriHandler = LocalUriHandler.current
            Text(
                text = stringResource(R.string.np_discogs_credit),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.5f),
                modifier = Modifier
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(start = 24.dp, top = 60.dp)
                    .graphicsLayer { alpha = state.grow.value * artAlpha.value }
                    .tvFocusRingAround()
                    .clickable(enabled = artShown) { runCatching { uriHandler.openUri(discogs) } },
            )
        }
    }
}

/**
 * Where full art's art sits in Now Playing's art slot: a sideways swipe there turns the page (the
 * pages go on from it). Stands in for the square art's own gestures while full art is out.
 */
@Composable
internal fun FullArtSwipe(state: FullArtState, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(state) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var moved = Offset.Zero
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        moved = change.position - down.position
                        if (abs(moved.x) > viewConfiguration.touchSlop && abs(moved.x) > abs(moved.y)) change.consume()
                        if (!change.pressed) break
                    }
                    if (abs(moved.x) > viewConfiguration.touchSlop * 2 && abs(moved.x) > abs(moved.y)) {
                        state.turn(if (moved.x < 0) 1 else -1)
                    }
                }
            },
    )
}

/** The Discogs page the credit links to: the newest on screen with a picture from there, else null. */
internal fun discogsOnScreen(shown: List<Shown>): String? = shown.lastOrNull { it.page.discogsPage != null }?.page?.discogsPage

private fun fadeAlpha(index: Int, now: Long, shown: Shown, still: Boolean): Float {
    if (index == 0 || still) return 1f
    val t = ((now - shown.bornMs).toFloat() / shown.fadeMs).coerceIn(0f, 1f)
    // A new song's front lands fast and settles (ease-out); pages taking turns breathe in and out.
    return if (shown.fadeMs < PAGE_FADE_MS) 1f - (1f - t) * (1f - t) * (1f - t) else easeInOutSine(t)
}

/**
 * The transition-only bump the blend's scrims and washes ride: zero at either end of the sweep,
 * one at its middle — so every wash the integration adds is exactly ABSENT where the canvas's
 * own resting blend takes over, and no seam can open at the hand-off.
 */
internal fun blendSweepBump(p: Float): Float = (4f * p * (1f - p)).coerceIn(0f, 1f)

/**
 * The key the blend's arriving side resolves for (v5, rama «Transiciones de carátulas 2»):
 * the SWEEP's own arriving song — even mid-retract, when the canvas's pages already belong
 * to the earlier one — or, in the frame or two between the box resting and the canvas taking
 * the settled cover over, the end the sweep landed on, held only when that end IS the target
 * (a retract that came home hands the picture straight back to the stack beneath). Null
 * when nothing resolves: the leaving side alone stands as the whole picture, and the
 * background never invents a cover it cannot draw.
 */
internal fun blendArrivingKey(arriving: Any?, settledKey: Any?, target: Any?): Any? {
    val landing = if (settledKey != null && settledKey == target) target else null
    return arriving ?: landing
}

/**
 * The blend's keep-alpha at [at] — a fraction of the stage's height — (the z-index round,
 * v5): the EXACT complement of the art's coverage there. The art is whole above the melt
 * line and eases to its own (1 - [grow]) at the foot's end — the very profile the canvas's
 * old foot fade painted — so the blend, now ABOVE the art, keeps 1 - artAlpha·A everywhere:
 * nothing above the melt line while the art shows, taking the foot over step for step, and
 * the whole screen the moment the art is away (the lyrics' fade) or the foot lets go. One
 * rule for every state — rest, grow, lyrics — and the resting composite it yields is
 * pixel-for-pixel the picture the art-over-blend always drew.
 */
internal fun blendKeepAlpha(artAlpha: Float, grow: Float, at: Float): Float {
    val coverage = if (at <= ART_FADE_FROM) {
        1f
    } else {
        1f - grow * ((at - ART_FADE_FROM) / (1f - ART_FADE_FROM)).coerceIn(0f, 1f)
    }
    return 1f - artAlpha * coverage
}

/**
 * The blend's transition-only washes (v5, rama «Transiciones de carátulas 2»): everything the
 * background adds ON TOP of its two moving sides — *Color sólido*'s clean gradient at the
 * cover's lower edge (the arriving color leading at the foot while the sweep runs, easing away
 * to nothing by the settle) and the contrast scrim ([BLEND_SCRIM_PEAK], the APK B build only).
 * Both ride the very same bump — zero at both ends of the sweep — so every wash is exactly
 * ABSENT where the canvas's own resting blend takes over and no seam can open at the hand-off;
 * a retract runs the shared progress back down and the washes retrace their way out with it.
 *
 * The sides themselves no longer dissolve here (the sync, v5): they are the two composed
 * layer sides riding [faceGeometry] — the very animation the sharp faces play — and only the
 * washes belong to this pass. Nothing resolvable — no sweep running, or the arriving cover's
 * page let go — draws nothing at all.
 */
private fun DrawScope.drawBlendWashes(
    sweep: CaratulasSweepSync,
    transition: CaratulasTransition?,
    settledKey: Any?,
    target: Any?,
    fronts: Map<Any?, LoadedPage>,
    solidBlend: Boolean,
) {
    if (transition == null) return
    val key = blendArrivingKey(sweep.arriving, settledKey, target) ?: return
    val page = fronts[key] ?: return
    val p = sweep.blendProgress(settledKey, target).coerceIn(0f, 1f)
    if (p <= 0f) return
    val bump = blendSweepBump(p)
    if (bump <= 0f) return
    if (solidBlend) {
        // The clean gradient at the cover's lower edge: the arriving color leads at the
        // foot while the sweep runs, easing away to nothing by the settle.
        drawRect(
            Brush.verticalGradient(
                ART_FADE_FROM to Color.Transparent,
                1f to page.solid.copy(alpha = BLEND_EDGE_PEAK * bump),
            ),
        )
    }
    // The contrast scrim — the APK B build only, riding the middle of the interpolation and
    // exactly absent at both of its ends.
    if (BuildConfig.BLEND_SWEEP_SCRIM) {
        drawRect(
            Brush.verticalGradient(
                0.42f to Color.Transparent,
                1f to Color.Black.copy(alpha = BLEND_SCRIM_PEAK * bump),
            ),
        )
    }
}

/** One page's blend: its solid color, or its tiny copy stretched to the layer (whose blur rides it). */
private fun DrawScope.drawBlendPage(page: LoadedPage, solid: Boolean, alpha: Float = 1f) {
    if (alpha <= 0f) return
    if (solid) {
        drawRect(page.solid, alpha = alpha)
    } else {
        val crop = coverCrop(page.small.width.toFloat(), page.small.height.toFloat(), size.width, size.height)
        drawPage(page.small, crop, alpha)
    }
}

/**
 * One face of the fullscreen art's hand-over, its role taken from the SWEEP and never from
 * the current song (v4, background-driven): [key] matches [frontKey] — the cover the sweep
 * is revealing, or the one it just landed on through the hand-back — and the face draws
 * that front ([front], kept for it when it armed) at its pan's very start, the very place
 * the canvas takes it up from; every other key is the page the art is HOLDING, drawn with
 * its pan's clock still live. Both with the canvas's own [panCrop] math, so the overlay's
 * two faces and the canvas beneath them agree pixel for pixel — including a skip back home,
 * where the sweep keeps revealing the song it was leaving although the queue, `pages` and
 * [state.song] have already moved back. A resolution that finds nothing draws nothing: the
 * canvas's own picture stands in beneath.
 */
@Composable
private fun FullArtHandOverFace(
    key: Any?,
    frontKey: Any?,
    front: LoadedPage?,
    state: FullArtState,
    loaded: Map<String, LoadedPage>,
    zoom: Float,
    panSpeedPx: Float,
    still: Boolean,
) {
    Box(
        Modifier
            .fillMaxSize()
            .drawBehind {
                val (full, extraZoom) = fullArtBox(size.width, size.height, zoom)
                val image: ImageBitmap?
                val elapsedS: Float
                val panDirection: Int
                if (key == frontKey && front != null) {
                    // The sweep's front: the cover it is revealing, at the very place its
                    // pan will begin — the very place the canvas takes it up from the
                    // moment the sweep settles.
                    image = front.image
                    elapsedS = 0f
                    panDirection = state.peekPanDirection()
                } else {
                    // The page the art is holding: its own pan's clock, kept live, so the
                    // leaving face pans exactly as the canvas beneath would have drawn it.
                    val held = state.shown.lastOrNull()
                    val page = held?.let { loaded[it.page.key] }
                    image = page?.image
                    elapsedS = if (held == null || still) 0f else (state.playMs - held.atPlayMs) / 1000f
                    panDirection = held?.direction ?: 1
                }
                if (image == null) return@drawBehind
                val crop = panCrop(
                    image.width.toFloat(), image.height.toFloat(),
                    full.width, full.height,
                    elapsedS = elapsedS,
                    direction = panDirection,
                    holdS = state.schedule.holdMs / 1000f,
                    speedPxPerS = if (still) 0f else panSpeedPx,
                    zoom = extraZoom,
                )
                drawPage(image, crop, 1f)
            },
    )
}

/** [image] drawn into [dst] at any fraction of a pixel, so a slow pan never steps. */
private fun DrawScope.drawPage(image: ImageBitmap, dst: Rect, alpha: Float) {
    withTransform({
        translate(dst.left, dst.top)
        scale(dst.width / image.width, dst.height / image.height, Offset.Zero)
    }) {
        drawImage(image, alpha = alpha)
    }
}

/** Loads [page]'s image and its tiny copy for the blend: tried as the back cover's is, then given up on. */
@Composable
private fun PageLoader(page: FullArtPage, onLoaded: (LoadedPage) -> Unit, onFailed: () -> Unit) {
    val context = LocalContext.current
    val currentOnLoaded by rememberUpdatedState(onLoaded)
    val currentOnFailed by rememberUpdatedState(onFailed)
    LaunchedEffect(page.key) {
        for (attempt in 1..IMAGE_TRIES) {
            try {
                val result = SingletonImageLoader.get(context).execute(page.request)
                val image = (result as? SuccessResult)?.image
                if (image != null && image.width > 0 && image.height > 0) {
                    val bitmap = image.toBitmap()
                    val (small, solid) = withContext(Dispatchers.Default) { smallCopy(bitmap).let { it to bottomEdge(it) } }
                    currentOnLoaded(LoadedPage(bitmap.asImageBitmap(), small.asImageBitmap(), solid))
                    return@LaunchedEffect
                }
                Log.w("FullArt", "page image, try $attempt: ${(result as? ErrorResult)?.throwable?.javaClass?.simpleName}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("FullArt", "page image, try $attempt", e)
            }
            if (attempt < IMAGE_TRIES) delay(IMAGE_RETRY_MS * attempt)
        }
        currentOnFailed()
    }
}

/** [bitmap] at [BLEND_DECODE_PX] across: stretched to the screen, it's already most of a blur. */
private fun smallCopy(bitmap: Bitmap): Bitmap {
    val readable = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap
    val h = (BLEND_DECODE_PX * readable.height.toFloat() / readable.width).roundToInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(readable, BLEND_DECODE_PX, h, true)
}

/** The average color along [small]'s bottom two rows, darkened as the solid blend under white type. */
private fun bottomEdge(small: Bitmap): Color {
    var r = 0L
    var g = 0L
    var b = 0L
    var n = 0
    for (y in (small.height - 2).coerceAtLeast(0) until small.height) for (x in 0 until small.width) {
        val p = small.getPixel(x, y)
        r += (p shr 16) and 0xFF
        g += (p shr 8) and 0xFF
        b += p and 0xFF
        n++
    }
    if (n == 0) return Color.Black
    val k = SOLID_BLEND_DARKEN / 255f
    return Color(r / n * k, g / n * k, b / n * k)
}

/** Light status bar icons while [on] (the art's shade is dark), the theme's own after. */
@Composable
private fun LightStatusBarIcons(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, on) {
        val window = view.context.findActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val before = controller?.isAppearanceLightStatusBars
        if (on) controller?.isAppearanceLightStatusBars = false
        onDispose { if (on && before != null) controller.isAppearanceLightStatusBars = before }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
