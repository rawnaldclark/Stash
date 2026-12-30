package com.stash.feature.nowplaying.ui

import androidx.annotation.StringRes
import com.stash.data.lyrics.parser.LrcLine
import com.stash.data.lyrics.parser.TtmlLyrics
import com.stash.feature.nowplaying.R
import kotlin.math.max
import kotlin.math.min

/*
 * The pure half of Now Playing's lyrics mode: which body to draw for a [LyricsViewState], which
 * items its small menu offers, and the web player's type scale (stash-web
 * player/src/lib/ui/lyrics/lyrics.css + model.ts). Unit-tested in LyricsModeModelTest.
 */

/** What the lyrics area draws. */
internal sealed interface LyricsBody {
    data object Loading : LyricsBody

    /** Word-synced: the syllable renderer's sweep, lift and distance blur. */
    data class Words(val lyrics: TtmlLyrics) : LyricsBody

    /** Line-synced: the line renderer. */
    data class Lines(val lines: List<LrcLine>) : LyricsBody

    /** Unsynced text: a plain scroll. */
    data class Plain(val text: String) : LyricsBody

    /** Nothing to sing along to: a calm one-liner, with "Try again" where a retry can help. */
    data class Message(@param:StringRes val text: Int, val canRetry: Boolean) : LyricsBody
}

@get:StringRes
internal val NO_LYRICS_MESSAGE: Int = R.string.np_lyrics_none

@get:StringRes
internal val INSTRUMENTAL_MESSAGE: Int = R.string.np_lyrics_instrumental

@get:StringRes
internal val LYRICS_ERROR_MESSAGE: Int = R.string.np_lyrics_error

internal fun lyricsBodyFor(state: LyricsViewState): LyricsBody = when (state) {
    LyricsViewState.Loading -> LyricsBody.Loading
    // A TTML body that parsed to no lines would draw nothing at all: fall back to the LRC lines.
    // Those carry their instrumental breaks as the view shows them (short gaps out, see
    // [linesWithBreaks]), the same list the live bar follows.
    is LyricsViewState.Synced -> state.syllables?.takeIf { it.lines.isNotEmpty() }
        ?.let { LyricsBody.Words(it) }
        ?: LyricsBody.Lines(linesWithBreaks(state.lines))
    is LyricsViewState.Plain -> LyricsBody.Plain(state.text)
    LyricsViewState.Instrumental -> LyricsBody.Message(INSTRUMENTAL_MESSAGE, canRetry = false)
    // "None" can be a stale miss (a source was down when it last looked), so it keeps a quiet retry.
    LyricsViewState.None -> LyricsBody.Message(NO_LYRICS_MESSAGE, canRetry = true)
    is LyricsViewState.Error -> LyricsBody.Message(LYRICS_ERROR_MESSAGE, canRetry = state.retryable)
}

/** The footer credit for what the lyrics area is showing, if any. */
internal fun lyricsAttributionOf(state: LyricsViewState): LyricsAttribution? = when (state) {
    is LyricsViewState.Synced -> state.attribution
    is LyricsViewState.Plain -> state.attribution
    else -> null
}

/** The lyrics menu's items for the current state (the "Live line" switch is always there). */
internal data class LyricsMenuItems(
    val offset: Boolean,
    val saveToFile: Boolean,
    /** Get word-synced lyrics: stored lyrics that aren't word-synced yet. */
    val wordSynced: Boolean = false,
    /** Copy lyrics: offered for lyrics with text, greyed out with a reason when their provider's terms bar copying. */
    val copy: LyricsCopyItem = LyricsCopyItem.Hidden,
)

internal enum class LyricsCopyItem { Hidden, Available, Blocked }

internal fun lyricsMenuItemsFor(
    state: LyricsViewState,
    offsetMs: Long?,
    canSaveToFile: Boolean,
    outputKnown: Boolean = false,
    /** A library track (a stream has no row to upgrade) with Apple in the source chain. */
    canGetWordSynced: Boolean = false,
): LyricsMenuItems = LyricsMenuItems(
    offset = state is LyricsViewState.Synced && (offsetMs != null || outputKnown),
    saveToFile = canSaveToFile && (state is LyricsViewState.Synced || state is LyricsViewState.Plain),
    wordSynced = canGetWordSynced &&
        ((state is LyricsViewState.Synced && state.syllables == null) || state is LyricsViewState.Plain),
    copy = when {
        !lyricsHaveText(state) -> LyricsCopyItem.Hidden
        lyricsCopyBlocked(state) -> LyricsCopyItem.Blocked
        else -> LyricsCopyItem.Available
    },
)

/** Side padding of the lyric column, the same 24dp margin the rest of Now Playing keeps. */
internal const val LYRICS_SIDE_PAD_DP = 24f

/** The web's ceiling on phones (`--lyr-max: 34px`). */
private const val LYRICS_MAX_FONT_SP = 34f

/**
 * Lyric size for a column [widthDp] wide: `min(34, (width - 2 pad) / 14)`, so about 14 bold em fit
 * a line (~24sp on a 393dp Pixel 5).
 */
internal fun lyricFontSizeSp(widthDp: Float): Float =
    min(LYRICS_MAX_FONT_SP, max(0f, widthDp - 2 * LYRICS_SIDE_PAD_DP) / 14f)

/** Where the live line's top sits in the lyrics area: `max(1.2 em, 16% of its height)`. */
internal fun lyricAnchorPx(fontPx: Float, viewportPx: Float): Float = max(1.2f * fontPx, 0.16f * viewportPx)

/**
 * The web's distance blur (`filter: blur()`: 0.04em two lines from the live one, 0.09em from
 * three) as a Compose blur radius. CSS takes a standard deviation; Android's RenderEffect takes
 * a radius it turns into sigma = 0.57735 r + 0.5, so the radius is (sigma - 0.5) / 0.57735.
 * Returns dp. Lines next to the live one stay sharp.
 */
internal fun lyricBlurDp(distance: Int, fontSp: Float): Float {
    val sigma = when {
        distance <= 1 -> return 0f
        distance == 2 -> 0.04f * fontSp
        else -> 0.09f * fontSp
    }
    return max(0f, (sigma - 0.5f) / 0.57735f)
}
