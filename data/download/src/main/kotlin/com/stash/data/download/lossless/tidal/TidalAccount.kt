package com.stash.data.download.lossless.tidal

/**
 * The listener's own Tidal account as connected in Settings (bring-your-own-account): their access token (a JWT)
 * and what the relay's `/account/check` said about it. The token is a secret: [toString] never shows it, and
 * nothing in here is logged.
 *
 * [expiresAtSec] is the token's own `exp` claim (epoch seconds), null when the answer carried none. A Tidal token
 * of this kind cannot be refreshed from here, so past it the account stops being used and Settings asks to reconnect.
 */
data class TidalAccount(
    val token: String,
    val userId: Long,
    val country: String?,
    val expiresAtSec: Long?,
) {
    /** True when the token has expired, or will within [marginSec]: the relay refuses one that is about to. */
    fun expired(nowSec: Long, marginSec: Long = 60): Boolean = expiresAtSec != null && expiresAtSec <= nowSec + marginSec

    override fun toString(): String = "TidalAccount(connected)"
}

/** What Settings shows of a connected account: never the token. */
data class TidalAccountStatus(
    val userId: Long,
    val country: String?,
    val expiresAtSec: Long?,
    /** Tidal or the relay refused the token: the account is not used until it is replaced. */
    val rejected: Boolean,
) {
    fun expired(nowSec: Long): Boolean = expiresAtSec != null && expiresAtSec <= nowSec + 60
}

/** Where [TidalWires] and the wire read the connected account. A seam: hand-built tests use [NONE]. */
interface TidalAccountSource {
    /** The account to use now: null with none connected, with the token expired, or after it was refused. */
    suspend fun usable(nowSec: Long = System.currentTimeMillis() / 1000): TidalAccount?

    /** Tidal or the relay refused [token]: stop using it. A newer token that replaced it is left alone. */
    suspend fun markRejected(token: String)

    companion object {
        val NONE: TidalAccountSource = object : TidalAccountSource {
            override suspend fun usable(nowSec: Long): TidalAccount? = null
            override suspend fun markRejected(token: String) = Unit
        }
    }
}
