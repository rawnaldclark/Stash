package com.stash.data.download.lossless.tidal

import com.stash.addons.contract.Resource
import com.stash.core.addons.AddonFailure
import com.stash.core.addons.AddonResult
import com.stash.core.addons.AddonRegistry
import com.stash.core.addons.HttpAddonClient
import com.stash.core.addons.NamedRungAddons
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/** What trading a refresh token for an access token came to. */
sealed interface TidalExchange {
    /** A fresh access token (good until [accessExpiresAtSec]), and whose account it is. [refreshToken] is set only when Tidal rotated it. */
    class Granted(
        val accessToken: String,
        val accessExpiresAtSec: Long,
        val refreshToken: String?,
        val userId: Long,
        val country: String?,
        val quality: String?,
    ) : TidalExchange {
        override fun toString(): String = "Granted(userId=$userId)"
    }

    /** The account is good but has no plan that plays full songs (Tidal's `premiumAccess` is off, or it has no lossless tier). */
    object NoLossless : TidalExchange

    /** Tidal refused the refresh token: revoked, or not one this exchange can use. */
    object Refused : TidalExchange

    /** No Tidal add-on to ask, or it or Tidal could not be reached or answered badly. Says nothing about the token. */
    object Unavailable : TidalExchange
}

/** The seam [TidalAccountStore] and [TidalAccountConnector] trade tokens through; a fake in tests. */
interface TidalTokenExchange {
    suspend fun exchange(refreshToken: String): TidalExchange
}

/**
 * Trades a listener's own Tidal refresh token for an access token through the first-party Tidal add-on's
 * `/account/refresh`. The add-on holds the OAuth client credentials a refresh needs; a phone cannot, and a refresh
 * token only works with the client that issued it.
 *
 * Goes only to Stash's own add-on ([HttpAddonClient.accountRefresh]); the token goes in a header, never into a URL,
 * a log line or an exception message.
 */
@Singleton
class TidalAccountRefresher @Inject constructor(
    private val client: HttpAddonClient,
    private val registry: AddonRegistry,
) : TidalTokenExchange {
    internal var nowSec: () -> Long = { System.currentTimeMillis() / 1000 }

    override suspend fun exchange(refreshToken: String): TidalExchange {
        val addon = registry.firstParty(NamedRungAddons.TIDAL)
            ?.takeIf { it.offers(Resource.SEARCH) && it.offers(Resource.STREAM) }
            ?: return TidalExchange.Unavailable
        return try {
            when (val r = client.accountRefresh(addon, refreshToken)) {
                is AddonResult.Ok -> granted(r.value)
                is AddonResult.Failed -> when (val f = r.failure) {
                    is AddonFailure.Refused -> if (f.userTokenRefused) TidalExchange.Refused else TidalExchange.Unavailable
                    else -> TidalExchange.Unavailable
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TidalExchange.Unavailable
        }
    }

    private fun granted(g: com.stash.core.addons.AccountGrant): TidalExchange {
        // Tidal's own flag wins over the status word: an account that plays previews only is not one to connect.
        if (g.status == "no_lossless" || g.premiumAccess == false) return TidalExchange.NoLossless
        val access = g.accessToken ?: return TidalExchange.Unavailable
        // The add-on's expiry, else the token's own, else a short guess: a wrong guess only means refreshing sooner.
        val expires = g.accessExpiresAt ?: TidalJwt.expiryOf(access) ?: (nowSec() + FALLBACK_LIFETIME_SEC)
        return TidalExchange.Granted(access, expires, g.refreshToken, g.userId, g.country, g.quality)
    }

    private companion object {
        const val FALLBACK_LIFETIME_SEC = 15 * 60L
    }
}
