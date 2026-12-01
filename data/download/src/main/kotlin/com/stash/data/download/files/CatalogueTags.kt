package com.stash.data.download.files

import android.os.SystemClock
import android.util.Log
import com.stash.core.data.prefs.CatalogueTagsPreference
import com.stash.core.model.Track
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * [ExtraTags] from the iTunes Search API: a public catalogue that needs
 * no account and answers with a recording's album, release date, track
 * and disc number and genre in one request.
 *
 * It is asked once per file being tagged, with the track's first artist
 * and title, and only when the file lacks something it could add, and
 * only while the user's switch is on ([CatalogueTagsPreference]): with it
 * off, nothing is sent.
 *
 * The API allows about twenty requests a minute, so requests are spaced
 * [paceMs] apart. A download never waits for its turn: [lookUp] books the
 * next free slot at once and, when that slot is more than [downloadWaitMs]
 * away (the queue is deep, as in a bulk sync), the file is tagged without
 * the lookup and the download goes on. [lookUpPatiently], for the
 * background re-tag that has no one waiting, waits up to [patientWaitMs].
 * Every file is also tagged without for a while after the catalogue turns
 * a request away. Tagging never fails because of it.
 */
@Singleton
class CatalogueTags internal constructor(
    sharedClient: OkHttpClient,
    private val enabled: suspend () -> Boolean,
) : ExtraTagSource {
    @Inject constructor(sharedClient: OkHttpClient, preference: CatalogueTagsPreference) :
        this(sharedClient, { preference.current() })

    private val httpClient = sharedClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    /** Test seams. */
    internal var baseUrl = "https://itunes.apple.com"
    internal var paceMs = 3_200L
    internal var downloadWaitMs = 1_000L
    internal var patientWaitMs = 30_000L

    /** The most a download in flight may spend on the catalogue in all, its wait for a turn included. */
    internal var inlineBudgetMs = 2_000L
    internal var coolOffMs = 120_000L
    internal var clock: () -> Long = { SystemClock.elapsedRealtime() }

    private val slots = Any()
    private var nextAt = 0L
    @Volatile private var quietUntil = 0L

    override suspend fun lookUp(track: Track): ExtraTags? = (ask(track, patient = false) as? CatalogueAnswer.Found)?.tags

    override suspend fun lookUpPatiently(track: Track): ExtraTags? = (ask(track, patient = true) as? CatalogueAnswer.Found)?.tags

    override suspend fun ask(track: Track, patient: Boolean): CatalogueAnswer {
        val query = CatalogueMatch.query(track)
        if (query.isBlank()) return CatalogueAnswer.NoMatch
        val maxWaitMs = if (patient) patientWaitMs else downloadWaitMs
        return try {
            if (!enabled()) return CatalogueAnswer.NoMatch
            if (clock() < quietUntil) return CatalogueAnswer.Busy
            val wait = bookSlot(maxWaitMs) ?: return CatalogueAnswer.Busy
            if (wait > 0) delay(wait)
            // The catalogue may have turned a request away, or the switch been turned off, while this one waited.
            if (!enabled()) return CatalogueAnswer.NoMatch
            if (clock() < quietUntil) return CatalogueAnswer.Busy
            // Only a real answer settles a song: a match, or a definite "no such recording". A timeout, a failed
            // connection, a 5xx or an answer that isn't the catalogue's own is "try later" (the song stays owed).
            val hits = search(query, patient, wait) ?: return CatalogueAnswer.Busy
            CatalogueMatch.pick(track, hits)?.let { CatalogueAnswer.Found(it) } ?: CatalogueAnswer.NoMatch
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            Log.w(TAG, "catalogue not reached: ${e.javaClass.simpleName}")
            CatalogueAnswer.Busy
        } catch (e: Exception) {
            Log.w(TAG, "catalogue lookup failed: ${e.message}")
            CatalogueAnswer.NoMatch
        }
    }

    /**
     * Books the next free slot and returns how long to wait for it, or null (and books nothing)
     * when it is more than [maxWaitMs] away. Never suspends, so a deep queue costs a caller nothing.
     */
    private fun bookSlot(maxWaitMs: Long): Long? = synchronized(slots) {
        val now = clock()
        val start = maxOf(now, nextAt)
        if (start - now > maxWaitMs) return@synchronized null
        nextAt = start + paceMs
        start - now
    }

    /** The catalogue's recordings for [query], or null when it gave no real answer (see [ask]). */
    private suspend fun search(query: String, patient: Boolean, waitedMs: Long): List<CatalogueHit>? = withContext(Dispatchers.IO) {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("search")
            .addQueryParameter("term", query)
            .addQueryParameter("entity", "song")
            .addQueryParameter("limit", "50")
            .build()
        // A download in flight gets a short budget, its wait included: a failed connect must not hold it for seconds.
        val client = if (patient) {
            httpClient
        } else {
            val ms = maxOf(500L, inlineBudgetMs - waitedMs)
            httpClient.newBuilder()
                .connectTimeout(ms, TimeUnit.MILLISECONDS)
                .readTimeout(ms, TimeUnit.MILLISECONDS)
                .callTimeout(ms, TimeUnit.MILLISECONDS)
                .build()
        }
        val call = client.newCall(Request.Builder().url(url).get().build())
        runInterruptible {
            call.execute().use { response ->
                if (response.code == 403 || response.code == 429) {
                    // Asked too fast for the catalogue's liking: leave it alone for a while.
                    quietUntil = clock() + coolOffMs
                    return@use null
                }
                if (!response.isSuccessful) return@use null
                val body = response.body?.string().orEmpty()
                val parsed = try {
                    JSON.decodeFromString<Answer>(body)
                } catch (e: kotlinx.serialization.SerializationException) {
                    return@use null
                } catch (e: IllegalArgumentException) {
                    return@use null
                }
                parsed.results
                    .filter { it.kind.isEmpty() || it.kind == "song" }
                    .map {
                        CatalogueHit(
                            title = it.trackName,
                            artist = it.artistName,
                            album = it.collectionName,
                            albumArtist = it.collectionArtistName,
                            releaseDate = it.releaseDate,
                            trackNumber = it.trackNumber,
                            discNumber = it.discNumber,
                            genre = it.primaryGenreName,
                            durationMs = it.trackTimeMillis,
                        )
                    }
            }
        }
    }

    @Serializable
    private data class Answer(val results: List<Hit> = emptyList())

    @Serializable
    private data class Hit(
        val kind: String = "",
        val trackName: String = "",
        val artistName: String = "",
        val collectionName: String = "",
        val collectionArtistName: String = "",
        val releaseDate: String = "",
        val trackNumber: Int = 0,
        val discNumber: Int = 0,
        val primaryGenreName: String = "",
        val trackTimeMillis: Long = 0,
    )

    private companion object {
        const val TAG = "CatalogueTags"
        val JSON = Json { ignoreUnknownKeys = true; isLenient = true }
    }
}
