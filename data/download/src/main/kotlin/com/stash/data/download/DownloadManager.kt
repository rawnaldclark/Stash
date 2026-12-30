package com.stash.data.download

import android.util.Log
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.files.LocalFileOps
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmCredentials
import com.stash.core.data.mapper.toDomain
import com.stash.core.model.DownloadMode
import com.stash.core.model.DownloadWaitReason
import com.stash.data.download.lossless.ResolvedSourceHandoff
import com.stash.data.download.lossless.tidal.TidalAac
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import com.stash.core.model.YouTubeVideoId
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.CatalogFileTags
import com.stash.data.download.files.FileOrganizer
import com.stash.data.download.files.MetadataEmbedder
import com.stash.data.download.files.withArtFallback
import com.stash.data.download.files.youTubeCoverFor
import com.stash.data.download.lossless.forLibrarySource
import com.stash.data.download.lyrics.LyricsFetchTrigger
import com.stash.data.download.jiosaavn.JioSaavnResolver
import com.stash.data.download.jiosaavn.toJioSaavnKbps
import com.stash.data.download.shared.TrackFinalizer
import com.stash.core.data.audio.AudioDurationExtractor
import com.stash.data.download.lossless.LosslessSourceHealthGate
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.LosslessSourceRegistry
import com.stash.data.download.lossless.LosslessUrlDownloader
import com.stash.data.download.lossless.SourceResult
import com.stash.data.download.lossless.TrackQuery
import com.stash.data.download.matching.AlbumMatchExecutor
import com.stash.data.download.matching.DuplicateDetectionService
import com.stash.data.download.matching.MatchScorer
import com.stash.data.download.matching.HybridSearchExecutor
import com.stash.data.download.matching.YtLibraryCanonicalizer
import java.io.File
import com.stash.data.download.model.DownloadProgress
import com.stash.data.download.model.DownloadStatus
import com.stash.data.download.prefs.QualityPreferencesManager
import com.stash.data.download.prefs.toOpusYtDlpArgs
import com.stash.data.download.prefs.toYtDlpArgs
import com.stash.data.download.ytdlp.YtDlpSearchResult
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import com.stash.data.download.lossless.quota.LosslessQuota
import com.stash.data.download.lossless.relay.LosslessDownloadPurpose
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Result of the full download pipeline for a single track.
 */
sealed class TrackDownloadResult {
    /** Download succeeded. [filePath] is the absolute path on disk. */
    data class Success(val filePath: String) : TrackDownloadResult()

    /** No YouTube match found for the track. [rejectedVideoId] is the best candidate that failed verification. */
    data class Unmatched(val rejectedVideoId: String? = null) : TrackDownloadResult()

    /** Download failed. [error] describes why. */
    data class Failed(val error: String) : TrackDownloadResult()

    /**
     * v0.9.17+: lossless registry returned null and the user opted out
     * of yt-dlp fallback, or Tidal was busy for its AAC.
     * The track stays in the queue under DownloadStatus.WAITING_FOR_LOSSLESS, its row keeping
     * [reason], until LosslessRetryWorker re-queues it.
     */
    data class Deferred(val reason: DownloadWaitReason = DownloadWaitReason.LOSSLESS) : TrackDownloadResult()
}

/** Absolute ceiling (ms) under which a finished file is "sample-length". */
internal const val LOSSLESS_SAMPLE_MAX_MS = 35_000L

/** A degraded file must also be below this fraction of the expected duration. */
internal const val LOSSLESS_SAMPLE_FRACTION = 0.5

/**
 * True when a finished lossless download is a preview stub: a readable
 * duration that is both absolutely short (≤ [LOSSLESS_SAMPLE_MAX_MS]) AND far
 * below the track's known duration (< [LOSSLESS_SAMPLE_FRACTION] of expected).
 * Requires a known expected duration (> 0) and a readable probe; otherwise
 * returns false — never reject on missing data (that's the yt-dlp path's job).
 *
 * Public: the player's check of an add-on's stream (`AddonStreamCheck` in `:core:media`) applies
 * this same rule to the stream's length before a sound of it plays, so a download and a stream
 * agree on what is too short.
 */
fun isLosslessDurationDegraded(probedMs: Long?, expectedMs: Long): Boolean {
    if (probedMs == null || probedMs <= 0L) return false
    if (expectedMs <= 0L) return false
    return probedMs <= LOSSLESS_SAMPLE_MAX_MS && probedMs < expectedMs * LOSSLESS_SAMPLE_FRACTION
}

/** A lossy AAC file whose row's length is the song's must be within this many ms of it... */
internal const val LOSSY_AAC_TOLERANCE_MS = 8_000L

/** ...or this fraction of it, whichever is larger. */
internal const val LOSSY_AAC_TOLERANCE_FRACTION = 0.03

/**
 * The share a lossy AAC file may differ from a row whose length is NOT the song's
 * ([com.stash.data.download.lossless.TrackQuery.durationReliable] false: a YouTube music video,
 * with its intro or outro). The same gap the catalog matcher allows such a row
 * ([com.stash.data.download.lossless.qobuz.QobuzCandidateMatcher]'s VIDEO_DRIFT_OK) when it picks
 * the Tidal track, so a file of the track it picked is kept. It still rejects a preview stub
 * (30 s of a 3-minute song is 83% off) and a file of some other, far longer or shorter recording.
 */
internal const val LOSSY_AAC_VIDEO_DRIFT = 0.40

/**
 * Whether a fetched lossy AAC file of [probedMs] can be the song of a row [expectedMs] long.
 *
 * [lengthReliable] true (a Spotify row, an official audio upload): within
 * max([LOSSY_AAC_TOLERANCE_MS], [LOSSY_AAC_TOLERANCE_FRACTION]) of it, as before.
 * False (a YouTube music video): within [LOSSY_AAC_VIDEO_DRIFT] of it. A video row's length is the
 * video's, so the tight window threw away every Tidal AAC file of the very track streaming plays
 * for that row ("Paint a Face": a 169 s file for a 180 s video).
 *
 * A file of [LOSSLESS_SAMPLE_MAX_MS] or less is held to the tight window whatever the row: the 40%
 * would otherwise let a 30 s preview pass for a 45 s video row.
 *
 * An unknown expected length accepts any file; an unreadable file is never accepted.
 */
internal fun lossyAacLengthMatches(probedMs: Long?, expectedMs: Long, lengthReliable: Boolean): Boolean {
    if (expectedMs <= 0L) return true
    if (probedMs == null) return false
    val gap = kotlin.math.abs(probedMs - expectedMs)
    val tight = gap <= maxOf(LOSSY_AAC_TOLERANCE_MS, (expectedMs * LOSSY_AAC_TOLERANCE_FRACTION).toLong())
    return if (lengthReliable || probedMs <= LOSSLESS_SAMPLE_MAX_MS) tight else gap < expectedMs * LOSSY_AAC_VIDEO_DRIFT
}

/**
 * Orchestrates the full download pipeline for a single track:
 *
 * 1. Search YouTube for the track (or use a pre-resolved URL).
 * 2. Score results and select the best match.
 * 3. Download native Opus audio via yt-dlp (metadata embedded via --embed-metadata).
 * 4. Move the file to the organized artist/album directory.
 *
 * Concurrency is limited to 8 simultaneous downloads, shared with the workers ([com.stash.core.data.sync.DownloadSlots]).
 * Real-time progress is emitted through the [progress] shared flow.
 */
@Singleton
class DownloadManager @Inject constructor(
    private val downloadExecutor: DownloadExecutor,
    private val searchExecutor: HybridSearchExecutor,
    private val albumMatchExecutor: AlbumMatchExecutor,
    private val matchScorer: MatchScorer,
    private val duplicateDetection: DuplicateDetectionService,
    private val fileOrganizer: FileOrganizer,
    private val qualityPrefs: QualityPreferencesManager,
    private val ytLibraryCanonicalizer: YtLibraryCanonicalizer,
    private val trackDao: TrackDao,
    private val playlistDao: PlaylistDao,
    private val lastFmApiClient: LastFmApiClient,
    private val lastFmCredentials: LastFmCredentials,
    private val losslessRegistry: LosslessSourceRegistry,
    private val losslessUrlDownloader: LosslessUrlDownloader,
    private val losslessPrefs: LosslessSourcePreferences,
    private val jioSaavnResolver: JioSaavnResolver,
    private val tidalAacResolver: com.stash.data.download.lossless.tidal.TidalAacResolver,
    private val trackFinalizer: TrackFinalizer,
    private val loudnessMeasurer: com.stash.core.data.audio.LoudnessMeasurer,
    private val metadataEmbedder: MetadataEmbedder,
    private val albumArtCache: AlbumArtCache,
    /**
     * v0.9.36: enqueue a [com.stash.data.lyrics.worker.LyricsFetchWorker]
     * immediately after a successful download stamps
     * `metadata_embedded_at`. The interface lives in `:data:download`
     * (this module) and the production binding in `:app` so
     * `:data:download` stays free of a cyclic `:data:lyrics` dependency.
     */
    private val lyricsFetchTrigger: LyricsFetchTrigger,
    /**
     * Degradation-detection (2026-06-05): probes a finished lossless file's
     * duration to catch a preview-stub whose URL lacked the `range=` marker,
     * and the per-source cooldown gate the duration backstop records into.
     */
    private val audioDurationExtractor: AudioDurationExtractor,
    private val losslessHealthGate: LosslessSourceHealthGate,
    /** Checks each fetched temp file before the commit ([acceptBeforeCommit]). */
    private val localFileOps: LocalFileOps,
    /** The daily lossless allowance: once spent, a FLAC-only download waits for its reset. */
    private val losslessQuota: LosslessQuota,
    /** A match the retry sweep just found for this song: taken instead of asking again. */
    private val handoff: com.stash.data.download.lossless.ResolvedSourceHandoff =
        com.stash.data.download.lossless.ResolvedSourceHandoff(),
    /** The downloads that run at once, shared with every worker that claims a queue row first. */
    private val downloadSlots: com.stash.core.data.sync.DownloadSlots = com.stash.core.data.sync.DownloadSlots(),
    private val soundCloudDownloads: SoundCloudDownloads? = null,
    /** Keeps the cover a download embeds as the song's cover on the phone, with its file. */
    private val downloadedArt: com.stash.data.download.files.DownloadedArtRecorder? = null,
    /** The names an edited song came with: every source below is asked by them, and the file gets the listener's. */
    private val songEdits: com.stash.core.data.library.SongEdits? = null,
) {

    // The extra buffer keeps intermediate tryEmit()s from being dropped whenever the
    // Main-thread collector is a step behind (8 parallel downloads emit every ~64 KB);
    // with replay = 1 alone, tryEmit failed as soon as one event was unread.
    private val _progress = MutableSharedFlow<DownloadProgress>(replay = 1, extraBufferCapacity = 64)

    /** Emits real-time progress snapshots for all in-flight downloads. */
    val progress: SharedFlow<DownloadProgress> = _progress.asSharedFlow()

    /**
     * The manager's own scope for album-art fetches started in
     * [downloadFromYouTube]. App-lifetime, instantiated inline like
     * BitchordClient's lookupScope (no Hilt ApplicationScope qualifier
     * exists in this codebase). The art deferred deliberately does NOT
     * become a child of the downloading coroutine: the async fires next
     * to the yt-dlp download so the fetch overlaps it instead of adding
     * its own network round-trip between download and embed, but the
     * attempt's early failure returns must not block on a fetch whose
     * blocking OkHttp call ignores coroutine cancellation. The success path
     * awaits the fetch at the embed; every way out of the attempt (saved,
     * failed, thrown, cancelled) then [Deferred.cancel]s it in one `finally`,
     * so it never outlives the attempt that started it.
     */
    private val artworkScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )

    companion object {
        private const val TAG = "DownloadManager"

        /**
         * Max lossless resolve→download→probe attempts per track. Each
         * duration-backstop rejection cools a source down and re-resolves;
         * the cap bounds that retry to the small set of lossless sources
         * (qbdlx, Tidal, + headroom) so it can't spin.
         */
        internal const val MAX_LOSSLESS_FAILOVER_ATTEMPTS = 3

        /**
         * A short random tag that gives each download attempt a temp file of
         * its own. Named by track id alone, two downloads of one track at
         * once (a double tap on Find in FLAC, or a tap while the FLAC upgrade
         * sweep reaches the same song) shared one file: the second open
         * truncated it under the first, and the interleaved FLAC, whose header
         * still probed fine, was committed as the download.
         */
        internal fun attemptTag(): String = java.util.UUID.randomUUID().toString().substring(0, 8)

        /**
         * The least a real JioSaavn file at [expectedKbps] measures: a fifth under
         * its nominal rate (96 → 77, 160 → 128, 320 → 256); real files measure just
         * over it. Rejects a lower variant or an error page. A 96 kbps preview
         * passes this for a 96 request, so the length check is what rejects it.
         */
        internal fun minJioSaavnBitrateKbps(expectedKbps: Int): Int = expectedKbps - expectedKbps / 5

        /**
         * Candidates [resolveUrl] verifies per search, best first. Only the top one
         * used to be, so a music video rejected on its length ended that search with
         * the song's audio right behind it (#533). Each verification makes at most
         * one player lookup, so this also caps those per search.
         */
        private const val MAX_VERIFIED_CANDIDATES_PER_QUERY = 3
    }

    /**
     * Downloads a single track through the full pipeline.
     *
     * @param track          The track to download.
     * @param preResolvedUrl Optional YouTube URL if already known (skips search).
     * @return A [TrackDownloadResult] with either the file path or a detailed error.
     */
    suspend fun downloadTrack(
        track: Track,
        preResolvedUrl: String? = null,
    ): TrackDownloadResult = downloadSlots.withSlot {
        val result = try {
            executeDownload(track, preResolvedUrl)
        } catch (e: Throwable) {
            // Cancellation or a throw from a later step: without this the row
            // kept its last live status (Downloading) indefinitely.
            emitProgress(track.id, 0f, DownloadStatus.FAILED)
            throw e
        }
        emitFinalStatus(track.id, result)
        result
    }

    /**
     * Ends [trackId]'s live progress with the status [result] implies. Every exit
     * gets one here: a Deferred track used to end on the lossless attempt's
     * DOWNLOADING, so Downloads showed it "Downloading" while it sat in
     * WAITING_FOR_LOSSLESS, and the pipeline's own terminal emits were tryEmit()s
     * a slow collector could lose. This one suspends rather than drop.
     */
    private suspend fun emitFinalStatus(trackId: Long, result: TrackDownloadResult) {
        val (progress, status) = when (result) {
            is TrackDownloadResult.Success -> 1f to DownloadStatus.COMPLETED
            is TrackDownloadResult.Unmatched -> 0f to DownloadStatus.UNMATCHED
            is TrackDownloadResult.Failed -> 0f to DownloadStatus.FAILED
            is TrackDownloadResult.Deferred -> 0f to DownloadStatus.DEFERRED
        }
        _progress.emit(DownloadProgress(trackId, progress, 0, status))
    }

    /**
     * Result of URL resolution: the accepted URL (or null) plus the best
     * rejected candidate's video ID for user preview on the unmatched screen.
     */
    private data class ResolveResult(val url: String?, val rejectedVideoId: String? = null)

    /** A search candidate that passed [verifyMatch], and the URL it passed with. */
    private data class VerifiedMatch(val match: com.stash.data.download.model.MatchResult, val url: String)

    /**
     * Executes the download pipeline for a single track.
     */
    private suspend fun executeDownload(row: Track, preResolvedUrl: String?): TrackDownloadResult {
        // From here on the song is looked for by the names it came with; what goes into its file is read from its row again.
        val track = asItCame(row)
        if (track.soundCloudId != null || track.source == com.stash.core.model.MusicSource.SOUNDCLOUD) {
            val result = soundCloudDownloads?.download(track) { progress ->
                emitProgress(track.id, progress, DownloadStatus.DOWNLOADING)
            } ?: TrackDownloadResult.Failed("SoundCloud download is unavailable")
            if (result is TrackDownloadResult.Success) {
                lyricsFetchTrigger.enqueueFor(track.id)
                emitProgress(track.id, 1f, DownloadStatus.COMPLETED)
            }
            return result
        }
        // Never search, match or look up a cloud song online: TrackDownloaderImpl copies it from
        // the user's cloud instead. Refused here too, whoever calls.
        if (track.source == com.stash.core.model.MusicSource.CLOUD) {
            return TrackDownloadResult.Failed("Cloud songs download from their cloud storage")
        }
        emitProgress(track.id, 0f, DownloadStatus.MATCHING)

        // The user's Download quality (Settings › Audio & Quality): what this download may save.
        // Streaming has its own Lossless switch; this is downloads only.
        val mode = losslessPrefs.downloadModeNow()
        val fallbackOn = losslessPrefs.youtubeFallbackEnabledNow()

        // A track whose audio the user picked in Failed Matches (#531) gets
        // exactly that video. The lossless and JioSaavn lookups match by
        // title/artist/album and likely chose the wrong recording in the
        // first place; the canonicalizer would swap the pick for another
        // video. "YouTube fallback off" still means no YouTube download in
        // Lossless and AAC mode: the row waits until the user turns it on
        // (LosslessRetryWorker leaves picked rows alone). Opus mode is YouTube.
        val pickedId = track.youtubeId
            ?.takeIf { track.matchPickedAt != null && it.isNotBlank() }
        if (pickedId != null) {
            if (mode != DownloadMode.OPUS && !fallbackOn) {
                Log.i(TAG, "deferring picked '${track.artist} - ${track.title}': fallback off")
                return TrackDownloadResult.Deferred(DownloadWaitReason.FALLBACK)
            }
            // A stored id is only built into a yt-dlp URL when it has the YouTube
            // video-id shape; any other leaves the track unmatched.
            val pickedUrl = YouTubeVideoId.watchUrl(pickedId)
            if (pickedUrl == null) Log.w(TAG, "track ${track.id}: picked id isn't a YouTube video id; leaving it unmatched")
            return downloadFromYouTube(track, ResolveResult(url = pickedUrl), opusOnly = mode == DownloadMode.OPUS)
        }

        return when (mode) {
            DownloadMode.LOSSLESS -> downloadLossless(track, preResolvedUrl, fallbackOn)
            DownloadMode.AAC -> downloadAac(track, preResolvedUrl, fallbackOn)
            // Opus (smallest): YouTube only, and always Opus: the YouTube quality picks the Opus
            // bitrate, never an AAC/m4a stream (Best and Max would otherwise prefer one).
            // No lossless, Tidal or JioSaavn lookup.
            DownloadMode.OPUS -> {
                Log.i(TAG, "Opus mode: YouTube for '${track.artist} - ${track.title}'")
                downloadFromYouTube(track, youTubeUrlFor(track, preResolvedUrl), opusOnly = true)
            }
        }
    }

    /**
     * Download quality "Lossless": FLAC first; with none, Tidal's AAC ("Tidal AAC when no FLAC"),
     * and only with the lossy fallback on, JioSaavn and then YouTube. Otherwise it waits for
     * lossless.
     */
    private suspend fun downloadLossless(
        track: Track,
        preResolvedUrl: String?,
        fallbackOn: Boolean,
    ): TrackDownloadResult {
        // Step 0: Lossless source attempt, for every track, regardless of whether
        // the caller supplied a preResolvedUrl. Stash Mix tracks get no override:
        // they used to try FLAC with lossless off, which handed FLAC files to a
        // user on Lossless off + Low quality (#521).
        //
        // Historical note: this block used to be wrapped in
        // `if (preResolvedUrl == null)`, which meant YT-Music synced
        // tracks (which always arrive with their video URL preset by
        // DiffWorker) silently bypassed lossless and downloaded as
        // 128kbps m4a. Lifting the guard means "Find in Lossless" semantics
        // apply to the initial sync path too — see 2026-05-12.
        // A fresh purpose: an ordinary download is never paced like a FLAC upgrade sweep
        // (only a sweep's purpose asks Tidal to pace), even when one runs inside a sweep.
        val losslessResult = withContext(LosslessDownloadPurpose()) { tryLosslessDownload(track) }
        if (losslessResult != null) return losslessResult
        // strict-FLAC: no lossless AND the lossy fallback is off, so defer instead of
        // pulling a lossy file from JioSaavn or YouTube. Applies to EVERY track, in every
        // build (#521; debug builds used to force the lossy chain here).
        if (!fallbackOn) {
            // Not while the day's lossless allowance is spent: the song has not
            // shown it has no FLAC, only that FLAC must wait for the reset, and
            // with the fallback off nothing lossy is saved meanwhile.
            if (losslessQuota.isSpent()) {
                Log.i(TAG, "deferring '${track.artist} - ${track.title}': daily lossless allowance spent, fallback off")
                return TrackDownloadResult.Deferred(DownloadWaitReason.RESET)
            }
            // Tidal AAC has its own switch ("Tidal AAC when no FLAC", checked by the
            // resolver), so it still runs with the lossy fallback off; nothing else does.
            return when (val aac = tidalAacStep(track)) {
                is AacStep.Saved -> aac.result
                is AacStep.Wait -> deferFor(track, aac.reason)
                AacStep.NoAac -> {
                    Log.i(TAG, "deferring '${track.artist} - ${track.title}': no FLAC or Tidal AAC, fallback off")
                    TrackDownloadResult.Deferred(DownloadWaitReason.LOSSLESS)
                }
            }
        }
        // The fallback is on: Tidal's 320 kbps AAC first (JioSaavn misses many of these
        // tracks), then JioSaavn, then YouTube. AAC stays outside the lossless registry: it
        // must never satisfy a strict-lossless request. Only a definite "no AAC" (or a spent
        // day) goes on to them: Tidal busy waits and tries again.
        when (val aac = tidalAacStep(track)) {
            is AacStep.Saved -> return aac.result
            is AacStep.Wait -> if (aac.reason != TidalAac.Reason.SPENT && !isStashMixTrack(track.id)) {
                return deferFor(track, aac.reason)
            }
            AacStep.NoAac -> Unit
        }
        return downloadLossyFallback(track, preResolvedUrl)
    }

    /**
     * Download quality "AAC 320": Tidal's 320 kbps AAC for every song, even one it has in FLAC
     * (`?aac=only`). No lossless lookup at all, so no lossless relay is asked. With no AAC on
     * Tidal: JioSaavn and then YouTube when the lossy fallback is on, otherwise the download
     * waits ("Not available as AAC yet") and the retry sweep asks Tidal again later.
     */
    private suspend fun downloadAac(
        track: Track,
        preResolvedUrl: String?,
        fallbackOn: Boolean,
    ): TrackDownloadResult {
        when (val aac = tidalAacStep(track, aacOnly = true)) {
            is AacStep.Saved -> return aac.result
            is AacStep.Wait -> {
                // A spent day follows the fallback; busy, paced or failed waits whatever it is
                // (but a Stash Mix song takes the lossy copy now, so a rotating mix doesn't empty out).
                val goLossy = fallbackOn && (aac.reason == TidalAac.Reason.SPENT || isStashMixTrack(track.id))
                if (!goLossy) return deferFor(track, aac.reason)
            }
            AacStep.NoAac -> if (!fallbackOn) {
                Log.i(TAG, "deferring '${track.artist} - ${track.title}': not available as AAC yet, fallback off")
                return TrackDownloadResult.Deferred(DownloadWaitReason.AAC)
            }
        }
        return downloadLossyFallback(track, preResolvedUrl)
    }

    /** The wait for a Tidal AAC step that got no answer: the reset for a spent day, else Tidal busy. */
    private fun deferFor(track: Track, reason: TidalAac.Reason): TrackDownloadResult.Deferred {
        val wait = if (reason == TidalAac.Reason.SPENT) DownloadWaitReason.RESET else DownloadWaitReason.TIDAL_BUSY
        Log.i(TAG, "deferring '${track.artist} - ${track.title}': Tidal AAC ${reason.name.lowercase()}, waits (${wait.code})")
        return TrackDownloadResult.Deferred(wait)
    }

    /** What the Tidal AAC step came to. */
    internal sealed interface AacStep {
        /** Saved as Tidal AAC. */
        data class Saved(val result: TrackDownloadResult) : AacStep

        /** Tidal has no AAC of it (or its file failed the checks): the next rung, if allowed. */
        data object NoAac : AacStep

        /** No answer from Tidal yet ([reason]): the download waits, never the lossy fallback. */
        data class Wait(val reason: TidalAac.Reason) : AacStep
    }

    /** The lossy fallback: JioSaavn's AAC, then YouTube. */
    private suspend fun downloadLossyFallback(track: Track, preResolvedUrl: String?): TrackDownloadResult {
        tryJioSaavnDownload(track)?.let { return it }
        return downloadFromYouTube(track, youTubeUrlFor(track, preResolvedUrl))
    }

    /**
     * The YouTube URL to download. A queued URL counts only when it is a YouTube watch link
     * whose id has the video-id shape, and yt-dlp gets the link rebuilt from that id (on
     * music.youtube.com for a YouTube Music link, which is what sync queues). Without one,
     * the track is searched for ([resolveUrl]).
     */
    private suspend fun youTubeUrlFor(track: Track, preResolvedUrl: String?): ResolveResult {
        if (preResolvedUrl == null) return resolveUrl(track)
        val queuedUrl = YouTubeVideoId.rebuildWatchUrl(preResolvedUrl)
        if (queuedUrl == null) {
            Log.w(TAG, "track ${track.id}: queued URL isn't a YouTube watch link with a video id; leaving it unmatched")
        }
        return ResolveResult(url = queuedUrl)
    }

    /** The YouTube rung: download [resolveResult]'s URL with yt-dlp, tag it, and file it. */
    private suspend fun downloadFromYouTube(
        track: Track,
        resolveResult: ResolveResult,
        opusOnly: Boolean = false,
    ): TrackDownloadResult {
        if (resolveResult.url == null) {
            emitProgress(track.id, 0f, DownloadStatus.UNMATCHED)
            return TrackDownloadResult.Unmatched(rejectedVideoId = resolveResult.rejectedVideoId)
        }
        val youtubeUrl = resolveResult.url

        // If resolveUrl routed through YtLibraryCanonicalizer, the DB
        // now has the ATV's refreshed title/album/album_art/duration —
        // but the `track` object passed in here is still the stale
        // in-memory copy from TrackDownloadWorker. Re-fetch so
        // commitDownload's filename derivation uses the new title.
        // Fallback to the original in-memory track if the row was
        // deleted mid-flight (rare; better to still download than bail).
        val effectiveTrack = trackDao.getById(track.id)?.toDomain() ?: track
        if (effectiveTrack.title != track.title) {
            Log.i(
                TAG,
                "executeDownload: track metadata refreshed by canonicalizer " +
                    "'${track.title}' → '${effectiveTrack.title}'",
            )
        }

        emitProgress(track.id, 0.1f, DownloadStatus.DOWNLOADING)

        // Step 2: Get quality args from user preferences
        val qualityTier = qualityPrefs.qualityTier.first()
        val qualityArgs = if (opusOnly) qualityTier.toOpusYtDlpArgs() else qualityTier.toYtDlpArgs()

        // Album art runs concurrently with the download. It used to sit
        // BETWEEN download and embed, adding its own network round-trip to
        // the track's wall-clock time; the embed needs it only once the
        // download has finished, so it now overlaps the whole download
        // instead. A failure inside the art job resolves to null exactly as
        // before — we never block a download on the art server.
        //
        // Runs on [artworkScope], not as a child of this attempt (see the
        // scope's doc), so nothing ties its life to this attempt but the
        // `finally` below. A request already on the wire still finishes into
        // [AlbumArtCache] — pure atomic cacheDir bytes, there for the retry
        // and for the album's other songs. The success path awaits the
        // deferred at the metadata embed, by which time it usually finished
        // during the download.
        //
        // A row with no cover address takes the video's own thumbnail: the file
        // and the cover kept on the phone are never left without one.
        val artTrack = effectiveTrack.withArtFallback(youTubeCoverFor(youtubeUrl))
        val artDeferred = artworkScope.async {
            runCatching { albumArtCache.resolveArt(artTrack) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrNull()
        }
        // One place for every way out: a failed download, a throw, and a
        // cancel (the user's Stop, or WorkManager stopping the worker when
        // Wi-Fi is lost) all end the fetch with the attempt. Cancelling a
        // fetch that already finished does nothing.
        return try {
            ytDlpDownloadAndFile(track, effectiveTrack, youtubeUrl, qualityArgs, artDeferred)
        } finally {
            artDeferred.cancel()
        }
    }

    /**
     * [downloadFromYouTube]'s download, tagging and filing. [artDeferred] is the
     * cover fetch started alongside it: awaited at the embed, and ended by the
     * caller however this returns or throws.
     */
    private suspend fun ytDlpDownloadAndFile(
        track: Track,
        effectiveTrack: Track,
        youtubeUrl: String,
        qualityArgs: List<String>,
        artDeferred: kotlinx.coroutines.Deferred<File?>,
    ): TrackDownloadResult {
        // Step 3: Download via yt-dlp
        val tempDir = fileOrganizer.getTempDir()
        val tempFilename = "dl_${track.id}_${attemptTag()}"

        val dlResult = downloadExecutor.download(
            url = youtubeUrl,
            outputDir = tempDir,
            filename = tempFilename,
            qualityArgs = qualityArgs,
            onProgress = { progress ->
                emitProgress(track.id, 0.1f + progress * 0.7f, DownloadStatus.DOWNLOADING)
            },
        )

        val downloadedFile = when (dlResult) {
            is DownloadResult.Success -> dlResult.file
            is DownloadResult.YtDlpError -> {
                emitProgress(track.id, 0f, DownloadStatus.FAILED)
                return TrackDownloadResult.Failed("yt-dlp: ${ytDlpFailureText(dlResult.message)}")
            }
            is DownloadResult.NoOutput -> {
                emitProgress(track.id, 0f, DownloadStatus.FAILED)
                val detail = buildString {
                    append("yt-dlp produced no output file.")
                    dlResult.stderr?.let { append(" stderr: ${ytDlpFailureText(it, max = 300)}") }
                }
                return TrackDownloadResult.Failed(detail)
            }
            is DownloadResult.Error -> {
                emitProgress(track.id, 0f, DownloadStatus.FAILED)
                return TrackDownloadResult.Failed("Error: ${dlResult.message}")
            }
        }

        // The message TrackDownloaderImpl gave the same junk when it found it
        // after the commit, so the worker classifies and retries it as before.
        if (!acceptBeforeCommit(downloadedFile, effectiveTrack, "yt-dlp")) {
            emitProgress(track.id, 0f, DownloadStatus.FAILED)
            return TrackDownloadResult.Failed("Downloaded file too small — discarded as a failed download")
        }
        // No download is kept as the song when its audio is a clip of it (clipAt), from any source.
        audioDurationExtractor.clipAt(downloadedFile.absolutePath, effectiveTrack.durationMs)?.let { clip ->
            Log.w(TAG, "yt-dlp: '${effectiveTrack.artist} - ${effectiveTrack.title}' is a clip ($clip); not kept")
            runCatching { downloadedFile.delete() }
            emitProgress(track.id, 0f, DownloadStatus.FAILED)
            return TrackDownloadResult.Failed("Downloaded file is a ${clip.playsMs / 1000} s clip of the song — discarded")
        }

        // From here until the commit moves it into the library, the temp file
        // is this attempt's alone: every attempt names its own, so one that a
        // failed commit or a cancel left behind was never reused or cleaned,
        // one leftover per retry. The finally deletes it unless the commit
        // took it (commitDownload deletes it then). File.delete doesn't
        // suspend, so it runs even when the coroutine is cancelled.
        var committedFile = false
        var art: File? = null
        var tagged = false
        val committed = try {
            // Embed clean Stash-side tags + cover art into the file before
            // commit. yt-dlp's --embed-metadata leaves YouTube-flavoured tags
            // (uploader, video title); our pass overwrites them with the clean
            // Spotify/YT-Music identity already on the Track row. Failure is
            // non-fatal: the file remains playable and yt-dlp's fallback tags
            // stay in place. A cancel is not a failure: it propagates.
            art = artDeferred.await()
            runCatching { metadataEmbedder.embedMetadata(downloadedFile, effectiveTrack, art) }
                .onSuccess { tagged = true }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Log.w(TAG, "metadata embed failed for ${track.id}: ${it.message}")
                }

            // Metadata + cover art written above by MetadataEmbedder. yt-dlp's
            // --embed-metadata still runs as a fallback layer (see toYtDlpArgs).

            emitProgress(track.id, 0.9f, DownloadStatus.PROCESSING)

            // Step 4: Move to organized destination (internal or user-selected SAF target).
            fileOrganizer.commitDownload(
                tempFile = downloadedFile,
                artist = effectiveTrack.artist,
                album = effectiveTrack.album.ifEmpty { null },
                title = effectiveTrack.title,
                format = downloadedFile.extension,
                trackId = track.id,
            ).also { committedFile = true }
        } finally {
            if (!committedFile) runCatching { downloadedFile.delete() }
        }

        // The previous file, when the canonicalizer renamed the track (new
        // title → new path), is deleted by the download worker once the row
        // records the new file (TrackFileReplacement), for every source.

        Log.i(TAG, "Downloaded: ${effectiveTrack.artist} - ${effectiveTrack.title} → ${committed.filePath}")
        downloadedArt?.keepFor(track.id, art)
        stampTaggedIf(tagged, track.id)
        // v0.9.36 lyrics integration: fire the post-download lyrics fetch
        // on the same success boundary as the metadata stamp so any track
        // that survives to a stamped state also gets a lyrics-fetch attempt.
        lyricsFetchTrigger.enqueueFor(track.id)
        emitProgress(track.id, 1f, DownloadStatus.COMPLETED)
        return TrackDownloadResult.Success(committed.filePath)
    }

    /**
     * Marks [trackId]'s file tagged (`metadata_embedded_at`), only when its tag pass succeeded. A file
     * whose pass failed is left unmarked, so the background re-tag (MetadataBackfillWorker) tries it
     * again; that pass runs once per app version and marks a second failure for good, so it can't loop.
     */
    private suspend fun stampTaggedIf(tagged: Boolean, trackId: Long) {
        if (!tagged) {
            Log.w(TAG, "track $trackId: its tag pass failed; left for the background re-tag")
            return
        }
        runCatching { trackDao.setMetadataEmbeddedAt(trackId, System.currentTimeMillis()) }
            .onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.w(TAG, "setMetadataEmbeddedAt failed for $trackId: ${it.message}")
            }
    }

    /**
     * Checks [file], a fetched temp file, BEFORE it is committed. A
     * "successful" fetch can still be junk (a ~274-byte yt-dlp error body, an
     * error page saved as audio). Committed first, it took the place of the
     * song's own library file whenever it landed on the same name (a
     * re-download or upgrade usually does), and the check after the commit
     * (TrackDownloaderImpl) then deleted the very file the row records, so the
     * song had none. [LocalFileOps.acceptDownloadOrDelete] deletes the junk.
     * Search and the wrong-match swap check their temp file the same way.
     */
    private fun acceptBeforeCommit(file: File, track: Track, source: String): Boolean {
        if (localFileOps.acceptDownloadOrDelete(file.absolutePath)) return true
        Log.w(TAG, "$source: discarded too-small download for '${track.artist} - ${track.title}': ${file.name}")
        return false
    }

    /**
     * Attempts to fetch [track] from a registered [LosslessSource]
     * (the listener's own Qobuz account, then Tidal) ahead of the YouTube path.
     *
     * Returns a successful [TrackDownloadResult.Success] when a source
     * matched + the file fetched + commit succeeded — or null in every
     * other case so the caller can fall through to yt-dlp without
     * try/catch noise. Failures here are NEVER returned as
     * [TrackDownloadResult.Failed]: that would surface as a hard error
     * on the user's sync screen even though yt-dlp can almost always
     * succeed where lossless can't (region locks, deep cuts, niche
     * uploads). The whole point of lossless-first is that it's
     * advisory — if it works we win, if it doesn't we behave exactly
     * as if it weren't enabled.
     *
     * Files land in the same on-disk location format as a yt-dlp
     * download, just with a `.flac` extension instead of `.opus`. The
     * existing [MetadataEmbedder] handles FLAC tagging because ffmpeg
     * `-c copy` is container-agnostic.
     */
    /**
     * True when [trackId] appears in any active Stash Mix playlist. Used
     * for the Tidal-wait exemptions in [executeDownload]. Returns false on
     * any DB error: a failed lookup just means the track waits like any other.
     */
    private suspend fun isStashMixTrack(trackId: Long): Boolean =
        runCatching { playlistDao.isTrackInStashMix(trackId) }
            .onFailure { Log.w(TAG, "isTrackInStashMix lookup failed for $trackId", it) }
            .getOrDefault(false)

    internal suspend fun tryJioSaavnDownload(track: Track): TrackDownloadResult? {
        val query = TrackQuery(
            artist = track.artist,
            title = track.title,
            album = track.album.takeIf { it.isNotBlank() },
            durationMs = track.durationMs.takeIf { it > 0 },
            explicit = track.explicit,
            trackId = track.id,
        ).forLibrarySource(track.source, track.musicVideoType, hasVideoId = !track.youtubeId.isNullOrBlank())
        // JioSaavnMatcher ignores durationReliable and only matches within max(8 s, 3%) of the
        // row's length, so its file is held to that same window ([lossyAacLengthMatches] with a
        // reliable length) and a match here is never fetched to be thrown away.

        val match = try {
            // The Download quality picker sets the JioSaavn variant too.
            jioSaavnResolver.resolve(query, qualityPrefs.qualityTier.first().toJioSaavnKbps())
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "JioSaavn resolve failed for '${track.artist} - ${track.title}'", error)
            null
        } ?: return null

        return downloadLossyAac(track, match, label = "JioSaavn", tempPrefix = "jiosaavn")
    }

    /** Tidal's 320 kbps AAC ([TidalAacResolver]); fetched and checked exactly like JioSaavn. */
    /** The Tidal AAC step's file when it saved one, else null (tests). */
    internal suspend fun tryTidalAacDownload(track: Track, aacOnly: Boolean = false): TrackDownloadResult? =
        (tidalAacStep(track, aacOnly) as? AacStep.Saved)?.result

    /** Tidal's 320 kbps AAC ([TidalAacResolver]); fetched and checked exactly like JioSaavn. */
    internal suspend fun tidalAacStep(track: Track, aacOnly: Boolean = false): AacStep {
        val query = TrackQuery(
            artist = track.artist,
            title = track.title,
            album = track.album.takeIf { it.isNotBlank() },
            isrc = track.isrc,
            durationMs = track.durationMs.takeIf { it > 0 },
            explicit = track.explicit,
            trackId = track.id,
        ).forLibrarySource(track.source, track.musicVideoType, hasVideoId = !track.youtubeId.isNullOrBlank())
        // The query has the words, ISRC and length TidalStreamResolver asks with for this row
        // (both through forLibrarySource), so it reads the same cached Tidal match the
        // stream played. A YouTube music-video row's length is the video's: the matcher allows
        // it 40% off, and so does the file check ([lossyAacLengthMatches]). It used to be held
        // to max(8 s, 3%) and then skipped outright, so a song that streamed as Tidal AAC came
        // down as YouTube Opus, or waited for FLAC with the fallback off.
        // The retry sweep may have found it a moment ago: take that answer, don't ask again.
        val match = handoff.take(track.id, ResolvedSourceHandoff.Kind.TIDAL_AAC) ?: when (
            val found = try {
                tidalAacResolver.resolve(query, aacOnly = aacOnly)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Tidal AAC resolve failed for '${track.artist} - ${track.title}'", error)
                TidalAac.Unavailable(TidalAac.Reason.FAILED, 0L)
            }
        ) {
            is TidalAac.Found -> found.source
            TidalAac.NoAac -> return AacStep.NoAac
            is TidalAac.Unavailable -> return AacStep.Wait(found.reason)
        }
        var fetchFailed = false
        val saved = downloadLossyAac(
            track,
            match,
            label = "Tidal",
            tempPrefix = "tidalaac",
            lengthReliable = query.durationReliable,
            onFetchFailed = { fetchFailed = true },
        )
        return when {
            saved != null -> AacStep.Saved(saved)
            // The CDN didn't deliver: no verdict on the song, try again later.
            fetchFailed -> AacStep.Wait(TidalAac.Reason.FAILED)
            // The file failed the checks (codec, bitrate, length): not this song's AAC.
            else -> AacStep.NoAac
        }
    }

    /**
     * Fetches an AAC [match] to a temp .m4a, checks codec/bitrate/duration, and
     * finalizes it. Shared by JioSaavn and Tidal AAC; null = try the next rung.
     *
     * @param lengthReliable whether the row's length is the song's; see [lossyAacLengthMatches].
     * @param onFetchFailed called when the file could not be fetched (as opposed to rejected).
     */
    private suspend fun downloadLossyAac(
        track: Track,
        match: SourceResult,
        label: String,
        tempPrefix: String,
        lengthReliable: Boolean = true,
        onFetchFailed: () -> Unit = {},
    ): TrackDownloadResult? {
        emitProgress(track.id, 0.1f, DownloadStatus.DOWNLOADING)
        val tempFile = File(fileOrganizer.getTempDir(), "${tempPrefix}_${track.id}_${attemptTag()}.m4a")
        val fetched = losslessUrlDownloader.download(
            source = match,
            destination = tempFile,
            onProgress = { read, total ->
                val fraction = if (total > 0L) read.toFloat() / total else 0f
                emitProgress(track.id, 0.1f + fraction * 0.7f, DownloadStatus.DOWNLOADING)
            },
        ).getOrElse { error ->
            if (error is kotlinx.coroutines.CancellationException) throw error
            Log.w(TAG, "$label fetch failed for '${track.artist} - ${track.title}': ${error.message}")
            runCatching { tempFile.delete() }
            onFetchFailed()
            return null
        }
        if (!acceptBeforeCommit(fetched, track, label)) return null

        val metadata = audioDurationExtractor.extract(fetched.absolutePath)
        val durationValid = lossyAacLengthMatches(metadata?.durationMs, track.durationMs, lengthReliable)
        val codecValid = metadata?.format == "aac"
        val bitrateValid = metadata != null &&
            metadata.bitrateKbps >= minJioSaavnBitrateKbps(match.format.bitrateKbps)
        // The length above is the header's: a clip under the song's header passes it (clipAt).
        val clip = audioDurationExtractor.clipAt(fetched.absolutePath, track.durationMs, headerMs = metadata?.durationMs)
        if (!codecValid || !bitrateValid || !durationValid || clip != null) {
            Log.w(
                TAG,
                "$label media rejected for '${track.artist} - ${track.title}': " +
                    "format=${metadata?.format}, bitrate=${metadata?.bitrateKbps} " +
                    "(asked ${match.format.bitrateKbps}), " +
                    "duration=${metadata?.durationMs}, expected=${track.durationMs} " +
                    "(${if (lengthReliable) "song length" else "video length"})" +
                    (clip?.let { ", a clip: $it" } ?: ""),
            )
            runCatching { fetched.delete() }
            return null
        }

        emitProgress(track.id, 0.85f, DownloadStatus.PROCESSING)
        val effectiveTrack = trackDao.getById(track.id)?.toDomain() ?: track
        return when (
            val finalized = trackFinalizer.finalizeFile(
                sourceFile = fetched,
                // A row with no cover address takes the source's own cover for the file.
                track = effectiveTrack.withArtFallback(match.coverArtUrl),
                format = match.format,
                // Tidal's AAC comes with Tidal's own details (JioSaavn gives none): its tags and cover.
                catalog = CatalogFileTags.of(match.sourceId, match.catalog),
            )
        ) {
            is TrackFinalizer.FinalizeResult.Success -> {
                Log.i(
                    TAG,
                    "$label AAC downloaded: ${effectiveTrack.artist} - ${effectiveTrack.title} " +
                        "-> ${finalized.committed.filePath}",
                )
                match.coverArtUrl?.let { url ->
                    runCatching {
                        val existingArt = trackDao.getById(effectiveTrack.id)?.albumArtUrl
                        if (existingArt.isNullOrBlank() ||
                            com.stash.core.common.ArtUrlUpgrader.isYouTubeVideoThumbnail(existingArt)
                        ) {
                            trackDao.updateAlbumArtUrl(effectiveTrack.id, url)
                        }
                    }.onFailure { error ->
                        Log.w(TAG, "$label album-art update failed for ${effectiveTrack.id}: ${error.message}")
                    }
                }
                loudnessMeasurer.measureAndPersistInBackground(
                    trackId = track.id,
                    file = File(finalized.committed.filePath),
                )
                downloadedArt?.record(track.id, finalized.keptArtPath)
                stampTaggedIf(finalized.tagged, track.id)
                lyricsFetchTrigger.enqueueFor(track.id)
                emitProgress(track.id, 1f, DownloadStatus.COMPLETED)
                TrackDownloadResult.Success(finalized.committed.filePath)
            }
            is TrackFinalizer.FinalizeResult.Failed -> {
                Log.w(TAG, "$label finalize failed for ${track.id}: ${finalized.message}")
                runCatching { fetched.delete() }
                null
            }
        }
    }

    private suspend fun asItCame(track: Track): Track = songEdits?.asItCame(track) ?: track

    internal suspend fun tryLosslessDownload(row: Track, forced: Boolean = false): TrackDownloadResult? {
        val track = asItCame(row) // "Find in FLAC" comes straight here.
        val query = TrackQuery(
            artist = track.artist,
            title = track.title,
            album = track.album.takeIf { it.isNotBlank() },
            isrc = track.isrc,
            durationMs = track.durationMs.takeIf { it > 0 },
            explicit = track.explicit,
            spotifyUri = track.spotifyUri,
            trackId = track.id,
        ).forLibrarySource(track.source, track.musicVideoType, hasVideoId = !track.youtubeId.isNullOrBlank())

        // Bounded failover loop: the duration backstop can reject a degraded
        // source's preview-stub and record it degraded, after which the
        // registry skips it — so we re-resolve to reach the next lossless
        // source. Capped so a pathologically-degrading set can't spin.
        // Sources whose keep failed in this call (a Mornye extension that could not give the song, or had no free slot):
        // left out of the next attempt, so the next source is tried instead of the same keep again.
        val keepFailedSources = mutableSetOf<String>()
        repeat(MAX_LOSSLESS_FAILOVER_ATTEMPTS) {
        // The retry sweep may have found it a moment ago: take that answer, don't ask again.
        val match: SourceResult = handoff.take(track.id, ResolvedSourceHandoff.Kind.LOSSLESS) ?: runCatching {
            kotlinx.coroutines.withContext(com.stash.data.download.lossless.SkipLosslessSources(keepFailedSources.toSet())) {
                losslessRegistry.resolve(query)
            }
        }
            .onFailure { e ->
                // A stop lands here more than anywhere (the resolve is the long network
                // wait). Swallowing it ran the lossy fallbacks for a cancelled download.
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "lossless registry threw for '${track.artist} - ${track.title}'", e)
            }
            .getOrNull() ?: return null
        // A lossless copy exists. If the fetch or the save below fails, the null we return
        // is not "no match", and the FLAC upgrade sweep reads this to tell the two apart.
        kotlinx.coroutines.currentCoroutineContext()[LosslessDownloadPurpose]?.matchFound = true

        Log.d(
            TAG,
            "lossless match: ${match.sourceId} for '${track.artist} - ${track.title}' " +
                "(${match.format.codec} ${match.format.bitsPerSample}bit/${match.format.sampleRateHz}Hz, " +
                "confidence=${"%.2f".format(match.confidence)}" +
                if (forced) ", forced=upgrade)" else ")",
        )

        emitProgress(track.id, 0.1f, DownloadStatus.DOWNLOADING)

        // Choose extension from the source's stated codec rather than
        // hardcoding "flac" — sources may legitimately return "alac",
        // "mp3", etc. and the file organizer just plumbs through.
        val ext = match.format.fileExtension.lowercase()
            .ifBlank { match.format.codec.lowercase().ifBlank { "flac" } }
        val tempFile = File(fileOrganizer.getTempDir(), "lossless_${track.id}_${attemptTag()}.$ext")

        val fetched = losslessUrlDownloader.download(
            // The song's length goes with it: a DASH answer far shorter than the song (a preview) is
            // refused before a segment of it is fetched.
            source = match.copy(songMs = track.durationMs.coerceAtLeast(0L)),
            destination = tempFile,
            onProgress = { read, total ->
                val frac = if (total > 0) read.toFloat() / total else 0f
                emitProgress(track.id, 0.1f + frac * 0.7f, DownloadStatus.DOWNLOADING)
            },
        ).getOrElse { e ->
            // An add-on's failure by class only: its message can name the media host.
            val why = if (LosslessUrlDownloader.isAddonSource(match.sourceId)) e.javaClass.simpleName else e.message
            Log.w(TAG, "lossless fetch failed for '${track.artist} - ${track.title}': $why")
            runCatching { tempFile.delete() }
            // The file was not the format its add-on said it was (a lossy file under "lossless",
            // review-882 M9): cooled down like a source that served a sample, and the next
            // lossless source gets its turn.
            // The same for a fetch the add-on media client refused (it pointed at the user's own
            // network: asking again asks for the same refusal) and for one that outlasted its
            // time limit (round 2, F7 and F2).
            // A preview answer (its DASH manifest is a clip of the song) is the same: not the song.
            if (e is LosslessUrlDownloader.MornyeKeepFailed) {
                // Nobody's fault to record: the next source is tried (this one is left out of the next attempt). A keep that
                // ran past its time limit lands here too, and is deliberately NOT recordDegraded like TookTooLongException: its
                // time was spent in the engine (a queue, extension work, a copy), which says little of the extension's files,
                // and a 14-day cool-down for one slow song would turn the next lossless syncs lossy.
                keepFailedSources += match.sourceId
                return@repeat
            }
            if (e is LosslessUrlDownloader.NotTheStatedFormatException || e is LosslessUrlDownloader.PreviewException) {
                // Settings › Add-ons says this one: "Sent a file that wasn't what it said".
                losslessHealthGate.recordWrongFile(match.sourceId)
                return@repeat
            }
            if (e is LosslessUrlDownloader.TookTooLongException || LosslessUrlDownloader.isGuardRefusal(e)) {
                losslessHealthGate.recordDegraded(match.sourceId)
                return@repeat
            }
            return null
        }
        // A junk body probes as "unknown length", which the duration backstop
        // lets through, so it is checked here. A failed fetch, like the one above.
        if (!acceptBeforeCommit(fetched, track, "lossless")) return null

        // Duration backstop (degradation detection): a degraded source can
        // serve a 30s preview whose URL lacked the `range=` marker the
        // inspector keys on. Probe the fetched file; if it's a sample-length
        // stub far short of the known duration, reject it, cool the source
        // down, and re-resolve so the registry fails over to the next source.
        // Judged by what its frames run, not only its header: Tidal's preview of
        // "Linger" kept the song's 4:35 header over 0:30 of audio, and passed (clipAt).
        val clip = audioDurationExtractor.clipAt(fetched.absolutePath, track.durationMs)
        if (clip != null) {
            Log.w(
                TAG,
                "duration backstop: ${match.sourceId} returned a clip ($clip) " +
                    "for '${track.artist} - ${track.title}' — rejecting + failing over",
            )
            // A stub far shorter than the song is a file that wasn't what it was said to be.
            losslessHealthGate.recordWrongFile(match.sourceId)
            runCatching { fetched.delete() }
            return@repeat
        }

        emitProgress(track.id, 0.85f, DownloadStatus.PROCESSING)

        // Re-fetch the track so any canonicalizer-driven refresh of
        // album_artist (or other tag-bearing fields) that landed between
        // sync and download is picked up before TrackFinalizer embeds
        // tags. Mirrors the pattern in executeDownload (line ~199).
        // Fallback to the in-memory copy if the row was deleted mid-flight.
        val effectiveTrack = trackDao.getById(track.id)?.toDomain() ?: track

        // Delegate embed + commit + probe to the shared TrackFinalizer.
        // TrackFinalizer is stateless w.r.t. DB — all DB writes remain here
        // so the full domain Track (spotifyUri, isrc, album, explicit, etc.)
        // is preserved without being funnelled through a thinner data class.
        // A song kept from a Mornye extension: the library records what the engine says the file is, not the guess.
        val keptFormat = match.mornyeKeep?.kept?.get()?.let { k ->
            match.format.copy(
                sampleRateHz = k.sampleRate ?: match.format.sampleRateHz,
                bitsPerSample = k.bitDepth ?: match.format.bitsPerSample,
            )
        } ?: match.format
        val finalized = trackFinalizer.finalizeFile(
            sourceFile = fetched,
            // A row with no cover address takes the source's own cover for the file.
            track = effectiveTrack.withArtFallback(match.coverArtUrl),
            format = keptFormat,
            // A trusted catalog's own title, artist, album and cover go into the file, whatever the
            // row holds (a YouTube title and video frame): the file says what its audio is. The kept
            // cover recorded below is then the catalog's too, also over one kept from an earlier
            // YouTube download of the song (a FLAC upgrade).
            catalog = CatalogFileTags.of(match.sourceId, match.catalog),
        )
        when (finalized) {
            is TrackFinalizer.FinalizeResult.Success -> {
                Log.i(
                    TAG,
                    "Lossless downloaded (${match.sourceId}): ${effectiveTrack.artist} - ${effectiveTrack.title}" +
                        " → ${finalized.committed.filePath}",
                )

                // Persist album art surfaced by the source's catalog API.
                // We OVERWRITE when the stored URL is blank OR is a YouTube
                // *video* thumbnail (`i.ytimg.com/vi/...`) — both YOUTUBE-
                // sourced rows AND Spotify rows that got deduped against a
                // YT-Music match can carry these. We leave other URLs alone
                // (proper YT Music catalog art on lh3.googleusercontent.com,
                // Spotify scdn art) since those are generally fine.
                // Mirrors PlayerRepositoryImpl's on-stream art swap (A1) for
                // the download path. Failure here is non-fatal — file is on
                // disk and playable; only the visual is degraded.
                match.coverArtUrl?.let { url ->
                    runCatching {
                        val existingArt = trackDao.getById(effectiveTrack.id)?.albumArtUrl
                        val needsUpgrade = existingArt.isNullOrBlank() ||
                            com.stash.core.common.ArtUrlUpgrader.isYouTubeVideoThumbnail(existingArt)
                        if (needsUpgrade) {
                            trackDao.updateAlbumArtUrl(effectiveTrack.id, url)
                        }
                    }.onFailure { e ->
                        Log.w(TAG, "lossless: album-art update failed for ${effectiveTrack.id}: ${e.message}")
                    }
                }

                // Trigger loudness measurement off the download thread. The
                // measurement (~25–50 s of ffmpeg ebur128) used to run
                // synchronously inside TrackFinalizer and serialised entire
                // albums behind it. Now it's fire-and-forget: the DB row
                // gets updated whenever the background scan completes, the
                // download flow returns immediately.
                loudnessMeasurer.measureAndPersistInBackground(
                    trackId = track.id,
                    file = File(finalized.committed.filePath),
                )

                downloadedArt?.record(track.id, finalized.keptArtPath)
                stampTaggedIf(finalized.tagged, track.id)
                // v0.9.36 lyrics integration: mirrors the yt-dlp branch in
                // executeDownload — enqueue lyrics on the same success
                // boundary as the metadata stamp.
                lyricsFetchTrigger.enqueueFor(track.id)
                emitProgress(track.id, 1f, DownloadStatus.COMPLETED)
                return TrackDownloadResult.Success(finalized.committed.filePath)
            }
            is TrackFinalizer.FinalizeResult.Failed -> {
                Log.w(TAG, "lossless finalize failed for ${track.id}: ${finalized.message}")
                // fetched is managed by TrackFinalizer's internal runCatching;
                // if commitDownload threw, the temp file may still be on disk.
                // Best-effort cleanup to avoid leaving orphans in the temp dir.
                runCatching { fetched.delete() }
                return null  // fall through to yt-dlp — same semantics as before
            }
        }
        }
        // Every failover attempt this call rejected its source on the
        // duration backstop → yt-dlp fallthrough (same null semantics).
        Log.w(
            TAG,
            "lossless: exhausted failover attempts for '${track.artist} - ${track.title}'",
        )
        return null
    }

    /**
     * Resolves a YouTube URL for the given track by trying multiple search
     * strategies in order of expected quality. Stops as soon as one produces
     * a match above the auto-accept threshold.
     *
     * Strategies (in order):
     * 1. Original full query: "Artist Title (feat. X) [Remaster]"
     * 2. Without parentheticals: "Artist Title"
     * 3. Without remaster/deluxe suffixes: "Artist Title"
     * 4. With dash separator: "Artist - Title"
     *
     * Each search verifies up to [MAX_VERIFIED_CANDIDATES_PER_QUERY] candidates
     * above the auto-accept threshold, best first, and stops at the first that
     * passes [verifyMatch].
     *
     * @return A [ResolveResult] with the best-matching YouTube URL, or null URL
     *         with the best rejected candidate's video ID if no match was accepted.
     */
    private suspend fun resolveUrl(track: Track): ResolveResult {
        // If we already have a YouTube ID, use it directly — except for
        // YT-library-sourced tracks, which get canonicalized: the imported
        // videoId may point at an OMV / UGC / PODCAST, and the canonicalizer
        // swaps it for the ATV master when one exists. Spotify-sourced
        // tracks with a youtubeId have already been through the scorer +
        // verifyMatch gates on a previous sync, so they skip the canonicalizer
        // to avoid pointless re-search work.
        track.youtubeId?.let { videoId ->
            // Built into a URL only with the YouTube video-id shape; any other
            // stored id leaves the track unmatched, never searched around.
            val watchUrl = YouTubeVideoId.watchUrl(videoId) ?: run {
                Log.w(TAG, "resolveUrl: track ${track.id}'s stored id isn't a YouTube video id; leaving it unmatched")
                return ResolveResult(url = null)
            }
            val url = if (track.source == MusicSource.YOUTUBE) {
                ytLibraryCanonicalizer.canonicalize(track, videoId)
            } else {
                watchUrl
            }
            return ResolveResult(url = url)
        }

        // Track the best rejected candidate across all strategies so users can
        // preview it from the Unmatched Songs screen.
        var bestRejectedVideoId: String? = null

        // ── Primary strategy: Album-based matching (most reliable) ──
        // Searches for the album on YouTube Music, browses the tracklist,
        // and finds the exact track within it. This gives correct video IDs
        // because album tracklists are structured data, not search results.
        if (track.album.isNotBlank()) {
            val albumResult = albumMatchExecutor.findTrackInAlbum(
                targetTitle = track.title,
                targetArtist = track.artist,
                targetAlbum = track.album,
                targetDurationMs = track.durationMs,
                // Picks the album's explicit edition unless the track is known clean.
                targetExplicit = track.explicit,
            )?.takeIf { YouTubeVideoId.isValid(it.id) }
            if (albumResult != null) {
                val scored = matchScorer.scoreResults(
                    targetTitle = track.title,
                    targetArtist = track.artist,
                    targetDurationMs = track.durationMs,
                    results = listOf(albumResult),
                    targetAlbum = track.album,
                    targetExplicit = track.explicit,
                )
                val best = matchScorer.bestMatch(scored)
                // The URL is built from the row's checked id, not taken from the row.
                val albumUrl = best?.let { YouTubeVideoId.watchUrl(it.videoId) }
                if (best != null && albumUrl != null) {
                    // Album matches skip verifyMatch() intentionally — video IDs come from
                    // the album's structured tracklist, not search results, so they don't
                    // suffer from the metadata/ID mismatch that verifyMatch guards against.
                    Log.d(TAG, "resolveUrl: ALBUM MATCH '${track.artist} - ${track.title}' → $albumUrl")
                    persistMatchMetadata(track, best)
                    return ResolveResult(url = albumUrl)
                }
            }
        }

        // ── Fallback: Track-level search strategies ──
        val strategies = buildSearchQueries(track)
        // Videos the player showed to be wrong (title or length), for every search below.
        val playerRejected = mutableSetOf<String>()

        for (query in strategies) {
            if (query.isBlank()) continue
            val results = searchExecutor.search(query, maxResults = 10).withVideoIds()
            if (results.isEmpty()) continue

            val scored = matchScorer.scoreResults(
                targetTitle = track.title,
                targetArtist = track.artist,
                targetDurationMs = track.durationMs,
                results = results,
                targetAlbum = track.album,
                targetExplicit = track.explicit,
            )

            val best = matchScorer.bestMatch(scored) ?: continue
            val verified = firstVerifiedMatch(track, scored, query, playerRejected)
            if (verified != null) {
                persistMatchMetadata(track, verified.match)
                return ResolveResult(url = verified.url)
            }
            bestRejectedVideoId = best.videoId  // Save the closest rejected match
        }

        // Final fallback: direct yt-dlp search (bypasses InnerTube entirely)
        Log.d(TAG, "resolveUrl: InnerTube strategies exhausted, trying yt-dlp for '${track.artist} - ${track.title}'")
        val ytDlpQuery = "${track.artist} ${track.title}"
        val ytDlpResults = searchExecutor.searchYtDlpDirect(ytDlpQuery, maxResults = 5).withVideoIds()
        if (ytDlpResults.isNotEmpty()) {
            val scored = matchScorer.scoreResults(
                targetTitle = track.title,
                targetArtist = track.artist,
                targetDurationMs = track.durationMs,
                results = ytDlpResults,
                targetAlbum = track.album,
                targetExplicit = track.explicit,
            )
            val best = matchScorer.bestMatch(scored)
            if (best != null) {
                val verified = firstVerifiedMatch(track, scored, ytDlpQuery, playerRejected)
                if (verified != null) {
                    persistMatchMetadata(track, verified.match)
                    return ResolveResult(url = verified.url)
                }
                bestRejectedVideoId = best.videoId  // Save the closest rejected match
            }
        }

        Log.w(TAG, "resolveUrl: all strategies failed for '${track.artist} - ${track.title}'")
        return ResolveResult(url = null, rejectedVideoId = bestRejectedVideoId)
    }

    /**
     * Verifies up to [MAX_VERIFIED_CANDIDATES_PER_QUERY] of one search's
     * above-threshold candidates, best first, and returns the first that passes
     * [verifyMatch]. A video in [playerRejected] is skipped without a lookup: the
     * player gates read only its answer and the track, so it would fail again,
     * and it shouldn't take a new candidate's place. Only the search's top pick
     * is taken when its lookup fails, as before; a lower one needs the player's
     * answer.
     */
    private suspend fun firstVerifiedMatch(
        track: Track,
        scored: List<com.stash.data.download.model.MatchResult>,
        query: String,
        playerRejected: MutableSet<String>,
    ): VerifiedMatch? {
        val aboveBar = scored
            .filter { it.matchScore >= MatchScorer.AUTO_ACCEPT_THRESHOLD }
            .distinctBy { it.videoId }
        // Picked before the skips: the row behind a top pick an earlier search
        // rejected is still a lower candidate, so it needs the player's answer.
        val topPick = aboveBar.firstOrNull() ?: return null
        val candidates = aboveBar
            .filterNot { it.videoId in playerRejected }
            .take(MAX_VERIFIED_CANDIDATES_PER_QUERY)
        for (candidate in candidates) {
            val url = verifyMatch(
                track = track,
                best = candidate,
                query = query,
                playerRejected = playerRejected,
                requirePlayerCheck = candidate.videoId != topPick.videoId,
            ) ?: continue
            return VerifiedMatch(candidate, url)
        }
        return null
    }

    /**
     * Runs all verification gates on a match candidate.
     *
     * Five-level verification:
     * 1. **Title similarity** >= 0.6, OR the candidate contains the target title
     *    as a contiguous token run (rescues decorated / CJK / dual-script titles)
     * 2. **Short title containment** — for titles <= 5 chars, candidate must
     *    contain the target as a word (Jaro-Winkler inflates scores for short strings)
     * 3. **Artist similarity** >= 0.65 + word overlap, OR a per-part match
     *    (rescues bilingual slash-joined uploaders); prevents wrong artist
     * 4. **Video ID verification** — InnerTube player endpoint confirms the actual
     *    video title matches (catches InnerTube metadata/ID mismatches)
     * 5. **Player length** — the player's `lengthSeconds` within
     *    ±[MatchScorer.DURATION_HARD_GATE_SEC] of the target (catches a music video
     *    standing in for the song on a search row with no length)
     *
     * @param playerRejected Gets [best]'s video id when gate 4 or 5 rejects it.
     * @param requirePlayerCheck Rejects [best] when its player lookup fails,
     *        instead of skipping gates 4 and 5.
     * @return The watch URL built from [best]'s video id if all gates pass,
     *         null if rejected or the id isn't a YouTube video id.
     */
    private suspend fun verifyMatch(
        track: Track,
        best: com.stash.data.download.model.MatchResult,
        query: String,
        playerRejected: MutableSet<String>,
        requirePlayerCheck: Boolean,
    ): String? {
        // Gate 0: Duration hard gate. A candidate more than ±15s off the
        // target duration is structurally the wrong recording (extended
        // mix, music-video cut with spoken intro, podcast episode, etc.)
        // even if title/artist/popularity push soft-scoring past threshold.
        // This is the gate that neutralises the 9:25-vs-4:18 Smooth Criminal
        // class of bugs once and for all.
        if (!matchScorer.durationPassesHardGate(
                targetMs = track.durationMs,
                candidateDurationSec = best.durationSeconds,
            )
        ) {
            val deltaSec = Math.abs((track.durationMs / 1000) - best.durationSeconds)
            Log.w(
                TAG,
                "resolveUrl: rejecting '${best.title}' — duration ${best.durationSeconds}s is " +
                    "${deltaSec}s off target ${track.durationMs / 1000}s (gate ±${
                        com.stash.data.download.matching.MatchScorer.DURATION_HARD_GATE_SEC
                    }s)",
            )
            return null
        }

        // Gate 1: Title similarity — with a containment escape for decorated
        // candidate titles (artist prefix, "(Official Lyric Video)", 【…】,
        // "OST - 172", CJK + romanised dual titles) whose Jaro-Winkler is
        // dragged below 0.6 even though the candidate clearly contains the
        // target title. Duration (Gate 0), short-title word (Gate 2) and
        // artist (Gate 3) gates still guard against wrong-song acceptance.
        val titleSim = matchScorer.titleSimilarity(track.title, best.title)
        if (titleSim < 0.6f && !matchScorer.titleContainsTarget(track.title, best.title)) {
            Log.w(TAG, "resolveUrl: rejecting '${best.title}' — title sim ${String.format("%.2f", titleSim)} too low for '${track.title}'")
            return null
        }

        // Gate 2: Short title word containment
        // Jaro-Winkler is unreliable for short strings (e.g., "Hey" vs "Otherside" = 0.63)
        // For titles <= 5 chars, require the target to appear as a word in the candidate.
        // Both sides are tokenised the same way (titleContainsTarget's contiguous word
        // run): comparing the raw lowercased target against the candidate's split words
        // rejected every candidate for "Help!", "Don't" or "7/11", whose punctuation can
        // never survive the candidate's split.
        val targetTitle = track.title.trim()
        if (targetTitle.length <= 5) {
            if (!matchScorer.titleContainsTarget(targetTitle, best.title)) {
                Log.w(TAG, "resolveUrl: rejecting '${best.title}' — short title '${track.title}' not found as word")
                return null
            }
        }

        // Gate 3: Artist similarity + word overlap, with three escapes for the
        // CJK / official-upload cases the whitespace-token metric can't see:
        //  - per-part match for bilingual slash-joined uploaders
        //    ("かいりきベア／Kairiki bear" whose romanised half == a target part),
        //  - artist named in the title ("美波「…」MV" / "OMORI OST - …" on a
        //    romanised or studio channel), and
        //  - " - Topic" channels (YouTube's auto-generated official audio,
        //    already trusted by the scorer's topic bonus).
        // Any escape short-circuits BOTH the fuzzy-sim and word-overlap sub-gates.
        val artistSim = matchScorer.artistSimilarity(track.artist, best.uploader)
        val isTopicChannel = best.uploader.trim().endsWith(" - Topic")
        val artistMatchOk = isTopicChannel ||
            matchScorer.artistPartMatches(track.artist, best.uploader) ||
            matchScorer.artistAppearsInTitle(track.artist, best.title)
        if (artistSim < 0.65f && !artistMatchOk) {
            Log.w(TAG, "resolveUrl: rejecting '${best.title}' by '${best.uploader}' — fuzzy artist sim ${String.format("%.2f", artistSim)} too low for '${track.artist}'")
            return null
        }
        if (!artistMatchOk && !artistWordsMatch(track.artist, best.uploader)) {
            Log.w(TAG, "resolveUrl: rejecting '${best.title}' by '${best.uploader}' — artist words don't match '${track.artist}'")
            return null
        }

        // Gate 4: Video ID verification via InnerTube player endpoint
        // The player returns the actual video title even for "unplayable" videos
        // (WEB_REMIX client lacks playback auth, but yt-dlp handles that separately).
        // We check the title here and the length below — if InnerTube search says
        // "Song A" but the video is actually "Song B", we reject it.
        val verification = searchExecutor.verifyVideo(best.videoId)
        if (verification != null) {
            val actualTitleSim = matchScorer.titleSimilarity(track.title, verification.title)
            if (actualTitleSim < 0.6f && !matchScorer.titleContainsTarget(track.title, verification.title)) {
                Log.w(TAG, "resolveUrl: VIDEO ID MISMATCH for '${track.title}' — " +
                    "search said '${best.title}' but player says '${verification.title}' (sim=${String.format("%.2f", actualTitleSim)})")
                playerRejected += best.videoId
                return null
            }

            // Gate 5: Gate 0's ±15s, against the player's own length. YouTube Music
            // search rows can carry no length (the signed-out layout never does), so
            // Gate 0 passed them blind and a music video 86s longer than the song was
            // taken (#533). Unknown on either side passes, as in Gate 0. This assumes
            // track.durationMs is the source's length: a download that drifted over
            // 10% overwrites it with the file's (TrackDownloadWorker), so re-matching
            // a downloaded track must restore Spotify's length first, or pass 0 as
            // YtLibraryCanonicalizer does.
            if (!matchScorer.durationPassesHardGate(track.durationMs, verification.lengthSeconds)) {
                Log.i(
                    TAG,
                    "resolveUrl: length check rejects ${best.videoId} for track ${track.id}: player " +
                        "${verification.lengthSeconds}s vs target ${track.durationMs / 1000}s " +
                        "(gate ±${MatchScorer.DURATION_HARD_GATE_SEC}s)",
                )
                playerRejected += best.videoId
                return null
            }
        } else if (requirePlayerCheck) {
            // A failed lookup has always let a search's top pick through. A lower
            // candidate is only tried because a better one failed, so it isn't
            // taken unchecked.
            Log.w(TAG, "resolveUrl: skipping ${best.videoId} for track ${track.id}: no player answer for a lower candidate")
            return null
        }

        // Built from the candidate's checked id, not taken from its search row.
        val url = YouTubeVideoId.watchUrl(best.videoId) ?: return null
        // Only the number goes through format(): the title and query can hold a "%".
        Log.d(
            TAG,
            "resolveUrl: matched '${track.artist} - ${track.title}' with query '$query' → $url " +
                "(artist=${String.format("%.2f", artistSim)}, verified=${verification != null}, " +
                "len=${verification?.lengthSeconds ?: 0}s target=${track.durationMs / 1000}s)",
        )
        return url
    }

    /**
     * Persists per-match metadata that search discovers but callers of
     * resolveUrl otherwise discard. Fill-only-if-blank semantics (via the
     * DAO query) so Spotify-sourced tracks whose title / album / art
     * arrived with the sync don't get silently rewritten to whatever the
     * YouTube match happens to say. The primary win is the Stash
     * Discover pipeline — it creates tracks with null art / blank album
     * / zero duration / null youtube_id, and without this call the
     * finished download would leave them permanently metadata-less.
     */
    private suspend fun persistMatchMetadata(
        track: Track,
        best: com.stash.data.download.model.MatchResult,
    ) {
        // Resolve the best-available album art URL via a three-tier fallback:
        //   1. best.thumbnailUrl  — YouTube Music's search-shelf thumbnail.
        //      Present for most InnerTube hits; absent for yt-dlp-fallback
        //      results and for UGC / niche uploads where the response comes
        //      back as a plain video renderer without the music thumbnail
        //      path. Niche ambient / modern-classical + compilation uploads
        //      land in this tier frequently.
        //   2. Last.fm track.getInfo   — album art keyed to the canonical
        //      (artist, title) identity rather than the YouTube video. When
        //      Last.fm has the track, this is typically higher quality than
        //      any YouTube thumbnail because it's actual album art, not a
        //      video still. Skipped when credentials aren't configured.
        //   3. i.ytimg.com/vi/<id>/maxresdefault.jpg — deterministic per
        //      video id. maxresdefault (1280x720) is a clean 16:9 frame,
        //      where hqdefault (480x360) pads 16:9 into 4:3 and wastes 24%
        //      of the cropped square on black bars. It is NOT a stock
        //      placeholder on non-HD uploads (150 probed 2026-09-10: every
        //      hit a real 1280x720 frame; videos without one 404), and a
        //      404 is walked down by ArtFallbackInterceptor. Only usable
        //      when best.videoId is non-blank.
        val resolvedArtUrl: String? = best.thumbnailUrl
            ?: (if (lastFmCredentials.isConfigured) {
                runCatching {
                    lastFmApiClient.getTrackInfo(track.artist, track.title).getOrNull()?.bestImageUrl
                }.getOrNull()
            } else null)
            ?: best.videoId.takeIf(YouTubeVideoId::isValid)?.let { vid ->
                "https://i.ytimg.com/vi/$vid/maxresdefault.jpg"
            }

        runCatching {
            trackDao.fillMissingMetadata(
                trackId = track.id,
                album = best.album?.takeIf { it.isNotBlank() },
                albumArtUrl = resolvedArtUrl,
                durationMs = best.durationSeconds.takeIf { it > 0 }?.let { it * 1000L } ?: 0L,
                youtubeId = best.videoId.takeIf(YouTubeVideoId::isValid),
            )
        }.onFailure { e ->
            // fillMissingMetadata can fail on UNIQUE constraint (youtube_id
            // already used by another track, e.g. two Discovery candidates
            // both resolving to the same compilation video) — when that
            // happens the whole row is rolled back and the art write is
            // lost collaterally. Fall back to the art-only write so we
            // still get the album cover even if youtube_id can't be set.
            Log.w(
                TAG,
                "persistMatchMetadata: fillMissingMetadata failed for trackId=${track.id} " +
                    "(${e.javaClass.simpleName}: ${e.message}); trying art-only fallback",
            )
            if (resolvedArtUrl != null) {
                runCatching {
                    trackDao.fillMissingAlbumArtUrl(track.id, resolvedArtUrl)
                }.onFailure { inner ->
                    Log.w(TAG, "persistMatchMetadata: art-only fallback also failed for trackId=${track.id}", inner)
                }
            }
        }
    }

    /**
     * Builds a list of progressively simplified search queries for a track.
     * Each query strips more noise (feat. credits, remaster tags, etc.) to
     * increase the chance of finding a match on YouTube.
     *
     * @param track The track to build queries for.
     * @return Deduplicated list of search queries, ordered from most specific to simplest.
     */
    private fun buildSearchQueries(track: Track): List<String> {
        val artist = track.artist
        val title = track.title
        // Strip parenthetical content: (feat. X), [Remaster], (Deluxe), etc.
        val cleanTitle = title
            .replace(Regex("""\s*[\(\[][^)\]]*[\)\]]"""), "")
            .replace(Regex("""\s*(feat\.?|ft\.?|featuring)\s+.*""", RegexOption.IGNORE_CASE), "")
            .trim()
        // Strip "- Remaster", "- Single Version", etc.
        val simpleTitle = cleanTitle
            .replace(Regex("""\s*-\s*(Remaster|Remastered|Single Version|Deluxe|Bonus Track).*""", RegexOption.IGNORE_CASE), "")
            .trim()

        val album = track.album.takeIf { it.isNotBlank() }

        return listOfNotNull(
            "$artist $simpleTitle",         // Clean title (best for InnerTube)
            "$artist $title",               // Original full query (fallback)
            "$artist - $simpleTitle",       // With dash separator (last resort)
        ).map { it.trim() }.filter { it.isNotBlank() }.distinct()
    }

    /**
     * Checks that the significant words in the artist names actually match,
     * not just that the characters are similar.
     *
     * Prevents "Jimi Hendrix" matching "Jim Hendricks" — Jaro-Winkler gives
     * 0.77 similarity for these, but "Hendrix" ≠ "Hendricks" word-wise.
     *
     * At least one significant word (>3 chars) from the target must appear
     * exactly (case-insensitive) in the candidate, or vice versa.
     */
    private fun artistWordsMatch(targetArtist: String, candidateArtist: String): Boolean {
        val targetWords = targetArtist.lowercase().split(Regex("[\\s,&+]+"))
            .filter { it.length > 3 }
            .map { it.trim() }
            .toSet()
        val candidateWords = candidateArtist.lowercase().split(Regex("[\\s,&+]+"))
            .filter { it.length > 3 }
            .map { it.trim() }
            .toSet()

        if (targetWords.isEmpty() || candidateWords.isEmpty()) return true // Can't verify short names

        // At least one significant word must match exactly
        return targetWords.any { it in candidateWords } || candidateWords.any { it in targetWords }
    }

    /**
     * Search rows whose id has the YouTube video-id shape; the rest are
     * dropped before scoring. The accepted row's id is what the yt-dlp URL is
     * built from and what is saved as the track's youtube_id.
     */
    private fun List<YtDlpSearchResult>.withVideoIds(): List<YtDlpSearchResult> =
        filter { YouTubeVideoId.isValid(it.id) }

    /**
     * Emits a progress update for the given track.
     */
    private fun emitProgress(trackId: Long, progress: Float, status: DownloadStatus) {
        _progress.tryEmit(DownloadProgress(trackId, progress, 0, status))
    }
}

/**
 * What a failed yt-dlp run said, for the queue row and the failure classifier: its `ERROR:` lines,
 * else the end of what it printed. yt-dlp prints its WARNING lines first and the ERROR line last,
 * and the first 500 characters (what was kept before) often held only warnings, so a 429, a bot
 * check or a full disk read as an unknown error and burned a retry on every song.
 */
internal fun ytDlpFailureText(stderr: String, max: Int = 500): String {
    val errors = stderr.lineSequence().map { it.trim() }.filter { it.startsWith("ERROR:") }.joinToString("\n")
    val text = errors.ifEmpty { stderr.trim() }
    return if (text.length <= max) text else text.takeLast(max)
}
