package com.stash.core.data.madeforyou

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import android.util.Log
import com.stash.core.data.prefs.StashBotPreference
import com.stash.core.data.supporter.OpusPass
import com.stash.core.data.supporter.SupporterRepository
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource

/** Where the playlists Worker is (infra/ai-playlists); from the app's BuildConfig, so `core:data` never reads it. */
data class MadeForYouConfig(val baseUrl: String)

/** What a listener has left, counted in playlists: this month for a supporter, this week when [free] (not a supporter: a few). */
@Serializable
data class Allowance(val left: Int = 0, val of: Int = 0, @SerialName("resets_at") val resetsAt: Long = 0, val free: Boolean = false)

/** One song as it travels: `from_library` is the listener's own song, else a new one. */
@Serializable
data class WireSong(
    val title: String,
    val artist: String,
    @SerialName("from_library") val fromLibrary: Boolean = false,
    val why: String = "",
    /** Now and then, a line on the turn the playlist takes at this song. */
    val aside: String = "",
    /** The library row this is, on this phone only: by it a cloud song is told apart, and it is never sent. */
    @Transient val trackId: Long? = null,
)

/** What arrives while a playlist is being made, before the whole answer. */
sealed interface Wire {
    /** The next piece of a summary of the thinking. */
    data class Thought(val text: String) : Wire

    /** One song, the moment it was written. */
    data class Song(val song: WireSong) : Wire
}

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
    /** Songs in playlists made lately, so a new one is made of others. */
    val used: List<WireSong> = emptyList(),
    /** The notes on playlists made lately, newest first, so a new one is another idea in other words. */
    val said: List<String> = emptyList(),
    /** Asks for the plan of the playlist (its idea, and the artists to look up for its new songs), not the playlist. */
    val plan: Boolean = false,
    /** The plan's idea, sent back with [candidates] so the playlist keeps to it. */
    val idea: String = "",
    /** Real songs, looked up a moment ago, that the playlist's new songs must be chosen from. */
    val candidates: List<WireSong> = emptyList(),
)

@Serializable
data class PlaylistAnswer(
    val name: String = "",
    /** A few sentences on what was built and why. */
    val note: String = "",
    val did: String = "",
    val songs: List<WireSong> = emptyList(),
    val allowance: Allowance? = null,
    /** A plan's answer: what the playlist will be, and the artists to look up for its new songs. */
    val idea: String = "",
    val artists: List<String> = emptyList(),
)

/** How a call to the playlists Worker ended. */
sealed interface Answer<out T> {
    data class Ok<T>(val value: T) : Answer<T>

    /** Stash Bot is off, so nothing was asked. */
    data object Off : Answer<Nothing>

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
 * The HTTP side of "Made for you": two calls to the playlists Worker, each with the supporter's pass for the month
 * in `X-Stash-Pass` (the tip jar gives one while their donation covers). A phone without one sends an id it made up for this alone in `X-Stash-Install`, by which
 * the Worker counts its few free playlists a month. Nothing else identifies the phone, and nothing is logged of a
 * request or an answer. While Stash Bot is off ([StashBotPreference]) neither is made, nor is a pass asked for.
 */
@Singleton
class MadeForYouClient(
    sharedClient: OkHttpClient,
    private val config: MadeForYouConfig,
    /** This install's id for free playlists, or null to ask only as a supporter. */
    private val install: () -> String? = { null },
    /** Whether Stash Bot is on. */
    private val on: suspend () -> Boolean = { true },
    /** The supporter's pass, or null when there is none; with `true`, one just fetched (the last was refused). */
    private val pass: suspend (Boolean) -> String?,
) {
    @Inject constructor(sharedClient: OkHttpClient, config: MadeForYouConfig, supporter: SupporterRepository, bot: StashBotPreference, @ApplicationContext context: Context) :
        this(sharedClient, config, { installId(context) }, bot::current, { fresh -> (supporter.opusPass(fresh) as? OpusPass.Ok)?.pass })

    /** A playlist takes up to a minute or two to come back, so the read waits far longer than the app's usual calls. */
    private val http: OkHttpClient = sharedClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(240, TimeUnit.SECONDS)
        // A debug build pointed at `wrangler dev` on this PC speaks plain http; the app's client is TLS-only.
        .apply { if (config.baseUrl.startsWith("http://")) connectionSpecs(listOf(ConnectionSpec.CLEARTEXT)) }
        .build()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = false }

    suspend fun allowance(): Answer<Allowance> =
        call(Request.Builder().url("${config.baseUrl}/v1/allowance").get()) { body ->
            json.decodeFromString<PlaylistAnswer>(body).allowance
        }

    /**
     * Asks for a playlist. With [live], it is asked for as it is made: [live] is given each piece of the thinking
     * and each song as it arrives (on a background thread), before the whole answer is returned. A Worker that does
     * not send it that way answers as before, and [live] is never called.
     */
    suspend fun playlist(request: PlaylistRequest, live: ((Wire) -> Unit)? = null): Answer<PlaylistAnswer> =
        call(
            Request.Builder().url("${config.baseUrl}/v1/playlist")
                .post(json.encodeToString(PlaylistRequest.serializer(), request).toRequestBody(JSON_MEDIA)),
            events = live?.let { { source -> events(source, it) } },
        ) { body -> json.decodeFromString<PlaylistAnswer>(body).takeIf { it.songs.isNotEmpty() || it.artists.isNotEmpty() } }

    private suspend fun <T : Any> call(builder: Request.Builder, events: ((BufferedSource) -> Answer<T>)? = null, read: (String) -> T?): Answer<T> {
        if (!on()) return Answer.Off
        // A pass can run out between being fetched and being used: one more go with a new one (or, with none to
        // be had, as a listener who is not a supporter).
        return once(builder, pass(false), events, read) ?: once(builder, pass(true), events, read) ?: Answer.NotSupporter
    }

    /** One call; null when the Worker said the pass had run out. */
    private suspend fun <T : Any> once(builder: Request.Builder, pass: String?, events: ((BufferedSource) -> Answer<T>)?, read: (String) -> T?): Answer<T>? = coroutineScope {
        val install = if (pass == null) install() ?: return@coroutineScope Answer.NotSupporter else null
        val request = builder.header("Accept", if (events != null) "text/event-stream" else "application/json")
            .removeHeader(PASS_HEADER).removeHeader(INSTALL_HEADER)
            .apply { if (pass != null) header(PASS_HEADER, pass) else header(INSTALL_HEADER, install!!) }.build()
        val call = http.newCall(request)
        val work = async<Answer<T>?>(Dispatchers.IO) {
            try {
                call.execute().use { r ->
                    val source = r.body?.source()
                    if (events != null && source != null && r.isSuccessful && r.header("Content-Type").orEmpty().startsWith("text/event-stream")) {
                        return@use events(source)
                    }
                    val body = r.body?.string().orEmpty()
                    val parsed = runCatching { json.decodeFromString<ErrorBody>(body) }.getOrNull()
                    when {
                        r.isSuccessful -> runCatching { read(body) }.getOrNull()?.let { Answer.Ok(it) } ?: Answer.Failed
                        r.code == 401 && parsed?.error == "pass_expired" && pass != null -> null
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
        try {
            work.await()
        } catch (e: CancellationException) {
            // Leaving the screen ends the call, so the Worker stops the answer and no more of it is paid for.
            call.cancel()
            throw e
        }
    }

    /** Reads a playlist sent as it is made (server-sent events), handing each piece to [live]; the whole answer ends it. */
    private fun events(source: BufferedSource, live: (Wire) -> Unit): Answer<PlaylistAnswer> {
        var event = ""
        val data = StringBuilder()
        while (true) {
            val line = source.readUtf8Line() ?: return Answer.Failed
            when {
                line.startsWith("event:") -> event = line.substring(6).trim()
                line.startsWith("data:") -> data.append(line.substring(5).trim())
                line.isEmpty() -> {
                    val body = data.toString()
                    data.setLength(0)
                    when (event) {
                        "thought" -> runCatching { json.decodeFromString<Thought>(body).text }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { live(Wire.Thought(it)) }
                        "song" -> runCatching { json.decodeFromString<WireSong>(body) }.getOrNull()?.let { live(Wire.Song(it)) }
                        "done" -> return runCatching { json.decodeFromString<PlaylistAnswer>(body) }.getOrNull()?.takeIf { it.songs.isNotEmpty() || it.artists.isNotEmpty() }?.let { Answer.Ok(it) } ?: Answer.Failed
                        "error" -> return Answer.Failed
                    }
                    event = ""
                }
            }
        }
    }

    @Serializable
    private data class Thought(val text: String = "")

    @Serializable
    private data class ErrorBody(val error: String = "", val allowance: Allowance? = null)

    private companion object {
        const val TAG = "MadeForYou"
        const val PASS_HEADER = "X-Stash-Pass"
        const val INSTALL_HEADER = "X-Stash-Install"

        /** Made up once, kept in this app's own storage, and used for nothing but counting free playlists. */
        fun installId(context: Context): String {
            val prefs = context.getSharedPreferences("made_for_you_install", Context.MODE_PRIVATE)
            return prefs.getString("id", null) ?: java.util.UUID.randomUUID().toString().also { prefs.edit().putString("id", it).apply() }
        }
        val JSON_MEDIA = "application/json".toMediaType()
    }
}
