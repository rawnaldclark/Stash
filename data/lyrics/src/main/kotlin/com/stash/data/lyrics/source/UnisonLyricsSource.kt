package com.stash.data.lyrics.source

import android.util.Log
import com.stash.core.common.Clock
import com.stash.core.common.SystemClock
import com.stash.data.lyrics.parser.LrcParser
import com.stash.data.lyrics.parser.TtmlParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Unison (unison.betterlyrics.org, docs: docs.betterlyrics.org/unison): Better Lyrics' community-synced lyrics.
 * `GET /lyrics` answers `{ success, data }`; `data.format` is `ttml` (word- or line-synced), `lrc` or `plain`.
 * Plain is a miss, for the same reason as Spicy's static lyrics: taking it would stop the walk before LRCLIB and KuGou.
 *
 * One lookup per id, in this order, the first hit wins: Spotify id, Apple Music id, Tidal id, ISRC, YouTube video id,
 * then title + artist (+ duration). Unison has its own fallback order when several are sent at once, so each
 * request carries ONE id and the order here is the order that counts. Ids come from the query; the Apple Music id
 * and the ISRC are looked up like [SpicyLyricsSource] does (cached in a first lookup, searched in an upgrade pass).
 *
 * Attribution (Unison's terms): every hit carries `submitter.displayName` + `submitter.keyId`, stored as
 * [LyricsCredits.uploaderName] / [LyricsCredits.uploaderUrl]; the song page link is built from the stored
 * [LyricsResult.sourceLyricsId] (the video id) with [songUrl]. The UI shows
 * "Lyrics from Unison · Submitted by <name>", both linked.
 *
 * [onDemandOnly], like Spicy: asked for a track being played or just downloaded, and by the word-synced upgrades.
 *
 * Failures: 404/400 are plain misses. 503 (BiniLink still matching a new id) is retried a couple of times in a
 * background lookup and is a miss in an interactive one. A 429, 401/403, any other failed status, a transport
 * failure or a 200 that isn't JSON opens a [SKIP_WINDOW_MS] window; a 429 and an open window THROW, as in Spicy.
 */
class UnisonLyricsSource(
    client: OkHttpClient,
    appVersionName: String,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val clock: Clock = SystemClock(),
    /** lrc.red's title/artist -> ISRC search, only used in an upgrade pass ([LyricsQuery.searchForIds]). */
    private val isrcResolver: IsrcResolver? = null,
    /** iTunes title/artist -> Apple Music id, shared with [AppleTtmlLyricsSource] and Spicy. */
    private val appleMusicIds: AppleMusicIdResolver? = null,
    /** [LyricsDns] in the app; tests pass [Dns.SYSTEM] so they never reach Cloudflare. */
    lyricsDns: Dns = LyricsDns(),
) : LyricsSource {

    override val id = SOURCE_ID
    override val displayName = DISPLAY_NAME
    override val onDemandOnly = true

    /** Thrown while the skip window is open: the request wasn't sent. */
    class SkippedException : IOException("Unison skipped: the service keeps failing or rate-limiting")

    private sealed interface Reply {
        class Body(val text: String) : Reply
        object Miss : Reply
        class Pending(val retryAfterMs: Long) : Reply
    }

    private val userAgent = "Stash/$appVersionName (Android)"
    private val interactiveHttp = client.newBuilder().dns(lyricsDns).callTimeout(4, TimeUnit.SECONDS).build()
    private val backgroundHttp = client.newBuilder().dns(lyricsDns).callTimeout(10, TimeUnit.SECONDS).build()

    private var skipUntilMs = 0L

    override suspend fun resolve(query: LyricsQuery): LyricsResult? = withContext(Dispatchers.IO) {
        if (skipWindowOpen()) throw SkippedException()
        // Up to six requests for a song nobody has: a budget, so this never holds LRCLIB back for long.
        val deadline = clock.now() + if (query.interactive) INTERACTIVE_BUDGET_MS else BACKGROUND_BUDGET_MS
        val tried = HashSet<Map<String, String>>()
        for (step in lookupSteps(query)) {
            if (clock.now() >= deadline) {
                Log.d(TAG, "unison out of time for \"${query.title}\"")
                break
            }
            val (by, params) = step() ?: continue
            if (!tried.add(params)) continue
            Log.d(TAG, "unison lookup for \"${query.title}\" by $by")
            val result = lookup(params, query.interactive)
            if (result != null) {
                Log.d(TAG, "unison $by (\"${query.title}\") -> ${if (result.ttml != null) "word" else "line"}")
                return@withContext result
            }
            if (skipWindowOpen()) break // that request tripped the window: don't send the rest
        }
        null
    }

    /**
     * The lookups in the order they are tried, each built only when its turn comes (the Apple Music id and the
     * ISRC may cost a request). A step with nothing to ask by returns null and is passed over.
     */
    private fun lookupSteps(query: LyricsQuery): List<suspend () -> Pair<String, Map<String, String>>?> = listOf(
        { query.spotifyTrackId?.takeIf { it.isNotBlank() }?.let { "spotify id" to mapOf("spotify" to it) } },
        { appleMusicId(query)?.let { "apple music id" to mapOf("apple_music" to it) } },
        { query.tidalTrackId?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }?.let { "tidal id" to mapOf("tidal" to it) } },
        { isrc(query)?.let { "isrc" to mapOf("isrc" to it) } },
        { query.youtubeVideoId?.takeIf { it.isNotBlank() }?.let { "youtube id" to mapOf("v" to it) } },
        { searchParams(query)?.let { "title and artist" to it } },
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

    /** `song` + the main artist (Unison needs only one credited name to match) + the duration in seconds. */
    private fun searchParams(query: LyricsQuery): Map<String, String>? {
        val song = query.title.trim().ifEmpty { return null }
        val artist = primaryArtist(query.artist).ifEmpty { return null }
        return buildMap {
            put("song", song)
            put("artist", artist)
            query.durationMs?.takeIf { it > 0 }?.let { put("duration", (it / 1000).toString()) }
        }
    }

    private suspend fun lookup(params: Map<String, String>, interactive: Boolean): LyricsResult? {
        val body = try {
            fetch(params, interactive)
        } catch (e: AppleTtmlLyricsSource.HttpStatusException) {
            throw e // a 429: the window is open already, and an upgrade pass must hear about it
        } catch (e: IOException) {
            Log.d(TAG, "unison transport failure: ${e.message}")
            openSkipWindow("transport failure")
            null
        }
        if (body == null) return null

        // Not JSON at all: the host (or something in front of it) is in trouble, not the song.
        val root = try {
            JSONObject(body)
        } catch (e: JSONException) {
            openSkipWindow("a 200 that isn't JSON (${body.length} chars)")
            return null
        }
        return runCatching { parse(root) }
            .onFailure { Log.w(TAG, "unison response didn't parse", it) }
            .getOrNull()
    }

    /** Body on 200, null on a miss; retries a 503 "still matching" a couple of times in a background lookup. */
    private suspend fun fetch(params: Map<String, String>, interactive: Boolean): String? {
        var retries = if (interactive) 0 else MAX_PENDING_RETRIES
        while (true) {
            when (val reply = fetchOnce(params, interactive)) {
                is Reply.Body -> return reply.text
                Reply.Miss -> return null
                is Reply.Pending -> {
                    if (retries-- <= 0) return null
                    delay(reply.retryAfterMs)
                }
            }
        }
    }

    private fun fetchOnce(params: Map<String, String>, interactive: Boolean): Reply {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("lyrics")
            .apply { params.forEach { (k, v) -> addQueryParameter(k, v) } }
            .build()
        val request = Request.Builder().url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "application/json")
            .build()
        val http = if (interactive) interactiveHttp else backgroundHttp
        return http.newCall(request).execute().use { r ->
            when {
                r.code == 404 || r.code == 400 -> Reply.Miss
                r.code == 503 -> {
                    val secs = r.header("Retry-After")?.trim()?.toLongOrNull() ?: 1L
                    Reply.Pending((secs * 1000).coerceIn(500L, MAX_RETRY_WAIT_MS))
                }
                r.code == 429 -> {
                    openSkipWindow("HTTP 429")
                    throw AppleTtmlLyricsSource.HttpStatusException(429, url.host)
                }
                r.code == 401 || r.code == 403 -> {
                    openSkipWindow("HTTP ${r.code}")
                    Reply.Miss
                }
                !r.isSuccessful -> throw IOException("HTTP ${r.code} from ${url.host}")
                else -> r.body?.string()?.let { Reply.Body(it) } ?: Reply.Miss
            }
        }
    }

    private fun parse(root: JSONObject): LyricsResult? {
        if (!root.optBoolean("success", false)) return null
        val data = root.optJSONObject("data") ?: return null
        if (data.optBoolean("hidden", false)) return null // pulled by Unison's moderation
        // No video id, no song page to link: the credit can't be shown, so the lyrics aren't taken.
        val videoId = data.str("videoId") ?: return null
        val lyrics = data.str("lyrics") ?: return null
        val language = data.str("language")
        val credits = credits(data)
        return when (data.str("format")?.lowercase(Locale.ROOT)) {
            "ttml" -> {
                val parsed = TtmlParser.parse(lyrics)?.takeIf { it.lines.isNotEmpty() } ?: return null
                // Line-synced TTML is no word timing: kept as LRC so it isn't mistaken for a word-synced upgrade.
                val wordSynced = data.str("syncType")?.lowercase(Locale.ROOT) != "linesync"
                LyricsResult(
                    sourceId = id, plainText = parsed.toPlainText(), syncedLrc = parsed.toLrc(),
                    instrumental = false, language = language, sourceLyricsId = videoId,
                    ttml = lyrics.takeIf { wordSynced }, credits = credits, provider = DISPLAY_NAME,
                )
            }
            "lrc" -> {
                val lines = LrcParser.parse(lyrics).filter { it.text.isNotBlank() }
                if (lines.isEmpty()) return null
                LyricsResult(
                    sourceId = id, plainText = lines.joinToString("\n") { it.text.trim() }, syncedLrc = lyrics,
                    instrumental = false, language = language, sourceLyricsId = videoId,
                    credits = credits, provider = DISPLAY_NAME,
                )
            }
            // "plain" and anything new: a miss, so the sources after this one get their turn.
            else -> null
        }
    }

    /** The submitter, from `submitter.displayName` / `submitter.keyId`; null if the response names no one. */
    private fun credits(data: JSONObject): LyricsCredits? {
        val submitter = data.optJSONObject("submitter") ?: return null
        val name = submitter.str("displayName") ?: return null
        val keyId = submitter.str("keyId")
        return LyricsCredits(
            uploaderName = name, uploaderUrl = keyId?.let { "$SITE_URL/curator/${enc(it)}" },
            makerName = null, makerUrl = null,
        )
    }

    private fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key).ifBlank { null }

    @Synchronized
    private fun skipWindowOpen() = clock.now() < skipUntilMs

    @Synchronized
    private fun openSkipWindow(reason: String) {
        skipUntilMs = clock.now() + SKIP_WINDOW_MS
        Log.w(TAG, "Skipping Unison for ${SKIP_WINDOW_MS / 60_000} min: $reason")
    }

    companion object {
        const val SOURCE_ID = "unison"
        /** Also the provider named in the credit ("Lyrics from Unison"). */
        const val DISPLAY_NAME = "Unison"
        const val DEFAULT_BASE_URL = "https://unison.betterlyrics.org"
        const val SITE_URL = "https://unison.betterlyrics.org"
        private const val TAG = "UnisonLyricsSource"
        internal const val SKIP_WINDOW_MS = 10 * 60_000L
        private const val INTERACTIVE_BUDGET_MS = 6_000L
        private const val BACKGROUND_BUDGET_MS = 25_000L
        private const val MAX_PENDING_RETRIES = 2
        private const val MAX_RETRY_WAIT_MS = 3_000L

        /** The credit's "Lyrics from Unison" link: the song's page, from the stored video id. Null without one. */
        fun songUrl(videoId: String?): String? =
            videoId?.takeIf { it.isNotBlank() }?.let { "$SITE_URL/song/${enc(it)}" }

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

        private val ARTIST_SPLIT = Regex("""\s*(?:,|&|;|\sx\s|\bfeat\.?|\bft\.?|\bfeaturing\b|\bwith\b)\s*""", RegexOption.IGNORE_CASE)

        /** "Justice, Connan Mockasin" / "A feat. B" -> "Justice" / "A". */
        internal fun primaryArtist(artist: String): String =
            artist.split(ARTIST_SPLIT).firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }
}
