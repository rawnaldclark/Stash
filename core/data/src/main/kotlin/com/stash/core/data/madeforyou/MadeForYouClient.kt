package com.stash.core.data.madeforyou

import android.util.Log
import com.stash.core.data.supporter.SupporterRepository
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Where the playlists Worker is (infra/ai-playlists); from the app's BuildConfig, so `core:data` never reads it. */
data class MadeForYouConfig(val baseUrl: String)

/** What a supporter has left this month, counted in playlists. */
@Serializable
data class Allowance(val left: Int = 0, val of: Int = 0, @SerialName("resets_at") val resetsAt: Long = 0)

/** One song as it travels: `from_library` is the listener's own song, else a new one. */
@Serializable
data class WireSong(
    val title: String,
    val artist: String,
    @SerialName("from_library") val fromLibrary: Boolean = false,
    val why: String = "",
)

/** One of the listener's own playlists to build around: its name and some of its songs. */
@Serializable
data class AroundList(val name: String, val songs: List<WireSong>)

@Serializable
data class PlaylistRequest(
    val profile: String,
    val ask: String = "",
    val count: Int = 25,
    /** "mine", "blend" or "new". */
    val balance: String = "blend",
    val around: List<AroundList> = emptyList(),
    val lean: List<String> = emptyList(),
    val avoid: List<String> = emptyList(),
    val prior: List<WireSong> = emptyList(),
    val change: String = "",
    val removed: List<WireSong> = emptyList(),
    val owned: List<WireSong> = emptyList(),
    val missing: List<WireSong> = emptyList(),
)

@Serializable
data class PlaylistAnswer(
    val name: String = "",
    /** A few sentences on what was built and why. */
    val note: String = "",
    val did: String = "",
    val songs: List<WireSong> = emptyList(),
    val allowance: Allowance? = null,
)

/** How a call to the playlists Worker ended. */
sealed interface Answer<out T> {
    data class Ok<T>(val value: T) : Answer<T>

    /** No supporter token on this phone, or the Worker no longer takes it. */
    data object NotSupporter : Answer<Nothing>

    /** This supporter's month is used up. */
    data class AllowanceUsed(val allowance: Allowance?) : Answer<Nothing>

    /** Everyone's month is used up. */
    data object MonthFull : Answer<Nothing>

    /** Too many requests in a minute. */
    data object SlowDown : Answer<Nothing>

    /** The Worker answered, and could not make the playlist (the AI service failed, or it is not set up). */
    data object Failed : Answer<Nothing>

    /** No answer: offline, or a timeout. */
    data object Unreachable : Answer<Nothing>
}

/**
 * The HTTP side of "Made for you": two calls to the playlists Worker, each with the supporter token in
 * `X-Stash-Entitlement`. Nothing else identifies the phone, and nothing is logged of a request or an answer.
 */
@Singleton
class MadeForYouClient(
    sharedClient: OkHttpClient,
    private val config: MadeForYouConfig,
    private val token: suspend () -> String?,
) {
    @Inject constructor(sharedClient: OkHttpClient, config: MadeForYouConfig, supporter: SupporterRepository) :
        this(sharedClient, config, supporter::tokenNow)

    /** A playlist takes about 20 seconds to come back, so the read waits far longer than the app's usual calls. */
    private val http: OkHttpClient = sharedClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(150, TimeUnit.SECONDS)
        // A debug build pointed at `wrangler dev` on this PC speaks plain http; the app's client is TLS-only.
        .apply { if (config.baseUrl.startsWith("http://")) connectionSpecs(listOf(ConnectionSpec.CLEARTEXT)) }
        .build()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = false }

    suspend fun allowance(): Answer<Allowance> =
        call(Request.Builder().url("${config.baseUrl}/v1/allowance").get()) { body ->
            json.decodeFromString<PlaylistAnswer>(body).allowance
        }

    suspend fun playlist(request: PlaylistRequest): Answer<PlaylistAnswer> =
        call(
            Request.Builder().url("${config.baseUrl}/v1/playlist")
                .post(json.encodeToString(PlaylistRequest.serializer(), request).toRequestBody(JSON_MEDIA)),
        ) { body -> json.decodeFromString<PlaylistAnswer>(body).takeIf { it.songs.isNotEmpty() } }

    private suspend fun <T : Any> call(builder: Request.Builder, read: (String) -> T?): Answer<T> = withContext(Dispatchers.IO) {
        val token = token() ?: return@withContext Answer.NotSupporter
        val request = builder.header("Accept", "application/json").header(ENTITLEMENT_HEADER, token).build()
        try {
            http.newCall(request).execute().use { r ->
                val body = r.body?.string().orEmpty()
                val parsed = runCatching { json.decodeFromString<ErrorBody>(body) }.getOrNull()
                when {
                    r.isSuccessful -> runCatching { read(body) }.getOrNull()?.let { Answer.Ok(it) } ?: Answer.Failed
                    r.code == 401 -> Answer.NotSupporter
                    r.code == 429 && parsed?.error == "allowance_used" -> Answer.AllowanceUsed(parsed.allowance)
                    r.code == 429 && parsed?.error == "month_full" -> Answer.MonthFull
                    r.code == 429 -> Answer.SlowDown
                    else -> {
                        Log.i(TAG, "playlists HTTP ${r.code} ${parsed?.error.orEmpty()}")
                        Answer.Failed
                    }
                }
            }
        } catch (e: IOException) {
            Log.i(TAG, "playlists unreachable (${e.javaClass.simpleName})")
            Answer.Unreachable
        }
    }

    @Serializable
    private data class ErrorBody(val error: String = "", val allowance: Allowance? = null)

    private companion object {
        const val TAG = "MadeForYou"
        const val ENTITLEMENT_HEADER = "X-Stash-Entitlement"
        val JSON_MEDIA = "application/json".toMediaType()
    }
}
