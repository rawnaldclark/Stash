package com.stash.core.addons

import com.stash.addons.contract.Artwork
import com.stash.addons.contract.Codec
import com.stash.addons.contract.Container
import com.stash.addons.contract.Delivery
import com.stash.addons.contract.ErrorCode
import com.stash.addons.contract.SearchResponse
import com.stash.addons.contract.StreamInfo
import com.stash.addons.contract.StreamRequest
import com.stash.addons.contract.Tier
import com.stash.addons.contract.Track
import com.stash.core.mornye.MornyeDownload
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyeException
import com.stash.core.mornye.MornyePlays
import com.stash.core.mornye.MornyeSong
import com.stash.core.mornye.MornyeTrouble
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What [HttpAddonClient] asks of a Mornye extension ([AddonDialect.MORNYE]) in place of an HTTP route: in this process,
 * through the engine. Both throw [MornyeException]; the client maps its trouble onto an [AddonFailure].
 */
interface MornyeTransport {
    suspend fun search(addon: InstalledAddon, query: String, limit: Int): SearchResponse

    /**
     * The song [id] ready to play: it is downloaded until it can be read (a FLAC or a fast-start MP4 plays as it comes in),
     * and the answer's URL is `stash-mornye://play/<handle>` ([MornyePlays]).
     */
    suspend fun stream(addon: InstalledAddon, id: String): StreamInfo
}

/** Nothing is in the build: every call fails (tests that do not touch Mornye, and a build without it). */
object NoMornyeTransport : MornyeTransport {
    override suspend fun search(addon: InstalledAddon, query: String, limit: Int): SearchResponse =
        throw MornyeException(MornyeTrouble.Missing("Mornye extensions are not available"))

    override suspend fun stream(addon: InstalledAddon, id: String): StreamInfo =
        throw MornyeException(MornyeTrouble.Missing("Mornye extensions are not available"))
}

/** The real transport: the app's one [MornyeEngine], with [MornyePlays] holding the jobs behind the stream URLs. */
@Singleton
class EngineMornyeTransport @Inject constructor(
    private val engine: MornyeEngine,
    private val plays: MornyePlays,
) : MornyeTransport {

    override suspend fun search(addon: InstalledAddon, query: String, limit: Int): SearchResponse {
        val key = keyOf(addon)
        return SearchResponse(tracks = engine.search(key, query, limit).mapNotNull(::trackOf))
    }

    override suspend fun stream(addon: InstalledAddon, id: String): StreamInfo {
        val prepared = plays.prepare(keyOf(addon), id, quality = null, waitMs = PREPARE_MS)
        return streamInfoOf(prepared.uri, prepared.download, declared = addon.manifest.stream?.knownTiers.orEmpty())
    }

    private fun keyOf(addon: InstalledAddon): String =
        MornyeAddons.keyOf(addon) ?: throw MornyeException(MornyeTrouble.Missing("Not a Mornye extension"))

    companion object {
        /** How long a song may take to become readable. The resolve deadline is 45 s; the rung's budget is shorter. */
        const val PREPARE_MS = 25_000L

        /** A search row as an add-on's track; one with no title or artist is no use to the matcher. */
        internal fun trackOf(song: MornyeSong): Track? {
            if (song.id.isBlank() || song.name.isBlank() || song.artists.isBlank()) return null
            return Track(
                id = song.id,
                title = song.name,
                artist = song.artists,
                album = song.album?.takeIf { it.isNotBlank() },
                durationMs = song.durationMs?.takeIf { it > 0 },
                isrc = song.isrc?.takeIf { it.isNotBlank() },
                artwork = song.artwork?.takeIf { it.startsWith("https://") }?.let { listOf(Artwork(it)) },
            )
        }

        /** The player's view of a download: the tier follows what the file is, as the PC reads it (lossless codecs, then 256 kbps). */
        internal fun streamInfoOf(uri: String, d: MornyeDownload, declared: List<Tier>): StreamInfo {
            val codec = when (d.codec) {
                "flac" -> Codec.FLAC
                "alac" -> Codec.ALAC
                "pcm" -> Codec.PCM
                "aac" -> Codec.AAC
                "mp3" -> Codec.MP3
                "opus" -> Codec.OPUS
                "vorbis" -> Codec.VORBIS
                else -> null
            }
            val depth = d.bitDepth?.takeIf { it > 0 }
            val rate = d.sampleRate?.takeIf { it > 0 }
            // A file still coming in has no bitrate yet: its length over the song's, else the best the extension declares.
            val bps = d.bitrate?.takeIf { it > 0 }
                ?: run {
                    val total = d.total
                    val ms = d.durationMs
                    if (total != null && total > 0 && ms != null && ms > 0) total * 8_000 / ms else null
                }
            val tier = when {
                codec?.lossless == true -> if ((depth ?: 16) > 16 || (rate ?: 44_100) > 48_000) Tier.HIRES else Tier.LOSSLESS
                bps != null -> if (bps >= 256_000) Tier.HIGH else Tier.LOW
                else -> declared.filterNot { it.isLossless }.maxOrNull() ?: Tier.HIGH
            }
            return StreamInfo(
                url = uri,
                manifest = Delivery.NONE,
                tier = tier,
                cors = false,
                codec = codec,
                container = when (d.contentType) {
                    "audio/flac" -> Container.FLAC
                    "audio/mp4" -> Container.MP4
                    "audio/mpeg" -> Container.MP3
                    "audio/ogg" -> Container.OGG
                    "audio/webm" -> Container.WEBM
                    "audio/wav" -> Container.WAV
                    else -> null
                },
                mime = d.contentType,
                bitrate = bps?.takeIf { it in 1..Int.MAX_VALUE }?.toInt(),
                sampleRate = rate,
                bitDepth = depth,
                durationMs = d.durationMs?.takeIf { it > 0 },
                quality = d.quality,
            )
        }

        /** An engine trouble as the failure the client files it under (its circuit hears of it like an HTTP add-on's answer). */
        internal fun failureOf(trouble: MornyeTrouble): AddonFailure = when (trouble) {
            // The extension tried and failed: it counts toward the add-on's breaker.
            is MornyeTrouble.Failed -> AddonFailure.Refused(ErrorCode.UNAVAILABLE, 503, null, null)
            // It cannot give this song: a miss, never a failure of the extension.
            is MornyeTrouble.Unavailable -> AddonFailure.Refused(ErrorCode.NOT_FOUND, 404, null, null)
            is MornyeTrouble.RateLimited ->
                AddonFailure.Refused(ErrorCode.RATE_LIMITED, 429, trouble.seconds.coerceIn(1, 86_400).toInt(), null)
            // Its page must be passed first: it is no source until then (the registry leaves it out when it is not ready).
            is MornyeTrouble.Verify -> AddonFailure.Refused(ErrorCode.UNAUTHORIZED, 401, null, null)
            // Not installed, or off: not asked.
            is MornyeTrouble.Missing -> AddonFailure.NotOffered
        }
    }
}
