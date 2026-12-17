package com.stash.core.media.radio

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import com.stash.core.addons.AddonValidator
import com.stash.core.model.Broadcast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/** Directory entries and pasted station addresses go through the same checks, including on redirects at playback. */
@Serializable
data class InternetStation(val name: String, val url: String, val detail: String = "", val hls: Boolean = false) {
    companion object {
        fun direct(input: String): InternetStation? {
            val url = input.trim().toHttpUrlOrNull() ?: return null
            if (!AddonValidator.isAllowedUrl(url.toString(), AddonValidator.Options(publicOnly = true))) return null
            return InternetStation(url.host, url.toString())
        }
    }
}

enum class StationFilter(internal val browsePath: String? = null) {
    NAME, GENRE("tags"), COUNTRY("countries"), LANGUAGE("languages"), FAVOURITES, URL;

    val canBrowse: Boolean get() = browsePath != null
}

// Radio Browser publishes its mirrors via DNS. Only use a PTR name under the directory's
// own domain, never an arbitrary host (or an IP without a matching TLS certificate).
private const val DIRECTORY_HOST = "all.api.radio-browser.info"
private val mirrorName = Regex("""[a-z0-9-]+\.api\.radio-browser\.info""")

class StationDirectory internal constructor(
    private val client: OkHttpClient,
    private val discover: () -> List<String>,
) {
    @Inject constructor(client: OkHttpClient) : this(client, {
        client.dns.lookup(DIRECTORY_HOST).map { it.canonicalHostName }.shuffled()
    })

    @Volatile private var mirrors = emptyList<String>()

    private suspend fun <T> queryDirectory(url: HttpUrl, parse: (String) -> T): T {
        val hosts = mirrors.ifEmpty {
            withContext(Dispatchers.IO) {
                discover().map { it.lowercase().trimEnd('.') }.filter { mirrorName.matches(it) }.distinct()
            }.ifEmpty { listOf(DIRECTORY_HOST) } // Some networks block reverse DNS.
        }
        for ((index, host) in hosts.withIndex()) {
            currentCoroutineContext().ensureActive()
            try {
                val result = fetch(url.newBuilder().host(host).build(), parse)
                mirrors = hosts.drop(index)
                return result
            } catch (e: IOException) {
                mirrors = emptyList()
                if (index == hosts.lastIndex) throw e
            }
        }
        error("No directory servers")
    }

    private val directoryBase = "https://$DIRECTORY_HOST/json/".toHttpUrl()

    /** Browse the directory's actual categories without fetching the same popular stations for every filter. */
    suspend fun choices(filter: StationFilter): List<String> {
        val path = filter.browsePath ?: return emptyList()
        val url = directoryBase.newBuilder().addPathSegment(path)
            .addQueryParameter("hidebroken", "true")
            .addQueryParameter("order", "stationcount")
            .addQueryParameter("reverse", "true")
            .apply { if (filter == StationFilter.GENRE) addQueryParameter("limit", "200") }
            .build()
        return queryDirectory(url) { body ->
            Json.parseToJsonElement(body).jsonArray.mapNotNull { entry ->
                val row = entry as? JsonObject ?: return@mapNotNull null
                val name = row.field("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (filter == StationFilter.COUNTRY) countryNames[row.field("iso_3166_1")] ?: name
                else name.replaceFirstChar { it.titlecase() }
            }.distinctBy { it.lowercase() }
        }
    }

    /** A direct address, including its query string, never goes to the directory. */
    suspend fun search(filter: StationFilter, query: String): List<InternetStation> {
        val text = query.trim()
        if (filter == StationFilter.FAVOURITES) return emptyList()
        if (filter == StationFilter.URL || "://" in text) return listOfNotNull(InternetStation.direct(text))
        if (filter.canBrowse && text.isBlank()) return emptyList()
        val url = directoryBase.newBuilder().addPathSegments("stations/search")
            .addQueryParameter("hidebroken", "true")
            .addQueryParameter("is_https", "true")
            .addQueryParameter("order", "clickcount")
            .addQueryParameter("reverse", "true")
            .addQueryParameter("limit", "100")
            .apply {
                // Radio Browser matches tags and languages in lower case, and country names in title case.
                when (filter) {
                    StationFilter.NAME -> if (text.isNotBlank()) addQueryParameter("name", text)
                    StationFilter.GENRE -> addQueryParameter("tag", text.lowercase())
                    StationFilter.LANGUAGE -> addQueryParameter("language", text.lowercase())
                    StationFilter.COUNTRY -> {
                        val code = countryCode(text)
                        if (code != null) addQueryParameter("countrycode", code)
                        else addQueryParameter("country", text.lowercase().split(' ').joinToString(" ") {
                            it.replaceFirstChar { c -> c.titlecase() }
                        })
                    }
                    StationFilter.FAVOURITES, StationFilter.URL -> error("Local filters do not query Radio Browser")
                }
            }.build()
        return queryDirectory(url) { parseStations(it, filter, text) }
    }

    // Cancel an in-flight lookup as soon as the listener changes the filter or search text.
    private suspend fun <T> fetch(url: HttpUrl, parse: (String) -> T): T = suspendCancellableCoroutine { result ->
        val request = Request.Builder().url(url).header("User-Agent", "StashFM/1.0 (Android)").build()
        val call = client.newCall(request)
        call.timeout().timeout(12, TimeUnit.SECONDS)
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = result.resumeWith(Result.failure(e))
            override fun onResponse(call: Call, response: Response) = result.resumeWith(runCatching {
                response.use {
                    if (!it.isSuccessful) throw IOException("Station directory returned ${it.code}")
                    try {
                        parse(it.body?.string().orEmpty())
                    } catch (e: IllegalArgumentException) {
                        throw IOException("Invalid directory response", e)
                    }
                }
            })
        })
    }
}

private val countryNames by lazy {
    Locale.getISOCountries().associateWith { Locale("", it).getDisplayCountry(Locale.ENGLISH) }
}

private fun countryCode(text: String): String? {
    val code = text.uppercase().replace(".", "")
    return when (code) {
        "USA" -> "US"
        "UK", "GREAT BRITAIN" -> "GB"
        in countryNames -> code
        else -> countryNames.entries.firstOrNull { it.value.equals(text, ignoreCase = true) }?.key
    }
}

private fun JsonObject.field(key: String) = (this[key] as? JsonPrimitive)?.content?.trim().orEmpty()

internal fun parseStations(
    json: String,
    filter: StationFilter = StationFilter.NAME,
    query: String = "",
): List<InternetStation> =
    Json.parseToJsonElement(json).jsonArray.mapNotNull { element ->
        val row = element as? JsonObject ?: return@mapNotNull null
        val source = InternetStation.direct(row.field("url_resolved")) ?: InternetStation.direct(row.field("url"))
            ?: return@mapNotNull null
        val country = countryNames[row.field("countrycode")] ?: row.field("country")
        // A station can have dozens of tags. Show the matching one instead of an unrelated first tag.
        val category = when (filter) {
            StationFilter.GENRE -> row.field("tags")
            StationFilter.LANGUAGE -> row.field("language")
            else -> ""
        }.split(',').firstOrNull { it.contains(query, ignoreCase = true) }.orEmpty().trim()
        val details = if (category.isNotBlank()) listOf(category, country) else listOf(country, row.field("tags").substringBefore(','))
        source.copy(
            name = row.field("name").ifBlank { source.name },
            detail = (details + row.field("codec")).filter { it.isNotBlank() && it != "UNKNOWN" }.joinToString(" · "),
            hls = row.field("hls") == "1",
        )
    }.distinctBy { it.url }

internal val MediaItem.isBroadcast: Boolean
    get() = mediaMetadata.mediaType == MediaMetadata.MEDIA_TYPE_RADIO_STATION && mediaId.startsWith("broadcast:")

internal fun InternetStation.mediaItem(): MediaItem = MediaItem.Builder()
    .setMediaId("broadcast:${java.util.UUID.randomUUID()}")
    .setUri(url)
    .apply { if (hls) setMimeType(MimeTypes.APPLICATION_M3U8) }
    // An item title would override every ICY StreamTitle / ID3 title that arrives during playback.
    .setMediaMetadata(MediaMetadata.Builder().setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION).setStation(name).build())
    .build()

// Some stations put their web address in every StreamTitle, or send a link to a schedule instead of a title.
private val stationCredit = Regex("""(?i)\s+[-–|]\s+[^|–-]+?\son\s+(?:www\.)?[a-z0-9.-]+\.[a-z]{2,}/?$""")
private val scheduleLink = Regex("""(?i)^(?:tracklist:\s*)?https?://""")

internal fun broadcastInfo(station: String, title: String?, artist: String?, failed: Boolean): Broadcast {
    val song = title?.trim()?.take(240)?.replace(stationCredit, "")?.trim()
        ?.takeUnless { it.isBlank() || it.equals(station, ignoreCase = true) || scheduleLink.containsMatchIn(it) || failed }
    // The session presents the station on the artist line. It isn't a recording credit.
    val credit = artist?.trim()?.takeUnless { it.equals(station, ignoreCase = true) }?.take(120)
    val label = if (song != null && !credit.isNullOrBlank() && !song.startsWith("$credit - ", ignoreCase = true)) {
        "$credit - $song"
    } else song
    return Broadcast(station, label, failed)
}
