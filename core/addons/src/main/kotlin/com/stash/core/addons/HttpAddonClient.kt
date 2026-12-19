package com.stash.core.addons

import android.util.Log
import com.stash.addons.contract.Album
import com.stash.addons.contract.Artist
import com.stash.addons.contract.CatalogGenres
import com.stash.addons.contract.CatalogPage
import com.stash.addons.contract.Descriptor
import com.stash.addons.contract.ErrorCode
import com.stash.addons.contract.Limits
import com.stash.addons.contract.Lyrics
import com.stash.addons.contract.Manifest
import com.stash.addons.contract.Quota
import com.stash.addons.contract.ResolveQuery
import com.stash.addons.contract.Resource
import com.stash.addons.contract.SearchResponse
import com.stash.addons.contract.SearchTop
import com.stash.addons.contract.StreamInfo
import com.stash.addons.contract.StreamRequest
import com.stash.addons.contract.Tier
import com.stash.addons.contract.TimeoutsMs
import com.stash.addons.contract.TokenPlacement
import com.stash.addons.contract.Track
import com.stash.addons.contract.Auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The host's HTTP client for server add-ons (Stash Add-ons v1, SPEC.md 3).
 *
 *  - **Per-route timeouts** from the contract ([TimeoutsMs]): 10 s for the manifest, search,
 *    lyrics, catalogs and quota; 15 s for resolve, stream, album and artist; 20 s for download.
 *    One deadline covers the whole call: the wait for a connection slot, redirects and body included.
 *  - **Reject, don't repair**: every answer goes through [AddonValidator] (ported from the web's
 *    `contract.ts`); one that breaks the contract is [AddonFailure.InvalidResponse].
 *  - **A `Retry-After` circuit per add-on** through [AddonRateGate] (the app's
 *    `AggregatorRateLimiter`), keyed [rateKey]: a 429 or a 503 with `Retry-After` pauses the
 *    add-on for that long, repeated failures trip its breaker, and a paused add-on is not asked.
 *    `quota_exceeded` pauses only the metered routes (stream and download, keyed [meteredKey]),
 *    as SPEC.md 7 says: search, lyrics and the rest go on. A 5xx other than 503 is `unavailable`
 *    whatever its body says.
 *  - **Install-signing headers for first-party add-ons only** ([AddonTrust], the signed config's
 *    rule that `RelaySigner.isOwnerRelay` used), on stream, download and quota calls, as the Tidal
 *    relay gets them today. The payload is the id exactly as sent (`td:12345`), and `quota` for
 *    `/quota` (SPEC.md 6, informative).
 *  - **v0 add-ons** (`stash: 0`, the web player's contract) are read through [AddonV0]: their
 *    manifest and streams as v1 (SPEC.md 10.1). **Eclipse-family add-ons** (no `stash`) through
 *    [AddonEclipse] (SPEC.md 10.2, add-ons plan phase 4 §2.3), asked with their own parameters.
 *  - **The base rules** for an add-on the user added (phase 4 §2.6): its URLs, every redirect hop
 *    and every URL it hands back must name a public host, and its DNS answers must be public
 *    ([PublicOnlyDns]). Every request carries `User-Agent: Stash/<versionName>`.
 *  - At most 3 redirects, https only; a header token and the signing headers never go to another
 *    origin. Bodies over 2 MiB are rejected.
 *  - Nothing logs a URL or a token: an add-on's base can carry its token (SPEC.md 6). A token
 *    or header value a request can't carry is a [AddonFailure.Network] with a fixed log line
 *    (OkHttp's own message would repeat the value). Text the add-on sent is logged cut short and
 *    without control characters. The client is built from the app's shared one (its connection
 *    pool, DNS and TLS) WITHOUT the app's interceptors, whose debug logging prints request URLs.
 */
@Singleton
class HttpAddonClient @Inject constructor(
    sharedClient: OkHttpClient,
    private val rateGate: AddonRateGate,
    private val trust: AddonTrust,
    private val signer: AddonInstallSigner,
    hostOptions: AddonHostOptions = StrictAddonHost,
    /** Told when [mediaClient]'s guard refuses a stream's fetch ([AddonMediaRefusals]). */
    private val refusals: AddonMediaRefusals = NoMediaRefusals,
    /** Where a Mornye extension ([AddonDialect.MORNYE]) is asked: in this process, not over HTTP. */
    private val mornye: MornyeTransport = NoMornyeTransport,
) {
    /**
     * The URL rule's development exception (SPEC.md 1.1): `http:` on localhost, for debug builds
     * ([AddonHostOptions]) and for a MockWebServer add-on in tests. The base every call's rules
     * start from: [optionsFor] adds the base rules for an add-on Stash doesn't vouch for.
     */
    internal var options: AddonValidator.Options = AddonValidator.Options(allowLocalHttp = hostOptions.allowLocalHttp)

    /** Tests: the clock the deadline is measured on. */
    internal var nowMs: () -> Long = System::currentTimeMillis

    /** Tests: sees every line this client logs, to prove none carries a secret. */
    internal var logHook: ((String) -> Unit)? = null

    /** Tests: the longest a foreground play waits for a song still being prepared ([PREPARING_WAIT_MS]). */
    internal var preparingWaitCapMs: Long = PREPARING_WAIT_MS

    /** `Stash/<versionName>` on every add-on request (add-ons plan phase 4 §2.3). */
    private val userAgent: String = hostOptions.userAgent

    private val http: OkHttpClient = sharedClient.newBuilder()
        .apply {
            interceptors().clear()
            networkInterceptors().clear()
        }
        .followRedirects(false)
        .followSslRedirects(false)
        // The app's shared client speaks TLS only (MODERN_TLS). The development exception needs
        // cleartext too; the URL rule still limits it to 127.0.0.1, localhost and [::1].
        .apply { if (hostOptions.allowLocalHttp) connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT)) }
        .build()

    /**
     * [http] for add-ons Stash doesn't vouch for: its DNS drops private answers ([PublicOnlyDns]).
     * OkHttp pools connections per address, and an address includes its DNS, so a connection one
     * client made is never handed to the other.
     */
    private val publicHttp: OkHttpClient = PublicOnlyDns(sharedClient.dns, allowLoopback = hostOptions.allowLocalHttp).let { dns ->
        http.newBuilder()
            .dns(dns)
            // Behind a proxy the DNS above is never asked for the add-on's name: ask it here (review-882 M2).
            .addInterceptor(AddonMediaGuard.proxyGuard(dns, sharedClient.proxy, sharedClient.proxySelector))
            .build()
    }

    /**
     * What EVERY fetch of a URL an add-on handed over goes through (`addon:` origins and sources,
     * add-ons plan phase 4 §2.6; review-882 B1): the player's streams, the downloader's files and
     * the DASH downloader's manifests and segments. The app's shared client without its
     * interceptors (their debug logging prints URLs, and a stream URL can carry a signature), and:
     *  - [AddonMediaGuard]: the URL rule on the first URL and on every redirect hop, which it
     *    follows by hand, so an address on the user's own network is refused before any
     *    connection is opened; `User-Agent: Stash/<version>` on every hop;
     *  - [PublicOnlyDns]: a name that resolves to the user's own network is refused;
     *  - [PublicOnlyDns.connectionGuard]: the last check, on the connection's peer.
     *
     * A consumer that fetched an add-on's URL on any other client would have none of this: the
     * wiring tests (`AddonMediaClientTest`, `AddonFetchWiringTest`) hold each one to it.
     */
    val mediaClient: OkHttpClient by lazy {
        val dns = PublicOnlyDns(sharedClient.dns, allowLoopback = hostOptions.allowLocalHttp)
        sharedClient.newBuilder()
            .apply {
                interceptors().clear()
                networkInterceptors().clear()
            }
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(dns)
            .addInterceptor(
                AddonMediaGuard(
                    allowed = { AddonValidator.isAllowedUrl(it.toString(), optionsFor(publicOnly = true), Limits.STREAM_URL) },
                    isLocalAddress = { AddonValidator.isLocalAddressUrl(it.toString(), optionsFor(publicOnly = true)) },
                    publicDns = dns,
                    proxy = sharedClient.proxy,
                    proxySelector = sharedClient.proxySelector,
                    userAgent = userAgent,
                    onRefused = { stream, why -> refusals.refused(stream, why) },
                ),
            )
            .addNetworkInterceptor(PublicOnlyDns.connectionGuard(allowLoopback = hostOptions.allowLocalHttp))
            .apply { if (hostOptions.allowLocalHttp) connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT)) }
            .build()
    }

    /** The User-Agent the player sends with add-on media: the same as the API calls'. */
    val mediaUserAgent: String get() = userAgent

    /**
     * The rules a call follows: [options], plus the base rules ([AddonValidator.Options.publicOnly])
     * for an add-on Stash doesn't run ([Trust.UNOFFICIAL]). The signed config's defaults and the
     * signed index's add-ons are Stash's own (add-ons plan phase 4 §2.6).
     */
    fun optionsFor(publicOnly: Boolean): AddonValidator.Options = options.copy(publicOnly = publicOnly)

    private fun optionsFor(addon: InstalledAddon): AddonValidator.Options = optionsFor(publicOnly = addon.trust == Trust.UNOFFICIAL)

    private val unauthorizedIds = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The add-ons whose last answer was a plain 401: the token in their link stopped working, and
     * they are left alone for [UNAUTHORIZED_PAUSE_MS]. Their page says "Needs a new link" (add-ons
     * plan phase 4 §2.9). An id leaves on its next good answer, or through [forgive]. Kept in
     * memory only: after a restart the first refusal says it again.
     */
    val unauthorized: StateFlow<Set<String>> = unauthorizedIds.asStateFlow()

    /**
     * A play stopped waiting for [addonId] (the host's own budget for an add-on Stash doesn't run):
     * a failure for its breaker, as a timeout is, so an add-on that is slow every time stops being
     * asked instead of holding every play for that long.
     */
    suspend fun reportTooSlow(addonId: String) = rateGate.onFailure(rateKey(addonId))

    private val onlyBitChordIds = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The add-ons that answered a call with BitChord's own 401 (`WWW-Authenticate: BitChord`): they
     * serve only the genuine BitChord, and Stash respects that by not asking them again (the
     * registry holds them). An id leaves through [forgive].
     */
    val onlyBitChord: StateFlow<Set<String>> = onlyBitChordIds.asStateFlow()

    /** The user replaced [addonId]'s link (or removed it): its pause ends now and the 401 is forgotten. */
    suspend fun forgive(addonId: String) {
        unauthorizedIds.update { it - addonId }
        onlyBitChordIds.update { it - addonId }
        rateGate.reset(rateKey(addonId))
        rateGate.reset(meteredKey(addonId))
    }

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The routes and their timeouts (SPEC.md 3.1). [resource]: the one the manifest must list.
     * [metered]: a call that spends the caller's allowance (SPEC.md 4.8), paused by `quota_exceeded`.
     */
    enum class Route(val timeoutMs: Long, val resource: Resource?, val metered: Boolean = false) {
        MANIFEST(TimeoutsMs.MANIFEST, null),
        SEARCH(TimeoutsMs.SEARCH, Resource.SEARCH),
        RESOLVE(TimeoutsMs.RESOLVE, Resource.RESOLVE),
        STREAM(TimeoutsMs.STREAM, Resource.STREAM, metered = true),
        DOWNLOAD(TimeoutsMs.DOWNLOAD, Resource.DOWNLOAD, metered = true),
        LYRICS(TimeoutsMs.LYRICS, Resource.LYRICS),
        ALBUM(TimeoutsMs.ALBUM, Resource.ALBUM),
        TRACK(TimeoutsMs.ALBUM, Resource.TRACK),
        ARTIST(TimeoutsMs.ARTIST, Resource.ARTIST),
        CATALOG(TimeoutsMs.CATALOG, Resource.CATALOG),
        CATALOG_GENRES(TimeoutsMs.CATALOG, Resource.CATALOG),
        QUOTA(TimeoutsMs.QUOTA, Resource.QUOTA),

        /** `GET /account/refresh`, first-party Tidal only: not a manifest resource, never gated or counted. */
        ACCOUNT(TimeoutsMs.QUOTA, null),
    }

    // ---------------------------------------------------------------------------------------------- routes

    /**
     * `GET <base>manifest.json`: never with a header token (SPEC.md 6), never paused or signed. A v1
     * manifest, a v0 one read as v1 ([AddonV0]), or an Eclipse-family one ([AddonEclipse]); anything
     * else is an invalid response. [publicOnly]: the base rules ([optionsFor]); true for a link the
     * user added, false for the signed config's defaults.
     */
    suspend fun manifest(base: String, publicOnly: Boolean = true): AddonResult<Manifest> =
        when (val r = readManifest(base, publicOnly)) {
            is AddonResult.Ok -> AddonResult.Ok(r.value.manifest)
            is AddonResult.Failed -> r
        }

    /** [manifest], with the dialect it came in and an Eclipse add-on's traits. */
    suspend fun readManifest(base: String, publicOnly: Boolean = true, file: String = MANIFEST_FILE): AddonResult<AddonManifest> =
        when (val r = manifestWithJson(base, publicOnly, file)) {
            is AddonResult.Ok -> AddonResult.Ok(r.value.first)
            is AddonResult.Failed -> r
        }

    /**
     * [readManifest], with the checked answer as JSON text too, for a host that keeps the last good
     * manifest across restarts ([AddonManifestStore]). The text holds no URL or token of ours.
     * [file]: the manifest's file name under [base] ([manifestFileOf]); BitChord-style links may
     * name it anything ending in `.json`.
     *
     * The text is the answer as it arrived, never the parsed tree written out again: the validator
     * ignores keys it doesn't know, so a valid manifest can carry a value nested tens of thousands
     * deep, and `JsonElement.toString()` recurses once per level (a `StackOverflowError`, which no
     * `catch (e: Exception)` above this call stops). A manifest is at most [MANIFEST_BYTES].
     */
    suspend fun manifestWithJson(
        base: String, publicOnly: Boolean = true, file: String = MANIFEST_FILE,
    ): AddonResult<Pair<AddonManifest, String>> {
        val opts = optionsFor(publicOnly)
        return exchange(null, base, Route.MANIFEST, listOf(file), emptyList(), signPayload = null, opts) { element, text ->
            AddonValidator.readManifest(element, opts) to text
        }
    }

    /**
     * `GET /search` (SPEC.md 4.2), with artists, albums and ids the manifest can't back dropped.
     * [circuit] false: a caller that keeps its own busy circuit (the named Tidal rung) asks
     * without this client's `Retry-After` gate, which then neither holds the call nor hears of it.
     * An Eclipse-family add-on is sent `q` alone, and its rows read through [AddonEclipse].
     */
    suspend fun search(
        addon: InstalledAddon, q: String, limit: Int = 20, paced: Boolean = false, circuit: Boolean = true,
        userHeaders: Map<String, String> = emptyMap(),
    ): AddonResult<SearchResponse> {
        if (addon.dialect == AddonDialect.MORNYE) {
            return inProcess(addon, Route.SEARCH, paced, circuit) { mornye.search(addon, q.take(200), limit.coerceIn(1, 200)) }
        }
        val opts = optionsFor(addon)
        val eclipse = addon.dialect == AddonDialect.ECLIPSE
        val params = if (eclipse) listOf("q" to q.take(200)) else listOf("q" to q.take(200), "limit" to limit.coerceIn(1, 200).toString())
        return call(addon, Route.SEARCH, emptyList(), params, paced = paced, circuit = circuit, userHeaders = userHeaders) {
            gateSearch(addon.manifest, if (eclipse) AddonEclipse.searchResponse(it, opts) else AddonValidator.searchResponse(it, opts))
        }
    }

    /**
     * `GET /resolve` (SPEC.md 4.3, draft 2): the add-on's own item for the same song as [query], or
     * null for no match. An item that breaks rule 3 (length) or rule 7 (`maxTier` below the asked
     * `minTier`) is rejected; its ISRC alone never is.
     *
     * Eclipse-family add-ons get `title`, `artist`, `isrc` and `durationMs` only; one that lists
     * `isrc` without `resolve` is asked `/resolve-isrc?isrc=`, and only for a song with an ISRC.
     */
    suspend fun resolve(addon: InstalledAddon, query: ResolveQuery, paced: Boolean = false): AddonResult<Track?> {
        // A Mornye extension finds songs by search only: the song is matched on the phone.
        if (addon.dialect == AddonDialect.MORNYE) return AddonResult.Failed(AddonFailure.NotOffered)
        val opts = optionsFor(addon)
        if (addon.dialect == AddonDialect.ECLIPSE) {
            val song = query.song
            if (addon.eclipse?.resolveViaIsrc == true) {
                val isrc = song.isrc?.takeIf { it.isNotBlank() } ?: return AddonResult.Ok(null)
                return call(addon, Route.RESOLVE, listOf("resolve-isrc"), listOf("isrc" to isrc), paced = paced) {
                    AddonEclipse.resolveIsrcResponse(it, song)
                }
            }
            val params = buildList {
                add("title" to song.title)
                add("artist" to song.artist)
                song.isrc?.takeIf { it.isNotBlank() }?.let { add("isrc" to it) }
                song.durationMs?.takeIf { it > 0 }?.let { add("durationMs" to it.toString()) }
            }
            // No [AddonValidator.checkResolve] here: "the same song or null" is v1's promise. An
            // Eclipse-family /resolve often answers its top search hit, and an item of another
            // length is then an honest answer about another song, not a broken one: the host's
            // matcher judges it like a search row (review-882 round 2, F8). Thrown out here it
            // counted toward the breaker, and three in a row paused the add-on for 30 minutes.
            // The dialect has no `maxTier`, so rule 7 has nothing to check either.
            return call(addon, Route.RESOLVE, emptyList(), params, paced = paced) {
                val item = AddonEclipse.resolveResponse(it, opts) ?: return@call null
                gateIds(addon.manifest, item)
            }
        }
        return call(addon, Route.RESOLVE, emptyList(), resolveParams(query), paced = paced) {
            val item = AddonValidator.resolveResponse(it, opts).item ?: return@call null
            AddonValidator.checkResolve(item, query)
            gateIds(addon.manifest, item)
        }
    }

    /**
     * `GET /stream/{id}` (SPEC.md 4.4). An answer outside [request] is `quality_unavailable` for that
     * range, in every dialect, holding the answer ([AddonFailure.Refused.held]) for a lower range of
     * the same play; one marked encrypted is not playable. [circuit]: as [search].
     */
    suspend fun stream(
        addon: InstalledAddon, id: String, request: StreamRequest, paced: Boolean = false, circuit: Boolean = true,
        userHeaders: Map<String, String> = emptyMap(),
    ): AddonResult<StreamInfo> =
        streamLike(addon, Route.STREAM, "stream", id, request, paced, circuit, userHeaders)

    /** `GET /download/{id}` (SPEC.md 4.5): as [stream], for a file the user keeps. Paced by default. */
    suspend fun download(
        addon: InstalledAddon, id: String, request: StreamRequest, paced: Boolean = true, circuit: Boolean = true,
    ): AddonResult<StreamInfo> =
        streamLike(addon, Route.DOWNLOAD, "download", id, request, paced, circuit)

    /**
     * Keeps the song [id] of a Mornye extension ([addon] must be one): downloaded in the engine and moved to [destination],
     * never fetched by URL. The same gates as a play (the circuit, the metered pause), paced as a download. A range its
     * declared tiers cannot reach is refused before anything is downloaded.
     *
     * Only the extension's own faults reach its circuit: a rate limit, a page to verify, "cannot give this song", and a
     * download that stopped coming in. A file that is not what was asked for (its quality, its size) is the song's refusal
     * (`quality_unavailable`), an answer and not a fault. What is ours is no report at all and no refusal of the song: a
     * move that failed (disk full), a file in the song cache, the engine's own limits, a busy slot ([AddonFailure.SteppedAside]).
     */
    suspend fun keepMornye(
        addon: InstalledAddon, id: String, request: StreamRequest, destination: java.io.File,
        limits: KeepLimits = KeepLimits(), paced: Boolean = true, onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): AddonResult<KeptSong> {
        if (addon.dialect != AddonDialect.MORNYE) return AddonResult.Failed(AddonFailure.NotOffered)
        if (!addon.offers(Resource.STREAM)) return AddonResult.Failed(AddonFailure.NotOffered)
        val declared = addon.manifest.stream?.knownTiers.orEmpty()
        if (declared.isNotEmpty() && declared.none { it in request.minTier..request.tier }) {
            return AddonResult.Failed(AddonFailure.Refused(ErrorCode.QUALITY_UNAVAILABLE, 404, null, null))
        }
        val key = rateKey(addon.id)
        if (!rateGate.admit(key, paced)) return AddonResult.Failed(AddonFailure.Paused)
        if (!rateGate.admit(meteredKey(addon.id), paced = false)) return AddonResult.Failed(AddonFailure.Paused)
        val kept = try {
            mornye.keep(addon, id, request, destination, limits, onProgress)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SteppedAsideException) {
            return AddonResult.Failed(AddonFailure.SteppedAside)
        } catch (e: MornyeKeepRefused) {
            val failure = AddonFailure.Refused(ErrorCode.QUALITY_UNAVAILABLE, 404, null, null)
            report(addon.id, AddonResult.Failed(failure)) // the extension answered: no fault
            return AddonResult.Failed(failure)
        } catch (e: com.stash.core.mornye.MornyeKeepException) {
            return when (e.kind) {
                com.stash.core.mornye.MornyeKeepException.Kind.STALLED ->
                    AddonResult.Failed(AddonFailure.Timeout).also { report(addon.id, it) }
                com.stash.core.mornye.MornyeKeepException.Kind.TOO_SLOW -> AddonResult.Failed(AddonFailure.Timeout)
                com.stash.core.mornye.MornyeKeepException.Kind.LOCAL -> AddonResult.Failed(AddonFailure.Network)
            }
        } catch (e: com.stash.core.mornye.MornyeException) {
            val trouble = e.trouble
            return when (trouble) {
                is com.stash.core.mornye.MornyeTrouble.Unavailable,
                is com.stash.core.mornye.MornyeTrouble.RateLimited,
                is com.stash.core.mornye.MornyeTrouble.Verify,
                is com.stash.core.mornye.MornyeTrouble.Missing,
                -> AddonResult.Failed(EngineMornyeTransport.failureOf(trouble)).also { report(addon.id, it) }
                // A generic failure of the download: not reported either way (it may be the network, the disk or the extension).
                is com.stash.core.mornye.MornyeTrouble.Failed -> AddonResult.Failed(AddonFailure.Network)
            }
        } catch (e: java.io.IOException) {
            return AddonResult.Failed(AddonFailure.Network)
        } catch (e: Exception) {
            warn("${addon.id} keep: ${e.javaClass.simpleName}")
            return AddonResult.Failed(AddonFailure.Network)
        }
        val ok = AddonResult.Ok(kept)
        report(addon.id, ok)
        return ok
    }

    private suspend fun streamLike(
        addon: InstalledAddon, route: Route, segment: String, id: String, request: StreamRequest, paced: Boolean, circuit: Boolean,
        userHeaders: Map<String, String> = emptyMap(),
    ): AddonResult<StreamInfo> {
        if (addon.dialect == AddonDialect.MORNYE) return mornyeStream(addon, route, id, request, paced, circuit)
        val opts = optionsFor(addon)
        val dialect = addon.dialect
        val params = if (dialect == AddonDialect.ECLIPSE) listOf("quality" to qualityParam(addon, request)) else request.queryParameters()
        val ask = suspend {
            call(addon, route, listOf(segment, id), params, signPayload = id, paced = paced, circuit = circuit, userHeaders = userHeaders) {
                val info = when (dialect) {
                    // Never here: streamLike answered a Mornye extension above.
                    AddonDialect.MORNYE -> throw AddonContractException("/dialect", "a Mornye extension is not asked over HTTP")
                    AddonDialect.V0 -> AddonV0.streamInfo(it, opts)
                    AddonDialect.ECLIPSE -> AddonEclipse.streamInfo(it, opts)
                    AddonDialect.V1 -> AddonValidator.streamInfo(it, opts).also { info ->
                        if (info.encrypted == true) throw AddonContractException("/encrypted", "v1 defines no keys: not playable")
                    }
                }
                // SPEC.md 10.1 and phase 4 §2.3: an answer out of range is a quality miss, never a broken answer.
                if (!answers(dialect, request, info)) {
                    throw AddonRefusalException(ErrorCode.QUALITY_UNAVAILABLE, held = info)
                }
                if (dialect == AddonDialect.ECLIPSE && AddonEclipse.tierIsDefault(info)) {
                    debug("${addon.id} ${route.name.lowercase()}: an answer that states no quality, taken at the 320 setting")
                }
                info
            }
        }
        val first = ask()
        if (first.isStreamAnswer()) wastedWaits.remove(addon.id)
        // Eclipse's per-song "still preparing": a foreground play waits once, briefly, then moves on.
        val preparing = ((first as? AddonResult.Failed)?.failure as? AddonFailure.Refused)?.takeIf { it.preparing }
        if (preparing != null && !paced) {
            // The lossy pass of a play whose lossless pass just waited for this song asks once and moves on.
            val waited = waitedFor[addon.id]
            if (waited != null && waited.first == id && nowMs() - waited.second in 0 until PREPARING_SAME_PLAY_MS) return first
            val waitMs = ((preparing.retryAfterSec ?: 1) * 1000L).coerceIn(0L, preparingWaitCapMs)
            debug("${addon.id} ${route.name.lowercase()}: still preparing; asking once more in ${waitMs} ms")
            delay(waitMs)
            waitedFor[addon.id] = id to nowMs()
            val second = ask()
            when {
                second.isStreamAnswer() -> wastedWaits.remove(addon.id)
                ((second as? AddonResult.Failed)?.failure as? AddonFailure.Refused)?.preparing == true ->
                    wastedWaits.merge(addon.id, 1) { a, b -> a + b }
            }
            return second
        }
        return first
    }

    /**
     * A Mornye extension's stream (or the file to keep): refused unasked for a range its declared tiers cannot reach (no
     * download is made for it), else the song is made ready, and an answer outside the range is `quality_unavailable` for
     * it, held for a lower range of the same play, as for any add-on.
     */
    private suspend fun mornyeStream(
        addon: InstalledAddon, route: Route, id: String, request: StreamRequest, paced: Boolean, circuit: Boolean,
    ): AddonResult<StreamInfo> {
        val declared = addon.manifest.stream?.knownTiers.orEmpty()
        if (declared.isNotEmpty() && declared.none { it in request.minTier..request.tier }) {
            return AddonResult.Failed(AddonFailure.Refused(ErrorCode.QUALITY_UNAVAILABLE, 404, null, null))
        }
        val result = inProcess(addon, route, paced, circuit) { mornye.stream(addon, id, request) }
        val info = (result as? AddonResult.Ok)?.value ?: return result
        if (!request.allows(info)) {
            return AddonResult.Failed(AddonFailure.Refused(ErrorCode.QUALITY_UNAVAILABLE, 404, null, null, held = HeldStream(info)))
        }
        return result
    }

    /**
     * One call to a Mornye extension, in this process: the same gates as [call] (the manifest's resources, the circuit, the
     * metered pause) and the circuit hears of the answer the same way. Its trouble becomes the failure it is filed as
     * ([EngineMornyeTransport.failureOf]); a cancelled caller is never one.
     */
    private suspend fun <T> inProcess(
        addon: InstalledAddon, route: Route, paced: Boolean, circuit: Boolean, block: suspend () -> T,
    ): AddonResult<T> {
        if (route.resource != null && !addon.offers(route.resource)) return AddonResult.Failed(AddonFailure.NotOffered)
        val key = rateKey(addon.id)
        if (circuit && !rateGate.admit(key, paced)) return AddonResult.Failed(AddonFailure.Paused)
        if (circuit && route.metered && !rateGate.admit(meteredKey(addon.id), paced = false)) return AddonResult.Failed(AddonFailure.Paused)
        val result: AddonResult<T> = try {
            AddonResult.Ok(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: SteppedAsideException) {
            AddonResult.Failed(AddonFailure.SteppedAside)
        } catch (e: com.stash.core.mornye.MornyeException) {
            AddonResult.Failed(EngineMornyeTransport.failureOf(e.trouble))
        } catch (e: Exception) {
            // Whatever else went wrong in the engine says nothing of the extension: said in a word, never its message.
            warn("${addon.id} ${route.name.lowercase()}: ${e.javaClass.simpleName}")
            AddonResult.Failed(AddonFailure.Network)
        }
        if (circuit) report(addon.id, result)
        return result
    }

    /**
     * How many foreground waits in a row an add-on's "still preparing" has wasted (the song was
     * still not ready after the wait), with no stream answered between (review-882 M4). A server
     * that is simply overloaded answers `503` with a short `Retry-After` for every song; read as
     * "preparing" each time, it cost every play a 3 s wait and was never paused. From
     * [PREPARING_WASTED_WAITS] on, such an answer is what SPEC.md 7 makes of any other `503`:
     * `unavailable`, pausing the add-on for its `Retry-After`. The first stream it answers ends that.
     * Memory only: a restart starts again.
     */
    private val wastedWaits = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Per add-on: the song a foreground play last waited for, and when ([nowMs]). */
    private val waitedFor = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    /** The add-on answered with a stream: in range, or held as out of range. */
    private fun AddonResult<StreamInfo>.isStreamAnswer(): Boolean =
        this is AddonResult.Ok || ((this as? AddonResult.Failed)?.failure as? AddonFailure.Refused)?.held != null

    private fun readsAsPreparing(addon: InstalledAddon?): Boolean =
        addon != null && (wastedWaits[addon.id] ?: 0) < PREPARING_WASTED_WAITS

    /**
     * The `quality` an Eclipse-family add-on is sent (phase 4 §2.3): the first option of its own
     * `quality` select, else `LOSSLESS` for a lossless range, `HIGH` for a high one, `LOW` below.
     */
    private fun qualityParam(addon: InstalledAddon, request: StreamRequest): String =
        eclipseQuality(addon.eclipse?.qualityOption, request)

    /** `GET /lyrics` by the add-on's own [id], else by [d] (SPEC.md 4.6). No lyrics is `not_found`. */
    suspend fun lyrics(addon: InstalledAddon, d: Descriptor?, id: String? = null, paced: Boolean = false): AddonResult<Lyrics> {
        val params = when {
            id != null -> listOf("id" to id)
            d != null -> descriptorParams(d).filterNot { it.first == "explicit" }
            else -> return AddonResult.Failed(AddonFailure.InvalidResponse("", "no id or descriptor"))
        }
        return call(addon, Route.LYRICS, emptyList(), params, paced = paced) { AddonValidator.lyrics(it) }
    }

    suspend fun album(addon: InstalledAddon, id: String): AddonResult<Album> {
        val opts = optionsFor(addon)
        return call(addon, Route.ALBUM, listOf("album", id), emptyList(), paced = false) {
            AddonValidator.album(it, opts).let { a -> a.copy(tracks = a.tracks.map { t -> gateIds(addon.manifest, t) }) }
        }
    }

    /** `GET /track/{id}`: one song as `{item: Track}`, for its `albumId`. Null when the add-on answers no item. */
    suspend fun track(addon: InstalledAddon, id: String): AddonResult<Track?> {
        val opts = optionsFor(addon)
        return call(addon, Route.TRACK, listOf("track", id), emptyList(), paced = false) {
            AddonValidator.resolveResponse(it, opts).item?.let { t -> gateIds(addon.manifest, t) }
        }
    }

    suspend fun artist(addon: InstalledAddon, id: String): AddonResult<Artist> {
        val opts = optionsFor(addon)
        return call(addon, Route.ARTIST, listOf("artist", id), emptyList(), paced = false) {
            AddonValidator.artist(it, opts).let { a -> a.copy(topTracks = a.topTracks.map { t -> gateIds(addon.manifest, t) }) }
        }
    }

    suspend fun catalog(addon: InstalledAddon, id: String, genre: String? = null, limit: Int = 20, offset: Int = 0): AddonResult<CatalogPage> {
        val opts = optionsFor(addon)
        val params = buildList {
            if (genre != null) add("genre" to genre)
            add("limit" to limit.coerceIn(1, 100).toString())
            add("offset" to offset.coerceAtLeast(0).toString())
        }
        return call(addon, Route.CATALOG, listOf("catalog", id), params, paced = false) { AddonValidator.catalogPage(it, opts) }
    }

    suspend fun catalogGenres(addon: InstalledAddon): AddonResult<CatalogGenres> =
        call(addon, Route.CATALOG_GENRES, listOf("catalog-genres"), emptyList(), paced = false) { AddonValidator.catalogGenres(it) }

    /**
     * `GET /quota` (SPEC.md 4.8). Signed for a first-party add-on with the payload `quota`, as the
     * Tidal relay's own `/quota` is (SPEC.md 6, informative): unsigned, it answers 401. [circuit]: as [search].
     */
    /**
     * `GET /account/refresh` on the first-party Tidal add-on: trades the listener's own Tidal refresh token (in a
     * header, never a URL) for a short-lived access token, and says whose account it is and what plan it has. The
     * add-on holds the OAuth client credentials the exchange needs; the phone never does. Signed with this install's
     * pass like a stream. Not offered to any other add-on.
     */
    suspend fun accountRefresh(addon: InstalledAddon, refreshToken: String): AddonResult<AccountGrant> {
        if (addon.dialect != AddonDialect.V1 || !trust.isFirstParty(addon.base)) return AddonResult.Failed(AddonFailure.NotOffered)
        return call(
            addon, Route.ACCOUNT, listOf("account", "refresh"), emptyList(),
            signPayload = "account", paced = false, circuit = false,
            userHeaders = mapOf(USER_REFRESH_HEADER to refreshToken),
        ) { AccountGrant.parse(it) }
    }

    suspend fun quota(addon: InstalledAddon, circuit: Boolean = true): AddonResult<Quota> =
        call(addon, Route.QUOTA, listOf("quota"), emptyList(), signPayload = QUOTA_PAYLOAD, paced = false, circuit = circuit) {
            AddonValidator.quota(it)
        }

    // ---------------------------------------------------------------------------------------------- the call

    /**
     * A route of [addon]: refused unasked when its manifest doesn't list the route's resource, when
     * its circuit is open, or (metered routes) while its allowance is paused.
     */
    private suspend fun <T> call(
        addon: InstalledAddon,
        route: Route,
        segments: List<String>,
        params: List<Pair<String, String>>,
        signPayload: String? = null,
        paced: Boolean,
        circuit: Boolean = true,
        userHeaders: Map<String, String> = emptyMap(),
        parse: (JsonElement) -> T,
    ): AddonResult<T> {
        if (route.resource != null && !addon.offers(route.resource)) return AddonResult.Failed(AddonFailure.NotOffered)
        val key = rateKey(addon.id)
        if (circuit && !rateGate.admit(key, paced)) return AddonResult.Failed(AddonFailure.Paused)
        if (circuit && route.metered && !rateGate.admit(meteredKey(addon.id), paced = false)) {
            return AddonResult.Failed(AddonFailure.Paused)
        }
        val path = if (segments.isEmpty()) listOf(route.name.lowercase().replace('_', '-')) else segments
        val withSettings = params + addon.settings.map { (k, v) -> k to v }
        val result = exchange(addon, addon.base, route, path, withSettings, signPayload, optionsFor(addon), userHeaders) { element, _ -> parse(element) }
        if (circuit) report(addon.id, result)
        return result
    }

    /** The circuit's view of [result] (SPEC.md 7 "Host does"). */
    private suspend fun report(addonId: String, result: AddonResult<*>) {
        val key = rateKey(addonId)
        when (val f = (result as? AddonResult.Failed)?.failure) {
            null -> {
                rateGate.onAnswer(key)
                if (addonId in unauthorizedIds.value) unauthorizedIds.update { it - addonId }
            }
            is AddonFailure.Refused -> when (f.code) {
                ErrorCode.RATE_LIMITED -> rateGate.onRateLimited(key, f.retryAfterSec?.let { it * 1000L })
                // "Pauses metered calls until then": the add-on answered, and its other routes go on.
                ErrorCode.QUOTA_EXCEEDED -> {
                    rateGate.onAnswer(key)
                    rateGate.onRateLimited(meteredKey(addonId), f.retryAfterSec?.let { it * 1000L })
                }
                // An Eclipse-family song still being prepared is about that song, not the add-on.
                ErrorCode.UNAVAILABLE -> when {
                    f.preparing -> rateGate.onAnswer(key)
                    f.retryAfterSec != null -> rateGate.onRateLimited(key, f.retryAfterSec * 1000L)
                    else -> rateGate.onFailure(key)
                }
                // "Stops calling; asks the user": a long pause, and its page says "Needs a new link"
                // ([unauthorized]). An add-on that serves only BitChord is not waiting for a new link.
                ErrorCode.UNAUTHORIZED -> {
                    rateGate.onRateLimited(key, UNAUTHORIZED_PAUSE_MS)
                    if (f.onlyBitChord) onlyBitChordIds.update { it + addonId } else unauthorizedIds.update { it + addonId }
                }
                ErrorCode.BAD_REQUEST, ErrorCode.NOT_FOUND, ErrorCode.QUALITY_UNAVAILABLE, ErrorCode.REGION_UNAVAILABLE ->
                    rateGate.onAnswer(key)
            }
            AddonFailure.Timeout, AddonFailure.Network, is AddonFailure.InvalidResponse -> rateGate.onFailure(key)
            AddonFailure.Paused, AddonFailure.NotOffered, AddonFailure.SteppedAside -> Unit
        }
    }

    /** [parse] gets the answer as a tree and as the text it arrived as. */
    private suspend fun <T> exchange(
        addon: InstalledAddon?,
        base: String,
        route: Route,
        segments: List<String>,
        params: List<Pair<String, String>>,
        signPayload: String?,
        opts: AddonValidator.Options,
        userHeaders: Map<String, String> = emptyMap(),
        parse: (JsonElement, String) -> T,
    ): AddonResult<T> {
        val tag = "${addon?.id ?: "manifest"} ${route.name.lowercase()}"
        val baseUrl = base.takeIf { AddonValidator.isAllowedUrl(it, opts) }?.toHttpUrlOrNull()
            ?: run {
                if (AddonValidator.isLocalAddressUrl(base, opts)) warn("$tag: ${AddonEclipse.PRIVATE_ADDRESS}")
                return AddonResult.Failed(AddonFailure.Network)
            }
        var url = baseUrl.newBuilder().apply {
            segments.forEach { addPathSegment(it) }
            params.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        val deadline = nowMs() + route.timeoutMs
        val maxBytes = if (route == Route.MANIFEST) MANIFEST_BYTES else Limits.BODY_BYTES
        val firstParty = signPayload != null && trust.isFirstParty(base)
        // A listener's own account token goes to Stash's own add-on only, and only to the origin it was asked of:
        // never to a link the user added, never along a redirect to another host.
        val userHeadersAllowed = userHeaders.isNotEmpty() && trust.isFirstParty(base)
        val client = if (opts.publicOnly) publicHttp else http
        val eclipse = addon?.dialect == AddonDialect.ECLIPSE
        var redirects = 0
        var mayResign = true
        try {
            while (true) {
                val sameOrigin = url.sameOrigin(baseUrl)
                // Building the request throws IllegalArgumentException, with the value in its
                // message, for a token or header value a request can't carry: caught below.
                val builder = Request.Builder().url(url).get()
                    .header("Accept", "application/json")
                    .header("User-Agent", userAgent)
                val token = addon?.token?.takeIf { route != Route.MANIFEST }
                if (sameOrigin && addon != null && token != null && addon.manifest.auth?.token == TokenPlacement.HEADER) {
                    builder.header(Auth.HEADER_NAME, token)
                }
                if (sameOrigin && userHeadersAllowed) userHeaders.forEach { (k, v) -> builder.header(k, v) }
                val signed = sameOrigin && firstParty && signer.sign(builder, signPayload!!)
                val remaining = deadline - nowMs()
                if (remaining <= 0) return AddonResult.Failed(AddonFailure.Timeout)
                // The call timeout only starts once OkHttp's dispatcher runs the call: this also
                // bounds the wait for a connection slot.
                val reply = withTimeoutOrNull(remaining) { execute(client, builder.build(), remaining, adoptServerTime = signed, maxBytes = maxBytes) }
                    ?: run {
                        debug("$tag: timed out")
                        return AddonResult.Failed(AddonFailure.Timeout)
                    }
                if (reply.code in 300..399 && reply.location != null) {
                    val next = url.resolve(reply.location)
                    if (next == null || ++redirects > MAX_REDIRECTS || !AddonValidator.isAllowedUrl(next.toString(), opts)) {
                        warn("$tag: redirect refused${if (next != null && AddonValidator.isLocalAddressUrl(next.toString(), opts)) " (private address)" else ""}")
                        return AddonResult.Failed(AddonFailure.Network)
                    }
                    url = next
                    continue
                }
                if (reply.code == 401 && signed && mayResign && reply.serverTimeAdopted) {
                    mayResign = false
                    continue
                }
                if (reply.tooLarge) {
                    return AddonResult.Failed(
                        AddonFailure.InvalidResponse("", if (route == Route.MANIFEST) "manifest over 64 KiB" else "body over 2 MiB"),
                    )
                }
                val text = reply.body
                val element = text?.let { runCatching { json.parseToJsonElement(it) }.getOrNull() }
                if (reply.code !in 200..299) {
                    debug("$tag: HTTP ${reply.code}")
                    // A first-party 401 that names the server's clock is a skewed signature, not a
                    // wrong token: signed once more above; still refused, it fails this call only
                    // (SPEC.md 7 `bad_request`), never the 1 h `unauthorized` pause.
                    if (reply.code == 401 && signed && reply.serverTimeNamed) {
                        return AddonResult.Failed(AddonFailure.Refused(ErrorCode.BAD_REQUEST, 401, null, null))
                    }
                    val refused = refusal(reply, element, eclipse)
                    if (refused.onlyBitChord) warn("$tag: ${AddonEclipse.ONLY_BITCHORD}")
                    val preparing = eclipse && (route == Route.STREAM || route == Route.DOWNLOAD) && refused.isPreparing()
                    if (preparing && !readsAsPreparing(addon)) debug("$tag: still preparing after ${PREPARING_WASTED_WAITS} wasted waits; read as unavailable")
                    return AddonResult.Failed(if (preparing && readsAsPreparing(addon)) refused.copy(preparing = true) else refused)
                }
                if (element == null || text == null) return AddonResult.Failed(AddonFailure.InvalidResponse("", "not JSON"))
                return try {
                    AddonResult.Ok(parse(element, text))
                } catch (e: AddonRefusalException) {
                    debug("$tag: ${e.code.wire}")
                    AddonResult.Failed(AddonFailure.Refused(e.code, reply.code, null, null, held = e.held?.let(::HeldStream)))
                } catch (e: AddonContractException) {
                    warn("$tag: invalid answer at ${loggable(e.path.ifEmpty { "/" })}: ${loggable(e.reason)}")
                    AddonResult.Failed(AddonFailure.InvalidResponse(e.path, e.reason))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // Reading an answer is not suspending and touches nothing but the answer, so
                    // whatever it throws is about the answer: a StackOverflowError on a value
                    // nested too deep, a number no rule expected. An Error is caught on purpose;
                    // it would otherwise pass every `catch (e: Exception)` between here and the
                    // caller's coroutine scope. Class name only: the message can quote the answer.
                    warn("$tag: the answer could not be read (${e.javaClass.simpleName})")
                    AddonResult.Failed(AddonFailure.InvalidResponse("", "unreadable"))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: InterruptedIOException) {
            debug("$tag: timed out")
            return AddonResult.Failed(AddonFailure.Timeout)
        } catch (e: IOException) {
            debug("$tag: ${e.javaClass.simpleName}")
            return AddonResult.Failed(AddonFailure.Network)
        } catch (e: IllegalArgumentException) {
            // Never e.message: OkHttp puts the offending header value (a token) in it.
            warn("$tag: the request could not be built (a token or header value a request can't carry)")
            return AddonResult.Failed(AddonFailure.Network)
        }
    }

    /** An Eclipse-family "still preparing": a 503 with a `Retry-After` of 30 s or less (phase 4 §2.3). */
    private fun AddonFailure.Refused.isPreparing(): Boolean =
        status == 503 && retryAfterSec != null && retryAfterSec <= PREPARING_MAX_RETRY_AFTER_S

    private fun warn(line: String) {
        Log.w(TAG, line)
        logHook?.invoke(line)
    }

    private fun debug(line: String) {
        Log.d(TAG, line)
        logHook?.invoke(line)
    }

    /**
     * SPEC.md 7: a 5xx other than 503 is `unavailable`, whatever the body says; otherwise the
     * body's code when it is the contract's shape and known, else by status. `retryAfter`, else
     * the header.
     */
    private fun refusal(reply: Reply, element: JsonElement?, eclipse: Boolean = false): AddonFailure.Refused {
        val info = element?.let { runCatching { AddonValidator.errorInfo(it) }.getOrNull() }
        val header = reply.retryAfterHeader?.trim()?.toIntOrNull()?.takeIf { it in 1..86_400 }
        // BitChord's own error body carries `retryAfter` at the top (phase 4 §2.3).
        val topLevel = if (eclipse) {
            ((element as? kotlinx.serialization.json.JsonObject)?.get("retryAfter") as? kotlinx.serialization.json.JsonPrimitive)
                ?.content?.toDoubleOrNull()?.toInt()?.takeIf { it in 1..86_400 }
        } else {
            null
        }
        return AddonFailure.Refused(
            code = if (reply.code in 500..599 && reply.code != 503) ErrorCode.UNAVAILABLE else ErrorCode.of(reply.code, info?.code),
            status = reply.code,
            retryAfterSec = info?.retryAfter ?: header ?: topLevel,
            quota = info?.quota,
            onlyBitChord = reply.code == 401 && reply.wwwAuthenticate?.trim()?.startsWith("BitChord", ignoreCase = true) == true,
            userTokenRefused = reply.code == 403 && reply.body?.contains(USER_TOKEN_REFUSED) == true,
        )
    }

    /** One HTTP exchange's outcome, the body already read (at most [Limits.BODY_BYTES]) and the response closed. */
    private class Reply(
        val code: Int,
        val location: String?,
        val retryAfterHeader: String?,
        val serverTimeAdopted: Boolean,
        val body: String?,
        val tooLarge: Boolean,
        /** The answer carries `X-Stash-Server-Time` (a first-party add-on's skew 401). */
        val serverTimeNamed: Boolean = false,
        /** A 401's `WWW-Authenticate` (BitChord's attestation names itself there). */
        val wwwAuthenticate: String? = null,
    )

    /** Runs [request] on [client] with a call timeout of [timeoutMs]; cancelling the coroutine cancels the call. At most [maxBytes] of body are read. */
    private suspend fun execute(
        client: OkHttpClient, request: Request, timeoutMs: Long, adoptServerTime: Boolean, maxBytes: Long,
    ): Reply = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
        call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val reply = try {
                    response.use { readReply(it, adoptServerTime, maxBytes) }
                } catch (e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                    return
                }
                if (cont.isActive) cont.resume(reply)
            }
        })
    }

    /** [adoptServerTime]: only a signed request's 401 may move the signing clock; no other add-on gets to. */
    private fun readReply(r: Response, adoptServerTime: Boolean, maxBytes: Long): Reply {
        val adopted = adoptServerTime && r.code == 401 && signer.adoptServerTime(r)
        val named = r.code == 401 && r.header(SERVER_TIME_HEADER) != null
        val www = if (r.code == 401) r.header("WWW-Authenticate") else null
        if (r.code in 300..399) return Reply(r.code, r.header("Location"), null, false, null, false)
        val source = r.body?.source() ?: return Reply(r.code, null, r.header("Retry-After"), adopted, null, false, named, www)
        if (source.request(maxBytes + 1)) return Reply(r.code, null, r.header("Retry-After"), adopted, null, true, named, www)
        val text = source.buffer.readUtf8()
        return Reply(r.code, null, r.header("Retry-After"), adopted, text, false, named, www)
    }

    // ---------------------------------------------------------------------------------------------- helpers

    private fun HttpUrl.sameOrigin(other: HttpUrl) = scheme == other.scheme && host == other.host && port == other.port

    /** The resolve query: the song as [descriptorParams] sends it, then `minTier` (SPEC.md 4.3 rule 7). */
    private fun resolveParams(q: ResolveQuery): List<Pair<String, String>> =
        descriptorParams(q.song) + listOfNotNull(q.minTier?.let { "minTier" to it.wire })

    private fun descriptorParams(d: Descriptor): List<Pair<String, String>> = buildList {
        add("title" to d.title)
        add("artist" to d.artist)
        d.album?.takeIf { it.isNotBlank() }?.let { add("album" to it) }
        d.durationMs?.takeIf { it > 0 }?.let { add("durationMs" to it.toString()) }
        d.isrc?.takeIf { it.isNotBlank() }?.let { add("isrc" to it) }
        d.explicit?.let { add("explicit" to it.toString()) }
    }

    companion object {
        private const val TAG = "HttpAddonClient"
        private const val MAX_REDIRECTS = 3

        /**
         * The most a `manifest.json` may weigh: SPEC.md A.1's cap for a phone add-on's manifest,
         * held to every manifest here. A real one is a few hundred bytes; the registry keeps each
         * one on disk and reads them all at every cold start.
         */
        const val MANIFEST_BYTES = 64L * 1024

        /** The first-party skew answer's header (SPEC.md 6, informative): the server's clock, epoch seconds. */
        const val SERVER_TIME_HEADER = "X-Stash-Server-Time"

        /**
         * The body code of a `403` from the first-party Tidal add-on that means the listener's own Tidal token (not the
         * install's pass, not the song) was refused by Tidal: expired, revoked, or not an account that can play. Kept
         * apart from `401` (which lets this install's pass go) and from `400` (a face that stops reading our calls).
         */
        const val USER_TOKEN_REFUSED = "user_token_refused"

        /** The header that carries the listener's own Tidal refresh token to `/account/refresh`, and to nothing else. */
        const val USER_REFRESH_HEADER = "X-Tidal-User-Refresh"

        /** What a first-party `/quota` is signed over (SPEC.md 6, informative). */
        const val QUOTA_PAYLOAD = "quota"

        /** How long an add-on that answered 401 is left alone (its token needs fixing). */
        const val UNAUTHORIZED_PAUSE_MS = 60 * 60_000L

        /** An Eclipse-family 503 with a `Retry-After` up to this is "still preparing" this song (phase 4 §2.3). */
        const val PREPARING_MAX_RETRY_AFTER_S = 30

        /** How long a foreground play waits for a song still being prepared, once: min(Retry-After, this). */
        const val PREPARING_WAIT_MS = 3_000L

        /**
         * The `quality` an Eclipse-family add-on is sent for [request] (the spec's `eclipseQuality`):
         * [qualityOption], the first option of its own `quality` select, when it declares one; else
         * `LOSSLESS` for a lossless range, `HIGH` for a high one, `LOW` below.
         */
        internal fun eclipseQuality(qualityOption: String?, request: StreamRequest): String = qualityOption ?: when {
            request.minTier.isLossless -> "LOSSLESS"
            request.tier >= Tier.HIGH -> "HIGH"
            else -> "LOW"
        }

        /** After this many wasted waits in a row, "still preparing" is read as plain `unavailable` (see `wastedWaits`). */
        const val PREPARING_WASTED_WAITS = 2

        /** How long after a wait the same song's next ask (the lossy pass of the same play) does not wait again. */
        const val PREPARING_SAME_PLAY_MS = 2 * 60_000L

        /**
         * Whether [info] answers [request] for an add-on of [dialect]: its tier within the asked
         * range and its delivery among the asked ones (SPEC.md 5.2).
         *
         * One exception (review-882 J5). An Eclipse-family answer that is not lossless and does not
         * say what it is ([AddonEclipse.tierIsDefault]: `{"url": …}`, or with only `format: "mp3"`)
         * reads as `low` for want of anything better. Asked for `high` (the 320 setting; the add-on
         * was sent `quality=HIGH`) it is taken: an unlabelled lossy file from a source the user
         * chose is no worse than the YouTube fallback, and refusing it made every add-on that
         * answers a bare URL one that is added and then never plays. Asked for `low` only (Data
         * saver) it is refused: nothing says it is small. One that states it is under 256 kbps
         * keeps its `low` both ways.
         */
        fun answers(dialect: AddonDialect, request: StreamRequest, info: StreamInfo): Boolean {
            if (info.manifest !in request.manifest) return false
            if (dialect == AddonDialect.ECLIPSE && AddonEclipse.tierIsDefault(info)) return Tier.HIGH in request.minTier..request.tier
            return info.tier in request.minTier..request.tier
        }

        /** The [AddonRateGate] key of add-on [addonId]: its own bucket and breaker. */
        fun rateKey(addonId: String): String = "addon_$addonId"

        /** The [AddonRateGate] key of add-on [addonId]'s allowance: `quota_exceeded` pauses only this. */
        fun meteredKey(addonId: String): String = "addon_${addonId}_metered"

        /** Add-on text (JSON keys, header names in error paths) as a log can carry it: short, no control characters. */
        internal fun loggable(s: String): String =
            s.take(120).map { if (it < ' ' || it in '\u007f'..'\u009f') ' ' else it }.joinToString("")

        /** The manifest's usual file name under an add-on's base (SPEC.md 3). */
        const val MANIFEST_FILE = "manifest.json"

        /**
         * The base of a manifest URL (SPEC.md 3): without its final file name, ending in `/`. The
         * file is `manifest.json`, or any other `*.json` (BitChord-style links, add-ons plan phase
         * 4 §2.2). Null when not a manifest URL.
         */
        fun baseOf(manifestUrl: String): String? {
            val u = manifestUrl.trim()
            val base = when {
                u.endsWith("/") -> u
                isJsonFile(u.substringAfterLast('/')) -> u.substringBeforeLast('/') + "/"
                else -> return null
            }
            return base.takeIf { it.toHttpUrlOrNull() != null }
        }

        /** The manifest's file name in [manifestUrl]: its last path part when that is a `*.json`, else [MANIFEST_FILE]. */
        fun manifestFileOf(manifestUrl: String): String =
            manifestUrl.trim().substringAfterLast('/').takeIf(::isJsonFile) ?: MANIFEST_FILE

        private fun isJsonFile(name: String): Boolean =
            name.length > ".json".length && name.endsWith(".json") && name.none { it == '?' || it == '#' }

        /** SPEC.md 4.1: drop `albumId` / `artistId` the manifest has no route for. */
        fun gateIds(manifest: Manifest, t: Track): Track {
            val album = manifest.offers(Resource.ALBUM)
            val artist = manifest.offers(Resource.ARTIST)
            return if ((album || t.albumId == null) && (artist || t.artistId == null)) t
            else t.copy(albumId = t.albumId.takeIf { album }, artistId = t.artistId.takeIf { artist })
        }

        /** SPEC.md 4.2: ignore artists and albums (and such a top) the manifest has no page for. */
        fun gateSearch(manifest: Manifest, r: SearchResponse): SearchResponse {
            val album = manifest.offers(Resource.ALBUM)
            val artist = manifest.offers(Resource.ARTIST)
            val top = when (val t = r.top) {
                is SearchTop.TrackTop -> SearchTop.TrackTop(gateIds(manifest, t.item))
                is SearchTop.ArtistTop -> t.takeIf { artist }
                is SearchTop.AlbumTop -> t.takeIf { album }
                null -> null
            }
            return SearchResponse(
                tracks = r.tracks.map { gateIds(manifest, it) },
                artists = r.artists?.takeIf { artist && it.isNotEmpty() },
                albums = r.albums?.takeIf { album && it.isNotEmpty() },
                top = top,
            )
        }
    }
}
