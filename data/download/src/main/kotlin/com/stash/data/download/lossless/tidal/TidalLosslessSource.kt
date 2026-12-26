package com.stash.data.download.lossless.tidal

import android.util.Log
import com.stash.data.download.lossless.AggregatorRateLimiter
import com.stash.data.download.lossless.AudioFormat
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.lossless.LosslessSource
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.RateLimitState
import com.stash.data.download.lossless.SourceResult
import com.stash.data.download.lossless.TrackQuery
import com.stash.data.download.lossless.relay.LosslessDownloadPurpose
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [LosslessSource] for Tidal through the BitChord relay — the same server and
 * matching the streaming rung uses ([TidalClient]), so a track that streams
 * from Tidal also downloads from it. DASH answers come back with
 * [SourceResult.isDash] set; the downloader fetches the segments and remuxes.
 *
 * Outcomes reach the breaker distinctly: a pool-busy answer counts as rate-limited, a
 * transient error as a failure, a definitive miss as neither (the client caches it).
 *
 * FLAC upgrade sweeps ([LosslessDownloadPurpose.upgradeSweep]) can walk a whole library, so
 * they get a rolling budget of [SWEEP_BUDGET_PER_HOUR] relay lookups. Cached answers are
 * free and do not count. When the budget is spent the track is marked paced: the worker
 * leaves it pending and retries later (WorkManager backoff) instead of filing it as a miss.
 *
 * **The download quality's sample rate** ([LosslessQualityTier.maxRateHz]). Tidal is asked for its
 * best or for CD, nothing between, and only the answer says the best one's rate. A song above the
 * rate the listener picked is therefore asked for once more, in CD ([withinRate]). That is a second
 * answer for one song, so it takes a second unit of the day's allowance. While they have picked no
 * rate, the best one stands ([LosslessSourcePreferences.rateCeiling]).
 */
@Singleton
class TidalLosslessSource internal constructor(
    private val client: TidalClient,
    private val rateLimiter: AggregatorRateLimiter,
    /**
     * The download quality the listener picked. At CD, "CD means CD" (decision D15): Stash's Tidal
     * add-on is asked for CD FLAC and no higher. The legacy relay cannot be asked that
     * ([TidalClient.lookup]). MAX, which holds every rate, while they have picked none.
     */
    private val tier: suspend () -> LosslessQualityTier = { LosslessQualityTier.MAX },
    private val nowMs: () -> Long,
) : LosslessSource {

    @Inject constructor(client: TidalClient, rateLimiter: AggregatorRateLimiter, prefs: LosslessSourcePreferences) :
        this(client, rateLimiter, prefs::rateCeilingNow, System::currentTimeMillis)

    override val id: String = SOURCE_ID
    override val displayName: String = "Tidal"

    private val sweepMutex = Mutex()
    private val sweepSpends = ArrayDeque<Long>()

    /**
     * The rate of Tidal's best version of songs that came back above the chosen rate, by
     * [TidalClient.cacheKey]: when the CD ask after it has to wait, the song's next try goes
     * straight to CD instead of paying for the same answer twice. For this run of the app only.
     */
    private val tooHigh = object : LinkedHashMap<String, Int>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean = size > TOO_HIGH_KEPT
    }

    override suspend fun isEnabled(): Boolean =
        !rateLimiter.stateOf(id).isCircuitBroken && client.isConfigured()

    override suspend fun resolve(query: TrackQuery, bypassRateLimit: Boolean): SourceResult? {
        if (!isEnabled()) return null
        val purpose = currentCoroutineContext()[LosslessDownloadPurpose]
        // Cached answers and an open busy circuit cost nothing: settle them before spending a
        // rate-limit token or a sweep slot.
        when (client.lookup(query, cacheOnly = true)) {
            TidalLookup.NoMatch, TidalLookup.Off -> return null
            // Spent: the day's lossless allowance; FLAC is back after the reset, so not a miss.
            is TidalLookup.Busy, is TidalLookup.Spent -> {
                purpose?.searchIncomplete = true
                return null
            }
            else -> Unit
        }
        if (purpose?.upgradeSweep == true) {
            val waitSec = takeSweepSlot()
            if (waitSec != null) {
                Log.i(TAG, "sweep budget spent; pacing the FLAC sweep ${waitSec}s")
                purpose.pacedRetryAfterSec = waitSec
                purpose.searchIncomplete = true
                return null
            }
        }
        if (!bypassRateLimit && !rateLimiter.acquire(id)) return null
        val outcome = withinRate(query, tier(), bypassRateLimit, purpose) ?: run {
            purpose?.searchIncomplete = true
            return null
        }
        val stream = when (outcome) {
            is TidalLookup.Found -> outcome.stream
            TidalLookup.NoMatch, TidalLookup.Off, TidalLookup.NeedsRelay -> return null
            is TidalLookup.Busy -> {
                purpose?.searchIncomplete = true
                // Paused for the relay's own Retry-After, not the bucket's configured 429 backoff
                // (120 s): a waiting download's retry is booked for when this block ends
                // (TidalAacResolver), so a longer block here held every download past it.
                rateLimiter.reportRateLimited(id, outcome.untilMs - nowMs())
                return null
            }
            TidalLookup.Failed -> {
                purpose?.searchIncomplete = true
                rateLimiter.reportFailure(id)
                return null
            }
            // The relay's cap answer: a healthy relay, so the breaker hears nothing.
            is TidalLookup.Spent -> {
                purpose?.searchIncomplete = true
                return null
            }
        }
        rateLimiter.reportSuccess(id)
        return SourceResult(
            sourceId = id,
            downloadUrl = stream.url,
            downloadHeaders = emptyMap(), // relay URLs are HMAC-signed; no token needed
            format = AudioFormat(
                codec = "flac",
                bitrateKbps = stream.bitrateKbps,
                sampleRateHz = stream.sampleRateHz,
                bitsPerSample = stream.bitDepth,
                fileExtension = "flac",
            ),
            confidence = stream.confidence,
            sourceTrackId = stream.trackId,
            coverArtUrl = stream.coverArtUrl,
            isDash = stream.isDash,
            catalog = stream.catalog,
        )
    }

    /**
     * What Tidal has for [query] at [tier]: its best, or its CD version where the best is above the
     * tier's sample rate. The best one stands where there is no CD version to be had: the server has
     * no lane for it, or says there is none, or fails. A CD ask that only has to wait (busy, the day's
     * allowance) is the outcome, so the song waits for the version the listener chose. Null: this
     * source was paused in between, by another song's answer, and the CD ask waits too.
     */
    private suspend fun withinRate(
        query: TrackQuery,
        tier: LosslessQualityTier,
        bypassRateLimit: Boolean,
        purpose: LosslessDownloadPurpose?,
    ): TidalLookup? {
        val key = TidalClient.cacheKey(query)
        val known = synchronized(tooHigh) { tooHigh[key] }?.takeIf { !tier.holds(it) && client.hasCdLane() }
        val first = ask(query, cdOnly = tier == LosslessQualityTier.CD || known != null)
        if (known != null) {
            // Not to be had in CD after all: the next try asks for the best one again, and keeps it.
            if (first == TidalLookup.NoMatch || first == TidalLookup.Failed) synchronized(tooHigh) { tooHigh.remove(key) }
            return first
        }
        val rate = (first as? TidalLookup.Found)?.stream?.sampleRateHz ?: return first
        if (tier.holds(rate) || !client.hasCdLane()) return first
        synchronized(tooHigh) { tooHigh[key] = rate }
        if (purpose?.upgradeSweep == true) sweepMutex.withLock { sweepSpends.addLast(nowMs()) }
        if (!bypassRateLimit && !rateLimiter.acquire(id)) return null
        Log.i(TAG, "Tidal's best is $rate Hz, above ${tier.name}: asking for CD")
        return when (val cd = ask(query, cdOnly = true)) {
            is TidalLookup.Found, is TidalLookup.Busy, is TidalLookup.Spent -> cd
            else -> first
        }
    }

    private suspend fun ask(query: TrackQuery, cdOnly: Boolean): TidalLookup = try {
        client.lookup(query, cdOnly = cdOnly)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "resolve threw ${e.javaClass.simpleName}")
        TidalLookup.Failed
    }

    /** Claims one sweep lookup; null when granted, else the seconds until a slot frees. */
    private suspend fun takeSweepSlot(): Long? = sweepMutex.withLock {
        val now = nowMs()
        while (sweepSpends.isNotEmpty() && now - sweepSpends.first() >= SWEEP_WINDOW_MS) sweepSpends.removeFirst()
        if (sweepSpends.size >= SWEEP_BUDGET_PER_HOUR) {
            ((sweepSpends.first() + SWEEP_WINDOW_MS - now) / 1000L).coerceAtLeast(1L)
        } else {
            sweepSpends.addLast(now)
            null
        }
    }

    override suspend fun rateLimitState(): RateLimitState = rateLimiter.stateOf(id)

    companion object {
        const val SOURCE_ID = "tidal_bitchord"
        /**
         * Uncached Tidal lookups a FLAC upgrade sweep may spend per rolling hour (each is up to
         * one `/search` + one `/stream`). A per-run cap would not hold: a paced worker re-runs
         * within minutes. 25/h keeps a library-wide sweep near 50 relay requests/hour per device
         * instead of the token bucket's ~720, and cached misses make repeat sweeps free.
         */
        const val SWEEP_BUDGET_PER_HOUR = 25
        private const val SWEEP_WINDOW_MS = 60 * 60_000L

        /** How many songs [tooHigh] remembers: more than wait for Tidal at once. */
        private const val TOO_HIGH_KEPT = 500
        private const val TAG = "TidalLosslessSource"
    }
}
