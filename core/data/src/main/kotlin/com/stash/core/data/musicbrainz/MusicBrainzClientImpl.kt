package com.stash.core.data.musicbrainz

import com.stash.core.data.share.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InterruptedIOException
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

/**
 * Client-direct MusicBrainz client. No proxy: MusicBrainz rate-limits per IP
 * with no API key, so per-device residential IPs are naturally compliant. A
 * simple on-device gate keeps requests ~1s apart (their published limit).
 */
@Singleton
class MusicBrainzClientImpl @Inject constructor(
    okHttpClient: OkHttpClient,
) : MusicBrainzClient {
    // MusicBrainz answers in 1-7 s on a good day. A coroutine timeout cannot
    // interrupt a blocking call, so the bound lives on the call itself.
    private val http: OkHttpClient = okHttpClient.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    // The back cover lookup's calls: a search measured up to 8 s (2026-10-24), past [http]'s bound.
    private val lookupHttp: OkHttpClient = okHttpClient.newBuilder()
        .callTimeout(LOOKUP_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private val rateGate = Mutex()
    @Volatile private var lastCallMs = 0L

    /** Test seams: the server, the gap between calls, and the waits before asking a busy server again. */
    internal var base: String = BASE
    internal var minIntervalMs: Long = MIN_INTERVAL_MS
    internal var busyRetryMs: Long = BUSY_RETRY_MS
    internal var patientRetryMs: Long = PATIENT_RETRY_MS

    override suspend fun lookupUrlRels(mbid: String): JsonObject? = runCatching {
        get("artist/$mbid?inc=url-rels&fmt=json")
    }.getOrNull()

    override suspend fun searchByName(name: String): JsonObject? = runCatching {
        val query = URLEncoder.encode("artist:\"${escapeLucene(name)}\"", "UTF-8")
        val body = get("artist?query=$query&fmt=json") ?: return null
        val first = body["artists"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
        val score = first["score"]?.jsonPrimitive?.int ?: return null
        val type = first["type"]?.jsonPrimitive?.content
        if (score < 95 || type !in setOf("Person", "Group")) return null
        val mbid = first["id"]?.jsonPrimitive?.content ?: return null
        lookupUrlRels(mbid)
    }.getOrNull()

    /**
     * The search, else the ISRC's own page: a read of the database, not of the search servers, which
     * go down first (2026-11-30: searches timed out for hours while ISRC reads answered).
     */
    override suspend fun searchRecordingsByIsrc(isrc: String): JsonObject? = getOrNull(
        "recording?query=${URLEncoder.encode("isrc:${escapeLucene(isrc)}", "UTF-8")}&limit=$SEARCH_LIMIT&fmt=json",
        patient = true,
    ) ?: recordingsOnIsrcPage(isrc)

    /**
     * The recordings on an ISRC's page, each read with its releases: the page itself stopped naming
     * those, and answered a call that asked for them with a 400 (2027-01-01). A recording names at
     * most 25, so it only stands in, and is asked for albums alone: a title song's single could
     * otherwise pass for the album ("Help!"). An ISRC MusicBrainz doesn't know is a 404.
     */
    private suspend fun recordingsOnIsrcPage(isrc: String): JsonObject? {
        val page = getOrNull("isrc/${URLEncoder.encode(isrc, "UTF-8")}?fmt=json", patient = true, notFound = NO_RECORDINGS) ?: return null
        val ids = (page["recordings"] as? JsonArray).orEmpty().mapNotNull { ((it as? JsonObject)?.get("id") as? JsonPrimitive)?.content }
        val recordings = ids.take(ISRC_RECORDINGS).map { id ->
            getOrNull("recording/$id?inc=releases+release-groups&type=album&status=official&fmt=json", patient = true) ?: return null
        }
        return JsonObject(mapOf("recordings" to JsonArray(recordings)))
    }

    override suspend fun searchReleaseGroups(artist: String, album: String): JsonObject? {
        val query = "releasegroup:\"${escapeLucene(album)}\" AND artist:\"${escapeLucene(artist)}\""
        return getOrNull("release-group?query=${URLEncoder.encode(query, "UTF-8")}&limit=$SEARCH_LIMIT&fmt=json", patient = true)
    }

    override suspend fun searchReleases(artist: String, album: String): JsonObject? {
        val query = "release:\"${escapeLucene(album)}\" AND artist:\"${escapeLucene(artist)}\""
        return getOrNull("release?query=${URLEncoder.encode(query, "UTF-8")}&limit=$SEARCH_LIMIT&fmt=json", patient = true)
    }

    override suspend fun searchReleaseGroupsByWords(artist: String, album: String): JsonObject? {
        val words = album.split(NOT_WORD).filter { it.isNotBlank() }.joinToString(" ") { escapeLucene(it.lowercase()) }
        if (words.isEmpty()) return NO_GROUPS
        val query = "releasegroup:($words) AND artist:\"${escapeLucene(artist)}\""
        return getOrNull("release-group?query=${URLEncoder.encode(query, "UTF-8")}&limit=$SEARCH_LIMIT&fmt=json", patient = true)
    }

    override suspend fun searchRecordingsOnAlbum(song: String, album: String): JsonObject? {
        val query = "recording:\"${escapeLucene(song)}\" AND release:\"${escapeLucene(album)}\""
        return getOrNull("recording?query=${URLEncoder.encode(query, "UTF-8")}&limit=$SEARCH_LIMIT&fmt=json", patient = true)
    }

    override suspend fun browseReleases(releaseGroupId: String): JsonObject? =
        getOrNull("release?release-group=$releaseGroupId&status=official&inc=media+url-rels&limit=100&fmt=json", patient = true)

    override suspend fun releaseGroupUrlRels(releaseGroupId: String): JsonObject? =
        getOrNull("release-group/$releaseGroupId?inc=url-rels&fmt=json", patient = true)

    override suspend fun releaseUrlRels(releaseId: String): JsonObject? =
        getOrNull("release/$releaseId?inc=url-rels&fmt=json")

    override suspend fun searchArtists(name: String): JsonObject? =
        getOrNull("artist?query=${URLEncoder.encode("artist:\"${escapeLucene(name)}\"", "UTF-8")}&limit=5&fmt=json")

    override suspend fun artistRels(mbid: String): JsonObject? =
        getOrNull("artist/$mbid?inc=artist-rels&fmt=json")

    override suspend fun searchRecordings(query: String, limit: Int): JsonObject? =
        getOrNull("recording?query=${URLEncoder.encode(query, "UTF-8")}&limit=$limit&fmt=json")

    /**
     * GET [path], null on failure; [notFound] is the answer to a 404, when that is one.
     *
     * - A busy server ([BUSY]: over its rate limit, for this address or for everyone's calls
     *   together) is asked again. MusicBrainz's own advice while its servers are overloaded (its
     *   forum, 2026-12-07) is to ask again, at least a second apart, until the answer comes. It
     *   answers in short bursts then: two calls, about five turned away, two more, over and over
     *   (2027-01-01, 7 of 25 calls 1.2 s apart). Waits that grow (2, 4, 6, 8 s, as they were) stepped
     *   over the bursts: one call in ten got no answer, one album in three, at four calls each. So a
     *   [patient] call, for an album's back cover, looked up in the background, asks steadily, up to
     *   [PATIENT_TRIES] times ([patientWaitMs]); one for a mix or an artist's family, which someone
     *   waits on, [QUICK_TRIES], [busyRetryMs] apart.
     * - A patient call that times out is made once more: a search that hangs often answers the next
     *   time (2026-11-30). Not more, since each costs [LOOKUP_TIMEOUT_SECONDS]. No connection at
     *   all (offline) fails at once.
     * - The wait is outside the gate, so other lookups go on meanwhile.
     * - The call cancels with its caller ([await]): the lookup is cancelled on every skip to another
     *   album, and a blocking call would hold a thread until it timed out.
     * - A cancellation is rethrown, never read as a failure, which would hold the album back.
     */
    private suspend fun getOrNull(path: String, patient: Boolean = false, notFound: JsonObject? = null): JsonObject? {
        val tries = if (patient) PATIENT_TRIES else QUICK_TRIES
        var timeouts = if (patient) TIMEOUT_RETRIES else 0
        for (attempt in 1..tries) {
            throttle()
            val req = Request.Builder().url("$base$path").header("User-Agent", USER_AGENT).build()
            try {
                val (code, body) = lookupHttp.newCall(req).await { code, body -> code to body }
                when {
                    code == 404 && notFound != null -> return notFound
                    code !in BUSY && code !in 200..299 -> return null
                    code in 200..299 -> return runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: InterruptedIOException) {
                if (timeouts-- == 0) return null
            } catch (e: Exception) {
                return null
            }
            if (attempt < tries) delay(if (patient) patientWaitMs() else busyRetryMs)
        }
        return null
    }

    /**
     * A patient call's wait at a busy server: a little over the second MusicBrainz asks for, plus up to half of it at
     * random, so the phones a spike turned away don't all come back at the same moment.
     */
    private fun patientWaitMs(): Long = patientRetryMs + Random.nextLong(patientRetryMs / 2 + 1)

    /** GET [path] under the MB base with our UA + rate gate; null on non-2xx. */
    private suspend fun get(path: String): JsonObject? {
        throttle()
        val req = Request.Builder()
            .url("$base$path")
            .header("User-Agent", USER_AGENT)
            .build()
        return withContext(Dispatchers.IO) {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()?.let { json.parseToJsonElement(it).jsonObject }
            }
        }
    }

    /** Serialize + space calls ≥ MIN_INTERVAL_MS apart. */
    private suspend fun throttle() = rateGate.withLock {
        val wait = minIntervalMs - (System.currentTimeMillis() - lastCallMs)
        if (wait > 0) delay(wait)
        lastCallMs = System.currentTimeMillis()
    }

    private companion object {
        const val BASE = "https://musicbrainz.org/ws/2/"
        private const val CALL_TIMEOUT_SECONDS = 5L
        private const val LOOKUP_TIMEOUT_SECONDS = 15L

        /** Tries at a busy server when someone waits: 4 s between them all. */
        const val QUICK_TRIES = 3

        /** And in the background: about half a minute. */
        const val PATIENT_TRIES = 20

        /** The wait before asking a busy server again, when someone waits. */
        const val BUSY_RETRY_MS = 2_000L

        /** And in the background: 1.2 to 1.8 s. */
        const val PATIENT_RETRY_MS = 1_200L

        /** Times a patient call that timed out is made again. */
        const val TIMEOUT_RETRIES = 1

        /** Over the rate limit, or a gateway with no server free. */
        val BUSY = setOf(429, 502, 503, 504)

        /** Recordings read off an ISRC's page: nearly always there is one. */
        const val ISRC_RECORDINGS = 3

        /** The answer for an ISRC MusicBrainz has no recording of, as its search gives it. */
        val NO_RECORDINGS = JsonObject(mapOf("recordings" to JsonArray(emptyList())))

        val NO_GROUPS = JsonObject(mapOf("release-groups" to JsonArray(emptyList())))

        val NOT_WORD = Regex("""[^\p{L}\p{N}]+""")

        const val USER_AGENT = "Stash/1.0 ( https://github.com/rawnaldclark/Stash )"

        /**
         * Between any two calls. MusicBrainz allows one a second per address, and turns every call away while the rate is
         * over that, so at exactly a second, several lookups side by side got nothing for 15 minutes (2027-01-01).
         */
        const val MIN_INTERVAL_MS = 1_200L

        /**
         * Results per search. An album named like its artist is crowded: "The Beatles" by The Beatles
         * ranks the White Album 14th, behind a dozen one-release compilations all scored 100.
         */
        const val SEARCH_LIMIT = 50
    }
}
