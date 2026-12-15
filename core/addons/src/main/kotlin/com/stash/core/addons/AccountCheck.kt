package com.stash.core.addons

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The first-party Tidal add-on's answer to `GET /account/check` with a listener's own Tidal token
 * (see [HttpAddonClient.accountCheck]): whose it is, what plan it has, and when it expires.
 *
 * [status] is `ok` or `no_lossless`. [quality] is Tidal's highest sound quality for the account when it said;
 * [country] the account's two-letter country; [expiresAt] the token's own expiry (epoch seconds).
 */
data class AccountCheck(
    val status: String,
    val userId: Long,
    val country: String?,
    val quality: String?,
    val expiresAt: Long?,
) {
    companion object {
        internal fun parse(e: JsonElement): AccountCheck {
            val o = e as? JsonObject ?: throw AddonContractException("/", "not an object")
            fun str(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            fun num(k: String) = (o[k] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            val status = str("status")?.takeIf { it == "ok" || it == "no_lossless" } ?: throw AddonContractException("/status", "unknown status")
            val userId = num("userId")?.takeIf { it > 0 } ?: throw AddonContractException("/userId", "missing")
            return AccountCheck(
                status = status,
                userId = userId,
                country = str("country")?.takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } },
                quality = str("quality")?.takeIf { it.length <= 32 },
                expiresAt = num("expiresAt")?.takeIf { it > 0 },
            )
        }
    }
}
