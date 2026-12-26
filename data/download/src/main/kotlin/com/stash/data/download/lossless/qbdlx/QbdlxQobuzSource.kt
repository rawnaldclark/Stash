package com.stash.data.download.lossless.qbdlx

import android.util.Log
import com.stash.data.download.lossless.AggregatorRateLimiter
import com.stash.data.download.lossless.AudioFormat
import com.stash.data.download.lossless.LosslessAvailability
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.lossless.LosslessSource
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.RateLimitState
import com.stash.data.download.lossless.SourceResult
import com.stash.data.download.lossless.TrackQuery
import com.stash.data.download.lossless.qobuz.QobuzCandidateMatcher
import com.stash.data.download.lossless.searchTerms
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.async

/**
 * [LosslessSource] backed by the Qobuz catalog through the DIRECT Qobuz API, for
 * the user's own connected Qobuz account only ("Direct Qobuz"). Catalog search is
 * tokenless (web app_id); the file URL comes from [QbdlxFileUrlRouter], signed with
 * that account. [LosslessAvailability] gates both enablement (an account is
 * connected) and every resolve (its login is live), so without one this source
 * costs zero catalog HTTP and the chain goes on to Tidal.
 *
 * Keeps the retired squid.wtf source's resolve / resolveImmediate split:
 * background [resolve] respects the rate limiter + breaker; user-initiated
 * [resolveImmediate] bypasses both but still reports outcomes so the breaker
 * state stays accurate.
 *
 * The [AggregatorRateLimiter] breaker tracks CATALOG health only: a search
 * success resets the counter before the file-URL call, and a dead credential arrives
 * as a [QbdlxResolveResult.TokenDead] value (the login then cools in
 * [QbdlxCredentialStore]). Only repeated catalog failures can open it.
 */
@Singleton
class QbdlxQobuzSource @Inject constructor(
    private val apiClient: QbdlxApiClient,
    private val router: QbdlxFileUrlRouter,
    private val availability: LosslessAvailability,
    private val rateLimiter: AggregatorRateLimiter,
    private val losslessPrefs: LosslessSourcePreferences,
) : LosslessSource {

    override val id: String = SOURCE_ID
    override val displayName: String = "Direct Qobuz"

    override suspend fun isEnabled(): Boolean =
        !rateLimiter.stateOf(id).isCircuitBroken && availability.qbdlxEnabledNow()

    /** Streaming gate: same predicate without the breaker (a user tap bypasses it). */
    suspend fun isEnabledForStreaming(): Boolean = availability.qbdlxEnabledNow()

    override suspend fun resolve(query: TrackQuery, bypassRateLimit: Boolean): SourceResult? {
        if (!isEnabled()) return null
        return resolveInternal(query, bypassRateLimit = bypassRateLimit, requestedQuality = null)
    }

    /** User-initiated immediate resolve for the streaming path. Skips the token bucket AND the breaker. */
    suspend fun resolveImmediate(query: TrackQuery, requestedQuality: Int? = null): SourceResult? {
        if (!isEnabledForStreaming()) return null
        return resolveInternal(query, bypassRateLimit = true, requestedQuality = requestedQuality)
    }

    override suspend fun rateLimitState(): RateLimitState = rateLimiter.stateOf(id)

    // ── Internals ───────────────────────────────────────────────────────

    private suspend fun resolveInternal(query: TrackQuery, bypassRateLimit: Boolean, requestedQuality: Int?): SourceResult? {
        // Availability FIRST: a cooling login must cost zero catalog HTTP.
        if (!availability.fileUrlAvailableNow()) {
            Log.d(TAG, "no file-url path available right now — skipping '${query.title}'")
            return null
        }
        val (track, conf) = search(query, bypassRateLimit) ?: return null
        // Honor the user's quality tier on the download path (CD/Hi-Res/Max → qobuzCode 6/7/27); the
        // stream path passes the streaming tier explicitly.
        val answer = if (requestedQuality != null) {
            callLimited(bypassRateLimit) { router.getFileUrl(track.id, requestedQuality) }
        } else {
            fileUrlWithin(losslessPrefs.qualityTierNow(), track, bypassRateLimit)
        }
        return when (val result = answer ?: return null) {
            is QbdlxResolveResult.Ok -> build(track, conf, result)
            QbdlxResolveResult.TokenDead -> { Log.w(TAG, "connected account dead for '${query.title}'"); null }
            QbdlxResolveResult.RegionLocked -> { Log.d(TAG, "not streamable/region-locked: '${query.title}'"); null }
        }
    }

    /**
     * The file for a download at [tier], no higher than its sample rate. Qobuz's codes stop at 96
     * and 192 kHz, so only 48 needs more than a code: the catalog says what a track's master is, and
     * one above the ceiling is asked for in CD quality at once. Where it doesn't say, the answer
     * does, and CD is asked for after it; with no CD version, the first answer stands.
     */
    private suspend fun fileUrlWithin(tier: LosslessQualityTier, track: QbdlxTrack, bypassRateLimit: Boolean): QbdlxResolveResult? {
        suspend fun ask(asked: LosslessQualityTier) =
            callLimited(bypassRateLimit) { router.getFileUrl(track.id, asked.qobuzCode) }

        val masterHz = (track.maximumSamplingRate * 1000f).toInt()
        val masterIsHigher = tier == LosslessQualityTier.HI_RES_48 && !tier.holds(masterHz)
        val first = ask(if (masterIsHigher) LosslessQualityTier.CD else tier)
        if (masterIsHigher || first !is QbdlxResolveResult.Ok || tier.holds(first.sampleRateHz)) return first
        return ask(LosslessQualityTier.CD) as? QbdlxResolveResult.Ok ?: first
    }

    /** Tokenless catalog search + match. Null when nothing crosses threshold or the catalog rejects us. */
    private suspend fun search(query: TrackQuery, bypassRateLimit: Boolean): Pair<QbdlxTrack, Float>? {
        val terms = query.searchTerms()
        // The ISRC (first when present) is asked on its own: a hit, the common
        // case, costs one rate-limited catalog call. Only a miss (Qobuz filing the
        // recording under a regional or reissue ISRC) asks the artist/title terms.
        val waves = if (terms.size > 1 && !query.isrc.isNullOrBlank()) {
            listOf(terms.take(1), terms.drop(1))
        } else {
            listOf(terms)
        }
        return try {
            for (wave in waves) {
                searchAtOnce(query, wave, bypassRateLimit)?.let { return it }
            }
            null
        } catch (e: QbdlxAuthException) {
            // Catalog 401 after the client's own self-heal: nothing to rotate to.
            Log.w(TAG, "catalog auth-failed (${e.status}) even under the web app_id")
            null
        }
    }

    /** Best match over [terms]; [QbdlxAuthException] propagates to [search]. */
    private suspend fun searchAtOnce(
        query: TrackQuery,
        terms: List<String>,
        bypassRateLimit: Boolean,
    ): Pair<QbdlxTrack, Float>? = supervisorScope {
        // Every term is asked at once; answers are read in priority order, so the
        // first term still outranks the second. A miss costs the slowest search,
        // not the sum (2026-09-06: 1.1 s + 0.9 s sequential on every catalog gap).
        val answers = terms.map { term ->
            async { runCatching { callLimited(bypassRateLimit) { apiClient.search(term) } } }
        }
        try {
            for (answer in answers) {
                val candidates = answer.await().getOrThrow() ?: continue
                val match = QobuzCandidateMatcher.pickBest(query, candidates.map { it to confidence(query, it) }, explicit = { it.explicit }) { it.duration }
                if (match != null) return@supervisorScope match
            }
            null
        } finally {
            answers.forEach { it.cancel() }
        }
    }

    private fun build(track: QbdlxTrack, conf: Float, ok: QbdlxResolveResult.Ok): SourceResult {
        val img = track.album?.image
        val art = img?.large ?: img?.thumbnail ?: img?.small
        return SourceResult(
            sourceId = id,
            downloadUrl = ok.url,
            downloadHeaders = emptyMap(),
            format = AudioFormat(
                codec = ok.codec,
                bitrateKbps = 0, // FLAC is VBR; canonical value comes post-download.
                sampleRateHz = ok.sampleRateHz,
                bitsPerSample = ok.bitDepth,
            ),
            confidence = conf,
            sourceTrackId = track.id.toString(),
            coverArtUrl = art,
            catalog = catalogOf(track, art),
        )
    }

    private fun confidence(query: TrackQuery, candidate: QbdlxTrack): Float =
        QobuzCandidateMatcher.confidence(
            query = query,
            candTitle = candidate.title,
            candArtist = candidate.performer?.name.orEmpty(),
            candIsrc = candidate.isrc,
            candDurationSec = candidate.duration,
            candStreamable = candidate.streamable,
            candVersion = candidate.version,
            candAlbum = candidate.album?.title,
        )

    /**
     * Wraps an API call with rate-limiter bookkeeping (as the retired squid.wtf
     * source's `callLimited` did).
     * Returns null on rate-limit denial / api error (already reported) — and
     * also when the block itself returns null (the router having no path), which
     * is not a health failure. [QbdlxAuthException] is RETHROWN — only [search]
     * can raise it now (the router converts a 401 into
     * [QbdlxResolveResult.TokenDead]) and a dead credential must not trip the
     * breaker.
     */
    private suspend fun <T> callLimited(
        bypassRateLimit: Boolean,
        block: suspend () -> T,
    ): T? {
        if (!bypassRateLimit && !rateLimiter.acquire(id)) return null
        return try {
            block().also { rateLimiter.reportSuccess(id) }
        } catch (e: QbdlxAuthException) {
            throw e // caller's concern; do NOT report (not a health failure)
        } catch (e: CancellationException) {
            throw e // never swallow cancellation as a failure
        } catch (e: QbdlxApiException) {
            if (e.status == 429) rateLimiter.reportRateLimited(id) else rateLimiter.reportFailure(id)
            Log.w(TAG, "qbdlx api call failed status=${e.status}")
            null
        } catch (e: Exception) {
            rateLimiter.reportFailure(id)
            Log.w(TAG, "qbdlx call threw ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    companion object {
        const val SOURCE_ID = "qbdlx_qobuz"
        private const val TAG = "QbdlxSource" // no "Qobuz" — keeps the source out of shared logcat diagnostics

        /**
         * What Qobuz says [track] is. Qobuz keeps a recording's version out of its title
         * ([QbdlxTrack.version]: "Live", "Remastered 2011", "Acoustic"), so it is put back as Qobuz
         * itself shows it, "Title (Version)": the version is part of which recording this is, and
         * must never be dropped from what is shown.
         */
        internal fun catalogOf(track: QbdlxTrack, art: String?): com.stash.core.model.CatalogDetails? =
            com.stash.core.model.CatalogDetails.of(
                title = titleWithVersion(track.title, track.version),
                artist = track.performer?.name,
                album = track.album?.title,
                coverArtUrl = art,
            )

        /** [title] with Qobuz's separate [version] in brackets after it, unless the title already says it. */
        internal fun titleWithVersion(title: String, version: String?): String {
            val t = title.trim()
            val v = version?.trim().orEmpty()
            if (t.isEmpty() || v.isEmpty() || t.contains(v, ignoreCase = true)) return t
            return "$t ($v)"
        }
    }
}
