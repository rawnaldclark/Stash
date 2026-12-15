package com.stash.core.media.radio

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import com.stash.core.addons.AddonValidator
import com.stash.core.model.Broadcast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/** Directory entries and pasted station addresses go through the same checks, including on redirects at playback. */
data class InternetStation(val name: String, val url: String, val detail: String = "", val hls: Boolean = false) {
    companion object {
        fun direct(input: String): InternetStation? {
            val url = input.trim().toHttpUrlOrNull() ?: return null
            if (!AddonValidator.isAllowedUrl(url.toString(), AddonValidator.Options(publicOnly = true))) return null
            return InternetStation(url.host, url.toString())
        }
    }
}

enum class StationFilter(internal val parameter: String) {
    NAME("name"), GENRE("tag"), COUNTRY("country"), LANGUAGE("language"), URL(""),
}

class StationDirectory @Inject constructor(private val client: OkHttpClient) {
    /** Called only from Live radio. A direct address, including its query string, never goes to the directory. */
    suspend fun search(filter: StationFilter, query: String): List<InternetStation> {
        val text = query.trim()
        if (filter == StationFilter.URL || "://" in text) return listOfNotNull(InternetStation.direct(text))
        val url = "https://de1.api.radio-browser.info/json/stations/search".toHttpUrl().newBuilder()
            .addQueryParameter("hidebroken", "true")
            .addQueryParameter("order", "clickcount")
            .addQueryParameter("reverse", "true")
            .addQueryParameter("limit", "100")
            .apply { if (text.isNotBlank()) addQueryParameter(filter.parameter, text) }
            .build()
        val request = Request.Builder().url(url).header("User-Agent", "StashFM/1.0 (Android)").build()
        return runInterruptible(Dispatchers.IO) {
            val call = client.newCall(request)
            call.timeout().timeout(12, TimeUnit.SECONDS)
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("Station directory returned ${response.code}")
                parseStations(response.body?.string().orEmpty())
            }
        }
    }
}

internal fun parseStations(json: String): List<InternetStation> =
    Json.parseToJsonElement(json).jsonArray.mapNotNull { element ->
        val row = element as? JsonObject ?: return@mapNotNull null
        fun field(name: String) = (row[name] as? JsonPrimitive)?.content?.trim().orEmpty()
        val source = InternetStation.direct(field("url_resolved")) ?: InternetStation.direct(field("url"))
            ?: return@mapNotNull null
        source.copy(
            name = field("name").ifBlank { source.name },
            detail = listOf(field("country"), field("tags").substringBefore(','), field("codec"))
                .filter { it.isNotBlank() && it != "UNKNOWN" }.joinToString(" · "),
            hls = field("hls") == "1",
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
    val credit = artist?.trim()?.take(120)
    val label = if (song != null && !credit.isNullOrBlank() && !song.startsWith("$credit - ", ignoreCase = true)) {
        "$credit - $song"
    } else song
    return Broadcast(station, label, failed)
}
