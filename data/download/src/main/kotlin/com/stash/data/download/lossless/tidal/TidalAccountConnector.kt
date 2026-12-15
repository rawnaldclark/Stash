package com.stash.data.download.lossless.tidal

import com.stash.core.addons.AccountCheck
import com.stash.core.addons.AddonFailure
import com.stash.core.addons.AddonResult
import com.stash.core.addons.HttpAddonClient
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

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

    /** No Tidal add-on to send the token to, or it or Tidal could not be reached. */
    object Error : TidalConnectResult
}

/**
 * Connects the listener's own Tidal account: checks a pasted access token with the first-party Tidal add-on's
 * `GET /account/check` (which asks Tidal who it belongs to and what plan it has), and stores it on success, the way
 * [com.stash.data.download.lossless.qbdlx.QobuzAccountConnector] does for Qobuz.
 *
 * Unlike Qobuz the phone cannot ask Tidal itself (the audio path is the add-on's), so the token travels to Stash's
 * Tidal add-on on each Tidal request: Settings says so. The add-on is the only place it goes; the call carries this
 * install's pass like a stream does, and goes to no add-on but Stash's own ([HttpAddonClient.accountCheck]).
 *
 * The token goes only in a header; it is never put in a URL, a log line or an exception message.
 */
@Singleton
class TidalAccountConnector @Inject constructor(
    private val client: HttpAddonClient,
    private val wires: TidalWires,
    private val store: TidalAccountStore,
) {
    internal var nowSec: () -> Long = { System.currentTimeMillis() / 1000 }

    suspend fun connectWithToken(raw: String): TidalConnectResult {
        val token = cleanToken(raw) ?: return TidalConnectResult.Malformed
        val exp = expiryOf(token)
        if (exp != null && exp <= nowSec() + 60) return TidalConnectResult.Malformed
        val addon = wires.tidalAddon() ?: return TidalConnectResult.Error
        return try {
            when (val r = client.accountCheck(addon, TidalAccountHeaders.of(TidalAccount(token, 0, null, exp)))) {
                is AddonResult.Ok -> saved(r.value, token, exp)
                is AddonResult.Failed -> when (val f = r.failure) {
                    is AddonFailure.Refused -> if (f.userTokenRefused) TidalConnectResult.Rejected else TidalConnectResult.Error
                    else -> TidalConnectResult.Error
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TidalConnectResult.Error
        }
    }

    private suspend fun saved(r: AccountCheck, token: String, exp: Long?): TidalConnectResult {
        if (r.status == "no_lossless") return TidalConnectResult.NoLossless
        store.save(TidalAccount(token, r.userId, r.country, r.expiresAt ?: exp))
        return TidalConnectResult.Success(r.userId, r.quality)
    }

    suspend fun disconnect() = store.clear()

    internal companion object {
        private val JWT = Regex("[A-Za-z0-9_-]{8,4096}\\.[A-Za-z0-9_-]{4,4096}\\.[A-Za-z0-9_-]{0,4096}")

        /** [raw] trimmed (and without a leading `Bearer `, which a copy from a request header carries), or null when it is not a JWT. */
        internal fun cleanToken(raw: String): String? =
            raw.trim().removePrefix("Bearer ").trim().takeIf { it.length <= 8192 && JWT.matches(it) }

        /** The token's own `exp` claim (epoch seconds), or null when it has none the JSON gives. Reads the payload only; checks nothing. */
        internal fun expiryOf(token: String): Long? = runCatching {
            val bytes = java.util.Base64.getUrlDecoder().decode(token.split('.')[1])
            ((Json.parseToJsonElement(String(bytes, Charsets.UTF_8)) as JsonObject)["exp"] as JsonPrimitive)
                .content.toLongOrNull()?.takeIf { it > 0 }
        }.getOrNull()
    }
}
