package com.stash.data.ytmusic

import android.util.Log
import com.stash.core.auth.TokenManager
import com.stash.core.auth.youtube.YouTubeCookieHelper
import com.stash.data.ytmusic.model.MusicVideoType
import kotlinx.coroutines.Dispatchers
import com.stash.data.ytmusic.potoken.PoTokenMinter
import com.stash.data.ytmusic.potoken.PoTokenPair
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

/**
 * InnerTube client variants that differ in the `context.client.*` fields
 * sent with each request. YouTube serves different response shapes per
 * client: the WEB family wraps audio URLs in `signatureCipher` (requiring
 * a JavaScript-solved transform before they can be played), while several
 * mobile/embedded clients often return direct, unciphered URLs in
 * `streamingData.adaptiveFormats[*].url`.
 *
 * We exploit that shape difference to skip the 14 s yt-dlp + QuickJS
 * cipher-solving fallback whenever possible. See [InnerTubeClient.playerForAudio]
 * for the ordered attempt logic.
 *
 * Variants and their ordering are best-effort: YouTube periodically tightens
 * extraction defenses on specific clients, so we try the most permissive
 * variants first and keep [WEB_REMIX] as a last resort.
 */
enum class InnerTubeVariant(
    val clientName: String,
    val clientVersion: String,
    val userAgent: String,
    val extraClientFields: Map<String, Any> = emptyMap(),
    /** Host this client must POST against. Defaults to the YT-Music host. */
    val apiBase: String = "https://music.youtube.com/youtubei/v1",
    /** Numeric InnerTube client id for the `X-YouTube-Client-Name` header. */
    val clientNameId: String = "",
    /** Whether unauthenticated requests should append the YT-Music API key. */
    val sendsApiKey: Boolean = false,
    /** Web-family clients take a per-video PO token in `serviceIntegrityDimensions`. */
    val acceptsPoToken: Boolean = false,
    /** Whether its audio includes Opus, YouTube's best free one. A client without it serves the one song and isn't remembered. */
    val servesOpus: Boolean = true,
) {
    /**
     * Oculus Quest 3 VR browser. Returns direct, unciphered audio URLs with no PO
     * token — this is the client yt-dlp pins as `player_client=android_vr`, and
     * every URL Stash currently streams through the YouTube fallback comes from
     * it (via a ~3.6 s Python process instead of this ~200 ms request).
     *
     * Must be queried on the `www.youtube.com` host, keyless, with the numeric
     * client-name header (`28`). It was dropped from [AUDIO_VARIANT_ORDER] once
     * as "no longer unciphered" while still pointing at the YT-Music host with a
     * blank client-name id — the identical misconfiguration that made IOS look
     * broken until it was moved to www/keyless/numeric.
     *
     * 2026-12-22: it answers most label music with "Sign in to confirm you're not a bot".
     */
    ANDROID_VR(
        clientName = "ANDROID_VR",
        clientVersion = "1.60.19",
        userAgent =
            "com.google.android.apps.youtube.vr.oculus/1.60.19 " +
                "(Linux; U; Android 12L; eureka-user Build/SQ3A.220705.001.B1) gzip",
        extraClientFields = mapOf(
            "deviceMake" to "Oculus",
            "deviceModel" to "Quest 3",
            "osName" to "Android",
            "osVersion" to "12L",
            "androidSdkVersion" to 32,
        ),
        apiBase = "https://www.youtube.com/youtubei/v1",
        clientNameId = "28",
        sendsApiKey = false,
    ),

    /**
     * iOS YouTube app. Returns direct, unciphered audio URLs in <1 s when hit
     * on the `www.youtube.com` host, keyless, with the numeric client-name
     * header (`5`) and a current app version. This was the fast lane; the
     * config below was proven on-device against a no-rebuild spike.
     *
     * 2026-12-22: without a PO token of its own, its URLs stop after about a megabyte.
     */
    IOS(
        clientName = "IOS",
        clientVersion = "21.02.3",
        userAgent =
            "com.google.ios.youtube/21.02.3 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        extraClientFields = mapOf(
            "deviceMake" to "Apple",
            "deviceModel" to "iPhone16,2",
            "osName" to "iPhone",
            "osVersion" to "18.3.2.22D82",
        ),
        apiBase = "https://www.youtube.com/youtubei/v1",
        clientNameId = "5",
        sendsApiKey = false,
    ),
    /**
     * Apple Vision Pro client. Anonymous, no PO token, direct URLs, Opus: the one
     * client that served on 2026-09-06 while every ANDROID_VR build and the
     * Music clients were blocked. As yt-dlp asks (its default without a JavaScript
     * runtime). "Made for kids" videos it doesn't have.
     *
     * The older version, 0.1, is refused with HTTP 400 for about one visitor id in
     * ten: every video, for as long as that id is kept (measured 2026-12-22). This
     * one served those too.
     */
    VISIONOS(
        clientName = "VISIONOS",
        clientVersion = "1.02",
        userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        extraClientFields = mapOf(
            "deviceMake" to "Apple",
            "deviceModel" to "RealityDevice17,1",
            "osName" to "visionOS",
            "osVersion" to "26.5.23O471",
        ),
        apiBase = "https://www.youtube.com/youtubei/v1",
        clientNameId = "101",
        sendsApiKey = false,
    ),
    /**
     * `com.google.ios.youtubeproducer`, as yt-dlp asks. Direct URLs of whole files
     * for every visitor id and video tried on 2026-12-22, "made for kids" ones too,
     * but AAC only. It took the place of an old iPad build of [IOS], which YouTube
     * refuses by now (HTTP 400, "Precondition check failed").
     */
    IOS_PRODUCER(
        clientName = "IOS_PRODUCER",
        clientVersion = "0.147.945",
        userAgent = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        extraClientFields = mapOf(
            "deviceMake" to "Apple",
            "deviceModel" to "iPhone16,2",
            "osName" to "iPhone",
            "osVersion" to "18.3.2.22D82",
        ),
        apiBase = "https://www.youtube.com/youtubei/v1",
        clientNameId = "92",
        sendsApiKey = false,
        servesOpus = false,
    ),

    /** Standard web YouTube Music client. URLs are typically ciphered. */
    WEB_REMIX(
        clientName = "WEB_REMIX",
        // Version is "1.<today's date as YYYYMMDD>.01.00" to match the
        // cadence YouTube Music ships; a current date signals a current
        // client build. Computed lazily via [currentVersion] so a long-
        // lived process picks up date rollover without reinitialisation.
        clientVersion = "",
        userAgent =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
        clientNameId = "67",
        sendsApiKey = true,
        acceptsPoToken = true,
    );

    /** Resolves the reported client version, computing it fresh for [WEB_REMIX]. */
    fun currentVersion(): String = if (this == WEB_REMIX) {
        "1.${java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)}.01.00"
    } else {
        clientVersion
    }
}

/**
 * Low-level HTTP client for the YouTube Music InnerTube API.
 *
 * InnerTube is the internal API that powers youtube.com and music.youtube.com.
 * All requests are JSON POSTs to `https://music.youtube.com/youtubei/v1/{action}`
 * containing a `context` object with client metadata and action-specific parameters.
 *
 * Authentication uses browser cookies with SAPISIDHASH authorization (the same
 * approach used by ytmusicapi and similar projects). When cookies are available,
 * the API returns personalized results (liked songs, playlists, mixes). When
 * unauthenticated, only public data is accessible.
 *
 * Searches never carry the login ([searchWithStatus]): YouTube keeps every search
 * made with it in the account's search history, so Stash's song matching filled
 * the search bar of the user's own YouTube app. Nothing a search is used for
 * (matching, canonical ids, artist and album lookups, the Search tab) reads the
 * user's library, and a signed-out search answers all of them.
 *
 * This client handles the raw HTTP layer; higher-level parsing is done by
 * [YTMusicApiClient].
 */
/**
 * A canonical song match: the resolved [videoId] plus, when present, the
 * song's square YT Music album-art thumbnail (high-res lh3). [title], [artist]
 * and [durationSeconds] are the search row's own (blank and 0 when it wasn't
 * found by a search), for a caller that checks it is the song it asked for.
 */
data class CanonicalMatch(
    val videoId: String,
    val thumbnailUrl: String?,
    val title: String = "",
    val artist: String = "",
    val durationSeconds: Double = 0.0,
)

/** What [InnerTubeClient.searchCanonicalLookup] learned. */
sealed interface CanonicalLookup {
    data class Found(val match: CanonicalMatch) : CanonicalLookup

    /** The search answered, and nothing on it is an ATV/OMV song. */
    data object NoMatch : CanonicalLookup

    /** The search did not answer (network, 4xx/5xx): nothing is known yet. */
    data object Failed : CanonicalLookup
}

/**
 * A stream the caller's judge accepted: the URL it found playable, the
 * player response it came from, and the client that served it.
 */
data class AudioStream(val url: String, val response: JsonObject, val variant: InnerTubeVariant)

@Singleton
class InnerTubeClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val tokenManager: TokenManager,
    private val cookieHelper: YouTubeCookieHelper,
    private val poTokenMinter: PoTokenMinter = PoTokenMinter.None,
    /** Told how each search went; read by whoever shouldn't ask while YouTube refuses them. */
    val searchGate: YouTubeSearchGate = YouTubeSearchGate(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json".toMediaType()

    /**
     * YouTube's anonymous visitor id (`responseContext.visitorData`), kept for the
     * life of the process once any InnerTube response hands one out. Stream PO
     * tokens are bound to it, so a player request must be made under the same id
     * as the token later stamped on its URL.
     */
    @Volatile internal var visitorData: String? = null

    /** Test seam: points [player], [warmPoTokens], [search] and [browse] at a local server instead of the real host. */
    internal var apiBaseOverride: String? = null

    /** The YouTube Music endpoint for [action] (`search`, `browse`), on [apiBaseOverride] in tests. */
    private fun musicApi(action: String): String = "${apiBaseOverride ?: BASE_URL}/$action"

    /** The variant that last served audio; asked first next time. */
    @Volatile private var lastAudioWinner: InnerTubeVariant? = null

    private val mintScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    companion object {
        /** ytmusicapi-derived filter selector that constrains search results to the
         *  "Songs" shelf only. With this set, the response reverts to the legacy
         *  `musicShelfRenderer` shape that downstream parsers expect. The matcher
         *  ([searchCanonicalLookup]) and the Search tab's Songs
         *  ([YTMusicApiClient.searchSongs]) both send it. */
        internal const val SONGS_FILTER_PARAMS = "EgWKAQIIAWoKEAoQAxAJEAQQBQ%3D%3D"

        /** The "Albums" filter selector, as the desktop app sends it (no padding, so nothing to
         *  encode). Checked against YouTube Music on 2026-12-10: one shelf titled "Albums", of list items. The Search tab's
         *  extra Albums ([YTMusicApiClient.searchAlbums]) send it. */
        internal const val ALBUMS_FILTER_PARAMS = "EgWKAQIYAWoSEAUQCRADEAQQEBAKEBUQDhAR"

        private const val TAG = "StashYT"
        /** A play waits this long for its PO tokens; a colder mint keeps going for the next play. */
        private const val MINT_BUDGET_MS = 6_000L
        private const val BASE_URL = "https://music.youtube.com/youtubei/v1"

        /** Publicly-known API key used by the YouTube Music web app. */
        private const val API_KEY = "AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX30"

        /**
         * Ordered attempt list for audio URL extraction, by what each served on
         * 2026-12-22 (signed out, no PO token, nine kinds of videos, ten visitor ids).
         *
         * VISIONOS first: whole files, Opus included, for most visitor ids.
         *
         * IOS_PRODUCER second: whole files for all of them, AAC only.
         *
         * ANDROID_VR and IOS last: the first asks most label music's listeners whether
         * they are a bot, the second's URLs stop after a megabyte. Each was the one that
         * served once, and YouTube changes this one client at a time.
         *
         * WEB_REMIX is deliberately absent: it wraps URLs in `signatureCipher`,
         * which forces the yt-dlp path anyway, so trying it only adds latency.
         *
         * `internal` so variant tests can assert the order without widening to
         * the public API.
         */
        internal val AUDIO_VARIANT_ORDER = listOf(
            InnerTubeVariant.VISIONOS,
            InnerTubeVariant.IOS_PRODUCER,
            InnerTubeVariant.ANDROID_VR,
            InnerTubeVariant.IOS,
        )
    }

    @Volatile private var sessionActive: Boolean = false
    @Volatile private var cachedCookie: String? = null
    @Volatile private var cachedSapiSid: String? = null
    @Volatile private var cachedAuthHeader: String? = null
    /** The YouTube profile a sync session acts as (#664), read once per session like the cookie. */
    @Volatile private var cachedIdentity: com.stash.core.auth.model.YouTubeIdentity? = null

    /**
     * Marks the start of a sync run. The first authenticated request inside the
     * session populates the cookie / SAPISID / auth-header cache; subsequent
     * requests reuse it. A 401 response anywhere in the session clears the
     * cache so the next call re-resolves (typically forcing re-auth).
     *
     * Safe to call from any thread. Non-sync callers (search, player, etc.)
     * are unaffected — they continue to resolve auth per call.
     */
    suspend fun beginSyncSession() {
        sessionActive = true
        cachedCookie = null
        cachedSapiSid = null
        cachedAuthHeader = null
        cachedIdentity = null
    }

    /** Ends the sync session and clears the auth cache. Idempotent. */
    fun endSyncSession() {
        sessionActive = false
        cachedCookie = null
        cachedSapiSid = null
        cachedAuthHeader = null
        cachedIdentity = null
    }

    /** Internal: invalidate cached auth on receipt of a 401. */
    private fun invalidateAuthCache() {
        cachedCookie = null
        cachedSapiSid = null
        cachedAuthHeader = null
        cachedIdentity = null
    }

    /**
     * Representation of an HTTP outcome that carries both the parsed
     * body (if any) and the HTTP status code. Status code is needed by callers
     * that retry on 5xx but not on 4xx (e.g. [YTMusicApiClient.paginateBrowse]).
     *
     * @property body       Parsed JSON body on 2xx, null otherwise.
     * @property statusCode HTTP status code, or [STATUS_NETWORK_ERROR] if the
     *                      call threw before completing.
     */
    data class RequestOutcome(val body: JsonObject?, val statusCode: Int) {
        companion object {
            const val STATUS_NETWORK_ERROR = -1
        }
    }

    /**
     * Calls the InnerTube `browse` action.
     *
     * Browse is the primary way to fetch pages in YouTube Music, including:
     * - `FEmusic_home` (home feed with mixes)
     * - `FEmusic_liked_videos` (liked songs)
     * - `VL{playlistId}` (playlist contents)
     *
     * @param browseId The InnerTube browse ID.
     * @return The parsed JSON response, or null on failure.
     */
    suspend fun browse(browseId: String, params: String? = null): JsonObject? = browseOutcome(browseId, params).body

    /**
     * [browse] with the HTTP status kept, for [YTMusicApiClient.isSignInExpired]: a refused sign-in
     * (401) is not the same as no answer.
     */
    internal suspend fun browseOutcome(browseId: String, params: String? = null): RequestOutcome = withContext(Dispatchers.IO) {
        val variant = InnerTubeVariant.WEB_REMIX
        val body = buildJsonObject {
            put("context", buildContext(variant))
            put("browseId", browseId)
            // params scopes a browse (e.g. an artist-discography "View all" grid
            // to albums-only vs singles-only). Omitted → unfiltered/default view.
            if (!params.isNullOrBlank()) put("params", params)
        }
        executeRequestWithStatus(musicApi("browse"), body, null, variant)
    }

    /**
     * Calls the InnerTube `next` action.
     *
     * `next` is the "watch next" endpoint — given a videoId it returns the
     * surfaces that flank the current playback (up-next queue, related,
     * lyrics tab, etc.). For lyrics discovery, the response carries a
     * `singleColumnMusicWatchNextResultsRenderer.tabbedRenderer.tabs[]`
     * array; the tab whose endpoint points at `MPLY...` is the lyrics page,
     * which can then be fetched via [browse].
     *
     * @param videoId The YouTube video ID.
     * @return The parsed JSON response, or null on failure.
     */
    suspend fun next(videoId: String): JsonObject? = withContext(Dispatchers.IO) {
        val variant = InnerTubeVariant.WEB_REMIX
        val body = buildJsonObject {
            put("context", buildContext(variant))
            put("videoId", videoId)
        }
        executeRequest("$BASE_URL/next", body, null, variant)
    }

    /**
     * The `next` action with a station's extra fields, which is what turns it into a radio.
     *
     * [playlistId] is what makes the answer a *station*: the web player sends
     * `RDAMVM<videoId>` for a song's own radio and an `RDEM…` id for an artist's, and the
     * response then carries a `playlistPanelRenderer` instead of a single up-next row.
     * [params] scopes a station (an artist's header offers one). [continuation] asks for
     * the next page of a station already running; the body then carries only the context
     * and the token, the same shape `browse` uses for its own continuations.
     *
     * A separate method rather than more defaults on [next]: that one is stubbed by
     * `getRelatedSongs`'s tests, and widening its parameter list would have made every one
     * of their matchers wrong for no behavioural gain.
     *
     * @return The parsed JSON response, or null on failure.
     */
    suspend fun nextQueue(
        videoId: String? = null,
        playlistId: String? = null,
        params: String? = null,
        continuation: String? = null,
    ): JsonObject? = withContext(Dispatchers.IO) {
        val variant = InnerTubeVariant.WEB_REMIX
        val body = buildJsonObject {
            put("context", buildContext(variant))
            videoId?.takeIf { it.isNotBlank() }?.let { put("videoId", it) }
            playlistId?.takeIf { it.isNotBlank() }?.let { put("playlistId", it) }
            params?.takeIf { it.isNotBlank() }?.let { put("params", it) }
            continuation?.takeIf { it.isNotBlank() }?.let { put("continuation", it) }
        }
        executeRequest("$BASE_URL/next", body, null, variant)
    }

    /**
     * Calls the InnerTube `browse` action with a continuation token.
     *
     * Continuation requests fetch the next page of a previously-browsed surface
     * (Liked Songs, a playlist, a long mix). The token comes from the previous
     * response's `continuations[0].nextContinuationData.continuation` field.
     * The body carries the same `context` object but no `browseId` — the URL
     * query string identifies the continuation chain.
     *
     * @param continuation The continuation token from the prior page.
     * @return The parsed JSON response, or null on failure.
     */
    suspend fun browseContinuation(continuation: String): JsonObject? = withContext(Dispatchers.IO) {
        val variant = InnerTubeVariant.WEB_REMIX
        val body = buildJsonObject {
            put("context", buildContext(variant))
        }
        executeRequestWithStatus(
            url = "$BASE_URL/browse?ctoken=$continuation&continuation=$continuation&type=next",
            body = body,
            cookie = null,
            variant = variant,
        ).body
    }

    /**
     * Like [browseContinuation] but returns the full HTTP outcome so callers
     * (specifically [YTMusicApiClient.paginateBrowse]) can distinguish 4xx
     * (no retry, likely auth) from 5xx/network (retry).
     */
    internal suspend fun browseWithStatus(continuation: String): RequestOutcome =
        withContext(Dispatchers.IO) {
            val cookie = tokenManager.getYouTubeCookie()
            val variant = InnerTubeVariant.WEB_REMIX
            val body = buildJsonObject { put("context", buildContext(variant)) }
            executeRequestWithStatus(
                url = "$BASE_URL/browse?ctoken=$continuation&continuation=$continuation&type=next",
                body = body,
                cookie = cookie,
                variant = variant,
            )
        }

    /**
     * Calls the InnerTube `search` action, signed out ([searchWithStatus]).
     *
     * @param query The search query string.
     * @return The parsed JSON response, or null on failure.
     */
    suspend fun search(query: String, params: String? = null): JsonObject? =
        searchWithStatus(query, params).body

    /**
     * Calls the InnerTube `search` action, preserving the HTTP outcome.
     *
     * Unlike [search], which discards the status code and collapses every
     * failure into `null`, this returns the [RequestOutcome] so a caller can
     * tell "the API answered but found nothing" apart from "the API did not
     * answer" (network failure, 4xx/5xx, rate limit) — the distinction the
     * artist-photo backfill needs to decide between a permanent "no photo"
     * sentinel and a transient retry, and the album screen's YouTube Music
     * fallback between "not available here" and "try again" (#481).
     *
     * Always signed out: no cookie, SAPISIDHASH, session index or Brand profile,
     * and the login is not even read. A search sent with the login lands in the
     * account's YouTube search history, and Stash searches for every song it
     * matches. Signed out, YouTube answers an unfiltered search in its flat layout
     * (one `itemSectionRenderer` per row, no album or length on the rows), which
     * every reader of an unfiltered search already handles; the songs- and
     * artists-filtered searches keep their titled `musicShelfRenderer` shelf
     * (checked live 2026-11-13).
     */
    suspend fun searchWithStatus(query: String, params: String? = null): RequestOutcome =
        withContext(Dispatchers.IO) {
            val variant = InnerTubeVariant.WEB_REMIX
            val body = buildJsonObject {
                put("context", buildContext(variant))
                put("query", query)
                if (params != null) put("params", params)
            }
            // TEST BUILD ONLY, never merged: a search that YouTube refuses, without asking YouTube. On with
            // `adb shell setprop log.tag.StashNoSearch VERBOSE`, off with INFO. (The second tag keeps it off in unit tests.)
            if (Log.isLoggable("StashNoSearch", Log.VERBOSE) && !Log.isLoggable("StashNoSearchOff", Log.VERBOSE)) {
                Log.i(TAG, "TEST: this search is refused after 8 s, YouTube isn't asked")
                Thread.sleep(8_000)
                searchGate.note(403)
                return@withContext RequestOutcome(body = null, statusCode = 403)
            }
            executeRequestWithStatus(
                musicApi("search"), body, cookie = null, variant = variant, sendLogin = false, onAnswer = searchGate::note,
            )
        }

    /**
     * Calls the InnerTube `player` action to get actual video metadata.
     *
     * Used to verify that a video ID returned by search actually corresponds
     * to the expected song. InnerTube search metadata and actual video content
     * can diverge — this endpoint returns the ground-truth title/author.
     *
     * @param videoId The YouTube video ID to look up.
     * @return The parsed JSON response containing `videoDetails`, or null on failure.
     */
    suspend fun player(
        videoId: String,
        variant: InnerTubeVariant = InnerTubeVariant.WEB_REMIX,
        poTokens: PoTokenPair? = null,
    ): JsonObject? = withContext(Dispatchers.IO) {
        val cookie = tokenManager.getYouTubeCookie()
        // Minting is the audio path's business (playerForAudio); metadata callers pass nothing and get nothing.
        val playerToken = if (variant.acceptsPoToken) poTokens?.playerToken else null
        val body = buildJsonObject {
            put("context", buildContext(variant))
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            playerToken?.let { put("serviceIntegrityDimensions", buildJsonObject { put("poToken", it) }) }
        }
        executeRequest("${apiBaseOverride ?: variant.apiBase}/player", body, cookie, variant)
    }

    /**
     * v0.9.13: Like a track in YouTube Music. Sets `likeStatus = LIKE`
     * on the videoId, which adds it to the user's Liked Music library
     * AND surfaces it as recommendation input. Auth via existing
     * SAPISID-hash flow (per-request header).
     *
     * Returns true on success. Logs and returns false on failure
     * (signed-out, network down, endpoint blocked) — caller treats
     * non-success as "skip this destination, surface snackbar."
     */
    suspend fun likeVideo(videoId: String): Boolean =
        sendLikeAction("$BASE_URL/like/like", videoId)

    /**
     * v0.9.52: symmetric un-like — sets likeStatus back to INDIFFERENT
     * and removes the track from Liked Music. Same payload/auth shape
     * as [likeVideo]; same boolean soft-failure contract.
     */
    suspend fun removeLike(videoId: String): Boolean =
        sendLikeAction("$BASE_URL/like/removelike", videoId)

    /**
     * [likeVideo] / [removeLike] with the answer kept: its HTTP status, or [RequestOutcome.STATUS_NETWORK_ERROR] when nothing
     * came back, so like mirroring can tell a dropped connection or an expired sign-in from a refusal. Success is a 2xx with
     * a body, as for the Boolean pair.
     */
    suspend fun setLiked(videoId: String, liked: Boolean): RequestOutcome =
        likeActionOutcome(if (liked) "$BASE_URL/like/like" else "$BASE_URL/like/removelike", videoId)

    /**
     * The signed-in profile's own like on [videoId]: "LIKE", "INDIFFERENT" or "DISLIKE", read from the `next` answer the
     * YouTube Music web client gets when a song opens (its like button). Null when it can't be told: signed out (a signed-out
     * answer always says INDIFFERENT, which would read as "not liked"), the request failed, or the answer has no like button.
     */
    suspend fun likeStatusOf(videoId: String): String? = withContext(Dispatchers.IO) {
        val variant = InnerTubeVariant.WEB_REMIX
        val (cookie, sapiSid, authHeader) = resolveAuth(null, variant)
        if (cookie == null || sapiSid == null || authHeader == null) return@withContext null
        val body = buildJsonObject {
            put("context", buildContext(variant))
            put("videoId", videoId)
        }
        executeRequestWithStatus("$BASE_URL/next", body, null, variant).body?.let(::likeStatusIn)
    }

    private suspend fun sendLikeAction(url: String, videoId: String): Boolean {
        val outcome = likeActionOutcome(url, videoId)
        return outcome.body != null && outcome.statusCode in 200..299
    }

    private suspend fun likeActionOutcome(url: String, videoId: String): RequestOutcome = runCatching {
        val variant = InnerTubeVariant.WEB_REMIX
        val payload = buildJsonObject {
            put("context", buildContext(variant))
            put("target", buildJsonObject { put("videoId", videoId) })
        }
        executeRequestWithStatus(
            url = url,
            body = payload,
            cookie = null,
            variant = variant,
        )
    }.getOrElse { e ->
        if (e is kotlinx.coroutines.CancellationException) throw e
        Log.w(TAG, "like action failed for $videoId at $url: ${e.message}")
        RequestOutcome(body = null, statusCode = RequestOutcome.STATUS_NETWORK_ERROR)
    }

    /** Whether a YouTube sign-in is stored: the cookie and its SAPISID, which every write to the account needs. */
    suspend fun isSignedIn(): Boolean {
        val (cookie, sapiSid, authHeader) = resolveAuth(null, InnerTubeVariant.WEB_REMIX)
        return cookie != null && sapiSid != null && authHeader != null
    }

    /**
     * Makes a playlist in the signed-in profile's library (issue #1111), as YouTube Music's own "New playlist" does
     * (`playlist/create`, the call ytmusicapi's create_playlist makes), holding [videoIds] in order. Its [privacyStatus] is
     * PRIVATE, UNLISTED or PUBLIC. Never sent signed out, where it could only fail.
     */
    suspend fun createPlaylist(
        title: String,
        description: String,
        videoIds: List<String>,
        privacyStatus: String = "PRIVATE",
    ): PlaylistEdit = runCatching {
        if (!isSignedIn()) return@runCatching PlaylistEdit.Failed
        val variant = InnerTubeVariant.WEB_REMIX
        val body = buildJsonObject {
            put("context", buildContext(variant))
            put("title", title)
            put("description", description)
            put("privacyStatus", privacyStatus)
            // An empty playlist is asked for without the list, as ytmusicapi does.
            if (videoIds.isNotEmpty()) put("videoIds", JsonArray(videoIds.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        }
        val outcome = executeRequestWithStatus(musicApi("playlist/create"), body, null, variant)
        val id = outcome.body?.get("playlistId")?.jsonPrimitive?.contentOrNullSafe()?.takeIf { it.isNotBlank() }
        editOf(id, outcome.statusCode)
    }.getOrElse { e ->
        if (e is kotlinx.coroutines.CancellationException) throw e
        Log.w(TAG, "playlist/create failed: ${e.javaClass.simpleName}")
        PlaylistEdit.Failed
    }

    /**
     * Adds [videoIds] to the end of playlist [playlistId] (`browse/edit_playlist`, ACTION_ADD_VIDEO), a song already in it
     * skipped. Done when YouTube answers STATUS_SUCCEEDED.
     */
    suspend fun addToPlaylist(playlistId: String, videoIds: List<String>): PlaylistEdit = runCatching {
        if (videoIds.isEmpty()) return@runCatching PlaylistEdit.Done(playlistId)
        if (!isSignedIn()) return@runCatching PlaylistEdit.Failed
        val variant = InnerTubeVariant.WEB_REMIX
        val body = buildJsonObject {
            put("context", buildContext(variant))
            put("playlistId", playlistId.removePrefix("VL"))
            put(
                "actions",
                JsonArray(
                    videoIds.map { id ->
                        buildJsonObject {
                            put("action", "ACTION_ADD_VIDEO")
                            put("addedVideoId", id)
                            put("dedupeOption", "DEDUPE_OPTION_SKIP")
                        }
                    },
                ),
            )
        }
        val outcome = executeRequestWithStatus(musicApi("browse/edit_playlist"), body, null, variant)
        val added = outcome.body?.get("status")?.jsonPrimitive?.contentOrNullSafe() == "STATUS_SUCCEEDED"
        editOf(playlistId.takeIf { added }, outcome.statusCode)
    }.getOrElse { e ->
        if (e is kotlinx.coroutines.CancellationException) throw e
        Log.w(TAG, "browse/edit_playlist failed: ${e.javaClass.simpleName}")
        PlaylistEdit.Failed
    }

    /** What came of a change to a playlist: done on [playlistId], or null and the HTTP status it failed with. */
    private fun editOf(playlistId: String?, statusCode: Int): PlaylistEdit = when {
        playlistId != null -> PlaylistEdit.Done(playlistId)
        statusCode == 400 -> PlaylistEdit.Refused
        else -> PlaylistEdit.Failed
    }

    /** A JSON string's text; null for a JSON null or a non-string. */
    private fun kotlinx.serialization.json.JsonPrimitive.contentOrNullSafe(): String? = if (isString) content else null

    /** Test-only seam mirroring [executeRequestWithStatusForTest] — lets a test
     * point the like action at a MockWebServer URL. */
    internal suspend fun sendLikeActionForTest(url: String, videoId: String): Boolean =
        sendLikeAction(url, videoId)

    /**
     * Audio-focused player lookup. Tries each variant in [AUDIO_VARIANT_ORDER]
     * — currently IOS only — until one returns `streamingData.adaptiveFormats`
     * with at least one entry carrying a direct `url` (i.e. unciphered).
     * Returns that response, or the last-tried response if none were
     * unciphered so downstream code still has *something* to parse.
     *
     * Rationale: YouTube serves different response shapes per client. The IOS
     * client (queried against www.youtube.com) frequently returns direct,
     * unciphered URLs that play natively, cutting extraction to ~200 ms. On a
     * miss the last response is returned, which downstream maps to the yt-dlp
     * fallback (~14 s with QuickJS) for the `signatureCipher` case.
     *
     * Walks the audio clients, remembered winner first, and hands every response
     * with a direct URL to [accept], which answers with the URL it judged playable
     * or null. The first accepted stream wins and its client is remembered.
     */
    suspend fun playerForAudio(
        videoId: String,
        accept: suspend (response: JsonObject, streamPot: String?) -> String?,
    ): AudioStream? {
        val poTokens = mintPoTokens(videoId)
        // The client that last served goes first: YouTube blocks clients one policy
        // change at a time, and a working day should cost one request, not a hunt.
        val order = listOfNotNull(lastAudioWinner) + AUDIO_VARIANT_ORDER.filterNot { it == lastAudioWinner }
        for (variant in order) {
            val response = runCatching { player(videoId, variant, poTokens) }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Log.w(TAG, "playerForAudio variant=$variant threw: ${it.message}")
                }
                .getOrNull()
                ?: continue
            if (!hasDirectAudioUrl(response)) {
                Log.d(TAG, "playerForAudio variant=$variant gave no direct URL for $videoId")
                continue
            }
            // The judge (select + stamp + tail probe) decides. A direct URL that is
            // gated (2026-09-06: IOS served URLs that 403'd even with a web PO token)
            // moves the walk on to the next client instead of ending it here.
            val url = accept(response, poTokens?.sessionToken)
            if (url == null) {
                Log.d(TAG, "playerForAudio variant=$variant URL refused for $videoId; next client")
                continue
            }
            Log.d(TAG, "playerForAudio videoId=$videoId won with variant=$variant pot=${poTokens != null}")
            // One song only an AAC client has must not turn the next ones into AAC.
            if (variant.servesOpus) lastAudioWinner = variant
            return AudioStream(url, response, variant)
        }
        return null
    }

    /**
     * This video's PO tokens under the current visitor id, or null without one.
     * Bounded so a cold BotGuard boot never stalls a play: past the budget the
     * mint keeps running (the next play finds a warm engine) and this play goes
     * without a token, exactly as before tokens existed.
     */
    private suspend fun mintPoTokens(videoId: String): PoTokenPair? {
        val session = visitorData ?: return null
        val minting = mintScope.async { runCatching { poTokenMinter.mint(videoId, session) }.getOrNull() }
        return withTimeoutOrNull(MINT_BUDGET_MS) { minting.await() }
    }

    /**
     * Boots the PO-token minter for the current visitor id, fetching one from
     * `/visitor_id` first when no response has handed one out yet. App start.
     */
    suspend fun warmPoTokens() {
        if (visitorData == null) {
            val variant = InnerTubeVariant.WEB_REMIX
            val body = buildJsonObject { put("context", buildContext(variant)) }
            executeRequest("${apiBaseOverride ?: variant.apiBase}/visitor_id", body, null, variant)
        }
        visitorData?.let { poTokenMinter.preWarm(it) }
    }

    /** Frees the minter's WebView while the app is in the background. */
    suspend fun releasePoTokens() = poTokenMinter.release()

    /**
     * Returns true when [response] contains at least one
     * `streamingData.adaptiveFormats[*]` entry with a direct `url` field
     * (as opposed to a `signatureCipher`-wrapped entry that needs JS solving).
     */
    private fun hasDirectAudioUrl(response: JsonObject): Boolean {
        val formats: JsonArray = response["streamingData"]?.jsonObject
            ?.get("adaptiveFormats")?.jsonArray ?: return false
        return formats.any { format ->
            val obj = format as? JsonObject ?: return@any false
            val mime = obj["mimeType"]?.jsonPrimitive?.content ?: return@any false
            mime.startsWith("audio/") && obj["url"] != null
        }
    }

    /**
     * Fetches the `playbackTracking.videostatsPlaybackUrl.baseUrl` for a
     * video id by posting to `/youtubei/v1/player`.
     *
     * This is the URL that registers a view in the user's YouTube Watch
     * History. Hitting it on behalf of a known-played track is what
     * `YouTubeHistoryScrobbler` uses to retroactively write history entries.
     *
     * Mirrors the [player] POST exactly — same context / auth / headers —
     * and delegates field extraction to [PlaybackTrackingParser].
     *
     * @param videoId The YouTube video ID.
     * @return The playback-tracking base URL, or null on HTTP failure, if
     *   the `playbackTracking` block is absent from the response, or if its
     *   URL may not receive the user's YouTube credentials
     *   ([YouTubeCredentialUrl]).
     */
    suspend fun getPlaybackTracking(videoId: String): String? =
        withContext(Dispatchers.IO) {
            val cookie = tokenManager.getYouTubeCookie()
            val variant = InnerTubeVariant.WEB_REMIX
            // YT's anti-bot challenge for /player rejects requests missing
            // playbackContext.contentPlaybackContext.signatureTimestamp with
            // a RELOAD_PAGE error. signatureTimestamp is the day number
            // (days since epoch) and tells YouTube which JS player build the
            // client is on; sending today's value passes the freshness check.
            val signatureTimestamp = (System.currentTimeMillis() / 86_400_000L).toInt() - 1
            val body = buildJsonObject {
                put("context", buildContext(variant))
                put("videoId", videoId)
                putJsonObject("playbackContext") {
                    putJsonObject("contentPlaybackContext") {
                        put("signatureTimestamp", signatureTimestamp)
                    }
                }
            }
            val response = executeRequest("$BASE_URL/player", body, cookie, variant)
                ?: return@withContext null
            val parser = PlaybackTrackingParser()
            parser.extract(response)
                .also { url ->
                    if (url != null) return@also
                    val unchecked = parser.extractUnchecked(response)
                    if (unchecked != null) {
                        // The ping would carry the user's cookies; only the host is logged.
                        Log.w(TAG, "getPlaybackTracking: refusing a tracking URL on " +
                            "${YouTubeCredentialUrl.describeForLog(unchecked)} for $videoId")
                    } else {
                        val playStatus = response["playabilityStatus"]?.jsonObject
                            ?.get("status")?.jsonPrimitive?.content
                        Log.w(TAG, "getPlaybackTracking: no playbackTracking block for " +
                            "$videoId (playabilityStatus=$playStatus)")
                    }
                }
        }

    /**
     * Finds the canonical YouTube Music video id for a track, preferring
     * ATV (Topic-channel audio) over OMV (official music video), and
     * skipping UGC and other non-music types.
     *
     * Uses the standard InnerTube `search` endpoint and walks the Songs
     * shelf results. For each candidate the `watchEndpointMusicConfig
     * .musicVideoType` field is read directly from the InnerTube JSON so
     * that the filter can run without a separate round-trip.
     *
     * Scoring is intentionally simple: the first ATV result wins, then the
     * first OMV result (or that result's explicit/clean twin, by the track's
     * parental advisory: [searchCanonicalLookup]). The kill-switch in
     * `YouTubeHistoryScrobbler` and the
     * strict ATV/OMV filter here are the real safeguards; replicating the
     * full [com.stash.data.download.matching.MatchScorer] heuristics would
     * be over-engineering for a caller that already has a confirmed
     * artist + title from the user's own watch history.
     *
     * @param artist   The track artist.
     * @param title    The track title.
     * @param explicit The track's parental advisory, which picks between the
     *   explicit and clean copies of the song ([searchCanonicalLookup]).
     * @return The video id of the best ATV or OMV match, or null if none found.
     */
    suspend fun searchCanonical(artist: String, title: String, explicit: Boolean? = null): String? =
        (searchCanonicalLookup(artist, title, explicit) as? CanonicalLookup.Found)?.match?.videoId

    /**
     * Like [searchCanonical] but also returns the matched song's square YT
     * Music album-art thumbnail (lh3, upgraded to high-res) from the same
     * search response — no extra request. Radio tracks resolved this way
     * (song radio, Last.fm neighbours) otherwise fall back to the low-res
     * `mqdefault` video frame; this gives them a crisp, no-bars cover.
     */
    suspend fun searchCanonicalMatch(artist: String, title: String): CanonicalMatch? =
        (searchCanonicalLookup(artist, title) as? CanonicalLookup.Found)?.match

    /**
     * [searchCanonicalMatch] that keeps "the search did not answer" (offline,
     * 429, 5xx: [CanonicalLookup.Failed]) apart from "it answered without an
     * ATV/OMV result" ([CanonicalLookup.NoMatch]). The YouTube history
     * scrobbler drops a play on NoMatch, so reading a failure as one silently
     * lost every play made offline or during a rate-limit storm.
     *
     * [explicit] is the source track's parental advisory. YouTube Music lists a
     * song's explicit and clean copies as twins (same title, artist, album name
     * and length; only the videoId differs) in no fixed order, so the first ATV
     * result could be the clean edit. Within the tier picked
     * (ATV, else OMV) a badged twin of its first result is now taken unless
     * [explicit] is `false`, and an unbadged twin when it is ([preferExplicitTwin]).
     * With no twin the first result stands, exactly as before.
     */
    suspend fun searchCanonicalLookup(
        artist: String,
        title: String,
        explicit: Boolean? = null,
    ): CanonicalLookup =
        withContext(Dispatchers.IO) {
            val query = "$artist $title"
            val response = searchWithStatus(query, params = SONGS_FILTER_PARAMS).body
                ?: return@withContext CanonicalLookup.Failed
            canonicalFromSongsSearch(response, query, explicit)
        }

    /**
     * [searchCanonicalLookup]'s pick from a songs-filtered search [response]
     * ([query] is only logged). Split out so the pick can be tested against a
     * captured response without an HTTP round-trip.
     */
    internal fun canonicalFromSongsSearch(
        response: JsonObject,
        query: String,
        explicit: Boolean?,
    ): CanonicalLookup {
        // Walk the Songs shelf(ves) inside the search response. Each row is a
        // musicResponsiveListItemRenderer; videoId and musicVideoType are read
        // inline, title/artist/length through the search row parser.
        val shelves: JsonArray = response["contents"]
            ?.jsonObject?.get("tabbedSearchResultsRenderer")
            ?.jsonObject?.get("tabs")
            ?.jsonArray?.firstOrNull()
            ?.jsonObject?.get("tabRenderer")
            ?.jsonObject?.get("content")
            ?.jsonObject?.get("sectionListRenderer")
            ?.jsonObject?.get("contents")
            ?.jsonArray ?: return CanonicalLookup.NoMatch

        // Collect (videoId, musicVideoType, thumbnail, twin key) from Songs shelves only.
        data class Candidate(
            val videoId: String,
            val type: MusicVideoType?,
            val thumbnailUrl: String?,
            val twinKey: ExplicitTwinKey,
        )
        val candidates = mutableListOf<Candidate>()

        for (shelf in shelves) {
            val shelfObj = shelf.jsonObject
            val renderer = shelfObj["musicShelfRenderer"]?.jsonObject ?: continue
            // Only process the Songs shelf (skip Artists, Albums, etc.)
            val shelfTitle = renderer["title"]?.jsonObject
                ?.get("runs")?.jsonArray
                ?.firstOrNull()?.jsonObject
                ?.get("text")?.jsonPrimitive?.content
            if (shelfTitle != null && shelfTitle != "Songs") continue

            val items = renderer["contents"]?.jsonArray ?: continue
            for (item in items) {
                val row = item.jsonObject["musicResponsiveListItemRenderer"]?.jsonObject
                    ?: continue

                val videoId = row["playlistItemData"]?.jsonObject
                    ?.get("videoId")?.jsonPrimitive?.content
                    ?: row["overlay"]?.jsonObject
                        ?.get("musicItemThumbnailOverlayRenderer")?.jsonObject
                        ?.get("content")?.jsonObject
                        ?.get("musicPlayButtonRenderer")?.jsonObject
                        ?.get("playNavigationEndpoint")?.jsonObject
                        ?.get("watchEndpoint")?.jsonObject
                        ?.get("videoId")?.jsonPrimitive?.content
                    ?: continue

                val rawType = row["overlay"]?.jsonObject
                    ?.get("musicItemThumbnailOverlayRenderer")?.jsonObject
                    ?.get("content")?.jsonObject
                    ?.get("musicPlayButtonRenderer")?.jsonObject
                    ?.get("playNavigationEndpoint")?.jsonObject
                    ?.get("watchEndpoint")?.jsonObject
                    ?.get("watchEndpointMusicSupportedConfigs")?.jsonObject
                    ?.get("watchEndpointMusicConfig")?.jsonObject
                    ?.get("musicVideoType")?.jsonPrimitive?.content

                // Square album-art thumbnail (lh3) — largest of the set,
                // upgraded to high-res. Absent for some rows; that's fine.
                val thumbnailUrl = row["thumbnail"]?.jsonObject
                    ?.get("musicThumbnailRenderer")?.jsonObject
                    ?.get("thumbnail")?.jsonObject
                    ?.get("thumbnails")?.jsonArray
                    ?.lastOrNull()?.jsonObject
                    ?.get("url")?.jsonPrimitive?.content
                    ?.let { com.stash.core.common.ArtUrlUpgrader.upgrade(it) }

                // Title, artist and length read the way search reads them, plus
                // the explicit badge: what tells a song's explicit and clean
                // twins apart. A row with no title is nobody's twin.
                val summary = parseTrackSummaryFromListItem(row)
                val twinKey = ExplicitTwinKey(
                    title = summary?.title ?: videoId,
                    artist = summary?.artist.orEmpty(),
                    durationSeconds = summary?.durationSeconds ?: 0.0,
                    explicitBadge = hasExplicitBadge(row),
                )

                candidates.add(Candidate(videoId, MusicVideoType.fromInnerTube(rawType), thumbnailUrl, twinKey))
            }
        }

        Log.d(TAG, "searchCanonical('$query'): ${candidates.size} candidates, " +
            "atv=${candidates.count { it.type == MusicVideoType.ATV }}, " +
            "omv=${candidates.count { it.type == MusicVideoType.OMV }}, " +
            "ugc=${candidates.count { it.type == MusicVideoType.UGC }}")

        // Prefer ATV first, then OMV; skip UGC and everything else. Within the
        // tier, the first result unless an explicit/clean twin of it suits the
        // source track's advisory better.
        val tier = candidates.filter { it.type == MusicVideoType.ATV }
            .ifEmpty { candidates.filter { it.type == MusicVideoType.OMV } }
        val best = preferExplicitTwin(tier, explicit) { it.twinKey }

        if (best == null) {
            Log.w(TAG, "searchCanonical('$query'): no ATV/OMV candidate found")
        } else {
            Log.d(TAG, "searchCanonical('$query'): resolved → ${best.videoId} (${best.type}, " +
                "badged=${best.twinKey.explicitBadge}, wanted explicit=$explicit)")
        }
        return best?.let {
            val song = it.twinKey
            CanonicalLookup.Found(CanonicalMatch(it.videoId, it.thumbnailUrl, song.title, song.artist, song.durationSeconds))
        } ?: CanonicalLookup.NoMatch
    }

    /**
     * Builds the InnerTube client context object required by every request.
     * The [variant]'s `client` fields are spread into the context so
     * YouTube recognises the impersonated client.
     */
    /** The first visitor id any response hands out is the one this process keeps. */
    private fun rememberVisitorData(response: JsonObject) {
        if (visitorData != null) return
        val id = response["responseContext"]?.jsonObject?.get("visitorData")?.jsonPrimitive?.content
        if (!id.isNullOrBlank()) {
            visitorData = id
            Log.d(TAG, "visitor id learned (${id.length} chars)")
        }
    }

    private fun buildContext(variant: InnerTubeVariant): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", variant.clientName)
            put("clientVersion", variant.currentVersion())
            visitorData?.let { put("visitorData", it) }
            put("hl", "en")
            put("gl", "US")
            variant.extraClientFields.forEach { (k, v) ->
                when (v) {
                    is String -> put(k, v)
                    is Int -> put(k, v)
                    is Long -> put(k, v)
                    is Boolean -> put(k, v)
                    else -> put(k, v.toString())
                }
            }
        }
        putJsonObject("user") {}
    }

    /**
     * Executes a POST against the InnerTube API. Returns both the parsed body
     * (if 2xx) and the HTTP status code so callers can distinguish retryable
     * (5xx, network) from non-retryable (4xx) failures.
     *
     * When a sync session is active ([beginSyncSession] was called), auth
     * resolution is cached across calls: cookie + SAPISID + Authorization
     * header are fetched once and reused. A 401 response clears the cache so
     * the next call re-resolves. Non-session callers resolve auth per request.
     *
     * [sendLogin] false sends the request signed out whatever is stored: the
     * login is not read, and the request goes out as a signed-out web client
     * (public API key, visitor id, no cookie). For public lookups that must
     * stay out of the account's history ([searchWithStatus]).
     */
    internal suspend fun executeRequestWithStatus(
        url: String,
        body: JsonObject,
        cookie: String?,
        variant: InnerTubeVariant,
        /** False sends the request as the Google account itself, not a picked Brand profile (accounts_list). */
        asProfile: Boolean = true,
        /** False sends no login at all (see the function doc). */
        sendLogin: Boolean = true,
        /**
         * Told the HTTP status as it comes, before anything is returned: a caller that stopped waiting (the player gives a
         * search 3 seconds, a refusal takes longer) gets no result, but what YouTube said still counts.
         */
        onAnswer: (statusCode: Int) -> Unit = {},
    ): RequestOutcome = withContext(Dispatchers.IO) {
        val (effectiveCookie, sapiSid, authHeader) =
            if (sendLogin) resolveAuth(cookie, variant) else Triple(null, null, null)
        val authed = variant == InnerTubeVariant.WEB_REMIX && sapiSid != null && effectiveCookie != null && authHeader != null
        // A Brand Account profile (#664): its id on the request (header AND context, as the web
        // client does) and its owner's session index. Never on /player: a brand id there earns a
        // 401 (playback doesn't depend on the profile anyway).
        val identity = if (authed && asProfile) resolveIdentity() else com.stash.core.auth.model.YouTubeIdentity()
        val pageId = identity.pageId?.takeIf { !url.contains("/player") }
        val requestBody = if (pageId != null) withOnBehalfOf(body, pageId) else body

        val separator = if (url.contains('?')) '&' else '?'
        val fullUrl = when {
            sapiSid != null -> "${url}${separator}prettyPrint=false"
            variant.sendsApiKey -> "${url}${separator}key=$API_KEY&prettyPrint=false"
            else -> "${url}${separator}prettyPrint=false" // keyless (IOS etc.)
        }

        // What was sent: the iOS/VR clients never carry the login, even when one is stored.
        Log.d(TAG, "executeRequest: POST $fullUrl (authenticated=$authed, variant=$variant)")

        val requestBuilder = Request.Builder()
            .url(fullUrl)
            .post(requestBody.toString().toRequestBody(jsonMediaType))
            .header("Content-Type", "application/json")
            .header("User-Agent", variant.userAgent)
            .header("X-YouTube-Client-Name", variant.clientNameId.ifBlank { variant.clientName })
            .header("X-YouTube-Client-Version", variant.currentVersion())

        visitorData?.let { requestBuilder.header("X-Goog-Visitor-Id", it) }

        // Cookies + SAPISIDHASH auth only make sense against the WEB family;
        // sending them to IOS / ANDROID_VR clients either no-ops or in some
        // cases earns the request a server-side reject. Skip for non-WEB.
        if (authed) {
            requestBuilder
                .header("Cookie", effectiveCookie!!)
                .header("Authorization", authHeader!!)
                .header("Origin", "https://music.youtube.com")
                .header("Referer", "https://music.youtube.com/")
                .header("X-Goog-AuthUser", identity.authUser.toString())
            pageId?.let { requestBuilder.header("X-Goog-PageId", it) }
        }

        try {
            okHttpClient.newCall(requestBuilder.build()).execute().use { resp ->
                onAnswer(resp.code)
                // A 401 to a signed-out request says nothing about the stored login.
                if (resp.code == 401 && sendLogin) invalidateAuthCache()
                if (!resp.isSuccessful) {
                    val errorBodyLen = resp.body?.string()?.length ?: 0
                    Log.e(TAG, "executeRequest: HTTP ${resp.code}, errorBodyLen=$errorBodyLen")
                    return@use RequestOutcome(body = null, statusCode = resp.code)
                }
                val responseBody = resp.body?.string()
                    ?: return@use RequestOutcome(body = null, statusCode = resp.code)
                Log.d(TAG, "executeRequest: success, response length=${responseBody.length}")
                val parsed = json.parseToJsonElement(responseBody).jsonObject
                rememberVisitorData(parsed)
                RequestOutcome(parsed, resp.code)
            }
        } catch (e: Exception) {
            Log.w(TAG, "executeRequest: threw ${e.javaClass.simpleName}: ${e.message}")
            RequestOutcome(body = null, statusCode = RequestOutcome.STATUS_NETWORK_ERROR)
        }
    }

    /**
     * Resolves auth credentials for a request, using the session cache when a
     * sync session is active and falling back to per-call resolution otherwise.
     *
     * @param explicitCookie A cookie provided directly by the caller (rare); if
     *   null the token manager is queried.
     * @param variant        The InnerTube client variant (auth is only used for
     *   [InnerTubeVariant.WEB_REMIX]).
     * @return Triple of (cookie, sapiSid, authHeader); any element may be null
     *   if auth is unavailable or not needed for the given variant.
     */
    private suspend fun resolveAuth(
        explicitCookie: String?,
        variant: InnerTubeVariant,
    ): Triple<String?, String?, String?> {
        if (!sessionActive) {
            val c = explicitCookie ?: tokenManager.getYouTubeCookie()
            val s = c?.let { cookieHelper.extractSapiSid(it) }
            val a = s?.let { cookieHelper.generateAuthHeader(it) }
            return Triple(c, s, a)
        }
        // Session active: serve from cache, populate on first miss.
        val cachedC = cachedCookie
        val cachedS = cachedSapiSid
        val cachedA = cachedAuthHeader
        if (cachedC != null && cachedS != null && cachedA != null) {
            return Triple(cachedC, cachedS, cachedA)
        }
        val c = explicitCookie ?: tokenManager.getYouTubeCookie()
        val s = c?.let { cookieHelper.extractSapiSid(it) }
        val a = s?.let { cookieHelper.generateAuthHeader(it) }
        cachedCookie = c
        cachedSapiSid = s
        cachedAuthHeader = a
        return Triple(c, s, a)
    }

    /** The picked YouTube profile; cached for a sync session, read per call otherwise. */
    private suspend fun resolveIdentity(): com.stash.core.auth.model.YouTubeIdentity {
        if (sessionActive) cachedIdentity?.let { return it }
        // Nullable on purpose: a mocked TokenManager hands back null despite the type.
        val stored: com.stash.core.auth.model.YouTubeIdentity? = runCatching { tokenManager.getYouTubeIdentity() }.getOrNull()
        val identity = stored ?: com.stash.core.auth.model.YouTubeIdentity()
        if (sessionActive) cachedIdentity = identity
        return identity
    }

    /**
     * The profiles of the signed-in Google account (the account's own and its Brand Accounts), as
     * `account/accounts_list` returns them, asked as the account itself. Null when not signed in or
     * on failure; parse with YouTubeProfiles.
     */
    suspend fun accountsList(): JsonObject? {
        val body = buildJsonObject { put("context", buildContext(InnerTubeVariant.WEB_REMIX)) }
        return executeRequestWithStatus(
            "${InnerTubeVariant.WEB_REMIX.apiBase}/account/accounts_list",
            body,
            cookie = null,
            variant = InnerTubeVariant.WEB_REMIX,
            asProfile = false,
        ).body
    }

    /** Backwards-compatible wrapper for callers that don't need the status code. */
    private suspend fun executeRequest(
        url: String,
        body: JsonObject,
        cookie: String?,
        variant: InnerTubeVariant,
    ): JsonObject? = executeRequestWithStatus(url, body, cookie, variant).body

    /** Test-only convenience that builds a minimal request and returns the outcome. */
    internal suspend fun executeRequestWithStatusForTest(url: String): RequestOutcome =
        executeRequestWithStatus(
            url = url,
            body = buildJsonObject { put("test", "true") },
            cookie = null,
            variant = InnerTubeVariant.WEB_REMIX,
        )

    /**
     * Test-only entry point that lets the test redirect [BASE_URL] to a
     * MockWebServer. Identical to [browseContinuation] except the host is
     * supplied externally.
     */
    internal suspend fun browseContinuationForTest(continuation: String, baseUrl: String): JsonObject? =
        withContext(Dispatchers.IO) {
            val variant = InnerTubeVariant.WEB_REMIX
            val body = buildJsonObject { put("context", buildContext(variant)) }
            executeRequestWithStatus(
                url = "$baseUrl/youtubei/v1/browse?ctoken=$continuation&continuation=$continuation&type=next",
                body = body,
                cookie = null,
                variant = variant,
            ).body
        }
}

/** What came of making or changing a playlist ([InnerTubeClient.createPlaylist], [InnerTubeClient.addToPlaylist]). */
sealed interface PlaylistEdit {
    data class Done(val playlistId: String) : PlaylistEdit

    /**
     * HTTP 400: YouTube won't take what was sent, and sending the same again won't help. One deleted or private video among
     * many is enough ("Precondition check failed").
     */
    data object Refused : PlaylistEdit

    /** Anything else (offline, signed out, too many requests, trouble at YouTube): it says nothing about what was sent. */
    data object Failed : PlaylistEdit
}

/** [body] with `context.user.onBehalfOfUser` = [pageId]: the request acts as that Brand Account profile. */
internal fun withOnBehalfOf(body: JsonObject, pageId: String): JsonObject {
    val context = body["context"] as? JsonObject ?: return body
    val user = (context["user"] as? JsonObject).orEmpty() + ("onBehalfOfUser" to kotlinx.serialization.json.JsonPrimitive(pageId))
    return JsonObject(body + ("context" to JsonObject(context + ("user" to JsonObject(user)))))
}

/**
 * Whether YouTube took the request behind [response] as signed in: the `logged_in` mark it puts in its answers
 * (`responseContext.serviceTrackingParams[].params[]`, "1" or "0"). Null when the answer carries no mark.
 *
 * A sign-in that no longer works isn't refused. It gets an ordinary 200 with what a visitor would see, and this
 * mark is what tells (checked live 2026-12-25).
 */
internal fun signedInMark(response: JsonObject): Boolean? {
    val services = (response["responseContext"] as? JsonObject)?.get("serviceTrackingParams") as? JsonArray ?: return null
    val mark = services.firstNotNullOfOrNull { service ->
        ((service as? JsonObject)?.get("params") as? JsonArray)?.firstNotNullOfOrNull { param ->
            (param as? JsonObject)?.takeIf { it["key"]?.asString() == "logged_in" }?.get("value")?.asString()
        }
    }
    return when (mark) {
        "1" -> true
        "0" -> false
        else -> null
    }
}

/**
 * The like button's state in a `next` answer: `playerOverlays.playerOverlayRenderer.actions[].likeButtonRenderer.likeStatus`
 * ("LIKE", "INDIFFERENT" or "DISLIKE"), or null when the answer has no like button.
 */
internal fun likeStatusIn(root: JsonObject): String? {
    val actions = (root["playerOverlays"] as? JsonObject)
        ?.let { it["playerOverlayRenderer"] as? JsonObject }
        ?.let { it["actions"] as? JsonArray }
        ?: return null
    return actions.firstNotNullOfOrNull { action ->
        val button = (action as? JsonObject)?.get("likeButtonRenderer") as? JsonObject
        (button?.get("likeStatus") as? kotlinx.serialization.json.JsonPrimitive)?.content
    }
}
