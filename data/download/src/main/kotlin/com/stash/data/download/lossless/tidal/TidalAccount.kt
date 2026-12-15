package com.stash.data.download.lossless.tidal

import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The listener's own Tidal account as the Tidal routing sees it: the short-lived access token the add-on is sent
 * with each call, and whose account it is. The long-lived refresh token the listener pasted never appears here: it
 * stays in [TidalAccountStore], and goes only to the add-on's `/account/refresh` to get a new access token.
 *
 * The token is a secret: [toString] never shows it, and nothing in here is logged.
 */
data class TidalAccount(
    val token: String,
    val userId: Long,
    val country: String?,
    /** When the access [token] expires (epoch seconds). */
    val expiresAtSec: Long?,
) {
    /** True when the access token has expired, or will within [marginSec]. */
    fun expired(nowSec: Long, marginSec: Long = 60): Boolean = expiresAtSec != null && expiresAtSec <= nowSec + marginSec

    override fun toString(): String = "TidalAccount(connected)"
}

/** What Settings shows of a connected account: never a token. */
data class TidalAccountStatus(
    val userId: Long,
    val country: String?,
    /** Tidal refused the refresh token a moment ago: the account is left alone for a while, then tried again. */
    val paused: Boolean,
)

/** Where [TidalWires] and the wire read the connected account. A seam: hand-built tests use [NONE]. */
interface TidalAccountSource {
    /**
     * The account to use now, with an access token that is good for a while: a new one is fetched first when the
     * stored one is about to expire. Null with none connected, while it is paused after a refusal, or when a new
     * access token could not be had (the pool answers then).
     */
    suspend fun usable(nowSec: Long = System.currentTimeMillis() / 1000): TidalAccount?

    /**
     * The add-on says Tidal refused the access token [token]. A stale one is simply replaced on the next call; one
     * that was only just issued and is refused too means the account itself is refused, so it is paused.
     */
    suspend fun markRejected(token: String)

    companion object {
        val NONE: TidalAccountSource = object : TidalAccountSource {
            override suspend fun usable(nowSec: Long): TidalAccount? = null
            override suspend fun markRejected(token: String) = Unit
        }
    }
}

/** The headers a listener's own Tidal account adds to calls to the first-party Tidal add-on: the access token only. */
object TidalAccountHeaders {
    const val TOKEN = "X-Tidal-User-Token"
    const val COUNTRY = "X-Tidal-User-Country"

    fun of(account: TidalAccount): Map<String, String> = buildMap {
        put(TOKEN, account.token)
        account.country?.let { put(COUNTRY, it) }
    }
}

/** Reading a pasted Tidal token. Looks at the shape and at the payload's `exp`; checks nothing else. */
internal object TidalJwt {
    private val SHAPE = Regex("[A-Za-z0-9_-]{8,4096}\\.[A-Za-z0-9_-]{4,4096}\\.[A-Za-z0-9_-]{0,4096}")

    /** [raw] trimmed (and without a leading `Bearer `, which a copy from a request header carries), or null when it is not a JWT. */
    fun clean(raw: String): String? =
        raw.trim().removePrefix("Bearer ").trim().takeIf { it.length <= 8192 && SHAPE.matches(it) }

    /** The token's own `exp` claim (epoch seconds), or null when it has none: a refresh token has none. */
    fun expiryOf(token: String): Long? = runCatching {
        val bytes = Base64.getUrlDecoder().decode(token.split('.')[1])
        ((Json.parseToJsonElement(String(bytes, Charsets.UTF_8)) as JsonObject)["exp"] as JsonPrimitive)
            .content.toLongOrNull()?.takeIf { it > 0 }
    }.getOrNull()
}
