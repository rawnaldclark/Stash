package com.stash.data.lyrics.source

import android.util.Log
import com.stash.core.common.Clock
import com.stash.core.common.SystemClock
import com.stash.data.lyrics.parser.TtmlParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * AMLL TTML DB (api.amll.dev, docs: amll.dev/reference/http-api/overview): word-synced TTML contributed
 * by the AMLL community. Only TTML, so a hit is always word-synced; there is no LRC or plain body.
 *
 * `GET /v1/lyrics/get` takes platform ids and ANDs several of them together, so each request carries ONE id and the
 * order here is the order that counts: Spotify id, Apple Music id, ISRC. The ids are the same ones
 * [UnisonLyricsSource] and [SpicyLyricsSource] use (the Apple Music id and ISRC are cached in a first lookup and
 * searched in an upgrade pass, [LyricsQuery.searchForIds]).
 *
 * Last resort is `GET /v1/lyrics/search?musicName=&artistName=` (fuzzy "contains"), whose items carry no lyrics:
 * a candidate is only taken when its title AND an artist match the track's exactly (after [norm]), then fetched
 * by its `id`. A fuzzy hit that isn't clearly the same song is a miss, not wrong lyrics.
 *
 * [onDemandOnly], like Spicy and Unison.
 *
 * Failures as in [SpicyLyricsSource]: 404/400 are misses; a 429, 5xx, a transport failure or a 200 that isn't JSON
 * opens a [SKIP_WINDOW_MS] window; a 429 and an open window THROW.
 */
class AmllLyricsSource(
    client: OkHttpClient,
    appVersionName: String,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val clock: Clock = SystemClock(),
    private val isrcResolver: IsrcResolver? = null,
    private val appleMusicIds: AppleMusicIdResolver? = null,
    /** [LyricsDns] in the app; tests pass [Dns.SYSTEM] so they never reach Cloudflare. */
    lyricsDns: Dns = LyricsDns(),
) : LyricsSource {

    override val id = SOURCE_ID
    override val displayName = DISPLAY_NAME
    override val onDemandOnly = true

    /** Thrown while the skip window is open: the request wasn't sent. */
    class SkippedException : IOException("AMLL skipped: the service keeps failing or rate-limiting")

    private val userAgent = "Stash/$appVersionName (Android)"
    private val interactiveHttp = client.newBuilder().dns(lyricsDns).callTimeout(4, TimeUnit.SECONDS).build()
    private val backgroundHttp = client.newBuilder().dns(lyricsDns).callTimeout(10, TimeUnit.SECONDS).build()

    private var skipUntilMs = 0L

    override suspend fun resolve(query: LyricsQuery): LyricsResult? = withContext(Dispatchers.IO) {
        if (skipWindowOpen()) throw SkippedException()
        val deadline = clock.now() + if (query.interactive) INTERACTIVE_BUDGET_MS else BACKGROUND_BUDGET_MS
        val tried = HashSet<Pair<String, String>>()
        for (step in idSteps(query)) {
            if (clock.now() >= deadline) break
            val (param, value) = step() ?: continue
            if (!tried.add(param to value)) continue
            Log.d(TAG, "amll lookup for \"${query.title}\" by $param")
            val result = getLyrics(mapOf(param to value), query.interactive)
            if (result != null) return@withContext result
            if (skipWindowOpen()) return@withContext null
        }
        if (clock.now() >= deadline) return@withContext null
        searchThenGet(query)
    }

    /** `/v1/lyrics/get` parameter name + value, in the order they are tried; null = nothing to ask by. */
    private fun idSteps(query: LyricsQuery): List<suspend () -> Pair<String, String>?> = listOf(
        { query.spotifyTrackId?.takeIf { it.isNotBlank() }?.let { "spotifyId" to it } },
        { appleMusicId(query)?.let { "appleMusicId" to it } },
        { isrc(query)?.let { "isrc" to it } },
    )

    private suspend fun appleMusicId(query: LyricsQuery): String? {
        query.appleMusicId?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }?.let { return it }
        val resolver = appleMusicIds ?: return null
        return if (query.searchForIds) resolver.resolve(query) else resolver.cached(query)
    }

    private suspend fun isrc(query: LyricsQuery): String? {
        SpicyLyricsSource.normalizeIsrc(query.isrc)?.let { return it }
        if (!query.searchForIds) return null
        val resolver = isrcResolver ?: return null
        return try {
            SpicyLyricsSource.normalizeIsrc(resolver.resolve(query))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "ISRC search unavailable for \"${query.title}\": ${e.message}")
            null
        }
    }

    /** Title + artist search, then the best exact candidate fetched by its numeric id. */
    private fun searchThenGet(query: LyricsQuery): LyricsResult? {
        val title = query.title.trim().ifEmpty { return null }
        val artist = primaryArtist(query.artist).ifEmpty { return null }
        val root = requestJson(
            "v1/lyrics/search",
            mapOf("musicName" to title, "artistName" to artist, "pageSize" to "20"),
            query.interactive,
        ) ?: return null
        val items = root.optJSONObject("data")?.optJSONArray("items") ?: return null
        val wantTitle = norm(title)
        val wantArtists = artistTokens(query.artist).map(::norm).filter { it.isNotEmpty() }.toSet()
        if (wantTitle.isEmpty() || wantArtists.isEmpty()) return null
        val wantAlbum = query.album?.let(::norm)?.takeIf { it.isNotEmpty() }

        // Results come relevance-first, then newest: the first exact match is kept, an album match beats it.
        var best: Long? = null
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val itemId = item.optLong("id", 0L).takeIf { it > 0L } ?: continue
            val titles = item.strings("musicNames").map(::norm)
            val artists = item.strings("artistNames").map(::norm)
            if (wantTitle !in titles || artists.none { it in wantArtists }) continue
            if (wantAlbum != null && item.strings("albumNames").map(::norm).any { it == wantAlbum }) {
                best = itemId
                break
            }
            if (best == null) best = itemId
        }
        val chosen = best ?: return null
        Log.d(TAG, "amll search for \"${query.title}\" -> id $chosen")
        return getLyrics(mapOf("id" to chosen.toString()), query.interactive)
    }

    private fun getLyrics(params: Map<String, String>, interactive: Boolean): LyricsResult? {
        val root = requestJson("v1/lyrics/get", params, interactive) ?: return null
        return runCatching { parse(root) }
            .onFailure { Log.w(TAG, "amll response didn't parse", it) }
            .getOrNull()
    }

    /** The parsed JSON body of a 200 with `status` 200, null on a miss; throws on a 429 or a failure worth pausing for. */
    private fun requestJson(path: String, params: Map<String, String>, interactive: Boolean): JSONObject? {
        val body = try {
            fetch(path, params, interactive)
        } catch (e: AppleTtmlLyricsSource.HttpStatusException) {
            throw e
        } catch (e: IOException) {
            Log.d(TAG, "amll transport failure: ${e.message}")
            openSkipWindow("transport failure")
            null
        }
        if (body == null) return null
        val root = try {
            JSONObject(body)
        } catch (e: JSONException) {
            openSkipWindow("a 200 that isn't JSON (${body.length} chars)")
            return null
        }
        return root.takeIf { it.optInt("status", 200) == 200 }
    }

    /** Body on 200, null on 404/400, throws on a 429 or another failure. */
    private fun fetch(path: String, params: Map<String, String>, interactive: Boolean): String? {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments(path)
            .apply { params.forEach { (k, v) -> addQueryParameter(k, v) } }
            .build()
        val request = Request.Builder().url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "application/json")
            .build()
        val http = if (interactive) interactiveHttp else backgroundHttp
        return http.newCall(request).execute().use { r ->
            when {
                r.code == 404 || r.code == 400 -> null
                r.code == 429 -> {
                    openSkipWindow("HTTP 429")
                    throw AppleTtmlLyricsSource.HttpStatusException(429, url.host)
                }
                !r.isSuccessful -> throw IOException("HTTP ${r.code} from ${url.host}")
                else -> r.body?.string()
            }
        }
    }

    private fun parse(root: JSONObject): LyricsResult? {
        val data = root.optJSONObject("data") ?: return null
        val ttml = data.str("lyrics") ?: return null
        val parsed = TtmlParser.parse(ttml)?.takeIf { it.lines.isNotEmpty() } ?: return null
        return LyricsResult(
            sourceId = id, plainText = parsed.toPlainText(), syncedLrc = parsed.toLrc(),
            instrumental = false, language = null,
            // The numeric lyric id: stable forever (the docs say a given id's lyrics never change).
            sourceLyricsId = data.opt("id")?.toString(),
            ttml = ttml, provider = DISPLAY_NAME,
        )
    }

    private fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key).ifBlank { null }

    private fun JSONObject.strings(key: String): List<String> {
        val a = optJSONArray(key) ?: return emptyList()
        return (0 until a.length()).mapNotNull { i -> a.optString(i).takeIf { it.isNotBlank() } }
    }

    @Synchronized
    private fun skipWindowOpen() = clock.now() < skipUntilMs

    @Synchronized
    private fun openSkipWindow(reason: String) {
        skipUntilMs = clock.now() + SKIP_WINDOW_MS
        Log.w(TAG, "Skipping AMLL for ${SKIP_WINDOW_MS / 60_000} min: $reason")
    }

    companion object {
        const val SOURCE_ID = "amll-ttml"
        const val DISPLAY_NAME = "AMLL TTML DB"
        const val DEFAULT_BASE_URL = "https://api.amll.dev"
        private const val TAG = "AmllLyricsSource"
        internal const val SKIP_WINDOW_MS = 10 * 60_000L
        private const val INTERACTIVE_BUDGET_MS = 6_000L
        private const val BACKGROUND_BUDGET_MS = 25_000L

        private val BRACKETS = Regex("""[(\[（【][^)\]）】]*[)\]）】]""")
        private val ARTIST_SPLIT = Regex("""\s*(?:,|&|;|\sx\s|\bfeat\.?|\bft\.?|\bfeaturing\b|\bwith\b)\s*""", RegexOption.IGNORE_CASE)

        /** Case-folded letters and digits only, bracketed parts ("(feat. X)", "[Remastered]") dropped. */
        internal fun norm(s: String): String = BRACKETS.replace(s.lowercase(), "").filter { it.isLetterOrDigit() }

        internal fun artistTokens(artist: String): List<String> =
            artist.split(ARTIST_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }

        internal fun primaryArtist(artist: String): String = artistTokens(artist).firstOrNull().orEmpty()
    }
}
