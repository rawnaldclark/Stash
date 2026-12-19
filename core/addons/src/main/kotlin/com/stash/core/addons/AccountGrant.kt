package com.stash.core.addons

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The first-party Tidal add-on's answer to `GET /account/refresh` (see [HttpAddonClient.accountRefresh]): it traded
 * the listener's own Tidal refresh token with Tidal and hands back a short-lived access token, plus who the account is
 * and what plan it has.
 *
 * [status] is `ok` or `no_lossless`; the tokens are present only with `ok`. [accessExpiresAt] is the access token's
 * expiry (epoch seconds). [refreshToken] is present only when Tidal rotated the refresh token: the phone then keeps
 * the new one. [premiumAccess] is Tidal's own flag, and `false` means the account plays previews only.
 *
 * Secrets: [toString] shows neither token.
 */
data class AccountGrant(
    val status: String,
    val accessToken: String?,
    val accessExpiresAt: Long?,
    val refreshToken: String?,
    val userId: Long,
    val country: String?,
    val quality: String?,
    val premiumAccess: Boolean?,
) {
    override fun toString(): String = "AccountGrant(status=$status)"

    companion object {
        private val JWT = Regex("[A-Za-z0-9_-]{8,4096}\\.[A-Za-z0-9_-]{4,4096}\\.[A-Za-z0-9_-]{0,4096}")

        internal fun parse(e: JsonElement): AccountGrant {
            val o = e as? JsonObject ?: throw AddonContractException("/", "not an object")
            fun str(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            fun num(k: String) = (o[k] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            fun jwt(k: String) = str(k)?.takeIf { it.length <= 8192 && JWT.matches(it) }
            val status = str("status")?.takeIf { it == "ok" || it == "no_lossless" } ?: throw AddonContractException("/status", "unknown status")
            val userId = num("userId")?.takeIf { it > 0 } ?: throw AddonContractException("/userId", "missing")
            val access = jwt("accessToken")
            if (status == "ok" && access == null) throw AddonContractException("/accessToken", "missing")
            return AccountGrant(
                status = status,
                accessToken = access,
                accessExpiresAt = num("accessExpiresAt")?.takeIf { it > 0 },
                refreshToken = jwt("refreshToken"),
                userId = userId,
                country = str("country")?.takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } },
                quality = str("quality")?.takeIf { it.length <= 32 },
                premiumAccess = (o["premiumAccess"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull,
            )
        }
    }
}
