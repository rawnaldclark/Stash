package com.stash.data.download.lossless.soulseek

import android.util.Log
import com.stash.core.model.CatalogDetails
import com.stash.data.download.lossless.AudioFormat
import com.stash.data.download.lossless.LosslessSource
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.lossless.RateLimitState
import com.stash.data.download.lossless.SourceResult
import com.stash.data.download.lossless.TrackQuery
import com.stash.data.download.lossless.qbdlx.QbdlxApiClient
import com.stash.data.download.lossless.qbdlx.QbdlxQobuzSource
import com.stash.data.download.lossless.qbdlx.QbdlxTrack
import com.stash.data.download.lossless.qobuz.QobuzCandidateMatcher
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * FLAC from other people's shared folders on Soulseek. Download only: a peer may queue us or be
 * slow, so it is never used for streaming. It is asked last until the user drags it higher in
 * Settings > Add-ons.
 *
 * Peers' tags and covers can be anything, so the song's title, artist, album and cover come from
 * Qobuz's public catalog search (no account needed).
 */
@Singleton
class SoulseekLosslessSource @Inject constructor(
    private val client: SoulseekClient,
    private val credentials: SoulseekCredentialStore,
    private val qobuz: QbdlxApiClient,
    private val prefs: LosslessSourcePreferences,
) : LosslessSource {

    override val id: String = SOURCE_ID
    override val displayName: String = "Soulseek"

    @Volatile private var failures = 0

    override suspend fun isEnabled(): Boolean = credentials.isUsable()

    override suspend fun rateLimitState(): RateLimitState = RateLimitState(
        tokensAvailable = 1.0,
        msUntilNextToken = 0L,
        isCircuitBroken = false,
        msUntilUnblock = 0L,
        recentFailures = failures,
    )

    override suspend fun resolve(query: TrackQuery, bypassRateLimit: Boolean): SourceResult? {
        if (!isEnabled()) return null
        return coroutineScope {
            val catalog = async { catalogTrack(query) }
            val files = client.search(SoulseekMatcher.searchTerm(query.artist, query.title))
            if (files == null) {
                failures++
                catalog.cancel()
                return@coroutineScope null
            }
            failures = 0
            val found = catalog.await()
            val length = query.durationMs?.takeIf { query.durationReliable }
                ?: found?.duration?.takeIf { it > 0 }?.let { it * 1_000L }
            val ranked = SoulseekMatcher.rank(
                artist = query.artist,
                title = query.title,
                durationMs = length,
                files = files,
                cdOnly = prefs.qualityTierNow() == LosslessQualityTier.CD,
            )
            Log.i(TAG, "'${query.artist} - ${query.title}': ${files.size} flac, ${ranked.size} match")
            val (best, confidence) = ranked.firstOrNull() ?: return@coroutineScope null
            val candidates = ranked.take(MAX_PEERS).map { it.first }
            val art = found?.album?.image?.let { it.large ?: it.thumbnail ?: it.small }
            SourceResult(
                sourceId = id,
                downloadUrl = "",
                format = AudioFormat(
                    codec = "flac",
                    bitrateKbps = 0,
                    sampleRateHz = best.sampleRateHz?.toInt() ?: 0,
                    bitsPerSample = best.bitDepth?.toInt() ?: 0,
                ),
                confidence = confidence,
                sourceTrackId = "${best.username}|${best.path}",
                coverArtUrl = art,
                catalog = found?.let { details(it, art) },
                peerFetch = { destination, onProgress -> fetch(candidates, destination, onProgress) },
            )
        }
    }

    /** Tries each peer in turn: any one of them may be offline, firewalled or queueing. */
    private suspend fun fetch(
        candidates: List<SoulseekFile>,
        destination: File,
        onProgress: (Long, Long) -> Unit,
    ): Result<File> {
        for (file in candidates) {
            if (client.download(file, destination, onProgress) && startsAsFlac(destination)) {
                return Result.success(destination)
            }
            destination.delete()
        }
        return Result.failure(IOException("no Soulseek peer sent the file"))
    }

    private fun startsAsFlac(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val head = ByteArray(4)
            input.read(head) == 4 && String(head, Charsets.ISO_8859_1) == "fLaC"
        }
    }.getOrDefault(false)

    /** The same song in Qobuz's catalog, or null. Never fails the download. */
    private suspend fun catalogTrack(query: TrackQuery): QbdlxTrack? = try {
        withTimeoutOrNull(CATALOG_TIMEOUT_MS) {
            val scored = qobuz.search("${query.artist.substringBefore(",")} ${query.title}").map {
                it to QobuzCandidateMatcher.confidence(
                    query = query,
                    candTitle = it.title,
                    candArtist = it.performer?.name.orEmpty(),
                    candDurationSec = it.duration,
                    candStreamable = true,
                    candIsrc = it.isrc,
                    candVersion = it.version,
                    candAlbum = it.album?.title,
                )
            }
            QobuzCandidateMatcher.pickBest(query, scored, explicit = { it.explicit }) { it.duration }?.first
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "catalog lookup failed: ${e.message}")
        null
    }

    private fun details(track: QbdlxTrack, art: String?): CatalogDetails? =
        QbdlxQobuzSource.catalogOf(track, art)

    companion object {
        const val SOURCE_ID = "soulseek"
        private const val TAG = "Soulseek"
        private const val MAX_PEERS = 4
        private const val CATALOG_TIMEOUT_MS = 6_000L
    }
}
