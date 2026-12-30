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
import com.stash.core.mornye.MornyeKeeper
import com.stash.core.mornye.MornyePlays
import com.stash.core.mornye.MornyeSong
import com.stash.core.mornye.MornyeTrouble
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What [HttpAddonClient] asks of a Mornye extension ([AddonDialect.MORNYE]) in place of an HTTP route: in this process,
 * through the engine. Both throw [MornyeException]; the client maps its trouble onto an [AddonFailure].
 */
interface MornyeTransport {
    suspend fun search(addon: InstalledAddon, query: String, limit: Int): SearchResponse

    /**
     * The song [id] as the extension describes it when asked for it alone, waiting at most [limitMs]: what its search row left
     * out, above all its length. Null when it says nothing of the song. Out of time is [SteppedAsideException]: nothing is
     * known then of the song or of the extension.
     */
    suspend fun details(addon: InstalledAddon, id: String, limitMs: Long): Track? = null

    /**
     * The song [id] ready to play at the quality [request] asks for: the extension's option that fits it is chosen
     * ([MornyeQuality.pick]), the song is downloaded until it can be read (a FLAC or a fast-start MP4 plays as it comes
     * in), and the answer's URL is `stash-mornye://play/<handle>` ([MornyePlays]). How long that may take is the play's
     * business: see [ResolveDeadline].
     */
    suspend fun stream(addon: InstalledAddon, id: String, request: StreamRequest): StreamInfo

    /**
     * Keeps the song [id] at the quality [request] asks for: downloaded as a file of its own (not for playing) and moved to
     * [destination]. Refused (a trouble, nothing downloaded) when the extension is not lossless or has no option in range.
     */
    suspend fun keep(
        addon: InstalledAddon, id: String, request: StreamRequest, destination: java.io.File, limits: KeepLimits, onProgress: (Long, Long) -> Unit,
    ): KeptSong
}

/** What the caller allows a keep: how long the download may take (from when it starts) and how big the file may be. */
class KeepLimits(val timeLimitMs: Long? = null, val maxBytes: Long? = null)

/**
 * A song kept from an extension: the file, and what the engine says it is (null when not known). [codec] is `flac` or `alac`
 * ([MornyeKeepRefused] otherwise); either may come inside an MP4 file, which the caller makes into a FLAC file.
 */
class KeptSong(
    val file: java.io.File,
    val codec: String?,
    val bitDepth: Int? = null,
    val sampleRate: Int? = null,
    val quality: String? = null,
    /** The file's own length, as the engine measured it. */
    val durationMs: Long? = null,
)

/**
 * The extension cannot give this song as the file that was asked for (no option in range, a lossy file, a file outside
 * the range or bigger than the song can be): a refusal about the song, filed as [ErrorCode.QUALITY_UNAVAILABLE]. Nothing
 * is downloaded for the up-front ones, and a file that arrived is never moved.
 */
class MornyeKeepRefused(message: String) : Exception(message)

/**
 * How much of a play's resolve deadline is left, carried in the coroutine context from where the deadline starts (the
 * stream source registry) down to a Mornye extension's preparation, so that it never takes the time the sources after it
 * (JioSaavn, YouTube) need. Without one (a background fetch, a test) preparation has its full time.
 */
class ResolveDeadline(private val deadlineMs: Long, private val startedNanos: Long = System.nanoTime()) :
    AbstractCoroutineContextElement(Key) {
    /** Milliseconds until the deadline, from now. */
    fun remainingMs(nanoTime: Long = System.nanoTime()): Long = deadlineMs - (nanoTime - startedNanos) / 1_000_000

    companion object Key : CoroutineContext.Key<ResolveDeadline>
}

/** Thrown by a transport that has no time for a call: the client files it as [AddonFailure.SteppedAside]. */
class SteppedAsideException : Exception("stepped aside")

/** Nothing is in the build: every call fails (tests that do not touch Mornye, and a build without it). */
object NoMornyeTransport : MornyeTransport {
    override suspend fun search(addon: InstalledAddon, query: String, limit: Int): SearchResponse =
        throw MornyeException(MornyeTrouble.Missing("Mornye extensions are not available"))

    override suspend fun stream(addon: InstalledAddon, id: String, request: StreamRequest): StreamInfo =
        throw MornyeException(MornyeTrouble.Missing("Mornye extensions are not available"))

    override suspend fun keep(
        addon: InstalledAddon, id: String, request: StreamRequest, destination: java.io.File, limits: KeepLimits, onProgress: (Long, Long) -> Unit,
    ): KeptSong = throw MornyeException(MornyeTrouble.Missing("Mornye extensions are not available"))
}

/** The real transport: the app's one [MornyeEngine], with [MornyePlays] holding the jobs behind the stream URLs. */
@Singleton
class EngineMornyeTransport @Inject constructor(
    private val engine: MornyeEngine,
    private val plays: MornyePlays,
    private val keeper: MornyeKeeper,
) : MornyeTransport {
    /** Where searches run, so one can be abandoned at its limit (see [search]). */
    private val searchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Per extension: the search that was given up on and still holds an engine thread. */
    private val abandoned = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<*>>()

    /** How long a search is waited for; tests shorten it. */
    @Volatile internal var searchLimitMs: Long = SEARCH_MS

    override suspend fun keep(
        addon: InstalledAddon, id: String, request: StreamRequest, destination: java.io.File, limits: KeepLimits, onProgress: (Long, Long) -> Unit,
    ): KeptSong {
        val key = keyOf(addon)
        // Lossless extensions only (lossy ones come later): nothing is downloaded for a range that is not lossless, nor for
        // an extension with no lossless option in it. Both are refusals about the song's quality, not about the song.
        if (!request.minTier.isLossless) throw MornyeKeepRefused("only lossless songs are kept")
        val options = engine.installed.value.firstOrNull { it.key == key }?.qualityOptions
        val quality = options?.let { MornyeQuality.pick(it, request, forKeeping = true) }
            ?: throw MornyeKeepRefused("no lossless quality in range")
        val kept = try {
            keeper.keep(
                key, id, quality, destination, limits.timeLimitMs, onProgress,
                // The engine says what the file is before it is moved: lossless, in the range asked for, no bigger than the song can be.
                check = { done -> checkKept(done, request, limits) },
            )
        } catch (e: MornyeException) {
            readAgain(e)
            throw e
        }
        return KeptSong(kept.file, kept.codec, kept.bitDepth, kept.sampleRate, kept.quality, kept.durationMs)
    }

    private fun checkKept(done: com.stash.core.mornye.MornyeDownload, request: StreamRequest, limits: KeepLimits) {
        // Lossless by the engine's own look at the file, whatever the option was called: an extension that falls back to AAC
        // (Apple Music without a supporter's key) is refused.
        if (done.codec != "flac" && done.codec != "alac") throw MornyeKeepRefused("the file is not a FLAC or ALAC")
        if (!request.allows(streamInfoOf("", done, emptyList()))) throw MornyeKeepRefused("the file is outside the quality asked for")
        val size = done.total?.takeIf { it > 0 } ?: done.written
        if (limits.maxBytes != null && size > limits.maxBytes) throw MornyeKeepRefused("the file is bigger than the song can be")
    }

    override suspend fun search(addon: InstalledAddon, query: String, limit: Int): SearchResponse {
        val key = keyOf(addon)
        // Finding and matching the song has the budget any add-on has; the preparation comes after, with its own.
        val found = abandonable(key, searchLimitMs) { engine.search(key, query, limit) }
            ?: throw MornyeException(MornyeTrouble.Failed("the search took too long"))
        return SearchResponse(tracks = found.mapNotNull(::trackOf))
    }

    override suspend fun details(addon: InstalledAddon, id: String, limitMs: Long): Track? {
        val key = keyOf(addon)
        val answer = abandonable(key, limitMs) { listOfNotNull(engine.details(key, id)) } ?: throw SteppedAsideException()
        return answer.firstOrNull()?.let(::trackOf)
    }

    /**
     * What [ask] of the extension [key] answers within [limitMs], or null when it did not in time. The native call cannot be
     * interrupted (its own limit is 30 s), so it runs in a call this waiter ABANDONS at the limit: the play moves on at once,
     * and the stuck call goes on holding one engine thread until the native side gives it up.
     */
    private suspend fun <T : Any> abandonable(key: String, limitMs: Long, ask: suspend () -> T): T? {
        // One of this extension's that was abandoned is still running in the engine: another now would only queue behind it.
        // It steps aside (no failure of the extension, so no breaker count) until the stuck call is over.
        if (abandoned[key]?.isCompleted == false) throw SteppedAsideException()
        val call = searchScope.async { ask() }
        val found = try {
            withTimeoutOrNull(limitMs) { call.await() }
        } catch (e: MornyeException) {
            readAgain(e)
            throw e
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        }
        if (found == null) {
            // Cancelling cannot interrupt the native call: it is remembered until it ends.
            abandoned[key] = call
            call.invokeOnCompletion { abandoned.remove(key, call) }
            call.cancel()
        }
        return found
    }

    override suspend fun stream(addon: InstalledAddon, id: String, request: StreamRequest): StreamInfo {
        val key = keyOf(addon)
        val waitMs = prepareBudgetMs(coroutineContext[ResolveDeadline]?.remainingMs())
        // Too little time left for the sources after it to start a download that can finish: this one steps aside. That is
        // neither a miss of the song (no ref dropped, nothing stamped) nor a failure of the extension (no breaker count).
        if (waitMs < MIN_PREPARE_MS) throw SteppedAsideException()
        val options = engine.installed.value.firstOrNull { it.key == key }?.qualityOptions
        val quality = options?.let { MornyeQuality.pick(it, request) }
        val prepared = try {
            plays.prepare(key, id, quality, waitMs)
        } catch (e: MornyeException) {
            readAgain(e)
            throw e
        }
        return streamInfoOf(prepared.uri, prepared.download, declared = addon.manifest.stream?.knownTiers.orEmpty())
    }

    /**
     * An extension that now needs its verification page is not ready any more: the list is read again (no network) so it leaves
     * the sources. After any failure but one about the song itself: Amazon Music's says "Verification required" in words the
     * engine passes on as a plain failure, and a gateway that is asked too often fails before it says so at all.
     */
    private suspend fun readAgain(e: MornyeException) {
        when (e.trouble) {
            is MornyeTrouble.Unavailable, is MornyeTrouble.Missing -> Unit
            is MornyeTrouble.Verify, is MornyeTrouble.Failed, is MornyeTrouble.RateLimited -> try {
                engine.refreshState()
            } catch (notRead: MornyeException) {
                // It is read again at the next change.
            }
        }
    }

    private fun keyOf(addon: InstalledAddon): String =
        MornyeAddons.keyOf(addon) ?: throw MornyeException(MornyeTrouble.Missing("Not a Mornye extension"))

    companion object {
        /** Finding the song: the budget any add-on has for it. */
        const val SEARCH_MS = 6_000L

        /** The most a song may take to become readable. */
        const val MAX_PREPARE_MS = 20_000L

        /** The least worth starting a download for: with less than this left of the play's deadline the extension steps aside. */
        const val MIN_PREPARE_MS = 4_000L

        /** What the sources after this one need of the play's resolve deadline (JioSaavn, then YouTube). */
        const val RESERVE_MS = 10_000L

        /**
         * How long a song may take to become readable: [MAX_PREPARE_MS], or less so that [RESERVE_MS] of the play's
         * [remainingMs] is left to the sources after it (null: no deadline in force). Zero or less: no time for it.
         */
        internal fun prepareBudgetMs(remainingMs: Long?): Long =
            if (remainingMs == null) MAX_PREPARE_MS else (remainingMs - RESERVE_MS).coerceAtMost(MAX_PREPARE_MS)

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
