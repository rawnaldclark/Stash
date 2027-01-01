package com.stash.data.download.lossless

import com.stash.core.common.YouTubeSongTitle
import com.stash.core.model.MusicSource
import com.stash.data.download.lossless.spotifyresolve.SpotifyUriResolver

/**
 * Pluggable resolver for lossless (or higher-quality-than-current) audio
 * sources. Each external source — squid.wtf's per-provider endpoints,
 * lucida, doubledouble, Bandcamp purchases, Internet Archive, a watched
 * local-file inbox — implements this interface.
 *
 * The resolver chain ([LosslessSourceRegistry]) iterates registered
 * sources in user-configured priority order and returns the first match
 * meeting the user's quality threshold. The actual file fetch happens
 * downstream via the existing download pipeline; a [LosslessSource] is
 * responsible only for "given a track, find a download URL."
 *
 * Implementations MUST gate every network call behind
 * [AggregatorRateLimiter.acquire] for their [id]. The rate limiter is
 * the single load-bearing safeguard against the failure mode where Stash
 * accidentally DDoSes a community-run aggregator service and gets us all
 * banned. Conservative defaults are wired in the limiter, not here.
 */
interface LosslessSource {
    /**
     * Stable identifier — used as the key for rate-limit state, user
     * priority preferences, and logs. Keep snake_case ASCII.
     * Examples: `"squid_qobuz"`, `"squid_tidal"`, `"lucida"`,
     * `"bandcamp"`, `"ia_lma"`, `"local_inbox"`.
     */
    val id: String

    /**
     * Human-readable name for the Settings UI. Examples:
     * `"squid.wtf (Qobuz)"`, `"Bandcamp Purchases"`, `"Internet Archive"`.
     */
    val displayName: String

    /**
     * Whether this source is currently usable. Returns false if the user
     * has disabled it, if required credentials are missing, or if the
     * source is in a circuit-broken state from repeated failures.
     * Callers should skip disabled sources without logging a warning.
     */
    suspend fun isEnabled(): Boolean

    /**
     * Searches the source for the given track. Returns null when no
     * confident match exists, when the rate limiter blocks the call, or
     * when the source's network call fails. Implementations are
     * expected to:
     *
     *  1. Check [isEnabled]; bail early if disabled.
     *  2. Acquire a token from [AggregatorRateLimiter] for [id]; bail if
     *     the source is circuit-broken.
     *  3. Perform the lookup, biased toward ISRC match when [TrackQuery.isrc]
     *     is non-null, then artist+title fuzzy match.
     *  4. Validate the returned format meets a credible bar (lossless or
     *     stated bitrate matches the file's actual bitrate within a
     *     reasonable tolerance — never trust source claims blindly).
     *  5. On 429, call [AggregatorRateLimiter.reportRateLimited]; on
     *     any other failure, [AggregatorRateLimiter.reportFailure]; on
     *     success, [AggregatorRateLimiter.reportSuccess].
     *
     * @param bypassRateLimit when true, a user-initiated (foreground) resolve
     *   skips the per-source token bucket. Background/speculative callers pass
     *   false (the default). Sources without a rate limiter ignore it.
     */
    suspend fun resolve(query: TrackQuery, bypassRateLimit: Boolean = false): SourceResult?

    /**
     * Inspect the source's current rate-limit state. Used by the Library
     * Health / Lossless-Sources Settings screen to surface "this source
     * is paused for 4m13s" type information.
     */
    suspend fun rateLimitState(): RateLimitState
}

/**
 * Identification fields for a track lookup. ISRC is the most precise
 * identifier — when present, sources should match by ISRC first, falling
 * back to artist+title fuzzy match only when no ISRC hit is found. Duration
 * is used to disambiguate "studio vs live" type mismatches: a 4-minute
 * Spotify track shouldn't match a 12-minute live recording even if the
 * artist+title strings agree.
 */
data class TrackQuery(
    val artist: String,
    val title: String,
    val album: String? = null,
    val isrc: String? = null,
    val durationMs: Long? = null,
    /** Explicit-content identity when known; null means the source cannot verify it. */
    val explicit: Boolean? = null,
    /**
     * The track's Spotify URI (`spotify:track:<id>`, a bare id, or an
     * `open.spotify.com/track/<id>` URL), when known. Used only by sources
     * that resolve from a Spotify URL (antra). Null for search-tab /
     * YouTube-pathway downloads, which correctly makes them skip antra.
     */
    val spotifyUri: String? = null,
    /**
     * The local DB id of the track, when known. Used as the resolution key by
     * [SpotifyUriResolver] (cache side-table + in-flight coalescing) when no
     * [spotifyUri] is present, so a YouTube-pathway track can still be routed
     * to antra after a Spotify search. Null when there is no backing DB row.
     */
    val trackId: Long? = null,
    /**
     * False when [durationMs] may not be the song's own length: a YouTube Music library row,
     * whose length is often the music video's (intro, skit, outro) or a fan upload's. The
     * matcher then eases its length penalty and never treats a matching length as proof.
     */
    val durationReliable: Boolean = true,
)

/**
 * This query for a library row from [source]. A YouTube Music row is read as the song it names
 * ([YouTubeSongTitle]: "Artist - Song (Official Video)" uploaded by a channel becomes Artist /
 * "Song"), so the lookups search and score the song rather than the upload; with raw titles a
 * catalog search found the song for 61% of labelled YouTube rows, with parsed ones 76%. Other rows
 * are returned unchanged.
 *
 * A YouTube row's length is marked unreliable ([TrackQuery.durationReliable]: often the video's,
 * with an intro, skit or outro) unless the row is an official audio upload, whose length is the
 * song's: YouTube Music classed it ATV ([musicVideoType]), its channel is an auto-generated
 * "Artist - Topic", or (type unknown) it carries an album, which YouTube Music gives songs and not
 * videos. A row the parser left as it was does not count: a plain "Song" by "Artist" with no album
 * is usually the artist's own music video, and trusting its length cost 27 misses and 2 wrong songs
 * on the labelled set ("Save Your Tears", a 249 s video, took an imitator's 264 s upload over the
 * 215 s album cut).
 *
 * A YouTube row with no video id is never trusted either. YouTube Music didn't give it its length
 * or album: a mix or a radio station made it from a title and an artist, and Last.fm's
 * `track.getInfo` filled the rest (ArtBackfillWorker), naming the cut most scrobbled, on whichever
 * album. On the owner's phone 42 of 313 such lengths were more than 8 s off Spotify's for the same
 * song; "Shook Ones, Pt. II" took Last.fm's 241 s radio edit on "Reminisce Hip Hop Classics" over
 * the 326 s album cut, so every source was asked for the censored edit (2026-10-26).
 *
 * @param musicVideoType the row's stored InnerTube classification (`TrackEntity.musicVideoType`:
 *   "ATV", "OMV", "UGC"...), or null when it was never classified.
 * @param hasVideoId whether the row has a YouTube video id. False for a mix's or a station's
 *   song nobody has matched yet; a search result always has one.
 */
fun TrackQuery.forLibrarySource(
    source: MusicSource,
    musicVideoType: String? = null,
    hasVideoId: Boolean = true,
): TrackQuery {
    if (source != MusicSource.YOUTUBE) return this
    val song = YouTubeSongTitle.parse(title, artist)
    return copy(
        artist = song.artist.ifBlank { artist },
        title = song.queryTitle.ifBlank { title },
        durationReliable = hasVideoId && isOfficialAudio(musicVideoType),
    )
}

/** An official audio upload: YouTube Music's ATV class, a Topic channel, or (class unknown) a row with an album. */
private fun TrackQuery.isOfficialAudio(musicVideoType: String?): Boolean = when {
    TOPIC_CHANNEL.containsMatchIn(artist) -> true
    musicVideoType != null -> musicVideoType.equals(ATV, ignoreCase = true)
    else -> !album.isNullOrBlank()
}

private const val ATV = "ATV"
private val TOPIC_CHANNEL = Regex("\\s-\\s*topic$", RegexOption.IGNORE_CASE)

/**
 * The `https://open.spotify.com/track/<id>` URL antra's `/api/resolve`
 * consumes, derived from [TrackQuery.spotifyUri]. Normalises the three
 * shapes a URI arrives in (the `spotify:track:<id>` URI, a bare id, or an
 * already-open URL) and returns null for anything that isn't a *track* —
 * so albums/playlists/episodes never get mis-routed to a track resolver.
 */
fun TrackQuery.spotifyTrackUrl(): String? {
    val raw = spotifyUri?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val id = when {
        raw.startsWith("spotify:track:") -> raw.removePrefix("spotify:track:")
        raw.startsWith("spotify:") -> return null // album/playlist/episode URI
        raw.contains("open.spotify.com/track/") ->
            raw.substringAfter("open.spotify.com/track/").substringBefore("?").substringBefore("/")
        raw.contains("open.spotify.com/") -> return null // non-track open URL
        raw.contains(":") || raw.contains("/") -> return null // unrecognised scheme/path
        else -> raw // bare id
    }.trim()
    return id.takeIf { it.isNotEmpty() }?.let { "https://open.spotify.com/track/$it" }
}

/**
 * The Spotify track URL to hand antra: the existing one derived from
 * [spotifyUri] when present, otherwise — when a [trackId] is available —
 * a [SpotifyUriResolver] lookup (cache-first Spotify search). Returns null
 * when there is neither a usable existing URL nor a trackId to resolve on,
 * so the resolver is never consulted for a track it could not key.
 */
suspend fun TrackQuery.resolvedSpotifyTrackUrl(resolver: SpotifyUriResolver): String? =
    spotifyTrackUrl() ?: trackId?.let { id -> resolver.resolveUrl(id, this) }

/**
 * The proxy search terms to try for this query, in priority order.
 *
 * - When an [TrackQuery.isrc] is present it is the precise index key, tried first.
 *   The artist/title terms still follow it: Qobuz often files a recording under a
 *   different (regional, reissue, compilation) ISRC, and an ISRC-only search left
 *   such tracks "no lossless" for good (on release builds with YouTube fallback
 *   off, stuck in WAITING_FOR_LOSSLESS). Sources read terms in order, so an ISRC
 *   hit still wins.
 * - Then the FULL artist credit is tried ("Tyler, The Creator Foo"),
 *   so single artists whose name contains a comma still match.
 * - Then, for multi-artist credits joined with commas (e.g.
 *   "¥$, Kanye West, Ty Dolla $ign"), a fallback using only the PRIMARY artist
 *   (text before the first comma → "¥$") is appended. Sending the full credit
 *   verbatim makes the proxy return the featured artists' popular tracks
 *   instead of the actual song, so every candidate scores 0 and the download
 *   fails; the primary-artist retry rescues it. (Stream + download share this.)
 */
fun TrackQuery.searchTerms(): List<String> {
    val isrcTerm = listOfNotNull(isrc?.trim()?.takeIf { it.isNotEmpty() })
    val full = "$artist $title".trim()
    val primary = artist.substringBefore(",").trim()
    return isrcTerm + if (primary.isNotEmpty() && !primary.equals(artist.trim(), ignoreCase = true)) {
        listOf(full, "$primary $title".trim())
    } else {
        listOf(full)
    }
}

/**
 * A successful match returned by a [LosslessSource]. The downstream
 * download pipeline consumes [downloadUrl] and [downloadHeaders];
 * [format] and [confidence] drive whether the result is accepted versus
 * skipped in favor of trying the next source in the chain.
 */
data class SourceResult(
    /** [LosslessSource.id] of the source that produced this match. */
    val sourceId: String,

    /** HTTPS URL the downloader should fetch. */
    val downloadUrl: String,

    /**
     * Optional HTTP headers to attach to the fetch — auth tokens,
     * referer, signed-request headers. Empty for sources that serve
     * unauthenticated direct URLs.
     */
    val downloadHeaders: Map<String, String> = emptyMap(),

    /** Expected format of the file at [downloadUrl]. */
    val format: AudioFormat,

    /**
     * Confidence in the match, on [0.0, 1.0]. ISRC-derived matches should
     * report >=0.95; fuzzy artist+title matches lower (proportional to
     * Levenshtein / token-set similarity). The chain prefers higher
     * confidence within a tier and falls back to lower-priority sources
     * when nothing crosses a configurable threshold.
     */
    val confidence: Float,

    /**
     * Source-side track identifier (e.g. Tidal track id, Bandcamp track
     * url, IA item identifier). Useful for logging and avoiding redundant
     * lookups; not load-bearing for download.
     */
    val sourceTrackId: String? = null,

    /**
     * Album art URL surfaced by the source's catalog API. The download
     * pipeline persists this to `tracks.album_art_url` (fill-only-if-blank
     * semantics) so FLAC tracks show artwork in lists / now-playing the
     * same way YouTube-pathway tracks do. `null` when the source's
     * response had no usable image — the pipeline falls back to its
     * existing Last.fm / generic resolution where applicable.
     *
     * Sources should pick the highest reasonable size (Qobuz's `large`
     * is ~600px; bandcamp's `art_large` is similar). Coil downsamples
     * client-side as needed.
     */
    val coverArtUrl: String? = null,

    /**
     * True when [downloadUrl] is a DASH manifest (Tidal) rather than the file
     * itself; [LosslessUrlDownloader] then fetches the segments and remuxes.
     */
    val isDash: Boolean = false,

    /**
     * The most bytes the file at [downloadUrl] may be; the downloader stops there and fails the
     * fetch. Null = no ceiling (Stash's own sources). An add-on's source sets it from the song's
     * length and the stated format, so a server Stash doesn't run cannot hand every syncing
     * phone an endless "FLAC" (review-882 M11).
     */
    val maxBytes: Long? = null,

    /**
     * The song's length in ms, set by the download that fetches this match; 0 = unknown. A DASH
     * answer states its own length, so one far shorter than the song (a source's 30 s preview) is
     * refused before a segment is fetched ([LosslessUrlDownloader.PreviewException]).
     */
    val songMs: Long = 0L,

    /**
     * Set for a song kept from a Mornye extension: the song is a file made in the engine, not a URL, so [downloadUrl] is
     * never fetched ([LosslessUrlDownloader] moves the engine's file instead).
     */
    val mornyeKeep: MornyeKeep? = null,

    /**
     * What the catalog this match came from says the recording is: its title (version words and
     * all), artist, album when it said, and cover. Set by Tidal, the user's own Qobuz and an
     * official add-on; null from any other source (an unofficial add-on gives none, by the rule
     * that keeps its cover out). The download writes them into the file's tags and embeds that
     * cover, so the file says what its audio is; the row's own words are left alone.
     */
    val catalog: com.stash.core.model.CatalogDetails? = null,

    /**
     * How loud the source says this recording is, or null: only the user's own Qobuz says today. For a stream, which
     * loudness normalization can't measure; a download is measured from its own file.
     */
    val level: com.stash.core.model.StatedLevel? = null,

    /**
     * Set when the file has no URL and the source fetches it itself (Soulseek, peer to peer):
     * [downloadUrl] is then never read.
     */
    val peerFetch: (suspend (destination: java.io.File, onProgress: (Long, Long) -> Unit) -> Result<java.io.File>)? = null,
)

/** Which song of which Mornye extension to keep, and the quality range asked for. */
data class MornyeKeep(
    val addon: com.stash.core.addons.InstalledAddon,
    val remoteId: String,
    val request: com.stash.addons.contract.StreamRequest,
    /** The song, to drop its match or stamp its miss when the extension cannot give it ([AddonRefs.keepFailed]). */
    val query: TrackQuery,
) {
    /** What the engine said the kept file is, set by the downloader when the keep is done: the library records it. */
    val kept: java.util.concurrent.atomic.AtomicReference<com.stash.core.addons.KeptSong?> = java.util.concurrent.atomic.AtomicReference(null)
}

/**
 * Sources a download must not ask again in this attempt (a source whose keep just failed for a reason that is nobody's
 * fault, such as a busy slot): [LosslessSourceRegistry.resolve] leaves them out.
 */
class SkipLosslessSources(val ids: Set<String>) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<SkipLosslessSources>
}

/**
 * Audio format expected from the source. Used by the resolver chain to
 * filter out sources that can't meet the user's minimum quality
 * threshold and to populate `TrackEntity.file_format` / `quality_kbps`
 * in advance of post-download verification.
 *
 * Bitrate is approximate for VBR codecs; the canonical value is whatever
 * `AudioDurationExtractor.extract()` reports after the file is on disk.
 */
data class AudioFormat(
    /** Lower-case codec tag — `"flac"`, `"alac"`, `"aac"`, `"opus"`, `"mp3"`, `"vorbis"`. */
    val codec: String,
    /** Stated bitrate in kbps. Approximate for VBR; verify post-download. */
    val bitrateKbps: Int,
    /** Sample rate in Hz; 0 if unknown. */
    val sampleRateHz: Int = 0,
    /** Bits per sample for lossless; 0 if unknown / lossy. */
    val bitsPerSample: Int = 0,
    /** On-disk container extension; differs from [codec] for AAC in MP4/M4A. */
    val fileExtension: String = codec,
) {
    /**
     * True for codecs that encode audio without information loss —
     * FLAC, ALAC, WAV, APE. Does not consider source-master fidelity
     * (a "FLAC" file may itself have been transcoded from lossy and is
     * still flagged lossless here; we trust the codec, not the chain).
     */
    val isLossless: Boolean
        get() = codec.lowercase() in LOSSLESS_CODECS

    companion object {
        val LOSSLESS_CODECS = setOf("flac", "alac", "wav", "ape", "tta", "wv", "aiff")
    }
}

/**
 * Snapshot of a source's rate-limit state. [tokensAvailable] under 1.0
 * means the next call will wait; [isCircuitBroken] true means the source
 * is blocked for [msUntilUnblock]: paused after a rate limit (a 429, or a
 * busy relay's own Retry-After), or held out because its breaker tripped
 * on repeated failures ([breakerTripped]).
 *
 * Settings UI uses this to render a per-source status row.
 */
data class RateLimitState(
    val tokensAvailable: Double,
    val msUntilNextToken: Long,
    val isCircuitBroken: Boolean,
    val msUntilUnblock: Long,
    val recentFailures: Int,
    /**
     * True while the block is a tripped breaker's (repeated failures), false while it is only a
     * pause the source asked for. A caller booking a retry can wait out a pause to the moment it
     * ends; a breaker says the source is failing ([com.stash.data.download.lossless.tidal.TidalAacResolver]).
     */
    val breakerTripped: Boolean = false,
)
