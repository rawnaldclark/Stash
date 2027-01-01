package com.stash.core.data.link

import android.util.Log
import com.stash.core.data.weblink.handoff.WireSong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** A public Deezer playlist, album or song, read whole. [partial]: Deezer stopped answering before the last song. */
data class DeezerList(
    val title: String,
    /** Who made the playlist, the album's artist, the song's artist. */
    val byline: String?,
    val coverUrl: String?,
    val songs: List<WireSong>,
    val partial: Boolean = false,
)

/**
 * Reads what a pasted Deezer link names, from Deezer's open catalog API (`api.deezer.com`): no key and no login, so only
 * what is public there. Songs carry their ISRC, which is how the importer and the lossless sources know them exactly.
 *
 * Every answer comes with HTTP 200, a refusal too: `{"error":{"type":…,"message":…,"code":…}}`.
 */
@Singleton
class DeezerLinkClient @Inject constructor(private val okHttpClient: OkHttpClient) {

    /** Test seams. */
    internal var baseUrl: HttpUrl = "https://api.deezer.com/".toHttpUrl()
    internal var busyWaitMs: Long = 1_500L

    sealed interface Fetch<out T> {
        data class Ok<T>(val value: T) : Fetch<T>

        /** No such thing on Deezer, or a private one. */
        data object NotFound : Fetch<Nothing>

        /** Offline, a timeout, or Deezer is busy: trying again later may work. */
        data object Unavailable : Fetch<Nothing>
    }

    suspend fun playlist(id: String): Fetch<DeezerList> = list("playlist", id) { head, songs, partial ->
        DeezerList(
            title = head.str("title") ?: "Deezer playlist",
            byline = head.obj("creator")?.str("name"),
            coverUrl = head.picture("picture"),
            songs = songs.mapNotNull { it.wire() },
            partial = partial,
        )
    }

    suspend fun album(id: String): Fetch<DeezerList> = list("album", id) { head, songs, partial ->
        val title = head.str("title") ?: return@list null
        val cover = head.picture("cover")
        DeezerList(
            title = title,
            byline = head.obj("artist")?.str("name"),
            coverUrl = cover,
            songs = songs.mapNotNull { it.wire(album = title, cover = cover) },
            partial = partial,
        )
    }

    suspend fun track(id: String): Fetch<DeezerList> = when (val r = get(url("track", id))) {
        is Fetch.Ok -> r.value.wire()?.let { song ->
            Fetch.Ok(DeezerList(song.title, song.artist, song.artwork.firstOrNull(), listOf(song)))
        } ?: Fetch.NotFound
        Fetch.NotFound -> Fetch.NotFound
        Fetch.Unavailable -> Fetch.Unavailable
    }

    /**
     * Where a `link.deezer.com` short link (what Deezer's app shares) leads: the `deezer.com` link it redirects to, or the
     * first one named in the page it lands on. Null when neither is there.
     */
    suspend fun resolveShortLink(url: String): MusicLink? = withContext(Dispatchers.IO) {
        try {
            okHttpClient.newCall(Request.Builder().url(url).header("User-Agent", USER_AGENT).build()).execute().use { response ->
                fun named(text: String) = MusicLinks.parse(text)?.takeIf {
                    it is MusicLink.DeezerPlaylist || it is MusicLink.DeezerAlbum || it is MusicLink.DeezerTrack
                }
                named(response.request.url.toString())
                    ?: PAGE_LINK.findAll(response.body?.string().orEmpty().take(MAX_PAGE)).firstNotNullOfOrNull { named(it.value) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "short link failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /** The head of [kind] [id], then its songs a page at a time. */
    private suspend fun list(
        kind: String,
        id: String,
        read: (head: JsonObject, songs: List<JsonObject>, partial: Boolean) -> DeezerList?,
    ): Fetch<DeezerList> {
        val head = when (val r = get(url(kind, id))) {
            is Fetch.Ok -> r.value
            Fetch.NotFound -> return Fetch.NotFound
            Fetch.Unavailable -> return Fetch.Unavailable
        }
        val songs = ArrayList<JsonObject>()
        // How many entries Deezer has listed so far, the ones left out included: where the next page starts.
        var index = 0
        var partial = false
        while (index < MAX_SONGS) {
            val page = when (val r = get(url(kind, id, "tracks").newBuilder().addQueryParameter("limit", "$PAGE").addQueryParameter("index", "$index").build())) {
                is Fetch.Ok -> r.value
                // Nothing read yet: a playlist whose songs can't be had is none at all.
                else -> if (index == 0) return Fetch.Unavailable else { partial = true; break }
            }
            val data = (page["data"] as? JsonArray).orEmpty()
            if (data.isEmpty()) break
            data.mapNotNullTo(songs) { it as? JsonObject }
            index += data.size
            val total = page.int("total")
            if (if (total != null) index >= total else page.str("next") == null) break
        }
        if (index >= MAX_SONGS) partial = true
        return read(head, songs, partial)?.let { Fetch.Ok(it) } ?: Fetch.NotFound
    }

    private fun url(vararg path: String): HttpUrl =
        baseUrl.newBuilder().apply { path.forEach { addPathSegment(it) } }.build()

    /** The JSON object at [url]; asked again a few times when Deezer says it is asked too often (50 questions in 5 seconds). */
    private suspend fun get(url: HttpUrl): Fetch<JsonObject> {
        repeat(BUSY_TRIES) { attempt ->
            if (attempt > 0) delay(busyWaitMs * attempt)
            val answer = ask(url) ?: return Fetch.Unavailable
            val error = answer.obj("error") ?: return Fetch.Ok(answer)
            when (error.int("code")) {
                QUOTA, BUSY -> Unit
                else -> return Fetch.NotFound
            }
        }
        return Fetch.Unavailable
    }

    private suspend fun ask(url: HttpUrl): JsonObject? = withContext(Dispatchers.IO) {
        try {
            okHttpClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) null else Json.parseToJsonElement(response.body?.string().orEmpty()) as? JsonObject
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "read failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private companion object {
        private const val TAG = "DeezerLink"
        private const val PAGE = 100

        /** Longer than Deezer lets a playlist grow, by a lot: only a page that never ends would reach it. */
        private const val MAX_SONGS = 10_000
        private const val BUSY_TRIES = 4

        /** Deezer's error codes: "Quota limit exceeded" and "Service busy". Any other says the thing isn't there to read. */
        private const val QUOTA = 4
        private const val BUSY = 700

        private const val MAX_PAGE = 200_000
        private val PAGE_LINK = Regex("""https://www\.deezer\.com/[A-Za-z0-9/_\-]+""")
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.0.0 Mobile Safari/537.36"

        private fun JsonObject.obj(key: String) = this[key] as? JsonObject
        private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull

        /** The largest picture there is: `picture_xl` (1000 pixels) or `picture_big` (500). */
        private fun JsonObject.picture(key: String) =
            (str("${key}_xl") ?: str("${key}_big"))?.takeIf { it.startsWith("https://") }

        private fun JsonObject.wire(album: String? = null, cover: String? = null): WireSong? {
            val title = str("title") ?: return null
            // A song opened alone names everyone on it; one in a list, its main artist.
            val everyone = (this["contributors"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }.distinct()
            val artist = everyone.joinToString(", ").ifEmpty { null } ?: obj("artist")?.str("name") ?: return null
            return WireSong(
                title = title,
                artist = artist,
                album = album ?: obj("album")?.str("title"),
                durationMs = int("duration")?.takeIf { it > 0 }?.let { it * 1000L },
                isrc = str("isrc"),
                artwork = listOfNotNull(cover ?: obj("album")?.picture("cover")),
            )
        }
    }
}
