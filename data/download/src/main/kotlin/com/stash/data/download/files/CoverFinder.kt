package com.stash.data.download.files

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** A cover to choose from: where it is, and the album it is on. */
data class CoverChoice(val url: String, val album: String)

/**
 * Other covers for a song, for Edit details: what the two catalogues Stash already looks covers and tags up in (Apple's iTunes
 * search and Deezer's, neither with an account) have for its artist and title. Asked only when the listener taps, and only
 * those words leave the phone.
 */
@Singleton
class CoverFinder @Inject constructor(sharedClient: OkHttpClient) {
    private val http = sharedClient.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()

    /** Test seams. */
    internal var itunes = "https://itunes.apple.com"
    internal var deezer = "https://api.deezer.com"

    /** The covers found, those by [artist] first; empty when there are none; null when neither catalogue answered. */
    suspend fun find(title: String, artist: String): List<CoverChoice>? = coroutineScope {
        val words = "${artist.substringBefore(',').trim()} ${title.replace(BRACKETS, " ").ifBlank { title }}".replace(SPACES, " ").trim()
        if (words.isBlank()) return@coroutineScope emptyList()
        val apple = async { ask("$itunes/search", "term" to words, "media" to "music", "entity" to "song", "limit" to "25") }
        val other = async { ask("$deezer/search", "q" to words, "limit" to "25") }
        val fromApple = apple.await()?.let { body ->
            read<Apple>(body)?.results?.mapNotNull { hit -> hit.artworkUrl100?.replace(APPLE_SIZE, "/600x600bb.jpg")?.let { Hit(it, hit.collectionName, hit.artistName) } }
        }
        val fromDeezer = other.await()?.let { body ->
            read<Deezer>(body)?.data?.mapNotNull { hit -> (hit.album?.cover_xl ?: hit.album?.cover_big)?.let { Hit(it, hit.album?.title, hit.artist?.name) } }
        }
        if (fromApple == null && fromDeezer == null) return@coroutineScope null
        val hits = (fromApple.orEmpty() + fromDeezer.orEmpty()).filter { it.url.startsWith("https://") }
        val (theirs, others) = hits.partition { it.artist.orEmpty().contains(artist.substringBefore(',').trim(), ignoreCase = true) }
        // An album's songs share a cover, and both catalogues have most albums: one of each.
        (theirs + others).distinctBy { it.url }
            .distinctBy { hit -> hit.album?.lowercase()?.filter(Char::isLetterOrDigit)?.takeIf { it.isNotEmpty() } ?: hit.url }
            .take(MOST).map { CoverChoice(it.url, it.album.orEmpty()) }
    }

    private class Hit(val url: String, val album: String?, val artist: String?)

    private suspend fun ask(address: String, vararg query: Pair<String, String>): String? = try {
        val url = address.toHttpUrl().newBuilder().apply { query.forEach { (key, value) -> addQueryParameter(key, value) } }.build()
        runInterruptible(Dispatchers.IO) {
            http.newCall(Request.Builder().url(url).build()).execute().use { if (it.isSuccessful) it.body?.string() else null }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("CoverFinder", "no covers from one catalogue: ${e.javaClass.simpleName}")
        null
    }

    private inline fun <reified T> read(body: String): T? = runCatching { JSON.decodeFromString<T>(body) }.getOrNull()

    @Serializable private data class Apple(val results: List<AppleSong> = emptyList())
    @Serializable private data class AppleSong(val artworkUrl100: String? = null, val collectionName: String? = null, val artistName: String? = null)

    @Serializable private data class Deezer(val data: List<DeezerSong>? = null)
    @Serializable private data class DeezerSong(val album: DeezerAlbum? = null, val artist: DeezerArtist? = null)
    @Suppress("ConstructorParameterNaming")
    @Serializable private data class DeezerAlbum(val title: String? = null, val cover_big: String? = null, val cover_xl: String? = null)
    @Serializable private data class DeezerArtist(val name: String? = null)

    private companion object {
        const val MOST = 12
        val JSON = Json { ignoreUnknownKeys = true }
        val APPLE_SIZE = Regex("/\\d+x\\d+(bb)?\\.(jpg|png|webp)$", RegexOption.IGNORE_CASE)

        /** "(Official Video)", "[HD]": words of an upload, not of the song. */
        val BRACKETS = Regex("[(\\[][^)\\]]*[)\\]]")
        val SPACES = Regex("\\s+")
    }
}
