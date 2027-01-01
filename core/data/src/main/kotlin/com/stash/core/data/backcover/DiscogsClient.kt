package com.stash.core.data.backcover

import android.graphics.BitmapFactory
import com.stash.core.data.share.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One image of a Discogs release, in the order its editors gave them: [url] is the full image
 * (600px at most), [thumb] its 150px thumbnail, [width] by [height] the full image's size. Discogs
 * types an image only "primary" or "secondary", and the front is often listed as secondary (6 of
 * 30 masters, 2026-10-24), so the type isn't kept: the first image is the front.
 */
data class DiscogsImage(val url: String, val thumb: String?, val width: Int, val height: Int)

/**
 * A Discogs release: its images, its formats ([formats] the names, "Vinyl", "CD", "File"; [formatText]
 * the free text editors add, where "Gatefold" is noted, when it is), and its page on discogs.com,
 * which the API terms want linked beside its images.
 */
data class DiscogsRelease(
    val id: Long,
    val images: List<DiscogsImage>,
    val formats: List<String>,
    val formatText: String,
    val page: String?,
    /** The master it is a version of; null for a release on its own. */
    val masterId: Long? = null,
)

/** One version (release) of a Discogs master, from its versions list. */
data class DiscogsVersion(val id: Long, val formats: List<String>, val accepted: Boolean, val inCollection: Int)

/**
 * One album a Discogs search found: a master, or a release on its own or of [masterId]. [title] is
 * the artist's name and the album's in one, "Redshape - Square".
 */
data class DiscogsHit(val id: Long, val isMaster: Boolean, val masterId: Long?, val title: String)

/** A decoded image as ARGB pixels, row by row. */
class Pixels(val width: Int, val height: Int, val argb: IntArray)

/**
 * Where a lookup is signed before Discogs is asked: Stash's own server (infra/discogs-proxy), which
 * holds the key's secret. Since 2026-12-01 Discogs refuses every call without a key, and a secret
 * inside the app could be read by anyone. Blank in a build without a server: Discogs isn't asked at
 * all.
 */
data class DiscogsServer(val url: String)

/**
 * Discogs turned Stash away: no server to sign with, or a key it doesn't take (a 401 or 403).
 * Not a bad moment, so asking again soon is no use.
 */
class DiscogsRefused : Exception()

/**
 * Discogs' database (api.discogs.com), each call signed by [DiscogsServer]. The image URLs on
 * i.discogs.com need no key. The lookup reaches Discogs through MusicBrainz's links where there are
 * any: a release group's to its Discogs master, else a release's to its Discogs release. Without
 * one, by [search].
 *
 * [search], [versions] and [release] throw [DiscogsRefused].
 */
interface DiscogsClient {
    /**
     * The albums by [artist] titled like [title], best first; empty when there are none, or while
     * the server doesn't sign searches. Null on failure.
     */
    suspend fun search(artist: String, title: String): List<DiscogsHit>? = emptyList()

    /** The first 100 versions of a master in [format] ("Vinyl", "CD"); empty when it has none, null on failure. */
    suspend fun versions(masterId: Long, format: String): List<DiscogsVersion>?

    /** A release; null when Discogs has none, or on failure. */
    suspend fun release(id: Long): DiscogsRelease?

    /** An image (a 150px thumbnail) decoded; null on failure. */
    suspend fun pixels(url: String): Pixels?
}

@Singleton
class DiscogsClientImpl @Inject constructor(
    okHttpClient: OkHttpClient,
    private val server: DiscogsServer,
) : DiscogsClient {
    private val http: OkHttpClient = okHttpClient.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    /** A signature is good for its one address, so a redirect isn't followed with it. */
    private val signedHttp: OkHttpClient = http.newBuilder().followRedirects(false).build()

    private val json = Json { ignoreUnknownKeys = true }
    private val rateGate = Mutex()
    @Volatile private var lastCallMs = 0L

    /** Test seams: Discogs, and the gap between calls. */
    internal var discogs: String = DISCOGS
    internal var minIntervalMs: Long = MIN_INTERVAL_MS

    override suspend fun search(artist: String, title: String): List<DiscogsHit>? =
        api("search?artist=${encode(artist)}&title=${encode(title)}", unsigned = emptyList()) { body ->
            if (body == null) emptyList() else parseDiscogsSearch(body)
        }

    private fun encode(text: String): String = URLEncoder.encode(text, "UTF-8")

    override suspend fun versions(masterId: Long, format: String): List<DiscogsVersion>? =
        api("masters/$masterId/versions?format=$format") { body ->
            if (body == null) emptyList() else parseDiscogsVersions(body)
        }

    override suspend fun release(id: Long): DiscogsRelease? =
        api("releases/$id") { body -> body?.let(::parseDiscogsRelease) }

    /**
     * Has [path] signed, GETs it from Discogs and [read]s its body (null on a 404). Null on any other
     * failure: a 429 (over the per-IP limit) or a 503 fails this lookup softly, to be tried again
     * after the repository's backoff, rather than waiting out Discogs' minute here. A 401 or 403,
     * from either, is thrown as [DiscogsRefused]. The call cancels with its caller ([await]); a
     * cancellation is rethrown. [unsigned] is the answer when the server knows no such lookup.
     */
    private suspend fun <T> api(path: String, unsigned: T? = null, read: (JsonObject?) -> T?): T? = try {
        if (server.url.isBlank()) throw DiscogsRefused()
        throttle()
        signed(path)?.let { req ->
            signedHttp.newCall(req).await { code, body ->
                when {
                    code == 401 || code == 403 -> throw DiscogsRefused()
                    code == 404 -> read(null)
                    code !in 200..299 -> null
                    else -> read(json.parseToJsonElement(body).jsonObject)
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: DiscogsRefused) {
        throw e
    } catch (e: NoSuchLookup) {
        unsigned
    } catch (e: Exception) {
        null
    }

    /** The server doesn't sign this lookup (a 404). */
    private class NoSuchLookup : Exception()

    /** The request for [path], as the server signed it; null when it couldn't, or for an address that isn't Discogs'. */
    private suspend fun signed(path: String): Request? {
        val ask = Request.Builder().url("${server.url.trimEnd('/')}/sign/$path").header("User-Agent", USER_AGENT).build()
        val answer = http.newCall(ask).await { code, body ->
            when {
                code == 401 || code == 403 -> throw DiscogsRefused()
                code == 404 -> throw NoSuchLookup()
                code !in 200..299 -> null
                else -> json.parseToJsonElement(body).jsonObject
            }
        } ?: return null
        val url = answer.string("url")?.takeIf { it.startsWith(discogs) } ?: return null
        val authorization = answer.string("authorization") ?: return null
        return Request.Builder().url(url).header("User-Agent", USER_AGENT).header("Authorization", authorization).build()
    }

    /** The image CDN isn't the API: its calls aren't counted against the rate limit, nor gated. */
    override suspend fun pixels(url: String): Pixels? = try {
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        val bytes = http.newCall(req).awaitBytes()
        bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.let { bitmap ->
            val argb = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            Pixels(bitmap.width, bitmap.height, argb).also { bitmap.recycle() }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private suspend fun Call.awaitBytes(): ByteArray? =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { cancel() }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) =
                    cont.resumeWith(Result.failure(e))

                override fun onResponse(call: Call, response: Response) =
                    cont.resumeWith(runCatching { response.use { if (it.isSuccessful) it.body?.bytes() else null } })
            })
        }

    /** Serializes API calls and spaces them [minIntervalMs] apart. */
    private suspend fun throttle() = rateGate.withLock {
        val wait = minIntervalMs - (System.currentTimeMillis() - lastCallMs)
        if (wait > 0) delay(wait)
        lastCallMs = System.currentTimeMillis()
    }

    private companion object {
        const val CALL_TIMEOUT_SECONDS = 10L
        const val USER_AGENT = "Stash/1.0 ( https://github.com/rawnaldclark/Stash )"

        const val DISCOGS = "https://api.discogs.com/"

        /** Discogs allows 60 calls a minute, counted by IP (2026-12-27): a home's phones share them. */
        const val MIN_INTERVAL_MS = 2_500L
    }
}

private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.content

/** A release's images, formats and page; an image without a URL is skipped. */
internal fun parseDiscogsRelease(body: JsonObject): DiscogsRelease? {
    val id = (body["id"] as? JsonPrimitive)?.longOrNull ?: return null
    val images = (body["images"] as? JsonArray).orEmpty().mapNotNull { el ->
        val img = el as? JsonObject ?: return@mapNotNull null
        val url = img.string("uri")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        DiscogsImage(
            url = url.replaceFirst("http://", "https://"),
            thumb = img.string("uri150")?.takeIf { it.isNotBlank() }?.replaceFirst("http://", "https://"),
            width = img["width"]?.jsonPrimitive?.intOrNull ?: 0,
            height = img["height"]?.jsonPrimitive?.intOrNull ?: 0,
        )
    }
    val formats = (body["formats"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    return DiscogsRelease(
        id = id,
        images = images,
        formats = formats.mapNotNull { it.string("name") },
        formatText = formats.mapNotNull { it.string("text") }.joinToString(", "),
        page = body.string("uri")?.takeIf { it.startsWith("https://www.discogs.com/") },
        masterId = (body["master_id"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 },
    )
}

/** A search's albums, in Discogs' order; what isn't a master or a release (an artist, a label) is left out. */
internal fun parseDiscogsSearch(body: JsonObject): List<DiscogsHit> =
    (body["results"] as? JsonArray).orEmpty().mapNotNull { el ->
        val hit = el as? JsonObject ?: return@mapNotNull null
        val type = hit.string("type")?.takeIf { it == "master" || it == "release" } ?: return@mapNotNull null
        DiscogsHit(
            id = (hit["id"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null,
            isMaster = type == "master",
            masterId = (hit["master_id"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 },
            title = hit.string("title") ?: return@mapNotNull null,
        )
    }

/** A master's versions list. */
internal fun parseDiscogsVersions(body: JsonObject): List<DiscogsVersion> =
    (body["versions"] as? JsonArray).orEmpty().mapNotNull { el ->
        val v = el as? JsonObject ?: return@mapNotNull null
        val id = (v["id"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
        val community = (v["stats"] as? JsonObject)?.get("community") as? JsonObject
        DiscogsVersion(
            id = id,
            formats = (v["major_formats"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
            accepted = v.string("status") == "Accepted",
            inCollection = community?.get("in_collection")?.jsonPrimitive?.intOrNull ?: 0,
        )
    }
