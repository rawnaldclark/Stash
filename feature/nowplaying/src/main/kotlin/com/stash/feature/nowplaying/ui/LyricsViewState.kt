package com.stash.feature.nowplaying.ui

import com.stash.core.data.db.entity.LyricsEntity
import com.stash.core.model.Track
import com.stash.data.lyrics.parser.LrcLine
import com.stash.data.lyrics.parser.LrcParser
import com.stash.data.lyrics.parser.TtmlLyrics
import com.stash.data.lyrics.parser.TtmlParser
import com.stash.data.lyrics.source.LyricsResult
import com.stash.data.lyrics.source.LyricsCredits
import com.stash.data.lyrics.source.SpicyLyricsSource
import com.stash.data.lyrics.source.UnisonLyricsSource

/** Who a lyrics body is credited to, shown as a footer. Null where the source needs no credit. */
data class LyricsAttribution(
    val provider: String?,
    val credits: LyricsCredits?,
    /** Where "Lyrics from <provider>" links to (Unison: the song's page); null = plain text. */
    val providerUrl: String? = null,
    /** True when the provider's terms bar copying the lyrics out of the app (Spicy Lyrics; not Unison). */
    val termsBarCopy: Boolean = true,
)

/**
 * v0.9.36 Task 12 — Now Playing lyrics view state.
 *
 * Sealed hierarchy Now Playing's lyrics mode ([LyricsPane], via [lyricsBodyFor]) renders one-of:
 *  - [Loading]      Track has never been tried (`lyricsFetchedAt == null`).
 *                   The screen's subscription triggers a priority fetch and waits.
 *  - [Synced]       LRC parsed into a non-empty [LrcLine] list. Used by
 *                   [LyricsLineRenderer] / [LyricsSyllableRenderer] for the auto-scroll + tap-to-seek
 *                   experience. Carries [plainFallback] so the renderer can
 *                   degrade gracefully without re-fetching if it ever needs
 *                   to render plain text.
 *  - [Plain]        Un-timed lyrics only (or synced text that didn't parse
 *                   and there's a plain-text body to fall back to).
 *  - [Instrumental] Source confirmed the track has no lyrics. Distinct
 *                   from [None] because it's a positive answer, not a miss.
 *  - [None]         Either the fetch ran and every source definitively
 *                   answered "no lyrics" (`lyricsFetchedAt == 0L`), or the
 *                   row has no usable text. Lyrics mode shows a quiet "Try again" wired
 *                   to [LyricsPane]'s `onRetry`.
 *  - [Error]        The fetch FAILED (network/HTTP/parse — sources threw)
 *                   rather than missed. Not produced by these mappers: the
 *                   ViewModel emits it directly — for library tracks via the
 *                   failed-fetch overlay (stamp stays NULL so the track
 *                   remains retryable), for streaming tracks when
 *                   `resolveTransient` throws. Distinct from [None] so a
 *                   flaky connection reads "Couldn't load" + Retry, not the
 *                   false-permanent "No lyrics found".
 */
sealed interface LyricsViewState {
    object Loading : LyricsViewState
    data class Synced(
        val lines: List<LrcLine>,
        val plainFallback: String,
        /** Non-null when word-synced TTML is available; the syllable renderer keys off this. */
        val syllables: TtmlLyrics? = null,
        val attribution: LyricsAttribution? = null,
    ) : LyricsViewState
    data class Plain(val text: String, val attribution: LyricsAttribution? = null) : LyricsViewState
    object Instrumental : LyricsViewState
    object None : LyricsViewState
    data class Error(val retryable: Boolean) : LyricsViewState
}

/**
 * Pure derivation from the canonical pair (current [Track], observed
 * [LyricsEntity]?). Drives [LyricsPane]'s render via
 * [com.stash.feature.nowplaying.NowPlayingViewModel.lyricsViewState].
 *
 * Order is significant — the sentinel check on `lyricsFetchedAt` runs
 * first so a NULL stamp always renders Loading even if a stale row
 * lingers from a previous fetch (shouldn't happen, but defensive).
 */
internal fun lyricsViewStateFor(track: Track, row: LyricsEntity?): LyricsViewState = when {
    track.lyricsFetchedAt == null -> LyricsViewState.Loading
    track.lyricsFetchedAt == 0L -> LyricsViewState.None
    row?.instrumental == true -> LyricsViewState.Instrumental
    row?.syncedLrc != null -> {
        val synced = row.syncedLrc!!
        val lines = LrcParser.parse(synced)
        val plain = row.plainText
        val attribution = attributionFor(row.source, row.creditProvider, row.credits(), row.sourceLyricsId)
        when {
            lines.isNotEmpty() -> LyricsViewState.Synced(lines, plain.orEmpty(), row.ttml?.let(TtmlParser::parse), attribution)
            !plain.isNullOrBlank() -> LyricsViewState.Plain(plain, attribution)
            else -> LyricsViewState.None
        }
    }
    row != null && !row.plainText.isNullOrBlank() ->
        LyricsViewState.Plain(row.plainText!!, attributionFor(row.source, row.creditProvider, row.credits(), row.sourceLyricsId))
    else -> LyricsViewState.None
}

/**
 * Result-only mapper for the streaming-track path. Streaming-mode tracks
 * have no persistent `tracks` row (id == 0L), so the ViewModel calls
 * [com.stash.data.lyrics.LyricsRepository.resolveTransient] directly and
 * feeds the raw [LyricsResult] through this mapper instead of going via
 * Room. Logic mirrors [lyricsViewStateFor] (instrumental / synced /
 * plain / none) minus the sentinel handling — a null result means
 * "miss," not "never tried."
 */
internal fun lyricsViewStateForResult(result: LyricsResult?): LyricsViewState = when {
    result == null -> LyricsViewState.None
    result.instrumental -> LyricsViewState.Instrumental
    result.syncedLrc != null -> {
        val synced = result.syncedLrc!!
        val lines = LrcParser.parse(synced)
        val plain = result.plainText
        val attribution = attributionFor(result.sourceId, result.provider, result.credits, result.sourceLyricsId)
        when {
            lines.isNotEmpty() -> LyricsViewState.Synced(lines, plain.orEmpty(), result.ttml?.let(TtmlParser::parse), attribution)
            !plain.isNullOrBlank() -> LyricsViewState.Plain(plain, attribution)
            else -> LyricsViewState.None
        }
    }
    !result.plainText.isNullOrBlank() ->
        LyricsViewState.Plain(result.plainText!!, attributionFor(result.sourceId, result.provider, result.credits, result.sourceLyricsId))
    else -> LyricsViewState.None
}

/**
 * Spicy Lyrics' terms (§6): always name the provider that answered, or say it's unknown; uploader/maker only from its own catalogue.
 * Unison's terms: "Lyrics from Unison" linked to the song's page, and the submitter linked to their page. The name and
 * the label come from the source, never from the stored provider, so the credit can't go missing or read as another provider's.
 */
private fun attributionFor(sourceId: String?, provider: String?, credits: LyricsCredits?, sourceLyricsId: String?): LyricsAttribution? =
    when (sourceId) {
        SpicyLyricsSource.SOURCE_ID -> LyricsAttribution(provider, credits)
        UnisonLyricsSource.SOURCE_ID -> LyricsAttribution(
            provider = UnisonLyricsSource.DISPLAY_NAME,
            credits = credits,
            providerUrl = UnisonLyricsSource.songUrl(sourceLyricsId),
            termsBarCopy = false,
        )
        else -> null
    }

private fun LyricsEntity.credits(): LyricsCredits? =
    if (creditUploaderName == null && creditMakerName == null) null
    else LyricsCredits(creditUploaderName, creditUploaderUrl, creditMakerName, creditMakerUrl)
