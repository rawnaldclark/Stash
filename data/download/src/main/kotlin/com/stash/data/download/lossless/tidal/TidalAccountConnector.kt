package com.stash.data.download.lossless.tidal

import com.stash.data.download.lossless.relay.LosslessConfigFetcher
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** Outcome of connecting a Tidal account by token. */
sealed interface TidalConnectResult {
    /** Connected: the account is stored. [quality] is Tidal's highest sound quality for it, when it said. */
    data class Success(val userId: Long, val quality: String?) : TidalConnectResult

    /** Not a token this can use: empty, not a JWT, or past its expiry. Checked here, before anything is sent. */
    object Malformed : TidalConnectResult

    /** Tidal refused the token (expired early, revoked, or from another account type). */
    object Rejected : TidalConnectResult

    /** The account has no lossless plan: Tidal would serve it AAC only. */
    object NoLossless : TidalConnectResult

    /** No relay is configured (nothing to send the token to), or the relay or Tidal could not be reached. */
    object Error : TidalConnectResult
}

@Serializable
internal data class TidalAccountCheckResponse(
    val status: String = "",
    val userId: Long = 0,
    val country: String? = null,
    val quality: String? = null,
    val expiresAt: Long? = null,
)

/**
 * Connects the listener's own Tidal account: checks a pasted access token with the relay's `/account/check`
 * (which asks Tidal who it belongs to and what plan it has) and stores it on success, the way
 * [com.stash.data.download.lossless.qbdlx.QobuzAccountConnector] does for Qobuz.
 *
 * Unlike Qobuz the phone cannot ask Tidal itself (the audio path is the relay's), so the token travels to Stash's
 * relay on every Tidal request: that is stated in Settings. The relay keeps nothing of it.
 *
 * The token goes only in a header ([HEADER]); it is never put in a URL, a log line or an exception message.
 */
@Singleton
class TidalAccountConnector @Inject constructor(
    sharedClient: OkHttpClient,
    private val config: LosslessConfigFetcher,
    private val store: TidalAccountStore,
) {
    internal var httpClient: OkHttpClient = sharedClient
    internal var nowSec: () -> Long = { System.currentTimeMillis() / 1000 }
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun connectWithToken(raw: String): TidalConnectResult = withContext(Dispatchers.IO) {
        val token = cleanToken(raw) ?: return@withContext TidalConnectResult.Malformed
        val exp = expiryOf(token)
        if (exp != null && exp <= nowSec() + 60) return@withContext TidalConnectResult.Malformed
        val relay = config.tidalRelay.value ?: return@withContext TidalConnectResult.Error
        try {
            val url = relay.base.toHttpUrlOrNull()?.newBuilder()?.addPathSegment("account")?.addPathSegment("check")?.build()
                ?: return@withContext TidalConnectResult.Error
            val req = Request.Builder().url(url).get()
                .header("Accept", "application/json")
                .header(HEADER, token)
                .apply { if (relay.token != null) header("X-Access-Token", relay.token) }
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.takeIf { it.contentLength() <= MAX_BODY }?.string().orEmpty()
                when {
                    resp.code == 401 -> TidalConnectResult.Rejected
                    resp.code != 200 -> TidalConnectResult.Error
                    else -> {
                        val r = json.decodeFromString<TidalAccountCheckResponse>(body)
                        when {
                            r.status == "no_lossless" -> TidalConnectResult.NoLossless
                            r.status != "ok" || r.userId <= 0 -> TidalConnectResult.Error
                            else -> {
                                store.save(TidalAccount(token, r.userId, r.country?.takeIf { it.length == 2 }, r.expiresAt ?: exp))
                                TidalConnectResult.Success(r.userId, r.quality)
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TidalConnectResult.Error
        }
    }

    suspend fun disconnect() = store.clear()

    internal companion object {
        const val HEADER = "X-Tidal-User-Token"
        private const val MAX_BODY = 16_384L
        private val JWT = Regex("[A-Za-z0-9_-]{8,4096}\\.[A-Za-z0-9_-]{4,4096}\\.[A-Za-z0-9_-]{0,4096}")

        /** [raw] trimmed (and without a leading `Bearer `, which a copy from a request header carries), or null when it is not a JWT. */
        internal fun cleanToken(raw: String): String? =
            raw.trim().removePrefix("Bearer ").trim().takeIf { it.length <= 8192 && JWT.matches(it) }

        /** The token's own `exp` claim (epoch seconds), or null when it has none the JSON gives. Reads the payload only; checks nothing. */
        internal fun expiryOf(token: String): Long? = runCatching {
            val payload = token.split('.')[1]
            val bytes = java.util.Base64.getUrlDecoder().decode(payload)
            Json.parseToJsonElement(String(bytes, Charsets.UTF_8))
                .let { it as kotlinx.serialization.json.JsonObject }["exp"]
                ?.let { (it as kotlinx.serialization.json.JsonPrimitive).content.toLongOrNull() }
                ?.takeIf { it > 0 }
        }.getOrNull()
    }
}
