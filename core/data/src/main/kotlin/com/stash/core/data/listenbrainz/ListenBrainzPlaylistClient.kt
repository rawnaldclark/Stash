package com.stash.core.data.listenbrainz

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads ListenBrainz playlists (issue #1113): the ones ListenBrainz makes for the connected listener each week (Weekly
 * Jams, Weekly Exploration), and any playlist by its MBID, which a pasted `listenbrainz.org/playlist/…` link names.
 *
 * Reading needs no login: "created for" playlists are public, and so is anyone's public playlist. The listener's token
 * ([ListenBrainzPreference], the same one scrobbling uses) is sent when there is one, so their own private playlists open
 * too, and it is how their ListenBrainz name is learned (`/1/validate-token` answers with `user_name`).
 */
@Singleton
class ListenBrainzPlaylistClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val preference: ListenBrainzPreference,
) {
    /** Test seam, as [ListenBrainzApiClient.baseUrl]. */
    internal var baseUrl: String = DEFAULT_BASE_URL

    /** What reading a playlist came to. */
    sealed interface Fetch<out T> {
        data class Ok<T>(val value: T) : Fetch<T>

        /** No such playlist or listener, or a private one this token can't open. */
        data object NotFound : Fetch<Nothing>

        /** Offline, a timeout, a 5xx, a rate limit, or a web page in place of the answer: trying again later may work. */
        data object Unavailable : Fetch<Nothing>
    }

    /** What the ListenBrainz card shows of the weekly playlists. */
    sealed interface Weekly {
        /** No token stored: nothing to show. */
        data object NotConnected : Weekly

        /** The newest Weekly Jams, Weekly Exploration and Daily Jams there are (often none in a listener's first week). */
        data class Ok(val user: String, val playlists: List<ListenBrainzPlaylistSummary>) : Weekly

        data object Unavailable : Weekly
    }

    /** The connected listener's newest playlist of each kind ([ListenBrainzPlaylists.latestOfEachKind]). */
    suspend fun weekly(): Weekly {
        val token = preference.tokenNow() ?: return Weekly.NotConnected
        val user = when (val u = userName(token)) {
            is Fetch.Ok -> u.value
            // A token ListenBrainz no longer takes: the card says nothing rather than a wrong list.
            Fetch.NotFound, Fetch.Unavailable -> return Weekly.Unavailable
        }
        return when (val list = createdFor(user)) {
            is Fetch.Ok -> Weekly.Ok(user, ListenBrainzPlaylists.latestOfEachKind(list.value))
            // A listener ListenBrainz has made nothing for yet.
            Fetch.NotFound -> Weekly.Ok(user, emptyList())
            Fetch.Unavailable -> Weekly.Unavailable
        }
    }

    /** The ListenBrainz (MusicBrainz) user name [token] belongs to. */
    suspend fun userName(token: String): Fetch<String> {
        val url = url("1/validate-token") ?: return Fetch.Unavailable
        return get(url, token) { body ->
            val root = Json.parseToJsonElement(body).jsonObject
            val valid = root["valid"]?.jsonPrimitive?.content == "true"
            val name = root["user_name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            if (valid && name != null) Fetch.Ok(name) else Fetch.NotFound
        }
    }

    /** The playlists ListenBrainz made for [user], newest first, without their songs. */
    suspend fun createdFor(user: String): Fetch<List<ListenBrainzPlaylistSummary>> {
        val url = url("1/user")?.newBuilder()
            ?.addPathSegment(user)
            ?.addPathSegments("playlists/createdfor")
            ?.addQueryParameter("count", CREATED_FOR_COUNT.toString())
            ?.build() ?: return Fetch.Unavailable
        return get(url, token = null) { Fetch.Ok(ListenBrainzPlaylists.parseCreatedFor(it)) }
    }

    /** Playlist [mbid] with its songs. */
    suspend fun playlist(mbid: String): Fetch<ListenBrainzPlaylist> {
        val url = url("1/playlist")?.newBuilder()?.addPathSegment(mbid.lowercase())?.build() ?: return Fetch.Unavailable
        val token = preference.tokenNow()
        return get(url, token) { body -> ListenBrainzPlaylists.parsePlaylist(body)?.let { Fetch.Ok(it) } ?: Fetch.NotFound }
    }

    private fun url(path: String) = "$baseUrl/$path".toHttpUrlOrNull()

    private suspend fun <T> get(url: okhttp3.HttpUrl, token: String?, read: (String) -> Fetch<T>): Fetch<T> =
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url).get().apply {
                token?.trim()?.takeIf { it.isNotEmpty() }?.let { header("Authorization", "Token $it") }
            }.build()
            try {
                okHttpClient.newCall(request).execute().use { response ->
                    when {
                        response.isSuccessful -> {
                            val body = response.body?.string().orEmpty()
                            // ListenBrainz's browser check answers now and then with a web page and HTTP 200, which says
                            // nothing about the playlist either: not "none yet", not "it may be private".
                            if (isJsonObject(body)) runCatching { read(body) }.getOrElse { Fetch.NotFound } else Fetch.Unavailable
                        }
                        // 408 and 429 say nothing about the playlist: ListenBrainz is busy.
                        response.code == 408 || response.code == 429 -> Fetch.Unavailable
                        response.code in 400..499 -> Fetch.NotFound
                        else -> Fetch.Unavailable
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never the URL or the exception's text: either could carry the token or the user name.
                Log.d(TAG, "read failed: ${e.javaClass.simpleName}")
                Fetch.Unavailable
            }
        }

    /** Every answer the API gives is a JSON object, an error's too; a lone word would parse as JSON as well. */
    private fun isJsonObject(body: String): Boolean =
        runCatching { Json.parseToJsonElement(body) is JsonObject }.getOrDefault(false)

    private companion object {
        private const val TAG = "ListenBrainzPlaylists"
        private const val DEFAULT_BASE_URL = "https://api.listenbrainz.org"

        /** Enough to hold this week's playlists of every kind, above a year's round-ups. */
        private const val CREATED_FOR_COUNT = 25
    }
}
