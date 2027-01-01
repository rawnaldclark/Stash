package com.stash.data.spotify

import android.util.Log
import com.stash.core.auth.spotify.SpotifyAccounts
import com.stash.core.auth.model.UserInfo
import com.stash.core.auth.spotify.SpotifyAuthConfig
import com.stash.core.auth.spotify.SpotifyAuthManager
import com.stash.data.spotify.model.SpotifyAlbum
import com.stash.data.spotify.model.SpotifyArtist
import com.stash.data.spotify.model.SpotifyImage
import com.stash.data.spotify.model.SpotifyOwner
import com.stash.data.spotify.model.SpotifyPlaylistItem
import com.stash.data.spotify.model.SpotifyTrackItem
import com.stash.data.spotify.model.SpotifyTrackObject
import com.stash.data.spotify.model.SpotifyTracksRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import com.stash.core.model.SyncResult
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thrown when the Spotify API returns an error that exhausts all retry attempts.
 *
 * @property httpCode The HTTP status code from the last failed attempt.
 * @property url      The request URL that failed.
 */
class SpotifyApiException(
    val httpCode: Int,
    val url: String,
    message: String,
) : Exception(message)

/**
 * High-level client for Spotify data access using a TWO-PRONGED approach:
 *
 * **Prong 1 -- Client Credentials (public data):**
 * Uses Spotify's official client_credentials OAuth2 flow with well-known credentials
 * to access the standard Web API (api.spotify.com/v1). This works reliably for
 * public playlists and track metadata without 429 blocks.
 *
 * **Prong 2 -- sp_dc token (user-specific data):**
 * Uses the sp_dc cookie-derived access token with the GraphQL Partner API
 * (api-partner.spotify.com) for user-specific data like the user's library
 * (playlist enumeration), Daily Mixes, and Liked Songs.
 *
 * The key insight: once we know a playlist's ID (from the user's library via sp_dc),
 * we fetch its actual track data via client_credentials -- which never gets 429'd.
 *
 * If sp_dc-based operations fail (e.g., GraphQL schema changes, client token issues),
 * the client gracefully returns empty results for user-specific data while all
 * playlist track fetching continues to work via client_credentials.
 */
@Singleton
class SpotifyApiClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val spotifyAccounts: SpotifyAccounts,
    private val spotifyAuthManager: SpotifyAuthManager,
) : SpotifyLibrary {
    private val json = Json { ignoreUnknownKeys = true }

    private fun nowEpochSeconds(): Long = System.currentTimeMillis() / 1000

    companion object {
        private const val TAG = "StashSync"
        private const val HTTP_TOO_MANY_REQUESTS = 429

        /**
         * The order the sync lists saved albums in: newest save first, an order that holds while the
         * listener plays (one of the response's `availableSortOrders`, captured 2026-11-02).
         */
        const val SAVED_ALBUMS_ORDER = SpotifyLibrary.SAVED_ALBUMS_ORDER

        /** Songs per `getAlbum` page: the web player's own size. */
        private const val ALBUM_TRACK_PAGE = 50

        /** Safety cap on one album's pages (50 × 20 = 1,000 songs); a longer one reads as partial. */
        private const val ALBUM_TRACK_PAGE_CAP = 20

        /** Base URL for the Spotify Web API v1 (used with client_credentials tokens). */
        private const val WEB_API_BASE = "https://api.spotify.com/v1"

        /**
         * How long the Web API playlist-tracks breaker stays open after a 429.
         * Matches Spotify's observed `Retry-After: 86400` (24h) for
         * client_credentials tokens on these endpoints.
         */
        private const val WEB_API_RATE_LIMIT_COOLDOWN_SEC = 24L * 60 * 60

        /** Regex pattern for identifying Spotify-generated Daily Mix playlists. */
        private val DAILY_MIX_REGEX = Regex("""Daily Mix \d+""")

        /**
         * Names of Spotify-generated personalized playlists that appear in the
         * home feed. These are all owned by "spotify" and rotate on various
         * schedules. See [isSpotifyMix] for the full keep-decision (this set is
         * one branch of it).
         */
        private val SPOTIFY_MIX_NAMES = setOf(
            "discover weekly",
            "release radar",
            "on repeat",
            "repeat rewind",
            "time capsule",
            "daylist",
        )

        /**
         * Whether a home-feed playlist is a Spotify-personalized mix worth
         * syncing. Keeps "Daily Mix N", the known named mixes, and — the
         * locale-proof catch-all — anything owned by "spotify" (Your Top Songs,
         * Blend, Made-For-You mood mixes, "This Is <artist>": names vary by
         * locale but all are spotify-owned).
         *
         * The caller now SKIPS home items with no owner data entirely (fail-closed)
         * rather than defaulting [ownerId] to "spotify" — that default used to sweep
         * user-owned playlists from non-mix home sections into this catch-all.
         *
         * ponytail: owner rule first; add a deny-set only if device shows
         * editorial leakage (e.g. "Today's Top Hits" surfacing in the home feed).
         */
        /**
         * Spotify's EDITORIAL playlist id prefix. Editorial playlists are curated
         * for everyone; personalized ones are generated for this listener.
         *
         * Verified against a real account (2026-08-01): every `37i9dQZF1D…` id was
         * editorial — "Disco Fever", "70s Rock Anthems", "Ambient Essentials",
         * "This Is <artist>" — while personalized surfaces carry other prefixes
         * (`37i9dQZF1E…` for Daily Mix / artist Radio / mood Mix, `37i9dQZEVX…`
         * for Discover Weekly and Release Radar).
         *
         * Matching on the id rather than the name is deliberate: names are
         * localized and unbounded, ids are not.
         */
        private const val EDITORIAL_ID_PREFIX = "37i9dQZF1D"

        /** Spotify's own playlist-id namespace; anything else is a user's copy. */
        /**
         * Spotify's own playlist-id namespace. Every algorithmic/editorial
         * playlist Spotify generates lives here; a playlist a user made never
         * does. Public so the sync diff can reuse THIS distinction instead of
         * keeping a second copy of the prefix.
         */
        const val SPOTIFY_OWNED_ID_PREFIX = "37i9dQ"

        /**
         * Search terms that surface the mixes the home feed may leave out. "Your Top
         * Songs" alone returns the yearly set; the all-time list only appeared for
         * its own phrasing. Discover Weekly, Release Radar and the Daily Mixes went
         * missing from a real account's home feed (2026-10-29: 30 "X Mix" / "X
         * Radio" cards, none of these), so they're searched for by name too.
         */
        private val YEARLY_SEARCH_TERMS = listOf(
            "Your Top Songs",
            "Your All-Time Top Songs",
            "Discover Weekly",
            "Release Radar",
            "Daily Mix",
        )

        /** A searched playlist name that is one of this listener's mixes, not a lookalike. */
        internal fun isSearchedMixName(name: String): Boolean =
            name.startsWith("Your", ignoreCase = true) ||
                DAILY_MIX_REGEX.matches(name) ||
                name.lowercase(java.util.Locale.ROOT) in SPOTIFY_MIX_NAMES

        /**
         * The id of the one artist in a `searchDesktop` answer whose name is exactly [name] (case and
         * surrounding spaces aside). Both answer shapes: `data.search.artists.items[]` and
         * `data.searchV2.artists.items[]`, each item the artist itself, under `data`, or under
         * `item.data`. Null when two different artists share the name (review on #738): the spelling
         * can't tell namesakes apart, and the wrong one's photos are worse than none.
         */
        internal fun findArtistId(root: JsonObject, name: String): String? {
            val data = root["data"] as? JsonObject ?: return null
            val wanted = name.trim().lowercase(java.util.Locale.ROOT)
            val ids = linkedSetOf<String>()
            for (container in listOf("search", "searchV2")) {
                val items = ((data[container] as? JsonObject)?.get("artists") as? JsonObject)
                    ?.get("items") as? JsonArray ?: continue
                for (el in items) {
                    val o = el as? JsonObject ?: continue
                    val artist = (o["data"] as? JsonObject)
                        ?: ((o["item"] as? JsonObject)?.get("data") as? JsonObject)
                        ?: o
                    val uri = (artist["uri"] as? JsonPrimitive)?.contentOrNull ?: continue
                    if (!uri.startsWith("spotify:artist:")) continue
                    val artistName = ((artist["profile"] as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull
                        ?: continue
                    if (artistName.trim().lowercase(java.util.Locale.ROOT) == wanted) {
                        ids += uri.removePrefix("spotify:artist:")
                    }
                }
            }
            return ids.singleOrNull()
        }

        /**
         * The gallery (largest source of each photo), the wide header and the monthly listeners
         * from a `queryArtistOverview` answer, all under `data.artistUnion`: the photos in
         * `visuals` (the header under `headerImage.data.sources`, or `headerImage.sources`), the
         * listeners in `stats.monthlyListeners`. A 0 is no number: the page shows nothing rather
         * than "0 monthly listeners". Null when none of the three is there. The top tracks' titles
         * (`discography.topTracks.items[].track.name`) come along, to check the listeners belong to
         * the artist the page is about.
         */
        internal fun parseArtistVisuals(root: JsonObject): SpotifyArtistVisuals? {
            val artist = ((root["data"] as? JsonObject)?.get("artistUnion")) as? JsonObject ?: return null
            val visuals = artist["visuals"] as? JsonObject
            val gallery = ((visuals?.get("gallery") as? JsonObject)?.get("items") as? JsonArray)
                ?.mapNotNull { largestSource((it as? JsonObject)?.get("sources")) }
                ?.distinct()
                .orEmpty()
            val header = visuals?.get("headerImage") as? JsonObject
            val headerUrl = largestSource((header?.get("data") as? JsonObject)?.get("sources"))
                ?: largestSource(header?.get("sources"))
            val monthlyListeners = ((artist["stats"] as? JsonObject)?.get("monthlyListeners") as? JsonPrimitive)
                ?.longOrNull
                ?.takeIf { it > 0 }
            if (gallery.isEmpty() && headerUrl == null && monthlyListeners == null) return null
            val topTrackTitles = ((((artist["discography"] as? JsonObject)?.get("topTracks") as? JsonObject)
                ?.get("items")) as? JsonArray)
                ?.mapNotNull { item ->
                    val o = item as? JsonObject ?: return@mapNotNull null
                    val track = (o["track"] as? JsonObject) ?: o
                    (track["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                }
                .orEmpty()
            return SpotifyArtistVisuals(
                gallery = gallery,
                headerUrl = headerUrl,
                monthlyListeners = monthlyListeners,
                topTrackTitles = topTrackTitles,
            )
        }

        /** The widest https image of a `sources` array (a missing width counts as 0). */
        private fun largestSource(sources: kotlinx.serialization.json.JsonElement?): String? =
            (sources as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.mapNotNull { src ->
                    val url = (src["url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("https://") }
                        ?: return@mapNotNull null
                    url to ((src["width"] as? JsonPrimitive)?.intOrNull ?: 0)
                }
                ?.maxByOrNull { it.second }
                ?.first

        internal fun isSpotifyMix(name: String, ownerId: String, playlistId: String = ""): Boolean {
            if (DAILY_MIX_REGEX.matches(name)) return true
            if (name.lowercase(java.util.Locale.ROOT) in SPOTIFY_MIX_NAMES) return true
            // Editorial leakage guard. The owner rule below can't tell these apart:
            // editorial playlists are spotify-owned too, so the catch-all swept in
            // 66 of them on a real account (130 "mixes", over half not personalized).
            // The Sync tab calls these MIXES, which promises "made for you" — a
            // playlist curated for everyone doesn't qualify. A user who wants one
            // saves it on Spotify, and it arrives as their own playlist instead.
            if (playlistId.startsWith(EDITORIAL_ID_PREFIX)) return false
            return ownerId == "spotify"
        }
    }

    // ── Client Credentials Token Cache ──────────────────────────────────

    /**
     * Cached client_credentials access token for the public Web API.
     * Valid for ~1 hour; refreshed automatically when expired.
     */
    @Volatile
    private var clientCredentialsToken: String? = null

    /** Epoch seconds when the cached client_credentials token expires. */
    @Volatile
    private var clientCredentialsExpiry: Long = 0

    /**
     * Circuit-breaker for the public Web API playlist-tracks endpoint.
     *
     * `getPlaylistTracks` tries client_credentials + Web API first, then falls
     * back to sp_dc GraphQL. For editorial (`37i9…`) playlists the Web API
     * hard-429s with `Retry-After: 86400` (24h). Without this breaker every
     * playlist page in a sync pays a guaranteed-to-429 round-trip before the
     * GraphQL fallback — one affected sync logged 64 such wasted calls, a
     * meaningful slice of the >10-min runtime WorkManager then kills.
     *
     * Once a 429 is seen we skip the Web API prong until this epoch-seconds
     * deadline, going straight to GraphQL. Auto-recovers after the window so
     * a genuine transient 429 doesn't disable the prong forever.
     */
    @Volatile
    private var webApiRateLimitedUntil: Long = 0

    private val rateLimitedAnswerCount = java.util.concurrent.atomic.AtomicInteger()

    /**
     * How many of Spotify's answers to the signed-in account's own requests (the web player's
     * queries: library, Liked Songs, albums, playlists, home feed) have been HTTP 429 since the app
     * started, whichever account was acting. Only ever grows: a caller compares two readings, as
     * the sync does around the main account's pass, since every such read swallows its 429 into a
     * failed page. The public Web API prong's 429s are not counted: they land on the shared
     * client-credentials token ([webApiRateLimitedUntil]), not on the account.
     */
    override val rateLimitedAnswers: Int get() = rateLimitedAnswerCount.get()

    /**
     * Serializes refreshes of [clientCredentialsToken]. Concurrent callers
     * (e.g. parallel [searchTracks] calls) would otherwise each fire a token
     * request when the cache expires; the mutex + in-lock double-check makes
     * exactly one refresh win and everyone else reuse its result.
     */
    private val tokenMutex = Mutex()

    /**
     * Returns a valid client_credentials token, refreshing if expired.
     * The token is cached for 1 hour minus a 60-second safety margin.
     *
     * @return A valid Bearer token for api.spotify.com/v1, or null on failure.
     */
    private suspend fun getClientCredentialsToken(): String? {
        val now = System.currentTimeMillis() / 1000
        val cached = clientCredentialsToken
        if (cached != null && now < clientCredentialsExpiry - 60) {
            return cached
        }

        // Serialize the refresh so concurrent callers don't each acquire a
        // fresh token. Double-check inside the lock: a caller that blocked
        // here while another refreshed reuses the now-valid cached token.
        return tokenMutex.withLock {
            val recheckNow = System.currentTimeMillis() / 1000
            val recached = clientCredentialsToken
            if (recached != null && recheckNow < clientCredentialsExpiry - 60) {
                return@withLock recached
            }

            Log.d(TAG, "getClientCredentialsToken: cache expired or empty, acquiring new token")
            val token = spotifyAuthManager.getClientCredentialsToken()
            if (token != null) {
                clientCredentialsToken = token
                clientCredentialsExpiry = recheckNow + 3600 // 1 hour
                Log.d(TAG, "getClientCredentialsToken: cached new token, expires at ${clientCredentialsExpiry}")
            } else {
                Log.e(TAG, "getClientCredentialsToken: failed to acquire token")
            }
            token
        }
    }

    // ── GraphQL Client Token Cache (for sp_dc operations) ───────────────

    /**
     * Cached client token for the GraphQL Partner API (sp_dc prong).
     * Lazily acquired on first GraphQL call and reused until it fails.
     */
    @Volatile
    private var cachedClientToken: String? = null

    // ── Public API ──────────────────────────────────────────────────────

    /**
     * Returns the current user's Spotify profile.
     *
     * Resolves the user ID from stored token metadata (username extracted
     * from the JWT during authentication).
     *
     * @return A [UserInfo] with the user's ID, or null if resolution fails.
     */
    suspend fun getCurrentUserProfile(): UserInfo? = withContext(Dispatchers.IO) {
        val username = spotifyAccounts.getSpotifyUsername()
        if (username != null) {
            Log.d(TAG, "getCurrentUserProfile: userId resolved (${username.length} chars)")
            return@withContext UserInfo(
                id = username,
                displayName = username,
                imageUrl = null,
            )
        }
        Log.e(TAG, "getCurrentUserProfile: could not resolve user ID")
        null
    }

    /**
     * Fetches one page of the user's library via the GraphQL `libraryV3`
     * operation — playlists AND folder URIs (see [SpotifyLibraryPage]).
     *
     * Uses sp_dc-derived access token + client token (Prong 2).
     * The previous Web API endpoint (/v1/users/{id}/playlists) was removed
     * by Spotify in February 2026.
     *
     * @param folderUri When non-null, lists the CONTENTS of that folder
     *   instead of the library root — the same persisted query the web
     *   client uses when a sidebar folder is opened. Required because
     *   libraryV3 is hierarchical: folder-filed playlists never appear at
     *   the root (issues #48/#26/#80/#136).
     */
    override suspend fun getUserPlaylists(
        limit: Int,
        offset: Int,
        folderUri: String?,
    ): SpotifyLibraryPage = withContext(Dispatchers.IO) {
        Log.d(
            TAG,
            "getUserPlaylists: limit=$limit, offset=$offset, " +
                "folderUri=${folderUri ?: "<root>"} (via GraphQL libraryV3)",
        )

        try {
            val variables = buildJsonObject {
                putJsonArray("filters") { add("Playlists") }
                put("order", JsonNull)
                put("textFilter", "")
                putJsonArray("features") { add("LIKED_SONGS"); add("YOUR_EPISODES") }
                put("limit", limit)
                put("offset", offset)
                if (folderUri != null) put("folderUri", folderUri)
            }.toString()

            val responseJson = executeGraphQL(
                operationName = "libraryV3",
                variables = variables,
                seedHash = SpotifyAuthConfig.HASH_LIBRARY_V3,
            )

            if (responseJson != null) {
                val page = parseLibraryPage(responseJson)
                Log.d(
                    TAG,
                    "getUserPlaylists: parsed ${page.playlists.size} playlists, " +
                        "${page.folderUris.size} folders from libraryV3",
                )
                page
            } else {
                Log.w(TAG, "getUserPlaylists: GraphQL returned null")
                SpotifyLibraryPage.EMPTY
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "getUserPlaylists: GraphQL libraryV3 failed", e)
            SpotifyLibraryPage.EMPTY
        }
    }

    /**
     * One page of the listener's saved albums: the same libraryV3 query as [getUserPlaylists], with
     * the "Albums" filter (singles and EPs included: Spotify files them there too). Read-only.
     * [SpotifySavedAlbumsPage.EMPTY] (by identity) when the request or the response failed.
     *
     * [order] is one of the sort orders the response offers (`availableSortOrders`): the sync asks for
     * [SAVED_ALBUMS_ORDER], newest save first, which a walk can page through while the listener plays
     * (the default, "Recents", moves an album up whenever it is played). Should Spotify ever refuse
     * that order, the page is asked for again in its default order; [SpotifySavedAlbumsPage.sortOrder]
     * says which order it came in.
     */
    override suspend fun getSavedAlbumsPage(
        limit: Int,
        offset: Int,
        order: String?,
    ): SpotifySavedAlbumsPage = withContext(Dispatchers.IO) {
        try {
            val response = savedAlbumsResponse(limit, offset, order)
            val asked = response?.let(::parseSavedAlbumsPage) ?: SpotifySavedAlbumsPage.EMPTY
            // Any answer that isn't a page (a typed error, an HTTP 400, a 200 holding only errors):
            // asked again without an order, so a variable Spotify stopped taking can't stop the sync.
            val page = if (order != null && asked === SpotifySavedAlbumsPage.EMPTY) {
                val why = response?.let(::libraryErrorTypename) ?: if (response == null) "no answer" else "no page"
                Log.w(TAG, "getSavedAlbumsPage: no page in order '$order' ($why), asking in the default order")
                savedAlbumsResponse(limit, offset, null)?.let(::parseSavedAlbumsPage) ?: SpotifySavedAlbumsPage.EMPTY
            } else {
                asked
            }
            page.also {
                // The order Spotify used, as it says (selectedSortOrder): a device sync's logcat shows it.
                Log.i(TAG, "getSavedAlbumsPage: offset=$offset asked=$order order=${it.sortOrder} -> ${it.albums.size} albums of ${it.rawItemCount} rows, total=${it.totalCount}")
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "getSavedAlbumsPage: libraryV3 failed", e)
            SpotifySavedAlbumsPage.EMPTY
        }
    }

    private suspend fun savedAlbumsResponse(limit: Int, offset: Int, order: String?): JsonObject? {
        val variables = buildJsonObject {
            putJsonArray("filters") { add("Albums") }
            if (order == null) put("order", JsonNull) else put("order", order)
            put("textFilter", "")
            putJsonArray("features") { add("LIKED_SONGS"); add("YOUR_EPISODES") }
            put("limit", limit)
            put("offset", offset)
        }.toString()
        return executeGraphQL(
            operationName = "libraryV3",
            variables = variables,
            seedHash = SpotifyAuthConfig.HASH_LIBRARY_V3,
        )
    }

    /**
     * Every song of album [albumId] in the album's order, through the web player's album query
     * (`getAlbum`, 50 a page). Read-only. Null when no page could be read; a walk that stopped short
     * of Spotify's own count comes back with [SpotifyAlbumTracklist.complete] false.
     */
    override suspend fun getAlbumTracks(albumId: String): SpotifyAlbumTracklist? = withContext(Dispatchers.IO) {
        val tracks = mutableListOf<SpotifyAlbumTrack>()
        var offset = 0
        var total: Int? = null
        var complete = true
        var stoppedShort = false
        var pagesRead = 0
        try {
            for (pageIndex in 0 until ALBUM_TRACK_PAGE_CAP) {
                val variables = buildJsonObject {
                    put("uri", "spotify:album:$albumId")
                    put("locale", "")
                    put("offset", offset)
                    put("limit", ALBUM_TRACK_PAGE)
                }.toString()
                val page = executeGraphQL(
                    operationName = "getAlbum",
                    variables = variables,
                    seedHash = SpotifyAuthConfig.HASH_GET_ALBUM,
                )?.let(::parseAlbumTracksPage)
                if (page == null) {
                    if (pageIndex == 0) return@withContext null
                    stoppedShort = true
                    break
                }
                pagesRead++
                if (!page.isComplete) complete = false
                if (total == null) total = page.totalCount
                tracks += page.tracks
                offset += page.rawItemCount
                if (page.rawItemCount == 0 || offset >= (total ?: 0)) break
            }
            val walkedAll = !stoppedShort && total != null && offset >= total
            if (!walkedAll) complete = false
            val capHit = !walkedAll && !stoppedShort && pagesRead >= ALBUM_TRACK_PAGE_CAP
            SpotifyAlbumTracklist(
                tracks = tracks, totalCount = total, complete = complete, walkedAll = walkedAll,
                pageFailed = stoppedShort, pageCapHit = capHit,
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "getAlbumTracks: getAlbum failed", e)
            if (tracks.isEmpty()) null else SpotifyAlbumTracklist(tracks, total, complete = false, walkedAll = false, pageFailed = true)
        }
    }

    /**
     * Fetches all tracks in a specific playlist via the PUBLIC Web API.
     *
     * This is the core of Prong 1: uses a client_credentials token to call
     * api.spotify.com/v1/playlists/{id}/tracks. This works reliably for any
     * public or collaborative playlist without 429 blocks.
     *
     * Falls back to the sp_dc GraphQL approach if client_credentials fails.
     *
     * @param playlistId The Spotify playlist ID (without the "spotify:playlist:" prefix).
     * @return The playlist's tracks. [SpotifyPlaylistTracks.partial] is set when
     *   the GraphQL walk ended early (a later page failed, or Spotify's own count
     *   says items are missing) — the caller must then not mirror the playlist
     *   down to what was fetched. No tracks is a success only when Spotify's own
     *   count confirms the playlist holds no songs; an unconfirmed empty read is
     *   an Error.
     * @throws SpotifyApiException if all approaches fail.
     */
    override suspend fun getPlaylistTracks(playlistId: String): SyncResult<SpotifyPlaylistTracks> {
        Log.d(TAG, "getPlaylistTracks: playlistId=$playlistId")

        try {
            // Prong 1: Try client credentials + Web API first — UNLESS the
            // breaker is open (a recent 429 with a 24h Retry-After). Skipping
            // the guaranteed-429 round-trip is the bulk of the sync speedup.
            if (nowEpochSeconds() >= webApiRateLimitedUntil) {
                val webApiTracks = tryGetPlaylistTracksViaWebApi(playlistId)
                if (webApiTracks != null) {
                    Log.d(TAG, "getPlaylistTracks: got ${webApiTracks.size} tracks via Web API")
                    // All-or-nothing: any failed Web API page returns null above
                    // and the whole playlist is re-fetched via GraphQL. This prong
                    // asks for no track count, so its result is never
                    // countVerified: the sync just reads such a playlist again.
                    return SyncResult.Success(SpotifyPlaylistTracks(webApiTracks))
                }
            } else {
                Log.d(TAG, "getPlaylistTracks: Web API breaker open, straight to GraphQL")
            }

            // Prong 2: Fall back to sp_dc GraphQL
            Log.d(TAG, "getPlaylistTracks: trying GraphQL")
            val graphqlTracks = tryGetPlaylistTracksViaGraphQL(playlistId)
            if (graphqlTracks != null) {
                Log.d(
                    TAG,
                    "getPlaylistTracks: got ${graphqlTracks.tracks.size} tracks via GraphQL" +
                        if (graphqlTracks.partial) " (PARTIAL: ${graphqlTracks.partialReason})" else "",
                )
                return SyncResult.Success(graphqlTracks)
            }

            return SyncResult.Error("getPlaylistTracks: both Web API and GraphQL failed for $playlistId")
        } catch (e: SpotifyApiException) {
            throw e  // Preserve for doWork() 429 retry handling
        } catch (e: CancellationException) {
            throw e  // A stopped sync is not a fetch error
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return SyncResult.Error("getPlaylistTracks failed: ${e.message}", cause = e)
        }
    }

    /**
     * Fetches the user's Liked Songs from the library.
     *
     * Liked Songs are private and require the sp_dc token (Prong 2).
     *
     * @param limit  Maximum number of tracks to return (default 50).
     * @param offset Zero-based index of the first track to return.
     * @return [SyncResult.Success] with the page whenever Spotify returned any
     *   items — even if every one was filtered out, so a page of liked local
     *   files can't end the walk early (paginate on
     *   [SpotifyLikedSongsPage.rawItemCount]). [SyncResult.Empty] only when
     *   Spotify returned no items at all; [SyncResult.Error] when the request
     *   failed or the response had no recognisable items list.
     */
    override suspend fun getLikedSongs(
        limit: Int,
        offset: Int,
    ): SyncResult<SpotifyLikedSongsPage> = withContext(Dispatchers.IO) {
        Log.d(TAG, "getLikedSongs: limit=$limit, offset=$offset (via sp_dc GraphQL)")

        try {
            val variables = buildJsonObject {
                put("offset", offset)
                put("limit", limit)
            }.toString()

            val responseJson = executeGraphQL(
                operationName = "fetchLibraryTracks",
                variables = variables,
                seedHash = SpotifyAuthConfig.HASH_FETCH_LIBRARY_TRACKS,
            )

            if (responseJson != null) {
                val page = parseLibraryTracksPage(responseJson)
                when {
                    page == null ->
                        SyncResult.Error("getLikedSongs: unrecognised response at offset=$offset")
                    page.rawItemCount == 0 ->
                        SyncResult.Empty("GraphQL returned no liked songs at offset=$offset")
                    else -> {
                        Log.d(
                            TAG,
                            "getLikedSongs: got ${page.tracks.size}/${page.rawItemCount} liked songs " +
                                "(total=${page.totalCount})",
                        )
                        SyncResult.Success(page)
                    }
                }
            } else {
                SyncResult.Error("getLikedSongs: GraphQL returned null (sp_dc may be expired)")
            }
        } catch (e: CancellationException) {
            throw e  // A stopped sync is not a fetch error
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "getLikedSongs: failed", e)
            SyncResult.Error("getLikedSongs failed: ${e.message}", e)
        }
    }

    /**
     * Finds the user's Spotify-generated personalized playlists from the home feed.
     *
     * This includes Daily Mixes, Discover Weekly, Release Radar, On Repeat,
     * Repeat Rewind, Time Capsule, Daylist, and any other algorithmic mixes
     * matching [DAILY_MIX_REGEX] or listed in [SPOTIFY_MIX_NAMES].
     *
     * These playlists don't appear in the user's library unless pinned. They are
     * personalized playlists generated by Spotify and served via the `home`
     * GraphQL query (the same endpoint that powers the Spotify home page).
     *
     * @return List of [SpotifyPlaylistItem] representing all Spotify-generated mixes.
     */
    /**
     * The user's yearly recaps and all-time top songs — "Your Top Songs 2024",
     * "Your All-Time Top Songs" and friends.
     *
     * These never reach the home feed outside a few weeks each December, and they
     * only arrive via libraryV3 if the user explicitly saved them, so a sync run
     * in any other month could never see them. They ARE reachable through the
     * Partner API's search, which is personalized to the caller: the ids it
     * returns resolve to THIS listener's playlists (verified 2026-08-02 — "Your
     * All-Time Top Songs" came back with 121 tracks matching the user's taste,
     * "Your Top Songs 2025" with 100).
     *
     * Uses `searchDesktop`, which already has a working persisted-query hash and,
     * unlike the public Web API, is not quota-throttled.
     *
     * Results are filtered to Spotify's OWN id namespace on purpose. A name search
     * also returns user-made playlists called "Your Top Songs 2015" and similar,
     * which belong to strangers; only `37i9dQ…` ids are Spotify-generated, and the
     * personalized families here (`…1F` Wrapped, `…1CK` all-time, `…EVX`) are
     * distinct from the `37i9dQZF1D` editorial prefix the mix filter rejects.
     */
    override suspend fun getYearlyMixes(): SyncResult<List<SpotifyPlaylistItem>> = withContext(Dispatchers.IO) {
        try {
            val out = linkedMapOf<String, SpotifyPlaylistItem>()
            for (term in YEARLY_SEARCH_TERMS) {
                val variables = buildJsonObject {
                    put("searchTerm", term)
                    put("offset", 0)
                    put("limit", 20)
                    put("numberOfTopResults", 5)
                    put("includeAudiobooks", false)
                    put("includePreReleases", false)
                }.toString()
                val root = executeGraphQL(
                    operationName = "searchDesktop",
                    variables = variables,
                    seedHash = SpotifyAuthConfig.HASH_SEARCH_DESKTOP,
                ) ?: continue
                val search = root["data"]?.jsonObject?.get("search")?.jsonObject ?: continue
                // Spotify scatters these across buckets — the yearly recaps came
                // back under "playlists" and "topResults", all-time under "genres".
                for (bucket in listOf("playlists", "topResults", "genres")) {
                    val items = search[bucket]?.jsonObject?.get("items")?.jsonArray ?: continue
                    for (el in items) {
                        val o = el.jsonObject
                        val d = o["data"]?.jsonObject ?: o
                        val uri = d["uri"]?.jsonPrimitive?.contentOrNull ?: continue
                        val name = d["name"]?.jsonPrimitive?.contentOrNull ?: continue
                        val id = uri.removePrefix("spotify:playlist:")
                        if (uri == id) continue                               // not a playlist
                        if (!id.startsWith(SPOTIFY_OWNED_ID_PREFIX)) continue // stranger's copy
                        if (id.startsWith(EDITORIAL_ID_PREFIX)) continue      // curated for everyone
                        if (!isSearchedMixName(name)) continue
                        val art = SpotifyArtwork.largestSource(d["images"]?.jsonObject?.get("items")?.jsonArray?.firstOrNull()
                            ?.jsonObject?.get("sources"))
                        out.putIfAbsent(
                            id,
                            SpotifyPlaylistItem(
                                id = id,
                                name = name,
                                owner = SpotifyOwner(id = "spotify", display_name = "Spotify"),
                                images = if (art != null) listOf(SpotifyImage(url = art)) else emptyList(),
                                tracks = SpotifyTracksRef(total = 0),
                            ),
                        )
                    }
                }
            }
            Log.d(TAG, "getYearlyMixes: found ${out.size} — ${out.values.map { it.name }}")
            SyncResult.Success(out.values.toList())
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "getYearlyMixes failed", e)
            SyncResult.Error("getYearlyMixes failed: ${e.message}", e)
        }
    }

    /**
     * An artist's photos on Spotify, for the artist page: the photo gallery (About) and the wide
     * header (the banner when YouTube has none), plus the monthly listeners the hero shows, read
     * from the same answer (no extra request). Finds the artist by [name] with `searchDesktop`
     * (an exact name match only, so a namesake never lends their photos), then reads its
     * `queryArtistOverview`. Null when not signed in to Spotify, no single exact match, or nothing
     * parses. Both requests stop when the caller's coroutine is cancelled (review on #738): the
     * artist page bounds them, and a stalled answer must not hold up the bio.
     */
    override suspend fun getArtistVisuals(name: String): SpotifyArtistVisuals? = withContext(Dispatchers.IO) {
        try {
            val search = executeGraphQL(
                operationName = "searchDesktop",
                variables = buildJsonObject {
                    put("searchTerm", name)
                    put("offset", 0)
                    put("limit", 10)
                    put("numberOfTopResults", 5)
                    put("includeAudiobooks", false)
                    put("includePreReleases", false)
                }.toString(),
                seedHash = SpotifyAuthConfig.HASH_SEARCH_DESKTOP,
                cancellable = true,
            ) ?: return@withContext null
            val artistId = findArtistId(search, name) ?: run {
                Log.d(TAG, "getArtistVisuals: no single exact Spotify match for '$name'")
                return@withContext null
            }
            val overview = executeGraphQL(
                operationName = "queryArtistOverview",
                variables = buildJsonObject {
                    put("uri", "spotify:artist:$artistId")
                    put("locale", "")
                    put("preReleaseV2", false)
                }.toString(),
                seedHash = SpotifyAuthConfig.HASH_ARTIST_OVERVIEW,
                cancellable = true,
            ) ?: return@withContext null
            parseArtistVisuals(overview).also {
                Log.d(
                    TAG,
                    "getArtistVisuals: '$name' gallery=${it?.gallery?.size ?: 0} header=${it?.headerUrl != null} " +
                        "monthlyListeners=${it?.monthlyListeners} topTracks=${it?.topTrackTitles?.size ?: 0}",
                )
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "getArtistVisuals failed for '$name'", e)
            null
        }
    }

    override suspend fun getDailyMixes(): SyncResult<List<SpotifyPlaylistItem>> = withContext(Dispatchers.IO) {
        Log.d(TAG, "getDailyMixes: fetching home feed for Spotify mixes")

        try {
            val spT = spotifyAuthManager.getSpT() ?: ""
            val variables = buildJsonObject {
                put("homeEndUserIntegration", "INTEGRATION_WEB_PLAYER")
                put("timeZone", java.util.TimeZone.getDefault().id)
                put("sp_t", spT)
                put("facet", JsonNull)
                put("sectionItemsLimit", 40)
                put("includeEpisodeContentRatingsV2", false) // declared by the 981dd70a bundle's home query
            }.toString()

            val responseJson = executeGraphQL(
                operationName = "home",
                variables = variables,
                seedHash = SpotifyAuthConfig.HASH_HOME,
            )

            if (responseJson == null) {
                return@withContext SyncResult.Error("Home feed GraphQL returned null")
            }

            Log.d(TAG, "getDailyMixes: home feed response keys: ${responseJson["data"]?.jsonObject?.keys}")

            val mixes = parseHomeFeedForSpotifyMixes(responseJson)
            Log.d(TAG, "getDailyMixes: found ${mixes.size} Spotify mixes: ${mixes.map { it.name }}")

            if (mixes.isEmpty()) {
                SyncResult.Empty("No Spotify mix playlists found in home feed")
            } else {
                SyncResult.Success(mixes)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "getDailyMixes: failed", e)
            SyncResult.Error("getDailyMixes failed: ${e.message}", e)
        }
    }

    /**
     * Parses the home feed response to extract all Spotify-generated mix playlists.
     *
     * The home feed has sections, each with items. We scan all sections for
     * playlist items matching the "Daily Mix N" pattern or any name in
     * [SPOTIFY_MIX_NAMES] (Discover Weekly, Release Radar, etc.).
     */
    private fun parseHomeFeedForSpotifyMixes(responseJson: JsonObject): List<SpotifyPlaylistItem> {
        return try {
            val home = responseJson["data"]?.jsonObject?.get("home") ?: run {
                // Try alternative path
                val dataKeys = responseJson["data"]?.jsonObject?.keys
                Log.d(TAG, "parseHomeFeedForSpotifyMixes: data keys: $dataKeys")
                responseJson["data"]?.jsonObject?.get("home")
            }

            val sections = home?.jsonObject?.get("sectionContainer")
                ?.jsonObject?.get("sections")
                ?.jsonObject?.get("items")
                ?.jsonArray
                ?: run {
                    // Log what we found for debugging
                    val homeKeys = home?.jsonObject?.keys
                    Log.d(TAG, "parseHomeFeedForSpotifyMixes: home keys: $homeKeys")
                    return emptyList()
                }

            Log.d(TAG, "parseHomeFeedForSpotifyMixes: found ${sections.size} sections")

            val allPlaylists = mutableListOf<SpotifyPlaylistItem>()

            for (section in sections) {
                val sectionObj = section.jsonObject
                val sectionItems = sectionObj["sectionItems"]
                    ?.jsonObject?.get("items")
                    ?.jsonArray ?: continue

                for (item in sectionItems) {
                    try {
                        val content = item.jsonObject["content"]?.jsonObject ?: continue
                        val data = content["data"]?.jsonObject ?: continue
                        val typeName = data["__typename"]?.jsonPrimitive?.contentOrNull

                        if (typeName != "Playlist") continue

                        val name = data["name"]?.jsonPrimitive?.contentOrNull ?: continue
                        val uri = data["uri"]?.jsonPrimitive?.contentOrNull ?: continue

                        val ownerData = data["ownerV2"]?.jsonObject?.get("data")?.jsonObject
                        val ownerId = ownerData?.get("username")?.jsonPrimitive?.contentOrNull
                            ?: ownerData?.get("id")?.jsonPrimitive?.contentOrNull
                            // web-player 981dd70a (2026-09-06): the card's owner carries only
                            // name + uri ("spotify:user:spotify"); #471 lost every mix to this.
                            ?: ownerData?.get("uri")?.jsonPrimitive?.contentOrNull?.removePrefix("spotify:user:")
                        // Unknown owner is NOT the "spotify" catch-all — that used to sweep in
                        // user-owned playlists surfaced in non-mix home feed sections (e.g.
                        // "Jump back in") whose cards omit ownerV2. Fail closed: no owner data
                        // means we can't confirm this is a real mix, so skip it rather than
                        // mislabel someone's own playlist as a DAILY_MIX.
                        if (ownerId == null) {
                            Log.d(TAG, "parseHomeFeedForSpotifyMixes: skipping '$name' — no owner data")
                            continue
                        }
                        val ownerName = ownerData?.get("name")?.jsonPrimitive?.contentOrNull ?: "Spotify"

                        if (!isSpotifyMix(name, ownerId, uri.removePrefix("spotify:playlist:"))) continue

                        val playlistId = uri.removePrefix("spotify:playlist:")

                        val images = data["images"]?.jsonObject?.get("items")?.jsonArray
                        val artUrl = SpotifyArtwork.largestSource(images?.firstOrNull()
                            ?.jsonObject?.get("sources"))

                        val trackCount = data["content"]
                            ?.jsonObject?.get("totalCount")
                            ?.jsonPrimitive?.intOrNull ?: 0

                        allPlaylists.add(SpotifyPlaylistItem(
                            id = playlistId,
                            name = name,
                            owner = SpotifyOwner(id = ownerId, display_name = ownerName),
                            images = if (artUrl != null) listOf(SpotifyImage(url = artUrl)) else emptyList(),
                            tracks = SpotifyTracksRef(total = trackCount),
                        ))

                        Log.d(TAG, "parseHomeFeedForSpotifyMixes: found '$name' ($playlistId)")
                    } catch (e: Exception) {
                        Log.w(TAG, "parseHomeFeedForSpotifyMixes: failed to parse item", e)
                    }
                }
            }

            allPlaylists
        } catch (e: Exception) {
            Log.e(TAG, "parseHomeFeedForSpotifyMixes: failed", e)
            emptyList()
        }
    }

    /**
     * Searches the public Spotify catalog for tracks via the Web API
     * `/v1/search?type=track` endpoint, using a client_credentials token.
     *
     * Returns up to [limit] candidate tracks that the caller's scorer judges.
     * Parseable-but-empty responses yield an empty list.
     *
     * @param query  The free-text search query (URL-encoded internally).
     * @param limit  Max candidates to return (Spotify caps at 50).
     * @param market ISO 3166-1 alpha-2 market for relinking/availability.
     * @return List of [SpotifyTrackCandidate], possibly empty.
     * @throws SpotifyRateLimitException on HTTP 429 (so callers can back off).
     * @throws SpotifyApiException on other non-2xx responses or missing token.
     */
    suspend fun searchTracks(
        query: String,
        limit: Int = 8,
        market: String = "US",
    ): List<SpotifyTrackCandidate> = withContext(Dispatchers.IO) {
        // Use the user's sp_dc-derived WEB access token, NOT the app-level
        // client_credentials token. Spotify hard-blocks /v1/search for
        // client_credentials (observed on-device: 429 Retry-After=86400 on a
        // fresh token) — search requires a user-authorized token. This web
        // token is the same one used for liked-songs / private playlists
        // (executeGraphQL) and carries the user's search quota.
        val token = spotifyAccounts.getSpotifyAccessToken()
            ?: throw SpotifyApiException(
                httpCode = 0,
                url = "$WEB_API_BASE/search",
                message = "searchTracks: no Spotify web access token (user not connected)",
            )

        val url = "$WEB_API_BASE/search?type=track&limit=$limit&market=$market" +
            "&q=${URLEncoder.encode(query, "UTF-8")}"

        Log.d(TAG, "searchTracks: GET $url")

        var response = executeSearchRequest(url, token)
        var responseBody = response.body?.string()

        // 401: web token expired — force-refresh once and retry.
        if (response.code == 401) {
            Log.w(TAG, "searchTracks: 401, refreshing web access token and retrying once")
            val refreshed = spotifyAccounts.forceRefreshSpotifyAccessToken()
                ?: throw SpotifyApiException(
                    httpCode = 401,
                    url = url,
                    message = "searchTracks: web token refresh failed after 401",
                )
            response = executeSearchRequest(url, refreshed)
            responseBody = response.body?.string()
        }

        if (response.code == 429) {
            val retryAfter = response.header("Retry-After")?.toLongOrNull()
            Log.w(TAG, "searchTracks: 429 rate limited (Retry-After=$retryAfter)")
            throw SpotifyRateLimitException(retryAfterSeconds = retryAfter)
        }

        if (!response.isSuccessful) {
            throw SpotifyApiException(
                httpCode = response.code,
                url = url,
                message = "searchTracks: HTTP ${response.code}, " +
                    "bodyLen=${responseBody?.length ?: 0}",
            )
        }

        val body = responseBody ?: return@withContext emptyList()
        val candidates = parseSearchTracks(body)
        Log.d(TAG, "searchTracks: parsed ${candidates.size} candidates for query '$query'")
        candidates
    }

    /** Builds and executes a single authenticated GET against the search endpoint. */
    private fun executeSearchRequest(url: String, token: String): okhttp3.Response {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .build()
        return okHttpClient.newCall(request).execute()
    }

    /**
     * Search tracks via the web player's `searchDesktop` GraphQL operation
     * (Partner API), NOT the rate-limited public /v1/search REST endpoint.
     * Same auth/plumbing as the other GraphQL operations (sp_dc access token +
     * client token). Returns full track metadata (name/artists/duration) so the
     * bulletproof matcher still runs.
     *
     * Returns [] on any failure (no token, HTTP error, parse failure, or the
     * persisted-query hash going stale). Unlike [searchTracks] this does NOT
     * throw on rate limits — the Partner API isn't quota-throttled like the
     * public API — so the caller treats an empty list as "no candidates".
     */
    override suspend fun searchTracksGraphQL(query: String, limit: Int): List<SpotifyTrackCandidate> =
        withContext(Dispatchers.IO) {
            val variables = buildJsonObject {
                put("searchTerm", query)
                put("offset", 0)
                put("limit", limit)
                put("numberOfTopResults", 5)
                put("includeAudiobooks", false)
                put("includePreReleases", false)
            }.toString()

            val responseJson = executeGraphQL(
                operationName = "searchDesktop",
                variables = variables,
                seedHash = SpotifyAuthConfig.HASH_SEARCH_DESKTOP,
            ) ?: return@withContext emptyList<SpotifyTrackCandidate>()

            parseSearchDesktop(responseJson).also {
                Log.d(TAG, "searchTracksGraphQL: parsed ${it.size} candidates for '$query'")
            }
        }

    /**
     * Parse a `searchDesktop` GraphQL response into [SpotifyTrackCandidate]s.
     *
     * The response shape depends on which persisted-query hash is live
     * (device-confirmed 2026-06-10), so both variants are handled:
     *  - `data.search.tracks.items[].track`           (current hash)
     *  - `data.searchV2.tracksV2.items[].item.data`   (newer web-player hash)
     * Track fields: { uri, name, artists.items[].profile.name,
     * duration.totalMilliseconds, album|albumOfTrack.name, contentRating.label }.
     * Null-safe at every hop so a schema tweak yields an empty list, never a crash.
     */
    private fun parseSearchDesktop(root: JsonObject): List<SpotifyTrackCandidate> {
        return try {
            val data = root["data"]?.jsonObject
            val items = data?.get("search")?.jsonObject
                ?.get("tracks")?.jsonObject
                ?.get("items")?.jsonArray
                ?: data?.get("searchV2")?.jsonObject
                    ?.get("tracksV2")?.jsonObject
                    ?.get("items")?.jsonArray
                ?: run {
                    Log.w(TAG, "parseSearchDesktop: no tracks container, " +
                        "data keys=${data?.keys}")
                    return emptyList()
                }

            items.mapNotNull { itemEl ->
                val itemObj = itemEl as? JsonObject ?: return@mapNotNull null
                // Track payload: item.track (search), item.item.data (searchV2),
                // or a flatter item.data.
                val track = itemObj["track"]?.jsonObject
                    ?: itemObj["item"]?.jsonObject?.get("data")?.jsonObject
                    ?: itemObj["data"]?.jsonObject
                    ?: return@mapNotNull null

                val typename = track["__typename"]?.jsonPrimitive?.contentOrNull
                if (typename != null && typename != "Track") return@mapNotNull null

                val uri = track["uri"]?.jsonPrimitive?.contentOrNull
                val id = uri?.removePrefix("spotify:track:")?.takeIf { it != uri && it.isNotBlank() }
                    ?: return@mapNotNull null
                val name = track["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null

                val artists = track["artists"]?.jsonObject
                    ?.get("items")?.jsonArray
                    ?.mapNotNull {
                        it.jsonObject["profile"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                    }
                    ?: emptyList()

                val durationMs = track["duration"]?.jsonObject
                    ?.get("totalMilliseconds")?.jsonPrimitive?.longOrNull
                    ?: 0L

                val album = (track["album"] ?: track["albumOfTrack"])?.jsonObject
                    ?.get("name")?.jsonPrimitive?.contentOrNull
                    ?: ""

                SpotifyTrackCandidate(
                    id = id,
                    name = name,
                    artists = artists,
                    albumName = album,
                    durationMs = durationMs,
                    isrc = null, // searchDesktop doesn't surface ISRC
                    explicit = track["contentRating"]?.jsonObject
                        ?.get("label")?.jsonPrimitive?.contentOrNull == "EXPLICIT",
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "parseSearchDesktop: parse failed: ${e.message}")
            emptyList()
        }
    }

    // ── Prong 1: Client Credentials + Public Web API ────────────────────

    /**
     * Fetches playlist tracks via the public Spotify Web API using a client_credentials token.
     *
     * Paginates through all tracks (50 per page) and returns the complete list.
     * Returns null if the token cannot be acquired or the request fails, and when
     * no songs were read: see the end of the walk.
     *
     * @param playlistId The Spotify playlist ID.
     * @return List of tracks, or null on failure.
     */
    private suspend fun tryGetPlaylistTracksViaWebApi(playlistId: String): List<SpotifyTrackItem>? {
        // var: replaced after a mid-pagination 401 refresh. As a val, every
        // later page still sent the stale token, 401'd again and fetched yet
        // another client_credentials token.
        var token = getClientCredentialsToken()
        if (token == null) {
            Log.w(TAG, "tryGetPlaylistTracksViaWebApi: no client_credentials token")
            return null
        }

        val allTracks = mutableListOf<SpotifyTrackItem>()
        // `external_ids` is requested as a whole object, not `external_ids(isrc)`
        // or `external_ids.isrc`. Empirically (verified against live Spotify
        // responses on device, 2026-04-19), both nested forms are silently
        // dropped by Spotify's `fields=` parser while the plain object name
        // returns the full `{"isrc": "..."}`. Costs maybe 30 bytes per track,
        // buys us a working ISRC — fair trade.
        var url: String? = "$WEB_API_BASE/playlists/$playlistId/tracks?limit=50&offset=0" +
            "&fields=items(track(id,name,uri,duration_ms,explicit,external_ids," +
            "artists(id,name),album(id,name,images))),next"

        while (url != null) {
            Log.d(TAG, "tryGetPlaylistTracksViaWebApi: GET $url")

            val request = Request.Builder()
                .url(url)
                .get()
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .build()

            val response = okHttpClient.newCall(request).execute()
            val responseCode = response.code
            val responseBody = response.body?.string()

            Log.d(TAG, "tryGetPlaylistTracksViaWebApi: HTTP $responseCode, " +
                "body length=${responseBody?.length ?: 0}")

            if (!response.isSuccessful) {
                Log.e(TAG, "tryGetPlaylistTracksViaWebApi: HTTP $responseCode for $playlistId, " +
                    "bodyLen=${responseBody?.length ?: 0}")

                // If 404, the playlist might be private -- return null to try GraphQL
                if (responseCode == 404) return null

                // If 401, token might have expired mid-pagination -- try refreshing once
                if (responseCode == 401) {
                    clientCredentialsToken = null
                    val refreshedToken = getClientCredentialsToken() ?: return null
                    token = refreshedToken
                    Log.d(TAG, "tryGetPlaylistTracksViaWebApi: retrying with refreshed token")
                    val retryRequest = Request.Builder()
                        .url(url!!)
                        .get()
                        .header("Authorization", "Bearer $refreshedToken")
                        .header("Accept", "application/json")
                        .build()
                    // use{}: an unsuccessful retry returned without ever
                    // reading or closing its body, leaking the connection.
                    val (retryCode, retryBody) = okHttpClient.newCall(retryRequest).execute().use {
                        it.code to (if (it.isSuccessful) it.body?.string() else null)
                    }
                    if (retryCode !in 200..299) {
                        Log.e(TAG, "tryGetPlaylistTracksViaWebApi: retry also failed HTTP $retryCode")
                        return null
                    }
                    if (retryBody == null) return null
                    val parsed = parseWebApiPlaylistPage(retryBody)
                    allTracks.addAll(parsed.first)
                    url = parsed.second
                    continue
                }

                // 429: open the breaker so the rest of this sync skips the
                // Web API prong entirely (Retry-After is 24h for these tokens).
                if (responseCode == 429) {
                    webApiRateLimitedUntil = nowEpochSeconds() + WEB_API_RATE_LIMIT_COOLDOWN_SEC
                    Log.w(TAG, "tryGetPlaylistTracksViaWebApi: 429 — Web API breaker open for 24h")
                }

                // For 429 or other errors, return null to try fallback
                return null
            }

            if (responseBody == null) return null

            val parsed = parseWebApiPlaylistPage(responseBody)
            allTracks.addAll(parsed.first)
            url = parsed.second

            Log.d(TAG, "tryGetPlaylistTracksViaWebApi: page returned ${parsed.first.size} tracks, " +
                "total so far=${allTracks.size}, hasNext=${url != null}")
        }

        // No songs: only Spotify's own count can say the playlist is empty, and this
        // prong asks for none (a first page that fails to parse also ends here, with
        // nothing). The GraphQL walk carries the count, so it decides (#747).
        if (allTracks.isEmpty()) return null
        return allTracks
    }

    // `parseWebApiPlaylistPage` lives as a top-level `internal fun` in
    // [SpotifyTrackParser.kt] so unit tests can exercise it directly.

    // ── Prong 2: sp_dc + GraphQL Partner API (fallback) ─────────────────

    /**
     * Fetches playlist tracks via the GraphQL Partner API using the sp_dc token.
     *
     * This is the fallback for private playlists that aren't accessible via
     * the public Web API. Returns null if the GraphQL approach fails entirely.
     *
     * A page that fails AFTER the first one (HTTP 429/5xx, which
     * [executeGraphQL] turns into null, or a 200 carrying only `errors`) used
     * to `break` out of the loop and hand back the pages read so far as the
     * whole playlist. Now the walk still stops there but the result is marked
     * [SpotifyPlaylistTracks.partial], as it is when the raw items walked fall
     * short of the `totalCount` Spotify reports — so REFRESH keeps the local
     * playlist instead of mirroring it down to a truncated list.
     *
     * @param playlistId The Spotify playlist ID.
     * @return The tracks with an honest partial flag, or null on failure.
     */
    private suspend fun tryGetPlaylistTracksViaGraphQL(playlistId: String): SpotifyPlaylistTracks? {
        val uri = "spotify:playlist:$playlistId"
        val allTracks = mutableListOf<SpotifyTrackItem>()
        var currentOffset = 0
        val pageSize = 100
        var rawItemsWalked = 0
        // Items dropped that weren't a local file or an episode: a shape the parser no longer reads.
        var unreadableItems = 0
        // The first page's, like the revision: a later page can't vouch for fewer items.
        var totalCount: Int? = null
        var partialReason: String? = null
        // The first page's: the version the walk started from.
        var revisionId: String? = null

        while (true) {
            val variables = buildJsonObject {
                put("uri", uri)
                put("offset", currentOffset)
                put("limit", pageSize)
                put("enableWatchFeedEntrypoint", false)
            }.toString()

            val responseJson = executeGraphQL(
                operationName = "fetchPlaylist",
                variables = variables,
                seedHash = SpotifyAuthConfig.HASH_FETCH_PLAYLIST,
            )
            val page = responseJson?.let { parsePlaylistTracksGraphQLResponse(it, firstPage = currentOffset == 0) }
            if (page == null) {
                // First page: nothing was read, so this is a plain failure
                // (the caller reports Error). Later page: what we have is a
                // truncated playlist and must say so.
                if (currentOffset == 0) return null
                partialReason = "page at offset $currentOffset failed"
                Log.w(TAG, "tryGetPlaylistTracksViaGraphQL: $playlistId — $partialReason, marking partial")
                break
            }
            Log.d(
                TAG,
                "tryGetPlaylistTracksViaGraphQL: offset=$currentOffset, " +
                    "parsed=${page.tracks.size}/raw=${page.rawItemCount} tracks",
            )

            allTracks.addAll(page.tracks)
            if (currentOffset == 0) {
                revisionId = page.revisionId
                totalCount = page.totalCount
            }
            rawItemsWalked += page.rawItemCount
            unreadableItems += page.unreadableCount

            // Terminate on raw item count, NOT parsed count. A page with
            // any filtered item (local tracks, podcast episodes, region-
            // blocked URIs) has parsed.size < pageSize even when Spotify
            // has more pages to give us. Using rawItemCount catches the
            // true "last page" condition. 2026-05-13: this is the fix
            // for users whose private playlists capped at ~99 tracks.
            if (page.rawItemCount < pageSize) break
            currentOffset += pageSize
        }

        if (partialReason == null && fetchedBelowExpected(rawItemsWalked, totalCount)) {
            partialReason = "walked $rawItemsWalked of $totalCount items"
            Log.w(TAG, "tryGetPlaylistTracksViaGraphQL: $playlistId — $partialReason, marking partial")
        }

        // Zero songs is an answer only when Spotify's own count confirms it: an
        // empty playlist, or one holding only local files or podcast episodes
        // (walked, then filtered out). Failing every empty walk made such a
        // playlist "fail" on every sync, so REFRESH never hid a playlist deleted on
        // Spotify and never emptied one emptied there (#747). An empty walk short
        // of the count, with no count at all, or that dropped items the parser
        // didn't recognise (songs in a shape it no longer reads) still fails: a
        // bogus empty answer must never mirror a playlist down to nothing.
        if (allTracks.isEmpty() && (partialReason != null || totalCount == null || unreadableItems > 0)) return null
        // Every item Spotify counts was walked: the proof the sync needs before
        // it lets a later run skip this playlist (see SpotifyPlaylistTracks).
        val expected = totalCount
        return SpotifyPlaylistTracks(
            tracks = allTracks,
            partial = partialReason != null,
            partialReason = partialReason,
            countVerified = partialReason == null && expected != null && rawItemsWalked >= expected,
            revisionId = revisionId,
        )
    }

    /**
     * Whether [uri] is in the acting account's Liked Songs: what the web player asks before it draws a song's tick
     * (`areEntitiesInLibrary`). Null when it couldn't be asked or the answer has another shape, never a guess.
     */
    override suspend fun isInLibrary(uri: String): Boolean? = withContext(Dispatchers.IO) {
        val variables = buildJsonObject { putJsonArray("uris") { add(uri) } }.toString()
        try {
            executeGraphQL("areEntitiesInLibrary", variables, SpotifyAuthConfig.HASH_IN_LIBRARY)?.let(::parseInLibrary)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "isInLibrary: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * `data.lookup[].data.saved`, one entry for each song asked about; here one. Null for an answer with an error in it: it can
     * leave out what it couldn't find, and a song taken for not liked would later lose the listener's own like.
     */
    private fun parseInLibrary(root: JsonObject): Boolean? =
        if (root["errors"] != null) null else {
            root["data"]?.jsonObject?.get("lookup")?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("data")?.jsonObject?.get("saved")?.jsonPrimitive?.booleanOrNull
        }

    // ── Library writes (heart button) — GraphQL mutations ───────────────

    /**
     * Saves [uris] to the user's library (the web player's `addToLibrary`
     * mutation — the heart button). [uris] are full `spotify:track:…` URIs.
     * Idempotent: re-saving an already-saved track succeeds.
     *
     * This replaced the deprecated + throttled `PUT /v1/me/tracks` REST call:
     * Spotify removed that endpoint in Feb 2026 and hard-429s it for sp_dc
     * tokens. This mutation is the real web player's path, on the same token
     * the library reads already use.
     */
    override suspend fun addToLibrary(uris: List<String>): SpotifyLibraryWriteResult =
        mutateLibrary("addToLibrary", uris)

    /** Removes [uris] from the user's library (`removeFromLibrary`, symmetric un-like). */
    override suspend fun removeFromLibrary(uris: List<String>): SpotifyLibraryWriteResult =
        mutateLibrary("removeFromLibrary", uris)

    /** Seeded hash, swapped for a re-scraped one after a PersistedQueryNotFound. */
    @Volatile
    private var libraryMutationHash: String = SpotifyAuthConfig.HASH_LIBRARY_MUTATION

    private suspend fun mutateLibrary(
        operationName: String,
        uris: List<String>,
    ): SpotifyLibraryWriteResult = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext SpotifyLibraryWriteResult.Success

        val accessToken = spotifyAccounts.getSpotifyAccessToken()
            ?: return@withContext SpotifyLibraryWriteResult.AuthFailed
        val clientToken = ensureClientToken()
            ?: return@withContext SpotifyLibraryWriteResult.Failed("no client token")

        // First attempt with the current hash; on PersistedQueryNotFound
        // (the hash rotated with a new web-player build) re-scrape and retry once.
        val first = postLibraryMutation(operationName, uris, accessToken, clientToken, libraryMutationHash)
        if (first !is PersistedQueryMissing) return@withContext first.result

        Log.w(TAG, "mutateLibrary: PersistedQueryNotFound — re-scraping hash")
        val fresh = spotifyAuthManager.scrapePersistedQueryHash(operationName, libraryMutationHash)
            ?: return@withContext SpotifyLibraryWriteResult.Failed("persisted-query hash rotated; re-scrape failed")
        libraryMutationHash = fresh
        postLibraryMutation(operationName, uris, accessToken, clientToken, fresh).result
    }

    /** Wraps a mutation outcome so the caller can distinguish the retry-worthy
     * PersistedQueryNotFound case from a terminal result. */
    private sealed interface MutationOutcome {
        val result: SpotifyLibraryWriteResult
    }
    private data class Terminal(override val result: SpotifyLibraryWriteResult) : MutationOutcome
    private data object PersistedQueryMissing : MutationOutcome {
        override val result = SpotifyLibraryWriteResult.Failed("persisted query not found")
    }

    private fun postLibraryMutation(
        operationName: String,
        uris: List<String>,
        accessToken: String,
        clientToken: String,
        hash: String,
    ): MutationOutcome {
        val body = buildJsonObject {
            put("variables", buildJsonObject {
                putJsonArray(SpotifyAuthConfig.LIBRARY_MUTATION_URIS_VAR) {
                    uris.forEach { add(it) }
                }
            })
            put("operationName", operationName)
            put("extensions", buildJsonObject {
                put("persistedQuery", buildJsonObject {
                    put("version", 1)
                    put("sha256Hash", hash)
                })
            })
        }.toString()

        val request = Request.Builder()
            .url(SpotifyAuthConfig.GRAPHQL_ENDPOINT)
            .post(body.toRequestBody("application/json".toMediaType()))
            .header("Authorization", "Bearer $accessToken")
            .header("Client-Token", clientToken)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("App-Platform", "WebPlayer")
            .header("Spotify-App-Version", spotifyAuthManager.getClientVersion())
            .header("Origin", "https://open.spotify.com")
            .header("Referer", "https://open.spotify.com/")
            .header("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/132.0.0.0 Safari/537.36")
            .build()

        return okHttpClient.newCall(request).execute().use { response ->
            val respBody = response.body?.string().orEmpty()
            when (response.code) {
                429 -> Terminal(
                    SpotifyLibraryWriteResult.RateLimited(
                        response.header("Retry-After")?.toIntOrNull(),
                    ),
                )
                401 -> {
                    // Invalidate so the next op refreshes; caller retries organically.
                    cachedClientToken = null
                    Terminal(SpotifyLibraryWriteResult.AuthFailed)
                }
                in 200..299 -> {
                    // Pathfinder returns 200 with a top-level `errors` array on
                    // GraphQL failure — including PersistedQueryNotFound when the
                    // hash has rotated.
                    if (respBody.contains("PersistedQueryNotFound", ignoreCase = true)) {
                        PersistedQueryMissing
                    } else if (respBody.contains("\"errors\"")) {
                        Terminal(SpotifyLibraryWriteResult.Failed("graphql errors: ${respBody.take(200)}"))
                    } else {
                        Terminal(SpotifyLibraryWriteResult.Success)
                    }
                }
                400 -> {
                    // 400 can also carry PersistedQueryNotFound.
                    if (respBody.contains("PersistedQueryNotFound", ignoreCase = true)) {
                        PersistedQueryMissing
                    } else {
                        Terminal(SpotifyLibraryWriteResult.Failed("http 400: ${respBody.take(200)}"))
                    }
                }
                else -> Terminal(
                    SpotifyLibraryWriteResult.Failed("http ${response.code}: ${respBody.take(200)}"),
                )
            }
        }
    }

    // ── GraphQL execution ──────────────────────────────────────────────

    /**
     * Executes a GraphQL persisted query against the Partner API.
     *
     * Builds the full URL with query parameters (operationName, variables,
     * extensions with the persisted query hash) and sends a GET request with
     * all required headers (Authorization, Client-Token, App-Platform, etc.).
     *
     * Handles token refresh on 401 and client token re-acquisition on 400/401.
     *
     * @param operationName The GraphQL operation name (e.g., "libraryV3").
     * @param variables     JSON string of query variables.
     * @param hash          The sha256 persisted query hash.
     * @return Parsed [JsonObject] of the response, or null on failure.
     */
    /** Hashes swapped in after a PersistedQueryNotFound, by operation; the seeds stay the first try. */
    private val liveHashes = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun isPersistedQueryMiss(body: String?): Boolean =
        body?.contains("PersistedQueryNotFound", ignoreCase = true) == true

    /**
     * Spotify rotates every persisted-query hash with each web-player build
     * (#471: `home` rotated, Daily Mixes vanished from the sync). The failed
     * hash is replaced by the live bundle's and the query retried once.
     */
    private suspend fun retryWithScrapedHash(
        operationName: String,
        variables: String,
        failedHash: String,
        cancellable: Boolean,
    ): JsonObject? {
        val fresh = spotifyAuthManager.scrapePersistedQueryHash(operationName, failedHash)
        if (fresh == null) {
            Log.w(TAG, "executeGraphQL: $operationName hash rotated; no replacement in the web-player bundle")
            return null
        }
        Log.i(TAG, "executeGraphQL: $operationName hash rotated; retrying with ${fresh.take(16)}...")
        liveHashes[operationName] = fresh
        return executeGraphQL(operationName, variables, fresh, rescrapeOnMiss = false, cancellable = cancellable)
    }

    private suspend fun executeGraphQL(
        operationName: String,
        variables: String,
        seedHash: String,
        rescrapeOnMiss: Boolean = true,
        /** Sent on OkHttp's threads and cancelled with the caller (the artist page's photos); the sync keeps execute(). */
        cancellable: Boolean = false,
    ): JsonObject? {
        val hash = liveHashes[operationName] ?: seedHash
        val accessToken = spotifyAccounts.getSpotifyAccessToken()
        if (accessToken == null) {
            Log.e(TAG, "executeGraphQL: no access token available")
            return null
        }

        val clientToken = ensureClientToken()
        if (clientToken == null) {
            Log.e(TAG, "executeGraphQL: could not acquire client token")
            return null
        }

        val encodedVariables = URLEncoder.encode(variables, "UTF-8")
        val extensions = buildJsonObject {
            put("persistedQuery", buildJsonObject {
                put("version", 1)
                put("sha256Hash", hash)
            })
        }.toString()
        val encodedExtensions = URLEncoder.encode(extensions, "UTF-8")

        val url = "${SpotifyAuthConfig.GRAPHQL_ENDPOINT}" +
            "?operationName=$operationName" +
            "&variables=$encodedVariables" +
            "&extensions=$encodedExtensions"

        Log.d(TAG, "executeGraphQL: $operationName (hash=${hash.take(16)}...)")

        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer $accessToken")
            .header("Client-Token", clientToken)
            .header("Accept", "application/json")
            .header("App-Platform", "WebPlayer")
            .header("Spotify-App-Version", spotifyAuthManager.getClientVersion())
            .header("Origin", "https://open.spotify.com")
            .header("Referer", "https://open.spotify.com/")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/132.0.0.0 Safari/537.36",
            )
            .build()

        val (responseCode, responseBody) = send(request, cancellable)

        Log.d(TAG, "executeGraphQL: $operationName -> HTTP $responseCode, " +
            "body length=${responseBody?.length ?: 0}")

        if (responseCode !in 200..299) {
            Log.e(TAG, "executeGraphQL: HTTP $responseCode for $operationName, " +
                "bodyLen=${responseBody?.length ?: 0}")

            if (rescrapeOnMiss && isPersistedQueryMiss(responseBody)) {
                return retryWithScrapedHash(operationName, variables, hash, cancellable)
            }
            // If we get 401, try refreshing the access token and retrying once
            if (responseCode == 401) {
                Log.w(TAG, "executeGraphQL: 401, attempting token refresh and retry")
                val refreshedToken = spotifyAccounts.forceRefreshSpotifyAccessToken()
                if (refreshedToken != null) {
                    cachedClientToken = null
                    val newClientToken = ensureClientToken()
                    if (newClientToken != null) {
                        return retryGraphQL(operationName, refreshedToken, newClientToken, url, cancellable)
                    }
                }
            }

            // If we get 400, the client token may be stale; try re-acquiring
            if (responseCode == 400) {
                Log.w(TAG, "executeGraphQL: 400, attempting client token refresh and retry")
                cachedClientToken = null
                val newClientToken = ensureClientToken()
                if (newClientToken != null) {
                    return retryGraphQL(operationName, accessToken, newClientToken, url, cancellable)
                }
            }

            return null
        }

        if (responseBody == null) {
            Log.e(TAG, "executeGraphQL: null response body for $operationName")
            return null
        }

        Log.d(TAG, "executeGraphQL: $operationName response: ${responseBody.length} chars")

        return try {
            val parsed = json.parseToJsonElement(responseBody).jsonObject
            val errors = parsed["errors"]
            if (errors != null) {
                Log.w(TAG, "executeGraphQL: GraphQL errors in $operationName: $errors")
                if (rescrapeOnMiss && isPersistedQueryMiss(responseBody)) {
                    return retryWithScrapedHash(operationName, variables, hash, cancellable)
                }
            }
            parsed
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "executeGraphQL: failed to parse response for $operationName", e)
            null
        }
    }

    /**
     * Retries a GraphQL request with updated tokens.
     * Used after token refresh or client token re-acquisition.
     */
    private suspend fun retryGraphQL(
        operationName: String,
        accessToken: String,
        clientToken: String,
        url: String,
        cancellable: Boolean,
    ): JsonObject? {
        Log.d(TAG, "retryGraphQL: retrying $operationName with refreshed tokens")

        val retryRequest = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer $accessToken")
            .header("Client-Token", clientToken)
            .header("Accept", "application/json")
            .header("App-Platform", "WebPlayer")
            .header("Spotify-App-Version", spotifyAuthManager.getClientVersion())
            .header("Origin", "https://open.spotify.com")
            .header("Referer", "https://open.spotify.com/")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/132.0.0.0 Safari/537.36",
            )
            .build()

        val (retryCode, retryBody) = send(retryRequest, cancellable)
        Log.d(TAG, "retryGraphQL: $operationName -> HTTP $retryCode, " +
            "body length=${retryBody?.length ?: 0}")

        if (retryCode !in 200..299 || retryBody == null) {
            Log.e(TAG, "retryGraphQL: retry also failed for $operationName: " +
                "HTTP $retryCode, bodyLen=${retryBody?.length ?: 0}")
            return null
        }

        return try {
            json.parseToJsonElement(retryBody).jsonObject
        } catch (e: Exception) {
            Log.e(TAG, "retryGraphQL: parse failed for $operationName", e)
            null
        }
    }

    /**
     * [request]'s code and body. [cancellable]: run on OkHttp's own threads and cancelled with the
     * caller's coroutine, body read included; a blocking `execute()` can't be, so the caller would
     * wait out the HTTP timeouts.
     */
    private suspend fun send(request: Request, cancellable: Boolean): Pair<Int, String?> =
        sendOnce(request, cancellable).also { (code, _) ->
            if (code == HTTP_TOO_MANY_REQUESTS) rateLimitedAnswerCount.incrementAndGet()
        }

    /** [send] without the count. */
    private suspend fun sendOnce(request: Request, cancellable: Boolean): Pair<Int, String?> {
        val call = okHttpClient.newCall(request)
        if (!cancellable) return call.execute().use { it.code to it.body?.string() }
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                        if (cont.isActive) cont.resumeWith(Result.failure(e))
                    }

                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        val read = runCatching { response.use { it.code to it.body?.string() } }
                        if (cont.isActive) cont.resumeWith(read)
                    }
                },
            )
        }
    }

    /**
     * Ensures a valid client token is available for the GraphQL Partner API.
     *
     * @return The client token string, or null if acquisition fails.
     */
    private suspend fun ensureClientToken(): String? {
        cachedClientToken?.let { return it }

        var clientId = spotifyAccounts.getSpotifyClientId()

        if (clientId == null) {
            Log.w(TAG, "ensureClientToken: no clientId in storage, forcing token refresh to populate it")
            spotifyAccounts.forceRefreshSpotifyAccessToken()
            clientId = spotifyAccounts.getSpotifyClientId()
        }

        if (clientId == null) {
            Log.e(TAG, "ensureClientToken: clientId still null after token refresh")
            return null
        }

        Log.d(TAG, "ensureClientToken: acquiring client token (clientId ${clientId.length} chars)")
        val token = spotifyAuthManager.getClientToken(clientId)
        if (token != null) {
            Log.d(TAG, "ensureClientToken: acquired client token (${token.length} chars)")
            cachedClientToken = token
        } else {
            Log.e(TAG, "ensureClientToken: failed to acquire client token")
        }
        return token
    }

    // ── Response parsing (GraphQL) ──────────────────────────────────────

    /**
     * Parses the `fetchPlaylist` GraphQL response into [SpotifyTrackItem]s.
     *
     * Returns a [PlaylistTracksPage]: the parsed tracks (post-filter) AND
     * the raw item count from Spotify (pre-filter). Callers MUST use
     * `rawItemCount` — not `tracks.size` — as the page-end signal, otherwise
     * any per-page filtered item (local tracks, podcast episodes, region-
     * blocked URIs) prematurely terminates pagination. Issue: a user with
     * 850 tracks saw 99 because one item on page 1 got filtered and
     * `tracks.size (99) < pageSize (100)` broke the loop early.
     *
     * Returns null when the response has no `items` list at all (an
     * errors-only body, a renamed node): that is a failed page, and the
     * walk must not read it as an empty last page. The one exception is a
     * [firstPage] with a `totalCount` of 0 and no errors, Spotify's own word
     * that the playlist is empty: that is an empty page. An empty list beside
     * errors is a failed page too.
     */
    private fun parsePlaylistTracksGraphQLResponse(responseJson: JsonObject, firstPage: Boolean): PlaylistTracksPage? {
        return try {
            val playlistV2 = responseJson["data"]
                ?.jsonObject?.get("playlistV2") as? JsonObject
            val content = playlistV2?.get("content") as? JsonObject
            // Soft: a shape change costs only the skip, never the page.
            val revisionId = (playlistV2?.get("revisionId") as? JsonPrimitive)
                ?.contentOrNull?.takeIf { it.isNotBlank() }
            val items = content?.get("items") as? JsonArray
            val totalCount = (content?.get("totalCount") as? JsonPrimitive)?.intOrNull
            val errors = responseJson["errors"]
            val errorFree = errors == null || errors is JsonNull || (errors as? JsonArray)?.isEmpty() == true

            if (items == null) {
                // An empty playlist may come back with its count and no list at
                // all. Only that, on the first page, Spotify counting zero with no
                // errors beside it, is an empty page (#747). On a later page it
                // would end a long walk early and vouch for it with a count of 0.
                if (firstPage && totalCount == 0 && errorFree) {
                    return PlaylistTracksPage(emptyList(), rawItemCount = 0, totalCount = 0, revisionId = revisionId)
                }
                Log.w(TAG, "parsePlaylistTracksGraphQLResponse: could not find data.playlistV2.content.items")
                val dataKeys = responseJson["data"]?.jsonObject?.keys
                Log.d(TAG, "parsePlaylistTracksGraphQLResponse: data keys: $dataKeys")
                return null
            }
            if (items.isEmpty() && !errorFree) {
                Log.w(TAG, "parsePlaylistTracksGraphQLResponse: empty items beside errors, a failed page")
                return null
            }

            val rawItemCount = items.size
            // Dropped on purpose: things Stash can't play. Any other dropped item
            // is a song in a shape the parser no longer reads.
            val localOrEpisode = items.count { element ->
                val uri = ((element as? JsonObject)?.get("itemV2") as? JsonObject)
                    ?.let { it["data"] as? JsonObject }
                    ?.let { (it["uri"] as? JsonPrimitive)?.contentOrNull }
                uri != null && (uri.startsWith("spotify:local:") || uri.startsWith("spotify:episode:"))
            }
            Log.d(TAG, "parsePlaylistTracksGraphQLResponse: found $rawItemCount items")

            items.mapNotNull { element ->
                try {
                    val wrapper = element.jsonObject
                    val itemV2 = wrapper["itemV2"]?.jsonObject
                    val data = itemV2?.get("data")?.jsonObject ?: return@mapNotNull null

                    val typeName = data["__typename"]?.jsonPrimitive?.contentOrNull
                    if (typeName != null && typeName != "Track" && typeName != "TrackResponseWrapper") {
                        Log.d(TAG, "parsePlaylistTracksGraphQLResponse: skipping type: $typeName")
                        return@mapNotNull null
                    }

                    val uri = data["uri"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    if (!uri.startsWith("spotify:track:")) return@mapNotNull null

                    val trackId = uri.removePrefix("spotify:track:")
                    val name = data["name"]?.jsonPrimitive?.contentOrNull ?: "Unknown"

                    val durationMs = data["trackDuration"]
                        ?.jsonObject?.get("totalMilliseconds")
                        ?.jsonPrimitive?.longOrNull
                        ?: data["duration"]
                            ?.jsonObject?.get("totalMilliseconds")
                            ?.jsonPrimitive?.longOrNull
                        ?: 0L

                    val artistItems = data["artists"]
                        ?.jsonObject?.get("items")
                        ?.jsonArray

                    val artists = artistItems?.mapNotNull { artistElement ->
                        val artistObj = artistElement.jsonObject
                        val artistName = artistObj["profile"]
                            ?.jsonObject?.get("name")
                            ?.jsonPrimitive?.contentOrNull
                            ?: return@mapNotNull null
                        val artistUri = artistObj["uri"]?.jsonPrimitive?.contentOrNull ?: ""
                        val artistId = if (artistUri.startsWith("spotify:artist:")) {
                            artistUri.removePrefix("spotify:artist:")
                        } else {
                            ""
                        }
                        SpotifyArtist(id = artistId, name = artistName)
                    } ?: emptyList()

                    val albumData = data["albumOfTrack"]?.jsonObject
                    val album = if (albumData != null) {
                        val albumUri = albumData["uri"]?.jsonPrimitive?.contentOrNull ?: ""
                        val albumId = if (albumUri.startsWith("spotify:album:")) {
                            albumUri.removePrefix("spotify:album:")
                        } else {
                            ""
                        }
                        val albumName = albumData["name"]?.jsonPrimitive?.contentOrNull ?: ""
                        val coverArtUrl = SpotifyArtwork.largestSource(albumData["coverArt"]
                            ?.jsonObject?.get("sources"))
                        val albumImages = if (coverArtUrl != null) {
                            listOf(SpotifyImage(url = coverArtUrl))
                        } else {
                            null
                        }
                        SpotifyAlbum(id = albumId, name = albumName, images = albumImages)
                    } else {
                        null
                    }

                    SpotifyTrackItem(
                        track = SpotifyTrackObject(
                            id = trackId,
                            name = name,
                            artists = artists,
                            album = album,
                            duration_ms = durationMs,
                            uri = uri,
                            explicit = contentRatingExplicit(data),
                        ),
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "parsePlaylistTracksGraphQLResponse: failed to parse track item", e)
                    null
                }
            }.let { parsed ->
                Log.d(
                    TAG,
                    "parsePlaylistTracksGraphQLResponse: parsed ${parsed.size}/$rawItemCount tracks",
                )
                PlaylistTracksPage(
                    parsed, rawItemCount, totalCount, revisionId,
                    unreadableCount = (rawItemCount - parsed.size - localOrEpisode).coerceAtLeast(0),
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "parsePlaylistTracksGraphQLResponse: failed to parse response", e)
            null
        }
    }

    /**
     * Single GraphQL pagination page: the tracks that parsed plus the
     * raw item count returned by Spotify. The raw count is the only
     * reliable signal for "is this the last page?" — using
     * `tracks.size < pageSize` mis-fires whenever an item gets filtered
     * by the parser (local tracks, podcast episodes, non-Track URIs).
     * [totalCount] is the playlist size Spotify reports alongside the page
     * (`playlistV2.content.totalCount`), null when absent; [revisionId] the
     * playlist's version (`playlistV2.revisionId`), null when absent.
     * [unreadableCount]: items dropped that were neither a local file nor an
     * episode, so an empty walk with any can't pass for an empty playlist.
     */
    private data class PlaylistTracksPage(
        val tracks: List<SpotifyTrackItem>,
        val rawItemCount: Int,
        val totalCount: Int? = null,
        val revisionId: String? = null,
        val unreadableCount: Int = 0,
    )

}
