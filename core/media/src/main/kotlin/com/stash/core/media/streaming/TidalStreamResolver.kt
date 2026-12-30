package com.stash.core.media.streaming

import android.util.Log
import com.stash.core.data.db.entity.TrackEntity
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.lossless.TrackQuery
import com.stash.data.download.lossless.forLibrarySource
import com.stash.data.download.lossless.tidal.TidalClient
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Stream-URL resolver for Tidal lossless through [TidalClient]: the user's self-hosted
 * server, or Stash's (its legacy relay or its v1 Tidal add-on, whichever wire the signed
 * config switches on; the answers are the same either way). The second lossless
 * rung: after qbdlx (Qobuz), before the lossy JioSaavn / YouTube rungs. The user's
 * own server, with none of their own Qobuz set up, leads instead ([resolveLossless]).
 *
 * Returns either a progressive FLAC URL or, for most Hi-Res tracks, a DASH MPD
 * ([StreamUrl.isDash]); the server patches the fMP4 init segment's zero sample
 * rate itself and re-signs it inside the MPD, so the client plays the MPD as-is
 * through a DASH media source — see [StashMediaSourceFactory].
 *
 * Expiry: the server's signed `exp`, capped below an hour ([TidalClient]),
 * which is what [StreamUrlCache] counts down.
 *
 * Returns null when no server is configured, there is no confident match, or the
 * track has no FLAC on Tidal.
 */
@Singleton
class TidalStreamResolver @Inject constructor(
    private val client: TidalClient,
    private val losslessPrefs: com.stash.data.download.lossless.LosslessSourcePreferences,
    private val quality: StreamQualityPolicy,
) {
    /** A server is configured (non-blocking; see [TidalClient.configured]). */
    fun enabledHint(): Boolean = client.configured.value

    /**
     * True when serving [track] would have to ask the relay: nothing cached about it for
     * this mode and the pool is not busy. Speculative resolves (next-up prefetch) read this
     * and leave Tidal-dependent tracks for the real play; no request is made here.
     */
    suspend fun needsRelay(track: TrackEntity): Boolean =
        client.lookup(track.toQuery(), allowAac = losslessPrefs.tidalAacFallbackNow(), cacheOnly = true) ==
            com.stash.data.download.lossless.tidal.TidalLookup.NeedsRelay

    /**
     * [needsRelay] for the "Prefer Tidal AAC while streaming" rung ([resolveAacOnly]): true
     * when an `?aac=only` lookup for [track] would have to ask the relay. No request is made.
     */
    suspend fun needsRelayAacOnly(track: TrackEntity): Boolean =
        client.lookup(track.toQuery(), allowAac = true, cacheOnly = true, aacOnly = true) ==
            com.stash.data.download.lossless.tidal.TidalLookup.NeedsRelay

    /**
     * Tidal's 320 kbps AAC for [track] even when Tidal has it in FLAC: the opt-in
     * "Prefer Tidal AAC while streaming" rung, which runs ahead of Qobuz to save data.
     *
     * The same request the AAC 320 download mode makes (`?aac=only&hires=0`, see
     * [TidalClient.lookup]'s `aacOnly`), with its own in-flight key and its own miss stamp,
     * so an AAC-only miss never hides the FLAC lookup the Tidal lossless rung makes, nor the
     * other way round. It counts toward the daily allowance like any Tidal lookup; a spent
     * day, a busy pool, a miss or an error return null at once and the chain goes on.
     *
     * Anything but AAC is refused: a self-hosted server that predates `aac=only` answers as if
     * the flag weren't there, and a FLAC from here would skip Qobuz while saving no data.
     */
    suspend fun resolveAacOnly(track: TrackEntity): StreamUrl? {
        if (!client.isConfigured()) return null
        val lookup = client.lookup(track.toQuery(), allowAac = true, aacOnly = true)
        val s = (lookup as? com.stash.data.download.lossless.tidal.TidalLookup.Found)?.stream ?: run {
            Log.d(TAG, "aac_only no_result id=${track.id} (${lookup.javaClass.simpleName})")
            // Busy is not "no AAC": the walk's lossy fallback is for this play only (see TidalClient.resolve).
            if (lookup is com.stash.data.download.lossless.tidal.TidalLookup.Busy) {
                com.stash.data.download.lossless.noteLosslessBusy(lookup.untilMs)
            }
            return null
        }
        if (!s.codec.equals("aac", ignoreCase = true)) {
            Log.i(TAG, "aac_only answered '${s.codec}' for id=${track.id}; not AAC, leaving it to the chain")
            return null
        }
        Log.i(TAG, "aac_only resolved id=${track.id} ${s.bitrateKbps} kbps")
        return StreamUrl(
            url = s.url,
            expiresAtMs = s.expiresAtMs,
            codec = s.codec,
            bitsPerSample = null,
            sampleRateHz = s.sampleRateHz.takeIf { it > 0 },
            bitrateKbps = s.bitrateKbps.takeIf { it > 0 },
            coverArtUrl = s.coverArtUrl,
            catalog = s.catalog,
            origin = ORIGIN,
            isDash = s.isDash,
            level = s.level,
        )
    }

    /**
     * What Tidal said [track] is the last time it was matched, read from the match cache alone: no
     * request, no allowance spent ([TidalClient.cachedMatch]). Null when no server is configured,
     * nothing usable is cached, or the cached answer says Tidal has no stream of it in the mode a
     * play would ask ([resolve]'s own AAC rule).
     *
     * For showing the Tidal title and cover as the song starts, before its stream is found.
     */
    suspend fun cachedCatalog(track: TrackEntity): com.stash.core.model.CatalogDetails? {
        if (!client.isConfigured()) return null
        return client.cachedMatch(track.toQuery(), allowAac = losslessPrefs.tidalAacFallbackNow())
    }

    internal fun TrackEntity.toQuery() = TrackQuery(
        artist = artist,
        title = title,
        album = album.takeIf { it.isNotBlank() },
        isrc = isrc?.takeIf { it.isNotBlank() },
        durationMs = durationMs,
        // In the Tidal cache key too (TidalClient.cacheKey): the download's query passes it,
        // so the stream and the download keep reading one cached match.
        explicit = explicit,
    ).forLibrarySource(source, musicVideoType, hasVideoId = !youtubeId.isNullOrBlank())

    suspend fun resolve(track: TrackEntity): StreamUrl? = resolve(track, losslessOnly = false)

    /**
     * [resolve] without the AAC fallback: Tidal's FLAC or nothing. For the user's own server
     * leading the chain ahead of Qobuz ([StreamSourceRegistry]): there, an AAC answer for a
     * CD-only song would stand in for a FLAC that Qobuz still has. The AAC is asked for after
     * Qobuz has missed too, through [resolve].
     */
    suspend fun resolveLossless(track: TrackEntity): StreamUrl? = resolve(track, losslessOnly = true)

    private suspend fun resolve(track: TrackEntity, losslessOnly: Boolean): StreamUrl? {
        if (!client.isConfigured()) return null
        val query = track.toQuery()
        // allowAac: a CD-only track streams as Tidal's 320 kbps AAC rather than
        // falling through to the lossy rungs below (JioSaavn / YouTube) — unless
        // the user switched "Tidal AAC when no FLAC" off (Tidal = FLAC only).
        val allowAac = !losslessOnly && losslessPrefs.tidalAacFallbackNow()
        // "CD means CD" (decision D15): at the CD streaming tier of the network the phone is on,
        // Stash's Tidal add-on is asked for CD FLAC and no higher. The legacy relay, and so the
        // user's own server, cannot be asked that and answers what Tidal gives ([TidalClient.lookup]).
        val cdOnly = quality.streamingTier() == LosslessQualityTier.CD
        val s = client.resolve(query, allowAac = allowAac, cdOnly = cdOnly) ?: run {
            Log.d(TAG, "no_result id=${track.id}")
            return null
        }
        return StreamUrl(
            url = s.url,
            expiresAtMs = s.expiresAtMs,
            codec = s.codec,
            bitsPerSample = s.bitDepth.takeIf { it > 0 && s.codec == "flac" },
            sampleRateHz = s.sampleRateHz.takeIf { it > 0 },
            bitrateKbps = s.bitrateKbps.takeIf { it > 0 },
            coverArtUrl = s.coverArtUrl,
            catalog = s.catalog,
            origin = ORIGIN,
            isDash = s.isDash,
            level = s.level,
        )
    }

    companion object {
        private const val TAG = "TidalStreamResolver"
        const val ORIGIN = "tidal"
    }
}
